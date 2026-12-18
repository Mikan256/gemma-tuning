> **2026-12-18 追記**: この後のハイブリッドKV最適化（SWA=GPU / global=host RAM）で `long` は 2Kで約31 t/s / prefill約590 t/s、`max` は prefill約250–276 t/s に改善しました。最新値は `bench/responsiveness-optimization.md` と `README.md` を参照。以下の数値は初期最適化時点の記録です。

# Context limit optimization (2026-12-17)

Goal: push usable context far beyond the previous ~48K/56K limit on RTX 2070 Max-Q 8GB (usable 7,785 MiB), without changing the 12B model or its 262,144-token training limit.

Measured via `llama-server /v1/chat/completions` (`predicted_per_second`, `prompt_per_second`, `prompt_n`, seed 42), VRAM via `nvidia-smi`.
Prompt for generation tests: "Explain how photosynthesis works in simple terms." (short) or 200x "The quick brown fox jumps over the lazy dog. " (long prompt, 2016 tokens).

## Results adopted

| Profile | ctx | flags | VRAM start/during | generation | prefill (2016 tok) |
|---|---:|---|---:|---:|---:|
| `long` | 131,072 (128K) | full GPU `-ngl 99 -fa on -np 1 -t 6 -c 131072 -b 1024 -ub 128 -ctk q4_0 -ctv q4_0 -nkvo -md MTP --spec-type draft-mtp -ngld 0 --spec-draft-n-max 3 --spec-draft-sampling probabilistic` | 7,556 / 7,608 MiB | 27.0–27.8 t/s (360 tok) | 515.9 t/s |
| `max` | 262,144 (256K) | full GPU + `-c 262144 -b 2048 -ub 256 -ctk q4_0 -ctv q4_0 -nkvo --no-op-offload`, GPU draft `-ngld 99 --spec-draft-n-max 3 --spec-draft-sampling probabilistic` | 7,452 / 7,454 MiB | 30.8–31.9 t/s (360 tok) | ~119–128 t/s |

Both profiles are served through `scripts/start-server.sh` and verified through the systemd `llama-server.service` (port 9931) with `scripts/theiacode-profile.sh`.

## Key experiments

- Previous GPU-KV limit: 56K ctx at 7,723 MiB (29.7 t/s); 64K OOM.
- `-nkvo` (KV cache in host RAM) + full GPU layers:
  - 128K ctx: 25.0 t/s, VRAM 7,556/7,568 MiB (short prompt); long prompt 18.4 t/s at 80 tok, prefill 515.9 t/s.
  - 192K ctx: 25.2 t/s, VRAM 7,736/7,784 MiB (only ~1 MiB free during long prompt -> rejected as unsafe).
  - 256K ctx without `--no-op-offload`: fails allocating 738–770 MiB CUDA compute pp buffer even at `-ub 32/64/128` and partial layer offload (`-ngl 96–90`); 128K `q8_0` KV + `-nkvo` works (22.3 t/s, 7,618/7,630 MiB).
- `--no-op-offload` at 256K:
  - ub64: 18.3 t/s, VRAM 7,180; ub128: 24.1 t/s, 7,194; ub256: 23.8 t/s, 7,222; ub512: 24.0 t/s, 7,278; ub1024: 23.0 t/s, 7,392.
  - Long prompt 2016 tok: ub256 + b2048 -> 128.0 t/s; ub512 -> 60.0 t/s; GPU draft n3 + ub128 -> 118.8 t/s.
  - GPU draft full with n-max 10 at 256K was pathological (6.4 t/s); n-max 3 is optimal (31.7 t/s, VRAM 7,424/7,450 short prompt).
- Partial layer offload with GPU KV (no `-nkvo`): 64K `-ngl 47` 22.6 t/s (VRAM 7,466), 96K `-ngl 44` 17.5 t/s, 128K `-ngl 42` 15.5 t/s; prefill 354–428 t/s. Beaten by `-nkvo` 128K (516 t/s prefill, 27 t/s gen, ~180 MiB headroom).
- GPU draft partial at 128K with `-nkvo`: `-ngld 3` n-max 10 prob 27.7 t/s at 7,744/7,758 MiB (only ~27 MiB free -> rejected); `-ngld 1` 24.7 t/s; CPU draft n3 25–27 t/s with ~180 MiB headroom -> chosen for `long`.

## theiacode integration

- Switched service profile to `long` (128K) and theiacode model config `limit.context` to `131072`.
- `scripts/theiacode-profile.sh <profile>` updates the unit's `Environment=PROFILE=...` and `~/.config/opencode/opencode.jsonc` context limit, reloads systemd, restarts the service, and waits for health.
- Verified both `long` (health ok, 27.8 t/s via service on port 9931) and `max` (health ok, 31.9 t/s, VRAM 7,452 MiB), then left the service on `long` (128K, 7,556 MiB used / 230 MiB free).
