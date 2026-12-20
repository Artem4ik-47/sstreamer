# sstreamer

Stream your phone's microphone to **your own server** over **WebRTC** and get a live transcript
back, using a **local** speech-recognition model (no cloud speech API, no GPU needed).

```
Android app (Kotlin, Compose, Material 3)          Server (Python, aiortc)
 mic → WebRTC Opus ──────── SRTP/UDP ────────────▶ resample 16 kHz → Silero VAD → ASR model
 POST /offer (SDP + token) ─ HTTP :8080 ─────────▶ SDP answer
 live text ◀──────── data channel "transcript" ─── {"type":"partial"|"final", ...}
                                                    └▶ transcripts/<time>_<session>.{wav,jsonl,<model>.txt}
```

* **Two models, chosen in the app** (Parakeet, Whisper, or both at once):
  * **Parakeet-TDT 0.6B v3** — Russian, English and 23 more European languages. Very fast
    (about 20× faster than real time), gives live partial text, never invents text on silence, but
    makes more mistakes on difficult audio.
  * **Whisper `large-v3-turbo`** (faster-whisper) — noticeably more accurate on noisy/far-field
    recordings such as lectures, but slower: about 10 s of decoding per utterance, so its text
    arrives a few seconds after Parakeet's.
  * **Both:** every utterance gets one card with the Parakeet and Whisper results stacked, so you
    can compare them.
* **Silero VAD** cuts the stream into utterances; only speech reaches the model.
* **Saved on the server:** the full audio (`.wav`), plus one transcript per model (`.parakeet.txt`,
  `.whisper.txt`) and a combined `.jsonl`.

---

## 1. Install the server

The installer (`server/install.sh`) only does the parts that work the same everywhere: it sets
the app up **in the folder it lives in** (Python environment, config, access token, models).
Everything that depends on your distribution or provider (packages, firewall, users, systemd) is
done by hand in the steps below.

### Prerequisites

* A Linux server with a **public IP**, no GPU. Sizing: Parakeet alone needs ~1.5 GB RAM, ~2 GB
  disk and 4+ cores; with Whisper add ~2.5 GB RAM, ~2 GB disk and 16 cores. The default config loads
  both models; on a server with fewer than 16 cores the installer enables Parakeet only. Tested on
  Fedora 44 with 48 vCPU / 31 GB RAM (Parakeet alone also ran fine on 12 vCPU / 15 GB).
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
sudo restorecon -R /opt/sstreamer      # SELinux systems only (Fedora, RHEL...); skip if `getenforce` fails or says Disabled
cd /opt/sstreamer/repo/server
sudo -u sstreamer env PATH=/usr/local/bin:/usr/bin:/bin bash install.sh
```

(For a quick try you can skip the user and run everything as yourself in any folder:
`git clone … && cd sstreamer/server && bash install.sh`.)

The installer:

1. creates the Python environment `.venv` and installs the dependencies;
2. creates `config.toml` from `config.example.toml`;
3. generates a random access token in `.env` and **prints it once** — write it down;
4. downloads the speech models (≈ 0.65 GB for Parakeet and the voice detector, plus ≈ 1.6 GB for
   Whisper; the whole installation is about 3.2 GB with Python and the dependencies).

Options: `--port 9000` (HTTP port, default 8080), `--whisper` (also install faster-whisper, see
below), `--upgrade-deps` (upgrade all Python packages), `--help`.

### Step 2 – try it by hand

```bash
cd /opt/sstreamer/repo/server
sudo -u sstreamer bash -c 'set -a; . ./.env; set +a; exec .venv/bin/python -m sstreamer'
```

In a second terminal: `curl http://127.0.0.1:8080/health` should return
`{"status": "ok", "models": ["parakeet", "whisper"], ...}`. Stop it with Ctrl+C.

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
cd /opt/sstreamer/repo && sudo -u sstreamer git pull
cd server && sudo -u sstreamer env PATH=/usr/local/bin:/usr/bin:/bin bash install.sh
sudo systemctl restart sstreamer
```

Running `install.sh` again refreshes the dependencies and **checks the model files against the
upstream copies**: the Parakeet model and Silero VAD are re-downloaded only if the published file
changed, and the Whisper model is refreshed from Hugging Face when `whisper` is in `asr.enabled`.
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
enabled = ["parakeet", "whisper"]   # models loaded at startup (the app picks per session)
default_models = ["parakeet"]       # used by clients that don't choose
normalize = true            # boost quiet speech before recognition
[asr.parakeet]
num_threads = 12            # CPU threads per decode
[asr.whisper]
num_threads = 16
beam_size = 5
[vad]
threshold = 0.35            # lower = more sensitive, higher = fewer false triggers
[stream]
partial_interval = 1.0      # seconds between live "partial" results, 0 = off
[recording]
enabled = true              # save the full audio as .wav
```

