"""HTTP signaling server + entry point."""
from __future__ import annotations

import argparse
import asyncio
import hmac
import logging
import re
import threading
import time

from aiohttp import web

from . import config as config_mod
from .asr import create_recognizer_named
from .audio import wav_slice
from .webrtc import PeerManager

log = logging.getLogger("sstreamer")


def build_app(cfg: config_mod.Config) -> web.Application:
    enabled = cfg.enabled_models()
    for name in enabled:  # fail fast on a typo in the config, before anything is loaded
        if name not in ("parakeet", "whisper"):
            raise ValueError(f"unknown model in asr.enabled: {name!r} (use parakeet, whisper)")
    peers = PeerManager(cfg)  # models are loaded in the background after the server is listening
    default_models = [m for m in cfg.default_models() if m in enabled]
    token = str(cfg.get("auth", "token", ""))
    started = time.time()
    warming: set[str] = set(enabled)  # models that are still loading or doing their warm-up decode

    async def health(_request: web.Request) -> web.Response:
        return web.json_response({"status": "ok", "backend": "+".join(r.rec.name for r in peers.runners.values()),
                                  "models": enabled, "default_models": default_models,
                                  "recording": recording_on,
                                  "ready": not warming, "warming": sorted(warming),
                                  "sessions": len(peers.pcs),
                                  "uptime": round(time.time() - started)})

    async def offer(request: web.Request) -> web.Response:
        try:
            body = await request.json()
            sdp, type_ = body["sdp"], body["type"]
            supplied = str(body.get("token", ""))
        except Exception:
            return web.json_response({"error": "bad request"}, status=400)
        if not token or not hmac.compare_digest(supplied.encode(), token.encode()):
            return web.json_response({"error": "unauthorized"}, status=401)
        models = body.get("models") or default_models
        if not isinstance(models, list) or not models or not all(isinstance(m, str) for m in models):
            return web.json_response({"error": "models must be a non-empty list"}, status=400)
        models = list(dict.fromkeys(m.lower() for m in models))
        unknown = [m for m in models if m not in enabled]
        if unknown:
            return web.json_response({"error": f"model not available: {', '.join(unknown)}",
                                      "available": enabled}, status=400)
        loading = [m for m in models if m not in peers.runners]
        if loading:
            return web.json_response({"error": f"model still loading: {', '.join(loading)} - try again in a few seconds"},
                                     status=503)
        answer = await peers.handle_offer(sdp, type_, models)
        return web.json_response({"sdp": answer.sdp, "type": answer.type})

    transcripts = cfg.path(cfg.get("server", "transcripts_dir", "transcripts"))
    recording_on = bool(cfg.get("recording", "enabled", True))

    def authorized(request: web.Request) -> bool:
        auth = request.headers.get("Authorization", "")
        supplied = auth[7:] if auth.lower().startswith("bearer ") else ""
        return bool(token) and hmac.compare_digest(supplied.encode(), token.encode())

    async def audio(request: web.Request) -> web.Response:
        """The audio of one chunk, cut from the session recording, as a WAV file."""
        if not authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        sid = request.match_info["sid"]
        if not recording_on or not re.fullmatch(r"[0-9a-f]{8}", sid):
            return web.json_response({"error": "not found"}, status=404)
        try:
            start = float(request.query["start"])
            end = float(request.query["end"])
        except (KeyError, ValueError):
            return web.json_response({"error": "start and end (seconds) are required"}, status=400)
        files = sorted(transcripts.glob(f"*_{sid}.wav"))
        if not files:
            return web.json_response({"error": "recording not found"}, status=404)
        live = peers.sessions.get(sid)
        if live is not None and live.recorder is not None:
            live.recorder.flush()  # make the newest audio visible on disk
        try:
            data = await asyncio.get_running_loop().run_in_executor(None, wav_slice, files[0], start, end)
        except ValueError as e:
            return web.json_response({"error": str(e)}, status=400)
        name = f"{sid}_{start:.1f}-{end:.1f}.wav"
        return web.Response(body=data, content_type="audio/wav",
                            headers={"Content-Disposition": f'attachment; filename="{name}"'})

    async def on_startup(_app: web.Application) -> None:
        """Load and warm every model in the background, so the server answers /health at once
        (and says "warming") instead of being unreachable for the first ~20 s."""
        loop = asyncio.get_running_loop()

        def load(name: str) -> None:
            t0 = time.time()
            try:
                rec = create_recognizer_named(cfg, name)
                runner = peers.add_model(name, rec)  # usable from now on; real decodes queue behind the warm-up
                t1 = time.time()
                runner.executor.submit(getattr(rec, "warmup", lambda: None)).result()  # on the model's own worker
                log.info("%s loaded in %.1f s, warmed up in %.1f s", name, t1 - t0, time.time() - t1)
            except Exception:
                log.exception("%s failed to load", name)
                if name not in peers.runners:
                    loop.call_soon_threadsafe(enabled.remove, name)  # don't advertise a model that is not there
            loop.call_soon_threadsafe(warming.discard, name)

        for name in enabled:
            threading.Thread(target=load, args=(name,), name=f"load-{name}", daemon=True).start()

    async def on_shutdown(_app: web.Application) -> None:
        await peers.shutdown()

    app = web.Application()
    app.router.add_get("/health", health)
    app.router.add_post("/offer", offer)
    app.router.add_get("/audio/{sid}", audio)
    app.on_startup.append(on_startup)
    app.on_shutdown.append(on_shutdown)
    return app


def main() -> None:
    ap = argparse.ArgumentParser(prog="sstreamer")
    ap.add_argument("-c", "--config", default=None, help="path to config.toml")
    args = ap.parse_args()
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    cfg = config_mod.load(args.config)
    if cfg.get("auth", "token", "change-me") == "change-me":
        log.warning("auth.token is still the default - set SSTREAMER_TOKEN or edit config.toml")
    app = build_app(cfg)
    web.run_app(app, host=cfg.get("server", "host", "0.0.0.0"),
                port=int(cfg.get("server", "port", 8080)), print=None)


if __name__ == "__main__":
    main()
