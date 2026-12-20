"""Generate deterministic OKNR v1 tiny test fixture for Kotlin bit-exact verification.

Writes:
  - lib/prediction/src/test/resources/ngram/tiny_reranker.bin
  - lib/prediction/src/test/resources/ngram/tiny_reranker.json
"""

from __future__ import annotations

import json
import os
import sys

import numpy as np

# Ensure tools/lm is importable when run directly
_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from neural.oknr import (  # noqa: E402
    BOS_EN_ID,
    BOS_ID,
    BOS_NL_ID,
    OknrModel,
    SPECIAL_TOKENS,
    UNK_ID,
    write_oknr,
)


def build_tiny_vocab() -> list[str]:
    """Build V=64 vocab: 4 special tokens + 60 EN/NL words (including non-ASCII UTF-8) sorted by unsigned UTF-8."""
    words = [
        # English everyday words
        "a", "about", "and", "are", "at", "be", "can", "come", "do", "for",
        "good", "have", "hello", "home", "how", "i", "in", "is", "it", "just",
        "know", "let", "me", "morning", "my", "no", "not", "of", "on", "please",
        "see", "so", "thanks", "that", "the", "time", "to", "we", "what", "you",
        # Dutch everyday words + apostrophe + UTF-8 diacritics (tests unsigned byte sort!)
        "aan", "als", "ben", "café", "dat", "de", "een", "en", "gaat", "goed",
        "het", "hoe", "ik", "je", "maïs", "met", "niet", "van", "zo'n", "één",
    ]
    assert len(words) == 60, f"Expected 60 words, got {len(words)}"
    assert len(set(words)) == 60, "Duplicate words"
    words_sorted = sorted(words, key=lambda w: w.encode("utf-8"))
    return list(SPECIAL_TOKENS) + words_sorted


