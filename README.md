# sstreamer

Stream your phone's microphone to **your own server** over **WebRTC** and get a live transcript
back, using a **local** speech-recognition model (no cloud speech API, no GPU needed).

```
Android app (Kotlin, Compose, Material 3)          Server (Python, aiortc)
 mic → WebRTC Opus ──────── SRTP/UDP ────────────▶ resample 16 kHz → Silero VAD → ASR model
 POST /offer (SDP + token) ─ HTTP :8080 ─────────▶ SDP answer
 live text ◀──────── data channel "transcript" ─── {"type":"partial"|"final", ...}
                                                    └▶ transcripts/<time>_<session>.{wav,jsonl,txt}
```

* **Models:** NVIDIA Parakeet-TDT 0.6B v3 (default; Russian, English and 23 more European
  languages; fast on CPU and does not invent text on silence) or faster-whisper `large-v3-turbo`
  (switchable in the config, but about 3× slower than real time on a small VPS).
* **Silero VAD** cuts the stream into utterances; only speech reaches the model.
* **Saved on the server:** the full audio (`.wav`), plus the transcript as `.txt` and `.jsonl`.

---

## 1. Install the server

### What you need
* A Linux server with **systemd**, root access, a public IP, **≥ 4 GB RAM** (Parakeet uses
  ~1.1 GB, Whisper about 2 GB), ~2 GB free disk (+ ~2 GB if you add Whisper) and a few CPU cores. Tested on Fedora 44 (12 vCPU, no GPU). The
  installer also supports Debian/Ubuntu (`apt`) and RHEL-likes (`dnf`/`yum`).
* Outbound internet on the server (GitHub, PyPI, Hugging Face for Whisper).

### Install
On the server, as root:

```bash
git clone https://github.com/Artem4ik-47/sstreamer.git
cd sstreamer
sudo bash server/install.sh
```

The script is safe to run any number of times. On the first run it:

