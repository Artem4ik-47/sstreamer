"""faster-whisper backend with anti-hallucination settings."""
from __future__ import annotations

import logging

import numpy as np

from ..config import Config
from .base import Result, guess_lang

log = logging.getLogger(__name__)


class WhisperRecognizer:
    def __init__(self, cfg: Config):
        from faster_whisper import WhisperModel

        w = cfg.section("asr").get("whisper", {})
        self.name = f"faster-whisper-{w.get('model', 'large-v3-turbo')}"
        threads = cfg.threads("whisper")
        log.info("loading %s (%d threads)", self.name, threads)
        self._model = WhisperModel(
            w.get("model", "large-v3-turbo"),
            device="cpu",
            compute_type=w.get("compute_type", "int8"),
            cpu_threads=threads,
        )
        self._w = w
        # Whisper is too slow on CPU for repeated interim decoding; opt in via config.
        self.supports_partials = bool(w.get("partials", False))

    def transcribe(self, samples: np.ndarray) -> Result:
        w = self._w
        segments, info = self._model.transcribe(
            samples,
            language=w.get("language") or None,
            beam_size=int(w.get("beam_size", 5)),
            condition_on_previous_text=False,
            vad_filter=True,
            temperature=0.0,
            no_speech_threshold=float(w.get("no_speech_threshold", 0.6)),
            log_prob_threshold=float(w.get("log_prob_threshold", -1.0)),
            compression_ratio_threshold=float(w.get("compression_ratio_threshold", 2.4)),
            hallucination_silence_threshold=float(w.get("hallucination_silence_threshold", 2.0)),
            word_timestamps=True,  # required by hallucination_silence_threshold
        )
        text = " ".join(s.text.strip() for s in segments).strip()
        return Result(text=text, lang=info.language or guess_lang(text))

    def warmup(self) -> None:
        """One throw-away decode (VAD off, so the model really runs) to avoid a slow first chunk."""
        rng = np.random.default_rng(0)
        audio = (rng.standard_normal(16000 * 3) * 0.01).astype(np.float32)
        segments, _ = self._model.transcribe(
            audio, language=self._w.get("language") or "en",
            beam_size=int(self._w.get("beam_size", 5)), vad_filter=False,
            condition_on_previous_text=False, word_timestamps=True,
        )
        for _ in segments:
            pass
