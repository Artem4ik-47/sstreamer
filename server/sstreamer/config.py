"""Configuration loading (TOML + env overrides)."""
from __future__ import annotations

import os
from pathlib import Path
from typing import Any

try:
    import tomllib
except ModuleNotFoundError:  # py < 3.11
    import tomli as tomllib  # type: ignore


class Config:
    def __init__(self, data: dict[str, Any], base_dir: Path):
        self.data = data
        self.base_dir = base_dir

    def get(self, section: str, key: str, default: Any = None) -> Any:
        return self.data.get(section, {}).get(key, default)

    def section(self, name: str) -> dict[str, Any]:
        return self.data.get(name, {})

    def path(self, value: str) -> Path:
        p = Path(value)
        return p if p.is_absolute() else self.base_dir / p


def load(path: str | os.PathLike | None = None) -> Config:
    path = Path(path or os.environ.get("SSTREAMER_CONFIG", "config.toml")).resolve()
    with open(path, "rb") as f:
        data = tomllib.load(f)
    # keep the Hugging Face cache (faster-whisper models) inside the app directory
    os.environ.setdefault("HF_HOME", str(path.parent / ".cache" / "huggingface"))
    token = os.environ.get("SSTREAMER_TOKEN")
    if token:
        data.setdefault("auth", {})["token"] = token
    backend = os.environ.get("SSTREAMER_ASR_BACKEND")
    if backend:
        data.setdefault("asr", {})["backend"] = backend
    return Config(data, path.parent)
