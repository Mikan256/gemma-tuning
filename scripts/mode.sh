#!/usr/bin/env bash
# Switch the active local Gemma 4 server role (only one fits in 8GB VRAM at a time).
#   dev  : llama-server.service       port 9931, PROFILE=dev  (development subagents / theiacode)
#   chat : llama-server-chat.service  port 9932, PROFILE=chat (AI chat / roleplay)
# Usage: ./scripts/mode.sh {dev|chat|status|stop}
set -euo pipefail

DEV_URL="http://127.0.0.1:9931"
CHAT_URL="http://127.0.0.1:9932"

wait_health() {
  local url="$1" label="$2" svc="$3"
  for _ in $(seq 1 180); do
    if curl -sf --max-time 1 "$url/health" >/dev/null 2>&1; then
      echo "[mode] $label ready at $url/v1"
      return 0
    fi
    sleep 1
  done
  echo "[mode] ERROR: $label did not become healthy; recent unit logs:" >&2
  systemctl --user status "$svc" --no-pager >&2 || true
  return 1
}

case "${1:-status}" in
  dev)
    systemctl --user start llama-server.service
    wait_health "$DEV_URL" "dev/agent (PROFILE=dev)" "llama-server.service"
    ;;
  chat)
    systemctl --user start llama-server-chat.service
    wait_health "$CHAT_URL" "chat/roleplay (PROFILE=chat)" "llama-server-chat.service"
    ;;
  status)
    for svc in llama-server.service llama-server-chat.service; do
      printf '%-32s %s\n' "$svc" "$(systemctl --user is-active "$svc" 2>/dev/null || true)"
    done
    printf 'dev  health (9931): '; curl -s --max-time 2 "$DEV_URL/health" || printf 'down'; echo
    printf 'chat health (9932): '; curl -s --max-time 2 "$CHAT_URL/health" || printf 'down'; echo
    nvidia-smi --query-gpu=memory.used,memory.free --format=csv,noheader
    ;;
  stop)
    systemctl --user stop llama-server.service llama-server-chat.service
    echo "[mode] both servers stopped"
    ;;
  *)
    echo "Usage: $0 {dev|chat|status|stop}" >&2
    exit 1
    ;;
esac
