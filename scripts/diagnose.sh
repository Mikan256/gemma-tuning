#!/usr/bin/env bash
# Print diagnostics for troubleshooting the local Gemma 4 setup.
set +e
cd "$(dirname "$(readlink -f "$0")")/.."
source scripts/env.sh
echo "=== pwd ==="; pwd
echo "=== binaries/models ==="
ls -lh "$LLAMA_DIR/llama-cli" "$LLAMA_DIR/llama-server" "$MODEL" "$MTP_MODEL" "$MMPROJ"
echo "=== CUDA device ==="
"$LLAMA_DIR/llama-cli" --list-devices 2>&1 | tail -5
echo "=== GPU memory ==="
nvidia-smi --query-gpu=name,memory.used,memory.free,memory.total --format=csv
nvidia-smi --query-compute-apps=pid,process_name,used_memory --format=csv
echo "=== running llama processes ==="
pgrep -af "llama-(cli|server)" | grep -v pgrep
echo "=== host memory ==="
free -h | head -2
echo "=== profiles ==="
grep -nE '^  (dev|chat|balanced|fast|quality|long|max|vision)\)' scripts/chat.sh scripts/start-server.sh
