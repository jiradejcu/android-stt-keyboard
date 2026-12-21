#!/usr/bin/env python3
"""Compare models on your held-out clips (character error rate — the right metric for Thai).

    python evaluate.py --data data/ds --models biodatlab/whisper-th-small-combined out/my-whisper
"""
import argparse
import json

import jiwer
import torch
from datasets import load_from_disk
from transformers import WhisperForConditionalGeneration, WhisperProcessor


def norm(s: str) -> str:
    return " ".join(s.lower().split())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", default="data/ds")
    ap.add_argument("--models", nargs="+", required=True)
    ap.add_argument("--language", default="thai")
    ap.add_argument("--json", help="also append each model's score to this file (one JSON per line)")
    ap.add_argument("--show", type=int, default=5, help="print this many example transcripts")
    args = ap.parse_args()

    test = load_from_disk(args.data)["test"]
    refs = [norm(t) for t in test["text"]]
    device = "cuda" if torch.cuda.is_available() else "cpu"

    for name in args.models:
        proc = WhisperProcessor.from_pretrained(name)
        model = WhisperForConditionalGeneration.from_pretrained(
            name, torch_dtype=torch.float16 if device == "cuda" else torch.float32).to(device).eval()
        hyps = []
        model.generation_config.forced_decoder_ids = None
        for i in range(0, len(test), 8):
            batch = test[i:i + 8]
            feats = proc.feature_extractor([list(a) for a in batch["audio"]], sampling_rate=16000,
                                           return_tensors="pt").input_features.to(device, model.dtype)
            with torch.no_grad():
                ids = model.generate(feats, language=args.language, task="transcribe", max_new_tokens=220)
            hyps += [norm(t) for t in proc.batch_decode(ids, skip_special_tokens=True)]
        cer = jiwer.cer(refs, hyps)
        exact = sum(r == h for r, h in zip(refs, hyps)) / len(refs)
        if args.json:
            with open(args.json, "a", encoding="utf-8") as f:
                f.write(json.dumps({"model": name, "cer": cer, "exact": exact, "clips": len(refs)}) + "\n")
        print(f"\n=== {name}\nCER {cer * 100:.1f}%   exact-match {exact * 100:.0f}%   ({len(refs)} clips)")
        for r, h in list(zip(refs, hyps))[: args.show]:
            if r != h:
                print(f"  ref: {r}\n  got: {h}")
        del model  # free the GPU before the next model: a shared GPU may not hold two
        if device == "cuda":
            torch.cuda.empty_cache()


if __name__ == "__main__":
    main()
