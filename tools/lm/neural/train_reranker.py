"""2-Stage Training Pipeline for Ownkey OKNR v1 Bilingual Neural Reranker.

Stages:
  --stage 1      : Full-vocab pretraining with exact Horvitz-Thompson log-Q shared sampled softmax,
                   bfloat16 autocast on AVX-512, bucketed exact-BOS batches, SparseAdam + AdamW.
  --stage 2-prep : Precompute exact NgramModel (en.bin/nl.bin) top-64 next-word & top-32 1-char
                   completion candidates on strictly held-out stage2_tokens.npy (zero dev/test leakage).
  --stage 2      : Direct listwise hybrid residual reranker fine-tuning:
                     score(c_k) = logP_ngram(c_k) + beta * logit_neural(h, c_k)
                   with auxiliary full-vocab calibration loss and optional STE INT8 QAT.
  --stage export : Export best checkpoint to INT8 OKNR v1 binary (tools/lm/work/neural/reranker.bin)
                   and verify full dev.jsonl INT8 vs FP32 parity.
"""

from __future__ import annotations

import argparse
import json
import math
import multiprocessing as mp
import os
import sys
import time
from typing import Any

import numpy as np
import torch
import torch.nn.functional as F

_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
_REPO_ROOT = os.path.abspath(os.path.join(_LM_DIR, "..", ".."))
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from lmtool import textnorm  # noqa: E402
from lmtool.binfmt import NgramModel  # noqa: E402
from neural.eval_reranker import (  # noqa: E402
    DEV_JSONL,
    EN_BIN,
    NL_BIN,
    DevEvalCache,
    _merge_mixture_cands,
    compute_metrics,
    format_summary,
    score_records_oknr,
    score_records_torch,
    sweep_betas,
)
from neural.model import OknrTorchModel  # noqa: E402
from neural.oknr import BOS_EN_ID, BOS_ID, BOS_NL_ID, OknrModel, UNK_ID  # noqa: E402

PAD_ID = 65535


class AliasSampler:
    """O(1) vectorized Walker-Vose alias table for fast unigram^0.75 negative sampling."""

    def __init__(self, probs: np.ndarray, seed: int = 12345):
        p = np.asarray(probs, dtype=np.float64)
        p = p / p.sum()
        n = len(p)
        scaled = p * n
        small = []
        large = []
        for i, v in enumerate(scaled):
            (small if v < 1.0 else large).append(i)
        prob = np.zeros(n, dtype=np.float64)
        alias = np.zeros(n, dtype=np.int64)
        while small and large:
            s = small.pop()
            l = large.pop()
            prob[s] = scaled[s]
            alias[s] = l
            scaled[l] = (scaled[l] + scaled[s]) - 1.0
            (small if scaled[l] < 1.0 else large).append(l)
        for i in large + small:
            prob[i] = 1.0
            alias[i] = i
        self.n = n
        self.prob = prob
        self.alias = alias
        self.rng = np.random.default_rng(seed)

    def sample(self, k: int) -> np.ndarray:
        idx = self.rng.integers(0, self.n, size=k)
        u = self.rng.random(size=k)
        return np.where(u < self.prob[idx], idx, self.alias[idx])


def load_vocab(data_dir: str) -> tuple[list[str], dict[str, int]]:
    vocab = [l.rstrip("\n") for l in open(os.path.join(data_dir, "vocab.txt"), encoding="utf-8")]
    return vocab, {w: i for i, w in enumerate(vocab)}


def cosine_lr(step: int, warmup: int, total_steps: int, max_lr: float, min_lr: float) -> float:
    if step < warmup:
        return max_lr * (step + 1) / max(warmup, 1)
    if step >= total_steps:
        return min_lr
    prog = (step - warmup) / max(total_steps - warmup, 1)
    return min_lr + 0.5 * (max_lr - min_lr) * (1.0 + math.cos(math.pi * prog))


@torch.no_grad()
def eval_val_nll(
    model: OknrTorchModel,
    val_toks: np.ndarray,
    val_offs: np.ndarray,
    p_uni: torch.Tensor,
    q_neg: torch.Tensor,
    sampler: AliasSampler,
    max_sents: int = 4000,
) -> float:
    """Quick internal validation sampled-softmax loss on held-out val_tokens."""
    model.eval()
    n = min(max_sents, len(val_offs) - 1)
    rows = np.full((n, 17), PAD_ID, dtype=np.int64)
    for i in range(n):
        s = val_toks[int(val_offs[i]) : int(val_offs[i + 1])]
        take = min(len(s), 17)
        rows[i, :take] = s[:take]
    loss_sum = 0.0
    tok_sum = 0
    for start in range(0, n, 128):
        chunk = torch.from_numpy(rows[start : start + 128])
        x = chunk[:, :16].clone()
        y = chunk[:, 1:17]
        valid = (y != PAD_ID) & (y >= 4)
        x[x == PAD_ID] = UNK_ID
        if not valid.any():
            continue
        with torch.amp.autocast("cpu", dtype=torch.bfloat16):
            h = model.forward_hidden(x)
        h_f = h[valid].float()
        y_f = y[valid]
        neg = torch.from_numpy(sampler.sample(1024))
        loss = model.shared_sampled_softmax_loss(h_f, y_f, neg, p_uni, q_neg)
        nt = int(y_f.numel())
        loss_sum += float(loss.item()) * nt
        tok_sum += nt
    model.train()
    return loss_sum / max(tok_sum, 1)


