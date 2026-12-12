#!/usr/bin/env bash
# Builds and starts (or stops) the Go server for the end-to-end tests.
# Runs on Linux or inside WSL. Usage:
#   server.sh start <repo-root> <port> <enroll-token>
#   server.sh stop
#   server.sh grep <needle>...   # counts needles in the server DB and log
set -euo pipefail
STATE=${TMPDIR:-/tmp}/nookwatch-e2e
GO_BIN=${GO_BIN:-go}

case "${1:-}" in
start)
  ROOT=$2 PORT=$3 ENROLL=$4
  bash "$0" stop || true
  rm -rf "$STATE" && mkdir -p "$STATE"
  (cd "$ROOT/server" && "$GO_BIN" build -o "$STATE/nookwatch" ./cmd/nookwatch)
  NW_HTTP_ADDR=127.0.0.1:$PORT \
  NW_DB_PATH=$STATE/nookwatch.db \
  NW_STATIC_DIR=$ROOT/web/dist \
  NW_ENROLL_TOKEN=$ENROLL \
  NW_PAIRING_TTL_SECONDS=30 \
  NW_TURN_PROVIDER=stun-only \
  NW_STUN_URLS=stun:127.0.0.1:3478 \
    nohup "$STATE/nookwatch" >"$STATE/server.log" 2>&1 &
  echo $! >"$STATE/pid"
  for _ in $(seq 1 50); do
    if curl -fsS "http://127.0.0.1:$PORT/healthz" >/dev/null 2>&1; then echo "started pid $(cat "$STATE/pid")"; exit 0; fi
    sleep 0.2
  done
  echo "server did not start"; cat "$STATE/server.log"; exit 1
  ;;
stop)
  [ -f "$STATE/pid" ] && kill "$(cat "$STATE/pid")" 2>/dev/null && sleep 0.3 || true
  ;;
grep)
  shift
  for n in "$@"; do
    c=$(cat "$STATE"/nookwatch.db* "$STATE/server.log" 2>/dev/null | grep -a -c -F -- "$n" || true)
    echo "$c"
  done
  ;;
*) echo "usage: $0 start|stop|grep"; exit 2 ;;
esac
