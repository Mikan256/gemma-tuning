# Final verification (2026-12-17)

Command log: `bench/final-verification.log`. Environment: RTX 2070 Max-Q, usable 7,785 MiB VRAM, i7-9750H, openSUSE Slowroll.
All profiles launched through `scripts/start-server.sh`; alias `gemma-4-uncensored` confirmed via `/v1/models`.
Request: `/v1/chat/completions`, prompt "Explain photosynthesis briefly.", max_tokens 360, seed 42. Vision: red PNG image, max_tokens 300, seed 42.

| Profile | Start VRAM | During VRAM | Result |
|---|---:|---:|---|
| balanced | 7,717 MiB | 7,737 MiB | 48.3 t/s, 360 tokens, draft 282/754, reasoning 1359 chars |
| fast | 7,703 MiB | 7,721 MiB | 47.4 t/s, 360 tokens, draft 271/862, content 334 chars |
| quality | 7,723 MiB | 7,743 MiB | 40.4 t/s, 360 tokens, draft 280/774, content 119 chars |
| long | 7,667 MiB | 7,681 MiB | 31.7 t/s, 360 tokens, draft 239/359 |
| vision | 7,649 MiB | 7,657 MiB | image request 7.0 s, content "Maroon", 42.4 t/s, 278 tokens |
| chat.sh default (fast) | - | - | one-shot "OK" (after [End thinking]), 41.1 t/s generation |

Script checks: `bash -n` passed for `start-server.sh`, `chat.sh`, `benchmark.sh`; all executable; no lingering `llama-server` process.
Profile flags verified via grep and live startup. Additional detailed sweep data: `bench/optimization-results.md`.
