"""List, describe and delete the sessions stored in the transcripts directory.

A session is a set of files named <YYYYMMDD_HHMMSS>_<sid>[.<model>].{wav,jsonl,txt}.
"""
from __future__ import annotations

import json
import re
from datetime import datetime
from pathlib import Path

from .audio import HEADER

SID_RE = re.compile(r"[0-9a-f]{8}")
_FILE_RE = re.compile(r"^(\d{8}_\d{6})_([0-9a-f]{8})(?:\..+)?$")


def valid_sid(sid: str) -> bool:
    return bool(SID_RE.fullmatch(sid))


def files(directory: Path, sid: str) -> list[Path]:
    """All files of one session (empty if unknown). sid is validated, never used as a path."""
    if not valid_sid(sid) or not directory.is_dir():
        return []
    return sorted(p for p in directory.iterdir() if p.is_file() and _sid_of(p) == sid)


def _sid_of(p: Path) -> str | None:
    m = _FILE_RE.match(p.name)
    return m.group(2) if m else None


def wav_of(directory: Path, sid: str) -> Path | None:
    return next((p for p in files(directory, sid) if p.suffix == ".wav"), None)


def _read_records(path: Path) -> list[dict]:
    out = []
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line:
                    try:
                        out.append(json.loads(line))
                    except ValueError:
                        pass  # a half-written last line of a running session
    except OSError:
        pass
    return out


def read_records(directory: Path, sid: str) -> list[dict]:
    """The stored final results of a session, in the order they were written."""
    jsonl = next((p for p in files(directory, sid) if p.suffix == ".jsonl"), None)
    return _read_records(jsonl) if jsonl else []


def _meta(fs: list[Path]) -> dict:
    p = next((p for p in fs if p.name.endswith(".meta.json")), None)
    try:
        return json.loads(p.read_text(encoding="utf-8")) if p else {}
    except (OSError, ValueError):
        return {}


def summary(directory: Path, sid: str, records: list[dict] | None = None) -> dict | None:
    fs = files(directory, sid)
    if not fs:
        return None
    m = _FILE_RE.match(fs[0].name)
    started = datetime.strptime(m.group(1), "%Y%m%d_%H%M%S")
    wav = next((p for p in fs if p.suffix == ".wav"), None)
    jsonl = next((p for p in fs if p.suffix == ".jsonl"), None)
    if records is None:
        records = _read_records(jsonl) if jsonl else []
    meta = _meta(fs)
    # the models chosen for the session (known from its start); else those seen in the results
    models = list(meta.get("models") or sorted({r.get("model", "asr") for r in records}))
    texts = [r["text"] for r in records if r.get("text")]
    return {
        "id": sid,
        "name": str(meta.get("name", "")),
        "started": started.isoformat(timespec="seconds"),  # server local time, as in the file name
        "started_ts": int(started.timestamp()),  # the same moment as a Unix time (zone-independent)
        "duration": round(max(0, wav.stat().st_size - HEADER) / 2 / 16000, 1) if wav else None,
        "size": sum(p.stat().st_size for p in fs),
        "audio": wav is not None,
        "models": models,
        "chunks": len({r.get("seg") for r in records}),
        "preview": (texts[0] if texts else "")[:160],
    }


def list_sessions(directory: Path) -> list[dict]:
    if not directory.is_dir():
        return []
    sids = {s for p in directory.iterdir() if p.is_file() and (s := _sid_of(p))}
    out = [s for sid in sids if (s := summary(directory, sid))]
    return sorted(out, key=lambda s: s["started"], reverse=True)


def detail(directory: Path, sid: str) -> dict | None:
    fs = files(directory, sid)
    if not fs:
        return None
    jsonl = next((p for p in fs if p.suffix == ".jsonl"), None)
    records = _read_records(jsonl) if jsonl else []
    s = summary(directory, sid, records)
    chunks: dict[int, dict] = {}
    for r in records:
        c = chunks.setdefault(r.get("seg", -1), {"seg": r.get("seg", -1), "start": r.get("start"),
                                                 "end": r.get("end"), "lang": "", "texts": {}, "took": {}})
        c["texts"][r.get("model", "asr")] = r.get("text", "")
        if "took" in r:
            c["took"][r.get("model", "asr")] = r["took"]
        c["lang"] = c["lang"] or r.get("lang", "")
    s["items"] = sorted(chunks.values(), key=lambda c: c["seg"])
    return s


def delete(directory: Path, sid: str) -> int:
    """Remove every file of the session; returns how many were removed."""
    n = 0
    for p in files(directory, sid):
        p.unlink(missing_ok=True)
        n += 1
    return n
