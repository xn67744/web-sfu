#!/usr/bin/env bash
# Runs the sidecar with config.yaml (override with --config or RECON_CONFIG).
#
#   bash scripts/run_dev.sh
#   bash scripts/run_dev.sh --reload                    # uvicorn auto-reload while editing
#   bash scripts/run_dev.sh --config /etc/recon.yaml --port 9300
#   bash scripts/run_dev.sh --background                # detach, logs -> logs/sidecar.log|err
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

CONFIG="config.yaml"
HOST_=""
PORT_=""
RELOAD=0
BACKGROUND=0

usage() {
	cat <<'EOF'
usage: run_dev.sh [options]

  --config PATH   configuration file (default: config.yaml, or $RECON_CONFIG)
  --host ADDR     bind address override
  --port PORT     bind port override
  --reload        run uvicorn with auto-reload
  --background    detach; stdout/stderr go to logs/sidecar.log and logs/sidecar.err
  -h, --help      show this help
EOF
}

while [[ $# -gt 0 ]]; do
	case "$1" in
		--config)
			CONFIG="$2"
			shift 2
			;;
		--host)
			HOST_="$2"
			shift 2
			;;
		--port)
			PORT_="$2"
			shift 2
			;;
		--reload)
			RELOAD=1
			shift
			;;
		--background | --bg)
			BACKGROUND=1
			shift
			;;
		-h | --help)
			usage
			exit 0
			;;
		*)
			echo "unknown option: $1" >&2
			usage
			exit 2
			;;
	esac
done

VENV_PY="$ROOT/.venv/bin/python"
if [[ ! -x "$VENV_PY" ]]; then
	echo "missing .venv; run: bash scripts/setup_linux.sh" >&2
	exit 1
fi

if [[ ! -f "$CONFIG" ]]; then
	echo "config not found: $CONFIG" >&2
	exit 1
fi

export RECON_CONFIG="$(cd "$(dirname "$CONFIG")" && pwd)/$(basename "$CONFIG")"
if [[ -n "$HOST_" ]]; then
	export RECON_SERVER__HOST="$HOST_"
fi
if [[ -n "$PORT_" ]]; then
	export RECON_SERVER__PORT="$PORT_"
fi

if [[ "$BACKGROUND" == 1 ]]; then
	# log 目录已在 .gitignore 里；每轮日志都写这里，不要落在仓库根目录。
	LOGS="$ROOT/logs"
	mkdir -p "$LOGS"
	OUT="$LOGS/sidecar.log"
	ERR="$LOGS/sidecar.err"
	if [[ "$RELOAD" == 1 ]]; then
		nohup "$VENV_PY" -m uvicorn recon.main:app \
			--host "${HOST_:-0.0.0.0}" \
			--port "${PORT_:-9200}" \
			--reload >"$OUT" 2>"$ERR" &
	else
		nohup "$VENV_PY" -m recon.main >"$OUT" 2>"$ERR" &
	fi
	echo "started pid=$! stdout=$OUT stderr=$ERR"
	exit 0
fi

if [[ "$RELOAD" == 1 ]]; then
	exec "$VENV_PY" -m uvicorn recon.main:app \
		--host "${HOST_:-0.0.0.0}" \
		--port "${PORT_:-9200}" \
		--reload
fi

exec "$VENV_PY" -m recon.main
