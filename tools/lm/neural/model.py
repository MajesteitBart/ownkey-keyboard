"""PyTorch implementation of the OKNR v1 Pre-Norm Causal Transformer reranker.

Architecture matches tools/lm/OKNR_FORMAT.md bit-for-bit:
  - Tied input/output word embeddings emb[V, D] + output logit bias out_bias[V]
  - Learned positional embeddings pos_emb[T, D]
  - L Pre-Norm Transformer blocks with RMSNorm(eps=1e-5), bias-free QKV/Out/Up/Down,
    causal multi-head attention, and SiLU FFN
  - Final RMSNorm(eps=1e-5)

Supports:
  - Fast shared sampled softmax with exact Horvitz-Thompson log-Q correction (Stage 1)
  - Direct candidate-list hybrid residual scoring (Stage 2)
  - Optional Straight-Through Estimator (STE) row-wise INT8 fake quantization (QAT)
  - Exact export to OKNR v1 binary via neural.oknr.write_oknr
"""

from __future__ import annotations

import os
import sys
from typing import Any, Sequence

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
_LM_DIR = os.path.dirname(_THIS_DIR)
if _LM_DIR not in sys.path:
    sys.path.insert(0, _LM_DIR)

from neural.oknr import write_oknr  # noqa: E402


def fake_quant_row_int8(w: torch.Tensor) -> torch.Tensor:
    """Row-wise symmetric INT8 STE fake-quantization matching OKNR_FORMAT.md."""
    with torch.no_grad():
        max_abs = w.abs().amax(dim=-1, keepdim=True)
        scale = max_abs / 127.0
        safe_scale = torch.where(scale > 0, scale, torch.ones_like(scale))
        q = torch.clamp(torch.round(w / safe_scale), -127.0, 127.0)
        dq = torch.where(scale > 0, q * scale, torch.zeros_like(w))
    return w + (dq - w).detach()


class RMSNorm(nn.Module):
    def __init__(self, d: int, eps: float = 1e-5):
        super().__init__()
        self.weight = nn.Parameter(torch.ones(d))
        self.eps = float(eps)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        orig_dtype = x.dtype
        xf = x.float()
        inv_rms = torch.rsqrt(xf.pow(2).mean(dim=-1, keepdim=True) + self.eps)
        return (xf * inv_rms * self.weight.float()).to(orig_dtype)


class OknrBlock(nn.Module):
    def __init__(self, d_model: int, n_heads: int, ffn_dim: int, rms_eps: float = 1e-5, dropout: float = 0.0):
        super().__init__()
        assert d_model % n_heads == 0
        self.d_model = d_model
        self.n_heads = n_heads
        self.head_dim = d_model // n_heads
        self.dropout = float(dropout)

        self.norm1 = RMSNorm(d_model, rms_eps)
        self.w_qkv = nn.Linear(d_model, 3 * d_model, bias=False)
        self.w_out = nn.Linear(d_model, d_model, bias=False)
        self.norm2 = RMSNorm(d_model, rms_eps)
        self.w_up = nn.Linear(d_model, ffn_dim, bias=False)
        self.w_down = nn.Linear(ffn_dim, d_model, bias=False)

    def _lin(self, x: torch.Tensor, lin: nn.Linear, qat: bool) -> torch.Tensor:
        w = fake_quant_row_int8(lin.weight) if qat else lin.weight
        return F.linear(x, w)

    def forward(self, x: torch.Tensor, qat: bool = False) -> torch.Tensor:
        B, T, D = x.shape
        u = self.norm1(x)
        qkv = self._lin(u, self.w_qkv, qat).view(B, T, 3, self.n_heads, self.head_dim)
        q = qkv[:, :, 0].transpose(1, 2)
        k = qkv[:, :, 1].transpose(1, 2)
        v = qkv[:, :, 2].transpose(1, 2)
        drop_p = self.dropout if self.training else 0.0
        o = F.scaled_dot_product_attention(q, k, v, dropout_p=drop_p, is_causal=True)
        o = o.transpose(1, 2).contiguous().view(B, T, D)
        o = self._lin(o, self.w_out, qat)
        if drop_p > 0.0:
            o = F.dropout(o, p=drop_p, training=True)
        x = x + o

        u2 = self.norm2(x)
        m = F.silu(self._lin(u2, self.w_up, qat))
        ff = self._lin(m, self.w_down, qat)
        if drop_p > 0.0:
            ff = F.dropout(ff, p=drop_p, training=True)
        x = x + ff
        return x


