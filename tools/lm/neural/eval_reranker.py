"""Fast, exact hybrid evaluation of OKNR neural reranker (FP32 PyTorch or INT8 OKNR v1 .bin)
over Ownkey NgramModel (en.bin / nl.bin) on tools/kbbench/corpus/dev.jsonl.

STRICT RULE: Never evaluates on test.jsonl.

Reports per language (en, nl, mix):
  - Baseline NgramModel Top-1, Top-3, MRR@3, BOS Top-3, Mid Top-3, 1c-R3, 2c-R3, 3c-R3, Clean KSR
  - Hybrid Reranker metrics across (beta_next, beta_compl) sweeps:
      score(c) = logP_ngram(c) + beta * logit_neural(h, c)
  - Side-by-side INT8 OKNR v1 vs FP32 parity report when both are provided.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
import time
from dataclasses import dataclass
from typing import Any

import numpy as np
import torch

_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
_REPO_ROOT = os.path.abspath(os.path.join(_LM_DIR, "..", ".."))
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from lmtool import textnorm  # noqa: E402
from lmtool.binfmt import NgramModel  # noqa: E402
from neural.model import OknrTorchModel  # noqa: E402
from neural.oknr import BOS_EN_ID, BOS_ID, BOS_NL_ID, OknrModel, UNK_ID  # noqa: E402

EN_BIN = os.path.join(_REPO_ROOT, "app", "src", "main", "assets", "ime", "dict", "ngram", "en.bin")
NL_BIN = os.path.join(_REPO_ROOT, "app", "src", "main", "assets", "ime", "dict", "ngram", "nl.bin")
DEV_JSONL = os.path.join(_REPO_ROOT, "tools", "kbbench", "corpus", "dev.jsonl")


@dataclass
class PosEvalRecord:
    sent_id: str
    pos: int
    target_folded: str
    target_len: int
    ctx_words: list[str]  # normalized context words before pos (no BOS)
    bos_mode: str         # "en", "nl", or "mix"
    nw_cands: list[tuple[str, str, float]]               # (folded, surface, logp_ngram)
    comp_cands: dict[int, list[tuple[str, str, float]]]  # plen -> [(folded, surface, logp_ngram)]


def _merge_mixture_cands(
    m_pri: NgramModel,
    p1_pri: int,
    p2_pri: int,
    raw_pri: list[tuple[int, float]],
    m_sec: NgramModel,
    p1_sec: int,
    p2_sec: int,
    raw_sec: list[tuple[int, float]],
    w_pri: float = 0.85,
    limit: int = 80,
) -> list[tuple[str, str, float]]:
    """Merge primary (NL) + secondary (EN) candidate lists using exact log-mixture log(w*P_a + (1-w)*P_b)."""
    lw1 = math.log(w_pri)
    lw2 = math.log(1.0 - w_pri)
    by_fold: dict[str, tuple[str, float]] = {}

    # Collect unique candidate surfaces from both lists
    cand_surfs: dict[str, str] = {}
    pri_lps: dict[str, float] = {}
    sec_lps: dict[str, float] = {}

    for cid, lp in raw_pri:
        surf = m_pri.word(cid)
        f = textnorm.fold(surf)
        if f not in pri_lps or lp > pri_lps[f]:
            pri_lps[f] = float(lp)
            cand_surfs.setdefault(f, surf)
    for cid, lp in raw_sec:
        surf = m_sec.word(cid)
        f = textnorm.fold(surf)
        if f not in sec_lps or lp > sec_lps[f]:
            sec_lps[f] = float(lp)
            cand_surfs.setdefault(f, surf)

    for f, surf in cand_surfs.items():
        lp1 = pri_lps.get(f)
        if lp1 is None:
            id1 = m_pri.word_id(surf)
            lp1 = m_pri.logprob(id1, p1_pri, p2_pri) if id1 > 0 else -18.0
        lp2 = sec_lps.get(f)
        if lp2 is None:
            id2 = m_sec.word_id(surf)
            lp2 = m_sec.logprob(id2, p1_sec, p2_sec) if id2 > 0 else -18.0
        v1 = lw1 + lp1
        v2 = lw2 + lp2
        mix_lp = max(v1, v2) + math.log1p(math.exp(-abs(v1 - v2)))
        by_fold[f] = (surf, mix_lp)

    items = [(f, surf, lp) for f, (surf, lp) in by_fold.items()]
    items.sort(key=lambda x: -x[2])
    return items[:limit]


class DevEvalCache:
    """Precomputed NgramModel top-64 next-word & top-32 prefix completion candidates for dev.jsonl."""

    def __init__(
        self,
        dev_path: str = DEV_JSONL,
        en_bin: str = EN_BIN,
        nl_bin: str = NL_BIN,
        k_next: int = 64,
        k_compl: int = 32,
        mix_nl_weight: float = 0.85,
    ):
        if os.path.basename(dev_path) == "test.jsonl":
            raise ValueError("Refusing to evaluate on test.jsonl!")
        self.en_model = NgramModel.load(en_bin)
        self.nl_model = NgramModel.load(nl_bin)
        rows = [json.loads(l) for l in open(dev_path, encoding="utf-8") if l.strip()]

        self.records: dict[str, list[PosEvalRecord]] = {"en": [], "nl": [], "mix": []}
        for r in rows:
            lang = r["lang"]
            if lang not in self.records:
                continue
            words = [textnorm.normalize_word(w) for w in r["words"]]
            fwords = [textnorm.fold(w) for w in words]
            if lang == "en":
                m = self.en_model
                ids = [m.word_id(w) for w in words]
                for i, w in enumerate(words):
                    p1 = ids[i - 1] if i >= 1 else 0
                    p2 = (ids[i - 2] if i >= 2 else 0) if i >= 1 else -1
                    nw = self._dedup_single(m, m.top_next(p1, p2, k_next))
                    target = fwords[i]
                    comps = {}
                    for plen in range(1, len(target)):
                        lim = k_compl if plen <= 2 else 16
                        comps[plen] = self._dedup_single(m, m.top_completions(target[:plen], p1, p2, lim))
                    self.records["en"].append(PosEvalRecord(r["id"], i, target, len(target), words[:i], "en", nw, comps))
            elif lang == "nl":
                m = self.nl_model
                ids = [m.word_id(w) for w in words]
                for i, w in enumerate(words):
                    p1 = ids[i - 1] if i >= 1 else 0
                    p2 = (ids[i - 2] if i >= 2 else 0) if i >= 1 else -1
                    nw = self._dedup_single(m, m.top_next(p1, p2, k_next))
                    target = fwords[i]
                    comps = {}
                    for plen in range(1, len(target)):
                        lim = k_compl if plen <= 2 else 16
                        comps[plen] = self._dedup_single(m, m.top_completions(target[:plen], p1, p2, lim))
                    self.records["nl"].append(PosEvalRecord(r["id"], i, target, len(target), words[:i], "nl", nw, comps))
            else:
                m_nl, m_en = self.nl_model, self.en_model
                ids_nl = [m_nl.word_id(w) for w in words]
                ids_en = [m_en.word_id(w) for w in words]
                for i, w in enumerate(words):
                    p1_nl = ids_nl[i - 1] if i >= 1 else 0
                    p2_nl = (ids_nl[i - 2] if i >= 2 else 0) if i >= 1 else -1
                    p1_en = ids_en[i - 1] if i >= 1 else 0
                    p2_en = (ids_en[i - 2] if i >= 2 else 0) if i >= 1 else -1
                    nw = _merge_mixture_cands(
                        m_nl, p1_nl, p2_nl, m_nl.top_next(p1_nl, p2_nl, k_next),
                        m_en, p1_en, p2_en, m_en.top_next(p1_en, p2_en, 24),
                        w_pri=mix_nl_weight, limit=k_next + 16,
                    )
                    target = fwords[i]
                    comps = {}
                    for plen in range(1, len(target)):
                        lim = k_compl if plen <= 2 else 16
                        comps[plen] = _merge_mixture_cands(
                            m_nl, p1_nl, p2_nl, m_nl.top_completions(target[:plen], p1_nl, p2_nl, lim),
                            m_en, p1_en, p2_en, m_en.top_completions(target[:plen], p1_en, p2_en, lim),
                            w_pri=mix_nl_weight, limit=lim + 8,
                        )
                    self.records["mix"].append(PosEvalRecord(r["id"], i, target, len(target), words[:i], "mix", nw, comps))

    @staticmethod
    def _dedup_single(m: NgramModel, raw: list[tuple[int, float]]) -> list[tuple[str, str, float]]:
        seen: set[str] = set()
        out: list[tuple[str, str, float]] = []
        for cid, lp in raw:
            surf = m.word(cid)
            f = textnorm.fold(surf)
            if f not in seen:
                seen.add(f)
                out.append((f, surf, float(lp)))
        return out


def _bos_for_lang(lang: str, mix_bos: int = BOS_ID) -> int:
    if lang == "en":
        return BOS_EN_ID
    if lang == "nl":
        return BOS_NL_ID
    return mix_bos


def _build_ctx_ids(ctx_words: list[str], bos_id: int, lookup_fn, max_ctx: int) -> list[int]:
    ids = [bos_id] + [lookup_fn(w) for w in ctx_words]
    if len(ids) > max_ctx:
        ids = ids[-max_ctx:]
    return ids


@torch.no_grad()
def score_records_torch(
    cache: DevEvalCache,
    model: OknrTorchModel,
    w2i: dict[str, int],
    langs: tuple[str, ...] = ("en", "nl", "mix"),
    mix_bos: int = BOS_ID,
) -> dict[str, list[tuple[PosEvalRecord, list[tuple[str, float, float, bool]], dict[int, list[tuple[str, float, float, bool]]]]]]:
    """Fast batched FP32 PyTorch scoring over all dev.jsonl candidate lists."""
    model.eval()
    emb_w = model.emb.weight.detach().float()
    emb_b = model.out_bias.weight.detach().float().squeeze(-1)
    T_max = model.max_ctx
    lookup = lambda w: w2i.get(w, UNK_ID)

    out: dict[str, list] = {}
    for lang in langs:
        recs = cache.records[lang]
        bos_id = _bos_for_lang(lang, mix_bos)
        # Group by context length for exact batched forward passes (zero padding mismatch)
        by_len: dict[int, list[int]] = {}
        ctxs: list[list[int]] = []
        for idx, rec in enumerate(recs):
            c = _build_ctx_ids(rec.ctx_words, bos_id, lookup, T_max)
            ctxs.append(c)
            by_len.setdefault(len(c), []).append(idx)

        h_all = torch.empty((len(recs), model.d_model), dtype=torch.float32)
        for slen, idxs in by_len.items():
            inp = torch.tensor([ctxs[i] for i in idxs], dtype=torch.long)
            h_seq = model.forward_hidden(inp)  # [B, slen, D]
            h_all[idxs] = h_seq[:, -1, :].float()

        scored_lang = []
        for idx, rec in enumerate(recs):
            h = h_all[idx]  # [D]
            nw_scored = _score_cand_list_torch(h, rec.nw_cands, lookup, emb_w, emb_b)
            comp_scored = {
                plen: _score_cand_list_torch(h, clist, lookup, emb_w, emb_b)
                for plen, clist in rec.comp_cands.items()
            }
            scored_lang.append((rec, nw_scored, comp_scored))
        out[lang] = scored_lang
    return out


def _score_cand_list_torch(
    h: torch.Tensor,
    cands: list[tuple[str, str, float]],
    lookup,
    emb_w: torch.Tensor,
    emb_b: torch.Tensor,
) -> list[tuple[str, float, float, bool]]:
    if not cands:
        return []
    tids = [lookup(surf) for _, surf, _ in cands]
    tid_t = torch.tensor(tids, dtype=torch.long)
    logits = (emb_w[tid_t] @ h + emb_b[tid_t]).tolist()
    return [
        (f, lp, float(lg), tid != UNK_ID)
        for (f, _, lp), tid, lg in zip(cands, tids, logits)
    ]


def score_records_oknr(
    cache: DevEvalCache,
    oknr: OknrModel,
    langs: tuple[str, ...] = ("en", "nl", "mix"),
    mix_bos: int = BOS_ID,
) -> dict[str, list]:
    """Exact INT8 OKNR v1 scoring via pure-NumPy reference reader OknrModel."""
    T_max = oknr.header.max_ctx
    lookup = oknr.lookup

    out: dict[str, list] = {}
    for lang in langs:
        recs = cache.records[lang]
        bos_id = _bos_for_lang(lang, mix_bos)
        scored_lang = []
        for rec in recs:
            ctx = _build_ctx_ids(rec.ctx_words, bos_id, lookup, T_max)
            h = oknr.forward_hidden(ctx)
            nw_scored = _score_cand_list_oknr(h, rec.nw_cands, oknr)
            comp_scored = {
                plen: _score_cand_list_oknr(h, clist, oknr)
                for plen, clist in rec.comp_cands.items()
            }
            scored_lang.append((rec, nw_scored, comp_scored))
        out[lang] = scored_lang
    return out


def _score_cand_list_oknr(
    h: np.ndarray,
    cands: list[tuple[str, str, float]],
    oknr: OknrModel,
) -> list[tuple[str, float, float, bool]]:
    if not cands:
        return []
    tids = [oknr.lookup(surf) for _, surf, _ in cands]
    logits = oknr.score_candidates(h, tids).tolist()
    return [
        (f, lp, float(lg), tid != UNK_ID)
        for (f, _, lp), tid, lg in zip(cands, tids, logits)
    ]


def _rerank_top3(
    cands: list[tuple[str, float, float, bool]],
    beta: float,
    oov_mode: str = "min",
    norm_mode: str = "raw",
) -> list[str]:
    """Rerank candidates using score = logP_ngram + beta * neural_term and return top-3 folded words."""
    if not cands:
        return []
    if beta == 0.0:
        return [c[0] for c in cands[:3]]

    iv_logits = [c[2] for c in cands if c[3]]
    if not iv_logits:
        return [c[0] for c in cands[:3]]

    if norm_mode == "logsoftmax":
        m = max(iv_logits)
        lse = m + math.log(sum(math.exp(v - m) for v in iv_logits))
        shift = lse
    elif norm_mode == "centered":
        shift = sum(iv_logits) / len(iv_logits)
    else:
        shift = 0.0

    if oov_mode == "min":
        oov_val = min(iv_logits) - shift
    elif oov_mode == "mean":
        oov_val = (sum(iv_logits) / len(iv_logits)) - shift
    else:
        oov_val = 0.0

    scored = []
    for idx, (f, lp, lg, is_iv) in enumerate(cands):
        nterm = (lg - shift) if is_iv else oov_val
        scored.append((lp + beta * nterm, -idx, f))
    scored.sort(reverse=True)
    return [x[2] for x in scored[:3]]


def compute_metrics(
    scored_records: list,
    beta_next: float,
    beta_compl: float,
    oov_mode: str = "min",
    norm_mode: str = "raw",
) -> dict[str, Any]:
    """Compute exact eval.py-compatible Top-1, Top-3, MRR@3, BOS/Mid Top-3, 1c/2c/3c-R3, and Clean KSR."""
    n = top1 = top3 = 0
    mrr3 = 0.0
    bos_n = bos_t1 = bos_t3 = 0
    mid_n = mid_t3 = 0
    taps = taps_without = 0
    comp = {1: [0, 0], 2: [0, 0], 3: [0, 0]}

    for rec, nw_s, comp_s in scored_records:
        target = rec.target_folded
        L = rec.target_len
        t3_nw = _rerank_top3(nw_s, beta_next, oov_mode=oov_mode, norm_mode=norm_mode)
        h1 = bool(t3_nw) and t3_nw[0] == target
        h3 = target in t3_nw

        n += 1
        top1 += int(h1)
        top3 += int(h3)
        if h3:
            mrr3 += 1.0 / (t3_nw.index(target) + 1)
        if rec.pos == 0:
            bos_n += 1
            bos_t1 += int(h1)
            bos_t3 += int(h3)
        else:
            mid_n += 1
            mid_t3 += int(h3)

        taps_without += L + 1
        hits = {0: h3}

        def hit_at(k: int) -> bool:
            if k not in hits:
                clist = comp_s.get(k, [])
                t3_c = _rerank_top3(clist, beta_compl, oov_mode=oov_mode, norm_mode=norm_mode)
                hits[k] = target in t3_c
            return hits[k]

        cost = L + 1
        for k in range(0, L):
            if hit_at(k):
                cost = k + 1
                break
        for k in (1, 2, 3):
            if L > k:
                comp[k][0] += 1
                comp[k][1] += int(hit_at(k))
        taps += cost

    return {
        "words": n,
        "top1": round(top1 / max(n, 1), 4),
        "top3": round(top3 / max(n, 1), 4),
        "mrr3": round(mrr3 / max(n, 1), 4),
        "bos_top1": round(bos_t1 / max(bos_n, 1), 4),
        "bos_top3": round(bos_t3 / max(bos_n, 1), 4),
        "mid_top3": round(mid_t3 / max(mid_n, 1), 4),
        "c1_r3": round(comp[1][1] / max(comp[1][0], 1), 4),
        "c2_r3": round(comp[2][1] / max(comp[2][0], 1), 4),
        "c3_r3": round(comp[3][1] / max(comp[3][0], 1), 4),
        "ksr": round(1.0 - taps / max(taps_without, 1), 4),
    }


def sweep_betas(
    scored_by_lang: dict[str, list],
    betas_next: tuple[float, ...] = (0.0, 0.25, 0.4, 0.55, 0.7, 0.85, 1.0, 1.25, 1.5, 2.0),
    betas_compl: tuple[float, ...] = (0.0, 0.25, 0.4, 0.55, 0.7, 0.85, 1.0, 1.25),
    oov_mode: str = "min",
    norm_mode: str = "raw",
) -> dict[str, Any]:
    """Find best shared (beta_next, beta_compl) across EN/NL/MIX and report per-language metrics."""
    # First find best beta_next by average Top-3 across EN/NL/MIX
    best_bn = 0.0
    best_t3_avg = -1.0
    bn_table = {}
    for bn in betas_next:
        per_lang = {lg: compute_metrics(scored_by_lang[lg], bn, 0.0, oov_mode, norm_mode) for lg in scored_by_lang}
        avg_t3 = sum(per_lang[lg]["top3"] for lg in per_lang) / len(per_lang)
        bn_table[bn] = per_lang
        if avg_t3 > best_t3_avg:
            best_t3_avg = avg_t3
            best_bn = bn

    # Next find best beta_compl holding best_bn fixed, maximizing average KSR
    best_bc = 0.0
    best_ksr_avg = -1.0
    best_res = None
    for bc in betas_compl:
        per_lang = {lg: compute_metrics(scored_by_lang[lg], best_bn, bc, oov_mode, norm_mode) for lg in scored_by_lang}
        avg_ksr = sum(per_lang[lg]["ksr"] for lg in per_lang) / len(per_lang)
        if avg_ksr > best_ksr_avg:
            best_ksr_avg = avg_ksr
            best_bc = bc
            best_res = per_lang

    baseline = {lg: compute_metrics(scored_by_lang[lg], 0.0, 0.0, oov_mode, norm_mode) for lg in scored_by_lang}
    return {
        "best_beta_next": best_bn,
        "best_beta_compl": best_bc,
        "oov_mode": oov_mode,
        "norm_mode": norm_mode,
        "baseline": baseline,
        "best": best_res,
    }


def format_summary(res: dict[str, Any], label: str = "") -> str:
    bn = res["best_beta_next"]
    bc = res["best_beta_compl"]
    lines = [f"=== {label} (beta_next={bn}, beta_compl={bc}, oov={res['oov_mode']}, norm={res['norm_mode']}) ==="]
    lines.append(
        f"  {'Lang':4s} | {'Top-1':>6s} {'Top-3':>6s} {'dTop3':>7s} {'MRR@3':>6s} | "
        f"{'bosT3':>6s} {'midT3':>6s} | {'1c-R3':>6s} {'2c-R3':>6s} | {'KSR':>6s} {'dKSR':>7s}"
    )
    for lg in ("en", "nl", "mix"):
        if lg not in res["best"]:
            continue
        b = res["baseline"][lg]
        m = res["best"][lg]
        lines.append(
            f"  {lg.upper():4s} | {100*m['top1']:5.2f}% {100*m['top3']:5.2f}% {100*(m['top3']-b['top3']):+6.2f}% {m['mrr3']:6.4f} | "
            f"{100*m['bos_top3']:5.2f}% {100*m['mid_top3']:5.2f}% | "
            f"{100*m['c1_r3']:5.2f}% {100*m['c2_r3']:5.2f}% | "
            f"{100*m['ksr']:5.2f}% {100*(m['ksr']-b['ksr']):+6.2f}%"
        )
    return "\n".join(lines)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--oknr", default=None, help="Path to INT8 OKNR v1 .bin file")
    ap.add_argument("--ckpt", default=None, help="Path to FP32 PyTorch checkpoint .pt file")
    ap.add_argument("--vocab", default=None, help="Path to vocab.txt (required with --ckpt)")
    ap.add_argument("--dev", default=DEV_JSONL)
    ap.add_argument("--oov-mode", choices=["min", "mean", "zero"], default="min")
    ap.add_argument("--norm-mode", choices=["raw", "centered", "logsoftmax"], default="raw")
    ap.add_argument("--mix-bos", choices=["bos", "bos_nl"], default="bos")
    ap.add_argument("--json-out", default=None)
    args = ap.parse_args()

    if not args.oknr and not args.ckpt:
        ap.error("Provide --oknr and/or --ckpt")

    mix_bos = BOS_ID if args.mix_bos == "bos" else BOS_NL_ID
    t0 = time.time()
    cache = DevEvalCache(args.dev)
    print(f"Loaded DevEvalCache in {time.time() - t0:.1f}s", flush=True)

    report: dict[str, Any] = {}
    if args.ckpt:
        model, _ = OknrTorchModel.from_checkpoint(args.ckpt)
        if args.vocab:
            vocab = [l.rstrip("\n") for l in open(args.vocab, encoding="utf-8")]
        elif args.oknr:
            with OknrModel(args.oknr) as m:
                vocab = m.vocab
        else:
            ap.error("Provide --vocab with --ckpt")
        w2i = {w: i for i, w in enumerate(vocab)}
        t1 = time.time()
        scored_fp32 = score_records_torch(cache, model, w2i, mix_bos=mix_bos)
        res_fp32 = sweep_betas(scored_fp32, oov_mode=args.oov_mode, norm_mode=args.norm_mode)
        print(format_summary(res_fp32, f"FP32 ({os.path.basename(args.ckpt)}, {time.time()-t1:.1f}s)"), flush=True)
        report["fp32"] = res_fp32

    if args.oknr:
        t1 = time.time()
        with OknrModel(args.oknr) as oknr:
            scored_int8 = score_records_oknr(cache, oknr, mix_bos=mix_bos)
            file_bytes = oknr.header.total_bytes
        res_int8 = sweep_betas(scored_int8, oov_mode=args.oov_mode, norm_mode=args.norm_mode)
        print(format_summary(res_int8, f"INT8 OKNR v1 ({file_bytes/1e6:.2f} MB, {time.time()-t1:.1f}s)"), flush=True)
        report["int8"] = res_int8
        report["bytes"] = file_bytes

    if args.ckpt and args.oknr:
        # Exact INT8 vs FP32 parity at INT8's best (beta_next, beta_compl)
        bn = report["int8"]["best_beta_next"]
        bc = report["int8"]["best_beta_compl"]
        print(f"\n=== INT8 vs FP32 PARITY AT beta_next={bn}, beta_compl={bc} ===")
        parity = {}
        for lg in ("en", "nl", "mix"):
            m_fp = compute_metrics(scored_fp32[lg], bn, bc, args.oov_mode, args.norm_mode)
            m_q8 = compute_metrics(scored_int8[lg], bn, bc, args.oov_mode, args.norm_mode)
            dt3 = 100 * (m_q8["top3"] - m_fp["top3"])
            dksr = 100 * (m_q8["ksr"] - m_fp["ksr"])
            print(
                f"  {lg.upper():4s}: FP32 Top3={100*m_fp['top3']:.2f}% KSR={100*m_fp['ksr']:.2f}% | "
                f"INT8 Top3={100*m_q8['top3']:.2f}% KSR={100*m_q8['ksr']:.2f}% | "
                f"delta Top3={dt3:+.2f}% KSR={dksr:+.2f}%"
            )
            parity[lg] = {"fp32": m_fp, "int8": m_q8, "delta_top3": round(dt3, 3), "delta_ksr": round(dksr, 3)}
        report["parity"] = parity

    if args.json_out:
        os.makedirs(os.path.dirname(os.path.abspath(args.json_out)), exist_ok=True)
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(report, f, indent=2)


if __name__ == "__main__":
    main()
