# Gemma Harness Mobile API

FastAPI server on the PC that lets the Android native app (`android/`) use the local Gemma 4 `chat`/`dev` llama-servers.

- API contract: [`API_CONTRACT.md`](API_CONTRACT.md)
- Implementation: `server.py` (FastAPI + SQLite + httpx + SSE)
- Tests: `tests/test_api.py` (pytest; 19 tests, no network/llama needed)

## Run locally

```bash
cd /home/mikan/Development/localllm
python3 -m venv .venv-harness
.venv-harness/bin/pip install -r mobile/requirements.txt
# foreground (development)
GEMMA_HARNESS_HOST=0.0.0.0 GEMMA_HARNESS_PORT=8787 \
  .venv-harness/bin/python -m uvicorn mobile.server:app --app-dir . --host 0.0.0.0 --port 8787
```

systemd user service sample: `../configs/systemd/gemma-harness.service`.

## Configuration

| Env | Default | Purpose |
|---|---|---|
| `GEMMA_HARNESS_HOST` | `0.0.0.0` | bind address (LAN) |
| `GEMMA_HARNESS_PORT` | `8787` | bind port |
| `GEMMA_HARNESS_TOKEN` | auto file `~/.config/gemma-harness/token` | Bearer token; auto-generated 0600 |
| `GEMMA_HARNESS_DB` | `~/.local/share/gemma-harness/harness.db` | SQLite DB |
| `GEMMA_LLAMA_URL` | `http://127.0.0.1:9932` | chat llama-server URL |
| `GEMMA_HARNESS_DISABLE_SYSTEMD` | unset | `1` disables real systemctl switching (tests) |

## Security / network

- Home Wi-Fi LAN only: restrict port 8787 with the host firewall to the local subnet; do NOT forward it on the router.
- All `/api/*` endpoints require `Authorization: Bearer <token>`; only `/health` and `/api/health` are unauthenticated.
- `POST /api/mode/chat` / `POST /api/mode/dev` switch the systemd user units (`llama-server-chat.service` / `llama-server.service`); they use `Conflicts=` so only one model fits in 8GB VRAM.
- Pairing script: `../scripts/mobile-pair.sh` (prints URL, token, ANSI QR, `PAIR_JSON`).
- Android MVP uses HTTP + token on the LAN; add HTTPS + certificate pinning for untrusted networks.

## Tests

```bash
.venv-harness/bin/python -m pytest mobile/tests -q
```
