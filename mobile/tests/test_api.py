"""Tests for the Gemma Harness Mobile API (mobile/server.py)."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import time
from pathlib import Path

import pytest

# Configure environment BEFORE importing the app.
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

_BOOT_TMP = tempfile.mkdtemp(prefix="gemma-harness-test-")
os.environ["GEMMA_HARNESS_DB"] = str(Path(_BOOT_TMP) / "boot.db")
os.environ["GEMMA_HARNESS_TOKEN"] = "test-token"
os.environ["GEMMA_HARNESS_DISABLE_SYSTEMD"] = "1"
os.environ["GEMMA_LLAMA_URL"] = "http://127.0.0.1:1"

from fastapi.testclient import TestClient  # noqa: E402

import mobile.server as server  # noqa: E402

AUTH = {"Authorization": "Bearer test-token"}


@pytest.fixture(autouse=True)
def isolated_env(tmp_path, monkeypatch):
    monkeypatch.setenv("GEMMA_HARNESS_DB", str(tmp_path / "harness.db"))
    monkeypatch.setenv("GEMMA_HARNESS_TOKEN", "test-token")
    monkeypatch.setenv("GEMMA_HARNESS_DISABLE_SYSTEMD", "1")
    monkeypatch.setenv("GEMMA_LLAMA_URL", "http://127.0.0.1:1")
    server.active_generations.clear()
    yield
    for handle in list(server.active_generations.values()):
        server._cancel_handle(handle)
    server.active_generations.clear()


@pytest.fixture
def client():
    with TestClient(server.app) as c:
        yield c


def parse_sse_events(body: str):
    events = []
    done_markers = 0
    for block in body.split("\n\n"):
        for line in block.splitlines():
            if not line.startswith("data:"):
                continue
            payload = line[len("data:"):].strip()
            if payload == "[DONE]":
                done_markers += 1
                continue
            if payload:
                events.append(json.loads(payload))
    return events, done_markers


def fake_upstream(texts, timings=None, captured=None):
    async def _stream(payload):
        if captured is not None:
            captured.append(payload)
        for t in texts:
            yield {"type": "delta", "text": t}
        if timings is not None:
            yield {"type": "timings", "timings": timings}

    return _stream


# ---------------------------------------------------------------------------
# Health / auth / ping / status / mode
# ---------------------------------------------------------------------------

def test_health_no_auth(client):
    for path in ("/health", "/api/health"):
        r = client.get(path)
        assert r.status_code == 200
        assert r.json() == {"status": "ok"}


def test_auth_required(client):
    r = client.get("/api/sessions")
    assert r.status_code == 401
    assert "detail" in r.json()
    r = client.get("/api/ping", headers={"Authorization": "Bearer wrong"})
    assert r.status_code == 401
    r = client.get("/api/sessions", headers={"X-API-Token": "test-token"})
    assert r.status_code == 200


def test_ping(client):
    r = client.get("/api/ping", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {"ok": True, "service": "gemma-harness", "version": "0.1.0"}


def test_status_and_mode(client, monkeypatch):
    # Ensure systemctl is never called in disabled mode.
    async def fail_start(unit):
        raise AssertionError("systemctl must not be called when disabled")

    monkeypatch.setattr(server, "_systemctl_start", fail_start)

    r = client.get("/api/status", headers=AUTH)
    assert r.status_code == 200
    data = r.json()
    for key in (
        "mode", "chat_active", "dev_active", "chat_ready", "model",
        "context_limit", "context_length", "loaded", "ready", "busy", "generating",
    ):
        assert key in data
    assert data["mode"] in ("chat", "dev", "stopped", "unknown")
    assert data["model"] == "gemma-4-uncensored"
    assert data["context_limit"] == 131072
    assert data["context_length"] == 131072
    assert data["chat_active"] is False
    assert data["dev_active"] is False
    assert data["busy"] is False
    assert data["generating"] is False

    r = client.post("/api/mode", json={"mode": "chat"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["model"] == "gemma-4-uncensored"
    r = client.post("/api/mode/chat", headers=AUTH)
    assert r.status_code == 200
    r = client.post("/api/mode/dev", headers=AUTH)
    assert r.status_code == 200
    r = client.post("/api/mode", json={"mode": "bogus"}, headers=AUTH)
    assert r.status_code == 422


def test_cors_headers(client):
    r = client.options(
        "/api/sessions",
        headers={
            "Origin": "http://example.com",
            "Access-Control-Request-Method": "GET",
            "Access-Control-Request-Headers": "authorization",
        },
    )
    assert r.status_code in (200, 204)
    assert r.headers.get("access-control-allow-origin") in ("*", "http://example.com")


# ---------------------------------------------------------------------------
# Sessions CRUD / truncate
# ---------------------------------------------------------------------------

def test_sessions_crud(client):
    r = client.get("/api/sessions", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == []

    r = client.post("/api/sessions", json={}, headers=AUTH)
    assert r.status_code == 200
    s1 = r.json()
    assert s1["title"] == "新しい会話"
    assert s1["character_id"] is None
    assert s1["message_count"] == 0
    assert isinstance(s1["id"], int)
    assert "created_at" in s1 and "updated_at" in s1

    r = client.post("/api/sessions", json={"title": "Other", "character_id": ""}, headers=AUTH)
    assert r.status_code == 200
    s2 = r.json()
    assert s2["title"] == "Other"
    assert s2["character_id"] is None

    r = client.get("/api/sessions", headers=AUTH)
    ids = [s["id"] for s in r.json()]
    assert s2["id"] in ids and s1["id"] in ids
    # updated_at desc: s2 created after s1
    assert ids[0] == s2["id"]

    r = client.patch(f"/api/sessions/{s1['id']}", json={"title": "Renamed"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["title"] == "Renamed"

    r = client.put(f"/api/sessions/{s1['id']}", json={"title": "PutTitle"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["title"] == "PutTitle"

    r = client.get(f"/api/sessions/{s1['id']}", headers=AUTH)
    assert r.status_code == 200
    detail = r.json()
    assert detail["session"]["id"] == s1["id"]
    assert detail["messages"] == []
    assert detail["character"] is None

    r = client.delete(f"/api/sessions/{s1['id']}", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {"ok": True}
    r = client.get(f"/api/sessions/{s1['id']}", headers=AUTH)
    assert r.status_code == 404


def test_session_character_id_numeric_string_and_clear(client):
    r = client.post(
        "/api/characters",
        json={"name": "Helper", "system_prompt": "Be nice", "user_persona": "Me"},
        headers=AUTH,
    )
    assert r.status_code == 200
    char_id = r.json()["id"]

    r = client.post("/api/sessions", json={"character_id": str(char_id)}, headers=AUTH)
    assert r.status_code == 200
    sess = r.json()
    assert sess["character_id"] == char_id
    assert isinstance(sess["character_id"], int)

    detail = client.get(f"/api/sessions/{sess['id']}", headers=AUTH).json()
    assert detail["character"]["id"] == char_id
    assert detail["character"]["name"] == "Helper"

    r = client.patch(f"/api/sessions/{sess['id']}", json={"character_id": None}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["character_id"] is None
    r = client.patch(f"/api/sessions/{sess['id']}", json={"character_id": char_id}, headers=AUTH)
    assert r.json()["character_id"] == char_id
    r = client.patch(f"/api/sessions/{sess['id']}", json={"character_id": ""}, headers=AUTH)
    assert r.json()["character_id"] is None


def test_truncate_aliases(client, monkeypatch):
    monkeypatch.setattr(
        server, "stream_upstream_chat", fake_upstream(["Hello there"])
    )
    r = client.post("/api/sessions", json={"title": "T"}, headers=AUTH)
    sid = r.json()["id"]
    for i in range(2):
        r = client.post(f"/api/sessions/{sid}/chat", json={"content": f"msg {i}"}, headers=AUTH)
        assert r.status_code == 200

    msgs = client.get(f"/api/sessions/{sid}", headers=AUTH).json()["messages"]
    assert len(msgs) == 4

    r = client.post(f"/api/sessions/{sid}/truncate", json={"keep": 2}, headers=AUTH)
    assert r.status_code == 200
    data = r.json()
    assert [m["id"] for m in data["messages"]] == [m["id"] for m in msgs[:2]]
    assert data["session"]["message_count"] == 2

    # canonical keep_messages wins over alias count
    r = client.post(f"/api/sessions/{sid}/truncate", json={"count": 1, "keep_messages": 2}, headers=AUTH)
    assert r.status_code == 200
    assert len(r.json()["messages"]) == 2

    # canonical keep_messages wins over aliases
    r = client.post(
        f"/api/sessions/{sid}/truncate",
        json={"keep_messages": 1, "keep": 0, "count": 0, "to": 0, "length": 0},
        headers=AUTH,
    )
    assert r.status_code == 200
    assert len(r.json()["messages"]) == 1

    r = client.post(f"/api/sessions/{sid}/truncate", json={"to": 0}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["messages"] == []
    assert r.json()["session"]["message_count"] == 0

    # length alias
    client.post(f"/api/sessions/{sid}/chat", json={"content": "again"}, headers=AUTH)
    r = client.post(f"/api/sessions/{sid}/truncate", json={"length": 1}, headers=AUTH)
    assert r.status_code == 200
    assert len(r.json()["messages"]) == 1


# ---------------------------------------------------------------------------
# Characters & settings
# ---------------------------------------------------------------------------

def test_characters_crud_and_session_nulling(client):
    r = client.get("/api/characters", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == []

    r = client.post(
        "/api/characters",
        json={"name": "Alice", "system_prompt": "You are Alice"},
        headers=AUTH,
    )
    assert r.status_code == 200
    ch = r.json()
    assert ch["name"] == "Alice"
    assert ch["system_prompt"] == "You are Alice"
    assert ch["user_persona"] == ""
    cid = ch["id"]

    r = client.patch(f"/api/characters/{cid}", json={"user_persona": "Bob"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["user_persona"] == "Bob"
    assert r.json()["name"] == "Alice"

    r = client.put(f"/api/characters/{cid}", json={"name": "Alice2"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["name"] == "Alice2"
    assert r.json()["system_prompt"] == "You are Alice"

    r = client.get("/api/characters", headers=AUTH)
    assert len(r.json()) == 1

    s = client.post("/api/sessions", json={"character_id": cid}, headers=AUTH).json()
    assert s["character_id"] == cid

    r = client.delete(f"/api/characters/{cid}", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {"ok": True}

    detail = client.get(f"/api/sessions/{s['id']}", headers=AUTH).json()
    assert detail["session"]["character_id"] is None
    assert detail["character"] is None


def test_settings_defaults_and_partial_updates(client):
    r = client.get("/api/settings", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {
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

    r = client.patch("/api/settings", json={"temperature": 0.3, "thinking": True}, headers=AUTH)
    assert r.status_code == 200
    data = r.json()
    assert data["temperature"] == 0.3
    assert data["thinking"] is True
    assert data["top_k"] == 64
    assert data["max_tokens"] == 4096

    r = client.put("/api/settings", json={"max_tokens": 1234}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["max_tokens"] == 1234
    assert r.json()["temperature"] == 0.3

    r = client.post("/api/settings", json={"profile": "chat", "top_p": 0.5}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["top_p"] == 0.5
    assert r.json()["max_tokens"] == 1234

    persisted = client.get("/api/settings", headers=AUTH).json()
    assert persisted["top_p"] == 0.5
    assert persisted["thinking"] is True


# ---------------------------------------------------------------------------
# Tokenize
# ---------------------------------------------------------------------------

def test_tokenize_fallback(client):
    r = client.post("/api/tokenize", json={"text": ""}, headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {"tokens": 0, "token_count": 0}

    r = client.post("/api/tokenize", json={"text": "a"}, headers=AUTH)
    assert r.json() == {"tokens": 1, "token_count": 1}

    r = client.post("/api/tokenize", json={"content": "hello world"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json()["tokens"] == 3
    assert r.json()["token_count"] == 3


def test_tokenize_uses_upstream_when_available(client, monkeypatch):
    class FakeResp:
        status_code = 200

        def json(self):
            return {"tokens": [1, 2, 3, 4, 5]}

    class FakeClient:
        def __init__(self, *a, **kw):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *a):
            return False

        async def post(self, url, json=None):
            assert url.endswith("/tokenize")
            assert json == {"content": "hello"}
            return FakeResp()

    monkeypatch.setattr(server.httpx, "AsyncClient", FakeClient)
    r = client.post("/api/tokenize", json={"text": "hello"}, headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {"tokens": 5, "token_count": 5}


# ---------------------------------------------------------------------------
# SSE chat
# ---------------------------------------------------------------------------

def test_chat_sse_stream_persists_and_payload(client, monkeypatch):
    payloads = []
    monkeypatch.setattr(
        server,
        "stream_upstream_chat",
        fake_upstream(["Hel", "lo"], timings={"predicted_ms": 42}, captured=payloads),
    )

    r = client.post(
        "/api/characters",
        json={"name": "C", "system_prompt": "Sys prompt", "user_persona": "Persona X"},
        headers=AUTH,
    )
    cid = r.json()["id"]
    sid = client.post("/api/sessions", json={"character_id": cid}, headers=AUTH).json()["id"]

    r = client.post(f"/api/sessions/{sid}/chat", json={"content": "Hi"}, headers=AUTH)
    assert r.status_code == 200
    assert r.headers["content-type"].startswith("text/event-stream")
    assert "no-cache" in r.headers.get("cache-control", "")

    events, done_markers = parse_sse_events(r.text)
    assert done_markers == 1
    types = [e["type"] for e in events]
    assert "status" in types
    assert [e["text"] for e in events if e["type"] == "delta"] == ["Hel", "lo"]
    done = [e for e in events if e["type"] == "done"][0]
    assert done["message"]["role"] == "assistant"
    assert done["message"]["content"] == "Hello"
    assert isinstance(done["message"]["id"], int)
    assert done["session"]["id"] == sid
    assert done["session"]["message_count"] == 2
    assert done["timings"] == {"predicted_ms": 42}
    assert done["context_limit"] == 131072

    # Verify upstream payload
    assert len(payloads) == 1
    p = payloads[0]
    assert p["model"] == "gemma-4-uncensored"
    assert p["stream"] is True
    assert p["max_tokens"] == 4096
    assert p["temperature"] == 0.8
    assert p["top_k"] == 64
    assert p["top_p"] == 0.95
    assert p["min_p"] == 0.05
    assert p["repeat_penalty"] == 1.1
    assert p["presence_penalty"] == 0.1
    assert p["messages"][0]["role"] == "system"
    assert p["messages"][0]["content"] == "Sys prompt\n\n[User persona]\nPersona X"
    assert p["messages"][1] == {"role": "user", "content": "Hi"}

    # Persisted
    detail = client.get(f"/api/sessions/{sid}", headers=AUTH).json()
    assert [m["role"] for m in detail["messages"]] == ["user", "assistant"]
    assert detail["messages"][0]["content"] == "Hi"
    assert detail["messages"][1]["content"] == "Hello"
    assert detail["session"]["message_count"] == 2


def test_chat_validation_errors(client):
    sid = client.post("/api/sessions", json={}, headers=AUTH).json()["id"]
    r = client.post(f"/api/sessions/{sid}/chat", json={"content": ""}, headers=AUTH)
    assert r.status_code in (400, 422)
    r = client.post(f"/api/sessions/{sid}/chat", json={}, headers=AUTH)
    assert r.status_code in (400, 422)
    r = client.post(f"/api/sessions/{sid}/chat", json={"regenerate": True}, headers=AUTH)
    assert r.status_code in (400, 422)
    r = client.post("/api/sessions/99999/chat", json={"content": "x"}, headers=AUTH)
    assert r.status_code == 404


def test_chat_regenerate(client, monkeypatch):
    monkeypatch.setattr(server, "stream_upstream_chat", fake_upstream(["First reply"]))
    sid = client.post("/api/sessions", json={}, headers=AUTH).json()["id"]
    r = client.post(f"/api/sessions/{sid}/chat", json={"content": "Original"}, headers=AUTH)
    assert r.status_code == 200

    # Regenerate without content: trailing assistant removed/replaced.
    monkeypatch.setattr(server, "stream_upstream_chat", fake_upstream(["Second reply"]))
    r = client.post(
        f"/api/sessions/{sid}/chat", json={"regenerate": True}, headers=AUTH
    )
    assert r.status_code == 200
    events, markers = parse_sse_events(r.text)
    assert markers == 1
    done = [e for e in events if e["type"] == "done"][0]
    assert done["message"]["content"] == "Second reply"
    detail = client.get(f"/api/sessions/{sid}", headers=AUTH).json()
    assert [m["content"] for m in detail["messages"]] == ["Original", "Second reply"]
    assert detail["session"]["message_count"] == 2

    # Regenerate with new content replaces last user message.
    monkeypatch.setattr(server, "stream_upstream_chat", fake_upstream(["Third reply"]))
    r = client.post(
        f"/api/sessions/{sid}/chat",
        json={"regenerate": True, "content": "Edited"},
        headers=AUTH,
    )
    assert r.status_code == 200
    detail = client.get(f"/api/sessions/{sid}", headers=AUTH).json()
    assert [m["content"] for m in detail["messages"]] == ["Edited", "Third reply"]
    assert [m["role"] for m in detail["messages"]] == ["user", "assistant"]
    assert detail["session"]["message_count"] == 2


def test_chat_starting_server_event_when_enabled(client, monkeypatch):
    sid = client.post("/api/sessions", json={}, headers=AUTH).json()["id"]
    monkeypatch.setenv("GEMMA_HARNESS_DISABLE_SYSTEMD", "0")

    async def fake_healthy(url):
        return False

    async def fake_ensure():
        return None

    monkeypatch.setattr(server, "_url_healthy", fake_healthy)
    monkeypatch.setattr(server, "_ensure_chat_ready_for_generation", fake_ensure)
    monkeypatch.setattr(server, "stream_upstream_chat", fake_upstream(["ok"]))
    r = client.post(f"/api/sessions/{sid}/chat", json={"content": "go"}, headers=AUTH)
    assert r.status_code == 200
    events, markers = parse_sse_events(r.text)
    phases = [e.get("phase") for e in events if e["type"] == "status"]
    assert phases == ["starting_server", "generating"]
    assert markers == 1


def test_chat_upstream_error_event(client, monkeypatch):
    async def failing_stream(payload):
        raise RuntimeError("upstream down")
        yield  # pragma: no cover

    monkeypatch.setattr(server, "stream_upstream_chat", failing_stream)
    sid = client.post("/api/sessions", json={}, headers=AUTH).json()["id"]
    r = client.post(f"/api/sessions/{sid}/chat", json={"content": "Hi"}, headers=AUTH)
    assert r.status_code == 200
    events, markers = parse_sse_events(r.text)
    errs = [e for e in events if e["type"] == "error"]
    assert errs and "upstream down" in errs[0]["detail"]
    assert markers == 1
    detail = client.get(f"/api/sessions/{sid}", headers=AUTH).json()
    assert [m["role"] for m in detail["messages"]] == ["user"]


def test_stream_upstream_ignores_reasoning_content(monkeypatch):
    captured_payload = {}

    class FakeResponse:
        status_code = 200

        async def __aenter__(self):
            return self

        async def __aexit__(self, *a):
            return False

        async def aiter_lines(self):
            yield 'data: {"choices":[{"delta":{"reasoning_content":"SECRET","content":"Hi"}}]}'
            yield 'data: {"choices":[{"delta":{"reasoning_content":"MORE"}}]}'
            yield 'data: {"choices":[{"delta":{"content":"!"}}]}'
            yield 'data: {"choices":[],"timings":{"predicted_ms":7}}'
            yield 'data: [DONE]'

    class FakeClient:
        def __init__(self, *a, **kw):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *a):
            return False

        def stream(self, method, url, json=None):
            assert method == "POST"
            assert url.endswith("/v1/chat/completions")
            captured_payload.update(json)
            return FakeResponse()

    monkeypatch.setattr(server.httpx, "AsyncClient", FakeClient)

    async def collect():
        return [ev async for ev in server.stream_upstream_chat({"model": "x"})]

    import asyncio

    events = asyncio.run(collect())
    assert captured_payload["model"] == "x"
    deltas = [e["text"] for e in events if e["type"] == "delta"]
    assert deltas == ["Hi", "!"]
    assert all("SECRET" not in d and "MORE" not in d for d in deltas)
    timings = [e["timings"] for e in events if e["type"] == "timings"]
    assert timings == [{"predicted_ms": 7}]


# ---------------------------------------------------------------------------
# Cancel
# ---------------------------------------------------------------------------

def test_cancel_generation_basic(client, monkeypatch):
    started = threading.Event()
    release = threading.Event()

    async def slow_stream(payload):
        yield {"type": "delta", "text": "partial"}
        # Keep the upstream open until released/cancelled.
        while not release.is_set():
            import asyncio

            try:
                await asyncio.sleep(0.05)
            except Exception:
                break
        started.set()

    monkeypatch.setattr(server, "stream_upstream_chat", slow_stream)
    sid = client.post("/api/sessions", json={}, headers=AUTH).json()["id"]

    collected = {"lines": [], "error": None}

    def run_stream():
        try:
            with client.stream(
                "POST",
                f"/api/sessions/{sid}/chat",
                json={"content": "Hi"},
                headers=AUTH,
            ) as resp:
                assert resp.status_code == 200
                for line in resp.iter_lines():
                    if line.startswith("data:"):
                        collected["lines"].append(line)
                        if '"partial"' in line:
                            started.set()
                            # Wait briefly for cancel request to be issued.
        except Exception as exc:  # pragma: no cover - diagnostic
            collected["error"] = exc

    t = threading.Thread(target=run_stream, daemon=True)
    t.start()
    assert started.wait(timeout=5), "stream never emitted first delta"

    r = client.post(f"/api/sessions/{sid}/cancel", headers=AUTH)
    assert r.status_code == 200
    assert r.json() == {"ok": True}

    # Idempotent and stop alias.
    r = client.post(f"/api/sessions/{sid}/cancel", headers=AUTH)
    assert r.status_code == 200
    r = client.post(f"/api/sessions/{sid}/stop", headers=AUTH)
    assert r.status_code == 200
    r = client.post("/api/cancel", json={"session_id": sid}, headers=AUTH)
    assert r.status_code == 200
    r = client.post("/api/cancel", json={}, headers=AUTH)
    assert r.status_code == 200

    release.set()
    t.join(timeout=5)
    assert not t.is_alive(), "stream did not terminate after cancel"
    assert collected["error"] is None

    # No partial assistant message persisted.
    detail = client.get(f"/api/sessions/{sid}", headers=AUTH).json()
    assert [m["role"] for m in detail["messages"]] == ["user"]
    assert detail["session"]["message_count"] == 1
    joined = "\n".join(collected["lines"])
    assert '"type": "done"' not in joined
