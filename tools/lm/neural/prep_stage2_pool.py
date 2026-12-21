"""Curate a balanced, everyday conversational+web Stage 2 sentence pool (EN + NL + MIX).

Adds ~35k clean everyday English dialogue sentences from allenai/soda (CC-BY 4.0, strictly
excluding dev.jsonl and test.jsonl) and balances the held-out stage2_tokens.npy pool so
Stage 2 residual fine-tuning & Teacher KD are not dominated by short movie subtitles.
"""

from __future__ import annotations

import json
import os
import sys
import time
import urllib.request

import numpy as np
import pyarrow.parquet as pq

_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from lmtool import count as lm_count  # noqa: E402
from lmtool.httpfile import HttpRangeFile  # noqa: E402
from neural.oknr import BOS_EN_ID, BOS_ID, BOS_NL_ID  # noqa: E402
from neural.prepare_data import (  # noqa: E402
    DEV_JSONL,
    TEST_JSONL,
    clean_and_encode_sentences,
    load_source_csr,
    save_source_csr,
)


def fetch_soda_en(src_cache: str, w2i: dict[str, int], excl: set[str], target_sents: int = 120_000) -> dict:
    if os.path.exists(src_cache + ".json"):
        _, _, meta = load_source_csr(src_cache)
        print(f"  [cache hit] soda_en: {meta['sentences']:,} sents, {meta['tokens']:,} tok", flush=True)
        return meta

    t0 = time.time()
    from neural.prepare_data import download_file
    dl_dir = os.path.join(os.path.dirname(os.path.dirname(src_cache)), "downloads")
    with urllib.request.urlopen("https://huggingface.co/api/datasets/allenai/soda/parquet", timeout=15) as r:
        url = json.loads(r.read().decode())["default"]["validation"][0]
    p = download_file(url, os.path.join(dl_dir, "soda_val.parquet"))
    pf = pq.ParquetFile(p)
    n_rg = pf.metadata.num_row_groups
    stride = max(1, n_rg // 60)

    sents: list[list[int]] = []
    ntok = 0
    excluded = 0
    for rg in range(0, n_rg, stride):
        if len(sents) >= target_sents:
            break
        tbl = pf.read_row_group(rg, columns=["dialogue"])
        lines: list[str] = []
        for dial in tbl.column("dialogue").to_pylist():
            if not dial:
                continue
            for turn in dial:
                if turn and isinstance(turn, str):
                    lines.append(turn)
        s_out, t_out, ex_out = clean_and_encode_sentences(
            lines, "en", False, w2i, excl, min_words=3, max_words=32, min_iv_ratio=0.92
        )
        sents.extend(s_out)
        ntok += t_out
        excluded += ex_out
        if len(sents) % 25000 < len(s_out):
            print(
                f"    soda_en: {len(sents):,}/{target_sents:,} sents, {ntok/1e6:.2f}M tok ({time.time()-t0:.0f}s)",
                flush=True,
            )

    sents = sents[:target_sents]
    ntok = sum(len(s) for s in sents)
    meta = {
        "source": "allenai/soda (CC-BY-4.0)",
        "lang": "en",
        "sentences": len(sents),
        "tokens": ntok,
        "excluded": excluded,
        "seconds": round(time.time() - t0, 1),
    }
    save_source_csr(src_cache, sents, meta)
    print(f"  [done] soda_en: {len(sents):,} sents, {ntok:,} tok, {excluded} excl ({meta['seconds']}s)", flush=True)
    return meta


def main() -> None:
    work_dir = os.path.join(_LM_DIR, "work")
    data_dir = os.path.join(work_dir, "neural", "data")
    src_dir = os.path.join(work_dir, "neural", "sources")

    vocab = [l.rstrip("\n") for l in open(os.path.join(data_dir, "vocab.txt"), encoding="utf-8")]
    w2i = {w: i for i, w in enumerate(vocab)}
    excl = lm_count.load_exclusions([DEV_JSONL, TEST_JSONL])

    soda_cache = os.path.join(src_dir, "soda_en")
    fetch_soda_en(soda_cache, w2i, excl, target_sents=120_000)

    # Curate balanced Stage 2 pool:
    # - 45k allenai/soda everyday EN dialogue + 50k held-out stage2 EN (prioritizing longer chat/web sents)
    # - 95k held-out stage2 NL (prioritizing longer nl_chat/fineweb sents over short movie subtitles)
    # - 35k held-out stage2 MIX (all of them!)
    rng = np.random.default_rng(20261217)
    s2_toks = np.load(os.path.join(data_dir, "stage2_tokens.npy"), mmap_mode="r")
    s2_offs = np.load(os.path.join(data_dir, "stage2_offsets.npy"), mmap_mode="r")
    s2_langs = np.load(os.path.join(data_dir, "stage2_langs.npy"))
    s2_lens = np.diff(s2_offs).astype(np.int64) - 1  # exclude BOS

    soda_toks, soda_offs, _ = load_source_csr(soda_cache)
    n_soda = len(soda_offs) - 1
    soda_perm = rng.permutation(n_soda)[:45000]

    def select_balanced(lang_code: int, n_long: int, n_short: int) -> np.ndarray:
        long_idx = np.flatnonzero((s2_langs == lang_code) & (s2_lens >= 8))
        short_idx = np.flatnonzero((s2_langs == lang_code) & (s2_lens < 8))
        rng.shuffle(long_idx)
        rng.shuffle(short_idx)
        picked = np.concatenate([long_idx[:n_long], short_idx[:n_short]])
        return picked

    en_idx = select_balanced(0, n_long=35000, n_short=15000)
    nl_idx = select_balanced(1, n_long=65000, n_short=30000)
    mix_idx = np.flatnonzero(s2_langs == 2)

    items: list[tuple[int, np.ndarray]] = []  # (lang_code, tokens_with_bos)
    for si in soda_perm:
        arr = np.asarray(soda_toks[int(soda_offs[si]) : int(soda_offs[si + 1])], dtype=np.uint16)
        bos = BOS_ID if rng.random() < 0.12 else BOS_EN_ID
        full = np.empty(len(arr) + 1, dtype=np.uint16)
        full[0] = bos
        full[1:] = arr
        items.append((0, full))

    for lg, idxs in ((0, en_idx), (1, nl_idx), (2, mix_idx)):
        for i in idxs:
            arr = np.array(s2_toks[int(s2_offs[i]) : int(s2_offs[i + 1])], dtype=np.uint16)
            items.append((lg, arr))

    order = rng.permutation(len(items))
    total = sum(len(items[i][1]) for i in order)
    out_toks = np.empty(total, dtype=np.uint16)
    out_offs = np.empty(len(order) + 1, dtype=np.uint64)
    out_langs = np.empty(len(order), dtype=np.uint8)
    pos = 0
    for out_i, src_i in enumerate(order):
        lg, arr = items[src_i]
        out_offs[out_i] = pos
        out_toks[pos : pos + len(arr)] = arr
        pos += len(arr)
        out_langs[out_i] = lg
    out_offs[len(order)] = pos

    # Overwrite stage2_tokens/offsets/langs? Keep backups and write stage2_curated_*
    np.save(os.path.join(data_dir, "stage2_curated_tokens.npy"), out_toks)
    np.save(os.path.join(data_dir, "stage2_curated_offsets.npy"), out_offs)
    np.save(os.path.join(data_dir, "stage2_curated_langs.npy"), out_langs)
    print(
        f"Saved curated Stage 2 pool: {len(order):,} sents ({total - len(order):,} tokens) | "
        f"EN={len(soda_perm)+len(en_idx):,} (45k SODA + 50k chat/web/sub), NL={len(nl_idx):,}, MIX={len(mix_idx):,}",
        flush=True,
    )


if __name__ == "__main__":
    main()
