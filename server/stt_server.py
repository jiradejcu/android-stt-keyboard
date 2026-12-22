#!/usr/bin/env python3
"""
Mumhy STT server: Whisper on a GPU, for the Mumhy Voice Keyboard app.

The phone sends the audio recorded so far and gets text back:
  - mode=draft  while you talk (fast: greedy decoding), shown as live text
  - mode=final  when you stop (beam search), the text that is typed

Thai and English only: the language is picked by comparing just those two, and each has its own
model (a Thai fine-tuned Whisper for Thai, stock Whisper for English).

API (all requests need  Authorization: Bearer <token>):
  GET  /health                        -> {"ok": true, "models": {...}}
  POST /v1/transcribe?mode=draft|final&language=auto|th|en&prompt=<text>
       body: raw PCM, 16 kHz mono signed 16-bit little-endian
       -> {"text", "language", "p_th", "p_en", "audio_sec", "took_sec"}
       Drafts also take &session=<id>&offset=<samples>: the body is only the audio after
       <offset>, and the server keeps the earlier part (for 2 minutes). 409 if the server doesn't
       have exactly <offset> samples for that session: send everything again from offset 0.

  Training data (only with --data-dir; the app's "Send training data to my server" button):
  GET    /v1/clips                    -> {"clips": {"<id>": "<sha1 of text\nsource>"}}
  PUT    /v1/clips/<id>.wav           body: the clip's WAV (16 kHz mono 16-bit, up to 60 s)
  PUT    /v1/clips/<id>.json          body: the clip's metadata (id, audio, text, source, ...)
  DELETE /v1/clips/<id>               (deleted on the phone)
  Saved as <data-dir>/clips/<id>.wav + .json, the layout training/train_on_server.sh reads.

  Retraining (only with --train-script; the app's "Train on server" button):
  POST   /v1/train                    start training/train_on_server.sh (409 if it's running)
  GET    /v1/train                    -> {"state": none|running|done|failed, "run", "stage",
                                          "verdict", "new_cer", "old_cer", "test_clips",
                                          "deployed", "error"} for the newest run

Listens on 127.0.0.1 only; a Cloudflare tunnel publishes it. Audio and text are never written to
disk, unless you pass --debug-dir: then every request is logged there (language scores, prompt,
text, per-segment scores) to requests.jsonl, and the audio of each final pass is saved as a .wav,
so problems can be replayed. Keeps the newest --debug-keep audio files. Delete the folder to wipe it.
"""
import argparse
import hashlib
import hmac
import re
import subprocess
import json
import logging
import os
import sys
import threading
import time
import uuid
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import numpy as np
from faster_whisper import WhisperModel
from faster_whisper.vad import VadOptions, get_speech_timestamps

log = logging.getLogger("mumhy-stt")

MAX_SECONDS = 60
SAMPLE_RATE = 16000
SESSION_TTL = 120
# Below this p(Thai) + p(English), audio is noise or silence (real speech scores 0.6-1.0). Whisper
# "transcribes" such audio anyway, typically by copying the prompt, so it is not decoded at all.
NOT_SPEECH = 0.35
MIN_PIECE_S = 1.0  # shorter pieces can't be told apart as Thai or English


def trim_silence(audio: np.ndarray, threshold: float = 500 / 32768, pad_frames: int = 10) -> np.ndarray:
    """Same energy gate as the phone (AudioUtil.trimSilence): silence makes Whisper hallucinate."""
    frame = 480
    n = len(audio) // frame
    if n == 0:
        return audio[:0]
    loud = np.abs(audio[: n * frame]).reshape(n, frame).mean(axis=1) > threshold
    idx = np.flatnonzero(loud)
    if len(idx) == 0:
        return audio[:0]
    first, last = max(0, idx[0] - pad_frames), min(n - 1, idx[-1] + pad_frames)
    return audio[first * frame:(last + 1) * frame]


class Sessions:
    """Audio received so far for each recording in progress (drafts upload only the new part)."""

    def __init__(self):
        self.data: dict[str, tuple[bytearray, float]] = {}
        self.lock = threading.Lock()

    def append(self, sid: str, offset: int, chunk: bytes) -> bytes | None:
        with self.lock:
            now = time.time()
            for k in [k for k, (_, t) in self.data.items() if now - t > SESSION_TTL]:
                del self.data[k]
            buf = self.data.get(sid, (bytearray(), now))[0]
            if offset == 0:
                buf = bytearray()
            elif offset * 2 != len(buf):
                return None
            buf += chunk
            if len(buf) > MAX_SECONDS * SAMPLE_RATE * 2:
                return None
            self.data[sid] = (buf, now)
            return bytes(buf)

    def drop(self, sid: str):
        with self.lock:
            self.data.pop(sid, None)