**Models and threads:** `enabled` lists the models the server loads (remove `"whisper"` to save
RAM/CPU; if you add it later, run `install.sh` again so it installs faster-whisper and downloads the
model). Each model has its own worker, so Parakeet and Whisper decode in parallel and a slow Whisper
never delays Parakeet. The thread counts were measured on a 48 vCPU server (15 s segments):
Parakeet needed 47 s with 8 threads, 41 s with 12 and 38 s with 16 for the same audio, so 12 is the
sweet spot; Whisper needed 244 s with 8 threads and 173 s with 16. On a smaller server lower these
numbers so that Parakeet threads + Whisper threads ≤ your core count.
Whisper's hallucination guards (VAD filter, no `condition_on_previous_text`, probability
thresholds, a phantom-phrase filter) are enabled and configurable under `[asr.whisper]` and
`asr.phantom_phrases`.

### Where the results are
In `server/transcripts/`, these files are written per streaming session, named
`<YYYYMMDD_HHMMSS>_<session-id>`:

* `.parakeet.txt`, `.whisper.txt` — one recognized utterance per line, one file per model used;
* `.jsonl` — every result of every model with `model`, `seg` (utterance number, the same for both
  models), `lang`, `start`/`end` seconds from the session start and a Unix `ts`;
* `.wav` — the full received audio, 16 kHz mono (~115 MB per hour). Nothing is deleted
  automatically. The app's Play/Download buttons fetch chunks from it with
  `GET /audio/<session>?start=<s>&end=<s>` (needs the `Authorization: Bearer <token>` header).

