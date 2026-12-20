"""Clean 2-Phase Teacher KD + Hybrid Residual + STE INT8 QAT Stage 2 Pipeline for OKNR v1.

Key scientific finding from diagnostics on held-out Stage 2 data:
  - On EN: Qwen/Qwen2.5-0.5B (Apache-2.0) scores 61.7% Top-3 vs en.bin 48.9% (+12.8%!) -> HUGE KD teacher!
  - On NL: Our Stage 2 model (57.6%) ALREADY beats GroNLP/gpt2-small-dutch (52.6%) by +5.0%!
           So NL uses pure hard-label Hybrid Residual CE (no weaker teacher!).
  - On MIX: Hybrid Residual CE + gentle Qwen2.5-0.5B KD on code-switched positions!
  - On pos == 0 (BOS): Pure hard conversational CE (no teacher KD), preserving 24.7% EN / 39.3% NL / 42.5% MIX BOS!

Modes:
  --mode build-kd : Fast compact-lm_head single-pass bfloat16 Qwen/Qwen2.5-0.5B scoring on held-out
                    EN + MIX Stage 2 sentences (scores BOTH top-64 next-word & top-32 1-char in 1 pass).
  --mode train-kd : Phase 2a (EN Qwen KD + NL/MIX Hybrid CE) or Phase 2b (--qat STE INT8 QAT calibration).
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from typing import Any

import numpy as np
import torch
import torch.nn.functional as F
from transformers import AutoModelForCausalLM, AutoTokenizer

_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from neural.eval_reranker import (  # noqa: E402
    DEV_JSONL,
    DevEvalCache,
    format_summary,
    score_records_torch,
    sweep_betas,
)
from neural.model import OknrTorchModel  # noqa: E402
from neural.oknr import BOS_ID, UNK_ID  # noqa: E402
from neural.train_reranker import (  # noqa: E402
    PAD_ID,
    AliasSampler,
    cosine_lr,
    load_vocab,
)


def _build_compact_single_token_map(tok, vocab: list[str]) -> tuple[np.ndarray, np.ndarray]:
    V = len(vocab)
    raw_mid = np.full(V, -1, dtype=np.int32)
    for vid in range(4, V):
        w = vocab[vid]
        t_mid = tok.encode(" " + w, add_special_tokens=False)
        if len(t_mid) == 1:
            raw_mid[vid] = int(t_mid[0])
    valid_tids = np.unique(raw_mid[raw_mid >= 0])
    tid_to_compact = {int(t): i for i, t in enumerate(valid_tids.tolist())}
    vocab_to_compact = np.full(V, -1, dtype=np.int32)
    for vid in range(4, V):
        t = int(raw_mid[vid])
        if t >= 0:
            vocab_to_compact[vid] = tid_to_compact[t]
    return vocab_to_compact, valid_tids.astype(np.int64)


@torch.no_grad()
def _score_teacher_subset(
    model_id: str,
    bos_style: str,
    sent_indices: np.ndarray,
    s_x: np.ndarray,
    nw_bounds: np.ndarray,
    nw_pos: np.ndarray,
    nw_cids: np.ndarray,
    c1_bounds: np.ndarray,
    c1_pos: np.ndarray,
    c1_cids: np.ndarray,
    vocab: list[str],
    out_nw_tlogits: np.ndarray,
    out_c1_tlogits: np.ndarray,
    batch_size: int = 24,
) -> dict[str, Any]:
    t0 = time.time()
    print(f"  Loading teacher {model_id} in bfloat16...", flush=True)
    tok = AutoTokenizer.from_pretrained(model_id, local_files_only=True)
    if tok.pad_token_id is None:
        tok.pad_token_id = tok.eos_token_id
    full_model = AutoModelForCausalLM.from_pretrained(
        model_id, dtype=torch.bfloat16, local_files_only=True
    )
    full_model.eval()

    v2c, used_tids = _build_compact_single_token_map(tok, vocab)
    backbone = full_model.model if hasattr(full_model, "model") else full_model.transformer
    lm_w_sub = full_model.get_output_embeddings().weight.detach()[torch.from_numpy(used_tids)].contiguous()
    del full_model

    print(
        f"  Loaded {model_id} in {time.time()-t0:.1f}s | compact lm_head={tuple(lm_w_sub.shape)} | "
        f"scoring {len(sent_indices):,} sents...",
        flush=True,
    )

    bos_ids = [tok.eos_token_id] if bos_style == "eos" else tok.encode("\n", add_special_tokens=False)
    pad_tid = int(tok.pad_token_id)

    tokenized: list[tuple[int, int, list[int], list[int]]] = []
    for sid in sent_indices.tolist():
        row = s_x[sid]
        seq = list(bos_ids)
        pos_ends: list[int] = []
        for j in range(16):
            tid = int(row[j + 1])
            if tid == PAD_ID:
                break
            pos_ends.append(len(seq))
            w = vocab[tid] if tid >= 4 else "something"
            s = (w[0].upper() + w[1:]) if (j == 0 and w) else (" " + w)
            seq.extend(tok.encode(s, add_special_tokens=False))
        if 4 <= len(seq) <= 72 and len(pos_ends) >= 2:
            tokenized.append((len(seq), sid, seq, pos_ends))

    tokenized.sort(key=lambda x: x[0])
    n_tok_sents = len(tokenized)
    t_run = time.time()
    nw_scored = 0
    c1_scored = 0

    for bstart in range(0, n_tok_sents, batch_size):
        batch = tokenized[bstart : bstart + batch_size]
        B = len(batch)
        max_len = max(item[0] for item in batch)
        inp = torch.full((B, max_len), pad_tid, dtype=torch.long)
        attn = torch.zeros((B, max_len), dtype=torch.long)
        for bi, (slen, _, seq, _) in enumerate(batch):
            inp[bi, :slen] = torch.tensor(seq, dtype=torch.long)
            attn[bi, :slen] = 1

        h_out = backbone(input_ids=inp, attention_mask=attn, use_cache=False).last_hidden_state

        needed_b: list[int] = []
        needed_t: list[int] = []
        pos_to_row: dict[tuple[int, int], int] = {}
        nw_jobs: list[tuple[int, int]] = []
        c1_jobs: list[tuple[int, int]] = []

        for bi, (_, sid, _, pos_ends) in enumerate(batch):
            n_pe = len(pos_ends)
            a, b = int(nw_bounds[sid]), int(nw_bounds[sid + 1])
            for idx in range(a, b):
                pos = int(nw_pos[idx])
                if pos < 1 or pos >= n_pe:
                    continue
                t_idx = pos_ends[pos] - 1
                key = (bi, t_idx)
                r = pos_to_row.get(key)
                if r is None:
                    r = len(needed_b)
                    pos_to_row[key] = r
                    needed_b.append(bi)
                    needed_t.append(t_idx)
                nw_jobs.append((idx, r))

            a1, b1 = int(c1_bounds[sid]), int(c1_bounds[sid + 1])
            for idx in range(a1, b1):
                pos = int(c1_pos[idx])
                if pos < 1 or pos >= n_pe:
                    continue
                t_idx = pos_ends[pos] - 1
                key = (bi, t_idx)
                r = pos_to_row.get(key)
                if r is None:
                    r = len(needed_b)
                    pos_to_row[key] = r
                    needed_b.append(bi)
                    needed_t.append(t_idx)
                c1_jobs.append((idx, r))

        if not needed_b:
            continue

        h_sel = h_out[torch.tensor(needed_b), torch.tensor(needed_t)]
        sub_logits = F.linear(h_sel, lm_w_sub).to(torch.float16).numpy()

        if nw_jobs:
            nw_gidxs = np.fromiter((j[0] for j in nw_jobs), dtype=np.int64, count=len(nw_jobs))
            nw_ridxs = np.fromiter((j[1] for j in nw_jobs), dtype=np.int64, count=len(nw_jobs))
            cids_blk = nw_cids[nw_gidxs]
            valid_id = (cids_blk >= 4) & (cids_blk < len(vocab))
            safe_id = np.where(valid_id, cids_blk, 0)
            c_idx = v2c[safe_id]
            ok = valid_id & (c_idx >= 0)
            out_blk = np.full(cids_blk.shape, np.nan, dtype=np.float16)
            rr, cc = np.nonzero(ok)
            out_blk[rr, cc] = sub_logits[nw_ridxs[rr], c_idx[rr, cc]]
            out_nw_tlogits[nw_gidxs] = out_blk
            nw_scored += len(nw_jobs)

        if c1_jobs:
            c1_gidxs = np.fromiter((j[0] for j in c1_jobs), dtype=np.int64, count=len(c1_jobs))
            c1_ridxs = np.fromiter((j[1] for j in c1_jobs), dtype=np.int64, count=len(c1_jobs))
            cids_blk = c1_cids[c1_gidxs]
            valid_id = (cids_blk >= 4) & (cids_blk < len(vocab))
            safe_id = np.where(valid_id, cids_blk, 0)
            c_idx = v2c[safe_id]
            ok = valid_id & (c_idx >= 0)
            out_blk = np.full(cids_blk.shape, np.nan, dtype=np.float16)
            rr, cc = np.nonzero(ok)
            out_blk[rr, cc] = sub_logits[c1_ridxs[rr], c_idx[rr, cc]]
            out_c1_tlogits[c1_gidxs] = out_blk
            c1_scored += len(c1_jobs)

        done = min(bstart + batch_size, n_tok_sents)
        if done % (batch_size * 50) < batch_size or done == n_tok_sents:
            dt = time.time() - t_run
            sps = done / max(dt, 1e-3)
            eta = (n_tok_sents - done) / max(sps, 1e-3)
            print(
                f"    [{model_id}] {done:,}/{n_tok_sents:,} sents ({sps:.1f} sent/s, eta {eta/60:.1f}m) | "
                f"nw={nw_scored:,} c1={c1_scored:,}",
                flush=True,
            )

    return {
        "model": model_id,
        "sentences": n_tok_sents,
        "nw_scored": nw_scored,
        "c1_scored": c1_scored,
        "seconds": round(time.time() - t0, 1),
    }


def run_build_kd(args: argparse.Namespace) -> None:
    torch.set_num_threads(args.threads)
    data_dir = os.path.join(args.work_dir, "neural", "data")
    s2_dir = os.path.join(args.work_dir, "neural", "stage2_cache")
    vocab, _ = load_vocab(data_dir)

    s_x = np.load(os.path.join(s2_dir, "s_x.npy"), mmap_mode="r")
    s_lang = np.load(os.path.join(s2_dir, "s_lang.npy"))
    nw_bounds = np.load(os.path.join(s2_dir, "nw_bounds.npy"))
    nw_pos = np.load(os.path.join(s2_dir, "nw_pos.npy"), mmap_mode="r")
    nw_cids = np.load(os.path.join(s2_dir, "nw_cids.npy"), mmap_mode="r")
    c1_bounds = np.load(os.path.join(s2_dir, "c1_bounds.npy"))
    c1_pos = np.load(os.path.join(s2_dir, "c1_pos.npy"), mmap_mode="r")
    c1_cids = np.load(os.path.join(s2_dir, "c1_cids.npy"), mmap_mode="r")

    lens = (s_x[:, 1:] != PAD_ID).sum(axis=1)
    rng = np.random.default_rng(args.seed)

    def pick_sents(lang_code: int, n_max: int) -> np.ndarray:
        cand = np.flatnonzero((s_lang == lang_code) & (lens >= 4))
        rng.shuffle(cand)
        return np.sort(cand[:n_max])

    en_sids = pick_sents(0, args.kd_en_sents)
    mix_sids = pick_sents(2, args.kd_mix_sents)
    qwen_sids = np.sort(np.concatenate([en_sids, mix_sids]))

    nw_tlogits = np.full(nw_cids.shape, np.nan, dtype=np.float16)
    c1_tlogits = np.full(c1_cids.shape, np.nan, dtype=np.float16)

    stats = {
        "qwen_0.5b": _score_teacher_subset(
            "Qwen/Qwen2.5-0.5B",
            "newline",
            qwen_sids,
            s_x, nw_bounds, nw_pos, nw_cids, c1_bounds, c1_pos, c1_cids,
            vocab, nw_tlogits, c1_tlogits,
            batch_size=24,
        )
    }

    np.save(os.path.join(s2_dir, "nw_tlogits_qwen.npy"), nw_tlogits)
    np.save(os.path.join(s2_dir, "c1_tlogits_qwen.npy"), c1_tlogits)
    np.save(os.path.join(s2_dir, "kd_qwen_sids.npy"), qwen_sids.astype(np.int32))
    with open(os.path.join(s2_dir, "kd_qwen_meta.json"), "w", encoding="utf-8") as f:
        json.dump(stats, f, indent=2)
    print(f"[Qwen KD Cache DONE] {json.dumps(stats, indent=2)}", flush=True)


def _masked_kd_loss(
    student_logits: torch.Tensor,
    teacher_logits: torch.Tensor,
    tau: float = 1.5,
    row_weights: torch.Tensor | None = None,
) -> torch.Tensor:
    valid = torch.isfinite(teacher_logits)
    row_ok = valid.sum(dim=-1) >= 4
    if not row_ok.any():
        return student_logits.new_zeros(())
    s = student_logits[row_ok]
    t = teacher_logits[row_ok]
    v = valid[row_ok]
    t_safe = t.masked_fill(~v, -1e9) / tau
    s_safe = s.masked_fill(~v, -1e9) / tau
    p_t = F.softmax(t_safe, dim=-1)
    log_p_s = F.log_softmax(s_safe, dim=-1)
    log_p_t = F.log_softmax(t_safe, dim=-1)
    kl = (p_t * (log_p_t - log_p_s)).masked_fill(~v, 0.0).sum(dim=-1) * (tau * tau)
    if row_weights is not None:
        w = row_weights[row_ok]
        return (kl * w).sum() / w.sum().clamp(min=1e-6)
    return kl.mean()


def run_train_kd(args: argparse.Namespace) -> None:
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
    sampler = AliasSampler(q_neg_np, seed=args.seed + 333)
    p_uni = torch.from_numpy(p_uni_np.astype(np.float32))
    q_neg = torch.from_numpy(q_neg_np.astype(np.float32))

    init_ckpt = args.init_ckpt or os.path.join(ckpt_dir, "best_stage1.pt")
    model, _ = OknrTorchModel.from_checkpoint(init_ckpt, sparse_emb=False)
    model.set_dropout(args.dropout)
    out_ckpt = args.out_ckpt or (
        os.path.join(ckpt_dir, "best_stage2_qwen_qat.pt" if args.qat else "best_stage2_qwen.pt")
    )
    print(
        f"[Stage 2 ({args.phase})] Loaded {init_ckpt} -> {os.path.basename(out_ckpt)} | "
        f"kd_w={args.kd_weight}, tau={args.tau}, qat={args.qat}, drop={args.dropout}",
        flush=True,
    )

    s_x = np.load(os.path.join(s2_dir, "s_x.npy"), mmap_mode="r")
    s_lang = np.load(os.path.join(s2_dir, "s_lang.npy"))
    nw_bounds = np.load(os.path.join(s2_dir, "nw_bounds.npy"))
    nw_pos = np.load(os.path.join(s2_dir, "nw_pos.npy"), mmap_mode="r")
    nw_tidx = np.load(os.path.join(s2_dir, "nw_tidx.npy"), mmap_mode="r")
    nw_cids = np.load(os.path.join(s2_dir, "nw_cids.npy"), mmap_mode="r")
    nw_lps = np.load(os.path.join(s2_dir, "nw_lps.npy"), mmap_mode="r")
    nw_tlogits = np.load(os.path.join(s2_dir, "nw_tlogits_qwen.npy"), mmap_mode="r")

    c1_bounds = np.load(os.path.join(s2_dir, "c1_bounds.npy"))
    c1_pos = np.load(os.path.join(s2_dir, "c1_pos.npy"), mmap_mode="r")
    c1_tidx = np.load(os.path.join(s2_dir, "c1_tidx.npy"), mmap_mode="r")
    c1_cids = np.load(os.path.join(s2_dir, "c1_cids.npy"), mmap_mode="r")
    c1_lps = np.load(os.path.join(s2_dir, "c1_lps.npy"), mmap_mode="r")
    c1_tlogits = np.load(os.path.join(s2_dir, "c1_tlogits_qwen.npy"), mmap_mode="r")

    all_sids = np.arange(len(s_x), dtype=np.int32)
    B = args.batch_size
    steps_per_epoch = len(all_sids) // B
    total_steps = steps_per_epoch * args.epochs

    emb_params = [model.emb.weight, model.out_bias.weight]
    core_params = [p for n, p in model.named_parameters() if not n.startswith(("emb.", "out_bias."))]
    opt = torch.optim.AdamW(
        [
            {"params": emb_params, "lr": args.lr_emb, "weight_decay": 1e-4},
            {"params": core_params, "lr": args.lr_core, "weight_decay": 0.01},
        ]
    )

    dev_cache = DevEvalCache(DEV_JSONL)
    best_score = -1.0
    history: list[dict[str, Any]] = []
    t_start = time.time()

    def do_eval(cur_step: int, tag: str) -> None:
        nonlocal best_score
        scored = score_records_torch(dev_cache, model, w2i, mix_bos=BOS_ID)
        res = sweep_betas(scored, oov_mode="min", norm_mode="raw")
        en_m, nl_m, mx_m = res["best"]["en"], res["best"]["nl"], res["best"]["mix"]
        mean_t3 = (en_m["top3"] + nl_m["top3"] + mx_m["top3"]) / 3.0
        mean_ksr = (en_m["ksr"] + nl_m["ksr"] + mx_m["ksr"]) / 3.0
        composite = 0.5 * mean_t3 + 0.5 * mean_ksr
        print(
            f"\n[{args.phase} Eval {tag} step={cur_step:,}/{total_steps:,}]\n"
            + format_summary(res, f"{args.phase} {tag}"),
            flush=True,
        )
        rec = {
            "step": cur_step, "tag": tag, "beta_next": res["best_beta_next"], "beta_compl": res["best_beta_compl"],
            "en": en_m, "nl": nl_m, "mix": mx_m, "composite": round(composite, 5),
        }
        history.append(rec)
        hist_path = os.path.join(ckpt_dir, f"history_{args.phase}.json")
        with open(hist_path, "w", encoding="utf-8") as f:
            json.dump(history, f, indent=2)
        if composite > best_score:
            best_score = composite
            torch.save(
                {
                    "config": model.config_dict(),
                    "state_dict": model.state_dict(),
                    "step": cur_step,
                    "best_score": best_score,
                    "eval": rec,
                    "qat": args.qat,
                },
                out_ckpt,
            )
            print(f"  *** New best ({os.path.basename(out_ckpt)})! composite={best_score:.5f} ***\n", flush=True)
        model.train()

    do_eval(0, "init")
    rng = np.random.default_rng(args.seed + (777 if args.phase == "2b" else 555))
    step = 0
    loss_ema = None
    model.train()

    for ep in range(1, args.epochs + 1):
        perm = rng.permutation(len(all_sids))
        for bi in range(steps_per_epoch):
            s_ids = all_sids[perm[bi * B : (bi + 1) * B]]
            raw = np.array(s_x[s_ids], dtype=np.int64)
            x = torch.from_numpy(raw[:, :16])
            y = torch.from_numpy(raw[:, 1:17])
            valid_aux = (y != PAD_ID) & (y >= 4)
            x[x == PAD_ID] = UNK_ID

            nw_ls, nw_p, nw_t, nw_c, nw_l, nw_tl, nw_lg = [], [], [], [], [], [], []
            c1_ls, c1_p, c1_t, c1_c, c1_l, c1_tl, c1_lg = [], [], [], [], [], [], []
            for local_i, sid in enumerate(s_ids):
                lg = int(s_lang[sid])
                a, b = int(nw_bounds[sid]), int(nw_bounds[sid + 1])
                if b > a:
                    nw_ls.append(np.full(b - a, local_i, dtype=np.int64))
                    nw_p.append(nw_pos[a:b])
                    nw_t.append(nw_tidx[a:b])
                    nw_c.append(nw_cids[a:b])
                    nw_l.append(nw_lps[a:b])
                    nw_tl.append(nw_tlogits[a:b])
                    nw_lg.append(np.full(b - a, lg, dtype=np.int64))
                a1, b1 = int(c1_bounds[sid]), int(c1_bounds[sid + 1])
                if b1 > a1:
                    c1_ls.append(np.full(b1 - a1, local_i, dtype=np.int64))
                    c1_p.append(c1_pos[a1:b1])
                    c1_t.append(c1_tidx[a1:b1])
                    c1_c.append(c1_cids[a1:b1])
                    c1_l.append(c1_lps[a1:b1])
                    c1_tl.append(c1_tlogits[a1:b1])
                    c1_lg.append(np.full(b1 - a1, lg, dtype=np.int64))

            if not nw_ls:
                continue

            lr_e = cosine_lr(step, 120, total_steps, args.lr_emb, args.lr_emb * 0.05)
            lr_c = cosine_lr(step, 120, total_steps, args.lr_core, args.lr_core * 0.05)
            opt.param_groups[0]["lr"] = lr_e
            opt.param_groups[1]["lr"] = lr_c
            opt.zero_grad(set_to_none=True)

            use_qat = args.qat
            with torch.amp.autocast("cpu", dtype=torch.bfloat16):
                h_seq = model.forward_hidden(x, qat=use_qat)
            h_seq_f = h_seq.float()

            beta_nw = float(rng.uniform(args.beta_nw * 0.85, args.beta_nw * 1.15))
            beta_c1 = float(rng.uniform(args.beta_c1 * 0.85, args.beta_c1 * 1.15))

            ls_t = torch.from_numpy(np.concatenate(nw_ls))
            p_t = torch.from_numpy(np.concatenate(nw_p).astype(np.int64))
            t_t = torch.from_numpy(np.concatenate(nw_t).astype(np.int64))
            c_t = torch.from_numpy(np.concatenate(nw_c, axis=0).astype(np.int64))
            l_t = torch.from_numpy(np.concatenate(nw_l, axis=0).astype(np.float32))
            tl_t = torch.from_numpy(np.concatenate(nw_tl, axis=0).astype(np.float32))
            lg_t = torch.from_numpy(np.concatenate(nw_lg))

            h_nw = h_seq_f[ls_t, p_t]
            pad_nw = c_t == PAD_ID
            oov_nw = c_t == UNK_ID
            safe_c = c_t.masked_fill(pad_nw, 0)
            s_nw_logits = model.score_candidates_batch(h_nw, safe_c, qat=use_qat).float()
            raw_nw = s_nw_logits
            if oov_nw.any():
                iv_nw = (~pad_nw) & (~oov_nw)
                rmin = raw_nw.masked_fill(~iv_nw, 1e9).amin(dim=-1, keepdim=True)
                rmin = torch.where(rmin < 1e8, rmin, torch.zeros_like(rmin))
                raw_nw = torch.where(oov_nw, rmin, raw_nw)
            scores_nw = (l_t + beta_nw * raw_nw).masked_fill(pad_nw, -1e4)

            if args.phase == "poe":
                # Pure Product-of-Experts Stage 2 (ZERO residual anti-correlation!):
                # Keep s_nw_logits in true log-probability space, just like Qwen2.5-0.5B & gpt2-small-dutch!
                s_masked = s_nw_logits.masked_fill(pad_nw, -1e4)
                has_kd = torch.isfinite(tl_t).sum(dim=-1) >= 4
                is_en_kd = (lg_t == 0) & has_kd
                is_mix_kd = (lg_t == 2) & has_kd
                ce_per = F.cross_entropy(s_masked, t_t, reduction="none")
                ce_w = torch.where(is_en_kd, torch.full_like(ce_per, 0.25), torch.ones_like(ce_per))
                loss_nw = (ce_per * ce_w).sum() / ce_w.sum().clamp(min=1e-6)
                kd_w_row = torch.where(is_mix_kd, torch.full_like(ce_per, 0.35), torch.ones_like(ce_per))
                loss_kd_nw = (
                    0.5 * _masked_kd_loss(s_nw_logits, tl_t, tau=1.0, row_weights=kd_w_row)
                    + 0.5 * _masked_kd_loss(s_nw_logits, tl_t, tau=2.0, row_weights=kd_w_row)
                )
                loss = loss_nw + args.kd_weight * loss_kd_nw
            elif args.phase == "2a":
                # Phase 2a: Zero-conflict EN pure Qwen KD + NL/MIX hybrid residual CE (and BOS CE for all!)
                has_kd = torch.isfinite(tl_t).sum(dim=-1) >= 4
                is_en_kd = (lg_t == 0) & has_kd
                is_mix_kd = (lg_t == 2) & has_kd
                ce_per = F.cross_entropy(scores_nw, t_t, reduction="none")
                # Full CE weight on NL/MIX/BOS, gentler CE weight (0.35) on EN mid-sentence where Qwen KD leads
                ce_w = torch.where(is_en_kd, torch.full_like(ce_per, 0.35), torch.ones_like(ce_per))
                loss_nw = (ce_per * ce_w).sum() / ce_w.sum().clamp(min=1e-6)
                kd_w_row = torch.where(is_mix_kd, torch.full_like(ce_per, 0.35), torch.ones_like(ce_per))
                loss_kd_nw = (
                    0.6 * _masked_kd_loss(s_nw_logits, tl_t, tau=1.5, row_weights=kd_w_row)
                    + 0.4 * _masked_kd_loss(s_nw_logits, tl_t, tau=2.5, row_weights=kd_w_row)
                )
                loss = loss_nw + args.kd_weight * loss_kd_nw
            else:
                # Phase 2b (Calibration + QAT): Joint hybrid residual CE + gentle Qwen KD on EN/MIX
                loss_nw = F.cross_entropy(scores_nw, t_t)
                loss_kd_nw = _masked_kd_loss(s_nw_logits, tl_t, tau=args.tau)
                loss = loss_nw + args.kd_weight * loss_kd_nw

            if c1_ls:
                ls1 = torch.from_numpy(np.concatenate(c1_ls))
                p1 = torch.from_numpy(np.concatenate(c1_p).astype(np.int64))
                t1 = torch.from_numpy(np.concatenate(c1_t).astype(np.int64))
                c1 = torch.from_numpy(np.concatenate(c1_c, axis=0).astype(np.int64))
                l1 = torch.from_numpy(np.concatenate(c1_l, axis=0).astype(np.float32))
                tl1 = torch.from_numpy(np.concatenate(c1_tl, axis=0).astype(np.float32))
                h_c1 = h_seq_f[ls1, p1]
                pad_c1 = c1 == PAD_ID
                oov_c1 = c1 == UNK_ID
                safe_c1 = c1.masked_fill(pad_c1, 0)
                s_c1_logits = model.score_candidates_batch(h_c1, safe_c1, qat=use_qat).float()
                raw_c1 = s_c1_logits
                if oov_c1.any():
                    iv_c1 = (~pad_c1) & (~oov_c1)
                    rmin1 = raw_c1.masked_fill(~iv_c1, 1e9).amin(dim=-1, keepdim=True)
                    rmin1 = torch.where(rmin1 < 1e8, rmin1, torch.zeros_like(rmin1))
                    raw_c1 = torch.where(oov_c1, rmin1, raw_c1)
                scores_c1 = (l1 + beta_c1 * raw_c1).masked_fill(pad_c1, -1e4)
                if args.phase == "poe":
                    loss_c1 = F.cross_entropy(s_c1_logits.masked_fill(pad_c1, -1e4), t1)
                else:
                    loss_c1 = F.cross_entropy(scores_c1, t1)
                loss_kd_c1 = _masked_kd_loss(s_c1_logits, tl1, tau=args.tau)
                loss = loss + args.c1_weight * (loss_c1 + args.kd_weight * loss_kd_c1)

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
            if step % 200 == 0:
                print(
                    f"  [{args.phase}] ep={ep}/{args.epochs} step={step:5d}/{total_steps} | "
                    f"loss={loss_ema:.3f} | lr_c={lr_c:.2e} | {(time.time()-t_start)/60:.1f}m",
                    flush=True,
                )
            if step % args.eval_every == 0:
                do_eval(step, f"ep{ep}_s{step}")
        do_eval(step, f"ep{ep}_end")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", required=True, choices=["build-kd", "train-kd"])
    ap.add_argument("--work-dir", default=os.path.join(_LM_DIR, "work"))
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--seed", type=int, default=20261216)

    # build-kd (Qwen2.5-0.5B for EN + MIX only!)
    ap.add_argument("--kd-en-sents", type=int, default=80000)
    ap.add_argument("--kd-mix-sents", type=int, default=15000)

    # train-kd
    ap.add_argument("--phase", choices=["2a", "2b", "poe"], default="2a")
    ap.add_argument("--init-ckpt", default=None)
    ap.add_argument("--out-ckpt", default=None)
    ap.add_argument("--epochs", type=int, default=2)
    ap.add_argument("--batch-size", type=int, default=64)
    ap.add_argument("--lr-emb", type=float, default=6e-4)
    ap.add_argument("--lr-core", type=float, default=3e-4)
    ap.add_argument("--dropout", type=float, default=0.0)
    ap.add_argument("--beta-nw", type=float, default=0.85)
    ap.add_argument("--beta-c1", type=float, default=0.80)
    ap.add_argument("--c1-weight", type=float, default=0.55)
    ap.add_argument("--kd-weight", type=float, default=0.80)
    ap.add_argument("--aux-weight", type=float, default=0.08)
    ap.add_argument("--tau", type=float, default=1.5)
    ap.add_argument("--eval-every", type=int, default=1000)
    ap.add_argument("--qat", action="store_true")

    args = ap.parse_args()
    if args.mode == "build-kd":
        run_build_kd(args)
    else:
        run_train_kd(args)


if __name__ == "__main__":
    main()
