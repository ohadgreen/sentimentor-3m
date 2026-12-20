#!/usr/bin/env bash
# Deploys the latest origin/main on this server.
#
# Run by GitHub Actions over SSH (forced command in /root/.ssh/authorized_keys, see DEPLOY.md),
# or by hand on the server:   bash /opt/sentimentor/deploy/deploy.sh
#
# Everything lives in functions and the last line calls main and exits, so bash has parsed
# the whole file before `git checkout` below replaces it with the new version.

set -euo pipefail

APP_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)"
COMPOSE=(docker compose -f "$APP_DIR/docker-compose.prod.yml")
HEALTH_TIMEOUT_SECONDS=240

log() { echo "[deploy $(date -u +%H:%M:%S)] $*"; }

wait_healthy() {
  local svc id status deadline=$((SECONDS + HEALTH_TIMEOUT_SECONDS))
  for svc in "$@"; do
    while true; do
      id="$("${COMPOSE[@]}" ps -q "$svc")"
      status="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null || echo missing)"
      if [[ "$status" == "healthy" ]]; then
        log "$svc is healthy"
        break
      fi
      if (( SECONDS >= deadline )); then
        log "ERROR: $svc is '$status' after ${HEALTH_TIMEOUT_SECONDS}s. Last log lines:"
        "${COMPOSE[@]}" logs --tail=60 "$svc" || true
        return 1
      fi
      sleep 5
    done
  done
}

main() {
  cd "$APP_DIR"

  # One deploy at a time; a second one waits up to 15 minutes for the first.
  exec 9>/tmp/sentimentor-deploy.lock
  flock -w 900 9 || { log "ERROR: another deploy is still running"; exit 1; }

  log "Fetching origin/main"
  git fetch --quiet origin main
  # Untracked files (.env) are left alone; tracked files are forced to match main.
  git checkout --quiet -f -B main origin/main
  log "Deploying $(git log -1 --format='%h %s')"

  # Builds first; if the build fails, the running containers are left untouched.
  "${COMPOSE[@]}" up -d --build --remove-orphans

  wait_healthy handler aiworker

  docker image prune -f >/dev/null
  log "Done"
}

main "$@"; exit
