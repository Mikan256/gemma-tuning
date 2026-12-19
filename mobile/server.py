#!/usr/bin/env python3
"""Gemma Harness Mobile API (FastAPI) — implements mobile/API_CONTRACT.md."""

from __future__ import annotations

import asyncio
import hmac
import json
import math
import os
import secrets
import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, AsyncGenerator, Optional

import httpx
import uvicorn
from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import StreamingResponse

# ---------------------------------------------------------------------------
# Config / constants
# ---------------------------------------------------------------------------

MODEL_NAME = "gemma-4-uncensored"
VERSION = "0.1.0"
DEFAULT_TITLE = "新しい会話"

CHAT_HEALTH_URL = "http://127.0.0.1:9932"
DEV_HEALTH_URL = "http://127.0.0.1:9931"
CHAT_UNIT = "llama-server-chat.service"
DEV_UNIT = "llama-server.service"
STARTUP_TIMEOUT_SECONDS = 180

DEFAULT_SETTINGS: dict[str, Any] = {
    "profile": "chat",
    "temperature": 0.8,
    "top_k": 64,
    "top_p": 0.95,
    "min_p": 0.05,
    "repeat_penalty": 1.1,
    "presence_penalty": 0.1,
    "max_tokens": 4096,
    "context_limit": 131072,
    "thinking": False,
}

# Active generations keyed by session id.
active_generations: dict[int, "GenerationHandle"] = {}


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _systemd_disabled() -> bool:
    return os.environ.get("GEMMA_HARNESS_DISABLE_SYSTEMD", "").strip() == "1"


def _llama_url() -> str:
    return os.environ.get("GEMMA_LLAMA_URL", "http://127.0.0.1:9932").rstrip("/")


def _db_path() -> Path:
    raw = os.environ.get("GEMMA_HARNESS_DB")
    if raw:
        return Path(raw).expanduser()
    return Path.home() / ".local" / "share" / "gemma-harness" / "harness.db"


def _token_file_path() -> Path:
    return Path.home() / ".config" / "gemma-harness" / "token"


def get_token() -> str:
    env = os.environ.get("GEMMA_HARNESS_TOKEN")
    if env is not None and env != "":
        return env.strip()
    path = _token_file_path()
    try:
        if path.exists():
            existing = path.read_text(encoding="utf-8").strip()
            if existing:
                try:
                    os.chmod(path, 0o600)
                except OSError:
                    pass
                return existing
    except OSError:
        pass
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(path.parent, 0o700)
    except OSError:
        pass
    token = secrets.token_urlsafe(32)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, token.encode("utf-8"))
    finally:
        os.close(fd)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    return token


# ---------------------------------------------------------------------------
# Database
# ---------------------------------------------------------------------------

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS characters (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    system_prompt TEXT NOT NULL DEFAULT '',
    user_persona TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS sessions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    title TEXT NOT NULL,
    character_id INTEGER NULL REFERENCES characters(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
    role TEXT NOT NULL,
    content TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_messages_session_id ON messages(session_id, id);
CREATE TABLE IF NOT EXISTS settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    profile TEXT NOT NULL DEFAULT 'chat',
    temperature REAL NOT NULL DEFAULT 0.8,
    top_k INTEGER NOT NULL DEFAULT 64,
    top_p REAL NOT NULL DEFAULT 0.95,
    min_p REAL NOT NULL DEFAULT 0.05,
    repeat_penalty REAL NOT NULL DEFAULT 1.1,
    presence_penalty REAL NOT NULL DEFAULT 0.1,
    max_tokens INTEGER NOT NULL DEFAULT 4096,
    context_limit INTEGER NOT NULL DEFAULT 131072,
    thinking INTEGER NOT NULL DEFAULT 0
);
"""


def _connect() -> sqlite3.Connection:
    path = _db_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(path), timeout=10.0, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    conn.executescript(SCHEMA_SQL)
    conn.execute(
        """INSERT OR IGNORE INTO settings
           (id, profile, temperature, top_k, top_p, min_p, repeat_penalty,
            presence_penalty, max_tokens, context_limit, thinking)
           VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        (
            DEFAULT_SETTINGS["profile"],
            DEFAULT_SETTINGS["temperature"],
            DEFAULT_SETTINGS["top_k"],
            DEFAULT_SETTINGS["top_p"],
            DEFAULT_SETTINGS["min_p"],
            DEFAULT_SETTINGS["repeat_penalty"],
            DEFAULT_SETTINGS["presence_penalty"],
            DEFAULT_SETTINGS["max_tokens"],
            DEFAULT_SETTINGS["context_limit"],
            1 if DEFAULT_SETTINGS["thinking"] else 0,
        ),
    )
    conn.commit()
    return conn


def _close(conn: sqlite3.Connection) -> None:
    try:
        conn.close()
    except Exception:
        pass


# ---------------------------------------------------------------------------
# Serialization helpers
# ---------------------------------------------------------------------------

def _serialize_message(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": int(row["id"]),
        "role": row["role"],
        "content": row["content"],
        "created_at": row["created_at"],
    }


