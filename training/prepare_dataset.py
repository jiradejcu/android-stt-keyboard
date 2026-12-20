#!/usr/bin/env python3
"""Turn the zip exported from the phone into a Hugging Face dataset.

    python prepare_dataset.py voicekb-data-20261209-1200.zip --out data/ds

Several exports can be given at once; duplicates (same clip id) are dropped.
"""
import argparse
import hashlib
import json
import tempfile
import zipfile
from pathlib import Path

import numpy as np
import soundfile as sf
from datasets import Dataset, DatasetDict

TRUSTED = {"studio", "corrected"}


def mostly_thai(text: str) -> bool:
    letters = [c for c in text if c.isalpha()]
    return bool(letters) and sum(1 for c in letters if "\u0e00" <= c <= "\u0e7f") / len(letters) >= 0.5


def read_export(path: Path, workdir: Path):
    root = path
    if path.suffix == ".zip":
        root = workdir / path.stem
        with zipfile.ZipFile(path) as z:
            z.extractall(root)
    manifest = root / "manifest.jsonl"
    items = [json.loads(l) for l in manifest.read_text(encoding="utf-8").splitlines() if l.strip()]
    corpus = (root / "corpus.txt").read_text(encoding="utf-8") if (root / "corpus.txt").exists() else ""
    return root, items, corpus


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("exports", nargs="+", type=Path, help="exported .zip files (or unzipped folders)")
    ap.add_argument("--out", type=Path, default=Path("data/ds"))
    ap.add_argument("--no-accepted", action="store_true",
                    help="drop dictations you sent unchanged (unverified labels)")
    ap.add_argument("--thai-only", action="store_true",
                    help="keep only clips written mostly in Thai (for training the Thai model; English "
                         "words inside Thai sentences are fine). English clips would teach it to write English.")
    ap.add_argument("--test-fraction", type=float, default=0.1)
    ap.add_argument("--min-sec", type=float, default=0.5)
    ap.add_argument("--max-sec", type=float, default=30.0)
    args = ap.parse_args()

    rows, seen, corpus_all = [], set(), []
    with tempfile.TemporaryDirectory() as tmp:
        for exp in args.exports:
            root, items, corpus = read_export(exp, Path(tmp))
            corpus_all.append(corpus)
            for it in items:
                if it["id"] in seen:
                    continue
                seen.add(it["id"])
                src, text = it.get("source", ""), (it.get("text") or "").strip()
                if not text or (args.no_accepted and src == "accepted"):
                    continue
                if args.thai_only and not mostly_thai(text):
                    continue
                audio, sr = sf.read(root / it["audio"], dtype="float32")
                if audio.ndim > 1:
                    audio = audio.mean(axis=1)
                assert sr == 16000, f"{it['audio']}: expected 16 kHz, got {sr}"
                dur = len(audio) / sr
                if not (args.min_sec <= dur <= args.max_sec):
                    continue
                # Stable split: a clip always lands in the same split across re-runs.
                # Only trusted labels are used for testing, so the score means something.
                h = int(hashlib.sha1(it["id"].encode()).hexdigest(), 16) % 1000 / 1000
                split = "test" if (src in TRUSTED and h < args.test_fraction) else "train"
                rows.append(dict(id=it["id"], audio=audio.astype(np.float32), text=text,
                                 source=src, hypothesis=it.get("hypothesis") or "", split=split))

    if not rows:
        raise SystemExit("No usable clips found.")
    if not any(r["split"] == "test" for r in rows):  # tiny datasets: force one test clip
        for r in rows:
            if r["source"] in TRUSTED:
                r["split"] = "test"
                break

    def ds(split):
        sel = [{k: v for k, v in r.items() if k != "split"} for r in rows if r["split"] == split]
        return Dataset.from_list(sel)

    dd = DatasetDict(train=ds("train"), test=ds("test"))
    args.out.mkdir(parents=True, exist_ok=True)
    dd.save_to_disk(str(args.out))
    (args.out / "corpus.txt").write_text("\n".join(corpus_all), encoding="utf-8")

    mins = lambda d: sum(len(a) for a in d["audio"]) / 16000 / 60
    print(f"train: {len(dd['train'])} clips, {mins(dd['train']):.1f} min")
    print(f"test:  {len(dd['test'])} clips, {mins(dd['test']):.1f} min")
    by_src = {}
    for r in rows:
        by_src[r["source"]] = by_src.get(r["source"], 0) + 1
    print("by source:", by_src)
    print(f"saved to {args.out}")


if __name__ == "__main__":
    main()
