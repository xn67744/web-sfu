#!/usr/bin/env bash
# Creates the Python virtualenv for the recon sidecar on Ubuntu 24.04+ and installs PyTorch.
#
#   bash scripts/setup_linux.sh                  # venv + CUDA 12.4 wheels + dev/gl extras
#   bash scripts/setup_linux.sh --cpu            # CPU-only torch (no GPU on this box)
#   bash scripts/setup_linux.sh --install-deps   # apt-get the system packages first (sudo)
#
# No Docker required: aiortc / OpenCV / av ship manylinux wheels. EGL/OpenGL rendering needs
# libegl1 + libgl1, which --install-deps takes care of.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PYTHON_BIN="${PYTHON_BIN:-python3}"
TORCH_INDEX="https://download.pytorch.org/whl/cu124"
INSTALL_DEPS=0
SKIP_TORCH=0

usage() {
	cat <<'EOF'
usage: setup_linux.sh [options]

  --python PATH        interpreter used to create .venv (default: python3)
  --torch-index URL    PyTorch wheel index (default: cu124)
  --cpu                use the CPU-only PyTorch index
  --skip-torch         do not install torch (synthetic reconstructor only)
  --install-deps       apt-get install python3-venv/ffmpeg/libgl1/libegl1 first (sudo)
  -h, --help           show this help
EOF
}

while [[ $# -gt 0 ]]; do
	case "$1" in
		--python)
			PYTHON_BIN="$2"
			shift 2
			;;
		--torch-index)
			TORCH_INDEX="$2"
			shift 2
			;;
		--cpu)
			TORCH_INDEX="https://download.pytorch.org/whl/cpu"
			shift
			;;
		--skip-torch)
			SKIP_TORCH=1
			shift
			;;
		--install-deps)
			INSTALL_DEPS=1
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

if ! command -v "$PYTHON_BIN" >/dev/null 2>&1; then
	echo "!! $PYTHON_BIN not found; install it or pass --python PATH" >&2
	exit 1
fi

if [[ "$INSTALL_DEPS" == 1 ]]; then
	if ! command -v apt-get >/dev/null 2>&1; then
		echo "!! --install-deps only supports apt-based distros (Ubuntu/Debian)" >&2
		exit 1
	fi
	echo "==> installing system packages (sudo)"
	sudo apt-get update
	sudo apt-get install -y --no-install-recommends \
		python3 python3-venv python3-pip \
		ffmpeg libgl1 libegl1 libglib2.0-0
fi

if ! "$PYTHON_BIN" -c 'import sys; raise SystemExit(0 if (3, 10) <= sys.version_info[:2] <= (3, 12) else 1)'; then
	echo "!! $("$PYTHON_BIN" -c 'import sys; print("Python %d.%d" % sys.version_info[:2])') found, need 3.10-3.12" >&2
	echo "   Ubuntu 24.04 ships 3.12; for 3.11: sudo apt-get install python3.11 python3.11-venv" >&2
	exit 1
fi
VERSION="$("$PYTHON_BIN" -c 'import sys; print("%d.%d" % sys.version_info[:2])')"

if [[ ! -d .venv ]]; then
	echo "==> creating .venv with $PYTHON_BIN ($VERSION)"
	"$PYTHON_BIN" -m venv .venv
fi
VENV_PY="$ROOT/.venv/bin/python"
if [[ ! -x "$VENV_PY" ]]; then
	echo "!! venv python not found at $VENV_PY" >&2
	exit 1
fi

"$VENV_PY" -m pip install --upgrade pip wheel setuptools

if [[ "$SKIP_TORCH" != 1 ]]; then
	echo "==> installing PyTorch from $TORCH_INDEX"
	"$VENV_PY" -m pip install torch --index-url "$TORCH_INDEX"
fi

echo "==> installing recon-sidecar (editable, with dev + gl extras)"
"$VENV_PY" -m pip install -e ".[dev,gl]"

echo "==> self-check"
"$VENV_PY" - <<'PY'
import sys

import aiortc
import av
import cv2
import numpy

print("python", sys.version.split()[0])
print("opencv", cv2.__version__)
print("numpy", numpy.__version__)
print("aiortc", aiortc.__version__)
try:
    import torch

    print("torch", torch.__version__, "cuda_available", torch.cuda.is_available())
    print("device", torch.cuda.get_device_name(0) if torch.cuda.is_available() else "cpu")
except ImportError:
    print("torch not installed (synthetic reconstructor only)")
PY

if command -v nvidia-smi >/dev/null 2>&1; then
	nvidia-smi --query-gpu=name,memory.total,driver_version --format=csv
fi

cat <<'EOF'

done. next:
  # one-off: third_party/ is git-ignored (VGGT source + ~4.8 GB weights)
  bash scripts/fetch_third_party.sh
  bash scripts/run_dev.sh
  # detached, logs to logs/sidecar.log + logs/sidecar.err:
  bash scripts/run_dev.sh --background
  # file replay: RECON_SOURCE__KIND=file RECON_SOURCE__FILE=/data/room.mp4 bash scripts/run_dev.sh
EOF
