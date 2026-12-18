# Source this file to use the bundled llama.cpp CUDA binaries.
ROOT="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)"
export LOCALLM_ROOT="$ROOT"
export LLAMA_DIR="$ROOT/bin/llama.cpp/llama-b13435-hybrid"
export CUDART_DIR="$ROOT/bin/llama.cpp/cudart-llama-b13400-bin-ubuntu-cuda-12.8-x64"
export LD_LIBRARY_PATH="$LLAMA_DIR:$CUDART_DIR${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
# Hybrid KV placement: SWA layers' KV cache on GPU, global layers' KV in host RAM
# when -nkvo is used (profile long / max). Ignored for normal GPU KV profiles.
export LLAMA_KV_OFFLOAD_SWA="${LLAMA_KV_OFFLOAD_SWA:-1}"
export MODEL="$ROOT/models/Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-Q4_K_M.gguf"
export MTP_MODEL="$ROOT/models/mtp-gemma-4-12B-it.gguf"
export MMPROJ="$ROOT/models/mmproj-Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-BF16.gguf"
