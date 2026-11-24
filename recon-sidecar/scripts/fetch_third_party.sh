#!/usr/bin/env bash
# Fetches the third-party source and model weights that are deliberately NOT committed.
# Ubuntu / macOS counterpart of fetch_third_party.ps1; keep both in sync.
#
# third_party/ is git-ignored: the VGGT checkout alone is ~60 MB of example images/videos and the
# weights are ~4.8 GB, so the repository only carries this script. Run it once after cloning.
#
#   bash scripts/fetch_third_party.sh
#   bash scripts/fetch_third_party.sh --vggt-ref v1.0      # pin a tag for reproducible builds
#   bash scripts/fetch_third_party.sh --skip-weights       # source only
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(dirname "$here")"
third="$root/third_party"

vggt_repo="${VGGT_REPO:-https://github.com/facebookresearch/vggt.git}"
vggt_ref="${VGGT_REF:-main}"
weights_repo="${VGGT_WEIGHTS_REPO:-facebook/VGGT-1B}"
skip_weights=0

while [ $# -gt 0 ]; do
  case "$1" in
    --vggt-repo) vggt_repo="$2"; shift 2 ;;
    --vggt-ref) vggt_ref="$2"; shift 2 ;;
    --weights-repo) weights_repo="$2"; shift 2 ;;
    --skip-weights) skip_weights=1; shift ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

mkdir -p "$third"

src="$third/vggt-main"
if [ -d "$src/vggt" ]; then
  echo "==> third_party/vggt-main already present"
else
  echo "==> cloning $vggt_repo ($vggt_ref) into third_party/vggt-main"
  rm -rf "$src"
  git clone --depth 1 --branch "$vggt_ref" "$vggt_repo" "$src"
fi

if [ "$skip_weights" -eq 1 ]; then
  echo "==> skipping weights (--skip-weights)"
  exit 0
fi

weights="$third/vggt-weights"
if [ -f "$weights/model.safetensors" ]; then
  echo "==> third_party/vggt-weights already present"
  exit 0
fi

python="${PYTHON:-$(command -v python3 || command -v python)}"
echo "==> downloading $weights_repo into third_party/vggt-weights (~4.8 GB, one-off)"
"$python" -m pip install --upgrade huggingface_hub
mkdir -p "$weights"
"$python" - "$weights_repo" "$weights" <<'PY'
import sys
from huggingface_hub import snapshot_download

snapshot_download(sys.argv[1], local_dir=sys.argv[2])
PY

echo "done. third_party/ is git-ignored: nothing here belongs in a commit."
