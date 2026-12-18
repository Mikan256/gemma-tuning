#!/usr/bin/env bash
# Switch the theiacode local Gemma server profile and matching context limit.
# Usage: ./scripts/theiacode-profile.sh {dev|balanced|fast|quality|long|max|vision}
# Note: roleplay/chat server is selected separately via ./scripts/mode.sh chat (port 9932).
set -euo pipefail

PROFILE="${1:-}"
case "$PROFILE" in
  dev)      CTX=131072 ;;
  balanced) CTX=32768 ;;
  fast)     CTX=24576 ;;
  quality)  CTX=16384 ;;
  long)     CTX=131072 ;;
  max)      CTX=262144 ;;
  vision)   CTX=16384 ;;
  *)
    echo "Usage: $0 {dev|balanced|fast|quality|long|max|vision}" >&2
    exit 1
    ;;
esac

UNIT="$HOME/.config/systemd/user/llama-server.service"
CONFIG="$HOME/.config/opencode/opencode.jsonc"

python3 - "$UNIT" "$CONFIG" "$PROFILE" "$CTX" <<'PY'
import json, re, sys

unit_path, config_path, profile, ctx = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])

with open(unit_path) as f:
    unit = f.read()
new_unit, n = re.subn(r"(?m)^Environment=PROFILE=.*$", f"Environment=PROFILE={profile}", unit)
if n == 0:
    new_unit = unit.replace("[Service]\n", f"[Service]\nEnvironment=PROFILE={profile}\n", 1)
with open(unit_path, "w") as f:
    f.write(new_unit)

with open(config_path) as f:
    cfg = json.load(f)
models = cfg["providers"]["local-llama"]["models"]
if "gemma-4-uncensored" not in models:
    sys.exit("gemma-4-uncensored model not found in theiacode config")
models["gemma-4-uncensored"].setdefault("limit", {})["context"] = ctx
with open(config_path, "w") as f:
    json.dump(cfg, f, indent=2, ensure_ascii=False)
    f.write("\n")
print(f"updated {unit_path} (PROFILE={profile}) and {config_path} (context={ctx})")
PY

systemctl --user daemon-reload
systemctl --user restart llama-server.service

for _ in $(seq 1 180); do
  if curl -sf --max-time 1 http://127.0.0.1:9931/health >/dev/null 2>&1; then
    echo "theiacode profile=$PROFILE context=$CTX ready at http://127.0.0.1:9931/v1"
    exit 0
  fi
  sleep 1
done

echo "ERROR: llama-server did not become healthy; recent logs:" >&2
systemctl --user status llama-server.service --no-pager >&2 || true
exit 1
