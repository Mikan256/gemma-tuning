# Purpose-split tuning: dev subagent vs chat/roleplay (2026-12-18)

Requirement: use local Gemma 4 12B for (1) development subagents (search / exploration / translation / tool calls) and (2) AI chat (roleplay), split into two purpose-tuned profiles.

## Final setup

| Role | Profile / service | Engine | Reasoning | Sampling (server default) | Purpose |
|---|---|---|---|---|---|
| Development subagent | `dev` / `llama-server.service` port 9931 / theiacode `local-llama` | Hybrid KV 128K (`-c 131072 -b 1024 -ub 128 -ctk q4_0 -ctv q4_0 -nkvo`, full GPU layers, CPU MTP n-max 3) | `--reasoning off` | temp 0.3 / top_k 64 / top_p 0.9 / min_p 0.05 / repeat_penalty 1.05 | deterministic, concise, fast tool calls/translation |
| AI chat / roleplay | `chat` / `llama-server-chat.service` port 9932 / theiacode `local-llama-chat` | same hybrid KV 128K engine | `--reasoning off` | temp 0.8 / top_k 64 / top_p 0.95 / min_p 0.05 / repeat_penalty 1.1 / presence_penalty 0.1 | creative, in-character, anti-repetition |
| Existing `long` | author defaults | same engine | default | temp 0.6 / 64 / 0.9 / 0.05 / 1.1 | generic 128K |

Both roles use the same 128K hybrid KV engine (31 t/s @2K, ~590 t/s prefill, VRAM 7,666–7,694 MiB), so context capability and speed are preserved; only behavior (sampling + thinking) differs.

## Why reasoning OFF for both

Probe on hybrid 128K, author sampling, 3 tasks (translation / roleplay / tool call), seed 42:

| Mode | Translation | Roleplay (system+user) | Tool call (`read_file`) |
|---|---|---|---|
| default (reasoning on, budget -1) | 12.1 s, 386 tokens (990 char thought) | 27.1 s, 731 tokens (1704 char thought), 194 char reply | 2.9 s, 94 tokens |
| `--reasoning-budget 256` | 8.9 s, 276 tokens | 16.0 s, 372 tokens | 2.8 s, 94 tokens |
| `--reasoning-budget 512` | 12.5 s, 386 tokens | 25.6 s, 630 tokens | 2.9 s, 94 tokens |
| **`--reasoning off`** | **0.9 s, 17 tokens**, same translation | **5.0 s, 112 tokens**, 196 char in-character reply | **0.6 s, 17 tokens**, valid tool_call |

- `--reasoning off` still produced correct translations (identical Japanese text), valid roleplay (in-character Elena reply), and correct tool_calls (`read_file` with `{"path":"README.md"}`).
- Override for complex tasks: `REASONING=on` or `REASONING_BUDGET=N` (auto-reasoning on).

## Sampling candidates

Dev low-temp vs author (server defaults later applied):
- `dev_det` temp 0.25 / top_k 64 / top_p 0.9 / min_p 0.05 / repeat 1.05: translation correct (2 sentences), tool calls `grep_files {"pattern":"llama-b13435-hybrid"}` and `read_file {"path":"scripts/theiacode-profile.sh"}` valid, 0.78–0.94 s.
- `dev_author` temp 0.6 / repeat 1.1: same tool calls, 0.66–0.99 s. Adopted dev preset: temp 0.3 (slightly above 0.25), repeat 1.05, keeping top_k 64/top_p 0.9/min_p 0.05.

Roleplay creative candidates (same prompt; system: calm veteran guild receptionist, ~200 chars):
| Candidate | wall / tokens | output length | output character |
|---|---:|---:|---|
| author: temp 0.6 / top_p 0.9 / repeat 1.1 (no presence) | 4.95s / 112 | 196 chars | good, plain dialogue |
| A: temp 0.8 / top_p 0.95 / repeat 1.05 / presence 0.1 | 7.10s / 150 | 238 chars | descriptive action + dialogue, vivid |
| B: temp 0.9 / top_k 80 / top_p 0.95 / repeat 1.05 / presence 0.15 | 6.39s / 134 | 208 chars | coherent, more variation |
| C: temp 0.75 / top_p 0.95 / repeat 1.1 / presence 0.1 | 6.78s / 144 | 225 chars | coherent, scene-rich |
| D: temp 0.8 / top_p 0.95 / repeat 1.1 / presence 0.1 / frequency 0.05 | 7.34s / 146 | 245 chars | coherent |

Adopted `chat`: temp 0.8 / top_k 64 / top_p 0.95 / min_p 0.05 / repeat_penalty 1.1 / presence_penalty 0.1 (between A/C/D; mild presence penalty helps long RP avoid repetition; frequency penalty left 0).
All candidates preserved character, Japanese instruction, and no refusals on benign prompts.

## Implementation

