# Speed & responsiveness optimization (2026-12-18)

Goal: maximize generation throughput and interactive responsiveness (prefill/TTFT-style latency) while keeping the Gemma 4 12B QAT Q4_K_M model, context capacity (128K/256K), quality, and a small memory footprint.

All measurements: RTX 2070 Max-Q 8GB (usable 7,785 MiB), i7-9750H 6C/12T, 15.8GB RAM, omp threads 6, q4_0 KV, MTP draft, sampling temp 0.6/top_k 64/top_p 0.9/min_p 0.05/repeat_penalty 1.1.
Prompt for 2K tests: `"The quick brown fox jumps over the lazy dog. "*200 + " Explain photosynthesis briefly."` (2,021 tokens). Each config runs a fresh request then a second identical (prompt-cached) request; `gen2` is warm-context decode throughput. VRAM via `nvidia-smi`.

## Result (adopted)

- Custom build: `bin/llama.cpp/llama-b13435-hybrid/` — llama.cpp tag b13435 source + small patch (`scripts/patches/llama-kv-cache-swa-hybrid.patch`) + official b13435 `libggml-cuda.so` reused; CPU backend compiled natively for AVX2/FMA (`clang 23`). `scripts/env.sh` selects this dir and exports `LLAMA_KV_OFFLOAD_SWA=1`.
- Patch effect: when `-nkvo` (KV cache in host RAM) is used, **SWA (sliding-window) layers' KV (40 layers, fixed ~90 MiB) is placed on GPU**, while the **8 global layers' KV remains in host RAM** (~576 MiB at 128K). This removes most CPU attention work (CPU/GIL bottleneck) without exceeding VRAM.
- `long` 128K (`-c 131072 -b 1024 -ub 128 -ctk q4_0 -ctv q4_0 -nkvo`, CPU MTP draft `-ngld 0 --spec-draft-n-max 3 --spec-draft-sampling probabilistic`):
  - Before hybrid (official b13435): 2K ctx 23.6–23.8 t/s gen, 2K prefill ~550 t/s; VRAM 7,556 / 7,604 MiB; 8K ctx 25.1 t/s, 16K ctx 20.4 t/s.
  - **After hybrid**: 2K ctx **31.1 / 30.6 t/s**, prefill **581–598 t/s** (per-process tune 597.9), VRAM **7,666 / 7,694 MiB** (headroom ~91 MiB); 8K ctx **29.4 t/s** (prefill 575 t/s), 16K ctx **25.4 t/s** (prefill 525 t/s). Cached second request (240 tokens) took 7.88s wall.
  - Host RAM: KV cache 666 MiB -> ~576 MiB; measured service process `VmRSS` ~2.38 GiB, `VmData` ~1.57 GiB. Startup transient `VmHWM` remains ~7.3 GiB while copying the 6.9GB model to GPU.
- `max` 256K (`-c 262144 -b 1024 -ub 128 -nkvo --no-op-offload`, GPU draft `-ngld 99 --spec-draft-n-max 3 prob`):
  - Before hybrid: 2K ctx gen ~12.6 t/s, prefill 116–128 t/s, VRAM 7,452 MiB.
  - **After hybrid**: 2K ctx gen **18.5–20.1 t/s** in isolated tune (**9.5–13.4 t/s** in one service run under load; treat as ~10–20 t/s), prefill **252–276 t/s**, VRAM **7,546 / 7,568 MiB** (headroom ~217 MiB). Much more usable 256K mode.
- Other profiles (no `-nkvo`, so patch inactive): `balanced` 2K warm 40.8 t/s, `fast` 44.2 t/s with hybrid build (same behavior as official b13435; hybrid build works for all profiles).
- `llama-bench` hybrid build (ub128): pp256 692.21 t/s, tg64 27.38 t/s; `llama-cli`/`chat.sh` default fast works (40.9 t/s), VRAM same.

## Experiments / evidence

### Baseline b13400 vs b13435 (official)
- llama-bench q4_0: b13400 pp512 726.56 / tg128 27.51 t/s; b13435 pp512 740.69 / tg128 27.49 t/s (~+1–2% prefill).
- Adopted b13435 as base of custom build.