def is_thai(c: str) -> bool:
    return "\u0e00" <= c <= "\u0e7f"


def prompt_for(prompt: str, language: str) -> str | None:
    """The part of the prompt (your vocabulary and recent typing) written in the language being
    decoded. Whisper copies the prompt's language, the end of it most: an English prompt makes the
    Thai model write English (it translates, or repeats the prompt), and Thai at the end of the
    prompt makes the English model write Thai.
      - English: drop every word with Thai letters in it.
      - Thai: use the prompt only if it is mostly Thai."""
    if language == "en":
        kept = " ".join(w for w in prompt.split() if not any(is_thai(c) for c in w))
        return kept if any(c.isalpha() for c in kept) else None
    letters = [c for c in prompt if c.isalpha()]
    if not letters:
        return None
    return prompt if sum(1 for c in letters if is_thai(c)) / len(letters) >= 0.5 else None


CLIP_ID = re.compile(r"^[0-9]{8}-[0-9]{6}-[0-9a-f]{6}$")
MAX_WAV = 44 + MAX_SECONDS * SAMPLE_RATE * 2
MAX_META = 64 * 1024


def clip_hash(meta: dict) -> str:
    """What the phone compares to see if a clip's label changed (same formula in SttServer.kt)."""
    return hashlib.sha1(f"{meta.get('text', '')}\n{meta.get('source', '')}".encode()).hexdigest()


class Trainer:
    """Runs the retraining script as its own systemd user unit: a deploy restarts this server,
    which would kill a child process. Reports on the newest run from its log.txt."""

    UNIT = "mumhy-stt-train"
    VERDICT = re.compile(r"== (better|not-better) new ([0-9.]+)% vs best old ([0-9.]+)% on (\d+) clips")

    def __init__(self, script: str, root: str):
        self.script = os.path.abspath(script)
        self.root = os.path.abspath(root)  # holds data/, models/, train/
        self.lock = threading.Lock()

    def running(self) -> bool:
        return subprocess.run(["systemctl", "--user", "is-active", "--quiet", self.UNIT]).returncode == 0

    def start(self) -> "str | None":
        """None when started, else why not."""
        with self.lock:
            if self.running():
                return "already running"
            r = subprocess.run(
                ["systemd-run", "--user", "--quiet", "--collect", "--unit", self.UNIT,
                 f"--setenv=MUMHY_STT_ROOT={self.root}",
                 "--setenv=MIN_MINUTES=0",       # the comparison decides; no minimum
                 "--setenv=DISCARD_WORSE=1",     # don't keep 3 GB models that lost
                 "--setenv=HF_HUB_OFFLINE=1",
                 self.script],
                capture_output=True, text=True, timeout=30)
            if r.returncode:
                return (r.stderr.strip() or "couldn't start")[:200]
            log.info("training started")
            return None

    def status(self) -> dict:
        train = os.path.join(self.root, "train")
        runs = sorted(d for d in os.listdir(train) if re.fullmatch(r"\d{8}-\d{4}", d)) if os.path.isdir(train) else []
        running = self.running()
        if not runs:
            return {"state": "running" if running else "none"}
        run = runs[-1]
        try:
            lines = [l.rstrip() for l in open(os.path.join(train, run, "log.txt"), encoding="utf-8", errors="replace")]
        except OSError:
            lines = []
        text = "\n".join(lines)
        out = {"run": run, "deployed": "== Deployed" in text}
        m = self.VERDICT.search(text)
        if m:
            out.update(verdict=m.group(1), new_cer=float(m.group(2)), old_cer=float(m.group(3)),
                       test_clips=int(m.group(4)))
        if running:
            stage = ("deploying" if m else "comparing" if "Saved fine-tuned" in text
                     else "training" if "train examples" in text else "preparing")
            out.update(state="running", stage=stage)
        elif m:
            out["state"] = "done"
        else:
            last = [l for l in lines if l.strip() and not l.startswith(" ")]
            out.update(state="failed", error=(last[-1] if last else "no log")[:200])
        return out