def _serialize_session(conn: sqlite3.Connection, row: sqlite3.Row) -> dict[str, Any]:
    count = conn.execute(
        "SELECT COUNT(*) FROM messages WHERE session_id = ?", (row["id"],)
    ).fetchone()[0]
    return {
        "id": int(row["id"]),
        "title": row["title"],
        "character_id": int(row["character_id"]) if row["character_id"] is not None else None,
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
        "message_count": int(count),
    }


def _serialize_character(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "id": int(row["id"]),
        "name": row["name"],
        "system_prompt": row["system_prompt"],
        "user_persona": row["user_persona"],
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
    }


def _serialize_settings(row: sqlite3.Row) -> dict[str, Any]:
    return {
        "profile": row["profile"],
        "temperature": float(row["temperature"]),
        "top_k": int(row["top_k"]),
        "top_p": float(row["top_p"]),
        "min_p": float(row["min_p"]),
        "repeat_penalty": float(row["repeat_penalty"]),
        "presence_penalty": float(row["presence_penalty"]),
        "max_tokens": int(row["max_tokens"]),
        "context_limit": int(row["context_limit"]),
        "thinking": bool(row["thinking"]),
    }


def _read_settings(conn: sqlite3.Connection) -> dict[str, Any]:
    row = conn.execute("SELECT * FROM settings WHERE id = 1").fetchone()
    if row is None:
        return dict(DEFAULT_SETTINGS)
    return _serialize_settings(row)


# ---------------------------------------------------------------------------
# Input parsing
# ---------------------------------------------------------------------------

def _parse_int(value: Any, *, allow_none: bool = False, field: str = "id") -> Optional[int]:
    if value is None or value == "":
        if allow_none:
            return None
        raise HTTPException(status_code=422, detail=f"Invalid {field}")
    if isinstance(value, bool):
        raise HTTPException(status_code=422, detail=f"Invalid {field}")
    if isinstance(value, int):
        return value
    if isinstance(value, float) and value.is_integer():
        return int(value)
    if isinstance(value, str):
        s = value.strip()
        if s == "":
            if allow_none:
                return None
            raise HTTPException(status_code=422, detail=f"Invalid {field}")
        try:
            return int(s)
        except ValueError:
            raise HTTPException(status_code=422, detail=f"Invalid {field}")
    raise HTTPException(status_code=422, detail=f"Invalid {field}")


async def _json_body(request: Request, *, allow_empty: bool = False) -> dict[str, Any]:
    raw = await request.body()
    if not raw or not raw.strip():
        if allow_empty:
            return {}
        raise HTTPException(status_code=422, detail="Request body required")
    try:
        data = json.loads(raw)
    except Exception:
        raise HTTPException(status_code=422, detail="Invalid JSON body")
    if data is None:
        if allow_empty:
            return {}
        raise HTTPException(status_code=422, detail="Invalid JSON body")
    if not isinstance(data, dict):
        raise HTTPException(status_code=422, detail="JSON object expected")
    return data


# ---------------------------------------------------------------------------
# Auth
# ---------------------------------------------------------------------------

def require_auth(request: Request) -> None:
    expected = get_token()
    supplied: Optional[str] = None
    auth = request.headers.get("authorization")
    if auth:
        parts = auth.strip().split(None, 1)
        if len(parts) == 2 and parts[0].lower() == "bearer":
            supplied = parts[1].strip()
        elif len(parts) == 1 and parts[0].lower() == "bearer":
            supplied = ""
    if not supplied:
        for hdr in ("x-api-token", "x-api-key", "x-auth-token"):
            val = request.headers.get(hdr)
            if val:
                supplied = val.strip()
                break
    if not supplied or not expected or not hmac.compare_digest(supplied, expected):
        raise HTTPException(
            status_code=401,
            detail="Unauthorized",
            headers={"WWW-Authenticate": "Bearer"},
        )


# ---------------------------------------------------------------------------
# Service status / mode helpers
# ---------------------------------------------------------------------------

async def _unit_is_active(unit: str) -> bool:
    if _systemd_disabled():
        return False
    try:
        proc = await asyncio.create_subprocess_exec(
            "systemctl",
            "--user",
            "is-active",
            unit,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        out, _ = await proc.communicate()
        return proc.returncode == 0 and out.decode("utf-8", "replace").strip() == "active"
    except Exception:
        return False


async def _url_healthy(url: str) -> bool:
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(1.0)) as client:
            resp = await client.get(f"{url}/health")
            return 200 <= resp.status_code < 300
    except Exception:
        return False


