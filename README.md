# sstreamer

Stream your phone's microphone to your own server over **WebRTC** and get a live
transcript back, using a **local** speech-recognition model (no cloud ASR).

```
Android app (Kotlin, Compose, Material 3)          Server (Python, aiortc)
 mic → WebRTC Opus ──────── SRTP/UDP ────────────▶ resample 16 kHz → Silero VAD → ASR
 POST /offer (SDP + token) ─ HTTP :8080 ─────────▶ SDP answer
 transcript ◀───────── data channel "transcript" ─ {"type":"partial"|"final", ...}
                                                    └▶ transcripts/<time>_<session>.{jsonl,txt}
```

## Server (`server/`)

* **ASR backends** – switch with one line in `config.toml` (`asr.backend`), then restart:
  * `parakeet` (default) – NVIDIA Parakeet-TDT 0.6B v3 int8 via sherpa-onnx. Russian, English
    and 23 other European languages. It decodes whole utterances at once, so it does not invent
    text from silence the way Whisper can.
  * `whisper` – faster-whisper `large-v3-turbo` (int8) with hallucination guards: VAD filter,
    `condition_on_previous_text=False`, no-speech / log-prob / compression-ratio thresholds,
    and a configurable phantom-phrase filter (`asr.phantom_phrases`).
* **Silero VAD** cuts the stream into utterances (max 15 s). Only speech reaches the model.
* **Output** – `partial` messages while you talk (about once a second), a `final` message per
  utterance; finals are also appended to `transcripts/*.jsonl` / `*.txt` on the server.
  The full incoming audio is saved next to them as `<session>.wav` (16 kHz mono, about 115 MB/hour;
  disable with `[recording] enabled = false`).

### Deploy / update

```bash
server/deploy/deploy.sh utahserv     # rsync, uv venv (Python 3.12), models, systemd unit
ssh utahserv cat /opt/sstreamer/.env # SSTREAMER_TOKEN=... (generated on first deploy)
ssh utahserv journalctl -u sstreamer -f
```

The service listens on TCP `8080` (signaling) and uses UDP for media (random high ports, so
the VPS firewall must allow inbound UDP). `config.toml` is only copied on the first deploy;
edit `/opt/sstreamer/config.toml` on the server afterwards and `systemctl restart sstreamer`.

### Switch the model

```toml
# /opt/sstreamer/config.toml
[asr]
backend = "whisper"   # or "parakeet"
```

### Test without a phone

```bash
python server/scripts/test_client.py http://HOST:8080 TOKEN some.wav
```

Add a second or two of silence after the speech: finals are emitted when the VAD sees a pause.

## Android app (`android/`)

Open the `android/` folder in Android Studio, or run
`./gradlew assembleDebug` (JDK 17+ and the Android SDK are required).
In the app: ⚙ → enter the server URL (`http://HOST:8080`) and the token → tap the mic.
Streaming runs in a foreground service, so it continues with the screen off.
The **Voice processing** switch in settings turns echo cancellation and noise suppression on or off.
Leave it off to transcribe sound playing from the phone itself; turn it on when you speak into the phone.

## Security notes

* Audio is always encrypted (DTLS-SRTP). The signaling request carries the access token; with a
  plain `http://` URL that token travels unencrypted. Put the server behind an HTTPS reverse
  proxy (Caddy/nginx) and use an `https://` URL if that matters to you.
* The token is generated on the server and never committed.
