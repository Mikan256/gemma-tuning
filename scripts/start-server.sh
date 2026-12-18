#!/usr/bin/env bash
# Launch OpenAI-compatible llama-server for Gemma 4 12B Uncensored (QAT Q4_K_M).
# Profiles (PROFILE=...):
#   dev:                development subagent (search/exploration/translation):
#                       128K hybrid KV, reasoning OFF, deterministic sampling
#                       (temp 0.3 / top_k 64 / top_p 0.9 / min_p 0.05 / repeat 1.05),
#                       CPU MTP draft n-max 2 (best with reasoning OFF).
#                       ~29-31 t/s @2K, ~590 t/s prefill, VRAM 7,666-7,694 MiB.
#   chat:               AI chat / roleplay:
#                       128K hybrid KV, reasoning OFF, creative sampling
#                       (temp 0.8 / top_k 64 / top_p 0.95 / min_p 0.05 / repeat 1.1 / presence 0.1),
#                       CPU MTP draft n-max 2 (best with reasoning OFF).
#                       ~29 t/s @2K, ~590 t/s prefill, VRAM 7,666-7,694 MiB.
#   balanced (default): 32K ctx, q4_0 KV, MTP draft 3 of 4 layers on GPU.
#                       ~41.7 t/s (39-42), VRAM 7,717-7,725 MiB (usable 7,785 MiB).
#   fast:               24K ctx, q4_0 KV, MTP draft fully on GPU.
#                       ~43.4-47.3 t/s, VRAM 7,703-7,711 MiB.
#   quality:            16K ctx, q8_0 KV, MTP draft 1 layer on GPU, ub 64.
#                       ~36.1 t/s, VRAM 7,723-7,731 MiB.
#   long:               128K ctx, hybrid KV: SWA 40 layers' KV on GPU, global 8 layers'
#                       KV in host RAM (-nkvo), full GPU layers, CPU MTP n-max 3.
#                       Reasoning default (author sampling). ~31 t/s @2K, ~590 t/s prefill,
#                       VRAM 7,666-7,694 MiB.
#   max:                256K ctx (model maximum), hybrid KV + --no-op-offload,
#                       GPU MTP draft n-max 3. ~10-20 t/s gen, ~250-276 t/s prefill,
#                       VRAM 7,546-7,568 MiB (~217 MiB headroom).
#   vision:             16K ctx, q4_0 KV, mmproj on CPU, MTP draft fully on GPU.
#                       VRAM 7,648-7,657 MiB, image test 2.4s.
#
# Env: PROFILE, BIND_HOST (127.0.0.1), PORT (8080), THREADS (6),
#      REASONING (on|off|auto; overrides profile default),
#      REASONING_BUDGET (unset; if set, forces reasoning on + adds --reasoning-budget).
# Extra CLI args are passed through to llama-server (e.g. --reasoning-budget 512).
set -euo pipefail
source "$(dirname "$(readlink -f "$0")")/env.sh"

PROFILE="${PROFILE:-balanced}"
BIND_HOST="${BIND_HOST:-127.0.0.1}"
PORT="${PORT:-8080}"
THREADS="${THREADS:-6}"

# Author-recommended sampling defaults (used for generic profiles).
SAMPLING=(
  --temp 0.6
  --top-k 64
  --top-p 0.9
  --min-p 0.05
  --repeat-penalty 1.1
)
PROFILE_REASONING=""

case "$PROFILE" in
  dev)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 131072 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 0 \
        --spec-draft-n-max 2 --spec-draft-sampling probabilistic
    )
    SAMPLING=(
      --temp 0.3
      --top-k 64
      --top-p 0.9
      --min-p 0.05
      --repeat-penalty 1.05
    )
    PROFILE_REASONING="off"
    ;;
  chat)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 131072 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 0 \
        --spec-draft-n-max 2 --spec-draft-sampling probabilistic
    )
    SAMPLING=(
      --temp 0.8
      --top-k 64
      --top-p 0.95
      --min-p 0.05
      --repeat-penalty 1.1
      --presence-penalty 0.1
    )
    PROFILE_REASONING="off"
    ;;
  balanced)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 32768 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 3 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  fast)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 24576 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 99 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  quality)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 16384 -b 1024 -ub 64
      -ctk q8_0 -ctv q8_0
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 1 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  long)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 131072 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 0 \
        --spec-draft-n-max 3 --spec-draft-sampling probabilistic
    )
    ;;
  max)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 262144 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo --no-op-offload
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 99 \
        --spec-draft-n-max 3 --spec-draft-sampling probabilistic
    )
    ;;
  vision)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "$THREADS"
      -c 16384 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0
      --mmproj "$MMPROJ" --no-mmproj-offload
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 99 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  *)
    echo "Unknown PROFILE='$PROFILE' (use: dev | chat | balanced | fast | quality | long | max | vision)" >&2
    exit 1
    ;;
esac

# Thinking mode: dev/chat default OFF for low latency; override with REASONING=on|auto|off.
# REASONING_BUDGET forces reasoning on unless REASONING=off is explicit.
if [[ -n "${REASONING:-}" ]]; then
  ARGS+=(--reasoning "$REASONING")
elif [[ -n "${REASONING_BUDGET:-}" ]]; then
  ARGS+=(--reasoning on)
elif [[ -n "$PROFILE_REASONING" ]]; then
  ARGS+=(--reasoning "$PROFILE_REASONING")
fi
if [[ -n "${REASONING_BUDGET:-}" && "${REASONING:-on}" != "off" ]]; then
  ARGS+=(--reasoning-budget "$REASONING_BUDGET")
fi

echo "[llama-server] profile=$PROFILE host=$BIND_HOST port=$PORT"
exec "$LLAMA_DIR/llama-server" \
  -m "$MODEL" \
  -a "gemma-4-uncensored" \
  "${ARGS[@]}" \
  "${SAMPLING[@]}" \
  --host "$BIND_HOST" --port "$PORT" \
  --no-webui \
  "$@"