def main() -> None:
    repo_root = os.path.abspath(os.path.join(_THIS_DIR, "..", "..", ".."))
    out_dir = os.path.join(repo_root, "lib", "prediction", "src", "test", "resources", "ngram")
    bin_path = os.path.join(out_dir, "tiny_reranker.bin")
    json_path = os.path.join(out_dir, "tiny_reranker.json")

    rng = np.random.default_rng(20261216)
    vocab = build_tiny_vocab()
    V = len(vocab)
    D = 16
    L = 2
    H = 4
    F = 32
    T = 8
    rms_eps = 1e-5
    emb_scale = 1.0

    # Synthetic well-scaled weights (include one exact-zero embedding row on <unk> to test scale=0 handling)
    emb_weights = rng.normal(0.0, 0.35, size=(V, D)).astype(np.float32)
    emb_weights[UNK_ID] = 0.0
    emb_bias = rng.normal(-0.5, 0.4, size=(V,)).astype(np.float32)
    pos_emb = rng.normal(0.0, 0.15, size=(T, D)).astype(np.float32)

    layers = []
    for _ in range(L):
        layers.append(
            {
                "norm1": rng.uniform(0.7, 1.3, size=(D,)).astype(np.float32),
                "w_qkv": rng.normal(0.0, 0.25, size=(3 * D, D)).astype(np.float32),
                "w_out": rng.normal(0.0, 0.25, size=(D, D)).astype(np.float32),
                "norm2": rng.uniform(0.7, 1.3, size=(D,)).astype(np.float32),
                "w_up": rng.normal(0.0, 0.25, size=(F, D)).astype(np.float32),
                "w_down": rng.normal(0.0, 0.25, size=(D, F)).astype(np.float32),
            }
        )
    final_norm = rng.uniform(0.8, 1.2, size=(D,)).astype(np.float32)

    meta = {
        "name": "tiny_reranker_fixture",
        "format": "OKNR-v1",
        "purpose": "Synthetic deterministic test fixture for Kotlin NeuralReranker parity tests",
        "seed": 20261216,
        "calibration": {"beta_next": 0.35, "beta_compl": 0.20},
    }

    info = write_oknr(
        bin_path,
        vocab=vocab,
        emb_weights=emb_weights,
        emb_bias=emb_bias,
        pos_emb=pos_emb,
        layers=layers,
        final_norm=final_norm,
        n_heads=H,
        rms_eps=rms_eps,
        emb_scale=emb_scale,
        meta=meta,
    )

    with OknrModel(bin_path) as model:
        assert model.header.vocab_size == V
        assert model.header.d_model == D
        assert model.header.n_layers == L
        assert model.header.n_heads == H
        assert model.header.ffn_dim == F
        assert model.header.max_ctx == T
        assert model.header.total_bytes == info["bytes"]

        # Verify lookup for every vocab word + missing words
        for i, w in enumerate(vocab):
            assert model.lookup(w) == i, f"Lookup failed for {w!r}"
        assert model.lookup("notinvocab") == UNK_ID
        assert model.lookup("") == UNK_ID
        assert model.lookup("zzz") == UNK_ID
        assert model.lookup("000") == UNK_ID

        # 5 test sequences spanning lengths 1..8
        seq_specs = [
            ("len1_bos_en", ["<bos_en>"]),
            ("len2_nl_diacritic", ["<bos_nl>", "één"]),
            ("len4_en_chat", ["<bos_en>", "how", "are", "you"]),
            ("len6_nl_with_unk", ["<bos_nl>", "hoe", "gaat", "het", "unknownword", "café"]),
            ("len8_mix_full_ctx", ["<bos>", "i", "ben", "at", "het", "café", "met", "zo'n"]),
        ]

        candidate_ids = [1, 2, 3, 4, 5, 10, 20, 35, 50, 61, 62, 63]
        cases = []
        for name, raw_tokens in seq_specs:
            tids = [model.lookup(tok) for tok in raw_tokens]
            h = model.forward_hidden(tids)
            cand_logits = [model.score_candidate(h, cid) for cid in candidate_ids]
            vec_logits = model.score_candidates(h, candidate_ids)
            assert np.allclose(cand_logits, vec_logits, atol=1e-6), "Scalar vs vectorized mismatch"
            all_logits = [model.score_candidate(h, cid) for cid in range(V)]
            cases.append(
                {
                    "name": name,
                    "tokens": raw_tokens,
                    "tokenIds": tids,
                    "hidden": [float(v) for v in h],
                    "candidateIds": candidate_ids,
                    "candidateLogits": [float(v) for v in cand_logits],
                    "allLogits": [float(v) for v in all_logits],
                }
            )

        lookup_words = [
            "<unk>", "<bos_nl>", "<bos_en>", "<bos>",
            vocab[4], vocab[V // 2], vocab[V - 1],
            "café", "maïs", "zo'n", "één", "hello", "niet",
            "missing_word", "000", "zzz", "zzzz",
        ]
        lookup_checks = [{"word": w, "id": model.lookup(w)} for w in lookup_words]

        fixture_json = {
            "header": {
                "version": model.header.version,
                "sectionCount": model.header.section_count,
                "vocabSize": model.header.vocab_size,
                "dModel": model.header.d_model,
                "nLayers": model.header.n_layers,
                "nHeads": model.header.n_heads,
                "ffnDim": model.header.ffn_dim,
                "maxCtx": model.header.max_ctx,
                "flags": model.header.flags,
                "totalBytes": model.header.total_bytes,
                "rmsEps": model.header.rms_eps,
                "embScale": model.header.emb_scale,
            },
            "meta": model.meta,
            "vocab": vocab,
            "lookupChecks": lookup_checks,
            "cases": cases,
        }

    with open(json_path, "w", encoding="utf-8") as f:
        json.dump(fixture_json, f, ensure_ascii=False, indent=2)
        f.write("\n")

    print(f"Wrote {bin_path} ({info['bytes']} bytes, sections={info['section_bytes']})")
    print(f"Wrote {json_path} ({os.path.getsize(json_path)} bytes, {len(cases)} test cases)")


if __name__ == "__main__":
    main()
