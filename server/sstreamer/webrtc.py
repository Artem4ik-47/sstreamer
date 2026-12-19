"""WebRTC peer handling: SDP offer -> answer, audio track -> Session."""
from __future__ import annotations

import asyncio
import json
import logging
import uuid
from concurrent.futures import ThreadPoolExecutor

import av
import numpy as np
from aiortc import RTCPeerConnection, RTCSessionDescription
from aiortc.mediastreams import MediaStreamError

from .asr.base import SAMPLE_RATE, Recognizer
from .config import Config
from .recorder import WavRecorder
from .session import ModelRunner, Session
from .store import TranscriptStore

log = logging.getLogger(__name__)


class PeerManager:
    def __init__(self, cfg: Config, recognizers: dict[str, Recognizer]):
        self.cfg = cfg
        # one worker per model: a model decodes one segment at a time (its threads are
        # configured per model), while different models run in parallel
        self.runners = {
            name: ModelRunner(name, rec, ThreadPoolExecutor(max_workers=1, thread_name_prefix=f"asr-{name}"))
            for name, rec in recognizers.items()
        }
        self.pcs: set[RTCPeerConnection] = set()
        self.sessions: dict[str, Session] = {}  # active sessions by id

    async def handle_offer(self, sdp: str, type_: str, models: list[str], name: str = "") -> RTCSessionDescription:
        sid = uuid.uuid4().hex[:8]
        pc = RTCPeerConnection()
        self.pcs.add(pc)
        store = TranscriptStore(self.cfg.path(self.cfg.get("server", "transcripts_dir", "transcripts")), sid)
        recorder = WavRecorder(store.wav) if self.cfg.get("recording", "enabled", True) else None
        session = Session(sid, self.cfg, [self.runners[m] for m in models], store, recorder, name=name)
        store.write_meta({"name": name, "models": models})
        self.sessions[sid] = session
        log.info("[%s] new session %r, models: %s", sid, name, ", ".join(models))

        @pc.on("datachannel")
        def on_datachannel(channel):
            session.channel = channel
            log.info("[%s] data channel %r", sid, channel.label)

            @channel.on("message")
            def on_message(message):
                try:
                    kind = json.loads(message).get("type") if isinstance(message, str) else None
                except ValueError:
                    kind = None
                if kind == "stop":  # the app stopped recording but wants the results that are still coming
                    asyncio.ensure_future(self._finish(session, pc))

        @pc.on("connectionstatechange")
        async def on_state():
            log.info("[%s] connection state: %s", sid, pc.connectionState)
            if pc.connectionState in ("failed", "closed"):
                await pc.close()
                self.pcs.discard(pc)

        @pc.on("track")
        def on_track(track):
            if track.kind != "audio":
                return
            log.info("[%s] audio track", sid)
            asyncio.ensure_future(self._consume(track, session, pc))

        await pc.setRemoteDescription(RTCSessionDescription(sdp=sdp, type=type_))
        await pc.setLocalDescription(await pc.createAnswer())
        return pc.localDescription

    async def _finish(self, session: Session, pc: RTCPeerConnection) -> None:
        """Graceful end: decode what is left, send it, say "done", then hang up."""
        if session.finishing:
            return
        session.finishing = True
        log.info("[%s] stop requested by the app, finishing pending decodes", session.id)
        try:
            await session.close()
            session.send_done()
            await asyncio.sleep(0.5)  # let the data channel flush before the connection goes away
        except Exception:
            log.exception("[%s] graceful stop failed", session.id)
        finally:
            await pc.close()

    async def _consume(self, track, session: Session, pc: RTCPeerConnection) -> None:
        resampler = av.AudioResampler(format="s16", layout="mono", rate=SAMPLE_RATE)
        try:
            while True:
                frame = await track.recv()
                for f in resampler.resample(frame):
                    pcm = f.to_ndarray().reshape(-1)
                    session.record(pcm)
                    session.feed(pcm.astype(np.float32) / 32768.0)
        except MediaStreamError:
            pass
        except Exception:
            log.exception("[%s] audio loop error", session.id)
        finally:
            log.info("[%s] audio ended", session.id)
            await session.close()
            session.close_listeners()
            self.sessions.pop(session.id, None)
            await pc.close()
            self.pcs.discard(pc)

    async def shutdown(self) -> None:
        await asyncio.gather(*(pc.close() for pc in list(self.pcs)), return_exceptions=True)
        self.pcs.clear()
        for r in self.runners.values():
            r.executor.shutdown(wait=False)
