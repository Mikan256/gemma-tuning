#!/usr/bin/env python3
"""Terminal client for the local Gemma 4 roleplay/chat server (OpenAI compatible, port 9932)."""
import json
import os
import sys
import urllib.error
import urllib.request

BASE_URL = os.environ.get("LOCAL_LLM_CHAT_URL", "http://127.0.0.1:9932/v1").rstrip("/")
MODEL = os.environ.get("LOCAL_LLM_CHAT_MODEL", "gemma-4-uncensored")
MAX_TOKENS = int(os.environ.get("CHAT_MAX_TOKENS", "4096"))
TIMEOUT = float(os.environ.get("CHAT_TIMEOUT", "600"))


def stream_chat(messages):
    payload = {
        "model": MODEL,
        "messages": messages,
        "max_tokens": MAX_TOKENS,
        "stream": True,
    }
    req = urllib.request.Request(
        f"{BASE_URL}/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json", "Accept": "text/event-stream"},
    )
    parts = []
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            for raw in resp:
                line = raw.decode("utf-8", "replace").strip()
                if not line.startswith("data:"):
                    continue
                data = line[5:].strip()
                if data == "[DONE]":
                    break
                try:
                    obj = json.loads(data)
                except json.JSONDecodeError:
                    continue
                choices = obj.get("choices") or []
                if not choices:
                    continue
                delta = choices[0].get("delta") or {}
                text = delta.get("content") or ""
                if text:
                    print(text, end="", flush=True)
                    parts.append(text)
        print()
        return "".join(parts)
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")[:500]
        raise RuntimeError(f"server error HTTP {e.code}: {detail}") from e
    except urllib.error.URLError as e:
        raise RuntimeError(
            f"chat server ({BASE_URL}) に接続できません: {e.reason}\n"
            "  ./scripts/mode.sh chat でチャット用サーバーを起動してください。"
        ) from e


def main():
    system_prompt = os.environ.get("SYSTEM_PROMPT") or ""
    messages = [{"role": "system", "content": system_prompt}] if system_prompt else []
    args = sys.argv[1:]

    if args:
        messages.append({"role": "user", "content": " ".join(args)})
        try:
            stream_chat(messages)
            return 0
        except RuntimeError as e:
            print(e, file=sys.stderr)
            return 1

    print("Gemma 4 roleplay chat (chat profile, 128K context, reasoning OFF).")
    print("  /exit or Ctrl+D : quit      /clear : reset conversation")
    print("  /system <text>  : set system prompt / persona")
    try:
        while True:
            try:
                user = input("> ")
            except (EOFError, KeyboardInterrupt):
                print()
                break
            text = user.strip()
            if not text:
                continue
            if text in ("/exit", "/quit"):
                break
            if text == "/help":
                print("  /exit, /clear, /system <text>  (SYSTEM_PROMPT env also sets persona)")
                continue
            if text == "/clear":
                messages = [{"role": "system", "content": system_prompt}] if system_prompt else []
                print("[cleared]")
                continue
            if text.startswith("/system "):
                system_prompt = text[8:].strip()
                messages = [{"role": "system", "content": system_prompt}] + [
                    m for m in messages if m.get("role") != "system"
                ]
                print("[system prompt set]")
                continue
            messages.append({"role": "user", "content": user})
            try:
                content = stream_chat(messages)
            except RuntimeError as e:
                print(e, file=sys.stderr)
                messages.pop()
                continue
            messages.append({"role": "assistant", "content": content})
    finally:
        print("開発用サーバーへ戻すには: /home/mikan/Development/localllm/scripts/mode.sh dev")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