- `scripts/start-server.sh`: added `dev` and `chat` profiles; per-profile `SAMPLING` arrays and `PROFILE_REASONING` default; logic for `REASONING=on|off|auto` and `REASONING_BUDGET`.
- `scripts/chat.sh`: default `PROFILE=chat` (roleplay); same per-profile sampling/reasoning support; direct `llama-cli` mode verified one-shot OK with server stopped.
- `scripts/mode.sh`: starts `llama-server.service` (dev, 9931) or `llama-server-chat.service` (chat, 9932), waits for health; `status` / `stop`.
- `~/.config/systemd/user/llama-server.service`: `Environment=PROFILE=dev`, port 9931, `Conflicts=llama-server-chat.service`.
- `~/.config/systemd/user/llama-server-chat.service`: `Environment=PROFILE=chat`, port 9932, `Conflicts=llama-server.service` (disabled at boot; started on demand via `mode.sh chat` / `gemma-chat`).
- `scripts/chat-repl.py`: streaming `/v1/chat/completions` terminal client for port 9932; commands `/exit`, `/clear`, `/system <text>`, `/help`; `SYSTEM_PROMPT` env for persona; `CHAT_MAX_TOKENS` default 4096.
- `/home/mikan/.local/bin/gemma-chat`: runs `mode.sh chat` then `chat-repl.py` (supports interactive and one-shot args); prints hint to run `mode.sh dev` to return.
- `~/.config/opencode/opencode.jsonc`: two provider entries:
  - `local-llama` → `http://127.0.0.1:9931/v1` (Dev/Subagent display name; default model `local-llama/gemma-4-uncensored`)
  - `local-llama-chat` → `http://127.0.0.1:9932/v1` (Roleplay/Chat display name; `local-llama-chat/gemma-4-uncensored`)
- `scripts/theiacode-profile.sh`: added `dev` (context 131072) and usage; note chat server is managed by `mode.sh`.

## Verification (2026-12-18)

- `bash -n` on all scripts OK.
- `theiacode-profile.sh dev`: service active, `/props` default params `temperature 0.3, top_k 64, top_p 0.9, min_p 0.05, repeat_penalty 1.05`, n_ctx 131072; `theiacode models` lists `local-llama/gemma-4-uncensored` and `local-llama-chat/gemma-4-uncensored`.
- dev endpoint: translation 0.79s (12 tokens, reasoning_len 0), tool call 0.91s (`grep_files` args `{"pattern":"MTP_MODEL"}`, reasoning_len 0).
- `mode.sh chat`: dev inactive, chat active on 9932, VRAM 7,666/7,694 MiB; `/props` default params `temperature 0.8, top_k 64, top_p 0.95, min_p 0.05, repeat_penalty 1.1, presence_penalty 0.1`; roleplay reply 7.05s / 197 chars / reasoning_len 0.
- `gemma-chat` one-shot returned "こんにちは"; interactive piped session streamed response and `/exit` printed dev-return hint.
- `mode.sh dev`: chat inactive, dev active health ok; `theiacode run --model local-llama/gemma-4-uncensored --archived "Reply with exactly: OK"` → OK.
- Direct `./scripts/chat.sh "Reply with exactly: OK"` (server stopped) → OK (default chat profile).

## 追加性能改善: reasoning OFF 向け MTP n-max 2 (2026-12-18)

役割別プロファイルは `--reasoning off` のため、従来の thinking 前提の MTP チューニング (n-max 3) を見直しました。
`ab.py`（2Kプロンプトをキャッシュ後、同一プロンプトで 320 tokens × 3 seeds 42/43/44 を生成し平均）実測:

| 設定 (hybrid 128K, reasoning off) | gen 平均 | 内訳 (3 runs) | accepted / drafted |
|---|---:|---|---|
| dev sampling + n-max 3 | 27.25 t/s | 25.5, 28.9, 27.3 | 170/285, 183/255, 212/319 |
| **dev sampling + n-max 2** | **29.94 t/s (+9.9%)** | 29.8, 29.8, 30.2 | 137/190, 191/254, 194/250 |
| dev sampling + n-max 1 | 28.80 t/s | 29.1, 28.4, 28.9 | 146/172, 143/176, 145/173 |
| chat sampling + n-max 3 | 24.20 t/s | 28.3, 18.5, 25.8 | 159/222, 205/315, 205/339 |
| **chat sampling + n-max 2** | **28.73 t/s (+18.7%)** | 28.0, 29.1, 29.1 | 171/244, 150/200, 139/184 |
| chat sampling + n-max 1 | 28.37 t/s | 28.0, 28.8, 28.3 | 138/172, 146/172, 120/144 |
| chat sampling + n-max 3 greedy | 28.5 t/s (単発) | - | 107/153 |
| chat sampling no draft | 23.6 t/s (単発) | - | - |

安定環境での再計測 (dev n2) 29.27 t/s（runs 28.9, 29.3, 29.7、公式CPUバックエンドでも 28.95 t/s で同等）。
`-t 8` は 29.74 t/s、`-t 12`/`-td 12` は 16.4 t/s に低下（6スレッドが最適）。
MTP ドラフトファイルは既に全行列 Q4_0（242MiB、F32 norm のみ）で、これ以上の軽量化余地なし。

その他の試行:
- 4層MTPのGPU部分オフロード (`-ngld 1` + draft KV q4 + n-ubatch64, main ub64): CUDA OOM（VRAM余裕 約91MiBでは不足）。
- 公式 b13435 CPUバックエンド (haswell/OpenMP) をハイブリッド libs で差し替え: 有意差なし (28.95 vs 29.27 t/s) → 自前ビルド維持。
- `GGML_CUDA_REGISTER_HOST`、CPU affinity/priority、`-b 2048` なども既試行で有意差なし。

反映: `scripts/start-server.sh` / `scripts/chat.sh` の `dev`・`chat` を `--spec-draft-n-max 2` に変更。
