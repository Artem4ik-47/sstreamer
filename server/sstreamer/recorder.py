"""Incrementally written 16 kHz mono 16-bit WAV (valid even if the server dies mid-session)."""
from __future__ import annotations

import struct
from pathlib import Path

import numpy as np

HEADER_EVERY = 5 * 16000  # rewrite the sizes in the header every ~5 s of audio


class WavRecorder:
    def __init__(self, path: Path, rate: int = 16000):
        self.path = path
        self.rate = rate
        self._f = open(path, "wb")
        self._data = 0
        self._since_header = 0
        self._write_header()

    def _write_header(self) -> None:
        f = self._f
        pos = f.tell()
        f.seek(0)
        f.write(b"RIFF" + struct.pack("<I", 36 + self._data) + b"WAVEfmt ")
        f.write(struct.pack("<IHHIIHH", 16, 1, 1, self.rate, self.rate * 2, 2, 16))
        f.write(b"data" + struct.pack("<I", self._data))
        f.seek(pos)
        f.flush()

    def write(self, pcm16: np.ndarray) -> None:
        if self._f is None:
            return
        b = np.ascontiguousarray(pcm16, dtype="<i2").tobytes()
        self._f.write(b)
        self._data += len(b)
        self._since_header += len(b) // 2
        if self._since_header >= HEADER_EVERY:
            self._since_header = 0
            self._write_header()

    def flush(self) -> None:
        if self._f is not None:
            self._f.flush()

    def close(self) -> None:
        if self._f is not None:
            self._write_header()
            self._f.close()
            self._f = None
