"""Cut a time range out of a session recording (16 kHz mono 16-bit WAV written by WavRecorder)."""
from __future__ import annotations

import struct
from pathlib import Path

RATE = 16000
HEADER = 44
MAX_SECONDS = 120.0


def wav_header(n_bytes: int, rate: int = RATE) -> bytes:
    return (b"RIFF" + struct.pack("<I", 36 + n_bytes) + b"WAVEfmt "
            + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16)
            + b"data" + struct.pack("<I", n_bytes))


def wav_slice(path: Path, start: float, end: float, pad: float = 0.15) -> bytes:
    """WAV bytes for [start-pad, end+pad] seconds. Uses the real file size, not the header,
    so it also works on a recording that is still being written."""
    if not end > start:
        raise ValueError("end must be greater than start")
    if end - start > MAX_SECONDS:
        raise ValueError(f"range longer than {MAX_SECONDS:.0f} s")
    size = path.stat().st_size
    total = max(0, (size - HEADER) // 2)  # samples on disk
    s0 = max(0, int((start - pad) * RATE))
    s1 = min(total, int((end + pad) * RATE))
    if s1 <= s0:
        raise ValueError("range is outside the recording")
    with open(path, "rb") as f:
        f.seek(HEADER + 2 * s0)
        pcm = f.read(2 * (s1 - s0))
    return wav_header(len(pcm)) + pcm
