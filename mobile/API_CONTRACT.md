# Gemma Harness Mobile API v0.1

PC-side local harness (FastAPI) wrapping `llama-server-chat.service` (port 9932) for the native Android app (`android/`).
Base URL: `http://<pc-wifi-ip>:8787`.
All `/api/*` endpoints require `Authorization: Bearer <token>` (Android also sends `X-API-Token` etc.; Bearer is sufficient).
`GET /health` and `GET /api/health` are unauthenticated health checks.
Errors: HTTP 4xx/5xx JSON `{"detail": "..."}`.

## Config / storage
- Token: env `GEMMA_HARNESS_TOKEN`, else auto-generated at `~/.config/gemma-harness/token` (0600).
- DB: SQLite env `GEMMA_HARNESS_DB`, default `~/.local/share/gemma-harness/harness.db`.
- Bind: env `GEMMA_HARNESS_HOST` (default `0.0.0.0`), `GEMMA_HARNESS_PORT` (default `8787`).
- Upstream llama: env `GEMMA_LLAMA_URL` default `http://127.0.0.1:9932`; systemd user services `llama-server-chat.service` (chat, 9932) and `llama-server.service` (dev, 9931).
- Test hook: `GEMMA_HARNESS_DISABLE_SYSTEMD=1` skips actual systemctl/health switching.

## DTOs
- Session: `{id:int, title:str, character_id:int|null, created_at:ISO8601, updated_at:ISO8601, message_count:int}`
- Message: `{id:int, role:"user"|"assistant", content:str, created_at:ISO8601}`
- Character: `{id:int, name:str, system_prompt:str, user_persona:str, created_at:ISO8601, updated_at:ISO8601}`
- Settings: `{profile:"chat", temperature:0.8, top_k:64, top_p:0.95, min_p:0.05, repeat_penalty:1.1, presence_penalty:0.1, max_tokens:4096, context_limit:131072, thinking:false}`

Integer IDs are serialized as JSON numbers; input accepts number or numeric string; `character_id` also accepts `""`/null as null.

## Endpoints

### Health / status / mode
- `GET /health`, `GET /api/health` (no auth) -> `{"status":"ok"}`
- `GET /api/ping` -> `{"ok":true,"service":"gemma-harness","version":"0.1.0"}`
- `GET /api/status` -> `{"mode":"chat"|"dev"|"stopped"|"unknown","chat_active":bool,"dev_active":bool,"chat_ready":bool,"model":"gemma-4-uncensored","context_limit":131072,"context_length":131072,"loaded":bool,"ready":bool,"busy":bool,"generating":bool}` (the `context_length`, `loaded`, `ready`, `busy`, `generating` aliases satisfy the Android parser)
- `POST /api/mode` body `{"mode":"chat"|"dev"}`: start/switch (`systemctl --user start llama-server-chat.service` / `llama-server.service`; units Conflict auto-stop the other), wait health up to 180s, return status. On timeout 504.
- `POST /api/mode/chat` and `POST /api/mode/dev`: same as above without body.

### Sessions
- `GET /api/sessions` -> `[Session, ...]` (updated_at desc)
- `POST /api/sessions` body `{"title"?:str,"character_id"?:int|str|null}` -> Session (default title `"新しい会話"`)
- `GET /api/sessions/{id}` -> `{"session":Session,"messages":[Message,...],"character":Character|null}` (messages ascending)
- `PATCH /api/sessions/{id}` body `{"title"?:str,"character_id"?:int|str|null}` -> Session (null or "" clears character_id)
- `DELETE /api/sessions/{id}` -> `{"ok":true}` (also deletes its messages)
- `POST /api/sessions/{id}/truncate` body: accepts `keep_messages` (canonical) or Android alias `keep`/`count`/`to`/`length` (first present wins) -> `{"session":Session,"messages":[...]}` keeping first N messages ordered by id (N>=0).

### Characters & settings
- `GET /api/characters` -> `[Character,...]`
- `POST /api/characters` body `{"name":str,"system_prompt":str,"user_persona"?:str}` -> Character (defaults "").
- `PUT /api/characters/{id}` (also accept PATCH) body partial `{name?,system_prompt?,user_persona?}` -> Character
- `DELETE /api/characters/{id}` -> `{"ok":true}`; sessions referencing it get `character_id=NULL`.
- `GET /api/settings` -> Settings
- `PUT /api/settings` (also PATCH/POST) body partial Settings -> Settings (persist in SQLite).

### Tokenize
- `POST /api/tokenize` body `{"text":str,"content"?:str}` (use `text` if present else `content`) -> `{"tokens":int,"token_count":int}`.
  Use upstream `POST {GEMMA_LLAMA_URL}/tokenize` `{"content":text}` if reachable (`len(tokens)`); else fallback `max(1, ceil(len(text)/4))` (empty text -> 0).

### Chat streaming (SSE)
- `POST /api/sessions/{id}/chat` body `{"content"?:str,"regenerate"?:bool}` -> `text/event-stream`:
  - `regenerate=false/omitted`: `content` required; append user message; reject empty (422/400).
  - `regenerate=true`: remove trailing assistant message if any; if `content` nonempty replace last user message content (or append if no user message); require at least one user message.
  - Ensure chat ready (if not active, start it; emit status `{"type":"status","phase":"starting_server"}`); if startup fails emit error event and end.
  - Build upstream messages: system content = character.system_prompt if character_id set; append `\n\n[User persona]\n<user_persona>` if user_persona nonempty; then session messages in order.
  - Call `POST {GEMMA_LLAMA_URL}/v1/chat/completions` JSON: `model:"gemma-4-uncensored"`, messages, `stream:true`, `max_tokens`, `temperature`, `top_k`, `top_p`, `min_p`, `repeat_penalty`, `presence_penalty` from settings. Ignore upstream `reasoning_content`; forward only content deltas.
  - SSE lines (each `data: <json>\n\n`):
    - `{"type":"status","phase":"starting_server"|"generating"}`
    - `{"type":"delta","text":"..."}`
    - `{"type":"done","message":Message,"session":Session,"timings":{...},"context_limit":131072}`
    - `{"type":"error","detail":"..."}`
    - final `data: [DONE]\n\n`
  - Persist assistant message only on normal completion; on cancel/disconnect store no partial assistant message.
- `POST /api/sessions/{id}/cancel` -> `{"ok":true}`, cancels in-flight generation for that session (and `POST /api/sessions/{id}/stop` alias); idempotent.
- `POST /api/cancel` body `{"session_id"?:...}`: cancel specific or all active generations.

## Implementation notes
- FastAPI + uvicorn + httpx + pydantic; sqlite3 stdlib.
- One active generation per session (dict of asyncio tasks/locks); cancel closes upstream and tasks.
- CORS allow all origins (`*`).
- `python3 mobile/server.py` runs uvicorn using GEMMA_HARNESS_HOST/PORT.
