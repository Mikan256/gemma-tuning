#!/usr/bin/env bash
# Run llama.cpp micro-benchmarks (no MTP; MTP/server throughput is measured via start-server.sh).
set -euo pipefail
source "$(dirname "$(readlink -f "$0")")/env.sh"

OUT="$LOCALLM_ROOT/bench/llama-bench-$(date +%Y%m%d-%H%M%S).txt"
mkdir -p "$(dirname "$OUT")"

{
  echo "### Full GPU offload, q8_0 KV cache (llama-bench default ctx)"
  "$LLAMA_DIR/llama-bench" -m "$MODEL" -ngl 99 -fa 1 -ub 256 -b 1024 \
    -ctk q8_0 -ctv q8_0 -p 512 -n 128 -r 3 -t 6
  echo
  echo "### Full GPU offload, q4_0 KV cache"
  "$LLAMA_DIR/llama-bench" -m "$MODEL" -ngl 99 -fa 1 -ub 256 -b 1024 \
    -ctk q4_0 -ctv q4_0 -p 512 -n 128 -r 3 -t 6
} | tee "$OUT"

echo "Saved: $OUT"