The app also uses these endpoints (all with the `Authorization: Bearer <token>` header):
`GET /sessions` (list, with the device `name`), `GET /sessions/<id>` (transcript), `GET /audio/<id>`
(whole WAV, without `start`/`end`) and `DELETE /sessions/<id>` (409 while the session is recording).
`GET /sessions/<id>/watch` streams a session read-only for the PC app (below): one JSON message per
line, first `hello`, then the results so far, then live `segment`/`partial`/`final` messages, and
`done` at the end (a finished session is replayed). The device name is stored next to the session in
`<time>_<id>.meta.json`.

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
   Optionally set a **Device name** (default: the phone's model). It shows in the Recordings list
   and to PCs that watch this phone, which helps when several phones record at the same time.
4. Tap **Test connection** — it should say `Connected: parakeet + whisper · 0 active`.
5. Choose the **Recognition model**: **Parakeet** (fast, live text), **Whisper** (more accurate,
   slower) or **Both** (each utterance shows both results). Options the server doesn't have are
   greyed out. Then **Save**. You can change this before every recording.
6. Tap the big **mic** button, allow the **microphone** and **notification** permissions, and talk.
   Grey italic text is Parakeet's live guess; a card appears when you pause, and Whisper's text
   fills in under "Transcribing…" a few seconds later. Tap the button again to stop: the microphone
   is released at once, and the status shows **Finishing…** while the server completes the
   utterances it is still decoding (Whisper can need 10-20 s per utterance), so their text still
   appears. Tap the button once more to stop immediately (anything unfinished stays saved on the
   server and can be read in the Recordings tab); the app also gives up after 3 minutes.

Streaming runs in a foreground service (you'll see a notification), so it keeps going with the
screen off. The menu (⋮) copies all text or clears the list. The app version (shown at the bottom
of the settings sheet) is `0.2.<number of git commits>`, so it rises with every update you build.

### Listening to and saving a chunk
Every card has two small buttons on the right:

* **Play** — fetches that chunk's audio from the server and plays it (tap again to stop; starting
  another chunk stops the first). Chunks you have played before are cached on the phone.
* **Download** — saves the chunk as a WAV file in **Downloads/sstreamer/** (on Android 8–9 in the
  app's own downloads folder; the message tells you the path).

The audio is cut from the session recording on the server, so it needs `[recording] enabled = true`
(the buttons are hidden when recording is off). The file is the **16 kHz mono WAV exactly as the
server received it**, with ~0.15 s of padding on each side. Note that playing a chunk through the
phone's speaker while it is still streaming is picked up by the microphone and ends up in the live
recording and transcript.

### The Recordings tab and downloading a whole session
The bottom bar has two tabs: **Live** and **Recordings**.

* **Recordings** lists every session stored on the server you set up (newest first): date and time,
  length, size, models, number of chunks and the first line of text. Pull down or tap ⟳ to refresh.
  The session that is recording right now has a red **LIVE** badge.
* **Select several:** long-press a session to start selecting, then tap others to add or remove
  them (tap ✕ or press Back to cancel). The top bar then offers **select all**, **download** and
  **delete** for the whole selection. Selected sessions are downloaded one after another into
  Downloads/sstreamer/ (sessions without audio are skipped), and the delete asks for one
  confirmation for all of them. A session that is still recording can't be deleted.
* **Tap a session** to read its whole transcript (one card per chunk, with the same Play and
  Download buttons as on the Live tab). The top bar has refresh, **copy text**, **download whole
  audio** and **delete**.
* **Download** (on a card or in the detail view) saves the whole session as one WAV file in
  **Downloads/sstreamer/**, with a progress ring. It is the 16 kHz mono recording as received,
  about **115 MB per hour**. The download continues if you switch tabs.
* **Delete** asks for confirmation and then removes the session's audio and transcripts from the
  server **for good**. A session that is still recording cannot be deleted.
* On the **Live** tab a **download icon in the top bar** saves the whole audio of the current session
  (while recording: everything recorded so far) or of the last one after you stop. It appears once
  the server has sent the first chunk.

Both need `[recording] enabled = true` for audio (transcripts are listed either way). Update the
server (see "Update") before using the new app, otherwise the tab says the server is too old.

### The "Voice processing" switch
* **Off (default):** raw microphone. Use this to transcribe **sound that plays from the phone
  itself** (videos, music) or far-away sources. WebRTC's echo canceller would otherwise remove
  exactly that sound as "echo".
* **On:** echo cancellation + noise suppression. Use it when you **speak into the phone**,
  especially in noisy places.

---

## 3. Watch a phone from your PC (terminal app)

`sstreamer-tui` (folder `client/`) is a small terminal app for your computer. It lists the
sessions on the server, **live ones first**, and shows the text of the one you pick, live and
**read-only**: it only reads, sends no audio, runs no recognition and can't disturb the phone. Any
number of PCs can watch the same phone, and it also replays finished sessions.

Install (needs Python 3.10 or newer; this is the PC, not the server):

```bash
cd sstreamer/client
python3 -m venv .venv
.venv/bin/pip install .
.venv/bin/sstreamer-tui http://SERVER_IP:8080 --token YOUR_TOKEN
```

After the first successful connection the address and token are remembered in
`~/.config/sstreamer-tui.toml` (readable by you only), so next time just run `.venv/bin/sstreamer-tui`
(or put the venv's `bin` folder on your `PATH`). `SSTREAMER_URL` / `SSTREAMER_TOKEN` environment
variables work too, and with nothing configured the app asks for them. To update it later:
`git pull` and `.venv/bin/pip install .` again.

| Screen | Keys |
|---|---|
| **Sessions** (refreshes every 3 s; `●` = recording now, with the device name) | `↑` `↓` choose, `Enter` open, `r` refresh, `c` change server, `q` quit |
| **Watching** (backlog first, then live; each chunk shows every model's text, the grey line at the bottom is Parakeet's live guess) | `Esc` / `b` back, `c` copy all text, `s` save a `.txt` in the current folder, `f` follow on/off, `r` reconnect, `q` quit |

The server must be updated first (`/sessions/<id>/watch`, see "Update"). The token travels over plain
`http://` like in the phone app (see "Security notes").

---

## Troubleshooting

| Symptom | Check |
|---|---|
| *Test connection* fails | TCP port blocked → provider/server firewall (step 3); wrong URL; `systemctl status sstreamer` |
| "Wrong token" | The token in the app must match `server/.env` exactly (no spaces) |
| Stuck on *Connecting…* then disconnects | UDP is blocked → allow inbound UDP on the server and provider firewall (step 3) |
| Connected, but no text | Listen to the newest `.wav` in `server/transcripts/`; look at `journalctl -u sstreamer \| grep "input level"` (a very low `rms` or `vad speech 0%` means the phone sends silence/too quiet). Try the *Voice processing* switch the other way |
| Text appears late | Normal: the final text arrives after a ~0.6 s pause; grey "partial" text is the live guess |
| Whisper text arrives late | Normal: Whisper needs ~10 s per utterance even on 16 threads. Use Parakeet for live reading and Whisper for accuracy, or re-read the saved `.whisper.txt` afterwards |
| Installer fails to download models | Check outbound access to `github.com`; just run it again |
| Service fails with `status=203/EXEC`, or *Permission denied* when it writes `transcripts/` (the app says "Server error 500") | SELinux: install under `/opt`, not `/home`; run `sudo restorecon -R /opt/sstreamer` (a freshly created home folder can give the cloned files a wrong label) and restart the service; make sure the service user owns the folder. `journalctl \| grep avc` shows the denials |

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
