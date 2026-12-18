#!/usr/bin/env bash
# Download the Parakeet-TDT v3 (int8) model and Silero VAD into ./models
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p models
BASE=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models
NAME=sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8

if [ ! -f "models/$NAME/tokens.txt" ]; then
  echo "downloading $NAME ..."
  curl -fL --retry 3 -o "models/$NAME.tar.bz2" "$BASE/$NAME.tar.bz2"
  tar -xjf "models/$NAME.tar.bz2" -C models
  rm "models/$NAME.tar.bz2"
fi
if [ ! -f models/silero_vad.onnx ]; then
  echo "downloading silero_vad.onnx ..."
  curl -fL --retry 3 -o models/silero_vad.onnx "$BASE/silero_vad.onnx"
fi
ls -la "models/$NAME" models/silero_vad.onnx
