#!/usr/bin/env bash
# Push this checkout to a remote host over SSH and run install.sh there.
# Handy when the server cannot reach your git repository.
# usage: server/deploy/deploy.sh [ssh-host] [install.sh options...]
set -euo pipefail
HOST="${1:-utahserv}"; [ $# -eq 0 ] || shift
cd "$(dirname "$0")/.."
rsync -az --delete --exclude '.venv' --exclude '__pycache__' --exclude 'models' ./ "$HOST:/tmp/sstreamer-src/"
ssh "$HOST" "bash /tmp/sstreamer-src/install.sh --no-pull $*"
