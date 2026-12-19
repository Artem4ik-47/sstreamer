"""NVIDIA Parakeet-TDT 0.6B v3 (int8) through sherpa-onnx."""
from __future__ import annotations

import logging

import numpy as np
import sherpa_onnx

from ..config import Config
from .base import SAMPLE_RATE, Result, guess_lang

log = logging.getLogger(__name__)


class ParakeetRecognizer:
    name = "parakeet-tdt-0.6b-v3"

    def __init__(self, cfg: Config):
        d = cfg.path(cfg.section("asr")["parakeet"]["model_dir"])
        threads = cfg.threads("parakeet")
        log.info("loading Parakeet from %s (%d threads)", d, threads)
        self._rec = sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=str(d / "encoder.int8.onnx"),
            decoder=str(d / "decoder.int8.onnx"),
            joiner=str(d / "joiner.int8.onnx"),
            tokens=str(d / "tokens.txt"),
            num_threads=threads,
            sample_rate=SAMPLE_RATE,
            feature_dim=80,
            decoding_method="greedy_search",
            model_type="nemo_transducer",
        )

    def transcribe(self, samples: np.ndarray) -> Result:
        s = self._rec.create_stream()
        s.accept_waveform(SAMPLE_RATE, samples)
        self._rec.decode_stream(s)
        text = s.result.text.strip()
        return Result(text=text, lang=guess_lang(text))

    def warmup(self) -> None:
        """One throw-away decode so the first real chunk doesn't pay the start-up cost."""
        rng = np.random.default_rng(0)
        self.transcribe((rng.standard_normal(SAMPLE_RATE * 2) * 0.01).astype(np.float32))
