#!/usr/bin/env bash
# Convert a Hugging Face Whisper model (local dir or hub id) into a quantised ggml file for the phone.
#
#   ./export_ggml.sh out/my-whisper                       -> out/my-whisper-q5_0.bin
#   ./export_ggml.sh biodatlab/whisper-th-small-combined  -> starter model before any training
#
# Copy the resulting .bin to the phone and use "Import model file" in the app.
set -euo pipefail
MODEL="${1:?usage: export_ggml.sh <model dir or HF id> [quant=q5_0]}"
QUANT="${2:-q5_0}"   # q5_0 ≈ 190 MB for 'small'. q8_0 = bigger/slightly better, q4_0 = smaller/faster.
HERE="$(cd "$(dirname "$0")" && pwd)"
TOOLS="$HERE/.tools"
WHISPER_CPP_TAG="v1.8.7"   # keep in sync with app/src/main/cpp/CMakeLists.txt
mkdir -p "$TOOLS"

[ -d "$TOOLS/whisper.cpp" ] || git clone --depth 1 --branch "$WHISPER_CPP_TAG" https://github.com/ggml-org/whisper.cpp "$TOOLS/whisper.cpp"
[ -d "$TOOLS/openai-whisper" ] || git clone --depth 1 https://github.com/openai/whisper "$TOOLS/openai-whisper"  # mel filters

if [ -d "$MODEL" ]; then
  SRC="$(cd "$MODEL" && pwd)"; NAME="$(basename "$SRC")"; OUTDIR="$(dirname "$SRC")"
else
  NAME="$(echo "$MODEL" | tr '/' '_')"; SRC="$TOOLS/hf/$NAME"; OUTDIR="$HERE/out"
  python -c "from huggingface_hub import snapshot_download as d; d('$MODEL', local_dir='$SRC')"
fi
mkdir -p "$OUTDIR"

# The converter needs added_tokens.json; create it from the tokenizer if missing.
python - "$SRC" <<'PY'
import json, sys, pathlib
from transformers import WhisperTokenizer
d = pathlib.Path(sys.argv[1])
if not (d / "added_tokens.json").exists():
    tok = WhisperTokenizer.from_pretrained(d)
    (d / "added_tokens.json").write_text(json.dumps(tok.get_added_vocab(), ensure_ascii=False))
    print("wrote added_tokens.json")
PY

TMP="$(mktemp -d)"
python "$TOOLS/whisper.cpp/models/convert-h5-to-ggml.py" "$SRC" "$TOOLS/openai-whisper" "$TMP"

QBIN="$TOOLS/whisper.cpp/build/bin/whisper-quantize"
if [ ! -x "$QBIN" ]; then
  cmake -S "$TOOLS/whisper.cpp" -B "$TOOLS/whisper.cpp/build" -DCMAKE_BUILD_TYPE=Release >/dev/null
  cmake --build "$TOOLS/whisper.cpp/build" -j --target whisper-quantize whisper-cli
fi
OUT="$OUTDIR/$NAME-$QUANT.bin"
"$QBIN" "$TMP/ggml-model.bin" "$OUT" "$QUANT"
rm -rf "$TMP"
echo
echo "✅ $OUT ($(du -h "$OUT" | cut -f1))"
echo "Optional desktop test: $TOOLS/whisper.cpp/build/bin/whisper-cli -m $OUT -l th -f some.wav"
