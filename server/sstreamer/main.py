"""HTTP signaling server + entry point."""
from __future__ import annotations

import argparse
import hmac
import logging
import time

from aiohttp import web

from . import config as config_mod
from .asr import create_recognizer
from .webrtc import PeerManager

log = logging.getLogger("sstreamer")


def build_app(cfg: config_mod.Config) -> web.Application:
    rec = create_recognizer(cfg)
    peers = PeerManager(cfg, rec)
    token = str(cfg.get("auth", "token", ""))
    started = time.time()

    async def health(_request: web.Request) -> web.Response:
        return web.json_response({"status": "ok", "backend": rec.name,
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
        answer = await peers.handle_offer(sdp, type_)
        return web.json_response({"sdp": answer.sdp, "type": answer.type})

    async def on_shutdown(_app: web.Application) -> None:
        await peers.shutdown()

    app = web.Application()
    app.router.add_get("/health", health)
    app.router.add_post("/offer", offer)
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
