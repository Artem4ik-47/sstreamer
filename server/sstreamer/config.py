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

    # ---- models -------------------------------------------------------
    def enabled_models(self) -> list[str]:
        """Models to load at startup (asr.enabled; legacy: asr.backend)."""
        asr = self.section("asr")
        names = asr.get("enabled") or [asr.get("backend", "parakeet")]
        return [str(n).lower() for n in names]

    def default_models(self) -> list[str]:
        """Models used when a client does not ask for specific ones."""
        asr = self.section("asr")
        names = [str(n).lower() for n in asr.get("default_models", [])]
        enabled = self.enabled_models()
        names = [n for n in names if n in enabled]
        return names or enabled[:1]

    def threads(self, model: str) -> int:
        """CPU threads for one model: asr.<model>.num_threads, else asr.num_threads, else 4."""
        asr = self.section("asr")
        return int(asr.get(model, {}).get("num_threads", asr.get("num_threads", 4)))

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
    enabled = os.environ.get("SSTREAMER_ASR_ENABLED")  # e.g. "parakeet,whisper"
    if enabled:
        data.setdefault("asr", {})["enabled"] = [m.strip() for m in enabled.split(",") if m.strip()]
    return Config(data, path.parent)
