"""Persist final transcripts to disk (JSONL + plain text)."""
from __future__ import annotations

import json
import time
from pathlib import Path


class TranscriptStore:
    def __init__(self, directory: Path, session_id: str):
        directory.mkdir(parents=True, exist_ok=True)
        stamp = time.strftime("%Y%m%d_%H%M%S")
        base = directory / f"{stamp}_{session_id}"
        self.jsonl = base.with_suffix(".jsonl")
        self.txt = base.with_suffix(".txt")
        self.wav = base.with_suffix(".wav")

    def append(self, record: dict) -> None:
        with open(self.jsonl, "a", encoding="utf-8") as f:
            f.write(json.dumps(record, ensure_ascii=False) + "\n")
        with open(self.txt, "a", encoding="utf-8") as f:
            f.write(record["text"] + "\n")
