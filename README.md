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

The installer (`server/install.sh`) only does the parts that work the same everywhere: it sets
the app up **in the folder it lives in** (Python environment, config, access token, models).
Everything that depends on your distribution or provider (packages, firewall, users, systemd) is
done by hand in the steps below.

### Prerequisites

* A Linux server with a **public IP**, **≥ 4 GB RAM** (Parakeet uses ~1.1 GB, Whisper about
  2 GB), ~2 GB free disk (+ ~2 GB if you add Whisper) and a few CPU cores. No GPU needed.
  Tested on Fedora 44 (12 vCPU).
* Outbound internet on the server: GitHub (code and models), PyPI, and Hugging Face for Whisper.
* These programs: **`git`, `curl`, `tar`, `bzip2`** and **[`uv`](https://docs.astral.sh/uv/)**.
  `uv` downloads the right Python (3.12) by itself, so you don't need to install Python.

Install the first four with your package manager, for example:

```bash
sudo dnf install -y git curl tar bzip2          # Fedora / RHEL / Rocky / Alma
sudo apt-get install -y git curl tar bzip2      # Debian / Ubuntu
```

Install `uv` system-wide (so a service user can use it too):

```bash
curl -LsSf https://astral.sh/uv/install.sh | sudo env UV_UNMANAGED_INSTALL=/usr/local/bin sh
uv --version
```

### Step 1 – get the code and run the installer

Pick a folder for the app (here `/opt/sstreamer`) and a user to run it. On SELinux systems
(Fedora, RHEL) keep it under `/opt`, not `/home`, or the service may be refused execution.

```bash
sudo useradd --system --create-home --home-dir /opt/sstreamer --shell /usr/sbin/nologin sstreamer
sudo -u sstreamer git clone https://github.com/Artem4ik-47/sstreamer.git /opt/sstreamer/repo
cd /opt/sstreamer/repo/server
sudo -u sstreamer env PATH=/usr/local/bin:/usr/bin:/bin bash install.sh
```

(For a quick try you can skip the user and run everything as yourself in any folder:
`git clone … && cd sstreamer/server && bash install.sh`.)

The installer:

1. creates the Python environment `.venv` and installs the dependencies;
2. creates `config.toml` from `config.example.toml`;
3. generates a random access token in `.env` and **prints it once** — write it down;
4. downloads the speech models (≈ 0.5 GB).

Options: `--port 9000` (HTTP port, default 8080), `--whisper` (also install faster-whisper, see
below), `--upgrade-deps` (upgrade all Python packages), `--help`.

### Step 2 – try it by hand

```bash
cd /opt/sstreamer/repo/server
sudo -u sstreamer bash -c 'set -a; . ./.env; set +a; exec .venv/bin/python -m sstreamer'
```

In a second terminal: `curl http://127.0.0.1:8080/health` should return
`{"status": "ok", "backend": "parakeet-tdt-0.6b-v3", ...}`. Stop it with Ctrl+C.

### Step 3 – open the network ports

The phone needs:

* **TCP `8080`** (or your `--port`) — signaling and the health check;
* **UDP, high ports** — the audio itself. WebRTC picks random UDP ports (1024–65535), so allow
  inbound UDP broadly.

Open them in your **provider's firewall / security-group panel** (if it has one) **and** in the
server's own firewall if one is active:

```bash
# firewalld (Fedora, RHEL)
sudo firewall-cmd --permanent --add-port=8080/tcp --add-port=1024-65535/udp && sudo firewall-cmd --reload
# ufw (Ubuntu)
sudo ufw allow 8080/tcp && sudo ufw allow 1024:65535/udp
```

Find the server's public IP in the provider panel or with `curl -4 ifconfig.me`. From your own
computer check: `curl http://SERVER_IP:8080/health` (start the server first, step 2 or 4).

### Step 4 – run it as a service (systemd)

This starts it on boot and restarts it if it crashes. Run from the `server` folder:

```bash
sed -e "s|@DIR@|$PWD|g" -e "s|@USER@|sstreamer|g" deploy/sstreamer.service \
  | sudo tee /etc/systemd/system/sstreamer.service >/dev/null
sudo systemctl daemon-reload
sudo systemctl enable --now sstreamer
systemctl status sstreamer
```

Without systemd, run the command from step 2 in `tmux`/`screen` or with your init system of choice.

### Update (code and models)

```bash
cd /opt/sstreamer/repo
sudo -u sstreamer git pull
cd server && sudo -u sstreamer env PATH=/usr/local/bin:/usr/bin:/bin bash install.sh
sudo systemctl restart sstreamer
```

Running `install.sh` again refreshes the dependencies and **checks the model files against the
upstream copies**: the Parakeet model and Silero VAD are re-downloaded only if the published file
changed, and the Whisper model is refreshed from Hugging Face when that backend is configured.
Your `config.toml`, token, transcripts and recordings are never touched. New default settings
appear in `config.example.toml` — compare it with your `config.toml` after an update.

### Daily operation

| What | Command |
|---|---|
| Status | `systemctl status sstreamer` |
| Stop / start / restart | `sudo systemctl stop\|start\|restart sstreamer` |
| Don't start at boot / start at boot | `sudo systemctl disable --now sstreamer` / `sudo systemctl enable --now sstreamer` |
| Live logs | `journalctl -u sstreamer -f` |
| Show the token | `sudo cat /opt/sstreamer/repo/server/.env` |
| Change the token | edit `.env` in the `server` folder, then restart the service |

### Configuration
`server/config.toml` (restart the service after editing):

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

**Switch the model:** run the installer once with `--whisper`, set `backend = "whisper"`, restart
the service. Set it back to `"parakeet"` to return. Whisper is about 3× slower than real time on
a small CPU, so Parakeet is the practical choice. Whisper's hallucination guards (VAD filter, no
`condition_on_previous_text`, probability thresholds, a phantom-phrase filter) are enabled and
configurable under `[asr.whisper]` and `asr.phantom_phrases`.

