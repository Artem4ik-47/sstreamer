#!/usr/bin/env bash
# sstreamer server installer / updater.
#
# First run  : installs everything (packages, Python env, models, systemd service).
# Later runs : pull the latest code (if run from a git checkout), refresh the Python
#              packages, download new model versions if the upstream files changed,
#              and restart the service only if something actually changed.
#
# Run as root on the server:   sudo bash server/install.sh [options]
#
# Options:
#   --port N         HTTP port for the first install (default 8080)
#   --whisper        also install faster-whisper (needed for asr.backend = "whisper")
#   --upgrade-deps   upgrade all Python packages to their newest versions
#   --open-firewall  open the port in firewalld / ufw (TCP port + UDP 1024-65535 for media)
#   --no-pull        do not run `git pull` before installing
#   --no-service     do not create/start the systemd service (containers, testing)
#   -h, --help       show this help
#
# Environment: SSTREAMER_DIR (install dir, default /opt/sstreamer)
set -euo pipefail

APP_DIR="${SSTREAMER_DIR:-/opt/sstreamer}"
APP_USER=sstreamer
SERVICE=sstreamer
PORT=""
WITH_WHISPER=0
UPGRADE=0
OPEN_FW=0
PULL=1
USE_SERVICE=1

SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"   # the server/ directory of the checkout
MODELS_URL=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models
PARAKEET=sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8

log()  { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
ok()   { printf '    \033[32m%s\033[0m\n' "$*"; }
warn() { printf '\033[1;33m!!\033[0m  %s\n' "$*" >&2; }
die()  { printf '\033[1;31mERROR:\033[0m %s\n' "$*" >&2; exit 1; }

ORIG_ARGS=("$@")
while [ $# -gt 0 ]; do
  case "$1" in
    --port) PORT="${2:?--port needs a number}"; shift 2 ;;
    --whisper) WITH_WHISPER=1; shift ;;
    --upgrade-deps) UPGRADE=1; shift ;;
    --open-firewall) OPEN_FW=1; shift ;;
    --no-pull) PULL=0; shift ;;
    --no-service) USE_SERVICE=0; shift ;;
    -h|--help) sed -n '2,22p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option: $1 (try --help)" ;;
  esac
done

[ "$(id -u)" -eq 0 ] || die "run as root (sudo bash $0)"
if [ "$USE_SERVICE" -eq 1 ]; then
  command -v systemctl >/dev/null 2>&1 || die "systemd is required (or use --no-service)"
fi

CODE_CHANGED=0
MODEL_CHANGED=0
FIRST_INSTALL=0
[ -f "$APP_DIR/.env" ] || FIRST_INSTALL=1

# ---------------------------------------------------------------- 1. git pull
if [ "$PULL" -eq 1 ] && command -v git >/dev/null 2>&1 && git -C "$SRC" rev-parse --show-toplevel >/dev/null 2>&1; then
  log "Updating the checkout (git pull)"
  before="$(sha256sum "${BASH_SOURCE[0]}" | cut -d' ' -f1)"
  git -C "$SRC" pull --ff-only || warn "git pull failed - continuing with the current checkout"
  after="$(sha256sum "${BASH_SOURCE[0]}" | cut -d' ' -f1)"
  if [ "$before" != "$after" ]; then
    ok "installer itself was updated - restarting it"
    exec bash "${BASH_SOURCE[0]}" --no-pull "${ORIG_ARGS[@]}"
  fi
fi

# ---------------------------------------------------------------- 2. packages
log "Checking system packages"
missing=()
for c in curl rsync tar bzip2; do command -v "$c" >/dev/null 2>&1 || missing+=("$c"); done
if [ "${#missing[@]}" -gt 0 ]; then
  if command -v dnf >/dev/null 2>&1; then dnf install -y "${missing[@]}"
  elif command -v apt-get >/dev/null 2>&1; then apt-get update -qq && apt-get install -y "${missing[@]}" ca-certificates
  elif command -v yum >/dev/null 2>&1; then yum install -y "${missing[@]}"
  else die "please install: ${missing[*]}"; fi
fi
ok "ok"

# ---------------------------------------------------------------- 3. uv
if ! command -v uv >/dev/null 2>&1 && [ ! -x /usr/local/bin/uv ]; then
  log "Installing uv (Python package manager)"
  curl -LsSf https://astral.sh/uv/install.sh | env UV_UNMANAGED_INSTALL=/usr/local/bin sh
fi
UV="$(command -v uv || echo /usr/local/bin/uv)"

