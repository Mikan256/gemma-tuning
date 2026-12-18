#!/usr/bin/env bash
# Build the hybrid-KV llama.cpp for Gemma 4 on this PC:
#   - source: llama.cpp tag b13435
#   - patch : scripts/patches/llama-kv-cache-swa-hybrid.patch
#             (env LLAMA_KV_OFFLOAD_SWA=1: SWA layers' KV on GPU, global layers' KV on host)
#   - CPU-only build with dynamic backends; reuses official b13435 libggml-cuda.so
# Requires: curl, tar, python3, clang, clang++, cmake, ninja (and existing official b13435 prebuilt).
# Env: JOBS (default nproc), HYBRID_BUILD_ROOT (default /tmp/gemma-tuning-build),
#      HYBRID_INSTALL_DIR (default <repo>/bin/llama.cpp/llama-b13435-hybrid)
set -euo pipefail

ROOT="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
TAG="b13435"
BUILD_ROOT="${HYBRID_BUILD_ROOT:-/tmp/gemma-tuning-build}"
SRC_PARENT="$BUILD_ROOT/llama.cpp-$TAG"
BUILD_DIR="$SRC_PARENT/build-hybrid"
INSTALL_DIR="${HYBRID_INSTALL_DIR:-$ROOT/bin/llama.cpp/llama-b13435-hybrid}"
OFFICIAL_DIR="$ROOT/bin/llama.cpp/llama-b13435"
JOBS="${JOBS:-$(nproc)}"
CMAKE="${CMAKE:-cmake}"
NINJA="${NINJA:-ninja}"

for tool in "$CMAKE" "$NINJA" clang clang++ python3 curl tar; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "[build-hybrid] missing required tool: $tool" >&2
    echo "  hint: install clang/ninja/cmake (e.g. pip install --user cmake ninja)" >&2
    exit 1
  }
done

if [[ ! -f "$OFFICIAL_DIR/libggml-cuda.so" ]]; then
  echo "[build-hybrid] $OFFICIAL_DIR/libggml-cuda.so not found; run ./scripts/setup.sh first" >&2
  exit 1
fi

mkdir -p "$BUILD_ROOT"
if [[ ! -f "$SRC_PARENT/src/llama-kv-cache.cpp" ]]; then
  tmp_tar="$BUILD_ROOT/llama-$TAG.tar.gz"
  echo "[build-hybrid] downloading llama.cpp $TAG source"
  curl -fL --retry 5 -o "$tmp_tar" "https://github.com/ggml-org/llama.cpp/archive/refs/tags/$TAG.tar.gz"
  rm -rf "$SRC_PARENT"
  tar -xzf "$tmp_tar" -C "$BUILD_ROOT"
  rm -f "$tmp_tar"
fi

# Apply hybrid-KV patch idempotently (no `patch` binary required).
python3 - "$SRC_PARENT/src/llama-kv-cache.cpp" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1])
s = p.read_text()
if "LLAMA_KV_OFFLOAD_SWA" in s:
    print("[build-hybrid] patch already applied")
    raise SystemExit(0)
s = s.replace("#include <cstring>\n", "#include <cstring>\n#include <cstdlib>\n", 1)
old = """        if (offload) {
            auto * dev = model.dev_layer(il);
            buft = ggml_backend_dev_buffer_type(dev);

            dev_name = ggml_backend_dev_name(dev);
        }
"""
new = """        bool layer_offload = offload;
        if (!layer_offload) {
            static const bool offload_swa = []() {
                const char * env = getenv("LLAMA_KV_OFFLOAD_SWA");
                return env != nullptr && atoi(env) != 0;
            }();
            if (offload_swa && hparams.is_swa(il)) {
                auto * dev_swa = model.dev_layer(il);
                if (dev_swa != nullptr && ggml_backend_dev_type(dev_swa) != GGML_BACKEND_DEVICE_TYPE_CPU) {
                    layer_offload = true;
                }
            }
        }

        if (layer_offload) {
            auto * dev = model.dev_layer(il);
            buft = ggml_backend_dev_buffer_type(dev);

            dev_name = ggml_backend_dev_name(dev);
        }
"""
if old not in s:
    sys.exit("patch target block not found in llama-kv-cache.cpp")
s = s.replace(old, new, 1)
p.write_text(s)
print("[build-hybrid] patch applied")
PY

rm -rf "$BUILD_DIR"
CC=clang CXX=clang++ "$CMAKE" -G Ninja -B "$BUILD_DIR" -S "$SRC_PARENT" \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_RPATH='$ORIGIN' \
  -DCMAKE_BUILD_WITH_INSTALL_RPATH=ON \
  -DBUILD_SHARED_LIBS=ON \
  -DGGML_BACKEND_DL=ON \
  -DGGML_NATIVE=OFF \
  -DGGML_CPU_ALL_VARIANTS=OFF \
  -DGGML_AVX=ON -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON -DGGML_BMI2=ON \
  -DGGML_CUDA=OFF \
  -DLLAMA_BUILD_TESTS=OFF \
  -DLLAMA_BUILD_EXAMPLES=OFF \
  -DLLAMA_BUILD_TOOLS=ON \
  -DLLAMA_BUILD_SERVER=ON \
  -DLLAMA_BUILD_APP=OFF \
  -DLLAMA_BUILD_UI=OFF \
  -DLLAMA_OPENSSL=OFF \
  -DLLAMA_CURL=OFF \
  -DLLAMA_BUILD_COMMON=ON \
  -DGGML_CCACHE=OFF \
  -DCMAKE_MAKE_PROGRAM="$NINJA"

"$CMAKE" --build "$BUILD_DIR" -j "$JOBS" --target llama-server llama-cli llama-bench

rm -rf "$INSTALL_DIR"
mkdir -p "$INSTALL_DIR"
cp -a "$BUILD_DIR/bin/." "$INSTALL_DIR/"
cp "$SRC_PARENT/LICENSE" "$INSTALL_DIR/LICENSE"
# Reuse the official CUDA backend built for the same tag.
cp "$OFFICIAL_DIR/libggml-cuda.so" "$INSTALL_DIR/"
echo "[build-hybrid] installed: $INSTALL_DIR"
