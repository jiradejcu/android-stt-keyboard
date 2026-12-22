#!/usr/bin/env bash
# Retrain the STT server's Thai model on your own clips, check it, and switch the server to it only
# if it makes fewer mistakes than the model it would replace.
#
#   training/train_on_server.sh              # train, compare, deploy if better
#   training/train_on_server.sh --no-deploy  # train and compare only
#
# The clips come from the app ("Send training data to my server"): <root>/data/clips/<id>.wav+json.
# Only clips written mostly in Thai are used (English clips would teach the Thai model to write
# English). The English model is never changed.
#
# Settings (environment variables):
#   MUMHY_STT_ROOT  where the server lives         (default ~/mumhy-stt)
#   BASE            model to start from            (default biodatlab/whisper-th-large-v3-combined)
#   EPOCHS          passes over your clips         (default 5)
#   MIN_MINUTES     refuse to train on less audio  (default 10)
#   DISCARD_WORSE=1 delete the new model when it isn't better (the app's button sets this)
#
# Layout it uses under <root>:
#   train-venv/            training Python (torch with CUDA, transformers<5, peft, ...)
#   venv/                  the server's Python, used for converting to CTranslate2
#   train/<stamp>/         this run: dataset, checkpoints, scores.jsonl, log
#   models/thai-current    symlink the server loads; models/thai-current-hf: same model, HF format
#   models/thai-mine-<stamp>-ct2 / -hf   each deployed model (old ones are kept for rollback)
set -euo pipefail

DEPLOY=1
[ "${1:-}" = "--no-deploy" ] && DEPLOY=0

ROOT="${MUMHY_STT_ROOT:-$HOME/mumhy-stt}"
BASE="${BASE:-biodatlab/whisper-th-large-v3-combined}"
EPOCHS="${EPOCHS:-5}"
MIN_MINUTES="${MIN_MINUTES:-10}"
HERE="$(cd "$(dirname "$0")" && pwd)"
STAMP="$(date +%Y%m%d-%H%M)"
WORK="$ROOT/train/$STAMP"
MODELS="$ROOT/models"
PY="$ROOT/train-venv/bin/python"

export HF_HOME="$ROOT/hf" HF_HUB_DISABLE_XET=1
mkdir -p "$WORK/export"
exec > >(tee -a "$WORK/log.txt") 2>&1
echo "== $(date)  run $STAMP  base $BASE"

[ -d "$ROOT/data/clips" ] || { echo "No clips yet: use 'Send training data to my server' in the app."; exit 1; }

# 1. Manifest of the clips the phone sent.
ln -sfn "$ROOT/data/clips" "$WORK/export/clips"
"$PY" -I - "$ROOT/data/clips" "$WORK/export/manifest.jsonl" <<'PY'
import json, os, sys
src, out = sys.argv[1], sys.argv[2]
n = 0
with open(out, "w", encoding="utf-8") as f:
    for name in sorted(os.listdir(src)):
        if name.endswith(".json") and os.path.exists(os.path.join(src, name[:-5] + ".wav")):
            meta = json.load(open(os.path.join(src, name), encoding="utf-8"))
            meta["audio"] = "clips/" + name[:-5] + ".wav"
            f.write(json.dumps(meta, ensure_ascii=False) + "\n")
            n += 1
print(f"{n} clips on the server")
PY

# 2. Dataset (Thai clips only), and enough of it?
"$PY" -I "$HERE/prepare_dataset.py" "$WORK/export" --out "$WORK/ds" --thai-only --no-accepted
"$PY" -I - "$WORK/ds" "$MIN_MINUTES" <<'PY'
import sys
from datasets import load_from_disk
ds = load_from_disk(sys.argv[1])
mins = sum(len(a) for a in ds["train"]["audio"]) / 16000 / 60
if mins < float(sys.argv[2]):
    sys.exit(f"Only {mins:.1f} min of Thai training audio; need {sys.argv[2]} (set MIN_MINUTES to override). "
             "Record more in the Recording studio, or keep dictating and correcting.")
PY

# 3. Free GPU memory: the GPU is shared, so say so up front instead of failing halfway.
FREE=$(nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits | head -1)
echo "GPU memory free: ${FREE} MiB"
[ "$FREE" -ge 6500 ] || { echo "Not enough free GPU memory (need ~6.5 GB). Try again later."; exit 1; }

# 4. Train (LoRA, fp16 base + gradient checkpointing: fits in ~6 GB).
"$PY" -I "$HERE/finetune.py" --data "$WORK/ds" --base "$BASE" --out "$WORK/model" \
  --low-memory --batch 4 --accum 4 --epochs "$EPOCHS"
rm -rf "$WORK/model/checkpoints"

# 5. Compare on held-out clips: the start model, the model in use now, and the new one.
CANDIDATES=("$BASE")
CURRENT_HF="$(readlink -f "$MODELS/thai-current-hf" 2>/dev/null || true)"
[ -n "$CURRENT_HF" ] && [ -d "$CURRENT_HF" ] && CANDIDATES+=("$CURRENT_HF")
"$PY" -I "$HERE/evaluate.py" --data "$WORK/ds" --models "${CANDIDATES[@]}" "$WORK/model" --json "$WORK/scores.jsonl"
VERDICT=$("$PY" -I - "$WORK/scores.jsonl" "$WORK/model" <<'PY'
import json, sys
rows = [json.loads(l) for l in open(sys.argv[1])]
new = [r for r in rows if r["model"] == sys.argv[2]][0]
best_old = min(r["cer"] for r in rows if r["model"] != sys.argv[2])
print("better" if new["cer"] < best_old else "not-better",
      f"new {new['cer'] * 100:.1f}% vs best old {best_old * 100:.1f}% on {new['clips']} clips")
PY
)
echo "== $VERDICT"

if [ "$DEPLOY" = 0 ] || [ "${VERDICT%% *}" != better ]; then
  if [ "${DISCARD_WORSE:-0}" = 1 ] && [ "${VERDICT%% *}" != better ]; then
    rm -rf "$WORK/model"
    echo "Not deployed. The new model was deleted."
  else
    echo "Not deployed. The new model is in $WORK/model."
  fi
  exit 0
fi

# 6. Convert for the server, switch, restart. Old models stay for rollback.
NEW_HF="$MODELS/thai-mine-$STAMP-hf"; NEW_CT2="$MODELS/thai-mine-$STAMP-ct2"
mv "$WORK/model" "$NEW_HF"
"$ROOT/venv/bin/ct2-transformers-converter" --model "$NEW_HF" --output_dir "$NEW_CT2" \
  --quantization float16 --copy_files tokenizer.json preprocessor_config.json
OLD="$(readlink "$MODELS/thai-current")"; OLD_HF="$(readlink "$MODELS/thai-current-hf" || echo "$BASE")"
ln -sfn "$(basename "$NEW_CT2")" "$MODELS/thai-current"
ln -sfn "$(basename "$NEW_HF")" "$MODELS/thai-current-hf"
systemctl --user restart mumhy-stt-server
echo "== Deployed $(basename "$NEW_CT2") (was $OLD)."
echo "To go back: ln -sfn $OLD $MODELS/thai-current && ln -sfn $OLD_HF $MODELS/thai-current-hf && systemctl --user restart mumhy-stt-server"
echo "(if the old HF model was $BASE, remove the thai-current-hf link instead)"
