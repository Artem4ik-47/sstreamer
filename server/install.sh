#!/usr/bin/env bash
# sstreamer server installer / updater.
#
# Sets the app up IN PLACE, in the directory this script lives in:
#   * creates a Python 3.12 environment (.venv) and installs the dependencies,
#   * creates config.toml (from config.example.toml) and an access token (.env),
#   * downloads the speech models, and on later runs re-downloads a model only when
#     the published file has changed.
# It does not install system packages, touch the firewall, create users or services.
# All of that is described in README.md ("Install the server").
#
# usage: bash install.sh [--port N] [--whisper] [--upgrade-deps]
#   --port N        HTTP port to write into config.toml (default 8080)
#   --whisper       also install faster-whisper (done automatically when "whisper" is in asr.enabled)
#   --upgrade-deps  upgrade all Python packages to their newest versions
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODELS_URL=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models
PARAKEET=sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8
PORT=""
WITH_WHISPER=0
UPGRADE=0

log()  { printf '==> %s\n' "$*"; }
ok()   { printf '    %s\n' "$*"; }
warn() { printf '!!  %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --port) PORT="${2:?--port needs a number}"; shift 2 ;;
    --whisper) WITH_WHISPER=1; shift ;;
    --upgrade-deps) UPGRADE=1; shift ;;
    -h|--help) sed -n '2,17p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown option: $1 (try --help)" ;;
  esac
done

# ---------------------------------------------------------------- prerequisites
missing=()
for c in curl tar bzip2 uv; do command -v "$c" >/dev/null 2>&1 || missing+=("$c"); done
[ "${#missing[@]}" -eq 0 ] || die "missing programs: ${missing[*]} - see 'Prerequisites' in README.md"
cd "$APP_DIR"

# set_key KEY VALUE [SECTION] - replace the first `KEY = ...` line (inside [SECTION] if given) in config.toml
set_key() {
  awk -v k="$1" -v v="$2" -v sec="${3:-}" '
    /^\[/ { cur = substr($0, 2, length($0) - 2) }
    !d && (sec == "" || cur == sec) && $0 ~ "^" k " *=" { print k " = " v; d = 1; next }
    { print }' config.toml > config.toml.tmp
  mv config.toml.tmp config.toml
}

# ---------------------------------------------------------------- config + token
log "Configuration"
if [ ! -f config.toml ]; then
  cp config.example.toml config.toml
  cores="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"
  if [ "$cores" -lt 16 ]; then
    # the template runs Whisper with 16 threads; on a smaller machine only enable Parakeet
    set_key enabled '["parakeet"]' asr
    ok "only $cores CPU cores: enabled Parakeet only (add \"whisper\" to asr.enabled in config.toml to use it)"
  fi
  ok "created config.toml"
fi
[ -z "$PORT" ] || { set_key port "$PORT"; ok "port set to $PORT"; }
NEW_TOKEN=""
if [ ! -f .env ]; then
  NEW_TOKEN="$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)"
  ( umask 077; echo "SSTREAMER_TOKEN=$NEW_TOKEN" > .env )
  ok "generated an access token in .env"
fi
mkdir -p transcripts models/.meta

# ---------------------------------------------------------------- python environment
ENABLED="$(awk '/^\[/{sec=substr($0,2,length($0)-2)} sec=="asr" && /^enabled *=/{print; exit}' config.toml)"
USE_WHISPER=0
case "$ENABLED" in *whisper*) USE_WHISPER=1 ;; esac
[ "$WITH_WHISPER" -eq 0 ] || USE_WHISPER=1
EXTRA=""
if [ "$USE_WHISPER" -eq 1 ]; then EXTRA="[whisper]"; fi
log "Python environment ${EXTRA:+(with faster-whisper)}"
export UV_PYTHON_INSTALL_DIR="$APP_DIR/python"
[ -x .venv/bin/python ] || uv venv --python 3.12 .venv
up=(); [ "$UPGRADE" -eq 0 ] || up=(--upgrade)
uv pip install --quiet --python .venv/bin/python ${up[@]+"${up[@]}"} -e ".$EXTRA"
ok "dependencies installed"

