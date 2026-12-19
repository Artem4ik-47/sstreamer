#!/usr/bin/env bash
# Optional helper for the author's setup: copy this checkout to /opt/sstreamer on an SSH host,
# run install.sh there as the service user and restart the service.
# Not needed for a normal installation - see README.md.
# usage: server/deploy/deploy.sh [ssh-host] [install.sh options...]
set -euo pipefail
HOST="${1:-utahserv}"; [ $# -eq 0 ] || shift
DIR=/opt/sstreamer
USER_=sstreamer
cd "$(dirname "$0")/.."
rsync -az --delete \
  --exclude '/.venv' --exclude '/python' --exclude '/models' --exclude '/transcripts' \
  --exclude '/.cache' --exclude '/.env' --exclude '/config.toml' --exclude '__pycache__' \
  ./ "$HOST:$DIR/"
ssh "$HOST" "chown -R $USER_:$USER_ $DIR && cd $DIR && runuser -u $USER_ -- env PATH=/usr/local/bin:\$PATH bash install.sh $* && systemctl restart sstreamer"
