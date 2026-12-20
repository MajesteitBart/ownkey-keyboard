"""Build bilingual OKNR v1 vocabulary and clean, balanced conversational+web training shards.

Sources (all open-license, strictly excluding tools/kbbench/corpus/dev.jsonl and test.jsonl):
  1. OPUS OpenSubtitles v2018 (EN & NL, moderated ~32% share; cached in tools/lm/work/download/opensubtitles-v2018/)
  2. OpenAssistant OASST1 + OASST2 (Apache-2.0, EN & NL human chat + replies)
  3. HuggingFaceH4/ultrachat_200k (MIT, EN conversational dialogues)
  4. aacudad/86k_DUTCH_conversational + BramVanroy/stackoverflow-chat-dutch (Apache-2.0, NL dialogues)
  5. FineWeb sample/10BT (ODC-By 1.0, EN web prose) & FineWeb-2 nld_Latn (ODC-By 1.0, NL web prose)
  6. Natural + synthetic EN-in-NL code-switched sentences built exclusively from training sources

Outputs under tools/lm/work/neural/data/:
  - vocab.txt                  (V <= 54,800; 0..3 special tokens, 4..V-1 sorted by unsigned UTF-8 bytes)
  - unigram_counts.npy         (int64[V], training token frequencies for log-Q sampled softmax)
  - train_w8.u16               (N_short x 9 uint16 padded with 65535; exact BOS at pos 0)
  - train_w16.u16              (N_long x 17 uint16 padded with 65535; BOS-aligned + long-sentence tails)
  - stage2_tokens.u16 / .off   (held-out ~280k sentences for Stage 2 hybrid residual reranker fine-tuning)
  - val_tokens.u16 / .off      (held-out ~40k sentences for internal validation loss)
  - manifest.json              (source counts, vocab coverage on dev.jsonl, exclusion stats)
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import re
import sys
import time
import unicodedata
import urllib.request
import zlib
from collections import Counter

import numpy as np
import pyarrow.parquet as pq

_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
_REPO_ROOT = os.path.abspath(os.path.join(_LM_DIR, "..", ".."))
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from lmtool import count as lm_count  # noqa: E402
from lmtool import textnorm  # noqa: E402
from lmtool.binfmt import NgramModel  # noqa: E402
from lmtool.httpfile import HttpRangeFile  # noqa: E402
from neural.oknr import BOS_EN_ID, BOS_ID, BOS_NL_ID, SPECIAL_TOKENS, UNK_ID  # noqa: E402

PAD_ID = 65535

EN_BIN = os.path.join(_REPO_ROOT, "app", "src", "main", "assets", "ime", "dict", "ngram", "en.bin")
NL_BIN = os.path.join(_REPO_ROOT, "app", "src", "main", "assets", "ime", "dict", "ngram", "nl.bin")
DEV_JSONL = os.path.join(_REPO_ROOT, "tools", "kbbench", "corpus", "dev.jsonl")
TEST_JSONL = os.path.join(_REPO_ROOT, "tools", "kbbench", "corpus", "test.jsonl")

OPUS_URLS = {
    "en": "https://object.pouta.csc.fi/OPUS-OpenSubtitles/v2018/mono/en.txt.gz",
    "nl": "https://object.pouta.csc.fi/OPUS-OpenSubtitles/v2018/mono/nl.txt.gz",
}

FINEWEB_URLS = {
    "en": (
        "https://huggingface.co/datasets/HuggingFaceFW/fineweb/resolve/"
        "9bb295ddab0e05d785b879661af7260fed5140fc/sample/10BT/000_00000.parquet"
    ),
    "nl": (
        "https://huggingface.co/datasets/HuggingFaceFW/fineweb-2/resolve/"
        "af9c13333eb981300149d5ca60a8e9d659b276b9/data/nld_Latn/train/000_00000.parquet"
    ),
}

HF_PARQUET_URLS = {
    "oasst1": "https://huggingface.co/api/datasets/OpenAssistant/oasst1/parquet/default/train/0.parquet",
    "oasst2": "https://huggingface.co/api/datasets/OpenAssistant/oasst2/parquet/default/train/0.parquet",
    "nl_chat_86k": "https://huggingface.co/api/datasets/aacudad/86k_DUTCH_conversational/parquet/default/train/0.parquet",
    "nl_so_chat": "https://huggingface.co/api/datasets/BramVanroy/stackoverflow-chat-dutch/parquet/default/train_sft/0.parquet",
    "ultrachat_sft0": "https://huggingface.co/api/datasets/HuggingFaceH4/ultrachat_200k/parquet/default/train_sft/0.parquet",
    "ultrachat_gen0": "https://huggingface.co/api/datasets/HuggingFaceH4/ultrachat_200k/parquet/default/train_gen/0.parquet",
}

# Common subtitle OCR I->l errors
OCR_MAP_EN = {
    "l'm": "i'm", "l'll": "i'll", "l've": "i've", "l'd": "i'd",
    "lt's": "it's", "lf": "if", "ln": "in", "ls": "is", "lt": "it", "l": "i",
}
OCR_MAP_NL = {
    "lk": "ik", "ln": "in", "ls": "is", "lets": "iets", "lemand": "iemand", "lmmer": "immer",
}

_CODE_FENCE = re.compile(r"```.*?```", re.DOTALL)
_INLINE_CODE = re.compile(r"`[^`]{1,120}`")
_URL_RE = re.compile(r"https?://\S+|www\.\S+", re.IGNORECASE)
_MD_HEAD = re.compile(r"^\s*[#>*\-•]+\s*")


def is_clean_latin_word(w: str) -> bool:
    """Strictly accept Latin letters + internal apostrophes; reject Cyrillic/Greek/OCR homoglyphs."""
    if not w or len(w) > 40:
        return False
    b = w.encode("utf-8")
    if len(b) > 255:
        return False
    has_letter = False
    for ch in w:
        if ch == "'":
            continue
        cat = unicodedata.category(ch)
        if not cat.startswith("L"):
            return False
        name = unicodedata.name(ch, "")
        if "LATIN" not in name:
            return False
        has_letter = True
    return has_letter


def build_bilingual_vocab(
    en_model: NgramModel,
    nl_model: NgramModel,
    max_vocab: int = 54800,
    n_en: int = 29500,
    n_nl: int = 34000,
) -> tuple[list[str], dict[str, int], set[str], set[str]]:
    """Construct shared bilingual vocabulary V <= max_vocab from valid clean-Latin EN and NL words."""
    en_cands = [
        (float(en_model.uni[i]), en_model.words[i])
        for i in range(1, en_model.V)
        if en_model.valid[i] and is_clean_latin_word(en_model.words[i])
    ]
    nl_cands = [
        (float(nl_model.uni[i]), nl_model.words[i])
        for i in range(1, nl_model.V)
        if nl_model.valid[i] and is_clean_latin_word(nl_model.words[i])
    ]
    en_cands.sort(reverse=True)
    nl_cands.sort(reverse=True)

    # Adjust n_en/n_nl down proportionally if union exceeds max_vocab - 4
    cur_en, cur_nl = n_en, n_nl
    while True:
        s_en = {w for _, w in en_cands[:cur_en]}
        s_nl = {w for _, w in nl_cands[:cur_nl]}
        union = s_en | s_nl
        if len(union) + len(SPECIAL_TOKENS) <= max_vocab:
            break
        cur_en = int(cur_en * 0.985)
        cur_nl = int(cur_nl * 0.985)

    words_sorted = sorted(union, key=lambda w: w.encode("utf-8"))
    vocab = list(SPECIAL_TOKENS) + words_sorted
    w2i = {w: i for i, w in enumerate(vocab)}

    # Distinctive language sets (top 4000 exclusive/dominant words per language for natural code-switch detection)
    en_top = {w: lp for lp, w in en_cands[:12000]}
    nl_top = {w: lp for lp, w in nl_cands[:12000]}
    en_distinct = {w for w, lp in en_top.items() if lp > nl_top.get(w, -20.0) + 1.5 and len(w) >= 2}
    nl_distinct = {w for w, lp in nl_top.items() if lp > en_top.get(w, -20.0) + 1.5 and len(w) >= 2}
    return vocab, w2i, en_distinct, nl_distinct


def check_dev_coverage(w2i: dict[str, int]) -> dict[str, float]:
    rows = [json.loads(l) for l in open(DEV_JSONL, encoding="utf-8") if l.strip()]
    stats: dict[str, float] = {}
    tot_all = hit_all = 0
    for lang in ("en", "nl", "mix"):
        tot = hit = 0
        for r in rows:
            if r["lang"] != lang:
                continue
            for w in r["words"]:
                nw = textnorm.normalize_word(w)
                tot += 1
                if nw in w2i:
                    hit += 1
        stats[lang] = hit / max(tot, 1)
        tot_all += tot
        hit_all += hit
    stats["overall"] = hit_all / max(tot_all, 1)
    return stats


def download_file(url: str, dest: str, max_bytes: int | None = None) -> str:
    """Download URL to dest (with optional max_bytes prefix cap for huge gzip streams)."""
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    if os.path.exists(dest):
        cur = os.path.getsize(dest)
        if max_bytes is None and os.path.exists(dest + ".done"):
            return dest
        if max_bytes is not None and cur >= max_bytes:
            return dest
    req = urllib.request.Request(url, headers={"User-Agent": "ownkey-neural-prep/1.0"})
    if max_bytes is not None:
        req.add_header("Range", f"bytes=0-{max_bytes - 1}")
    tmp = dest + ".part"
    t0 = time.time()
    nbytes = 0
    with urllib.request.urlopen(req, timeout=60) as r, open(tmp, "wb") as out:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            out.write(chunk)
            nbytes += len(chunk)
            if max_bytes is not None and nbytes >= max_bytes:
                break
    os.replace(tmp, dest)
    if max_bytes is None:
        with open(dest + ".done", "w") as f:
            f.write("ok\n")
    dt = time.time() - t0
    print(f"  downloaded {os.path.basename(dest)}: {nbytes/1e6:.1f} MB in {dt:.1f}s ({nbytes/1e6/max(dt,0.1):.1f} MB/s)", flush=True)
    return dest


def strip_markdown_noise(text: str) -> str:
    text = _CODE_FENCE.sub(" ", text)
    text = _INLINE_CODE.sub(" ", text)
    text = _URL_RE.sub(" ", text)
    return text


def clean_and_encode_sentences(
    raw_lines: list[str],
    lang: str,
    subtitle: bool,
    w2i: dict[str, int],
    excl: set[str],
    *,
    min_words: int = 2,
    max_words: int = 40,
    min_iv_ratio: float = 0.85,
) -> tuple[list[list[int]], int, int]:
    """Tokenize, exclude dev/test sentences, filter noisy lines, and return encoded word-id lists."""
    ocr = OCR_MAP_EN if lang == "en" else OCR_MAP_NL
    get = w2i.get
    out: list[list[int]] = []
    excluded = 0
    ntok = 0

    for raw in raw_lines:
        if not raw or len(raw) > 4000:
            continue
        if not subtitle:
            raw = _MD_HEAD.sub("", raw)
            if len(raw) < 4:
                continue
        # Skip ALL-CAPS shouting
        up = sum(1 for c in raw if c.isupper())
        if up >= 6 and up > 2 * sum(1 for c in raw if c.islower()):
            continue

        segs = textnorm.segments_original_case(raw, lang, subtitle=subtitle)
        if not segs:
            continue
        segs_lower = [[t.lower() for t in s] for s in segs]

        # Exact-sentence exclusion check (both whole line and per segment)
        flat = lm_count.fold_text(" ".join(" ".join(s) for s in segs_lower))
        if flat in excl:
            excluded += 1
            continue

        for toks in segs_lower:
            if len(toks) < min_words or len(toks) > max_words:
                continue
            if subtitle:
                repaired = []
                for idx, t in enumerate(toks):
                    if t in ocr and (idx == 0 or t in ("l", "l'm", "l'll", "l've", "l'd")):
                        repaired.append(ocr[t])
                    else:
                        repaired.append(t)
                toks = repaired
            if len(segs_lower) > 1 and lm_count.fold_text(" ".join(toks)) in excl:
                excluded += 1
                continue
            ids = [get(t, UNK_ID) for t in toks]
            iv = sum(1 for i in ids if i != UNK_ID)
            if iv / len(ids) < min_iv_ratio:
                continue
            out.append(ids)
            ntok += len(ids)

    return out, ntok, excluded


def save_source_csr(path: str, sents: list[list[int]], meta: dict) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    total = sum(len(s) for s in sents)
    toks = np.empty(total, dtype=np.uint16)
    offs = np.empty(len(sents) + 1, dtype=np.uint64)
    pos = 0
    for i, s in enumerate(sents):
        offs[i] = pos
        n = len(s)
        toks[pos : pos + n] = s
        pos += n
    offs[len(sents)] = pos
    np.save(path + ".tok.npy", toks)
    np.save(path + ".off.npy", offs)
    with open(path + ".json", "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)


def load_source_csr(path: str) -> tuple[np.ndarray, np.ndarray, dict]:
    toks = np.load(path + ".tok.npy", mmap_mode="r")
    offs = np.load(path + ".off.npy", mmap_mode="r")
    meta = json.load(open(path + ".json", encoding="utf-8"))
    return toks, offs, meta


def prep_opensub(
    lang: str,
    dl_dir: str,
    src_cache: str,
    w2i: dict[str, int],
    excl: set[str],
    target_tokens: int,
    max_gz_mb: int = 120,
    every: int = 2,
) -> dict:
    if os.path.exists(src_cache + ".json"):
        _, _, meta = load_source_csr(src_cache)
        print(f"  [cache hit] opensub_{lang}: {meta['sentences']:,} sents, {meta['tokens']:,} tok", flush=True)
        return meta

    gz_path = os.path.join(dl_dir, f"{lang}.txt.gz")
    download_file(OPUS_URLS[lang], gz_path, max_bytes=max_gz_mb * 1024 * 1024)

    t0 = time.time()
    dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
    rem = b""
    batch: list[str] = []
    sents: list[list[int]] = []
    ntok = 0
    excluded = 0
    line_idx = 0

    with open(gz_path, "rb") as f:
        while ntok < target_tokens:
            chunk = f.read(1 << 20)
            if not chunk:
                break
            try:
                data = dec.decompress(chunk)
            except zlib.error:
                break
            lines = (rem + data).split(b"\n")
            rem = lines.pop()
            for raw_b in lines:
                line_idx += 1
                if line_idx % every != 0:
                    continue
                batch.append(raw_b.decode("utf-8", errors="replace"))
                if len(batch) >= 20000:
                    s_out, t_out, ex_out = clean_and_encode_sentences(
                        batch, lang, True, w2i, excl, min_words=2, max_words=32, min_iv_ratio=0.85
                    )
                    sents.extend(s_out)
                    ntok += t_out
                    excluded += ex_out
                    batch.clear()
                    if ntok >= target_tokens:
                        break
        if batch and ntok < target_tokens:
            s_out, t_out, ex_out = clean_and_encode_sentences(
                batch, lang, True, w2i, excl, min_words=2, max_words=32, min_iv_ratio=0.85
            )
            sents.extend(s_out)
            ntok += t_out
            excluded += ex_out

    meta = {
        "source": f"opensubtitles-v2018-{lang}",
        "lang": lang,
        "sentences": len(sents),
        "tokens": ntok,
        "excluded": excluded,
        "seconds": round(time.time() - t0, 1),
    }
    save_source_csr(src_cache, sents, meta)
    print(f"  [done] opensub_{lang}: {len(sents):,} sents, {ntok:,} tok, {excluded} excl ({meta['seconds']}s)", flush=True)
    return meta


def prep_oasst(
    dl_dir: str,
    src_cache_en: str,
    src_cache_nl: str,
    w2i: dict[str, int],
    excl: set[str],
) -> tuple[dict, dict]:
    if os.path.exists(src_cache_en + ".json") and os.path.exists(src_cache_nl + ".json"):
        _, _, men = load_source_csr(src_cache_en)
        _, _, mnl = load_source_csr(src_cache_nl)
        print(f"  [cache hit] oasst: en={men['tokens']:,} tok, nl={mnl['tokens']:,} tok", flush=True)
        return men, mnl

    t0 = time.time()
    en_lines: list[str] = []
    nl_lines: list[str] = []
    for name in ("oasst1", "oasst2"):
        p = download_file(HF_PARQUET_URLS[name], os.path.join(dl_dir, f"{name}.parquet"))
        tbl = pq.read_table(p, columns=["text", "lang", "role", "deleted"])
        texts = tbl.column("text").to_pylist()
        langs = tbl.column("lang").to_pylist()
        roles = tbl.column("role").to_pylist()
        deleted = tbl.column("deleted").to_pylist()
        for txt, lg, role, dele in zip(texts, langs, roles, deleted):
            if dele or not txt or lg not in ("en", "nl"):
                continue
            cleaned = strip_markdown_noise(txt)
            paras = [ln.strip() for ln in cleaned.split("\n") if ln.strip()]
            reps = 3 if role == "prompter" else 1
            target = en_lines if lg == "en" else nl_lines
            for _ in range(reps):
                target.extend(paras)

    s_en, t_en, ex_en = clean_and_encode_sentences(en_lines, "en", False, w2i, excl, min_words=2, max_words=38, min_iv_ratio=0.88)
    s_nl, t_nl, ex_nl = clean_and_encode_sentences(nl_lines, "nl", False, w2i, excl, min_words=2, max_words=38, min_iv_ratio=0.88)
    dt = round(time.time() - t0, 1)
    men = {"source": "oasst1+oasst2-en", "lang": "en", "sentences": len(s_en), "tokens": t_en, "excluded": ex_en, "seconds": dt}
    mnl = {"source": "oasst1+oasst2-nl", "lang": "nl", "sentences": len(s_nl), "tokens": t_nl, "excluded": ex_nl, "seconds": dt}
    save_source_csr(src_cache_en, s_en, men)
    save_source_csr(src_cache_nl, s_nl, mnl)
    print(f"  [done] oasst: en={t_en:,} tok ({len(s_en):,} sents), nl={t_nl:,} tok ({len(s_nl):,} sents) ({dt}s)", flush=True)
    return men, mnl


def prep_nl_chat(
    dl_dir: str,
    src_cache: str,
    w2i: dict[str, int],
    excl: set[str],
    target_tokens: int = 16_000_000,
) -> dict:
    if os.path.exists(src_cache + ".json"):
        _, _, meta = load_source_csr(src_cache)
        print(f"  [cache hit] nl_chat: {meta['sentences']:,} sents, {meta['tokens']:,} tok", flush=True)
        return meta

    t0 = time.time()
    sents: list[list[int]] = []
    ntok = 0
    excluded = 0

    for name, col in (("nl_so_chat", "messages"), ("nl_chat_86k", "conversations")):
        p = download_file(HF_PARQUET_URLS[name], os.path.join(dl_dir, f"{name}.parquet"))
        pf = pq.ParquetFile(p)
        for rg in range(pf.metadata.num_row_groups):
            if ntok >= target_tokens:
                break
            tbl = pf.read_row_group(rg, columns=[col])
            lines: list[str] = []
            for conv in tbl.column(col).to_pylist():
                if not conv:
                    continue
                for msg in conv:
                    if not isinstance(msg, dict):
                        continue
                    txt = msg.get("content") or ""
                    if not txt:
                        continue
                    role = msg.get("role", "")
                    cleaned = strip_markdown_noise(txt)
                    paras = [ln.strip() for ln in cleaned.split("\n") if ln.strip()]
                    reps = 2 if role == "user" else 1
                    for _ in range(reps):
                        lines.extend(paras)
            s_out, t_out, ex_out = clean_and_encode_sentences(
                lines, "nl", False, w2i, excl, min_words=2, max_words=38, min_iv_ratio=0.88
            )
            sents.extend(s_out)
            ntok += t_out
            excluded += ex_out

    meta = {
        "source": "nl_chat_86k+stackoverflow_nl",
        "lang": "nl",
        "sentences": len(sents),
        "tokens": ntok,
        "excluded": excluded,
        "seconds": round(time.time() - t0, 1),
    }
    save_source_csr(src_cache, sents, meta)
    print(f"  [done] nl_chat: {len(sents):,} sents, {ntok:,} tok, {excluded} excl ({meta['seconds']}s)", flush=True)
    return meta


def prep_ultrachat_en(
    dl_dir: str,
    src_cache: str,
    w2i: dict[str, int],
    excl: set[str],
    target_tokens: int = 14_000_000,
) -> dict:
    if os.path.exists(src_cache + ".json"):
        _, _, meta = load_source_csr(src_cache)
        print(f"  [cache hit] ultrachat_en: {meta['sentences']:,} sents, {meta['tokens']:,} tok", flush=True)
        return meta

    t0 = time.time()
    sents: list[list[int]] = []
    ntok = 0
    excluded = 0

    for name in ("ultrachat_sft0", "ultrachat_gen0"):
        if ntok >= target_tokens:
            break
        f = HttpRangeFile(HF_PARQUET_URLS[name])
        pf = pq.ParquetFile(f)
        n_rg = pf.metadata.num_row_groups
        stride = max(1, n_rg // 60)
        for rg in range(0, n_rg, stride):
            if ntok >= target_tokens:
                break
            tbl = pf.read_row_group(rg, columns=["messages"])
            lines: list[str] = []
            for conv in tbl.column("messages").to_pylist():
                if not conv:
                    continue
                for msg in conv:
                    if not isinstance(msg, dict):
                        continue
                    txt = msg.get("content") or ""
                    if not txt:
                        continue
                    role = msg.get("role", "")
                    cleaned = strip_markdown_noise(txt)
                    paras = [ln.strip() for ln in cleaned.split("\n") if ln.strip()]
                    reps = 2 if role == "user" else 1
                    for _ in range(reps):
                        lines.extend(paras)
            s_out, t_out, ex_out = clean_and_encode_sentences(
                lines, "en", False, w2i, excl, min_words=2, max_words=38, min_iv_ratio=0.90
            )
            sents.extend(s_out)
            ntok += t_out
            excluded += ex_out

    meta = {
        "source": "ultrachat_200k-en",
        "lang": "en",
        "sentences": len(sents),
        "tokens": ntok,
        "excluded": excluded,
        "seconds": round(time.time() - t0, 1),
    }
    save_source_csr(src_cache, sents, meta)
    print(f"  [done] ultrachat_en: {len(sents):,} sents, {ntok:,} tok, {excluded} excl ({meta['seconds']}s)", flush=True)
    return meta


def prep_fineweb(
    lang: str,
    src_cache: str,
    w2i: dict[str, int],
    excl: set[str],
    target_tokens: int,
    rg_stride: int,
) -> dict:
    if os.path.exists(src_cache + ".json"):
        _, _, meta = load_source_csr(src_cache)
        print(f"  [cache hit] fineweb_{lang}: {meta['sentences']:,} sents, {meta['tokens']:,} tok", flush=True)
        return meta

    t0 = time.time()
    url = FINEWEB_URLS[lang]
    f = HttpRangeFile(url)
    pf = pq.ParquetFile(f)
    n_rg = pf.metadata.num_row_groups
    # Build interleaved row-group order so we sample broadly across the whole shard
    picked: list[int] = []
    for offset in range(rg_stride):
        for rg in range(offset, n_rg, rg_stride):
            picked.append(rg)

    sents: list[list[int]] = []
    ntok = 0
    excluded = 0
    ndocs = 0

    for rg in picked:
        if ntok >= target_tokens:
            break
        tbl = pf.read_row_group(rg, columns=["text"])
        docs = tbl.column("text").to_pylist()
        lines: list[str] = []
        for d in docs:
            if not d:
                continue
            for p in d.split("\n"):
                p = p.strip()
                if 10 <= len(p) <= 2000:
                    lines.append(p)
        s_out, t_out, ex_out = clean_and_encode_sentences(
            lines, lang, False, w2i, excl, min_words=3, max_words=40, min_iv_ratio=0.90
        )
        sents.extend(s_out)
        ntok += t_out
        excluded += ex_out
        ndocs += len(docs)
        if ndocs % 5000 < len(docs):
            print(
                f"    fineweb_{lang}: {ndocs:,} docs, {ntok/1e6:.1f}M/{target_tokens/1e6:.1f}M tok, "
                f"{f.bytes_fetched/1e6:.0f} MB, {time.time()-t0:.0f}s",
                flush=True,
            )

    meta = {
        "source": "fineweb" if lang == "en" else "fineweb-2",
        "lang": lang,
        "documents": ndocs,
        "sentences": len(sents),
        "tokens": ntok,
        "excluded": excluded,
        "bytes_fetched": f.bytes_fetched,
        "seconds": round(time.time() - t0, 1),
    }
    save_source_csr(src_cache, sents, meta)
    print(f"  [done] fineweb_{lang}: {len(sents):,} sents, {ntok:,} tok ({meta['seconds']}s)", flush=True)
    return meta


def build_codeswitch_sentences(
    nl_sources: list[str],
    en_sources: list[str],
    vocab: list[str],
    w2i: dict[str, int],
    en_distinct: set[str],
    nl_distinct: set[str],
    excl: set[str],
    target_tokens: int = 6_000_000,
    seed: int = 42,
) -> tuple[list[list[int]], dict]:
    """Mine naturally code-switched NL+EN sentences from NL training sources + build clean clause-switched pairs."""
    rng = np.random.default_rng(seed)
    en_dist_ids = np.zeros(len(vocab), dtype=np.bool_)
    nl_dist_ids = np.zeros(len(vocab), dtype=np.bool_)
    for w in en_distinct:
        if w in w2i:
            en_dist_ids[w2i[w]] = True
    for w in nl_distinct:
        if w in w2i:
            nl_dist_ids[w2i[w]] = True

    natural_cs: list[list[int]] = []
    nl_short_clauses: list[list[int]] = []
    en_short_clauses: list[list[int]] = []

    for sp in nl_sources:
        toks, offs, _ = load_source_csr(sp)
        n = len(offs) - 1
        for i in range(n):
            s = toks[int(offs[i]) : int(offs[i + 1])]
            L = len(s)
            if L < 4 or L > 32:
                continue
            n_nl = int(nl_dist_ids[s].sum())
            n_en = int(en_dist_ids[s].sum())
            if n_nl >= 2 and n_en >= 1 and n_nl >= n_en:
                natural_cs.append(s.tolist())
            elif n_nl >= 2 and n_en == 0 and 3 <= L <= 10 and len(nl_short_clauses) < 250_000:
                if i % 7 == 0:
                    nl_short_clauses.append(s.tolist())

    for sp in en_sources:
        toks, offs, _ = load_source_csr(sp)
        n = len(offs) - 1
        for i in range(n):
            if len(en_short_clauses) >= 250_000:
                break
            if i % 9 != 0:
                continue
            s = toks[int(offs[i]) : int(offs[i + 1])]
            L = len(s)
            if 3 <= L <= 10:
                if int(en_dist_ids[s].sum()) >= 2:
                    en_short_clauses.append(s.tolist())

    # Assemble MIX corpus: upsample natural NL+EN sentences (up to ~65% of target) + clean clause switches (~35%)
    out: list[list[int]] = []
    ntok = 0
    if natural_cs:
        rng.shuffle(natural_cs)
        nat_cap = int(target_tokens * 0.65)
        for rep in range(3):
            for s in natural_cs:
                if ntok >= nat_cap:
                    break
                out.append(s)
                ntok += len(s)
            if ntok >= nat_cap:
                break

    # Clean clause switches at natural Dutch/English connectors
    connectors_nl = [w2i[w] for w in ("maar", "dus", "want", "en", "of", "als", "omdat") if w in w2i]
    connectors_en = [w2i[w] for w in ("but", "so", "and", "or", "if", "because") if w in w2i]
    synth_count = 0
    if nl_short_clauses and en_short_clauses:
        n_nl_c = len(nl_short_clauses)
        n_en_c = len(en_short_clauses)
        while ntok < target_tokens and synth_count < 350_000:
            nl_c = nl_short_clauses[int(rng.integers(0, n_nl_c))]
            en_c = en_short_clauses[int(rng.integers(0, n_en_c))]
            mode = int(rng.integers(0, 3))
            if mode == 0:
                conn = connectors_nl[int(rng.integers(0, len(connectors_nl)))]
                comb = nl_c + [conn] + en_c
            elif mode == 1:
                comb = nl_c + en_c
            else:
                conn = connectors_en[int(rng.integers(0, len(connectors_en)))]
                comb = en_c + [conn] + nl_c
            if len(comb) > 24:
                comb = comb[:24]
            # Strict exclusion check on synthetic combinations too
            folded = lm_count.fold_text(" ".join(vocab[idx] for idx in comb))
            if folded in excl:
                continue
            out.append(comb)
            ntok += len(comb)
            synth_count += 1

    meta = {
        "natural_cs_unique": len(natural_cs),
        "total_mix_sentences": len(out),
        "synthetic_cs_sentences": synth_count,
        "total_mix_tokens": ntok,
    }
    print(f"  [done] codeswitch: natural_uniq={len(natural_cs):,}, synth={synth_count:,}, total_tok={ntok:,}", flush=True)
    return out, meta


def pack_training_shards(
    data_dir: str,
    en_sources: list[str],
    nl_sources: list[str],
    mix_sents: list[list[int]],
    V: int,
    seed: int = 20261216,
) -> dict:
    """Split into train / stage2_pool / val and pack exact-BOS length-bucketed uint16 shards."""
    rng = np.random.default_rng(seed)

    # Collect (lang_code, sent_list) with BOS assignment:
    # lang_code: 0=en, 1=nl, 2=mix
    all_en: list[np.ndarray] = []
    all_nl: list[np.ndarray] = []
    for sp in en_sources:
        toks, offs, _ = load_source_csr(sp)
        for i in range(len(offs) - 1):
            all_en.append(np.asarray(toks[int(offs[i]) : int(offs[i + 1])], dtype=np.uint16))
    for sp in nl_sources:
        toks, offs, _ = load_source_csr(sp)
        for i in range(len(offs) - 1):
            all_nl.append(np.asarray(toks[int(offs[i]) : int(offs[i + 1])], dtype=np.uint16))

    all_mix = [np.asarray(s, dtype=np.uint16) for s in mix_sents]

    print(
        f"  Collected sentences: EN={len(all_en):,}, NL={len(all_nl):,}, MIX={len(all_mix):,}",
        flush=True,
    )

    # Deterministic shuffle within each language group before splitting train / stage2 / val
    def split_group(items: list[np.ndarray], n_val: int, n_stage2: int):
        idx = rng.permutation(len(items))
        val_part = [items[i] for i in idx[:n_val]]
        s2_part = [items[i] for i in idx[n_val : n_val + n_stage2]]
        tr_part = [items[i] for i in idx[n_val + n_stage2 :]]
        return tr_part, s2_part, val_part

    tr_en, s2_en, val_en = split_group(all_en, n_val=15000, n_stage2=120000)
    tr_nl, s2_nl, val_nl = split_group(all_nl, n_val=15000, n_stage2=120000)
    tr_mix, s2_mix, val_mix = split_group(all_mix, n_val=5000, n_stage2=35000)
    del all_en, all_nl, all_mix

    # Save Stage 2 pool and Val pool as compact CSR (with BOS token already prepended!)
    def write_csr_with_bos(prefix: str, en_s, nl_s, mix_s):
        tagged: list[tuple[int, np.ndarray]] = []
        for s in en_s:
            tagged.append((BOS_EN_ID, s))
        for s in nl_s:
            tagged.append((BOS_NL_ID, s))
        for s in mix_s:
            bos = BOS_ID if rng.random() < 0.6 else BOS_NL_ID
            tagged.append((bos, s))
        order = rng.permutation(len(tagged))
        total = sum(len(tagged[i][1]) + 1 for i in order)
        toks = np.empty(total, dtype=np.uint16)
        offs = np.empty(len(order) + 1, dtype=np.uint64)
        langs = np.empty(len(order), dtype=np.uint8)  # 0=en, 1=nl, 2=mix
        pos = 0
        for out_i, src_i in enumerate(order):
            bos, arr = tagged[src_i]
            offs[out_i] = pos
            toks[pos] = bos
            toks[pos + 1 : pos + 1 + len(arr)] = arr
            pos += 1 + len(arr)
            langs[out_i] = 0 if bos == BOS_EN_ID else (1 if src_i < len(en_s) + len(nl_s) else 2)
        offs[len(order)] = pos
        np.save(os.path.join(data_dir, f"{prefix}_tokens.npy"), toks)
        np.save(os.path.join(data_dir, f"{prefix}_offsets.npy"), offs)
        np.save(os.path.join(data_dir, f"{prefix}_langs.npy"), langs)
        return len(order), int(total - len(order))

    n_s2, tok_s2 = write_csr_with_bos("stage2", s2_en, s2_nl, s2_mix)
    n_val, tok_val = write_csr_with_bos("val", val_en, val_nl, val_mix)
    del s2_en, s2_nl, s2_mix, val_en, val_nl, val_mix

    # Build Stage 1 training buckets:
    # - w8:  rows of width 9  (ctx <= 8, i.e. 1..8 target words, exact BOS at col 0)
    # - w16: rows of width 17 (ctx <= 16, i.e. 9..16 target words with BOS at col 0, PLUS tail windows of >16-word sents)
    uni_counts = np.zeros(V, dtype=np.int64)
    rows_w8: list[np.ndarray] = []
    rows_w16: list[np.ndarray] = []

    def emit_group(sents: list[np.ndarray], bos_primary: int, generic_prob: float):
        nonlocal uni_counts
        # Pre-allocate chunks for speed
        b8 = np.full((100_000, 9), PAD_ID, dtype=np.uint16)
        b16 = np.full((100_000, 17), PAD_ID, dtype=np.uint16)
        i8 = i16 = 0
        r_vals = rng.random(len(sents))

        for idx, s in enumerate(sents):
            L = len(s)
            if L < 1:
                continue
            uni_counts += np.bincount(s, minlength=V)
            bos = BOS_ID if r_vals[idx] < generic_prob else bos_primary
            if L <= 8:
                b8[i8, 0] = bos
                b8[i8, 1 : 1 + L] = s
                i8 += 1
                if i8 == len(b8):
                    rows_w8.append(b8.copy())
                    b8.fill(PAD_ID)
                    i8 = 0
            else:
                take = min(L, 16)
                b16[i16, 0] = bos
                b16[i16, 1 : 1 + take] = s[:take]
                i16 += 1
                if i16 == len(b16):
                    rows_w16.append(b16.copy())
                    b16.fill(PAD_ID)
                    i16 = 0
                # For long sentences (> 16 words), also add sliding tail window (no BOS) so posEmb handles truncated contexts
                if L > 16:
                    tail = s[-17:] if L >= 17 else s
                    tlen = len(tail)
                    b16[i16, :tlen] = tail
                    i16 += 1
                    if i16 == len(b16):
                        rows_w16.append(b16.copy())
                        b16.fill(PAD_ID)
                        i16 = 0
        if i8 > 0:
            rows_w8.append(b8[:i8].copy())
        if i16 > 0:
            rows_w16.append(b16[:i16].copy())

    emit_group(tr_en, BOS_EN_ID, generic_prob=0.15)
    emit_group(tr_nl, BOS_NL_ID, generic_prob=0.15)
    emit_group(tr_mix, BOS_NL_ID, generic_prob=0.50)
    del tr_en, tr_nl, tr_mix

    arr_w8 = np.concatenate(rows_w8, axis=0)
    arr_w16 = np.concatenate(rows_w16, axis=0)
    del rows_w8, rows_w16

    # Shuffle globally across languages & sources
    perm8 = rng.permutation(len(arr_w8))
    arr_w8 = arr_w8[perm8]
    del perm8
    perm16 = rng.permutation(len(arr_w16))
    arr_w16 = arr_w16[perm16]
    del perm16

    np.save(os.path.join(data_dir, "train_w8.npy"), arr_w8)
    np.save(os.path.join(data_dir, "train_w16.npy"), arr_w16)
    np.save(os.path.join(data_dir, "unigram_counts.npy"), uni_counts)

    # Count non-pad target tokens
    tok_w8 = int((arr_w8[:, 1:] != PAD_ID).sum())
    tok_w16 = int((arr_w16[:, 1:] != PAD_ID).sum())
    return {
        "train_w8_rows": int(len(arr_w8)),
        "train_w8_tokens": tok_w8,
        "train_w16_rows": int(len(arr_w16)),
        "train_w16_tokens": tok_w16,
        "train_total_tokens": tok_w8 + tok_w16,
        "stage2_sentences": n_s2,
        "stage2_tokens": tok_s2,
        "val_sentences": n_val,
        "val_tokens": tok_val,
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", default=os.path.join(_LM_DIR, "work"))
    ap.add_argument("--max-vocab", type=int, default=54800)
    ap.add_argument("--opensub-mb", type=int, default=120)
    ap.add_argument("--opensub-tokens", type=int, default=18_000_000)
    ap.add_argument("--fineweb-en-tokens", type=int, default=20_000_000)
    ap.add_argument("--fineweb-nl-tokens", type=int, default=24_000_000)
    ap.add_argument("--ultrachat-tokens", type=int, default=14_000_000)
    ap.add_argument("--nl-chat-tokens", type=int, default=16_000_000)
    ap.add_argument("--mix-tokens", type=int, default=6_000_000)
    args = ap.parse_args()

    t0 = time.time()
    neural_dir = os.path.join(args.work_dir, "neural")
    data_dir = os.path.join(neural_dir, "data")
    src_dir = os.path.join(neural_dir, "sources")
    dl_hf = os.path.join(neural_dir, "downloads")
    dl_opus = os.path.join(args.work_dir, "download", "opensubtitles-v2018")
    os.makedirs(data_dir, exist_ok=True)
    os.makedirs(src_dir, exist_ok=True)
    os.makedirs(dl_hf, exist_ok=True)
    os.makedirs(dl_opus, exist_ok=True)

    print("1. Loading n-gram models & building bilingual vocabulary...", flush=True)
    en_model = NgramModel.load(EN_BIN)
    nl_model = NgramModel.load(NL_BIN)
    vocab, w2i, en_distinct, nl_distinct = build_bilingual_vocab(en_model, nl_model, max_vocab=args.max_vocab)
    del en_model, nl_model
    cov = check_dev_coverage(w2i)
    print(
        f"   Vocab V={len(vocab):,} | dev.jsonl coverage: "
        f"en={100*cov['en']:.2f}%, nl={100*cov['nl']:.2f}%, mix={100*cov['mix']:.2f}%, overall={100*cov['overall']:.2f}%",
        flush=True,
    )
    assert cov["overall"] >= 0.985, f"Overall dev coverage {cov['overall']:.4f} < 0.985"

    with open(os.path.join(data_dir, "vocab.txt"), "w", encoding="utf-8") as f:
        for w in vocab:
            f.write(w + "\n")

    print("2. Loading strict exact-sentence exclusions (dev.jsonl + test.jsonl)...", flush=True)
    excl = lm_count.load_exclusions([DEV_JSONL, TEST_JSONL])
    print(f"   Loaded {len(excl):,} excluded folded sentences.", flush=True)

    print("3. Downloading & preparing balanced EN + NL sources in parallel...", flush=True)
    paths = {
        "opensub_en": os.path.join(src_dir, "opensub_en"),
        "opensub_nl": os.path.join(src_dir, "opensub_nl"),
        "oasst_en": os.path.join(src_dir, "oasst_en"),
        "oasst_nl": os.path.join(src_dir, "oasst_nl"),
        "ultrachat_en": os.path.join(src_dir, "ultrachat_en"),
        "nl_chat": os.path.join(src_dir, "nl_chat"),
        "fineweb_en": os.path.join(src_dir, "fineweb_en"),
        "fineweb_nl": os.path.join(src_dir, "fineweb_nl"),
    }

    source_metas: dict[str, dict] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        futs = {
            "opensub_en": ex.submit(
                prep_opensub, "en", dl_opus, paths["opensub_en"], w2i, excl, args.opensub_tokens, args.opensub_mb, 2
            ),
            "opensub_nl": ex.submit(
                prep_opensub, "nl", dl_opus, paths["opensub_nl"], w2i, excl, args.opensub_tokens, args.opensub_mb, 2
            ),
            "oasst": ex.submit(
                prep_oasst, dl_hf, paths["oasst_en"], paths["oasst_nl"], w2i, excl
            ),
            "nl_chat": ex.submit(
                prep_nl_chat, dl_hf, paths["nl_chat"], w2i, excl, args.nl_chat_tokens
            ),
            "ultrachat_en": ex.submit(
                prep_ultrachat_en, dl_hf, paths["ultrachat_en"], w2i, excl, args.ultrachat_tokens
            ),
            "fineweb_en": ex.submit(
                prep_fineweb, "en", paths["fineweb_en"], w2i, excl, args.fineweb_en_tokens, 11
            ),
            "fineweb_nl": ex.submit(
                prep_fineweb, "nl", paths["fineweb_nl"], w2i, excl, args.fineweb_nl_tokens, 29
            ),
        }
        for key, fut in futs.items():
            res = fut.result()
            if key == "oasst":
                source_metas["oasst_en"], source_metas["oasst_nl"] = res
            else:
                source_metas[key] = res

    en_src_list = [paths["opensub_en"], paths["oasst_en"], paths["ultrachat_en"], paths["fineweb_en"]]
    nl_src_list = [paths["opensub_nl"], paths["oasst_nl"], paths["nl_chat"], paths["fineweb_nl"]]

    print("4. Building natural + synthetic NL<->EN code-switching pool...", flush=True)
    mix_sents, cs_meta = build_codeswitch_sentences(
        nl_src_list, en_src_list, vocab, w2i, en_distinct, nl_distinct, excl, target_tokens=args.mix_tokens
    )

    print("5. Packing exact-BOS length-bucketed uint16 training shards + Stage 2 & Val pools...", flush=True)
    pack_meta = pack_training_shards(data_dir, en_src_list, nl_src_list, mix_sents, len(vocab))

    manifest = {
        "vocab_size": len(vocab),
        "dev_coverage": {k: round(v, 5) for k, v in cov.items()},
        "excluded_benchmark_sentences": len(excl),
        "sources": source_metas,
        "codeswitch": cs_meta,
        "packed": pack_meta,
        "total_seconds": round(time.time() - t0, 1),
    }
    with open(os.path.join(data_dir, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
    print(f"\nDONE in {manifest['total_seconds']}s! Summary:\n{json.dumps(manifest, indent=2)}", flush=True)


if __name__ == "__main__":
    main()
