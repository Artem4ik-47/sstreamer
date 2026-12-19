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


KNOWN_MODELS = ("parakeet", "whisper")


def create_recognizer_named(cfg: Config, name: str) -> Recognizer:
    """Load one model by the name clients ask for."""
    if name == "parakeet":
        from .parakeet import ParakeetRecognizer

        return ParakeetRecognizer(cfg)
    if name == "whisper":
        from .whisper import WhisperRecognizer

        return WhisperRecognizer(cfg)
    raise ValueError(f"unknown model in asr.enabled: {name!r} (use {', '.join(KNOWN_MODELS)})")


def create_recognizers(cfg: Config) -> dict[str, Recognizer]:
    """Load every model listed in asr.enabled. Keys are the names clients ask for."""
    return {name: create_recognizer_named(cfg, name) for name in cfg.enabled_models()}


def create_recognizer(cfg: Config) -> Recognizer:
    """Backward compatible: the first enabled model."""
    return next(iter(create_recognizers(cfg).values()))
