"""Recognizer interface and the backend factory (the one place to swap models)."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol

import numpy as np

from ..config import Config

SAMPLE_RATE = 16000


@dataclass
class Result:
    text: str
    lang: str = ""


class Recognizer(Protocol):
    name: str

    def transcribe(self, samples: np.ndarray) -> Result:
        """samples: float32 mono, 16 kHz, range [-1, 1]."""
        ...


def guess_lang(text: str) -> str:
    cyr = sum("а" <= c.lower() <= "я" or c.lower() == "ё" for c in text)
    lat = sum("a" <= c.lower() <= "z" for c in text)
    if cyr == 0 and lat == 0:
        return ""
    return "ru" if cyr >= lat else "en"


def create_recognizer(cfg: Config) -> Recognizer:
    backend = cfg.get("asr", "backend", "parakeet").lower()
    if backend == "parakeet":
        from .parakeet import ParakeetRecognizer

        return ParakeetRecognizer(cfg)
    if backend == "whisper":
        from .whisper import WhisperRecognizer

        return WhisperRecognizer(cfg)
    raise ValueError(f"unknown asr.backend: {backend!r} (use 'parakeet' or 'whisper')")
