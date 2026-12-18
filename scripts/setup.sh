#!/usr/bin/env bash
# First-time setup for gemma-tuning:
#   1. Download official llama.cpp b13435 prebuilt (CUDA 12.8) + CUDA runtime (b13400 shared libs)
#   2. Download the Gemma 4 12B Uncensored QAT GGUF + MTP drafter + mmproj
#   3. Build the hybrid-KV llama.cpp binaries (SWA KV on GPU / global KV on host RAM)
#
# Requirements: Linux x86_64, NVIDIA GPU, curl, tar, python3, clang/clang++, cmake, ninja.
# Disk: roughly 12 GB free (model ~7.3 GB, binaries/source ~1 GB, build temp ~1 GB).
# Usage: ./scripts/setup.sh            (env: SKIP_MODELS=1, SKIP_VERIFY=1, SKIP_BUILD=1)
set -euo pipefail

ROOT="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
BIN_DIR="$ROOT/bin/llama.cpp"
MODEL_DIR="$ROOT/models"
mkdir -p "$BIN_DIR" "$MODEL_DIR"

fetch() {
  local url="$1" out="$2"
  echo "[setup] download: $url"
  curl -fL --retry 5 -C - -o "$out" "$url"
}

extract_dir_with_file() {
  # extract_dir_with_file <tar.gz> <file> <dest_dir>
  local archive="$1" target="$2" dest="$3"
  local tmp
  tmp="$(mktemp -d)"
  mkdir -p "$tmp/extract"
  tar -xzf "$archive" -C "$tmp/extract"
  local found
  found="$(find "$tmp/extract" -maxdepth 4 -type f -name "$target" -print -quit)"
  if [[ -z "$found" ]]; then
    echo "[setup] ERROR: '$target' not found in $archive" >&2
    rm -rf "$tmp"
    exit 1
  fi
  local src_dir
  src_dir="$(dirname "$found")"
  rm -rf "$dest"
  mkdir -p "$(dirname "$dest")"
  mv "$src_dir" "$dest"
  rm -rf "$tmp"
}

# ---- 1. llama.cpp official prebuilt + CUDA runtime -------------------------------
if [[ ! -x "$BIN_DIR/llama-b13435/llama-server" ]]; then
  tmp_tar="$(mktemp /tmp/llama-b13435.XXXXXX.tar.gz)"
  fetch "https://github.com/ggml-org/llama.cpp/releases/download/b13435/llama-b13435-bin-ubuntu-cuda-12.8-x64.tar.gz" "$tmp_tar"
  extract_dir_with_file "$tmp_tar" "llama-server" "$BIN_DIR/llama-b13435"
  rm -f "$tmp_tar"
  echo "[setup] installed $BIN_DIR/llama-b13435"
else
  echo "[setup] official b13435 prebuilt already present"
fi

CUDART_NAME="cudart-llama-b13400-bin-ubuntu-cuda-12.8-x64"
if [[ ! -f "$BIN_DIR/$CUDART_NAME/libcudart.so.12" ]]; then
  tmp_tar="$(mktemp /tmp/cudart-b13400.XXXXXX.tar.gz)"
  fetch "https://github.com/ggml-org/llama.cpp/releases/download/b13400/cudart-llama-b13400-bin-ubuntu-cuda-12.8-x64.tar.gz" "$tmp_tar"
  extract_dir_with_file "$tmp_tar" "libcudart.so.12" "$BIN_DIR/$CUDART_NAME"
  rm -f "$tmp_tar"
  echo "[setup] installed $BIN_DIR/$CUDART_NAME"
else
  echo "[setup] CUDA runtime already present"
fi

# ---- 2. Models -------------------------------------------------------------------
if [[ "${SKIP_MODELS:-0}" != "1" ]]; then
  HF_BASE="https://huggingface.co/HauhauCS/Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced/resolve/main"
  # name|sha256
  MODELS=(
    "Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-Q4_K_M.gguf|59656d7494d6376ca97e9e20b64ea2e16cd97f12ec6d47bfccba91cb785b5134"
    "mtp-gemma-4-12B-it.gguf|c50c91c35f04903815b2e8930cbb8c8c5bee0e1aa00748c30a7b8ff05d2310b4"
    "mmproj-Gemma4-12B-QAT-Uncensored-HauhauCS-Balanced-BF16.gguf|b59e815479b7e5f0665bd29e6784c104a368092bcbc63120148c606f9276ab8e"
  )
  for entry in "${MODELS[@]}"; do
    name="${entry%%|*}"
    sha="${entry##*|}"
    out="$MODEL_DIR/$name"
    if [[ ! -s "$out" ]]; then
      fetch "$HF_BASE/$name" "$out"
    fi
    if [[ "${SKIP_VERIFY:-0}" != "1" ]]; then
      echo "[setup] verify sha256: $name"
      echo "$sha  $out" | sha256sum -c -
    fi
  done
else
  echo "[setup] SKIP_MODELS=1 -> skipping model downloads"
fi

# ---- 3. Hybrid-KV build ----------------------------------------------------------
if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  "$ROOT/scripts/build-hybrid.sh"
fi

echo "[setup] done."
echo "  next: ./scripts/mode.sh dev   # dev server (port 9931)"
echo "        ./scripts/mode.sh chat  # roleplay server (port 9932)"
