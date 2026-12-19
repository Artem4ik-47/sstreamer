#!/usr/bin/env python3
"""Stream a WAV/audio file to the server over WebRTC and print transcripts.

usage: test_client.py http://HOST:8080 TOKEN file.wav [--tail 3] [--models parakeet,whisper] [--stop]
--stop: like the app's Stop button - send {"type":"stop"} when the file ends and wait for "done"
Requires: aiortc, aiohttp (same venv as the server).
"""
import argparse
import asyncio
import json

import aiohttp
from aiortc import RTCPeerConnection, RTCSessionDescription
from aiortc.contrib.media import MediaPlayer


async def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("url")
    ap.add_argument("token")
    ap.add_argument("file")
    ap.add_argument("--tail", type=float, default=4.0, help="seconds to wait after the file ends")
    ap.add_argument("--models", default="", help="comma separated, e.g. parakeet,whisper (default: server default)")
    ap.add_argument("--name", default="", help="device name to announce, like the app's setting")
    ap.add_argument("--stop", action="store_true", help="end with a graceful stop instead of waiting --tail seconds")
    a = ap.parse_args()

    player = MediaPlayer(a.file)
    pc = RTCPeerConnection()
    pc.addTrack(player.audio)
    channel = pc.createDataChannel("transcript")
    done = asyncio.Event()
    finished = asyncio.Event()

    @channel.on("message")
    def on_message(m):
        print(m, flush=True)
        if '"done"' in m:
            finished.set()

    @player.audio.on("ended")
    def on_ended():
        done.set()

    await pc.setLocalDescription(await pc.createOffer())
    async with aiohttp.ClientSession() as http:
        async with http.post(a.url.rstrip("/") + "/offer", json={
            "sdp": pc.localDescription.sdp, "type": pc.localDescription.type, "token": a.token,
            **({"models": a.models.split(",")} if a.models else {}),
            **({"name": a.name} if a.name else {}),
        }) as r:
            if r.status != 200:
                raise SystemExit(f"signaling failed: {r.status} {await r.text()}")
            ans = await r.json()
    await pc.setRemoteDescription(RTCSessionDescription(**ans))
    await done.wait()
    if a.stop:
        channel.send(json.dumps({"type": "stop"}))
        try:
            await asyncio.wait_for(finished.wait(), 180)
        except asyncio.TimeoutError:
            print("no 'done' within 180 s", flush=True)
    else:
        await asyncio.sleep(a.tail)
    await pc.close()


asyncio.run(main())
