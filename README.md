# Voice Keyboard — a Thai/English speech-to-text keyboard that learns *your* voice and *your* typing

An Android keyboard (IME) with a 🎤 button. Speech recognition runs **entirely on the phone**
([whisper.cpp](https://github.com/ggml-org/whisper.cpp)), and the app has **no internet permission**.
As you use it, it collects your voice and writing locally. You then fine-tune the model on that data
on a computer or Google Colab and copy the new model back to the phone.

```
 ┌──────────── phone ─────────────┐        ┌──────── PC / Colab GPU ────────┐
 │ 🎤 speak → whisper.cpp → text  │ export │ prepare_dataset.py             │
 │ you fix mistakes  ─┐           │ ─────► │ finetune.py   (LoRA)           │
 │ studio: read aloud ├► clips    │  .zip  │ evaluate.py   (CER before/after)│
 │ you type ──────────┴► corpus   │ ◄───── │ export_ggml.sh → model-q5_0.bin │
 └────────────────────────────────┘  .bin  └────────────────────────────────┘
```

## How it learns from you

| Signal | What the app does with it | When it helps |
|---|---|---|
| **Dictations you correct** | After 🎤 types text, you fix it with any keys. On your next 🎤 / ⏎ / leaving the field, the keyboard re-reads the field. Your fixed text becomes the label of that audio clip (`corrected`). | Fine-tuning. These clips are the most valuable, because they contain the model's real mistakes. |
| **Repeated fixes** | `อีเมล → email` or `cloud code → Claude Code` becomes an auto-fix rule after you make it twice. | Right away, with no retraining. |
| **Recording studio** | Read sentences aloud, giving clean labelled clips. Half the sentences come **from your own typing**, half from a Thai/English list (`app/src/main/assets/prompts.txt`). | Fine-tuning. This is the fastest way to collect data. |
| **Your typing** (keys + final dictations) | Saved to `corpus.txt`. The last ~150 characters plus your word list are passed to Whisper as its *initial prompt*, which steers spelling, English-vs-Thai script, names and punctuation toward how you write. | Right away. |
| **My words** list | Names and jargon (e.g. `Google, กรุงเทพฯ, Python`), added to the prompt. | Right away. |

Privacy: nothing is recorded or learned in password fields or in apps that request incognito input.
Every learning feature has its own switch, and **Delete all** wipes everything.

## 1. Build the app

1. Install **Android Studio** (it includes the SDK; install **NDK** and **CMake 3.22.1** from *SDK Manager → SDK Tools*).
2. *Open* this folder. Gradle sync downloads whisper.cpp v1.8.7 automatically (CMake FetchContent).
3. Plug in your phone (USB debugging on) and press ▶ Run. Only `arm64-v8a` is built, which covers practically every phone from the last ~7 years.

## 2. Get a starting model

The keyboard needs a ggml Whisper model before it can recognise anything. For Thai+English, start from the
Thai-tuned Whisper *small*:

```bash
cd training
pip install -r requirements.txt
./export_ggml.sh biodatlab/whisper-th-small-combined      # → training/out/biodatlab_whisper-th-small-combined-q5_0.bin (~190 MB)
```

(Or download a stock multilingual model such as `ggml-small-q5_1.bin` from
huggingface.co/ggerganov/whisper.cpp. It is worse at Thai, but needs no conversion.)

Copy the `.bin` to the phone (USB, Google Drive, etc.), open **Voice Keyboard → Import model file**.
Then: *Enable keyboard → Switch to Voice Keyboard → Allow microphone*, and try it in the test box.

**Model size vs speed:** `small` q5_0 takes roughly 2–5 s for a 5 s sentence on a recent phone.
`base` is ~3× faster but much weaker at Thai. `medium` is more accurate but too slow and too memory-hungry
for most phones.

## 3. Collect data

- Use the keyboard normally and **fix its mistakes in place**. Then press ⏎ or 🎤 again, so the fix is captured.
- Do a few **Recording studio** sessions (10 minutes of reading gives about 100 clips).
- Check progress in the app (*clips, minutes, by source*). Fine-tuning starts to pay off at about **30–60 minutes**
  of audio, and keeps improving with more.

## 4. Fine-tune on your voice (Google Colab works fine)

In the app, **Export training data (.zip)** and save it to Google Drive. Then in Colab (GPU runtime):

```bash
!git clone https://github.com/jiradejcu/android-stt-keyboard && cd android-stt-keyboard/training && pip install -r requirements.txt
!cd android-stt-keyboard/training && python prepare_dataset.py /content/drive/MyDrive/voicekb-data-*.zip --out data/ds
!cd android-stt-keyboard/training && python finetune.py --data data/ds --out out/my-whisper
!cd android-stt-keyboard/training && python evaluate.py --data data/ds --models biodatlab/whisper-th-small-combined out/my-whisper
!cd android-stt-keyboard/training && ./export_ggml.sh out/my-whisper
```

`evaluate.py` prints the **character error rate** (the right metric for Thai, which has no word spaces) of
the base model and of your model on held-out clips. Only import the new model if the number went down.
Then import `out/my-whisper-q5_0.bin` on the phone. Repeat every few weeks as more data accumulates. Each
time, pass **all** your exports to `prepare_dataset.py` (duplicates are removed).

Useful flags:
- `prepare_dataset.py --no-accepted`: ignore dictations you sent without editing (their labels are unverified).
- `finetune.py --repeat-corrected 3`: weight your corrections more.
- `finetune.py --full`: full fine-tune instead of LoRA (only with several hours of audio).
- `finetune.py --base openai/whisper-small`: start from stock Whisper instead.

## Project layout

```
app/src/main/cpp/            whisper.cpp JNI bridge + CMake (fetches whisper.cpp)
app/src/main/java/com/voicekb/
  ime/VoiceImeService.kt     the keyboard: mic, keys, correction capture
  ime/Layouts.kt             English QWERTY + Thai Kedmanee rows (edit to taste)
  asr/                       model loading / transcription
  audio/                     16 kHz recording, silence trimming, WAV
  data/                      clips store, typing corpus, correction rules, prompt builder, export
  ui/                        settings screen + Recording studio
training/                    dataset prep, LoRA fine-tune, evaluation, ggml export
```

Data on the phone lives in the app's private storage (`files/training/`): `clips/*.wav` + `*.json`,
`corpus.txt`, `corrections.json`.

## Known limitations / next steps

- Correction capture is a heuristic: it re-reads the text before the cursor. If you dictate, then type a lot more
  before pressing ⏎ or 🎤, the edit is too large to attribute and the clip keeps its original label.
- Auto-fix rules are plain string replacements (e.g. a `สุข → ศุกร์` rule would also hit the word สุข).
  Review or clear them under *Show learned corrections*.
- Recognition starts after you tap ■ (not streaming). Long dictations (>30 s) work, but take longer.
- The keyboard layout is basic: no long-press accents, emoji, or swipe typing.
- Ideas: on-device voice activity detection (whisper.cpp ships Silero VAD), streaming partial results,
  GPU/NNAPI acceleration, a text-only adaptation step using `corpus.txt`.