# ---------------------------------------------------------------- 4. user + code
log "Installing code into $APP_DIR"
id "$APP_USER" >/dev/null 2>&1 || useradd --system --home-dir "$APP_DIR" --shell /usr/sbin/nologin "$APP_USER"
mkdir -p "$APP_DIR"
changes="$(rsync -ai --delete \
  --exclude '/.venv' --exclude '/python' --exclude '/models' --exclude '/transcripts' \
  --exclude '/.cache' --exclude '/.env' --exclude '/config.toml' --exclude '__pycache__' \
  "$SRC/" "$APP_DIR/" | grep -c '^[<>]f' || true)"
if [ "$changes" -gt 0 ]; then CODE_CHANGED=1; ok "$changes file(s) updated"; else ok "code is up to date"; fi
# the config template is always refreshed as config.example.toml; the live config is never overwritten
cp "$SRC/config.toml" "$APP_DIR/config.example.toml"

if [ ! -f "$APP_DIR/config.toml" ]; then
  cp "$SRC/config.toml" "$APP_DIR/config.toml"
  [ -z "$PORT" ] || sed -i "s/^port = .*/port = $PORT/" "$APP_DIR/config.toml"
  threads="$(nproc)"; [ "$threads" -le 8 ] || threads=8
  sed -i "s/^num_threads = .*/num_threads = $threads/" "$APP_DIR/config.toml"
  ok "created config.toml"
elif [ -n "$PORT" ]; then
  sed -i "s/^port = .*/port = $PORT/" "$APP_DIR/config.toml"
fi
if [ ! -f "$APP_DIR/.env" ]; then
  echo "SSTREAMER_TOKEN=$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)" > "$APP_DIR/.env"
  chmod 600 "$APP_DIR/.env"
  ok "generated an access token (.env)"
fi
mkdir -p "$APP_DIR/transcripts" "$APP_DIR/models/.meta"

# ---------------------------------------------------------------- 5. python env
BACKEND="$(awk -F'"' '/^backend *=/{print $2; exit}' "$APP_DIR/config.toml")"
EXTRA=""
if [ "$WITH_WHISPER" -eq 1 ] || [ "$BACKEND" = "whisper" ]; then EXTRA="[whisper]"; fi
log "Setting up the Python environment ${EXTRA:+(with faster-whisper)}"
export UV_PYTHON_INSTALL_DIR="$APP_DIR/python"
cd "$APP_DIR"
[ -x .venv/bin/python ] || "$UV" venv --python 3.12 .venv
up=(); [ "$UPGRADE" -eq 0 ] || up=(--upgrade)
"$UV" pip install --quiet --python .venv/bin/python "${up[@]}" -e ".$EXTRA"
ok "dependencies installed"

cfg() {  # cfg section key  -> value from config.toml
  .venv/bin/python - "$APP_DIR/config.toml" "$1" "$2" <<'PY'
import sys, tomllib
d = tomllib.load(open(sys.argv[1], "rb"))
for k in sys.argv[2].split("."):
    d = d.get(k, {})
print(d.get(sys.argv[3], "") if isinstance(d, dict) else "")
PY
}

# ---------------------------------------------------------------- 6. models
# remote_sig URL -> "etag|length" of the file currently published at URL
remote_sig() {
  curl -fsSIL --retry 3 -m 30 "$1" | tr -d '\r' \
    | awk 'tolower($1)=="etag:"{e=$2} tolower($1)=="content-length:"{l=$2} END{print e "|" l}'
}

# sync_asset NAME URL KIND(file|tar) TARGET
#   Downloads when TARGET is missing or the published file changed. Sets MODEL_CHANGED=1 if so.
sync_asset() {
  local name="$1" url="$2" kind="$3" target="$4" meta="$APP_DIR/models/.meta/$1" sig old tmp
  if ! sig="$(remote_sig "$url")" || [ -z "$sig" ] || [ "$sig" = "|" ]; then
    [ -e "$target" ] && { warn "$name: cannot check for updates (offline?) - keeping the installed copy"; return 0; }
    die "$name: cannot reach $url"
  fi
  old="$(cat "$meta" 2>/dev/null || true)"
  if [ -e "$target" ] && [ "$sig" = "$old" ]; then ok "$name: up to date"; return 0; fi
  [ -e "$target" ] && log "$name: new version available - downloading" || log "$name: downloading"
  tmp="$(mktemp -d "$APP_DIR/models/.tmp.XXXXXX")"
  if [ "$kind" = "tar" ]; then
    curl -fL --retry 3 --progress-bar -o "$tmp/a.tar.bz2" "$url"
    tar -xjf "$tmp/a.tar.bz2" -C "$tmp" --no-same-owner
    rm -f "$tmp/a.tar.bz2"
    rm -rf "$target"; mv "$tmp/$(basename "$target")" "$target"
  else
    curl -fL --retry 3 --progress-bar -o "$tmp/f" "$url"
    mv -f "$tmp/f" "$target"
  fi
  rm -rf "$tmp"
  echo "$sig" > "$meta"
  MODEL_CHANGED=1
  ok "$name: installed"
}

