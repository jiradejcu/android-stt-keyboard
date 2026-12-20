#!/usr/bin/env python3
"""Fine-tune Whisper on your own voice (LoRA by default), then save a merged model.

    python finetune.py --data data/ds --out out/my-whisper

Runs on a free Google Colab T4 GPU in a few minutes for ~1 hour of audio.
LoRA only trains small adapter matrices, so a few hundred clips adapt the model to your voice,
accent and vocabulary without making it forget general Thai/English.
"""
import argparse
import json
import random
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import torch
from datasets import concatenate_datasets, load_from_disk
from transformers import (Seq2SeqTrainer, Seq2SeqTrainingArguments,
                          WhisperForConditionalGeneration, WhisperProcessor)

DEFAULT_BASE = "biodatlab/whisper-th-small-combined"  # Thai-tuned Whisper small ("Thonburian Whisper")


def augment(audio: np.ndarray) -> np.ndarray:
    """Light, cheap augmentation: random volume + background noise. Helps a lot with tiny datasets."""
    audio = audio * random.uniform(0.6, 1.4)
    if random.random() < 0.5:
        snr_db = random.uniform(15, 40)
        power = np.mean(audio ** 2) + 1e-9
        audio = audio + np.random.randn(len(audio)).astype(np.float32) * np.sqrt(power / 10 ** (snr_db / 10))
    return np.clip(audio, -1, 1).astype(np.float32)


@dataclass
class Collator:
    processor: WhisperProcessor
    decoder_start_token_id: int

    def __call__(self, items):
        audios = [np.asarray(x["audio"], dtype=np.float32) for x in items]
        audios = [augment(a) if x["is_train"] else a for a, x in zip(audios, items)]
        feats = self.processor.feature_extractor(audios, sampling_rate=16000, return_tensors="pt").input_features
        lab = self.processor.tokenizer.pad({"input_ids": [x["labels"] for x in items]}, return_tensors="pt")
        labels = lab["input_ids"].masked_fill(lab["attention_mask"].ne(1), -100)
        if (labels[:, 0] == self.decoder_start_token_id).all():
            labels = labels[:, 1:]  # the model adds the start token itself
        return {"input_features": feats, "labels": labels}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", default="data/ds")
    ap.add_argument("--base", default=DEFAULT_BASE, help="HF model id or local dir")
    ap.add_argument("--out", default="out/my-whisper")
    ap.add_argument("--language", default="thai")
    ap.add_argument("--epochs", type=float, default=8)
    ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--lr", type=float, default=None, help="default 1e-4 (LoRA) / 1e-5 (full)")
    ap.add_argument("--full", action="store_true", help="train all weights instead of LoRA (needs more data)")
    ap.add_argument("--lora-r", type=int, default=32)
    ap.add_argument("--accum", type=int, default=1, help="gradient accumulation steps (effective batch = batch × accum)")
    ap.add_argument("--low-memory", action="store_true",
                    help="LoRA on a GPU with little free memory: base weights in fp16 + gradient checkpointing")
    ap.add_argument("--repeat-corrected", type=int, default=2,
                    help="show clips you corrected N times per epoch: they contain the model's real mistakes")
    args = ap.parse_args()
    lr = args.lr or (1e-5 if args.full else 1e-4)

    processor = WhisperProcessor.from_pretrained(args.base, language=args.language, task="transcribe")
    low = args.low_memory and not args.full and torch.cuda.is_available()
    model = WhisperForConditionalGeneration.from_pretrained(
        args.base, torch_dtype=torch.float16 if low else torch.float32)
    model.generation_config.language = args.language
    model.generation_config.task = "transcribe"
    model.generation_config.forced_decoder_ids = None
    model.config.forced_decoder_ids = None

    ds = load_from_disk(args.data)

    def encode(batch, is_train):
        return {"labels": processor.tokenizer(batch["text"]).input_ids, "is_train": is_train}

    train = ds["train"].map(lambda b: encode(b, True))
    test = ds["test"].map(lambda b: encode(b, False))
    corrected = train.filter(lambda x: x["source"] == "corrected")
    if len(corrected) and args.repeat_corrected > 1:
        train = concatenate_datasets([train] + [corrected] * (args.repeat_corrected - 1))
    print(f"train examples (with repeats): {len(train)}, test: {len(test)}")

    if not args.full:
        from peft import LoraConfig, get_peft_model
        model = get_peft_model(model, LoraConfig(
            r=args.lora_r, lora_alpha=args.lora_r * 2, lora_dropout=0.05, bias="none",
            target_modules=["q_proj", "k_proj", "v_proj", "out_proj", "fc1", "fc2"],
        ))
        model.print_trainable_parameters()
        if low:
            # Train the (small) adapters in fp32; the frozen base stays fp16.
            for n, p in model.named_parameters():
                if p.requires_grad:
                    p.data = p.data.float()
            model.enable_input_require_grads()

    steps_per_epoch = max(1, len(train) // (args.batch * args.accum))
    targs = Seq2SeqTrainingArguments(
        output_dir=str(Path(args.out) / "checkpoints"),
        per_device_train_batch_size=args.batch,
        gradient_accumulation_steps=args.accum,
        gradient_checkpointing=low,
        gradient_checkpointing_kwargs={"use_reentrant": False} if low else None,
        per_device_eval_batch_size=args.batch,
        learning_rate=lr,
        num_train_epochs=args.epochs,
        warmup_steps=max(1, int(0.1 * steps_per_epoch * args.epochs)),
        fp16=torch.cuda.is_available(),
        eval_strategy="epoch",
        save_strategy="epoch",
        save_total_limit=2,
        load_best_model_at_end=True,
        metric_for_best_model="eval_loss",
        greater_is_better=False,
        logging_steps=max(1, steps_per_epoch // 4),
        remove_unused_columns=False,
        label_names=["labels"],
        report_to="none",
        dataloader_num_workers=2,
    )
    trainer = Seq2SeqTrainer(
        model=model, args=targs, train_dataset=train, eval_dataset=test,
        data_collator=Collator(processor, model.config.decoder_start_token_id),
    )
    trainer.train()

    if not args.full:
        model = trainer.model.merge_and_unload()  # plain Whisper again -> convertible to ggml
        if low:
            model = model.half()
    out = Path(args.out)
    model.save_pretrained(out, safe_serialization=True)
    processor.save_pretrained(out)
    # whisper.cpp's converter expects added_tokens.json, which newer transformers may not write
    if not (out / "added_tokens.json").exists():
        (out / "added_tokens.json").write_text(
            json.dumps(processor.tokenizer.get_added_vocab(), ensure_ascii=False), encoding="utf-8")
    print(f"\nSaved fine-tuned model to {out}\nNext: python evaluate.py --data {args.data} "
          f"--models {args.base} {out}\nThen: ./export_ggml.sh {out}")


if __name__ == "__main__":
    main()
