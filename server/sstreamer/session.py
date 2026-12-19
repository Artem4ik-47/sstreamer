"""One streaming session: VAD -> ASR -> data channel + disk."""
from __future__ import annotations

import asyncio
import json
import logging
import math
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass

import numpy as np
import sherpa_onnx

from .asr.base import SAMPLE_RATE, Recognizer
from .config import Config
from .store import TranscriptStore

log = logging.getLogger(__name__)

VAD_WINDOW = 512  # Silero VAD frame size at 16 kHz
PREROLL = int(0.4 * SAMPLE_RATE)


def make_vad(cfg: Config) -> sherpa_onnx.VoiceActivityDetector:
    v = cfg.section("vad")
    c = sherpa_onnx.VadModelConfig()
    c.silero_vad.model = str(cfg.path(v.get("model", "models/silero_vad.onnx")))
    c.silero_vad.threshold = float(v.get("threshold", 0.5))
    c.silero_vad.min_silence_duration = float(v.get("min_silence_duration", 0.6))
    c.silero_vad.min_speech_duration = float(v.get("min_speech_duration", 0.25))
    c.silero_vad.max_speech_duration = float(v.get("max_speech_duration", 15.0))
    c.silero_vad.window_size = VAD_WINDOW
    c.sample_rate = SAMPLE_RATE
    c.num_threads = 1
    return sherpa_onnx.VoiceActivityDetector(c, buffer_size_in_seconds=60)


@dataclass
class ModelRunner:
    """A loaded model plus the single-worker executor that runs its decodes."""
    name: str
    rec: Recognizer
    executor: ThreadPoolExecutor


