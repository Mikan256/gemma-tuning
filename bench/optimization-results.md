# Optimization sweep results (2026-12-17)

Environment: RTX 2070 Max-Q (8GB, usable 7,785 MiB), i7-9750H 6C/12T, 15GB RAM, llama.cpp b13400 CUDA 12.8.
Measurement: `llama-server` `/v1/chat/completions` `timings.predicted_per_second`, `seed=42` (some 2-seed checks), prompt "Explain how photosynthesis works in simple terms.", max_tokens 360; VRAM via `nvidia-smi memory.used`.
Submission history: previous profiles were balanced 32K q4 CPU-draft n3 (~30 t/s), quality 16K q8 CPU-draft n3 (~29 t/s), fast 8K q8 GPU-draft n3 (~37–43 t/s), vision 8K q4 CPU-draft (~30 t/s, 6.3s/image).

## Winner profiles

| PROFILE | ctx | KV | ub | draft placement | spec settings | VRAM (start/during) | measured gen t/s |
|---|---:|---|---:|---|---|---:|---:|
| balanced | 32768 | q4_0 | 128 | `-ngld 3` (3/4 layers GPU) | n-max 10, probabilistic | 7717/7725 MiB | 41.7 avg (39.0–42.2) |
| fast | 24576 | q4_0 | 128 | `-ngld 99` (all GPU) | n-max 10, probabilistic | 7703/7711 MiB | 43.4–47.3 |
| quality | 16384 | q8_0 | 64 | `-ngld 1` | n-max 10, probabilistic | 7723/7731 MiB | 36.1 |
| long | 49152 | q4_0 | 256 | `-ngld 0` (CPU) | n-max 3, probabilistic | 7667/7671 MiB | 31.3 |
| vision | 16384 | q4_0 | 128 | `-ngld 99` + mmproj CPU | n-max 10, probabilistic | 7649/7667 MiB | 47.3 text / 43.7 image (4.1s) |

Optional: quality with `-ngld 2` reached 40.8 t/s at 7745/7753 MiB (only ~32 MiB free).
Long variants: 56K ctx = 29.7 t/s, 7723/7727 MiB; 64K OOM. 48K with n-max 4 = 28.4 t/s (worse than n-max 3).

## Key experiments

### MTP n-max sweep (fast: 8K q8, ub128, draft GPU)
| n-max | avg t/s | acceptance | accepted/attempted |
|---:|---:|---:|---:|
| 3 | 37.3 | 60.9% | 231/379 |
| 4 | 35.9 | 52.4% | 243/464 |
| 5 | 32.8 | 44.8% | 248/554 |
| 6 | 30.4 | 40.4% | 254/628 |
| 7 | 27.9 | 35.2% | 255/724 |
| 8 | 43.7 | 33.9% | 261/771 |
| 10 | 44.3 | 31.1% | 270/869 |
| 12 | 43.6 | 25.2% | 268/1062 |
| 16 | 36.5 | 19.0% | ~267/1404 |

- Fast extras: n-max 10 + probabilistic sampling 46–47 t/s; p-min 0.05/+0.10 ~45 t/s; poll 80/100 ~44; backend-sampling ~43.7; ngram combinations added 16 MiB VRAM, no gain (~44.3); n-max 11 43.6; n-max 16 36.5; `-ngld 3` 38.8.
- CPU draft (balanced CPU): n-max 3 = 30.1 t/s, n-max 8/10/12 = 24.5/23.1/21.0 (larger n-max worse); draft threads 4/2 = 19.3/14.3; `-td 12` 29.1; overall CPU threads 6/8/12 = 30.7/30.6/28.9; p-min no gain; ngram no gain.
- Partial GPU draft (balanced 32K q4 ub128, n-max 10): ngld 1/2/3 = 35.1/35.6/38.7 t/s (ub256); with ub128: ngld1 32.8, ngld2 37.5, ngld3 39.5 and n-max 12/prob 41.1; n-max 10 probabilistic avg 41.7 with 2 seeds.
- Quality 16K q8: CPU n3 29.1; ngld1 ub128 n10 prob 35.3; ngld2 ub128 39.6 (VRAM 7763); ngld1 ub64 n10 prob 36.1 (VRAM 7731); ngld2 ub64 40.8 (VRAM 7753).

### Context / KV / ubatch / CUDA env
- 16K q4_0 + GPU draft full ub128 n10 prob: 43.6 t/s, 7649/7657 MiB; 24K q4_0 full GPU: 43.4 t/s, 7703/7711 MiB; 28K: 44.5 t/s, 7731/7739; 30K: 44.1, 7745/7753; 32K full GPU: 43.5, 7757/7765 (~20 MiB free, too tight).
- 32K q4_0 asym KV (q8 K/q4 V or q4 K/q8 V) with GPU draft failed to load draft (OOM); asym KV slowed fast (q8K/q4V n10 prob: 33.3 t/s at 7661 MiB).
- 24K q4_0 ub256 full GPU: 43.3 t/s, 7727/7735 (ub128 marginally faster and 26 MiB smaller).
- 8K q4_0 ub512 full GPU: 43.4, 7705/7713; no speed gain over ub128.
- Long prompt (~1400 tokens) prefill: 563 t/s on balanced 24K partial GPU, 562 t/s with -tb 12 (no change), 562 t/s fast full GPU.
- llama-bench (no MTP): default env pp512 739.8 t/s / tg128 28.2 t/s; GGML_CUDA_MMQ_PREC=q4 728.2/27.6; =q8 725.3/27.3; GGML_CUDA_GRAPH_OPT=0 720.6/27.1. Keep defaults.
- Vision with mmproj CPU (`--no-mmproj-offload`) + optimized GPU draft: text 47.3 t/s, red image -> "Maroon" in 4.1s at 43.7 t/s, VRAM 7649/7667 MiB. GPU mmproj offload previously OOMed during image encode.

### Reference research (subagent T1)
- Draft model has 4 layers (`gemma4-assistant` block_count=4), enabling `-ngld 1/3` partial offload.
- `--reasoning-budget N` / `--reasoning-effort` can cap long `reasoning_content` for lower wall-clock latency if desired (not enabled by default; pass through CLI).
- `GGML_CUDA_FORCE_MMQ` is compile-time only in this prebuilt (not a runtime env).

## Reproduction artifacts
- Harness: `/tmp/opencode/sweep.py`; server logs: `/tmp/opencode/log-*.log`.
- Help/env dump: `bench/llama-flags.txt`.