### Where the results are
In `server/transcripts/`, three files per streaming session, named
`<YYYYMMDD_HHMMSS>_<session-id>`:

* `.txt` — one recognized utterance per line;
* `.jsonl` — the same with `lang`, `start`/`end` seconds from the session start and a Unix `ts`;
* `.wav` — the full received audio, 16 kHz mono (~115 MB per hour). Nothing is deleted
  automatically.

### Uninstall
```bash
sudo systemctl disable --now sstreamer
sudo rm /etc/systemd/system/sstreamer.service && sudo systemctl daemon-reload
sudo rm -rf /opt/sstreamer && sudo userdel sstreamer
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
3. **Access token:** the token from the installer / `server/.env`.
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
| *Test connection* fails | TCP port blocked → provider/server firewall (step 3); wrong URL; `systemctl status sstreamer` |
| "Wrong token" | The token in the app must match `server/.env` exactly (no spaces) |
| Stuck on *Connecting…* then disconnects | UDP is blocked → allow inbound UDP on the server and provider firewall (step 3) |
| Connected, but no text | Listen to the newest `.wav` in `server/transcripts/`; look at `journalctl -u sstreamer \| grep "input level"` (a very low `rms` or `vad speech 0%` means the phone sends silence/too quiet). Try the *Voice processing* switch the other way |
| Text appears late | Normal: the final text arrives after a ~0.6 s pause; grey "partial" text is the live guess |
| Whisper is very slow | Expected on a small CPU; use `parakeet` |
| Installer fails to download models | Check outbound access to `github.com`; just run it again |
| Service fails with `status=203/EXEC` or *permission denied* | SELinux: install under `/opt`, not `/home`; make sure the service user owns the folder |

Test the server without a phone (from the server or any machine with the Python packages):

```bash
cd server && .venv/bin/python scripts/test_client.py http://127.0.0.1:8080 "$(cut -d= -f2 .env)" some.wav
```
Add a second or two of silence at the end of the file: finals are emitted when the VAD hears a pause.

## Security notes
* The audio is always encrypted (DTLS-SRTP). The signaling request, which carries the token, is
  plain `http://` unless you put the server behind an HTTPS reverse proxy (Caddy/nginx) and use an
  `https://` URL in the app — recommended if you use this over untrusted networks.
* Anyone who has the token can use your server and its CPU; keep it private. The token and the
  recordings are never committed to git.
