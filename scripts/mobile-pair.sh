#!/usr/bin/env bash
# Pair the Android app with the Gemma Harness mobile API on the LAN.
# Prints the base URL, bearer token, an ANSI QR code, and a single-line JSON summary.
set -euo pipefail

PORT="${GEMMA_HARNESS_PORT:-8787}"
TOKEN="${GEMMA_HARNESS_TOKEN:-}"

if [ -z "$TOKEN" ]; then
  TOKEN_FILE="${HOME}/.config/gemma-harness/token"
  if [ -s "$TOKEN_FILE" ]; then
    TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE")"
  else
    mkdir -p "$(dirname "$TOKEN_FILE")"
    chmod 700 "$(dirname "$TOKEN_FILE")" 2>/dev/null || true
    TOKEN="$(python3 - <<'PY'
import secrets
print(secrets.token_urlsafe(32))
PY
)"
    umask 077
    printf '%s' "$TOKEN" > "$TOKEN_FILE"
    chmod 600 "$TOKEN_FILE"
  fi
fi

IP="$(ip route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i <= NF; i++) if ($i == "src") { print $(i + 1); exit }}' || true)"
if [ -z "$IP" ]; then
  IP="$(hostname -I 2>/dev/null | awk '{print $1}' || true)"
fi
if [ -z "$IP" ]; then
  IP="127.0.0.1"
fi

URL="http://${IP}:${PORT}"

echo "Gemma Harness URL: ${URL}"
echo "Token: ${TOKEN}"
if command -v qrencode >/dev/null 2>&1; then
  qrencode -t ANSIUTF8 "$URL" || true
else
  echo "(qrencode not found; install qrencode to display a QR code)"
fi
printf 'PAIR_JSON={"url":"%s","token":"%s"}\n' "$URL" "$TOKEN"