class ClipStore:
    """Your training clips, sent from the phone. One folder, one .wav + .json per clip."""

    def __init__(self, folder: str):
        self.dir = os.path.join(folder, "clips")
        os.makedirs(self.dir, mode=0o700, exist_ok=True)
        os.chmod(folder, 0o700)
        self.lock = threading.Lock()

    def list(self) -> dict:
        out = {}
        for name in os.listdir(self.dir):
            if name.endswith(".json") and os.path.exists(os.path.join(self.dir, name[:-5] + ".wav")):
                try:
                    with open(os.path.join(self.dir, name), encoding="utf-8") as f:
                        out[name[:-5]] = clip_hash(json.load(f))
                except (OSError, ValueError):
                    pass
        return out

    def put(self, cid: str, ext: str, body: bytes) -> str | None:
        """Saves one file; returns an error message, or None."""
        if ext == "wav":
            if len(body) > MAX_WAV or body[:4] != b"RIFF" or body[8:12] != b"WAVE":
                return "not a WAV, or longer than 60 s"
        else:
            if len(body) > MAX_META:
                return "metadata too big"
            try:
                meta = json.loads(body)
            except ValueError:
                return "metadata is not JSON"
            if not isinstance(meta, dict) or meta.get("id") != cid or not isinstance(meta.get("text"), str):
                return "metadata must have this id and a text"
            meta["audio"] = f"clips/{cid}.wav"  # never trust a path from outside
            body = json.dumps(meta, ensure_ascii=False).encode()
        path = os.path.join(self.dir, f"{cid}.{ext}")
        with self.lock:
            tmp = path + ".tmp"
            with open(tmp, "wb") as f:
                f.write(body)
            os.replace(tmp, path)
        return None

    def delete(self, cid: str):
        with self.lock:
            for ext in ("wav", "json"):
                try:
                    os.remove(os.path.join(self.dir, f"{cid}.{ext}"))
                except FileNotFoundError:
                    pass


def _plain(text: str) -> str:
    return "".join(c for c in text.lower() if c.isalnum())


def copies_prompt(segment, prompt: str | None) -> bool:
    """A segment the model wasn't sure of that is just a piece of the prompt: Whisper's habit of
    repeating its prompt when it hears little or nothing ("I'm gonna use it")."""
    if not prompt or segment.avg_logprob > -0.4:
        return False
    t = _plain(segment.text)
    return len(t) >= 3 and t in _plain(prompt)


class DebugLog:
    """Writes every request to <dir>/requests.jsonl, and each final pass's audio to <dir>/audio/."""

    def __init__(self, folder: str, keep: int):
        self.dir = folder
        self.audio_dir = os.path.join(folder, "audio")
        os.makedirs(self.audio_dir, mode=0o700, exist_ok=True)
        os.chmod(folder, 0o700)
        self.keep = keep
        self.lock = threading.Lock()

    def write(self, entry: dict, audio: np.ndarray | None):
        with self.lock:
            if audio is not None:
                name = time.strftime("%Y%m%d-%H%M%S-") + uuid.uuid4().hex[:6] + ".wav"
                with wave.open(os.path.join(self.audio_dir, name), "wb") as w:
                    w.setnchannels(1)
                    w.setsampwidth(2)
                    w.setframerate(SAMPLE_RATE)
                    w.writeframes((np.clip(audio, -1, 1) * 32767).astype("<i2").tobytes())
                entry["audio_file"] = "audio/" + name
                files = sorted(os.listdir(self.audio_dir))
                for old in files[:-self.keep]:
                    os.remove(os.path.join(self.audio_dir, old))
            with open(os.path.join(self.dir, "requests.jsonl"), "a", encoding="utf-8") as f:
                f.write(json.dumps(entry, ensure_ascii=False) + "\n")


