#!/usr/bin/env bash
# Interactive terminal chat with Gemma 4 12B Uncensored + MTP speculative decoding.
# Pass a prompt as arguments for a one-shot answer: ./scripts/chat.sh "Hello"
# Profiles (PROFILE=...): chat (default, roleplay) | dev (subagent) |
#                         balanced | fast | quality | long | max | vision.
# Default is chat: 128K hybrid KV, reasoning OFF, creative sampling.
# For the always-on server + REPL use `gemma-chat` (port 9932) or `mode.sh chat`.
set -euo pipefail
source "$(dirname "$(readlink -f "$0")")/env.sh"

PROFILE="${PROFILE:-chat}"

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
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 131072 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 0 \
        --spec-draft-n-max 2 --spec-draft-sampling probabilistic
    )
    SAMPLING=(
      --temp 0.3 --top-k 64 --top-p 0.9 --min-p 0.05 --repeat-penalty 1.05
    )
    PROFILE_REASONING="off"
    ;;
  chat)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 131072 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 0 \
        --spec-draft-n-max 2 --spec-draft-sampling probabilistic
    )
    SAMPLING=(
      --temp 0.8 --top-k 64 --top-p 0.95 --min-p 0.05 --repeat-penalty 1.1 --presence-penalty 0.1
    )
    PROFILE_REASONING="off"
    ;;
  balanced)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 32768 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 3 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  fast)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 24576 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 99 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  quality)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 16384 -b 1024 -ub 64
      -ctk q8_0 -ctv q8_0
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 1 \
        --spec-draft-n-max 10 --spec-draft-sampling probabilistic
    )
    ;;
  long)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 131072 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 0 \
        --spec-draft-n-max 3 --spec-draft-sampling probabilistic
    )
    ;;
  max)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
      -c 262144 -b 1024 -ub 128
      -ctk q4_0 -ctv q4_0 -nkvo --no-op-offload
      -md "$MTP_MODEL" --spec-type draft-mtp -ngld 99 \
        --spec-draft-n-max 3 --spec-draft-sampling probabilistic
    )
    ;;
  vision)
    ARGS=(
      -ngl 99 -fa on -np 1 -t "${THREADS:-6}"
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

EXTRA=()
if [[ $# -gt 0 ]]; then
  EXTRA+=(--single-turn --prompt "$*")
fi

exec "$LLAMA_DIR/llama-cli" \
  -m "$MODEL" \
  "${ARGS[@]}" \
  "${SAMPLING[@]}" \
  --no-display-prompt \
  "${EXTRA[@]}"