def run_stage1(args: argparse.Namespace) -> None:
    torch.set_num_threads(args.threads)
    data_dir = os.path.join(args.work_dir, "neural", "data")
    ckpt_dir = os.path.join(args.work_dir, "neural", "ckpts")
    os.makedirs(ckpt_dir, exist_ok=True)

    vocab, w2i = load_vocab(data_dir)
    V = len(vocab)
    uni_counts = np.load(os.path.join(data_dir, "unigram_counts.npy")).astype(np.float64)
    uni_counts[:4] = 0.0
    p_uni_np = np.zeros(V, dtype=np.float64)
    p_uni_np[4:] = np.maximum(uni_counts[4:], 1.0)
    p_uni_np[4:] /= p_uni_np[4:].sum()

    q_neg_np = np.zeros(V, dtype=np.float64)
    q_neg_np[4:] = np.power(np.maximum(uni_counts[4:], 1.0), 0.75)
    q_neg_np[4:] /= q_neg_np[4:].sum()

    sampler = AliasSampler(q_neg_np, seed=args.seed)
    p_uni = torch.from_numpy(p_uni_np.astype(np.float32))
    q_neg = torch.from_numpy(q_neg_np.astype(np.float32))

    arr_w8 = np.load(os.path.join(data_dir, "train_w8.npy"), mmap_mode="r")
    arr_w16 = np.load(os.path.join(data_dir, "train_w16.npy"), mmap_mode="r")
    soda_w8_path = os.path.join(data_dir, "train_w8_soda.npy")
    soda_w16_path = os.path.join(data_dir, "train_w16_soda.npy")
    arr_w8_soda = np.load(soda_w8_path, mmap_mode="r") if (args.soda_prob > 0 and os.path.exists(soda_w8_path)) else None
    arr_w16_soda = np.load(soda_w16_path, mmap_mode="r") if (args.soda_prob > 0 and os.path.exists(soda_w16_path)) else None
    val_toks = np.load(os.path.join(data_dir, "val_tokens.npy"), mmap_mode="r")
    val_offs = np.load(os.path.join(data_dir, "val_offsets.npy"), mmap_mode="r")

    print(
        f"[Stage 1] V={V:,}, D={args.d_model}, L={args.n_layers}, H={args.n_heads}, F={args.ffn_dim}, T={args.max_ctx} | "
        f"w8={len(arr_w8):,} rows, w16={len(arr_w16):,} rows, threads={args.threads}",
        flush=True,
    )

    model = OknrTorchModel(
        vocab_size=V,
        d_model=args.d_model,
        n_layers=args.n_layers,
        n_heads=args.n_heads,
        ffn_dim=args.ffn_dim,
        max_ctx=args.max_ctx,
        dropout=args.dropout,
        sparse_emb=True,
    )
    model.init_bias_from_counts(uni_counts)

    start_step = 0
    tokens_seen = 0
    best_score = -1.0
    if args.resume and os.path.exists(args.resume):
        ckpt = torch.load(args.resume, map_location="cpu", weights_only=True)
        model.load_state_dict(ckpt["state_dict"])
        model.set_dropout(args.dropout)
        start_step = 0 if args.reset_schedule else int(ckpt.get("step", 0))
        tokens_seen = int(ckpt.get("tokens", 0))
        best_score = float(ckpt.get("best_score", -1.0))
        print(
            f"  Resumed from {args.resume} (reset_sched={args.reset_schedule}, start_step={start_step}, "
            f"tokens={tokens_seen/1e6:.1f}M, best_score={best_score:.4f}, dropout={args.dropout}, soda_prob={args.soda_prob})",
            flush=True,
        )

    sparse_params = [model.emb.weight, model.out_bias.weight]
    dense_params = [p for n, p in model.named_parameters() if not n.startswith(("emb.", "out_bias."))]
    opt_s = torch.optim.SparseAdam(sparse_params, lr=args.lr_emb)
    opt_d = torch.optim.AdamW(dense_params, lr=args.lr_core, weight_decay=args.weight_decay)

    dev_cache = DevEvalCache(DEV_JSONL)

    # Plan total batches per epoch
    b8 = args.batch_w8
    b16 = args.batch_w16
    n_batches_8 = len(arr_w8) // b8
    n_batches_16 = len(arr_w16) // b16
    steps_per_epoch = n_batches_8 + n_batches_16
    total_steps = args.max_steps if args.max_steps > 0 else int(round(steps_per_epoch * args.epochs))
    print(
        f"  batches/epoch: w8={n_batches_8:,} (B={b8}) + w16={n_batches_16:,} (B={b16}) = {steps_per_epoch:,} | "
        f"target total_steps={total_steps:,}",
        flush=True,
    )

    rng = np.random.default_rng(args.seed + start_step)
    step = start_step
    t_start = time.time()
    t_log = t_start
    tok_since_log = 0
    loss_ema = None
    history: list[dict[str, Any]] = []

    def do_eval(cur_step: int, tag: str) -> None:
        nonlocal best_score
        t_e = time.time()
        val_nll = eval_val_nll(model, val_toks, val_offs, p_uni, q_neg, sampler)
        scored = score_records_torch(dev_cache, model, w2i, mix_bos=BOS_ID)
        res = sweep_betas(scored, oov_mode="min", norm_mode="raw")
        en_m = res["best"]["en"]
        nl_m = res["best"]["nl"]
        mx_m = res["best"]["mix"]
        mean_t3 = (en_m["top3"] + nl_m["top3"] + mx_m["top3"]) / 3.0
        mean_ksr = (en_m["ksr"] + nl_m["ksr"] + mx_m["ksr"]) / 3.0
        composite = 0.5 * mean_t3 + 0.5 * mean_ksr
        dt_e = time.time() - t_e
        print(
            f"\n[Eval {tag} step={cur_step:,} tok={tokens_seen/1e6:.1f}M val_loss={val_nll:.3f} ({dt_e:.1f}s)]\n"
            + format_summary(res, f"Stage1 {tag}"),
            flush=True,
        )
        rec = {
            "step": cur_step,
            "tokens": tokens_seen,
            "val_loss": round(val_nll, 4),
            "beta_next": res["best_beta_next"],
            "beta_compl": res["best_beta_compl"],
            "en": en_m,
            "nl": nl_m,
            "mix": mx_m,
            "composite": round(composite, 5),
            "elapsed_s": round(time.time() - t_start, 1),
        }
        history.append(rec)
        with open(os.path.join(ckpt_dir, "stage1_history.json"), "w", encoding="utf-8") as f:
            json.dump(history, f, indent=2)

        payload = {
            "config": model.config_dict(),
            "state_dict": model.state_dict(),
            "step": cur_step,
            "tokens": tokens_seen,
            "best_score": max(best_score, composite),
            "eval": rec,
        }
        torch.save(payload, os.path.join(ckpt_dir, "last_stage1.pt"))
        if composite > best_score:
            best_score = composite
            payload["best_score"] = best_score
            torch.save(payload, os.path.join(ckpt_dir, "best_stage1.pt"))
            print(f"  *** New best Stage 1 checkpoint! composite={best_score:.5f} ***\n", flush=True)
        model.train()

    model.train()
    epoch = 0
    while step < total_steps:
        epoch += 1
        # Build interleaved schedule of (is_w16, batch_idx) for this epoch
        order8 = rng.permutation(n_batches_8)
        order16 = rng.permutation(n_batches_16)
        schedule = np.empty((steps_per_epoch, 2), dtype=np.int64)
        schedule[:n_batches_8, 0] = 0
        schedule[:n_batches_8, 1] = order8
        schedule[n_batches_8:, 0] = 1
        schedule[n_batches_8:, 1] = order16
        schedule = schedule[rng.permutation(steps_per_epoch)]

        for is_w16, bidx in schedule:
            if step >= total_steps:
                break
            use_soda = (arr_w8_soda is not None) and (rng.random() < args.soda_prob)
            if is_w16 == 0:
                if use_soda:
                    sb = int(rng.integers(0, len(arr_w8_soda) // b8))
                    raw = np.array(arr_w8_soda[sb * b8 : (sb + 1) * b8], dtype=np.int64)
                else:
                    raw = np.array(arr_w8[bidx * b8 : (bidx + 1) * b8], dtype=np.int64)
                T = 8
            else:
                if use_soda:
                    sb = int(rng.integers(0, len(arr_w16_soda) // b16))
                    raw = np.array(arr_w16_soda[sb * b16 : (sb + 1) * b16], dtype=np.int64)
                else:
                    raw = np.array(arr_w16[bidx * b16 : (bidx + 1) * b16], dtype=np.int64)
                T = 16

            x = torch.from_numpy(raw[:, :T]).clone()
            y = torch.from_numpy(raw[:, 1 : T + 1])
            valid = (y != PAD_ID) & (y >= 4)
            x[x == PAD_ID] = UNK_ID

            # Input word dropout to <unk> (1.5% on non-BOS positions) for OOV context robustness
            if args.unk_drop > 0.0:
                drop_m = (torch.rand(x.shape) < args.unk_drop) & (x >= 4)
                x[drop_m] = UNK_ID

            n_valid = int(valid.sum().item())
            if n_valid == 0:
                continue

            lr_e = cosine_lr(step, args.warmup, total_steps, args.lr_emb, args.lr_emb * 0.05)
            lr_c = cosine_lr(step, args.warmup, total_steps, args.lr_core, args.lr_core * 0.05)
            opt_s.param_groups[0]["lr"] = lr_e
            opt_d.param_groups[0]["lr"] = lr_c

            opt_s.zero_grad(set_to_none=True)
            opt_d.zero_grad(set_to_none=True)

            neg_ids = torch.from_numpy(sampler.sample(args.k_neg))
            with torch.amp.autocast("cpu", dtype=torch.bfloat16):
                h = model.forward_hidden(x)
                h_flat = h[valid]
                y_flat = y[valid]
                loss = model.shared_sampled_softmax_loss(h_flat, y_flat, neg_ids, p_uni, q_neg)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(dense_params, 1.0)
            opt_s.step()
            opt_d.step()

            step += 1
            tokens_seen += n_valid
            tok_since_log += n_valid
            lv = float(loss.item())
            loss_ema = lv if loss_ema is None else 0.98 * loss_ema + 0.02 * lv

            if step % args.log_every == 0:
                now = time.time()
                tps = tok_since_log / max(now - t_log, 1e-6)
                elapsed_m = (now - t_start) / 60.0
                eta_m = (total_steps - step) * (now - t_start) / max(step - start_step, 1) / 60.0
                print(
                    f"  ep={epoch} step={step:6d}/{total_steps} | tok={tokens_seen/1e6:6.1f}M | "
                    f"loss={loss_ema:.3f} | lr={lr_c:.2e} | {tps:7,.0f} tok/s | {elapsed_m:4.1f}m (eta {eta_m:4.1f}m)",
                    flush=True,
                )
                t_log = now
                tok_since_log = 0

            if step % args.eval_every == 0:
                do_eval(step, f"ep{epoch}")

            if args.max_minutes > 0 and (time.time() - t_start) >= args.max_minutes * 60.0:
                print(f"  Reached --max-minutes={args.max_minutes}, stopping Stage 1 cleanly.", flush=True)
                break
        if args.max_minutes > 0 and (time.time() - t_start) >= args.max_minutes * 60.0:
            break

    do_eval(step, "final")


# --------------------------------------------------------------------------------------
# Stage 2: Precompute exact NgramModel candidate pools + direct hybrid residual training
# --------------------------------------------------------------------------------------

_S2_EN: NgramModel | None = None
_S2_NL: NgramModel | None = None
_S2_VOCAB: list[str] = []
_S2_W2I: dict[str, int] = {}
_S2_KNW = 64
_S2_KC1 = 32


def _s2_worker_init(vocab_path: str, k_nw: int, k_c1: int) -> None:
    global _S2_EN, _S2_NL, _S2_VOCAB, _S2_W2I, _S2_KNW, _S2_KC1
    _S2_EN = NgramModel.load(EN_BIN)
    _S2_NL = NgramModel.load(NL_BIN)
    _S2_VOCAB = [l.rstrip("\n") for l in open(vocab_path, encoding="utf-8")]
    _S2_W2I = {w: i for i, w in enumerate(_S2_VOCAB)}
    _S2_KNW = k_nw
    _S2_KC1 = k_c1


def _s2_process_chunk(chunk: list[tuple[int, np.ndarray]]) -> dict[str, np.ndarray]:
    """Build candidate arrays for a chunk of (lang_code, token_ids_with_bos) sentences."""
    en_m = _S2_EN
    nl_m = _S2_NL
    vocab = _S2_VOCAB
    w2i = _S2_W2I
    k_nw = _S2_KNW
    k_c1 = _S2_KC1
    assert en_m is not None and nl_m is not None

    n_sent = len(chunk)
    s_x = np.full((n_sent, 17), PAD_ID, dtype=np.uint16)
    s_lang = np.empty(n_sent, dtype=np.uint8)

    nw_sidx: list[int] = []
    nw_pos: list[int] = []
    nw_tidx: list[int] = []
    nw_cids: list[np.ndarray] = []
    nw_lps: list[np.ndarray] = []

    c1_sidx: list[int] = []
    c1_pos: list[int] = []
    c1_tidx: list[int] = []
    c1_cids: list[np.ndarray] = []
    c1_lps: list[np.ndarray] = []

    get_nid = w2i.get

    for si, (lg, tok_arr) in enumerate(chunk):
        s_lang[si] = lg
        take = min(len(tok_arr), 17)
        s_x[si, :take] = tok_arr[:take]
        # Target words are tok_arr[1:take]
        words = [vocab[int(tid)] for tid in tok_arr[1:take]]
        if not words:
            continue
        fwords = [textnorm.fold(w) for w in words]

        if lg == 0:
            m = en_m
            ids = [m.word_id(w) for w in words]
            for pos, w in enumerate(words):
                tid_true = int(tok_arr[pos + 1])
                if tid_true < 4:
                    continue
                target_f = fwords[pos]
                p1 = ids[pos - 1] if pos >= 1 else 0
                p2 = (ids[pos - 2] if pos >= 2 else 0) if pos >= 1 else -1

                # Next-word top-64
                raw_nw = m.top_next(p1, p2, k_nw)
                seen = set()
                cids = np.full(k_nw, PAD_ID, dtype=np.uint16)
                lps = np.full(k_nw, -30.0, dtype=np.float16)
                cnt = 0
                t_slot = -1
                for cid, lp in raw_nw:
                    surf = m.word(cid)
                    f = textnorm.fold(surf)
                    if f in seen:
                        continue
                    seen.add(f)
                    cids[cnt] = get_nid(surf, UNK_ID)
                    lps[cnt] = np.float16(lp)
                    if f == target_f:
                        t_slot = cnt
                    cnt += 1
                    if cnt == k_nw:
                        break
                if t_slot >= 0 and cnt >= 4:
                    nw_sidx.append(si)
                    nw_pos.append(pos)
                    nw_tidx.append(t_slot)
                    nw_cids.append(cids)
                    nw_lps.append(lps)

                # 1-char completion top-32
                if len(target_f) >= 2:
                    raw_c1 = m.top_completions(target_f[:1], p1, p2, k_c1)
                    seen1 = set()
                    cids1 = np.full(k_c1, PAD_ID, dtype=np.uint16)
                    lps1 = np.full(k_c1, -30.0, dtype=np.float16)
                    cnt1 = 0
                    t1_slot = -1
                    for cid, lp in raw_c1:
                        surf = m.word(cid)
                        f = textnorm.fold(surf)
                        if f in seen1:
                            continue
                        seen1.add(f)
                        cids1[cnt1] = get_nid(surf, UNK_ID)
                        lps1[cnt1] = np.float16(lp)
                        if f == target_f:
                            t1_slot = cnt1
                        cnt1 += 1
                        if cnt1 == k_c1:
                            break
                    if t1_slot >= 0 and cnt1 >= 4:
                        c1_sidx.append(si)
                        c1_pos.append(pos)
                        c1_tidx.append(t1_slot)
                        c1_cids.append(cids1)
                        c1_lps.append(lps1)

        elif lg == 1:
            m = nl_m
            ids = [m.word_id(w) for w in words]
            for pos, w in enumerate(words):
                tid_true = int(tok_arr[pos + 1])
                if tid_true < 4:
                    continue
                target_f = fwords[pos]
                p1 = ids[pos - 1] if pos >= 1 else 0
                p2 = (ids[pos - 2] if pos >= 2 else 0) if pos >= 1 else -1

                raw_nw = m.top_next(p1, p2, k_nw)
                seen = set()
                cids = np.full(k_nw, PAD_ID, dtype=np.uint16)
                lps = np.full(k_nw, -30.0, dtype=np.float16)
                cnt = 0
                t_slot = -1
                for cid, lp in raw_nw:
                    surf = m.word(cid)
                    f = textnorm.fold(surf)
                    if f in seen:
                        continue
                    seen.add(f)
                    cids[cnt] = get_nid(surf, UNK_ID)
                    lps[cnt] = np.float16(lp)
                    if f == target_f:
                        t_slot = cnt
                    cnt += 1
                    if cnt == k_nw:
                        break
                if t_slot >= 0 and cnt >= 4:
                    nw_sidx.append(si)
                    nw_pos.append(pos)
                    nw_tidx.append(t_slot)
                    nw_cids.append(cids)
                    nw_lps.append(lps)

                if len(target_f) >= 2:
                    raw_c1 = m.top_completions(target_f[:1], p1, p2, k_c1)
                    seen1 = set()
                    cids1 = np.full(k_c1, PAD_ID, dtype=np.uint16)
                    lps1 = np.full(k_c1, -30.0, dtype=np.float16)
                    cnt1 = 0
                    t1_slot = -1
                    for cid, lp in raw_c1:
                        surf = m.word(cid)
                        f = textnorm.fold(surf)
                        if f in seen1:
                            continue
                        seen1.add(f)
                        cids1[cnt1] = get_nid(surf, UNK_ID)
                        lps1[cnt1] = np.float16(lp)
                        if f == target_f:
                            t1_slot = cnt1
                        cnt1 += 1
                        if cnt1 == k_c1:
                            break
                    if t1_slot >= 0 and cnt1 >= 4:
                        c1_sidx.append(si)
                        c1_pos.append(pos)
                        c1_tidx.append(t1_slot)
                        c1_cids.append(cids1)
                        c1_lps.append(lps1)

        else:
            # MIX: 0.85 NL + 0.15 EN mixture candidates
            ids_nl = [nl_m.word_id(w) for w in words]
            ids_en = [en_m.word_id(w) for w in words]
            for pos, w in enumerate(words):
                tid_true = int(tok_arr[pos + 1])
                if tid_true < 4:
                    continue
                target_f = fwords[pos]
                p1_nl = ids_nl[pos - 1] if pos >= 1 else 0
                p2_nl = (ids_nl[pos - 2] if pos >= 2 else 0) if pos >= 1 else -1
                p1_en = ids_en[pos - 1] if pos >= 1 else 0
                p2_en = (ids_en[pos - 2] if pos >= 2 else 0) if pos >= 1 else -1

                merged_nw = _merge_mixture_cands(
                    nl_m, p1_nl, p2_nl, nl_m.top_next(p1_nl, p2_nl, k_nw),
                    en_m, p1_en, p2_en, en_m.top_next(p1_en, p2_en, 24),
                    w_pri=0.85, limit=k_nw,
                )
                cids = np.full(k_nw, PAD_ID, dtype=np.uint16)
                lps = np.full(k_nw, -30.0, dtype=np.float16)
                t_slot = -1
                for cnt, (f, surf, lp) in enumerate(merged_nw[:k_nw]):
                    cids[cnt] = get_nid(surf, UNK_ID)
                    lps[cnt] = np.float16(lp)
                    if f == target_f:
                        t_slot = cnt
                if t_slot >= 0 and len(merged_nw) >= 4:
                    nw_sidx.append(si)
                    nw_pos.append(pos)
                    nw_tidx.append(t_slot)
                    nw_cids.append(cids)
                    nw_lps.append(lps)

                if len(target_f) >= 2:
                    merged_c1 = _merge_mixture_cands(
                        nl_m, p1_nl, p2_nl, nl_m.top_completions(target_f[:1], p1_nl, p2_nl, k_c1),
                        en_m, p1_en, p2_en, en_m.top_completions(target_f[:1], p1_en, p2_en, k_c1),
                        w_pri=0.85, limit=k_c1,
                    )
                    cids1 = np.full(k_c1, PAD_ID, dtype=np.uint16)
                    lps1 = np.full(k_c1, -30.0, dtype=np.float16)
                    t1_slot = -1
                    for cnt1, (f, surf, lp) in enumerate(merged_c1[:k_c1]):
                        cids1[cnt1] = get_nid(surf, UNK_ID)
                        lps1[cnt1] = np.float16(lp)
                        if f == target_f:
                            t1_slot = cnt1
                    if t1_slot >= 0 and len(merged_c1) >= 4:
                        c1_sidx.append(si)
                        c1_pos.append(pos)
                        c1_tidx.append(t1_slot)
                        c1_cids.append(cids1)
                        c1_lps.append(lps1)

    return {
        "s_x": s_x,
        "s_lang": s_lang,
        "nw_sidx": np.asarray(nw_sidx, dtype=np.int32),
        "nw_pos": np.asarray(nw_pos, dtype=np.uint8),
        "nw_tidx": np.asarray(nw_tidx, dtype=np.uint8),
        "nw_cids": np.stack(nw_cids) if nw_cids else np.zeros((0, k_nw), dtype=np.uint16),
        "nw_lps": np.stack(nw_lps) if nw_lps else np.zeros((0, k_nw), dtype=np.float16),
        "c1_sidx": np.asarray(c1_sidx, dtype=np.int32),
        "c1_pos": np.asarray(c1_pos, dtype=np.uint8),
        "c1_tidx": np.asarray(c1_tidx, dtype=np.uint8),
        "c1_cids": np.stack(c1_cids) if c1_cids else np.zeros((0, k_c1), dtype=np.uint16),
        "c1_lps": np.stack(c1_lps) if c1_lps else np.zeros((0, k_c1), dtype=np.float16),
    }


def run_stage2_prep(args: argparse.Namespace) -> None:
    data_dir = os.path.join(args.work_dir, "neural", "data")
    s2_dir = os.path.join(args.work_dir, "neural", "stage2_cache")
    os.makedirs(s2_dir, exist_ok=True)

    prefix = "stage2_curated" if os.path.exists(os.path.join(data_dir, "stage2_curated_tokens.npy")) else "stage2"
    toks = np.load(os.path.join(data_dir, f"{prefix}_tokens.npy"), mmap_mode="r")
    offs = np.load(os.path.join(data_dir, f"{prefix}_offsets.npy"), mmap_mode="r")
    langs = np.load(os.path.join(data_dir, f"{prefix}_langs.npy"), mmap_mode="r")

    n_total = min(args.s2_max_sents, len(offs) - 1)
    print(f"[Stage 2 Prep] Using {prefix}_* | Extracting exact NgramModel top-64 & 1-char top-32 for {n_total:,} held-out sentences...", flush=True)

    t0 = time.time()
    chunk_size = 2000
    chunks = []
    for start in range(0, n_total, chunk_size):
        end = min(n_total, start + chunk_size)
        c = []
        for i in range(start, end):
            c.append((int(langs[i]), np.array(toks[int(offs[i]) : int(offs[i + 1])], dtype=np.uint16)))
        chunks.append(c)

    all_sx = []
    all_slang = []
    all_nw_sidx, all_nw_pos, all_nw_tidx, all_nw_cids, all_nw_lps = [], [], [], [], []
    all_c1_sidx, all_c1_pos, all_c1_tidx, all_c1_cids, all_c1_lps = [], [], [], [], []

    sent_offset = 0
    ctx = mp.get_context("fork")
    vocab_path = os.path.join(data_dir, "vocab.txt")
    with ctx.Pool(args.workers, initializer=_s2_worker_init, initargs=(vocab_path, 64, 32)) as pool:
        for ci, res in enumerate(pool.imap(_s2_process_chunk, chunks)):
            ns = len(res["s_x"])
            all_sx.append(res["s_x"])
            all_slang.append(res["s_lang"])
            if len(res["nw_sidx"]):
                all_nw_sidx.append(res["nw_sidx"] + sent_offset)
                all_nw_pos.append(res["nw_pos"])
                all_nw_tidx.append(res["nw_tidx"])
                all_nw_cids.append(res["nw_cids"])
                all_nw_lps.append(res["nw_lps"])
            if len(res["c1_sidx"]):
                all_c1_sidx.append(res["c1_sidx"] + sent_offset)
                all_c1_pos.append(res["c1_pos"])
                all_c1_tidx.append(res["c1_tidx"])
                all_c1_cids.append(res["c1_cids"])
                all_c1_lps.append(res["c1_lps"])
            sent_offset += ns
            if (ci + 1) % 10 == 0 or (ci + 1) == len(chunks):
                n_nw = sum(len(x) for x in all_nw_sidx)
                n_c1 = sum(len(x) for x in all_c1_sidx)
                print(
                    f"  processed {sent_offset:,}/{n_total:,} sents -> {n_nw:,} nw pos, {n_c1:,} c1 pos ({time.time()-t0:.1f}s)",
                    flush=True,
                )

    s_x = np.concatenate(all_sx, axis=0)
    s_lang = np.concatenate(all_slang, axis=0)
    nw_sidx = np.concatenate(all_nw_sidx)
    nw_pos = np.concatenate(all_nw_pos)
    nw_tidx = np.concatenate(all_nw_tidx)
    nw_cids = np.concatenate(all_nw_cids, axis=0)
    nw_lps = np.concatenate(all_nw_lps, axis=0)
    c1_sidx = np.concatenate(all_c1_sidx)
    c1_pos = np.concatenate(all_c1_pos)
    c1_tidx = np.concatenate(all_c1_tidx)
    c1_cids = np.concatenate(all_c1_cids, axis=0)
    c1_lps = np.concatenate(all_c1_lps, axis=0)

    # Build CSR index from sentence -> [start, end) in nw_* and c1_*
    nw_bounds = np.searchsorted(nw_sidx, np.arange(sent_offset + 1))
    c1_bounds = np.searchsorted(c1_sidx, np.arange(sent_offset + 1))

    np.save(os.path.join(s2_dir, "s_x.npy"), s_x)
    np.save(os.path.join(s2_dir, "s_lang.npy"), s_lang)
    np.save(os.path.join(s2_dir, "nw_bounds.npy"), nw_bounds.astype(np.int64))
    np.save(os.path.join(s2_dir, "nw_pos.npy"), nw_pos)
    np.save(os.path.join(s2_dir, "nw_tidx.npy"), nw_tidx)
    np.save(os.path.join(s2_dir, "nw_cids.npy"), nw_cids)
    np.save(os.path.join(s2_dir, "nw_lps.npy"), nw_lps)
    np.save(os.path.join(s2_dir, "c1_bounds.npy"), c1_bounds.astype(np.int64))
    np.save(os.path.join(s2_dir, "c1_pos.npy"), c1_pos)
    np.save(os.path.join(s2_dir, "c1_tidx.npy"), c1_tidx)
    np.save(os.path.join(s2_dir, "c1_cids.npy"), c1_cids)
    np.save(os.path.join(s2_dir, "c1_lps.npy"), c1_lps)

    meta = {
        "sentences": int(sent_offset),
        "nw_positions": int(len(nw_pos)),
        "c1_positions": int(len(c1_pos)),
        "seconds": round(time.time() - t0, 1),
    }
    with open(os.path.join(s2_dir, "meta.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)
    print(f"[Stage 2 Prep DONE] {json.dumps(meta)}", flush=True)


def _hybrid_listwise_loss(
    model: OknrTorchModel,
    h_pos: torch.Tensor,      # [M, D]
    cids: torch.Tensor,       # [M, K] long
    lps: torch.Tensor,        # [M, K] float
    tidx: torch.Tensor,       # [M] long
    beta: float,
    qat: bool = False,
) -> torch.Tensor:
    pad_mask = cids == PAD_ID
    oov_mask = cids == UNK_ID
    safe_cids = cids.masked_fill(pad_mask, 0)
    raw_logits = model.score_candidates_batch(h_pos, safe_cids, qat=qat).float()  # [M, K]

    # Replace OOV candidate logits with min in-vocab logit per row (matching eval oov_mode="min")
    iv_mask = (~pad_mask) & (~oov_mask)
    if oov_mask.any():
        inf_fill = raw_logits.masked_fill(~iv_mask, 1e9)
        row_min = inf_fill.amin(dim=-1, keepdim=True)
        row_min = torch.where(row_min < 1e8, row_min, torch.zeros_like(row_min))
        raw_logits = torch.where(oov_mask, row_min, raw_logits)

    scores = lps + beta * raw_logits
    scores = scores.masked_fill(pad_mask, -1e4)
    return F.cross_entropy(scores, tidx)


def run_stage2(args: argparse.Namespace) -> None:
    torch.set_num_threads(args.threads)
    data_dir = os.path.join(args.work_dir, "neural", "data")
    s2_dir = os.path.join(args.work_dir, "neural", "stage2_cache")
    ckpt_dir = os.path.join(args.work_dir, "neural", "ckpts")

    vocab, w2i = load_vocab(data_dir)
    V = len(vocab)
    uni_counts = np.load(os.path.join(data_dir, "unigram_counts.npy")).astype(np.float64)
    p_uni_np = np.zeros(V, dtype=np.float64)
    p_uni_np[4:] = np.maximum(uni_counts[4:], 1.0)
    p_uni_np[4:] /= p_uni_np[4:].sum()
    q_neg_np = np.zeros(V, dtype=np.float64)
    q_neg_np[4:] = np.power(np.maximum(uni_counts[4:], 1.0), 0.75)
    q_neg_np[4:] /= q_neg_np[4:].sum()
    sampler = AliasSampler(q_neg_np, seed=args.seed + 99)
    p_uni = torch.from_numpy(p_uni_np.astype(np.float32))
    q_neg = torch.from_numpy(q_neg_np.astype(np.float32))

    init_ckpt = args.init_ckpt or os.path.join(ckpt_dir, "best_stage1.pt")
    model, src_ckpt = OknrTorchModel.from_checkpoint(init_ckpt, sparse_emb=False)
    model.set_dropout(args.s2_dropout)
    print(f"[Stage 2] Loaded {init_ckpt} (step={src_ckpt.get('step')}), QAT={args.qat}, threads={args.threads}", flush=True)

    s_x = np.load(os.path.join(s2_dir, "s_x.npy"), mmap_mode="r")
    nw_bounds = np.load(os.path.join(s2_dir, "nw_bounds.npy"))
    nw_pos = np.load(os.path.join(s2_dir, "nw_pos.npy"), mmap_mode="r")
    nw_tidx = np.load(os.path.join(s2_dir, "nw_tidx.npy"), mmap_mode="r")
    nw_cids = np.load(os.path.join(s2_dir, "nw_cids.npy"), mmap_mode="r")
    nw_lps = np.load(os.path.join(s2_dir, "nw_lps.npy"), mmap_mode="r")
    c1_bounds = np.load(os.path.join(s2_dir, "c1_bounds.npy"))
    c1_pos = np.load(os.path.join(s2_dir, "c1_pos.npy"), mmap_mode="r")
    c1_tidx = np.load(os.path.join(s2_dir, "c1_tidx.npy"), mmap_mode="r")
    c1_cids = np.load(os.path.join(s2_dir, "c1_cids.npy"), mmap_mode="r")
    c1_lps = np.load(os.path.join(s2_dir, "c1_lps.npy"), mmap_mode="r")

    n_sents = len(s_x)
    B = args.s2_batch
    steps_per_epoch = n_sents // B
    total_steps = steps_per_epoch * args.s2_epochs

    # Parameter groups: gentler LR on embeddings, moderate on core
    emb_params = [model.emb.weight, model.out_bias.weight]
    core_params = [p for n, p in model.named_parameters() if not n.startswith(("emb.", "out_bias."))]
    opt = torch.optim.AdamW(
        [
            {"params": emb_params, "lr": args.s2_lr_emb, "weight_decay": 1e-4},
            {"params": core_params, "lr": args.s2_lr_core, "weight_decay": 0.01},
        ]
    )

    dev_cache = DevEvalCache(DEV_JSONL)
    best_score = -1.0
    history: list[dict[str, Any]] = []
    t_start = time.time()

    def do_eval_s2(cur_step: int, tag: str) -> None:
        nonlocal best_score
        t_e = time.time()
        scored = score_records_torch(dev_cache, model, w2i, mix_bos=BOS_ID)
        res = sweep_betas(scored, oov_mode="min", norm_mode="raw")
        en_m, nl_m, mx_m = res["best"]["en"], res["best"]["nl"], res["best"]["mix"]
        mean_t3 = (en_m["top3"] + nl_m["top3"] + mx_m["top3"]) / 3.0
        mean_ksr = (en_m["ksr"] + nl_m["ksr"] + mx_m["ksr"]) / 3.0
        composite = 0.5 * mean_t3 + 0.5 * mean_ksr
        print(
            f"\n[Stage2 Eval {tag} step={cur_step:,}/{total_steps:,} ({time.time()-t_e:.1f}s)]\n"
            + format_summary(res, f"Stage2 {tag}"),
            flush=True,
        )
        rec = {
            "step": cur_step,
            "tag": tag,
            "beta_next": res["best_beta_next"],
            "beta_compl": res["best_beta_compl"],
            "en": en_m,
            "nl": nl_m,
            "mix": mx_m,
            "composite": round(composite, 5),
            "elapsed_s": round(time.time() - t_start, 1),
        }
        history.append(rec)
        with open(os.path.join(ckpt_dir, "stage2_history.json"), "w", encoding="utf-8") as f:
            json.dump(history, f, indent=2)
        payload = {
            "config": model.config_dict(),
            "state_dict": model.state_dict(),
            "step": cur_step,
            "best_score": max(best_score, composite),
            "eval": rec,
            "qat": args.qat,
        }
        out_name = "best_stage2_qat.pt" if args.qat else "best_stage2.pt"
        torch.save(payload, os.path.join(ckpt_dir, "last_stage2.pt"))
        if composite > best_score:
            best_score = composite
            payload["best_score"] = best_score
            torch.save(payload, os.path.join(ckpt_dir, out_name))
            print(f"  *** New best Stage 2 checkpoint ({out_name})! composite={best_score:.5f} ***\n", flush=True)
        model.train()

    # Baseline Stage 1 eval before Stage 2 starts
    do_eval_s2(0, "init")

    rng = np.random.default_rng(args.seed + 7)
    step = 0
    loss_ema = None
    model.train()

    for ep in range(1, args.s2_epochs + 1):
        perm = rng.permutation(n_sents)
        for bi in range(steps_per_epoch):
            s_ids = perm[bi * B : (bi + 1) * B]
            raw = np.array(s_x[s_ids], dtype=np.int64)
            x = torch.from_numpy(raw[:, :16])
            y = torch.from_numpy(raw[:, 1:17])
            valid_aux = (y != PAD_ID) & (y >= 4)
            x[x == PAD_ID] = UNK_ID

            # Gather nw & c1 positions for this sentence batch
            nw_ls, nw_p, nw_t, nw_c, nw_l = [], [], [], [], []
            c1_ls, c1_p, c1_t, c1_c, c1_l = [], [], [], [], []
            for local_i, sid in enumerate(s_ids):
                a, b = int(nw_bounds[sid]), int(nw_bounds[sid + 1])
                if b > a:
                    nw_ls.append(np.full(b - a, local_i, dtype=np.int64))
                    nw_p.append(nw_pos[a:b])
                    nw_t.append(nw_tidx[a:b])
                    nw_c.append(nw_cids[a:b])
                    nw_l.append(nw_lps[a:b])
                a1, b1 = int(c1_bounds[sid]), int(c1_bounds[sid + 1])
                if b1 > a1:
                    c1_ls.append(np.full(b1 - a1, local_i, dtype=np.int64))
                    c1_p.append(c1_pos[a1:b1])
                    c1_t.append(c1_tidx[a1:b1])
                    c1_c.append(c1_cids[a1:b1])
                    c1_l.append(c1_lps[a1:b1])

            if not nw_ls:
                continue

            lr_e = cosine_lr(step, 100, total_steps, args.s2_lr_emb, args.s2_lr_emb * 0.05)
            lr_c = cosine_lr(step, 100, total_steps, args.s2_lr_core, args.s2_lr_core * 0.05)
            opt.param_groups[0]["lr"] = lr_e
            opt.param_groups[1]["lr"] = lr_c
            opt.zero_grad(set_to_none=True)

            use_qat = args.qat
            with torch.amp.autocast("cpu", dtype=torch.bfloat16):
                h_seq = model.forward_hidden(x, qat=use_qat)
            h_seq_f = h_seq.float()

            # Jitter beta slightly around nominal target so logits stay well-scaled
            beta_nw = float(rng.uniform(args.beta_nw * 0.85, args.beta_nw * 1.15))
            beta_c1 = float(rng.uniform(args.beta_c1 * 0.85, args.beta_c1 * 1.15))

            ls_t = torch.from_numpy(np.concatenate(nw_ls))
            p_t = torch.from_numpy(np.concatenate(nw_p).astype(np.int64))
            t_t = torch.from_numpy(np.concatenate(nw_t).astype(np.int64))
            c_t = torch.from_numpy(np.concatenate(nw_c, axis=0).astype(np.int64))
            l_t = torch.from_numpy(np.concatenate(nw_l, axis=0).astype(np.float32))
            loss_nw = _hybrid_listwise_loss(model, h_seq_f[ls_t, p_t], c_t, l_t, t_t, beta=beta_nw, qat=use_qat)

            loss = loss_nw
            if c1_ls:
                ls1 = torch.from_numpy(np.concatenate(c1_ls))
                p1 = torch.from_numpy(np.concatenate(c1_p).astype(np.int64))
                t1 = torch.from_numpy(np.concatenate(c1_t).astype(np.int64))
                c1 = torch.from_numpy(np.concatenate(c1_c, axis=0).astype(np.int64))
                l1 = torch.from_numpy(np.concatenate(c1_l, axis=0).astype(np.float32))
                loss_c1 = _hybrid_listwise_loss(model, h_seq_f[ls1, p1], c1, l1, t1, beta=beta_c1, qat=use_qat)
                loss = loss + args.c1_weight * loss_c1

            # Auxiliary full-vocab calibration loss (keeps all 55k embeddings calibrated)
            if args.aux_weight > 0.0 and valid_aux.any():
                neg = torch.from_numpy(sampler.sample(384))
                loss_aux = model.shared_sampled_softmax_loss(
                    h_seq_f[valid_aux], y[valid_aux], neg, p_uni, q_neg, qat=use_qat
                )
                loss = loss + args.aux_weight * loss_aux

            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()

            step += 1
            lv = float(loss.item())
            loss_ema = lv if loss_ema is None else 0.96 * loss_ema + 0.04 * lv
            if step % 150 == 0:
                print(
                    f"  [S2] ep={ep}/{args.s2_epochs} step={step:5d}/{total_steps} | "
                    f"loss={loss_ema:.3f} | lr_c={lr_c:.2e} | {(time.time()-t_start)/60:.1f}m",
                    flush=True,
                )
            if step % args.s2_eval_every == 0:
                do_eval_s2(step, f"ep{ep}_s{step}")

        do_eval_s2(step, f"ep{ep}_end")


def run_export(args: argparse.Namespace) -> None:
    data_dir = os.path.join(args.work_dir, "neural", "data")
    ckpt_dir = os.path.join(args.work_dir, "neural", "ckpts")
    out_path = args.out or os.path.join(args.work_dir, "neural", "reranker.bin")

    vocab, w2i = load_vocab(data_dir)
    ckpt_path = args.init_ckpt
    if not ckpt_path:
        for cand in ("best_stage2_qat.pt", "best_stage2.pt", "best_stage1.pt"):
            p = os.path.join(ckpt_dir, cand)
            if os.path.exists(p):
                ckpt_path = p
                break
    assert ckpt_path and os.path.exists(ckpt_path), "No checkpoint found to export"

    model, ckpt = OknrTorchModel.from_checkpoint(ckpt_path, sparse_emb=False)
    manifest = json.load(open(os.path.join(data_dir, "manifest.json"), encoding="utf-8"))

    # First evaluate FP32 to find optimal calibration defaults & verify candidate logit centering
    dev_cache = DevEvalCache(DEV_JSONL)
    scored_fp32 = score_records_torch(dev_cache, model, w2i, mix_bos=BOS_ID)
    res_fp32 = sweep_betas(scored_fp32, oov_mode="min", norm_mode="raw")

    meta = {
        "name": "ownkey-bilingual-reranker-v1",
        "languages": ["en", "nl", "mix"],
        "format": "OKNR-v1",
        "architecture": model.config_dict(),
        "training_tokens": manifest["packed"]["train_total_tokens"],
        "stage2_sentences": manifest["packed"]["stage2_sentences"],
        "sources": [m.get("source", k) for k, m in manifest["sources"].items()],
        "calibration": {
            "beta_next": res_fp32["best_beta_next"],
            "beta_compl": res_fp32["best_beta_compl"],
            "oov_mode": "min",
        },
        "source_checkpoint": os.path.basename(ckpt_path),
    }

    info = model.export_oknr(out_path, vocab=vocab, meta=meta)
    print(f"\nExported INT8 OKNR v1 to {out_path}: {info['bytes']:,} bytes ({info['bytes']/1e6:.2f} MB)", flush=True)
    print(f"  Sections: {info['section_bytes']}", flush=True)
    assert info["bytes"] <= 13_500_000, f"File size {info['bytes']} exceeds 13.5 MB limit!"

    with OknrModel(out_path) as oknr:
        scored_int8 = score_records_oknr(dev_cache, oknr, mix_bos=BOS_ID)
    res_int8 = sweep_betas(scored_int8, oov_mode="min", norm_mode="raw")

    print("\n" + format_summary(res_fp32, "FP32 Checkpoint"), flush=True)
    print("\n" + format_summary(res_int8, f"INT8 OKNR v1 ({info['bytes']/1e6:.2f} MB)"), flush=True)

    # Also test MIX with <bos_nl> and check logsoftmax / centered modes
    bn = res_int8["best_beta_next"]
    bc = res_int8["best_beta_compl"]
    print(f"\n=== INT8 vs FP32 PARITY AT beta_next={bn}, beta_compl={bc} ===", flush=True)
    parity = {}
    for lg in ("en", "nl", "mix"):
        m_fp = compute_metrics(scored_fp32[lg], bn, bc, "min", "raw")
        m_q8 = compute_metrics(scored_int8[lg], bn, bc, "min", "raw")
        dt3 = 100 * (m_q8["top3"] - m_fp["top3"])
        dksr = 100 * (m_q8["ksr"] - m_fp["ksr"])
        print(
            f"  {lg.upper():4s}: FP32 Top3={100*m_fp['top3']:.2f}% KSR={100*m_fp['ksr']:.2f}% | "
            f"INT8 Top3={100*m_q8['top3']:.2f}% KSR={100*m_q8['ksr']:.2f}% | "
            f"delta Top3={dt3:+.2f}% KSR={dksr:+.2f}%",
            flush=True,
        )
        parity[lg] = {"fp32": m_fp, "int8": m_q8, "delta_top3": round(dt3, 3), "delta_ksr": round(dksr, 3)}

    # Re-write with final INT8-calibrated betas in META
    if res_int8["best_beta_next"] != meta["calibration"]["beta_next"] or res_int8["best_beta_compl"] != meta["calibration"]["beta_compl"]:
        meta["calibration"]["beta_next"] = res_int8["best_beta_next"]
        meta["calibration"]["beta_compl"] = res_int8["best_beta_compl"]
        info = model.export_oknr(out_path, vocab=vocab, meta=meta)

    report_path = os.path.join(args.work_dir, "neural", "export_report.json")
    with open(report_path, "w", encoding="utf-8") as f:
        json.dump(
            {"file": out_path, "info": info, "fp32": res_fp32, "int8": res_int8, "parity": parity},
            f,
            indent=2,
        )
    print(f"Saved full report to {report_path}", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--stage", required=True, choices=["1", "2-prep", "2", "export"])
    ap.add_argument("--work-dir", default=os.path.join(_LM_DIR, "work"))
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--seed", type=int, default=20261216)

    # Model architecture (OKNR v1 production spec)
    ap.add_argument("--d-model", type=int, default=192)
    ap.add_argument("--n-layers", type=int, default=2)
    ap.add_argument("--n-heads", type=int, default=4)
    ap.add_argument("--ffn-dim", type=int, default=384)
    ap.add_argument("--max-ctx", type=int, default=16)

    # Stage 1 hyperparameters
    ap.add_argument("--epochs", type=float, default=2.0)
    ap.add_argument("--max-steps", type=int, default=0)
    ap.add_argument("--max-minutes", type=float, default=36.0)
    ap.add_argument("--batch-w8", type=int, default=192)
    ap.add_argument("--batch-w16", type=int, default=128)
    ap.add_argument("--k-neg", type=int, default=512)
    ap.add_argument("--lr-emb", type=float, default=4e-3)
    ap.add_argument("--lr-core", type=float, default=2e-3)
    ap.add_argument("--weight-decay", type=float, default=0.01)
    ap.add_argument("--warmup", type=int, default=500)
    ap.add_argument("--dropout", type=float, default=0.05)
    ap.add_argument("--unk-drop", type=float, default=0.015)
    ap.add_argument("--log-every", type=int, default=400)
    ap.add_argument("--eval-every", type=int, default=8000)
    ap.add_argument("--resume", default=None)
    ap.add_argument("--reset-schedule", action="store_true")
    ap.add_argument("--soda-prob", type=float, default=0.0)

    # Stage 2 hyperparameters
    ap.add_argument("--s2-max-sents", type=int, default=200000)
    ap.add_argument("--init-ckpt", default=None)
    ap.add_argument("--s2-epochs", type=int, default=3)
    ap.add_argument("--s2-batch", type=int, default=64)
    ap.add_argument("--s2-lr-emb", type=float, default=4e-4)
    ap.add_argument("--s2-lr-core", type=float, default=2e-4)
    ap.add_argument("--s2-dropout", type=float, default=0.05)
    ap.add_argument("--beta-nw", type=float, default=0.70)
    ap.add_argument("--beta-c1", type=float, default=0.55)
    ap.add_argument("--c1-weight", type=float, default=0.55)
    ap.add_argument("--aux-weight", type=float, default=0.12)
    ap.add_argument("--s2-eval-every", type=int, default=1000)
    ap.add_argument("--qat", action="store_true")

    # Export
    ap.add_argument("--out", default=None)

    args = ap.parse_args()
    if args.stage == "1":
        run_stage1(args)
    elif args.stage == "2-prep":
        run_stage2_prep(args)
    elif args.stage == "2":
        run_stage2(args)
    else:
        run_export(args)


if __name__ == "__main__":
    main()