class Session:
    def __init__(self, session_id: str, cfg: Config, runners: list[ModelRunner],
                 store: TranscriptStore, recorder=None, name: str = ""):
        self.id = session_id
        self.name = name  # device name given by the phone
        self.started = time.time()
        self.listeners: set[asyncio.Queue] = set()  # read-only watchers (see /sessions/<id>/watch)
        self.ended = False
        self._done_sent = False
        self.runners = runners
        # live interim text comes from the first selected model that supports it
        self.partial_runner = next((r for r in runners if getattr(r.rec, "supports_partials", True)), None)
        self.store = store
        self.recorder = recorder
        self.normalize = bool(cfg.get("asr", "normalize", True))
        self._lvl_sumsq = 0.0
        self._lvl_n = 0
        self._lvl_peak = 0.0
        self._lvl_speech = 0
        self.vad = make_vad(cfg)
        self.phantoms = [p.lower() for p in cfg.get("asr", "phantom_phrases", [])]
        self.partial_interval = float(cfg.get("stream", "partial_interval", 1.0))
        if self.partial_runner is None:
            self.partial_interval = 0.0
        self.channel = None
        self._pending = np.zeros(0, dtype=np.float32)  # not yet fed to VAD
        self._utt = np.zeros(0, dtype=np.float32)  # audio of the current utterance
        self._fed = 0  # samples fed to VAD (session timeline)
        self._partial_busy = False
        self._last_partial = 0.0
        self._tasks: set[asyncio.Task] = set()
        self._seg = 0  # number of the next speech segment
        self._chains: dict[str, asyncio.Future] = {}  # keeps finals of each model in order
        self.stopped = False  # no more audio is accepted (set by close())
        self.finishing = False  # a graceful stop is under way

    # ---- output -------------------------------------------------------
    def _send(self, msg: dict) -> None:
        msg.setdefault("session", self.id)  # lets the app fetch this chunk's audio later
        if msg.get("type") == "done":
            self._done_sent = True
        ch = self.channel
        if ch is not None and ch.readyState == "open":
            ch.send(json.dumps(msg, ensure_ascii=False))
        for q in list(self.listeners):  # watchers get everything the phone gets
            try:
                q.put_nowait(msg)
            except asyncio.QueueFull:
                self.listeners.discard(q)  # too slow: drop it, it can reconnect and replay

    def _is_phantom(self, text: str) -> bool:
        t = text.lower()
        return any(p in t for p in self.phantoms)

    # ---- audio input --------------------------------------------------
    def record(self, pcm16: np.ndarray) -> None:
        if self.recorder is not None and not self.stopped:
            self.recorder.write(pcm16)

    def _log_level(self, samples: np.ndarray) -> None:
        if len(samples) == 0:
            return
        self._lvl_sumsq += float(np.dot(samples, samples))
        self._lvl_n += len(samples)
        self._lvl_peak = max(self._lvl_peak, float(np.abs(samples).max()))
        if self.vad.is_speech_detected():
            self._lvl_speech += len(samples)
        if self._lvl_n >= 10 * SAMPLE_RATE:
            db = lambda x: 20 * math.log10(max(x, 1e-9))
            rms = math.sqrt(self._lvl_sumsq / self._lvl_n)
            log.info("[%s] input level: rms %.0f dBFS, peak %.0f dBFS, vad speech %.0f%%",
                     self.id, db(rms), db(self._lvl_peak), 100 * self._lvl_speech / self._lvl_n)
            self._lvl_sumsq = 0.0
            self._lvl_n = 0
            self._lvl_peak = 0.0
            self._lvl_speech = 0

    def _prep(self, audio: np.ndarray) -> np.ndarray:
        """Boost quiet segments so the ASR sees a sensible level (gain capped at 20x)."""
        if not self.normalize or len(audio) == 0:
            return audio
        peak = float(np.abs(audio).max())
        if 0 < peak < 0.5:
            audio = audio * min(0.7 / peak, 20.0)
        return audio

    def feed(self, samples: np.ndarray) -> None:
        """samples: float32 mono 16 kHz. Called from the event loop."""
        if self.stopped:
            return
        self._log_level(samples)
        self._pending = np.concatenate([self._pending, samples])
        while len(self._pending) >= VAD_WINDOW:
            chunk, self._pending = self._pending[:VAD_WINDOW], self._pending[VAD_WINDOW:]
            self.vad.accept_waveform(chunk)
            self._fed += VAD_WINDOW
            self._utt = np.concatenate([self._utt, chunk])
            if not self.vad.is_speech_detected() and self.vad.empty():
                self._utt = self._utt[-PREROLL:]

        while not self.vad.empty():
            seg = self.vad.front
            start = seg.start / SAMPLE_RATE
            audio = np.array(seg.samples, dtype=np.float32)
            self.vad.pop()
            self._utt = np.zeros(0, dtype=np.float32)
            seg, self._seg = self._seg, self._seg + 1
            dur = len(audio) / SAMPLE_RATE
            self._send({"type": "segment", "seg": seg, "start": round(start, 2),
                        "end": round(start + dur, 2), "models": [r.name for r in self.runners]})
            for runner in self.runners:
                self._spawn(self._final(runner, seg, audio, start))

        if (self.partial_interval > 0 and self.vad.is_speech_detected()
                and not self._partial_busy and len(self._utt) > 0.5 * SAMPLE_RATE
                and time.monotonic() - self._last_partial >= self.partial_interval):
            self._partial_busy = True
            self._spawn(self._partial(self._utt.copy()))

    def _spawn(self, coro) -> None:
        t = asyncio.get_running_loop().create_task(coro)
        self._tasks.add(t)
        t.add_done_callback(self._tasks.discard)

    # ---- decoding -----------------------------------------------------
    async def _partial(self, audio: np.ndarray) -> None:
        try:
            loop = asyncio.get_running_loop()
            r = self.partial_runner
            res = await loop.run_in_executor(r.executor, r.rec.transcribe, self._prep(audio))
            if res.text and not self._is_phantom(res.text):
                self._send({"type": "partial", "model": r.name, "text": res.text})
        except Exception:
            log.exception("partial decode failed")
        finally:
            self._last_partial = time.monotonic()
            self._partial_busy = False

    async def _final(self, runner: ModelRunner, seg: int, audio: np.ndarray, start: float) -> None:
        # keep the finals of one model in order
        prev = self._chains.get(runner.name)
        fut = asyncio.get_running_loop().create_future()
        self._chains[runner.name] = fut
        dur = len(audio) / SAMPLE_RATE
        res = None
        took = 0.0
        try:
            if prev is not None:
                await prev
            loop = asyncio.get_running_loop()
            t0 = time.monotonic()
            res = await loop.run_in_executor(runner.executor, runner.rec.transcribe, self._prep(audio))
            took = time.monotonic() - t0
            log.info("[%s] %s seg %d: %.1fs audio in %.2fs (RTF %.2f): %r",
                     self.id, runner.name, seg, dur, took, took / max(dur, 1e-6), res.text)
        except Exception:
            log.exception("%s decode failed", runner.name)
        finally:
            fut.set_result(None)
        text = res.text if res is not None else ""
        if text and self._is_phantom(text):
            text = ""
        msg = {"type": "final", "model": runner.name, "seg": seg, "text": text,
               "lang": res.lang if res is not None else "",
               "start": round(start, 2), "end": round(start + dur, 2), "ts": time.time(),
               "took": round(took, 2)}  # seconds the model spent decoding this segment
        if text:
            self.store.append(msg)
        # always answer, even with empty text, so the app can clear its "transcribing…" state
        self._send(msg)

    async def close(self) -> None:
        """Flush remaining audio and wait for pending decodes."""
        if not self.stopped:
            try:
                self.vad.flush()
                self.feed(np.zeros(0, dtype=np.float32))
            except Exception:
                log.exception("flush failed")
            self.stopped = True  # later audio (the line is still open) is ignored
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)
        if self.recorder is not None:
            self.recorder.close()
            self.recorder = None

    def close_listeners(self) -> None:
        """The session is over: make sure watchers see "done" and let their streams end."""
        if not self._done_sent:
            self._send({"type": "done"})
        self.ended = True
        for q in list(self.listeners):
            try:
                q.put_nowait(None)
            except asyncio.QueueFull:
                pass  # the watcher notices `ended` on its next keep-alive

    def send_done(self) -> None:
        """Tell the app that every result of this session has been sent."""
        self._send({"type": "done"})