class OknrTorchModel(nn.Module):
    def __init__(
        self,
        vocab_size: int,
        d_model: int = 192,
        n_layers: int = 2,
        n_heads: int = 4,
        ffn_dim: int = 384,
        max_ctx: int = 16,
        rms_eps: float = 1e-5,
        emb_scale: float = 1.0,
        dropout: float = 0.0,
        sparse_emb: bool = True,
    ):
        super().__init__()
        self.vocab_size = int(vocab_size)
        self.d_model = int(d_model)
        self.n_layers = int(n_layers)
        self.n_heads = int(n_heads)
        self.ffn_dim = int(ffn_dim)
        self.max_ctx = int(max_ctx)
        self.rms_eps = float(rms_eps)
        self.emb_scale = float(emb_scale)

        self.emb = nn.Embedding(vocab_size, d_model, sparse=sparse_emb)
        self.out_bias = nn.Embedding(vocab_size, 1, sparse=sparse_emb)
        self.pos_emb = nn.Parameter(torch.empty(max_ctx, d_model))
        self.layers = nn.ModuleList(
            [OknrBlock(d_model, n_heads, ffn_dim, rms_eps, dropout=dropout) for _ in range(n_layers)]
        )
        self.final_norm = RMSNorm(d_model, rms_eps)
        self._init_weights()

    def _init_weights(self) -> None:
        nn.init.normal_(self.emb.weight, mean=0.0, std=0.05)
        nn.init.zeros_(self.out_bias.weight)
        nn.init.normal_(self.pos_emb, mean=0.0, std=0.02)
        scale_res = (2.0 * self.n_layers) ** -0.5
        for lay in self.layers:
            nn.init.normal_(lay.w_qkv.weight, mean=0.0, std=0.02)
            nn.init.normal_(lay.w_out.weight, mean=0.0, std=0.02 * scale_res)
            nn.init.normal_(lay.w_up.weight, mean=0.0, std=0.02)
            nn.init.normal_(lay.w_down.weight, mean=0.0, std=0.02 * scale_res)

    def init_bias_from_counts(self, counts: np.ndarray) -> None:
        """Initialize output logit biases to smoothed log unigram probability (zero-meaned over words 4..V-1)."""
        c = np.asarray(counts, dtype=np.float64)
        c = np.maximum(c, 1.0)
        probs = c[4:] / c[4:].sum()
        logp = np.log(probs)
        # Center around 0 so logits sit naturally around [-6, +6]
        logp = logp - logp.mean()
        with torch.no_grad():
            self.out_bias.weight.zero_()
            self.out_bias.weight[0:4, 0] = -8.0
            self.out_bias.weight[4:, 0] = torch.from_numpy(logp.astype(np.float32))

    def set_dense_embeddings(self) -> None:
        """Convert sparse embedding layers to dense (needed for AdamW/QAT in Stage 2)."""
        if not self.emb.sparse:
            return
        new_emb = nn.Embedding(self.vocab_size, self.d_model, sparse=False)
        new_bias = nn.Embedding(self.vocab_size, 1, sparse=False)
        with torch.no_grad():
            new_emb.weight.copy_(self.emb.weight)
            new_bias.weight.copy_(self.out_bias.weight)
        self.emb = new_emb
        self.out_bias = new_bias

    def set_dropout(self, p: float) -> None:
        for lay in self.layers:
            lay.dropout = float(p)

    def forward_hidden(self, token_ids: torch.Tensor, qat: bool = False) -> torch.Tensor:
        """Return hidden states h[B, T, D] for input token_ids[B, T]."""
        B, T = token_ids.shape
        e = self.emb(token_ids)
        if qat:
            e = fake_quant_row_int8(e)
        if self.emb_scale != 1.0:
            e = e * self.emb_scale
        x = e + self.pos_emb[:T].unsqueeze(0).to(e.dtype)
        for lay in self.layers:
            x = lay(x, qat=qat)
        return self.final_norm(x)

    def score_candidates_batch(
        self, h: torch.Tensor, cand_ids: torch.Tensor, qat: bool = False
    ) -> torch.Tensor:
        """Score candidate IDs[N, K] given hidden states h[N, D] -> logits[N, K]."""
        W = self.emb(cand_ids)  # [N, K, D]
        if qat:
            W = fake_quant_row_int8(W)
        b = self.out_bias(cand_ids).squeeze(-1)  # [N, K]
        return torch.einsum("nd,nkd->nk", h, W) + b

    def shared_sampled_softmax_loss(
        self,
        h_flat: torch.Tensor,
        y_flat: torch.Tensor,
        neg_ids: torch.Tensor,
        p_uni: torch.Tensor,
        q_neg: torch.Tensor,
        qat: bool = False,
    ) -> torch.Tensor:
        """Exact Horvitz-Thompson log-Q corrected shared sampled softmax loss."""
        N = y_flat.numel()
        K_neg = neg_ids.numel()
        pool, inv = torch.unique(torch.cat([y_flat, neg_ids]), return_inverse=True)
        labels = inv[:N]
        W = self.emb(pool)
        if qat:
            W = fake_quant_row_int8(W)
        b = self.out_bias(pool).squeeze(-1)
        logits = F.linear(h_flat, W, b).float()

        # Inclusion probability pi_c = 1 - (1 - p_uni[c])^(N-1) * (1 - q_neg[c])^K_neg
        # Computed in log-space for numerical precision:
        # log(1 - pi_c) = (N-1)*log1p(-p_uni) + K_neg*log1p(-q_neg)
        with torch.no_grad():
            pu = p_uni[pool]
            qn = q_neg[pool]
            log_miss = (N - 1) * torch.log1p(-pu.clamp(max=0.999999)) + K_neg * torch.log1p(-qn.clamp(max=0.999999))
            # pi = -expm1(log_miss)
            pi = (-torch.expm1(log_miss)).clamp(min=1e-7, max=1.0)
            log_pi = torch.log(pi)

        # Unbiased importance weighting: subtract log(pi_c) from all negatives, 0 from true target
        logits = logits - log_pi.unsqueeze(0)
        row_idx = torch.arange(N, device=logits.device)
        logits[row_idx, labels] = logits[row_idx, labels] + log_pi[labels]
        return F.cross_entropy(logits, labels)

    def config_dict(self) -> dict[str, Any]:
        return {
            "vocab_size": self.vocab_size,
            "d_model": self.d_model,
            "n_layers": self.n_layers,
            "n_heads": self.n_heads,
            "ffn_dim": self.ffn_dim,
            "max_ctx": self.max_ctx,
            "rms_eps": self.rms_eps,
            "emb_scale": self.emb_scale,
        }

    def export_oknr(
        self,
        path: str | os.PathLike[str],
        vocab: Sequence[str],
        meta: dict[str, Any] | None = None,
        bias_shift: float = 0.0,
    ) -> dict[str, Any]:
        """Export model weights to INT8 OKNR v1 binary file."""
        sd = {k: v.detach().cpu().float().numpy() for k, v in self.state_dict().items()}
        emb_w = sd["emb.weight"]
        emb_b = sd["out_bias.weight"].reshape(-1).copy()
        if bias_shift != 0.0:
            emb_b[4:] += np.float32(bias_shift)
        pos_emb = sd["pos_emb"]
        layers = []
        for l in range(self.n_layers):
            p = f"layers.{l}."
            layers.append(
                {
                    "norm1": sd[p + "norm1.weight"],
                    "w_qkv": sd[p + "w_qkv.weight"],
                    "w_out": sd[p + "w_out.weight"],
                    "norm2": sd[p + "norm2.weight"],
                    "w_up": sd[p + "w_up.weight"],
                    "w_down": sd[p + "w_down.weight"],
                }
            )
        final_norm = sd["final_norm.weight"]
        return write_oknr(
            path,
            vocab=vocab,
            emb_weights=emb_w,
            emb_bias=emb_b,
            pos_emb=pos_emb,
            layers=layers,
            final_norm=final_norm,
            n_heads=self.n_heads,
            rms_eps=self.rms_eps,
            emb_scale=self.emb_scale,
            meta=meta,
        )

    @classmethod
    def from_checkpoint(cls, ckpt_path: str | os.PathLike[str], sparse_emb: bool = False) -> tuple["OknrTorchModel", dict]:
        ckpt = torch.load(ckpt_path, map_location="cpu", weights_only=False)
        cfg = ckpt["config"]
        model = cls(**cfg, sparse_emb=sparse_emb)
        model.load_state_dict(ckpt["state_dict"])
        model.eval()
        return model, ckpt