log "Checking speech models"
sync_asset silero-vad "$MODELS_URL/silero_vad.onnx" file "$APP_DIR/models/silero_vad.onnx"
sync_asset parakeet-tdt-v3 "$MODELS_URL/$PARAKEET.tar.bz2" tar "$APP_DIR/models/$PARAKEET"

if [ "$BACKEND" = "whisper" ] || [ "$WITH_WHISPER" -eq 1 ]; then
  wmodel="$(cfg asr.whisper model)"; wmodel="${wmodel:-large-v3-turbo}"
  log "Checking the Whisper model ($wmodel)"
  chown -R "$APP_USER:$APP_USER" "$APP_DIR/.cache" 2>/dev/null || true
  b="$(du -sb "$APP_DIR/.cache" 2>/dev/null | cut -f1 || echo 0)"
  runuser -u "$APP_USER" -- env HOME="$APP_DIR" "$APP_DIR/.venv/bin/python" -c \
    "from faster_whisper.utils import download_model as d; print(d('$wmodel'))" >/dev/null \
    || warn "could not check the Whisper model"
  a="$(du -sb "$APP_DIR/.cache" 2>/dev/null | cut -f1 || echo 0)"
  if [ "${b:-0}" != "${a:-0}" ]; then MODEL_CHANGED=1; ok "Whisper model updated"; else ok "Whisper model: up to date"; fi
fi

chown -R "$APP_USER:$APP_USER" "$APP_DIR"
chmod 600 "$APP_DIR/.env"

# ---------------------------------------------------------------- 7. service
PORT="$(cfg server port)"; PORT="${PORT:-8080}"
if [ "$USE_SERVICE" -eq 1 ]; then
  log "Configuring the systemd service"
  unit=/etc/systemd/system/$SERVICE.service
  sed "s|/opt/sstreamer|$APP_DIR|g" "$SRC/deploy/sstreamer.service" > "$unit.new"
  if ! cmp -s "$unit" "$unit.new"; then mv "$unit.new" "$unit"; systemctl daemon-reload; CODE_CHANGED=1; else rm -f "$unit.new"; fi
  systemctl enable "$SERVICE" >/dev/null 2>&1
  if [ "$CODE_CHANGED" -eq 1 ] || [ "$MODEL_CHANGED" -eq 1 ] || ! systemctl is-active --quiet "$SERVICE"; then
    systemctl restart "$SERVICE"; ok "service (re)started"
  else
    ok "service already running, nothing changed"
  fi
fi

# ---------------------------------------------------------------- 8. firewall
if [ "$OPEN_FW" -eq 1 ]; then
  if command -v firewall-cmd >/dev/null 2>&1 && systemctl is-active --quiet firewalld; then
    firewall-cmd --quiet --permanent --add-port="$PORT/tcp" --add-port=1024-65535/udp && firewall-cmd --quiet --reload
    ok "firewalld: opened tcp/$PORT and udp/1024-65535"
  elif command -v ufw >/dev/null 2>&1 && ufw status | grep -q "Status: active"; then
    ufw allow "$PORT/tcp" >/dev/null && ufw allow 1024:65535/udp >/dev/null
    ok "ufw: opened tcp/$PORT and udp/1024-65535"
  else
    warn "no active firewalld/ufw found - nothing to open here"
  fi
fi

# ---------------------------------------------------------------- 9. health check
if [ "$USE_SERVICE" -eq 1 ]; then
  log "Waiting for the server to come up"
  up_ok=0
  for _ in $(seq 1 60); do
    if curl -fsS -m 3 "http://127.0.0.1:$PORT/health" >/tmp/sstreamer-health.$$ 2>/dev/null; then up_ok=1; break; fi
    sleep 2
  done
  if [ "$up_ok" -eq 1 ]; then ok "$(cat /tmp/sstreamer-health.$$)"; rm -f /tmp/sstreamer-health.$$
  else die "server did not answer on port $PORT - see: journalctl -u $SERVICE -n 50"; fi
fi

IP="$(curl -4 -fsS -m 5 https://ifconfig.me 2>/dev/null || hostname -I 2>/dev/null | awk '{print $1}')"
echo
echo "Done."
echo "  Server URL : http://${IP:-<server-ip>}:$PORT"
echo "  Token      : $(sed 's/^SSTREAMER_TOKEN=//' "$APP_DIR/.env")   (file: $APP_DIR/.env)"
echo "  ASR backend: ${BACKEND:-parakeet}   (change it in $APP_DIR/config.toml, then: systemctl restart $SERVICE)"
echo "  Logs       : journalctl -u $SERVICE -f"
if [ "$FIRST_INSTALL" -eq 1 ]; then
  echo
  echo "Make sure TCP $PORT and UDP (any high port) are reachable from the internet -"
  echo "check your provider's firewall, or re-run with --open-firewall for the local one."
fi