class Engine:
    """The loaded models. One GPU job at a time (a lock), so drafts never slow a final pass by more
    than the one draft already running."""

    def __init__(self, thai_model: str, english_model: str, device: str, compute_type: str):
        log.info("loading Thai model %s", thai_model)
        self.thai = WhisperModel(thai_model, device=device, compute_type=compute_type)
        if english_model == thai_model:
            self.english = self.thai
        else:
            log.info("loading English model %s", english_model)
            self.english = WhisperModel(english_model, device=device, compute_type=compute_type)
        self.names = {"th": thai_model, "en": english_model}
        self.lock = threading.Lock()
        self.debug = False

    def detect(self, audio: np.ndarray) -> tuple[float, float]:
        """p(Thai), p(English) out of all languages. Uses the stock model: fine-tuned Thai models
        lose most of their language detection."""
        _, _, probs = self.english.detect_language(audio)
        d = dict(probs)
        return float(d.get("th", 0.0)), float(d.get("en", 0.0))

    def _decode(self, audio: np.ndarray, language: str, draft: bool, prompt: str) -> list:
        model = self.thai if language == "th" else self.english
        segments, _ = model.transcribe(
            audio,
            language=language,
            task="transcribe",
            beam_size=1 if draft else 5,
            best_of=1,
            temperature=0.0 if draft else [0.0, 0.2, 0.4],
            initial_prompt=prompt_for(prompt, language),
            condition_on_previous_text=False,
            without_timestamps=True,
            vad_filter=False,  # the phone already trims silence
        )
        used = prompt_for(prompt, language)
        return [s for s in segments if not copies_prompt(s, used)]

    def _pieces(self, audio: np.ndarray) -> list[dict]:
        """Split at pauses and score each piece Thai vs English, so a recording that starts in Thai
        and goes on in English is decoded part by part with the right model. Short pieces (under
        MIN_PIECE_S) can't be scored reliably: they join the piece before (or after)."""
        spans = get_speech_timestamps(audio, VadOptions(min_silence_duration_ms=300, speech_pad_ms=200))
        if not spans:
            return []
        # Spans close together (under 0.5 s apart) are one piece.
        merged: list[list[int]] = []
        for sp in spans:
            if merged and sp["start"] - merged[-1][1] < SAMPLE_RATE // 2:
                merged[-1][1] = sp["end"]
            else:
                merged.append([sp["start"], sp["end"]])
        pieces = [{"start": a, "end": b, "p_th": None, "p_en": None, "language": None} for a, b in merged]
        for pc in pieces:
            if pc["end"] - pc["start"] >= MIN_PIECE_S * SAMPLE_RATE:
                th, en = self.detect(audio[pc["start"]:pc["end"]])
                pc.update(p_th=th, p_en=en,
                          language="skip" if th + en < NOT_SPEECH else "en" if en > th else "th")
        # Pieces too short to score take the language of the nearest scored piece.
        scored = [pc for pc in pieces if pc["language"]]
        if not scored:
            return []
        for pc in pieces:
            if not pc["language"]:
                pc["language"] = min(scored, key=lambda q: abs(q["start"] - pc["start"]))["language"]
        # Cover the whole recording: each piece runs to where the next one starts.
        pieces[0]["start"] = 0
        for prev, nxt in zip(pieces, pieces[1:]):
            prev["end"] = nxt["start"]
        pieces[-1]["end"] = len(audio)
        # Join neighbours in the same language: fewer, longer decodes are more accurate.
        groups: list[dict] = []
        for pc in pieces:
            if groups and groups[-1]["language"] == pc["language"]:
                groups[-1]["end"] = pc["end"]
                groups[-1]["parts"].append(pc)
            else:
                groups.append({"start": pc["start"], "end": pc["end"], "language": pc["language"], "parts": [pc]})
        return groups

    def transcribe(self, audio: np.ndarray, mode: str, language: str, prompt: str) -> dict:
        draft = mode == "draft"
        with self.lock:
            p_th = p_en = None
            groups = None
            if language not in ("th", "en"):
                p_th, p_en = self.detect(audio)
                # Thai wins ties: Thai with English words mixed in must be decoded as Thai.
                language = "en" if p_en > p_th else "th"
                if p_th + p_en < NOT_SPEECH:  # noise or silence: nothing to type
                    return {"text": "", "language": language, "p_th": p_th, "p_en": p_en,
                            "_debug": {"skipped": "not speech"} if self.debug else None}
                if len(audio) > 2 * MIN_PIECE_S * SAMPLE_RATE:
                    groups = self._pieces(audio)
                    if not {"th", "en"} <= {g["language"] for g in groups}:
                        # One language throughout: decode the whole thing at once, in the language
                        # the whole recording scored (more reliable than any one piece's score).
                        groups = None
            if groups:
                segments, texts = [], []
                for g in groups:
                    if g["language"] == "skip":
                        texts.append("")
                        continue
                    seg = self._decode(audio[g["start"]:g["end"]], g["language"], draft, prompt)
                    segments += seg
                    texts.append("".join(x.text for x in seg).strip())
                text = " ".join(t for t in texts if t)
                # Report the language most of the audio was in.
                dur = {"th": 0, "en": 0, "skip": 0}
                for g in groups:
                    dur[g["language"]] += g["end"] - g["start"]
                dur.pop("skip")
                language = max(dur, key=dur.get)
            else:
                segments = self._decode(audio, language, draft, prompt)
                text = "".join(s.text for s in segments).strip()
            debug = None
            if self.debug:
                debug = {"prompt_used": prompt_for(prompt, language),
                         "segments": [{"start": round(s.start, 2), "end": round(s.end, 2), "text": s.text,
                                       "avg_logprob": round(s.avg_logprob, 3),
                                       "no_speech_prob": round(s.no_speech_prob, 3),
                                       "compression_ratio": round(s.compression_ratio, 2),
                                       "temperature": s.temperature} for s in segments]}
                if groups:
                    debug["pieces"] = [{"from": round(g["start"] / SAMPLE_RATE, 2), "to": round(g["end"] / SAMPLE_RATE, 2),
                                        "language": g["language"],
                                        "scores": [None if p["p_th"] is None else (round(p["p_th"], 3), round(p["p_en"], 3)) for p in g["parts"]],
                                        "text": t} for g, t in zip(groups, texts)]
                if not draft:
                    # Language scores for each 5 s piece, to see where Thai and English get confused.
                    win = []
                    for i in range(0, len(audio), 5 * SAMPLE_RATE):
                        piece = audio[i:i + 5 * SAMPLE_RATE]
                        if len(piece) < SAMPLE_RATE:
                            break
                        th, en = self.detect(piece)
                        win.append({"at": i // SAMPLE_RATE, "p_th": round(th, 3), "p_en": round(en, 3)})
                    debug["windows"] = win
        return {"text": text, "language": language, "p_th": p_th, "p_en": p_en, "_debug": debug}


def make_handler(engine: Engine, token: str, debug_log: "DebugLog | None" = None,
                 clips: "ClipStore | None" = None, trainer: "Trainer | None" = None):
    sessions = Sessions()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):  # no request lines (they carry the prompt)
            pass

        def _send(self, code: int, obj: dict):
            if self.path.startswith(("/v1/clips", "/v1/train")):  # training: method, path, result only
                log.info("%s %s -> %d", self.command, urlparse(self.path).path, code)
            body = json.dumps(obj, ensure_ascii=False).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _authorized(self) -> bool:
            got = self.headers.get("Authorization", "")
            return hmac.compare_digest(got.encode(), f"Bearer {token}".encode())

        def do_GET(self):
            path = urlparse(self.path).path
            if path not in ("/health", "/v1/clips", "/v1/train"):
                return self._send(404, {"error": "not found"})
            if not self._authorized():
                return self._send(401, {"error": "unauthorized"})
            if path == "/v1/train":
                if not trainer:
                    return self._send(404, {"error": "this server can't train (no --train-script)"})
                return self._send(200, trainer.status())
            if path == "/v1/clips":
                if not clips:
                    return self._send(404, {"error": "this server doesn't keep training data (no --data-dir)"})
                return self._send(200, {"clips": clips.list()})
            self._send(200, {"ok": True, "models": engine.names, "training_data": clips is not None})

        def _clip_target(self):
            """(id, ext) from /v1/clips/<id>.<ext>, after auth; sends the error and returns None."""
            m = re.fullmatch(r"/v1/clips/([^/]+?)(?:\.(wav|json))?", urlparse(self.path).path)
            if not m:
                self._send(404, {"error": "not found"})
                return None
            if not self._authorized():
                self._send(401, {"error": "unauthorized"})
                return None
            if not clips:
                self._send(404, {"error": "this server doesn't keep training data (no --data-dir)"})
                return None
            if not CLIP_ID.match(m.group(1)):
                self._send(400, {"error": "bad clip id"})
                return None
            return m.group(1), m.group(2)

        def do_PUT(self):
            t = self._clip_target()
            if not t:
                return
            cid, ext = t
            if not ext:
                return self._send(400, {"error": "PUT <id>.wav or <id>.json"})
            try:
                n = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                n = -1
            if n <= 0 or n > MAX_WAV:
                return self._send(400, {"error": "bad length"})
            err = clips.put(cid, ext, self.rfile.read(n))
            if err:
                return self._send(400, {"error": err})
            self._send(200, {"ok": True})

        def do_DELETE(self):
            t = self._clip_target()
            if not t:
                return
            clips.delete(t[0])
            self._send(200, {"ok": True})

        def do_POST(self):
            url = urlparse(self.path)
            if url.path not in ("/v1/transcribe", "/v1/train"):
                return self._send(404, {"error": "not found"})
            if not self._authorized():
                return self._send(401, {"error": "unauthorized"})
            if url.path == "/v1/train":
                if not trainer:
                    return self._send(404, {"error": "this server can't train (no --train-script)"})
                why = trainer.start()
                return self._send(409 if why == "already running" else 500 if why else 200,
                                  {"error": why} if why else {"ok": True})
            q = {k: v[0] for k, v in parse_qs(url.query).items()}
            mode = q.get("mode", "final")
            language = q.get("language", "auto")
            prompt = q.get("prompt", "")[:400]
            try:
                n = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                n = 0
            if n < 0 or n > MAX_SECONDS * SAMPLE_RATE * 2 or n % 2:
                return self._send(400, {"error": "body must be 16 kHz mono PCM16, up to 60 s"})
            if n == 0 and mode != "draft":
                return self._send(400, {"error": "no audio"})
            raw = self.rfile.read(n)
            sid = q.get("session", "")[:64]
            if mode == "draft" and sid:
                try:
                    offset = int(q.get("offset", "0"))
                except ValueError:
                    offset = 0
                raw = sessions.append(sid, offset, raw)
                if raw is None:
                    return self._send(409, {"error": "send the session again from offset 0"})
            elif sid:
                sessions.drop(sid)
            audio = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
            if mode == "draft":
                audio = trim_silence(audio)
                if len(audio) < SAMPLE_RATE // 2:
                    return self._send(200, {"text": "", "language": language, "p_th": None, "p_en": None,
                                            "audio_sec": 0, "took_sec": 0})
            t0 = time.time()
            try:
                out = engine.transcribe(audio, mode, language, prompt)
            except Exception as e:  # keep serving
                log.exception("transcribe failed")
                return self._send(500, {"error": str(e)})
            out["audio_sec"] = round(len(audio) / SAMPLE_RATE, 2)
            out["took_sec"] = round(time.time() - t0, 3)
            log.info("%s %s %.1fs audio -> %.2fs", mode, out["language"], out["audio_sec"], out["took_sec"])
            details = out.pop("_debug", None)
            if debug_log:
                try:
                    debug_log.write({"time": time.strftime("%Y-%m-%d %H:%M:%S"), "mode": mode, "session": sid,
                                     "asked_language": language, **out, "prompt": prompt, **(details or {})},
                                    audio if mode != "draft" else None)
                except Exception:
                    log.exception("debug log failed")
            self._send(200, out)

    return Handler


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8791)
    ap.add_argument("--thai-model", required=True, help="CTranslate2 model dir or faster-whisper name")
    ap.add_argument("--english-model", default="large-v3-turbo")
    ap.add_argument("--device", default="cuda")
    ap.add_argument("--compute-type", default="float16")
    ap.add_argument("--token-file", required=True, help="file holding the shared secret")
    ap.add_argument("--data-dir", help="accept training clips from the phone and keep them here")
    ap.add_argument("--debug-dir", help="log every request (text, language scores) and final audio here")
    ap.add_argument("--train-script", help="let the app start this retraining script (needs --data-dir)")
    ap.add_argument("--debug-keep", type=int, default=300, help="newest audio files to keep")
    args = ap.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stdout)

    token = open(args.token_file).read().strip()
    if len(token) < 24:
        sys.exit("token file must hold a secret of at least 24 characters")
    if os.stat(args.token_file).st_mode & 0o077:
        sys.exit(f"{args.token_file} must not be readable by others (chmod 600)")

    engine = Engine(args.thai_model, args.english_model, args.device, args.compute_type)
    # Warm up, so the first real request isn't slow.
    engine.transcribe(np.zeros(SAMPLE_RATE, dtype=np.float32), "draft", "th", "")
    debug_log = None
    if args.debug_dir:
        debug_log = DebugLog(args.debug_dir, args.debug_keep)
        engine.debug = True
        log.info("debug log ON: %s", args.debug_dir)
    clips = ClipStore(args.data_dir) if args.data_dir else None
    if clips:
        log.info("training data: %s", args.data_dir)
    trainer = None
    if args.train_script and args.data_dir:
        trainer = Trainer(args.train_script, os.path.dirname(os.path.abspath(args.data_dir)))
        log.info("retraining: %s", args.train_script)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(engine, token, debug_log, clips, trainer))
    log.info("listening on http://%s:%d", args.host, args.port)
    server.serve_forever()


if __name__ == "__main__":
    main()