cfg() {  # cfg section key -> value from config.toml
  .venv/bin/python - config.toml "$1" "$2" <<'PY'
import sys, tomllib
d = tomllib.load(open(sys.argv[1], "rb"))
for k in sys.argv[2].split("."):
    d = d.get(k, {})
print(d.get(sys.argv[3], "") if isinstance(d, dict) else "")
PY
}

# ---------------------------------------------------------------- models
remote_sig() {  # "etag|length" of the file currently published at URL
  curl -fsSIL --retry 3 -m 30 "$1" | tr -d '\r' \
    | awk 'tolower($1)=="etag:"{e=$2} tolower($1)=="content-length:"{l=$2} END{print e "|" l}'
}

MODEL_CHANGED=0
# sync_asset NAME URL KIND(file|tar) TARGET - download when TARGET is missing or the upstream file changed
sync_asset() {
  local name="$1" url="$2" kind="$3" target="$4" meta="models/.meta/$1" sig old tmp
  if ! sig="$(remote_sig "$url")" || [ -z "$sig" ] || [ "$sig" = "|" ]; then
    [ -e "$target" ] && { warn "$name: cannot check for updates - keeping the installed copy"; return 0; }
    die "$name: cannot reach $url"
  fi
  old="$(cat "$meta" 2>/dev/null || true)"
  if [ -e "$target" ] && [ "$sig" = "$old" ]; then ok "$name: up to date"; return 0; fi
  if [ -e "$target" ]; then log "$name: new version available, downloading"; else log "$name: downloading"; fi
  tmp="$(mktemp -d models/.tmp.XXXXXX)"
  if [ "$kind" = "tar" ]; then
    curl -fL --retry 3 -o "$tmp/a.tar.bz2" "$url"
    tar -xjf "$tmp/a.tar.bz2" -C "$tmp"
    rm -f "$tmp/a.tar.bz2"
    rm -rf "$target"; mv "$tmp/$(basename "$target")" "$target"
  else
    curl -fL --retry 3 -o "$tmp/f" "$url"
    mv -f "$tmp/f" "$target"
  fi
  rm -rf "$tmp"
  echo "$sig" > "$meta"
  MODEL_CHANGED=1
  ok "$name: installed"
}

log "Speech models"
sync_asset silero-vad "$MODELS_URL/silero_vad.onnx" file models/silero_vad.onnx
sync_asset parakeet-tdt-v3 "$MODELS_URL/$PARAKEET.tar.bz2" tar "models/$PARAKEET"

if [ "$USE_WHISPER" -eq 1 ]; then
  wmodel="$(cfg asr.whisper model)"; wmodel="${wmodel:-large-v3-turbo}"
  log "Whisper model ($wmodel)"
  export HF_HOME="$APP_DIR/.cache/huggingface"
  if snap="$(.venv/bin/python -c "from faster_whisper.utils import download_model as d; print(d('$wmodel'))")"; then
    snap="$(basename "$snap")"
    if [ "$snap" = "$(cat models/.meta/whisper 2>/dev/null || true)" ]; then ok "whisper: up to date"
    else echo "$snap" > models/.meta/whisper; MODEL_CHANGED=1; ok "whisper: installed/updated"; fi
  else
    warn "could not download/check the Whisper model"
  fi
fi

# ---------------------------------------------------------------- done
echo
echo "Done. Installed in $APP_DIR (models: ${ENABLED#*=})."
[ -z "$NEW_TOKEN" ] || echo "Access token (also in $APP_DIR/.env): $NEW_TOKEN"
echo "Run by hand : cd $APP_DIR && set -a && . ./.env && set +a && .venv/bin/python -m sstreamer"
echo "As a service: see README.md. If it already runs as a service, restart it to apply updates."
