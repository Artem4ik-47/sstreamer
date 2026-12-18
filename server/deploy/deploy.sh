#!/usr/bin/env bash
# Deploy the server to the VPS (default host alias: utahserv) and (re)start it.
# usage: deploy/deploy.sh [ssh-host]
set -euo pipefail
HOST="${1:-utahserv}"
DIR=/opt/sstreamer
cd "$(dirname "$0")/.."

rsync -az --delete \
  --exclude '.venv' --exclude '/python' --exclude 'models' --exclude 'transcripts' --exclude '.env' \
  --exclude '__pycache__' --exclude 'config.toml' \
  ./ "$HOST:$DIR/"
# config.toml: only copy on first deploy so a changed backend/token survives
ssh "$HOST" "test -f $DIR/config.toml" || rsync -a config.toml "$HOST:$DIR/config.toml"

ssh "$HOST" bash -s <<REMOTE
set -euo pipefail
cd $DIR
command -v bzip2 >/dev/null 2>&1 || dnf install -y bzip2
id sstreamer >/dev/null 2>&1 || useradd --system --home $DIR --shell /usr/sbin/nologin sstreamer
command -v uv >/dev/null 2>&1 || export PATH="\$HOME/.local/bin:\$PATH"
command -v uv >/dev/null 2>&1 || { curl -LsSf https://astral.sh/uv/install.sh | sh; export PATH="\$HOME/.local/bin:\$PATH"; }
export UV_PYTHON_INSTALL_DIR=/opt/sstreamer/python
[ -d .venv ] || uv venv --python 3.12 .venv
uv pip install --python .venv/bin/python -e ".[whisper]"
bash scripts/download_models.sh
if [ ! -f .env ]; then
  echo "SSTREAMER_TOKEN=\$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)" > .env
  chmod 600 .env
fi
mkdir -p transcripts
chown -R sstreamer:sstreamer $DIR
cp deploy/sstreamer.service /etc/systemd/system/sstreamer.service
systemctl daemon-reload
systemctl enable sstreamer
systemctl restart sstreamer
sleep 3
systemctl --no-pager --lines=15 status sstreamer || true
REMOTE
echo
echo "token: ssh $HOST cat $DIR/.env"
