"""HTTP signaling server + entry point."""
from __future__ import annotations

import argparse
import asyncio
import hmac
import json
import logging
import re
import time

from aiohttp import web

from . import config as config_mod
from .asr import create_recognizers
from . import sessions as sess
from .audio import HEADER, wav_header, wav_slice
from .webrtc import PeerManager

log = logging.getLogger("sstreamer")


def build_app(cfg: config_mod.Config) -> web.Application:
    recs = create_recognizers(cfg)
    peers = PeerManager(cfg, recs)
    default_models = [m for m in cfg.default_models() if m in recs]
    token = str(cfg.get("auth", "token", ""))
    started = time.time()

    async def health(_request: web.Request) -> web.Response:
        return web.json_response({"status": "ok", "backend": "+".join(r.name for r in recs.values()),
                                  "models": list(recs), "default_models": default_models,
                                  "recording": recording_on,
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
        unknown = [m for m in models if m not in recs]
        if unknown:
            return web.json_response({"error": f"model not available: {', '.join(unknown)}",
                                      "available": list(recs)}, status=400)
        name = "".join(c for c in str(body.get("name") or "") if c.isprintable()).strip()[:40]
        answer = await peers.handle_offer(sdp, type_, models, name)
        return web.json_response({"sdp": answer.sdp, "type": answer.type})

    transcripts = cfg.path(cfg.get("server", "transcripts_dir", "transcripts"))
    recording_on = bool(cfg.get("recording", "enabled", True))

    def authorized(request: web.Request) -> bool:
        auth = request.headers.get("Authorization", "")
        supplied = auth[7:] if auth.lower().startswith("bearer ") else ""
        return bool(token) and hmac.compare_digest(supplied.encode(), token.encode())

    def flush_live(sid: str) -> None:
        live = peers.sessions.get(sid)
        if live is not None and live.recorder is not None:
            live.recorder.flush()  # make the newest audio visible on disk

    async def audio(request: web.Request) -> web.StreamResponse:
        """Audio of one session: the whole recording, or (start/end given) one chunk, as a WAV file."""
        if not authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        sid = request.match_info["sid"]
        if not recording_on or not sess.valid_sid(sid):
            return web.json_response({"error": "not found"}, status=404)
        wav = sess.wav_of(transcripts, sid)
        if wav is None:
            return web.json_response({"error": "recording not found"}, status=404)
        flush_live(sid)
        stamp = wav.name.split("_" + sid)[0]
        if "start" not in request.query and "end" not in request.query:
            n = (wav.stat().st_size - HEADER) // 2 * 2  # whole samples written so far
            resp = web.StreamResponse(headers={
                "Content-Type": "audio/wav", "Content-Length": str(HEADER + n),
                "Content-Disposition": f'attachment; filename="sstreamer_{stamp}_{sid}.wav"'})
            await resp.prepare(request)
            await resp.write(wav_header(n))
            left = n
            with open(wav, "rb") as f:
                f.seek(HEADER)
                while left > 0:
                    buf = await asyncio.get_running_loop().run_in_executor(None, f.read, min(1 << 20, left))
                    if not buf:
                        break
                    await resp.write(buf)
                    left -= len(buf)
            await resp.write_eof()
            return resp
        try:
            start = float(request.query["start"])
            end = float(request.query["end"])
        except (KeyError, ValueError):
            return web.json_response({"error": "start and end (seconds) are required"}, status=400)
        try:
            data = await asyncio.get_running_loop().run_in_executor(None, wav_slice, wav, start, end)
        except ValueError as e:
            return web.json_response({"error": str(e)}, status=400)
        name = f"{sid}_{start:.1f}-{end:.1f}.wav"
        return web.Response(body=data, content_type="audio/wav",
                            headers={"Content-Disposition": f'attachment; filename="{name}"'})

    async def sessions_list(request: web.Request) -> web.Response:
        if not authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        loop = asyncio.get_running_loop()
        for sid in list(peers.sessions):
            flush_live(sid)
        items = await loop.run_in_executor(None, sess.list_sessions, transcripts)
        for it in items:
            it["live"] = it["id"] in peers.sessions
        return web.json_response({"recording": recording_on, "sessions": items})

    async def session_get(request: web.Request) -> web.Response:
        if not authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        sid = request.match_info["sid"]
        if sess.valid_sid(sid):
            flush_live(sid)
        d = await asyncio.get_running_loop().run_in_executor(None, sess.detail, transcripts, sid)
        if d is None:
            return web.json_response({"error": "not found"}, status=404)
        d["live"] = sid in peers.sessions
        return web.json_response(d)

    async def watch(request: web.Request) -> web.StreamResponse:
        """Read-only live view of one session: NDJSON, one message per line (see README)."""
        if not authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        sid = request.match_info["sid"]
        loop = asyncio.get_running_loop()
        live = peers.sessions.get(sid) if sess.valid_sid(sid) else None
        info = await loop.run_in_executor(None, sess.summary, transcripts, sid) if sess.valid_sid(sid) else None
        if live is None and info is None:
            return web.json_response({"error": "not found"}, status=404)

        q: asyncio.Queue | None = None
        if live is not None:  # subscribe first, then read the file, so no message falls in between
            q = asyncio.Queue(maxsize=2000)
            live.listeners.add(q)
        resp = web.StreamResponse(headers={"Content-Type": "application/x-ndjson", "Cache-Control": "no-cache",
                                           "X-Accel-Buffering": "no"})
        try:
            await resp.prepare(request)

            async def emit(obj: dict) -> None:
                await resp.write((json.dumps(obj, ensure_ascii=False) + "\n").encode())

            await emit({"type": "hello", "session": sid,
                        "name": live.name if live else (info or {}).get("name", ""),
                        "started_ts": int(live.started) if live else (info or {}).get("started_ts", 0),
                        "models": [r.name for r in live.runners] if live else (info or {}).get("models", []),
                        "live": live is not None})
            sent = set()
            for r in await loop.run_in_executor(None, sess.read_records, transcripts, sid):
                sent.add((r.get("model"), r.get("seg")))
                await emit({**r, "session": sid})
            if q is None:
                await emit({"type": "done", "session": sid})
                return resp
            while True:
                try:
                    msg = await asyncio.wait_for(q.get(), 15)
                except asyncio.TimeoutError:
                    await resp.write(b"\n")  # keep-alive; also the way we notice a dead client
                    if live.ended or q not in live.listeners:
                        break
                    continue
                if msg is None:
                    break
                if msg.get("type") == "final" and (msg.get("model"), msg.get("seg")) in sent:
                    continue  # already replayed from the file
                await emit(msg)
                if msg.get("type") == "done":
                    break
        except (ConnectionResetError, asyncio.CancelledError):
            pass
        finally:
            if live is not None and q is not None:
                live.listeners.discard(q)
        return resp

    async def session_delete(request: web.Request) -> web.Response:
        if not authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        sid = request.match_info["sid"]
        if not sess.valid_sid(sid) or not sess.files(transcripts, sid):
            return web.json_response({"error": "not found"}, status=404)
        if sid in peers.sessions:
            return web.json_response({"error": "this session is still recording"}, status=409)
        n = await asyncio.get_running_loop().run_in_executor(None, sess.delete, transcripts, sid)
        log.info("[%s] deleted %d files", sid, n)
        return web.json_response({"deleted": n})

    async def on_shutdown(_app: web.Application) -> None:
        await peers.shutdown()

    app = web.Application()
    app.router.add_get("/health", health)
    app.router.add_post("/offer", offer)
    app.router.add_get("/audio/{sid}", audio)
    app.router.add_get("/sessions", sessions_list)
    app.router.add_get("/sessions/{sid}", session_get)
    app.router.add_get("/sessions/{sid}/watch", watch)
    app.router.add_delete("/sessions/{sid}", session_delete)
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
