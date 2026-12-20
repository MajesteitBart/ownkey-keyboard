"""Ownkey Neural Reranker Format (OKNR v1): writer and pure-Python/NumPy reference reader.

Implements tools/lm/OKNR_FORMAT.md byte-for-byte. The reference reader here is the
ground truth that the Kotlin reader (org.florisboard.lib.prediction.neural.NeuralReranker)
must match.
"""

from __future__ import annotations

import json
import math
import mmap
import os
import struct
from dataclasses import dataclass
from typing import Any, Sequence

import numpy as np

MAGIC = b"OKNR"
VERSION = 1
HEADER_SIZE = 48
SECTION_ORDER = (b"META", b"VOCB", b"EMBQ", b"CORE")

UNK_ID = 0
BOS_NL_ID = 1
BOS_EN_ID = 2
BOS_ID = 3
SPECIAL_TOKENS = ("<unk>", "<bos_nl>", "<bos_en>", "<bos>")


def quantize_rows(mat: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Row-wise symmetric INT8 quantization per OKNR_FORMAT.md.

    Args:
        mat: 2D array of shape (rows, cols) where cols % 4 == 0.

    Returns:
        (q, scales) where q is int8[rows, cols] in [-127, 127] and scales is float32[rows].
    """
    arr = np.asarray(mat, dtype=np.float32)
    if arr.ndim != 2:
        raise ValueError(f"Expected 2D matrix, got shape {arr.shape}")
    rows, cols = arr.shape
    if cols % 4 != 0:
        raise ValueError(f"QMat cols ({cols}) must be a multiple of 4")
    max_abs = np.max(np.abs(arr), axis=1) if cols > 0 else np.zeros(rows, dtype=np.float32)
    scales = (max_abs / np.float32(127.0)).astype(np.float32)
    q = np.zeros((rows, cols), dtype=np.int8)
    nz = scales > 0.0
    if np.any(nz):
        scaled = arr[nz] / scales[nz, None]
        q[nz] = np.clip(np.rint(scaled), -127, 127).astype(np.int8)
    return q, scales


def pack_qmat(mat: np.ndarray) -> bytes:
    """Quantize and serialize QMat(rows, cols) as i8[rows*cols] + f32[rows]."""
    q, scales = quantize_rows(mat)
    return q.astype(np.int8, copy=False).tobytes() + scales.astype("<f4", copy=False).tobytes()


@dataclass
class QMat:
    """Row-wise INT8 quantized matrix M[r, c] = data[r, c] * scales[r]."""

    data: np.ndarray    # int8[rows, cols]
    scales: np.ndarray  # float32[rows]

    @property
    def shape(self) -> tuple[int, int]:
        return (int(self.data.shape[0]), int(self.data.shape[1]))

    def matvec(self, x: np.ndarray) -> np.ndarray:
        """Compute (M @ x) in float32 matching dequantized row dot products."""
        x32 = np.asarray(x, dtype=np.float32)
        # Convert row int8 -> float32, dot with x32, then scale by row scale.
        return (self.data.astype(np.float32) @ x32) * self.scales

    def dequantize(self) -> np.ndarray:
        return self.data.astype(np.float32) * self.scales[:, None]


@dataclass
class LayerWeights:
    norm1: np.ndarray  # float32[D]
    w_qkv: QMat        # QMat(3*D, D)
    w_out: QMat        # QMat(D, D)
    norm2: np.ndarray  # float32[D]
    w_up: QMat         # QMat(F, D)
    w_down: QMat       # QMat(D, F)


@dataclass
class OknrHeader:
    version: int
    section_count: int
    vocab_size: int
    d_model: int
    n_layers: int
    n_heads: int
    ffn_dim: int
    max_ctx: int
    flags: int
    total_bytes: int
    rms_eps: float
    emb_scale: float


def validate_vocab(vocab: Sequence[str]) -> list[bytes]:
    """Validate special tokens 0..3 and strict unsigned UTF-8 ascending order for 4..V-1."""
    v = len(vocab)
    if not (4 <= v <= 65535):
        raise ValueError(f"vocab_size must be in [4, 65535], got {v}")
    for i, tok in enumerate(SPECIAL_TOKENS):
        if vocab[i] != tok:
            raise ValueError(f"vocab[{i}] must be {tok!r}, got {vocab[i]!r}")
    encoded = [w.encode("utf-8") for w in vocab]
    for i, b in enumerate(encoded):
        if len(b) == 0 or len(b) > 255:
            raise ValueError(f"vocab[{i}] UTF-8 byte length {len(b)} out of [1, 255]")
    for i in range(5, v):
        if encoded[i - 1] >= encoded[i]:
            raise ValueError(
                f"vocab must be strictly ascending by unsigned UTF-8 bytes at {i - 1}..{i}: "
                f"{vocab[i - 1]!r} ({encoded[i - 1]!r}) >= {vocab[i]!r} ({encoded[i]!r})"
            )
    return encoded


def write_oknr(
    path: str | os.PathLike[str],
    vocab: Sequence[str],
    emb_weights: np.ndarray,
    emb_bias: np.ndarray,
    pos_emb: np.ndarray,
    layers: Sequence[dict[str, np.ndarray]],
    final_norm: np.ndarray,
    *,
    n_heads: int,
    rms_eps: float = 1e-5,
    emb_scale: float = 1.0,
    flags: int = 0,
    meta: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Quantize and write an OKNR v1 file to disk.

    Args:
        path: Output file path.
        vocab: List of V token strings (0..3 special tokens, 4..V-1 UTF-8 sorted).
        emb_weights: float32[V, D] tied input/output embedding matrix.
        emb_bias: float32[V] output logit bias.
        pos_emb: float32[T, D] learned positional embeddings.
        layers: Sequence of L dicts, each with keys:
            'norm1' [D], 'w_qkv' [3*D, D], 'w_out' [D, D],
            'norm2' [D], 'w_up' [F, D], 'w_down' [D, F].
        final_norm: float32[D] final RMSNorm gain.
        n_heads: Number of attention heads H (must divide D).
        rms_eps: RMSNorm epsilon (float32).
        emb_scale: Input embedding scale multiplier (float32).
        flags: Header flags (default 0).
        meta: JSON-serializable metadata dictionary for META section.
    """
    encoded_vocab = validate_vocab(vocab)
    V = len(vocab)

    emb_w = np.asarray(emb_weights, dtype=np.float32)
    emb_b = np.asarray(emb_bias, dtype=np.float32)
    pos_e = np.asarray(pos_emb, dtype=np.float32)
    f_norm = np.asarray(final_norm, dtype=np.float32)

    if emb_w.ndim != 2 or emb_w.shape[0] != V:
        raise ValueError(f"emb_weights shape {emb_w.shape} does not match V={V}")
    D = int(emb_w.shape[1])
    if D <= 0 or D % 4 != 0:
        raise ValueError(f"d_model ({D}) must be positive and a multiple of 4")
    if n_heads <= 0 or D % n_heads != 0:
        raise ValueError(f"n_heads ({n_heads}) must divide d_model ({D})")
    if emb_b.shape != (V,):
        raise ValueError(f"emb_bias shape {emb_b.shape} != ({V},)")
    if pos_e.ndim != 2 or pos_e.shape[1] != D or pos_e.shape[0] < 1:
        raise ValueError(f"pos_emb shape {pos_e.shape} invalid for D={D}")
    T = int(pos_e.shape[0])
    L = len(layers)
    if L < 1:
        raise ValueError("n_layers must be >= 1")
    if f_norm.shape != (D,):
        raise ValueError(f"final_norm shape {f_norm.shape} != ({D},)")

    F = int(np.asarray(layers[0]["w_up"]).shape[0])
    if F <= 0 or F % 4 != 0:
        raise ValueError(f"ffn_dim ({F}) must be positive and a multiple of 4")

    # META
    meta_obj = dict(meta or {})
    meta_bytes = json.dumps(meta_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    # VOCB: u8 len[V] + concatenated UTF-8 bytes
    vocb_lens = bytes(len(b) for b in encoded_vocab)
    vocb_bytes = vocb_lens + b"".join(encoded_vocab)

    # EMBQ: i8 weights[V*D] + f32 scales[V] + f32 bias[V]
    emb_q, emb_scales = quantize_rows(emb_w)
    embq_bytes = (
        emb_q.astype(np.int8, copy=False).tobytes()
        + emb_scales.astype("<f4", copy=False).tobytes()
        + emb_b.astype("<f4", copy=False).tobytes()
    )

    # CORE: posEmb + L * (norm1, wQkv, wOut, norm2, wUp, wDown) + finalNorm
    core_parts: list[bytes] = [pos_e.astype("<f4", copy=False).tobytes()]
    for idx, layer in enumerate(layers):
        norm1 = np.asarray(layer["norm1"], dtype=np.float32)
        w_qkv = np.asarray(layer["w_qkv"], dtype=np.float32)
        w_out = np.asarray(layer["w_out"], dtype=np.float32)
        norm2 = np.asarray(layer["norm2"], dtype=np.float32)
        w_up = np.asarray(layer["w_up"], dtype=np.float32)
        w_down = np.asarray(layer["w_down"], dtype=np.float32)

        if norm1.shape != (D,):
            raise ValueError(f"layer {idx} norm1 shape {norm1.shape} != ({D},)")
        if w_qkv.shape != (3 * D, D):
            raise ValueError(f"layer {idx} w_qkv shape {w_qkv.shape} != ({3 * D}, {D})")
        if w_out.shape != (D, D):
            raise ValueError(f"layer {idx} w_out shape {w_out.shape} != ({D}, {D})")
        if norm2.shape != (D,):
            raise ValueError(f"layer {idx} norm2 shape {norm2.shape} != ({D},)")
        if w_up.shape != (F, D):
            raise ValueError(f"layer {idx} w_up shape {w_up.shape} != ({F}, {D})")
        if w_down.shape != (D, F):
            raise ValueError(f"layer {idx} w_down shape {w_down.shape} != ({D}, {F})")

        core_parts.append(norm1.astype("<f4", copy=False).tobytes())
        core_parts.append(pack_qmat(w_qkv))
        core_parts.append(pack_qmat(w_out))
        core_parts.append(norm2.astype("<f4", copy=False).tobytes())
        core_parts.append(pack_qmat(w_up))
        core_parts.append(pack_qmat(w_down))
    core_parts.append(f_norm.astype("<f4", copy=False).tobytes())
    core_bytes = b"".join(core_parts)

    sections = {
        b"META": meta_bytes,
        b"VOCB": vocb_bytes,
        b"EMBQ": embq_bytes,
        b"CORE": core_bytes,
    }

    nsec = len(SECTION_ORDER)
    table_size = nsec * 12
    offset = HEADER_SIZE + table_size
    table = bytearray()
    body = bytearray()
    for tag in SECTION_ORDER:
        data = sections[tag]
        pad = (-offset) % 4
        if pad:
            body += b"\x00" * pad
            offset += pad
        table += tag + struct.pack("<II", offset, len(data))
        body += data
        offset += len(data)

    total_bytes = HEADER_SIZE + table_size + len(body)
    assert total_bytes == offset

    header = struct.pack(
        "<4sHHIHHHHHHIff12s",
        MAGIC,
        VERSION,
        nsec,
        V,
        D,
        L,
        n_heads,
        F,
        T,
        flags,
        total_bytes,
        float(rms_eps),
        float(emb_scale),
        b"\x00" * 12,
    )
    assert len(header) == HEADER_SIZE

    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "wb") as f:
        f.write(header)
        f.write(table)
        f.write(body)

    return {
        "path": str(path),
        "bytes": total_bytes,
        "vocab_size": V,
        "d_model": D,
        "n_layers": L,
        "n_heads": n_heads,
        "ffn_dim": F,
        "max_ctx": T,
        "section_bytes": {t.decode("ascii"): len(sections[t]) for t in SECTION_ORDER},
    }


def _rms_norm(v: np.ndarray, gain: np.ndarray, eps: float) -> np.ndarray:
    v32 = np.asarray(v, dtype=np.float32)
    mean_sq = np.mean(v32 * v32, dtype=np.float32)
    inv_rms = np.float32(1.0) / np.sqrt(mean_sq + np.float32(eps), dtype=np.float32)
    return v32 * gain * inv_rms


def _silu(z: np.ndarray) -> np.ndarray:
    z32 = np.asarray(z, dtype=np.float32)
    return z32 / (np.float32(1.0) + np.exp(-z32, dtype=np.float32))


def _softmax(x: np.ndarray) -> np.ndarray:
    x32 = np.asarray(x, dtype=np.float32)
    m = np.max(x32)
    ex = np.exp(x32 - m, dtype=np.float32)
    return ex / np.sum(ex, dtype=np.float32)


class OknrModel:
    """Reference reader and evaluator for OKNR v1 binary files."""

    def __init__(self, path: str | os.PathLike[str]):
        self.path = str(path)
        self._file = open(self.path, "rb")
        self._mm = mmap.mmap(self._file.fileno(), 0, access=mmap.ACCESS_READ)
        buf = memoryview(self._mm)
        file_len = len(buf)
        if file_len < HEADER_SIZE:
            raise ValueError(f"File too small for OKNR header: {file_len}")

        (
            magic,
            version,
            section_count,
            vocab_size,
            d_model,
            n_layers,
            n_heads,
            ffn_dim,
            max_ctx,
            flags,
            total_bytes,
            rms_eps,
            emb_scale,
            reserved,
        ) = struct.unpack_from("<4sHHIHHHHHHIff12s", buf, 0)

        if magic != MAGIC:
            raise ValueError(f"Bad magic: {magic!r}")
        if version != VERSION:
            raise ValueError(f"Unsupported OKNR version: {version}")
        if section_count != len(SECTION_ORDER):
            raise ValueError(f"Expected {len(SECTION_ORDER)} sections, got {section_count}")
        if total_bytes != file_len:
            raise ValueError(f"Header totalBytes ({total_bytes}) != file size ({file_len})")
        if not (4 <= vocab_size <= 65535):
            raise ValueError(f"Invalid vocab_size: {vocab_size}")
        if d_model % 4 != 0 or ffn_dim % 4 != 0 or d_model % n_heads != 0:
            raise ValueError(f"Invalid dims: D={d_model}, H={n_heads}, F={ffn_dim}")
        if reserved != b"\x00" * 12:
            raise ValueError(f"Non-zero reserved header bytes: {reserved!r}")

        self.header = OknrHeader(
            version=version,
            section_count=section_count,
            vocab_size=vocab_size,
            d_model=d_model,
            n_layers=n_layers,
            n_heads=n_heads,
            ffn_dim=ffn_dim,
            max_ctx=max_ctx,
            flags=flags,
            total_bytes=total_bytes,
            rms_eps=float(rms_eps),
            emb_scale=float(emb_scale),
        )

        # Parse section table
        sections: dict[bytes, tuple[int, int]] = {}
        pos = HEADER_SIZE
        for i in range(section_count):
            tag, sec_off, sec_len = struct.unpack_from("<4sII", buf, pos)
            pos += 12
            if tag != SECTION_ORDER[i]:
                raise ValueError(f"Section {i} expected {SECTION_ORDER[i]!r}, got {tag!r}")
            if sec_off % 4 != 0:
                raise ValueError(f"Section {tag!r} offset {sec_off} is not 4-byte aligned")
            if sec_off + sec_len > file_len:
                raise ValueError(f"Section {tag!r} overflows file")
            sections[tag] = (sec_off, sec_len)
        self.sections = sections

        # META
        meta_off, meta_len = sections[b"META"]
        self.meta: dict[str, Any] = json.loads(bytes(buf[meta_off : meta_off + meta_len]).decode("utf-8"))

        # VOCB
        vocb_off, vocb_len = sections[b"VOCB"]
        lens = np.frombuffer(buf, dtype=np.uint8, count=vocab_size, offset=vocb_off)
        str_start = vocb_off + vocab_size
        total_str_bytes = int(np.sum(lens, dtype=np.int64))
        if vocab_size + total_str_bytes != vocb_len:
            raise ValueError(f"VOCB length mismatch: {vocab_size + total_str_bytes} != {vocb_len}")
        raw_strings = bytes(buf[str_start : str_start + total_str_bytes])
        vocab_bytes: list[bytes] = []
        vocab: list[str] = []
        cursor = 0
        for ln in lens:
            b = raw_strings[cursor : cursor + int(ln)]
            cursor += int(ln)
            vocab_bytes.append(b)
            vocab.append(b.decode("utf-8"))
        self.vocab_bytes = vocab_bytes
        self.vocab = vocab
        self._word_to_id = {w: i for i, w in enumerate(vocab)}

        # Validate vocab order invariant
        validate_vocab(vocab)

        # EMBQ (zero-copy mmap views)
        embq_off, embq_len = sections[b"EMBQ"]
        expected_embq = vocab_size * d_model + vocab_size * 4 + vocab_size * 4
        if embq_len != expected_embq:
            raise ValueError(f"EMBQ length mismatch: {embq_len} != {expected_embq}")
        self.emb_weights = np.frombuffer(
            buf, dtype=np.int8, count=vocab_size * d_model, offset=embq_off
        ).reshape(vocab_size, d_model)
        scales_off = embq_off + vocab_size * d_model
        self.emb_scales = np.frombuffer(buf, dtype="<f4", count=vocab_size, offset=scales_off)
        bias_off = scales_off + vocab_size * 4
        self.emb_bias = np.frombuffer(buf, dtype="<f4", count=vocab_size, offset=bias_off)

        # CORE
        core_off, core_len = sections[b"CORE"]
        cpos = core_off

        def read_f32(count: int) -> np.ndarray:
            nonlocal cpos
            arr = np.frombuffer(buf, dtype="<f4", count=count, offset=cpos).astype(np.float32, copy=True)
            cpos += count * 4
            return arr

        def read_qmat(rows: int, cols: int) -> QMat:
            nonlocal cpos
            data = np.frombuffer(buf, dtype=np.int8, count=rows * cols, offset=cpos).copy().reshape(rows, cols)
            cpos += rows * cols
            scales = np.frombuffer(buf, dtype="<f4", count=rows, offset=cpos).astype(np.float32, copy=True)
            cpos += rows * 4
            return QMat(data=data, scales=scales)

        self.pos_emb = read_f32(max_ctx * d_model).reshape(max_ctx, d_model)
        self.layers: list[LayerWeights] = []
        for _ in range(n_layers):
            norm1 = read_f32(d_model)
            w_qkv = read_qmat(3 * d_model, d_model)
            w_out = read_qmat(d_model, d_model)
            norm2 = read_f32(d_model)
            w_up = read_qmat(ffn_dim, d_model)
            w_down = read_qmat(d_model, ffn_dim)
            self.layers.append(
                LayerWeights(
                    norm1=norm1,
                    w_qkv=w_qkv,
                    w_out=w_out,
                    norm2=norm2,
                    w_up=w_up,
                    w_down=w_down,
                )
            )
        self.final_norm = read_f32(d_model)
        if cpos - core_off != core_len:
            raise ValueError(f"CORE consumed {cpos - core_off} bytes != section length {core_len}")

        buf.release()

    def close(self) -> None:
        # Drop mmap-backed numpy views before closing the mmap handle.
        self.emb_weights = None
        self.emb_scales = None
        self.emb_bias = None
        if getattr(self, "_mm", None) is not None:
            self._mm.close()
            self._mm = None
        if getattr(self, "_file", None) is not None:
            self._file.close()
            self._file = None

    def __enter__(self) -> "OknrModel":
        return self

    def __exit__(self, *args: object) -> None:
        self.close()

    def lookup(self, word: str) -> int:
        """Look up a normalized lowercase word (binary search over 4..V-1, matching Kotlin).

        Special tokens (<unk>, <bos_nl>, <bos_en>, <bos>) are also recognized if passed.
        Returns 0 (<unk>) when absent.
        """
        for i, sp in enumerate(SPECIAL_TOKENS):
            if word == sp:
                return i
        target = word.encode("utf-8")
        lo, hi = 4, self.header.vocab_size - 1
        vb = self.vocab_bytes
        while lo <= hi:
            mid = (lo + hi) >> 1
            cur = vb[mid]
            if cur == target:
                return mid
            if cur < target:
                lo = mid + 1
            else:
                hi = mid - 1
        return UNK_ID

    def forward_hidden(self, token_ids: Sequence[int]) -> np.ndarray:
        """Run the causal Transformer on token_ids[0..len-1] (1 <= len <= T) and return final h[D]."""
        T = self.header.max_ctx
        D = self.header.d_model
        H = self.header.n_heads
        head_dim = D // H
        inv_sqrt_hd = np.float32(1.0 / math.sqrt(head_dim))
        rms_eps = self.header.rms_eps
        emb_scale = np.float32(self.header.emb_scale)

        seq_len = len(token_ids)
        if not (1 <= seq_len <= T):
            raise ValueError(f"token_ids length {seq_len} must be in [1, {T}]")

        # Step 1: Input embeddings + positional embeddings
        x = np.empty((seq_len, D), dtype=np.float32)
        for t, tid in enumerate(token_ids):
            if not (0 <= tid < self.header.vocab_size):
                raise ValueError(f"Token id {tid} out of range [0, {self.header.vocab_size})")
            x[t] = (
                emb_scale
                * (self.emb_weights[tid].astype(np.float32) * self.emb_scales[tid])
                + self.pos_emb[t]
            )

        # Step 2: Pre-Norm Causal Transformer layers
        for layer in self.layers:
            k_cache = np.empty((seq_len, D), dtype=np.float32)
            v_cache = np.empty((seq_len, D), dtype=np.float32)
            for t in range(seq_len):
                u = _rms_norm(x[t], layer.norm1, rms_eps)
                qkv = layer.w_qkv.matvec(u)
                q = qkv[0:D]
                k_cache[t] = qkv[D : 2 * D]
                v_cache[t] = qkv[2 * D : 3 * D]

                o = np.empty(D, dtype=np.float32)
                for h_idx in range(H):
                    hs = h_idx * head_dim
                    he = hs + head_dim
                    q_h = q[hs:he]
                    k_h = k_cache[: t + 1, hs:he]
                    v_h = v_cache[: t + 1, hs:he]
                    att = (k_h @ q_h) * inv_sqrt_hd
                    p = _softmax(att)
                    o[hs:he] = p @ v_h

                x[t] = x[t] + layer.w_out.matvec(o)
                u2 = _rms_norm(x[t], layer.norm2, rms_eps)
                m = _silu(layer.w_up.matvec(u2))
                x[t] = x[t] + layer.w_down.matvec(m)

        # Step 3: Final context vector
        return _rms_norm(x[seq_len - 1], self.final_norm, rms_eps)

    def score_candidate(self, h: np.ndarray, token_id: int) -> float:
        """Compute logit(id) = dot(h, EMBQ.weights[id]) * EMBQ.scales[id] + EMBQ.bias[id]."""
        h32 = np.asarray(h, dtype=np.float32)
        dot = float(np.dot(h32, self.emb_weights[token_id].astype(np.float32)))
        return float(np.float32(dot) * self.emb_scales[token_id] + self.emb_bias[token_id])

    def score_candidates(self, h: np.ndarray, token_ids: Sequence[int]) -> np.ndarray:
        """Vectorized candidate logit scoring matching score_candidate."""
        h32 = np.asarray(h, dtype=np.float32)
        ids = np.asarray(token_ids, dtype=np.int64)
        w = self.emb_weights[ids].astype(np.float32)
        dots = w @ h32
        return (dots * self.emb_scales[ids] + self.emb_bias[ids]).astype(np.float32)