1. installs missing packages (`curl`, `rsync`, `tar`, `bzip2`) and [`uv`](https://docs.astral.sh/uv/);
2. creates the `sstreamer` system user and copies the server to `/opt/sstreamer`;
3. creates a Python 3.12 environment and installs the dependencies;
4. downloads the speech models (≈ 0.5 GB);
5. generates a random **access token** in `/opt/sstreamer/.env`;
6. installs and starts the `sstreamer` systemd service (starts on boot, restarts on crash);
7. waits for `/health` to answer and prints the **server URL and token** — write them down.

Options (put them after the script name):

| Option | Meaning |
|---|---|
| `--port 9000` | HTTP port on the first install (default `8080`) |
| `--whisper` | also install faster-whisper, to be able to use the Whisper backend |
| `--open-firewall` | open the port in `firewalld`/`ufw` (TCP port + UDP `1024-65535`) |
| `--upgrade-deps` | upgrade all Python packages to the newest versions |
| `--no-pull` | don't `git pull` first |
| `--no-service` | don't create the systemd service (containers / testing) |

If you can't use `git` on the server, copy the `server/` folder yourself (`scp -r server root@HOST:/tmp/s`)
and run `bash /tmp/s/install.sh`. From your own computer, `server/deploy/deploy.sh <ssh-host>` does
exactly that over SSH.

### Open the network ports
The phone needs two things to reach the server:

* **TCP `8080`** (or your `--port`) — signaling and the health check;
* **UDP, high ports** — the audio itself. WebRTC picks random UDP ports (1024–65535), so allow
  inbound UDP in general.

If your provider has a firewall/security-group panel, open them there. For the server's own
firewall use `--open-firewall`. Check from your computer:

```bash
curl http://SERVER_IP:8080/health      # → {"status": "ok", "backend": "parakeet-tdt-0.6b-v3", ...}
```

### Update (code and models)
Run the same thing again:

```bash
cd sstreamer && sudo bash server/install.sh
```

It pulls the latest code, refreshes the dependencies, and **checks the model files against the
upstream copies** (the Parakeet model and Silero VAD are re-downloaded only if the published file
changed; the Whisper model is refreshed from Hugging Face when that backend is configured). The
service is restarted only if something changed. Your `config.toml`, token, transcripts and
recordings are never touched. New default settings land in `/opt/sstreamer/config.example.toml`;
compare it with your `config.toml` after an update.

### Daily operation

| What | Command |
|---|---|
| Status | `systemctl status sstreamer` |
| Stop / start / restart | `systemctl stop\|start\|restart sstreamer` |
| Don't start at boot / start at boot | `systemctl disable --now sstreamer` / `systemctl enable --now sstreamer` |
| Live logs | `journalctl -u sstreamer -f` |
| Show the token | `cat /opt/sstreamer/.env` |
| Change the token | edit `/opt/sstreamer/.env`, then `systemctl restart sstreamer` |

### Configuration
`/opt/sstreamer/config.toml` (restart the service after editing):

```toml
[server]
port = 8080
[asr]
backend = "parakeet"        # or "whisper"
num_threads = 8
normalize = true            # boost quiet speech before recognition
[vad]
threshold = 0.35            # lower = more sensitive, higher = fewer false triggers
[stream]
partial_interval = 1.0      # seconds between live "partial" results, 0 = off
[recording]
enabled = true              # save the full audio as .wav
```

**Switch the model:** set `backend = "whisper"` (run the installer once with `--whisper` first),
restart the service. Set it back to `"parakeet"` to return. Whisper hallucination guards
(VAD filter, no `condition_on_previous_text`, probability thresholds, a phantom-phrase filter) are
enabled and configurable under `[asr.whisper]` and `asr.phantom_phrases`.

### Where the results are
In `/opt/sstreamer/transcripts/`, three files per streaming session, named
`<YYYYMMDD_HHMMSS>_<session-id>`:

* `.txt` — one recognized utterance per line;
* `.jsonl` — the same with `lang`, `start`/`end` seconds from the session start and a Unix `ts`;
* `.wav` — the full received audio, 16 kHz mono (~115 MB per hour). Nothing is deleted
  automatically.

### Uninstall
```bash
systemctl disable --now sstreamer
rm /etc/systemd/system/sstreamer.service && systemctl daemon-reload
rm -rf /opt/sstreamer && userdel sstreamer
```

---

## 2. Build and install the Android app

### What you need
* [Android Studio](https://developer.android.com/studio) (current stable) — it brings its own JDK
  and offers to install the Android SDK. Or just a JDK 17+ and the Android SDK for the command line.
* An Android phone, **Android 8.0 or newer**, with USB debugging enabled
  (Settings → About phone → tap *Build number* 7 times → Developer options → *USB debugging*).

### Build with Android Studio
1. `git clone https://github.com/Artem4ik-47/sstreamer.git` on your computer.
2. In Android Studio: **File → Open** and choose the **`android`** folder (not the repo root).
3. Wait for the Gradle sync to finish (the first sync downloads a few hundred MB; if Studio asks to
   install an SDK platform, accept).
4. Connect the phone, pick it in the device drop-down at the top and press **Run ▶**.
   The app is installed and started. After code changes just press Run again.

### Or build on the command line
```bash
cd android
./gradlew assembleDebug        # needs JAVA_HOME (JDK 17+) and ANDROID_HOME / local.properties with sdk.dir
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
(or copy `app-debug.apk` to the phone and open it; allow "install unknown apps" when asked).

### Set up the app
1. Open **sstreamer**; the settings sheet opens on first launch (or tap ⚙).
2. **Server URL:** `http://SERVER_IP:8080` — the address printed by the installer.
3. **Access token:** the token from the installer / `/opt/sstreamer/.env`.
4. Tap **Test connection** — it should say `Connected: parakeet-tdt-0.6b-v3 · 0 active`. Then **Save**.
5. Tap the big **mic** button, allow the **microphone** and **notification** permissions, and talk.
   Grey italic text is the live guess; a card appears when you pause. Tap the button again to stop.

Streaming runs in a foreground service (you'll see a notification), so it keeps going with the
screen off. Menu (⋮): copy all text, clear the list.

### The "Voice processing" switch
* **Off (default):** raw microphone. Use this to transcribe **sound that plays from the phone
  itself** (videos, music) or far-away sources. WebRTC's echo canceller would otherwise remove
  exactly that sound as "echo".
* **On:** echo cancellation + noise suppression. Use it when you **speak into the phone**,
  especially in noisy places.

---

## Troubleshooting

| Symptom | Check |
|---|---|
| *Test connection* fails | TCP port blocked → provider firewall / `--open-firewall`; wrong URL; `systemctl status sstreamer` |
| "Wrong token" | The token in the app must match `/opt/sstreamer/.env` exactly (no spaces) |
| Stuck on *Connecting…* then disconnects | UDP is blocked → allow inbound UDP on the server/provider firewall |
| Connected, but no text | Listen to the newest `.wav` in `transcripts/`; look at `journalctl -u sstreamer \| grep "input level"` (a very low `rms` or `vad speech 0%` means the phone sends silence/too quiet). Try the *Voice processing* switch the other way |
| Text appears late | Normal: the final text arrives after a ~0.6 s pause; grey "partial" text is the live guess |
| Whisper is very slow | Expected on a small CPU; use `parakeet` |
| Installer fails to download models | Check outbound access to `github.com`; re-run it, it resumes where it stopped |

Test the server without a phone (from the server or any machine with the Python packages):

```bash
cd /opt/sstreamer && .venv/bin/python scripts/test_client.py http://127.0.0.1:8080 "$(cut -d= -f2 .env)" some.wav
```
Add a second or two of silence at the end of the file: finals are emitted when the VAD hears a pause.

## Security notes
* The audio is always encrypted (DTLS-SRTP). The signaling request, which carries the token, is
  plain `http://` unless you put the server behind an HTTPS reverse proxy (Caddy/nginx) and use an
  `https://` URL in the app — recommended if you use this over untrusted networks.
* Anyone who has the token can use your server and its CPU; keep it private. The token and the
  recordings are never committed to git.