async def _systemctl_start(unit: str) -> None:
    try:
        proc = await asyncio.create_subprocess_exec(
            "systemctl",
            "--user",
            "start",
            unit,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        out, err = await proc.communicate()
        if proc.returncode != 0:
            detail = err.decode("utf-8", "replace").strip() or out.decode("utf-8", "replace").strip()
            raise RuntimeError(f"Failed to start {unit}: {detail or 'systemctl error'}")
    except FileNotFoundError:
        raise RuntimeError("systemctl not found")


async def _wait_healthy(url: str, timeout: float = STARTUP_TIMEOUT_SECONDS) -> bool:
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while True:
        if await _url_healthy(url):
            return True
        if loop.time() >= deadline:
            return False
        await asyncio.sleep(1.0)


async def _compute_status() -> dict[str, Any]:
    disabled = _systemd_disabled()
    conn = _connect()
    try:
        settings = _read_settings(conn)
    finally:
        _close(conn)

    chat_active = False
    dev_active = False
    chat_ready = False
    dev_ready = False

    if not disabled:
        chat_active, dev_active, chat_ready, dev_ready = await asyncio.gather(
            _unit_is_active(CHAT_UNIT),
            _unit_is_active(DEV_UNIT),
            _url_healthy(CHAT_HEALTH_URL),
            _url_healthy(DEV_HEALTH_URL),
        )
        if chat_active:
            mode = "chat"
        elif dev_active:
            mode = "dev"
        elif chat_ready:
            mode = "chat"
        elif dev_ready:
            mode = "dev"
        else:
            mode = "stopped"
    else:
        mode = "stopped"

    generating = len(active_generations) > 0
    ready = bool(chat_ready)
    return {
        "mode": mode,
        "chat_active": bool(chat_active),
        "dev_active": bool(dev_active),
        "chat_ready": bool(chat_ready),
        "model": MODEL_NAME,
        "context_limit": int(settings["context_limit"]),
        "context_length": int(settings["context_limit"]),
        "loaded": ready,
        "ready": ready,
        "busy": generating,
        "generating": generating,
    }


async def _switch_mode(mode: str) -> dict[str, Any]:
    if mode not in ("chat", "dev"):
        raise HTTPException(status_code=422, detail="mode must be 'chat' or 'dev'")
    if _systemd_disabled():
        return await _compute_status()
    if mode == "chat":
        unit, health_url = CHAT_UNIT, CHAT_HEALTH_URL
    else:
        unit, health_url = DEV_UNIT, DEV_HEALTH_URL
    try:
        await _systemctl_start(unit)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=str(exc))
    ok = await _wait_healthy(health_url, STARTUP_TIMEOUT_SECONDS)
    if not ok:
        raise HTTPException(
            status_code=504,
            detail=f"Timed out waiting for {mode} server to become healthy",
        )
    return await _compute_status()


async def _ensure_chat_ready_for_generation() -> None:
    if _systemd_disabled():
        return
    if await _url_healthy(CHAT_HEALTH_URL):
        return
    await _systemctl_start(CHAT_UNIT)
    ok = await _wait_healthy(CHAT_HEALTH_URL, STARTUP_TIMEOUT_SECONDS)
    if not ok:
        raise RuntimeError("Timed out waiting for chat server to become healthy")


# ---------------------------------------------------------------------------
# Upstream streaming helper (monkeypatch-friendly for tests)
# ---------------------------------------------------------------------------

async def stream_upstream_chat(
    payload: dict[str, Any],
) -> AsyncGenerator[dict[str, Any], None]:
    """Stream upstream llama-server chat completions and yield normalized events.

    Yields:
      {"type": "delta", "text": str}
      {"type": "timings", "timings": dict}
    """
    url = f"{_llama_url()}/v1/chat/completions"
    timeout = httpx.Timeout(connect=5.0, read=None, write=10.0, pool=5.0)
    async with httpx.AsyncClient(timeout=timeout) as client:
        async with client.stream("POST", url, json=payload) as resp:
            if resp.status_code >= 400:
                body = await resp.aread()
                detail = body.decode("utf-8", "replace").strip()
                try:
                    parsed = json.loads(body)
                    detail = _upstream_error_detail(parsed) or detail
                except Exception:
                    pass
                raise RuntimeError(f"Upstream error {resp.status_code}: {detail}")
            async for line in resp.aiter_lines():
                if not line:
                    continue
                stripped = line.strip()
                if not stripped.startswith("data:"):
                    continue
                data = stripped[len("data:"):].strip()
                if not data:
                    continue
                if data == "[DONE]":
                    break
                try:
                    chunk = json.loads(data)
                except Exception:
                    continue
                if not isinstance(chunk, dict):
                    continue
                timings = chunk.get("timings")
                if isinstance(timings, dict) and timings:
                    yield {"type": "timings", "timings": timings}
                choices = chunk.get("choices")
                if isinstance(choices, list) and choices:
                    choice = choices[0] if isinstance(choices[0], dict) else {}
                    delta = choice.get("delta")
                    if isinstance(delta, dict):
                        content = delta.get("content")
                        if isinstance(content, str) and content:
                            yield {"type": "delta", "text": content}


def _upstream_error_detail(parsed: Any) -> Optional[str]:
    if isinstance(parsed, dict):
        if isinstance(parsed.get("error"), dict):
            msg = parsed["error"].get("message")
            if isinstance(msg, str):
                return msg
        for key in ("detail", "error", "message"):
            val = parsed.get(key)
            if isinstance(val, str) and val:
                return val
    return None


# ---------------------------------------------------------------------------
# Generation handling
# ---------------------------------------------------------------------------

