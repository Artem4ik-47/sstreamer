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
        self.base = base
        self.wav = base.with_suffix(".wav")
        self.meta = base.with_name(base.name + ".meta.json")

    def write_meta(self, meta: dict) -> None:
        """Who recorded this session (device name, models); survives after the session ends."""
        self.meta.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")

    def append(self, record: dict) -> None:
        with open(self.jsonl, "a", encoding="utf-8") as f:
            f.write(json.dumps(record, ensure_ascii=False) + "\n")
        txt = self.base.with_name(f"{self.base.name}.{record.get('model', 'asr')}.txt")
        with open(txt, "a", encoding="utf-8") as f:
            f.write(record["text"] + "\n")
