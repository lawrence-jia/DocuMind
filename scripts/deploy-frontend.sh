#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
npm --prefix frontend run build
export NGINX_IMAGE
NGINX_IMAGE=$(python3 -I -c 'import json,sys;print(json.load(open(sys.argv[1]))["nginx"])' docker/images.lock.json)
docker compose -f docker/frontend/docker-compose.yml up -d --build --no-deps frontend
