#!/usr/bin/env bash
set -euo pipefail

# ZeroCode One-Command Builder & Launcher
# Usage: ./build.sh [WORKDIR] [--open]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Parse args
WORKDIR_ARG=""
AUTO_OPEN=0
for arg in "$@"; do
  case "$arg" in
    --open) AUTO_OPEN=1 ;;
    *) WORKDIR_ARG="$arg" ;;
  esac
done

# Optional .env loader
if [[ -f "$SCRIPT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$SCRIPT_DIR/.env"
  set +a
fi

OPENCODE_HOST="${OPENCODE_HOST:-127.0.0.1}"
OPENCODE_PORT="${OPENCODE_PORT:-4096}"
ZEROCODE_HOST="${ZEROCODE_HOST:-0.0.0.0}"
ZEROCODE_PORT="${ZEROCODE_PORT:-8787}"
OPENCODE_URL="http://${OPENCODE_HOST}:${OPENCODE_PORT}"
ZEROCODE_WORKDIR="${WORKDIR_ARG:-${ZEROCODE_WORKDIR:-$(pwd)}}"

# Generate session password if not provided
if [[ -z "${OPENCODE_SERVER_PASSWORD:-}" && -z "${OPENCODE_PASSWORD:-}" ]]; then
  if command -v openssl >/dev/null 2>&1; then
    GEN_PASS="$(openssl rand -hex 16)"
  else
    GEN_PASS="$(python3 -c 'import secrets; print(secrets.token_hex(16))')"
  fi
  export OPENCODE_SERVER_PASSWORD="$GEN_PASS"
  export OPENCODE_PASSWORD="$GEN_PASS"
else
  PASS_VAL="${OPENCODE_SERVER_PASSWORD:-${OPENCODE_PASSWORD:-}}"
  export OPENCODE_SERVER_PASSWORD="$PASS_VAL"
  export OPENCODE_PASSWORD="$PASS_VAL"
fi

export OPENCODE_URL
export ZEROCODE_HOST
export ZEROCODE_PORT
export ZEROCODE_WORKDIR
chmod +x "$SCRIPT_DIR/zc-agent" 2>/dev/null || true
export PATH="$SCRIPT_DIR:$PATH"

LOG_OPENCODE="${TMPDIR:-/tmp}/zerocode-opencode.log"
OPENCODE_PID=""
STARTED_OPENCODE=0

cleanup() {
  echo ""
  echo "[ZeroCode] Stopping services..."
  if [[ "$STARTED_OPENCODE" -eq 1 && -n "$OPENCODE_PID" ]] && kill -0 "$OPENCODE_PID" 2>/dev/null; then
    kill "$OPENCODE_PID" 2>/dev/null || true
    wait "$OPENCODE_PID" 2>/dev/null || true
  fi
  echo "[ZeroCode] Done."
}
trap cleanup EXIT INT TERM

# Check Python 3
if ! command -v python3 >/dev/null 2>&1; then
  echo "[Error] python3 not found. Please install Python 3.8+."
  exit 1
fi

# Check whether OpenCode server is already listening on target port
is_opencode_up() {
  python3 - "$OPENCODE_URL" << 'PY' >/dev/null 2>&1
import base64, os, sys, urllib.request
url = sys.argv[1]
pw = os.environ.get("OPENCODE_SERVER_PASSWORD") or os.environ.get("OPENCODE_PASSWORD") or ""
headers = {}
if pw:
    tok = base64.b64encode(f"opencode:{pw}".encode()).decode()
    headers["Authorization"] = f"Basic {tok}"
for path in ("/global/health", "/api/info", "/session"):
    try:
        req = urllib.request.Request(url + path, headers=headers)
        with urllib.request.urlopen(req, timeout=1.5) as r:
            if 200 <= r.status < 300:
                sys.exit(0)
    except Exception:
        pass
sys.exit(1)
PY
}

if is_opencode_up; then
  echo "[ZeroCode] Reusing running OpenCode server at $OPENCODE_URL"
else
  if ! command -v opencode >/dev/null 2>&1; then
    echo "[Error] 'opencode' CLI not found in PATH."
    echo "Install it first: curl -fsSL https://opencode.ai/install | bash"
    exit 1
  fi

  echo "[ZeroCode] Starting OpenCode server ($OPENCODE_URL)..."
  (
    cd "$ZEROCODE_WORKDIR"
    exec opencode serve \
      --hostname "$OPENCODE_HOST" \
      --port "$OPENCODE_PORT" \
      --cors "http://127.0.0.1:${ZEROCODE_PORT}" \
      --cors "http://localhost:${ZEROCODE_PORT}"
  ) >"$LOG_OPENCODE" 2>&1 &
  OPENCODE_PID=$!
  STARTED_OPENCODE=1

  echo -n "[ZeroCode] Waiting for OpenCode to become ready"
  READY=0
  for _ in $(seq 1 40); do
    if ! kill -0 "$OPENCODE_PID" 2>/dev/null; then
      echo ""
      echo "[Error] opencode serve exited unexpectedly. Last log lines:"
      tail -n 25 "$LOG_OPENCODE" || true
      exit 1
    fi
    if is_opencode_up; then
      READY=1
      break
    fi
    echo -n "."
    sleep 0.5
  done
  echo ""

  if [[ "$READY" -ne 1 ]]; then
    echo "[Warning] OpenCode did not respond to health check yet; check $LOG_OPENCODE"
  else
    echo "[ZeroCode] OpenCode is ready."
  fi
fi

# Optionally open browser
if [[ "$AUTO_OPEN" -eq 1 ]]; then
  URL="http://127.0.0.1:${ZEROCODE_PORT}"
  (
    sleep 1.2
    if command -v xdg-open >/dev/null 2>&1; then
      xdg-open "$URL" >/dev/null 2>&1 || true
    elif command -v open >/dev/null 2>&1; then
      open "$URL" >/dev/null 2>&1 || true
    fi
  ) &
fi

# Run ZeroCode wrapper server in foreground
exec python3 "$SCRIPT_DIR/server.py"
