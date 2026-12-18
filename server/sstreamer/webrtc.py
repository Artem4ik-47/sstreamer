"""WebRTC peer handling: SDP offer -> answer, audio track -> Session."""
from __future__ import annotations

import asyncio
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
from .session import Session
from .store import TranscriptStore

log = logging.getLogger(__name__)


class PeerManager:
    def __init__(self, cfg: Config, recognizer: Recognizer):
        self.cfg = cfg
        self.rec = recognizer
        # one decode at a time: keeps latency predictable on a shared CPU
        self.executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="asr")
        self.pcs: set[RTCPeerConnection] = set()

    async def handle_offer(self, sdp: str, type_: str) -> RTCSessionDescription:
        sid = uuid.uuid4().hex[:8]
        pc = RTCPeerConnection()
        self.pcs.add(pc)
        store = TranscriptStore(self.cfg.path(self.cfg.get("server", "transcripts_dir", "transcripts")), sid)
        recorder = WavRecorder(store.wav) if self.cfg.get("recording", "enabled", True) else None
        session = Session(sid, self.cfg, self.rec, self.executor, store, recorder)
        log.info("[%s] new session", sid)

        @pc.on("datachannel")
        def on_datachannel(channel):
            session.channel = channel
            log.info("[%s] data channel %r", sid, channel.label)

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
            await pc.close()
            self.pcs.discard(pc)

    async def shutdown(self) -> None:
        await asyncio.gather(*(pc.close() for pc in list(self.pcs)), return_exceptions=True)
        self.pcs.clear()
        self.executor.shutdown(wait=False)