### Long 128K tuning (official b13435 unless noted)
| Variant | 2K gen (t/s) | prefill (t/s) | VRAM (MiB) | Note |
|---|---:|---:|---:|---|
| base ub128 t6 nmax3 prob | 23.6–23.8 | 517–550 | 7,556–7,604 | CPU-bound: CPU ~50% (6 threads), GPU ~56% |
| no draft | 17.3–17.6 | 504.9 | 7,554–7,598 | draft adds ~6–7 t/s |
| `-ub 256 -b 1024` | 23.6–24.7 | 564.2 | 7,640–7,682 | more prefill, headroom 103 MiB |
| `-ub 256 -b 2048` | 21.6–23.8 | 531–547 | 7,640–7,682 | no benefit over b1024 |
| threads 8 / 12 | 22.6 / 20.2 | 501 / 463 | same | 6 threads best |
| `-tb 12` | 19.7 | 446 | same | worse |
| CPU range 0-5 strict, prio 1, td8 | 21.3–21.8 | 528–538 | same | no gain |
| nmax 2 / 4 | 22.0 / 19.5 | 533 / 525 | same | nmax3 best |
| greedy vs probabilistic | 20.7 vs 21.3 | 515 vs 551 | same | probabilistic best |
| `--poll 80/100`, backend-sampling | ~44 (fast-proto) | n/a | n/a | no gain on fast; not adopted |
| `GGML_CUDA_REGISTER_HOST=1` | 23.2–23.4 | 507–566 | same | no significant gain |
| GPU draft `-ngld 3` quant draft KV, ub64 | OOM/request crash | 421 | 7,754→7,784 | doesn't fit at 128K |
| GPU draft `-ngld 2` quant draft KV, ub64 | 24.6–24.8 | 420 | 7,736→7,784 | 1 MiB free during; too risky |
| **hybrid SWA GPU (patch) ub128** | **30.6–31.1** | **581–598** | **7,666–7,694** | **adopted long** |
| hybrid ub64 | 29.3 | 509 | 7,644–7,670 | more headroom (115MiB) but lower prefill |
| hybrid ub256 | 16.2 / 29.5 | 373.9 | 7,716→7,728 | unstable/slow; not used |
| hybrid b2048, t8, nmax2, nmax4, greedy, td8 | 30.6 / 29.5 / 29.9 / 27.1 / 25.8 / 28.9 | 561–571 | same | no improvement over hybrid ub128 t6 nmax3 |

### Context scaling (hybrid vs official long)
| ctx | official gen (t/s) | hybrid gen (t/s) | hybrid prefill (t/s) |
|---:|---:|---:|---:|
| 2K | 23.6–23.8 | **30.6–31.1** | 581–598 |
| 8K | 23.4–25.1 | **29.4** | 575 |
| 16K | 20.4 | **25.4** | 525 |

Other context options: GPU KV partial offload 48K full `-ngl 99` 31.6 t/s / prefill 637 / VRAM 7,666; 56K full 30.9 / 625 / 7,722; 64K full ub64 27.2 / 522 / 7,728; 64K -ngl48 27.2 / 589 / 7,636. Hybrid 128K matches/exceeds these while keeping 2×–2.7× context.

### Hybrid build details
- Source: llama.cpp tag b13435 (`0c93da0d76cbbb62489684e048407cfeff73bd31`).
- Patch: `scripts/patches/llama-kv-cache-swa-hybrid.patch` (adds `#include <cstdlib>` and env-gated SWA layer KV placement in `llama_kv_cache::llama_kv_cache`; only activates when `-nkvo` and `LLAMA_KV_OFFLOAD_SWA=1` and layer device is non-CPU).
- CPU-only CMake build (no CUDA compiler needed): `-DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=OFF -DGGML_AVX=ON -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON -DGGML_BMI2=ON` with clang 23; copied official b13435 `libggml-cuda.so` into the hybrid bin dir. Verified `llama-server`/`llama-cli`/`llama-bench` load CUDA0 and CPU backend.
- Official `libggml-cuda.so` ABI works with our `libggml-base.so.1.3.0` (same source tag/soname). Full official b13435 and b13400 dirs remain as fallback.

## Notes / caveats
- `long` headroom dropped from ~180 MiB to **~91 MiB** due to 90 MiB SWA KV on GPU. Close GPU-using apps if OOM.
- Idle host KV pages can be swapped to zram (`/proc/swaps`: zram 2.6GB used after 24h idle; process `VmSwap` ~1.6GB). After idle, first request was still ~2.6s for short 64-token request; fresh warm numbers are measured after start. User cgroup lacks memory controller delegation, so `MemorySwapMax=0` is not available without root.
- `max` timing varied more (10–20 t/s) likely due CPU `--no-op-offload` ops and system load; 256K mode is intended for occasional huge-context use, `long` 128K is the default theiacode profile.
- theiacode: service `llama-server.service` runs `PROFILE=long` (port 9931, model `local-llama/gemma-4-uncensored`, context 131072) via `scripts/theiacode-profile.sh long`; verified active & health ok; `scripts/theiacode-profile.sh max` switches to 256K and back.