class GenerationHandle:
    def __init__(self, session_id: int, loop: asyncio.AbstractEventLoop):
        self.session_id = session_id
        self.loop = loop
        self.queue: asyncio.Queue[Optional[dict[str, Any]]] = asyncio.Queue()
        self.task: Optional[asyncio.Task[Any]] = None
        self.cancelled = False
        self.finished = False


def _cancel_handle(handle: GenerationHandle) -> None:
    handle.cancelled = True
    task = handle.task

    async def _do_cancel() -> None:
        if task is not None and not task.done():
            task.cancel()

    try:
        running = asyncio.get_running_loop()
    except RuntimeError:
        running = None
    if running is handle.loop:
        try:
            running.create_task(_do_cancel())
        except Exception:
            pass
    else:
        try:
            handle.loop.call_soon_threadsafe(lambda: asyncio.create_task(_do_cancel()))
        except Exception:
            pass


def _cancel_session_generation(session_id: int) -> bool:
    handle = active_generations.get(session_id)
    if handle is None:
        return False
    _cancel_handle(handle)
    return True


def _cancel_all_generations() -> None:
    for handle in list(active_generations.values()):
        _cancel_handle(handle)


def _sse_line(payload: Any) -> str:
    if isinstance(payload, str):
        return f"data: {payload}\n\n"
    return f"data: {json.dumps(payload, ensure_ascii=False)}\n\n"


# ---------------------------------------------------------------------------
# FastAPI app
# ---------------------------------------------------------------------------

app = FastAPI(title="Gemma Harness Mobile API", version=VERSION)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.get("/health")
async def health() -> dict[str, Any]:
    return {"status": "ok"}


@app.get("/api/health")
async def api_health() -> dict[str, Any]:
    return {"status": "ok"}


@app.get("/api/ping", dependencies=[Depends(require_auth)])
async def ping() -> dict[str, Any]:
    return {"ok": True, "service": "gemma-harness", "version": VERSION}


@app.get("/api/status", dependencies=[Depends(require_auth)])
async def status() -> dict[str, Any]:
    return await _compute_status()


