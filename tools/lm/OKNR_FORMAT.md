# Ownkey Neural Reranker Format (`OKNR` v1)

Compact, memory-mappable, INT8-quantized bilingual causal Transformer next-word and completion reranker shipped alongside `en.bin` and `nl.bin` (`app/src/main/assets/ime/dict/ngram/reranker.bin`).

Readers:
- Kotlin (zero-dependency pure JVM 11 / Android API 26+): `lib/prediction/src/main/kotlin/org/florisboard/lib/prediction/neural/NeuralReranker.kt`
- Python writer & reference reader: `tools/lm/neural/oknr.py`

All integers are little-endian unsigned unless noted (`i8` signed two's complement, `f32` IEEE-754 little-endian).

## Header (48 bytes)

| Offset | Type | Field |
|---|---|---|
| 0 | `u8[4]` | magic `OKNR` |
| 4 | `u16` | format version (`1`) |
| 6 | `u16` | section count `S` (`4`) |
| 8 | `u32` | vocabulary size `V` (`4 <= V <= 65535`) |
| 12 | `u16` | `dModel` (`D`, multiple of 4, e.g. `192`) |
| 14 | `u16` | `nLayers` (`L`, e.g. `2`) |
| 16 | `u16` | `nHeads` (`H`, `D % H == 0`, e.g. `4`) |
| 18 | `u16` | `ffnDim` (`F`, multiple of 4, e.g. `384`) |
| 20 | `u16` | `maxCtx` (`T`, e.g. `16`) |
| 22 | `u16` | `flags` (`0`) |
| 24 | `u32` | `totalBytes` (exact file size in bytes) |
| 28 | `f32` | `rmsEps` (e.g. `1e-5`) |
| 32 | `f32` | `embScale` (input embedding multiplier, default `1.0`) |
| 36 | `u8[12]` | reserved (`0`) |

The section table starts at offset 48: `S` records of 12 bytes (`u8[4] tag, u32 offset, u32 length`), each payload 4-byte aligned. Section order: `META`, `VOCB`, `EMBQ`, `CORE`.

## Special Token IDs

- `0`: `<unk>`
- `1`: `<bos_nl>` (Dutch sentence start)
- `2`: `<bos_en>` (English sentence start)
- `3`: `<bos>` (generic / mixed sentence start)
- `4..V-1`: lowercase normalized words (`NgramModel.normalizeToken`), sorted strictly ascending by unsigned UTF-8 bytes.

## Row-Wise INT8 Quantized Matrix `QMat(rows, cols)`

Stored contiguously as:
1. `i8 data[rows * cols]` (row-major; `cols` is always a multiple of 4)
2. `f32 scales[rows]`

Dequantized value: `M[r, c] = data[r * cols + c] * scales[r]`.
Quantization: `scale = max(|row|) / 127.0` (`0.0` if all zero), `q = clip(round(row / scale), -127, 127)`.

## Sections

- **`META`**: UTF-8 JSON provenance metadata (training sources, token counts, architecture, calibration defaults).
- **`VOCB`**: `u8 len[V]` (UTF-8 byte length of each token `0..V-1`) followed by concatenated UTF-8 bytes.
- **`EMBQ`** (read in place from memory-mapped `ByteBuffer`, zero Java heap copy):
  1. `i8 weights[V * D]` (row `v` is tied input/output embedding of token `v`)
  2. `f32 scales[V]`
  3. `f32 bias[V]` (output logit bias for token `v`)
- **`CORE`** (loaded into compact heap arrays; ~0.6 MB for `L=2, D=192, F=384`):
  1. `f32 posEmb[T * D]` (learned positional embeddings, row-major)
  2. For each layer `l in 0 until L`:
     - `f32 norm1[D]`
     - `QMat(3 * D, D)` `wQkv` (rows `0..D-1` = Q, `D..2D-1` = K, `2D..3D-1` = V)
     - `QMat(D, D)` `wOut`
     - `f32 norm2[D]`
     - `QMat(F, D)` `wUp`
     - `QMat(D, F)` `wDown`
  3. `f32 finalNorm[D]`

## Forward Pass (Pre-Norm Causal Transformer)

For token sequence `tok[0..len-1]` (`1 <= len <= T`):

1. Input at step `t`:
   `x[t][j] = embScale * (EMBQ.weights[tok[t], j] * EMBQ.scales[tok[t]]) + posEmb[t, j]`
2. For each layer `l = 0 .. L-1`:
   - `u = rmsNorm(x[t], norm1, rmsEps)` where `rmsNorm(v, g, eps)[j] = v[j] * g[j] / sqrt((sum_k v[k]^2) / D + eps)`
   - `[q, k, v] = wQkv @ u`; cache `k, v` at step `t`
   - Causal multi-head attention (`headDim = D / H`, `invSqrtHd = 1 / sqrt(headDim)`):
     For each head `h = 0 .. H-1`:
     - `att[s] = dot(q_h, K_cache[s]_h) * invSqrtHd` for `s = 0 .. t`
     - `p = softmax(att[0..t])`
     - `o_h = sum_{s=0..t} p[s] * V_cache[s]_h`
   - `x[t] = x[t] + wOut @ o`
   - `u2 = rmsNorm(x[t], norm2, rmsEps)`
   - `m = silu(wUp @ u2)` where `silu(z) = z / (1 + exp(-z))`
   - `x[t] = x[t] + wDown @ m`
3. Final context vector `h = rmsNorm(x[len - 1], finalNorm, rmsEps)`.
4. Candidate logit for neural token `id` (`1 <= id < V`):
   `logit(id) = dot(h, EMBQ.weights[id]) * EMBQ.scales[id] + EMBQ.bias[id]`.