@app.post("/api/mode", dependencies=[Depends(require_auth)])
async def set_mode(request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    mode = body.get("mode")
    if mode is None:
        mode = body.get("chat_mode")
    if not isinstance(mode, str) or mode not in ("chat", "dev"):
        raise HTTPException(status_code=422, detail="mode must be 'chat' or 'dev'")
    return await _switch_mode(mode)


@app.post("/api/mode/chat", dependencies=[Depends(require_auth)])
async def set_mode_chat() -> dict[str, Any]:
    return await _switch_mode("chat")


@app.post("/api/mode/dev", dependencies=[Depends(require_auth)])
async def set_mode_dev() -> dict[str, Any]:
    return await _switch_mode("dev")


# --- Sessions --------------------------------------------------------------

@app.get("/api/sessions", dependencies=[Depends(require_auth)])
async def list_sessions() -> list[dict[str, Any]]:
    conn = _connect()
    try:
        rows = conn.execute(
            "SELECT * FROM sessions ORDER BY updated_at DESC, id DESC"
        ).fetchall()
        return [_serialize_session(conn, row) for row in rows]
    finally:
        _close(conn)


@app.post("/api/sessions", dependencies=[Depends(require_auth)])
async def create_session(request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    title = body.get("title")
    if title is None:
        title = DEFAULT_TITLE
    if not isinstance(title, str):
        raise HTTPException(status_code=422, detail="Invalid title")
    character_id = _parse_int(body.get("character_id"), allow_none=True, field="character_id")
    now = _now()
    conn = _connect()
    try:
        if character_id is not None:
            ch = conn.execute("SELECT id FROM characters WHERE id = ?", (character_id,)).fetchone()
            if ch is None:
                raise HTTPException(status_code=400, detail="Character not found")
        cur = conn.execute(
            "INSERT INTO sessions (title, character_id, created_at, updated_at) VALUES (?, ?, ?, ?)",
            (title, character_id, now, now),
        )
        conn.commit()
        row = conn.execute("SELECT * FROM sessions WHERE id = ?", (cur.lastrowid,)).fetchone()
        return _serialize_session(conn, row)
    finally:
        _close(conn)


@app.get("/api/sessions/{session_id}", dependencies=[Depends(require_auth)])
async def get_session(session_id: int) -> dict[str, Any]:
    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Session not found")
        msgs = conn.execute(
            "SELECT * FROM messages WHERE session_id = ? ORDER BY id ASC", (session_id,)
        ).fetchall()
        char = None
        if row["character_id"] is not None:
            ch_row = conn.execute(
                "SELECT * FROM characters WHERE id = ?", (row["character_id"],)
            ).fetchone()
            char = _serialize_character(ch_row) if ch_row is not None else None
        return {
            "session": _serialize_session(conn, row),
            "messages": [_serialize_message(m) for m in msgs],
            "character": char,
        }
    finally:
        _close(conn)


async def _update_session(session_id: int, body: dict[str, Any]) -> dict[str, Any]:
    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Session not found")
        title = row["title"]
        character_id = row["character_id"]
        changed = False
        if "title" in body:
            new_title = body.get("title")
            if new_title is None:
                new_title = DEFAULT_TITLE
            if not isinstance(new_title, str):
                raise HTTPException(status_code=422, detail="Invalid title")
            title = new_title
            changed = True
        if "character_id" in body:
            character_id = _parse_int(body.get("character_id"), allow_none=True, field="character_id")
            if character_id is not None:
                ch = conn.execute("SELECT id FROM characters WHERE id = ?", (character_id,)).fetchone()
                if ch is None:
                    raise HTTPException(status_code=400, detail="Character not found")
            changed = True
        if changed:
            now = _now()
            conn.execute(
                "UPDATE sessions SET title = ?, character_id = ?, updated_at = ? WHERE id = ?",
                (title, character_id, now, session_id),
            )
            conn.commit()
        row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        return _serialize_session(conn, row)
    finally:
        _close(conn)


@app.patch("/api/sessions/{session_id}", dependencies=[Depends(require_auth)])
async def patch_session(session_id: int, request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    return await _update_session(session_id, body)


@app.put("/api/sessions/{session_id}", dependencies=[Depends(require_auth)])
async def put_session(session_id: int, request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    return await _update_session(session_id, body)


@app.delete("/api/sessions/{session_id}", dependencies=[Depends(require_auth)])
async def delete_session(session_id: int) -> dict[str, Any]:
    conn = _connect()
    try:
        row = conn.execute("SELECT id FROM sessions WHERE id = ?", (session_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Session not found")
        conn.execute("DELETE FROM messages WHERE session_id = ?", (session_id,))
        conn.execute("DELETE FROM sessions WHERE id = ?", (session_id,))
        conn.commit()
        active_generations.pop(session_id, None)
        return {"ok": True}
    finally:
        _close(conn)


@app.post("/api/sessions/{session_id}/truncate", dependencies=[Depends(require_auth)])
async def truncate_session(session_id: int, request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    keep: Optional[int] = None
    for key in ("keep_messages", "keep", "count", "to", "length"):
        if key in body and body[key] is not None:
            keep = _parse_int(body[key], field=key)
            break
    if keep is None:
        raise HTTPException(status_code=422, detail="keep_messages is required")
    if keep < 0:
        raise HTTPException(status_code=422, detail="keep_messages must be >= 0")
    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Session not found")
        ids = [
            r["id"]
            for r in conn.execute(
                "SELECT id FROM messages WHERE session_id = ? ORDER BY id ASC", (session_id,)
            ).fetchall()
        ]
        to_delete = ids[keep:]
        if to_delete:
            placeholders = ",".join("?" for _ in to_delete)
            conn.execute(
                f"DELETE FROM messages WHERE id IN ({placeholders})", tuple(to_delete)
            )
            now = _now()
            conn.execute(
                "UPDATE sessions SET updated_at = ? WHERE id = ?", (now, session_id)
            )
            conn.commit()
        row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        msgs = conn.execute(
            "SELECT * FROM messages WHERE session_id = ? ORDER BY id ASC", (session_id,)
        ).fetchall()
        return {
            "session": _serialize_session(conn, row),
            "messages": [_serialize_message(m) for m in msgs],
        }
    finally:
        _close(conn)


# --- Characters ------------------------------------------------------------

@app.get("/api/characters", dependencies=[Depends(require_auth)])
async def list_characters() -> list[dict[str, Any]]:
    conn = _connect()
    try:
        rows = conn.execute("SELECT * FROM characters ORDER BY id ASC").fetchall()
        return [_serialize_character(r) for r in rows]
    finally:
        _close(conn)


@app.post("/api/characters", dependencies=[Depends(require_auth)])
async def create_character(request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    name = body.get("name", "")
    system_prompt = body.get("system_prompt", "")
    user_persona = body.get("user_persona", "")
    if not isinstance(name, str):
        raise HTTPException(status_code=422, detail="Invalid name")
    if not isinstance(system_prompt, str):
        raise HTTPException(status_code=422, detail="Invalid system_prompt")
    if not isinstance(user_persona, str):
        raise HTTPException(status_code=422, detail="Invalid user_persona")
    now = _now()
    conn = _connect()
    try:
        cur = conn.execute(
            """INSERT INTO characters (name, system_prompt, user_persona, created_at, updated_at)
               VALUES (?, ?, ?, ?, ?)""",
            (name, system_prompt, user_persona, now, now),
        )
        conn.commit()
        row = conn.execute("SELECT * FROM characters WHERE id = ?", (cur.lastrowid,)).fetchone()
        return _serialize_character(row)
    finally:
        _close(conn)


async def _update_character(character_id: int, body: dict[str, Any]) -> dict[str, Any]:
    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM characters WHERE id = ?", (character_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Character not found")
        name = row["name"]
        system_prompt = row["system_prompt"]
        user_persona = row["user_persona"]
        if "name" in body and body["name"] is not None:
            if not isinstance(body["name"], str):
                raise HTTPException(status_code=422, detail="Invalid name")
            name = body["name"]
        if "system_prompt" in body and body["system_prompt"] is not None:
            if not isinstance(body["system_prompt"], str):
                raise HTTPException(status_code=422, detail="Invalid system_prompt")
            system_prompt = body["system_prompt"]
        if "user_persona" in body and body["user_persona"] is not None:
            if not isinstance(body["user_persona"], str):
                raise HTTPException(status_code=422, detail="Invalid user_persona")
            user_persona = body["user_persona"]
        now = _now()
        conn.execute(
            """UPDATE characters SET name = ?, system_prompt = ?, user_persona = ?, updated_at = ?
               WHERE id = ?""",
            (name, system_prompt, user_persona, now, character_id),
        )
        conn.commit()
        row = conn.execute("SELECT * FROM characters WHERE id = ?", (character_id,)).fetchone()
        return _serialize_character(row)
    finally:
        _close(conn)


@app.put("/api/characters/{character_id}", dependencies=[Depends(require_auth)])
async def put_character(character_id: int, request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    return await _update_character(character_id, body)


@app.patch("/api/characters/{character_id}", dependencies=[Depends(require_auth)])
async def patch_character(character_id: int, request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    return await _update_character(character_id, body)


@app.delete("/api/characters/{character_id}", dependencies=[Depends(require_auth)])
async def delete_character(character_id: int) -> dict[str, Any]:
    conn = _connect()
    try:
        row = conn.execute("SELECT id FROM characters WHERE id = ?", (character_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Character not found")
        conn.execute(
            "UPDATE sessions SET character_id = NULL WHERE character_id = ?", (character_id,)
        )
        conn.execute("DELETE FROM characters WHERE id = ?", (character_id,))
        conn.commit()
        return {"ok": True}
    finally:
        _close(conn)


# --- Settings --------------------------------------------------------------

@app.get("/api/settings", dependencies=[Depends(require_auth)])
async def get_settings() -> dict[str, Any]:
    conn = _connect()
    try:
        return _read_settings(conn)
    finally:
        _close(conn)


def _validate_settings_update(body: dict[str, Any]) -> dict[str, Any]:
    updates: dict[str, Any] = {}
    if "profile" in body:
        if not isinstance(body["profile"], str):
            raise HTTPException(status_code=422, detail="Invalid profile")
        updates["profile"] = body["profile"]
    for key in ("temperature", "top_p", "min_p", "repeat_penalty", "presence_penalty"):
        if key in body:
            val = body[key]
            if isinstance(val, bool) or not isinstance(val, (int, float)):
                raise HTTPException(status_code=422, detail=f"Invalid {key}")
            updates[key] = float(val)
    for key in ("top_k", "max_tokens", "context_limit"):
        if key in body:
            val = body[key]
            if isinstance(val, bool):
                raise HTTPException(status_code=422, detail=f"Invalid {key}")
            if isinstance(val, str):
                try:
                    val = int(val)
                except ValueError:
                    raise HTTPException(status_code=422, detail=f"Invalid {key}")
            if isinstance(val, float) and val.is_integer():
                val = int(val)
            if not isinstance(val, int):
                raise HTTPException(status_code=422, detail=f"Invalid {key}")
            updates[key] = int(val)
    if "thinking" in body:
        val = body["thinking"]
        if isinstance(val, bool):
            updates["thinking"] = 1 if val else 0
        elif isinstance(val, (int, float)):
            updates["thinking"] = 1 if bool(val) else 0
        elif isinstance(val, str):
            updates["thinking"] = 1 if val.strip().lower() in ("1", "true", "yes", "on") else 0
        else:
            raise HTTPException(status_code=422, detail="Invalid thinking")
    return updates


@app.put("/api/settings", dependencies=[Depends(require_auth)])
async def put_settings(request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    updates = _validate_settings_update(body)
    conn = _connect()
    try:
        if updates:
            set_clause = ", ".join(f"{k} = ?" for k in updates)
            conn.execute(
                f"UPDATE settings SET {set_clause} WHERE id = 1",
                tuple(updates.values()),
            )
            conn.commit()
        return _read_settings(conn)
    finally:
        _close(conn)


@app.patch("/api/settings", dependencies=[Depends(require_auth)])
async def patch_settings(request: Request) -> dict[str, Any]:
    return await put_settings(request)


@app.post("/api/settings", dependencies=[Depends(require_auth)])
async def post_settings(request: Request) -> dict[str, Any]:
    return await put_settings(request)


# --- Tokenize --------------------------------------------------------------

def _fallback_token_count(text: str) -> int:
    if not text:
        return 0
    return max(1, math.ceil(len(text) / 4))


def _parse_upstream_token_count(obj: Any) -> Optional[int]:
    if isinstance(obj, list):
        return len(obj)
    if isinstance(obj, dict):
        tokens = obj.get("tokens")
        if isinstance(tokens, list):
            return len(tokens)
        if isinstance(tokens, int) and not isinstance(tokens, bool):
            return tokens
        for key in ("token_count", "count", "n_tokens"):
            val = obj.get(key)
            if isinstance(val, int) and not isinstance(val, bool):
                return val
            if isinstance(val, str) and val.strip().isdigit():
                return int(val.strip())
        token_ids = obj.get("token_ids")
        if isinstance(token_ids, list):
            return len(token_ids)
    return None


@app.post("/api/tokenize", dependencies=[Depends(require_auth)])
async def tokenize(request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    text_val: Any = body.get("text")
    if text_val is None:
        text_val = body.get("content")
    if text_val is None:
        text_val = ""
    if not isinstance(text_val, str):
        raise HTTPException(status_code=422, detail="Invalid text")
    text = text_val
    tokens: Optional[int] = None
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(2.0)) as client:
            resp = await client.post(f"{_llama_url()}/tokenize", json={"content": text})
            if 200 <= resp.status_code < 300:
                try:
                    tokens = _parse_upstream_token_count(resp.json())
                except Exception:
                    tokens = None
    except Exception:
        tokens = None
    if tokens is None:
        tokens = _fallback_token_count(text)
    return {"tokens": int(tokens), "token_count": int(tokens)}


# --- Chat streaming --------------------------------------------------------

def _build_character_system_content(character: Optional[sqlite3.Row]) -> Optional[str]:
    if character is None:
        return None
    content = character["system_prompt"] or ""
    persona = character["user_persona"] or ""
    if persona:
        content = f"{content}\n\n[User persona]\n{persona}"
    return content


def _build_chat_payload(
    character: Optional[sqlite3.Row],
    messages: list[sqlite3.Row],
    settings: dict[str, Any],
) -> dict[str, Any]:
    upstream_messages: list[dict[str, str]] = []
    system_content = _build_character_system_content(character)
    if system_content is not None:
        upstream_messages.append({"role": "system", "content": system_content})
    for m in messages:
        upstream_messages.append({"role": m["role"], "content": m["content"]})
    return {
        "model": MODEL_NAME,
        "messages": upstream_messages,
        "stream": True,
        "max_tokens": settings["max_tokens"],
        "temperature": settings["temperature"],
        "top_k": settings["top_k"],
        "top_p": settings["top_p"],
        "min_p": settings["min_p"],
        "repeat_penalty": settings["repeat_penalty"],
        "presence_penalty": settings["presence_penalty"],
    }


@app.post("/api/sessions/{session_id}/chat", dependencies=[Depends(require_auth)])
async def chat_session(session_id: int, request: Request) -> StreamingResponse:
    body = await _json_body(request, allow_empty=True)
    regenerate = bool(body.get("regenerate", False))
    content_raw = body.get("content")
    if content_raw is not None and not isinstance(content_raw, str):
        raise HTTPException(status_code=422, detail="Invalid content")
    content = content_raw if isinstance(content_raw, str) else ""

    conn = _connect()
    try:
        session_row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        if session_row is None:
            raise HTTPException(status_code=404, detail="Session not found")

        msg_rows = conn.execute(
            "SELECT * FROM messages WHERE session_id = ? ORDER BY id ASC", (session_id,)
        ).fetchall()
        now = _now()

        if regenerate:
            rows = list(msg_rows)
            if rows and rows[-1]["role"] == "assistant":
                conn.execute("DELETE FROM messages WHERE id = ?", (rows[-1]["id"],))
                rows = rows[:-1]
            if content.strip():
                last_user = None
                for idx in range(len(rows) - 1, -1, -1):
                    if rows[idx]["role"] == "user":
                        last_user = idx
                        break
                if last_user is not None:
                    conn.execute(
                        "UPDATE messages SET content = ? WHERE id = ?",
                        (content, rows[last_user]["id"]),
                    )
                    updated_row = conn.execute(
                        "SELECT * FROM messages WHERE id = ?", (rows[last_user]["id"],)
                    ).fetchone()
                    rows[last_user] = updated_row
                else:
                    cur = conn.execute(
                        "INSERT INTO messages (session_id, role, content, created_at) VALUES (?, 'user', ?, ?)",
                        (session_id, content, now),
                    )
                    new_row = conn.execute(
                        "SELECT * FROM messages WHERE id = ?", (cur.lastrowid,)
                    ).fetchone()
                    rows.append(new_row)
            if not any(r["role"] == "user" for r in rows):
                conn.rollback()
                raise HTTPException(status_code=422, detail="No user message to regenerate")
            conn.execute("UPDATE sessions SET updated_at = ? WHERE id = ?", (now, session_id))
            conn.commit()
        else:
            if not content.strip():
                raise HTTPException(status_code=422, detail="content is required")
            conn.execute(
                "INSERT INTO messages (session_id, role, content, created_at) VALUES (?, 'user', ?, ?)",
                (session_id, content, now),
            )
            conn.execute("UPDATE sessions SET updated_at = ? WHERE id = ?", (now, session_id))
            conn.commit()

        session_row = conn.execute("SELECT * FROM sessions WHERE id = ?", (session_id,)).fetchone()
        msg_rows = conn.execute(
            "SELECT * FROM messages WHERE session_id = ? ORDER BY id ASC", (session_id,)
        ).fetchall()
        character_row = None
        if session_row["character_id"] is not None:
            character_row = conn.execute(
                "SELECT * FROM characters WHERE id = ?", (session_row["character_id"],)
            ).fetchone()
        settings = _read_settings(conn)
        payload = _build_chat_payload(character_row, msg_rows, settings)
        context_limit = int(settings["context_limit"])
    finally:
        _close(conn)

    # Replace any prior in-flight generation for this session.
    existing = active_generations.get(session_id)
    if existing is not None:
        _cancel_handle(existing)
        active_generations.pop(session_id, None)

    loop = asyncio.get_running_loop()
    handle = GenerationHandle(session_id, loop)
    active_generations[session_id] = handle

    async def worker() -> None:
        try:
            if not _systemd_disabled() and not await _url_healthy(CHAT_HEALTH_URL):
                handle.queue.put_nowait({"type": "status", "phase": "starting_server"})
                await _ensure_chat_ready_for_generation()
            if handle.cancelled:
                return
            handle.queue.put_nowait({"type": "status", "phase": "generating"})

            parts: list[str] = []
            timings: dict[str, Any] = {}
            async for ev in stream_upstream_chat(payload):
                if handle.cancelled:
                    return
                ev_type = ev.get("type")
                if ev_type == "delta":
                    text = ev.get("text", "")
                    if isinstance(text, str) and text:
                        parts.append(text)
                        handle.queue.put_nowait({"type": "delta", "text": text})
                elif ev_type == "timings":
                    t = ev.get("timings")
                    if isinstance(t, dict):
                        timings = t
                elif ev_type == "error":
                    raise RuntimeError(str(ev.get("detail", "Upstream error")))

            if handle.cancelled:
                return
            assistant_content = "".join(parts)
            conn2 = _connect()
            try:
                done_now = _now()
                cur = conn2.execute(
                    "INSERT INTO messages (session_id, role, content, created_at) VALUES (?, 'assistant', ?, ?)",
                    (session_id, assistant_content, done_now),
                )
                msg_id = cur.lastrowid
                conn2.execute(
                    "UPDATE sessions SET updated_at = ? WHERE id = ?", (done_now, session_id)
                )
                conn2.commit()
                msg_row = conn2.execute(
                    "SELECT * FROM messages WHERE id = ?", (msg_id,)
                ).fetchone()
                sess_row = conn2.execute(
                    "SELECT * FROM sessions WHERE id = ?", (session_id,)
                ).fetchone()
                if msg_row is not None and sess_row is not None:
                    handle.queue.put_nowait(
                        {
                            "type": "done",
                            "message": _serialize_message(msg_row),
                            "session": _serialize_session(conn2, sess_row),
                            "timings": timings,
                            "context_limit": context_limit,
                        }
                    )
            finally:
                _close(conn2)
        except asyncio.CancelledError:
            return
        except Exception as exc:
            if not handle.cancelled:
                handle.queue.put_nowait({"type": "error", "detail": str(exc)})
        finally:
            handle.finished = True
            handle.queue.put_nowait(None)
            if active_generations.get(session_id) is handle:
                active_generations.pop(session_id, None)

    handle.task = asyncio.create_task(worker())

    async def event_generator() -> AsyncGenerator[str, None]:
        try:
            while True:
                item = await handle.queue.get()
                if item is None:
                    break
                etype = item.get("type")
                yield _sse_line(item)
                if etype in ("done", "error"):
                    yield _sse_line("[DONE]")
        except asyncio.CancelledError:
            handle.cancelled = True
            _cancel_handle(handle)
            raise
        finally:
            handle.cancelled = True
            _cancel_handle(handle)
            task = handle.task
            if task is not None and not task.done():
                try:
                    await asyncio.sleep(0)
                except Exception:
                    pass

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",
            "Connection": "keep-alive",
        },
    )


@app.post("/api/sessions/{session_id}/cancel", dependencies=[Depends(require_auth)])
async def cancel_session(session_id: int) -> dict[str, Any]:
    _cancel_session_generation(session_id)
    return {"ok": True}


@app.post("/api/sessions/{session_id}/stop", dependencies=[Depends(require_auth)])
async def stop_session(session_id: int) -> dict[str, Any]:
    _cancel_session_generation(session_id)
    return {"ok": True}


@app.post("/api/cancel", dependencies=[Depends(require_auth)])
async def cancel_generations(request: Request) -> dict[str, Any]:
    body = await _json_body(request, allow_empty=True)
    raw_id = body.get("session_id")
    if raw_id is None:
        raw_id = body.get("sessionId")
    if raw_id is None:
        _cancel_all_generations()
    else:
        sid = _parse_int(raw_id, allow_none=True, field="session_id")
        if sid is not None:
            _cancel_session_generation(sid)
    return {"ok": True}


if __name__ == "__main__":
    host = os.environ.get("GEMMA_HARNESS_HOST", "0.0.0.0")
    port = int(os.environ.get("GEMMA_HARNESS_PORT", "8787"))
    uvicorn.run(app, host=host, port=port)
