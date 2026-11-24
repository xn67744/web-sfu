#!/usr/bin/env bash
# Downloads the weights server.py reads from ./models.
# Ubuntu / macOS counterpart of download-models.ps1; the model list is identical, keep them in sync.
# Hugging Face's own client stalls on the large files here; curl does not. Re-runnable: a file whose
# size already matches Content-Length is skipped. Do not use "curl -C -": hf-mirror.com rejects
# Range requests (curl exit 33) as soon as a partial file exists.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$here/models"
mirror="${HF_MIRROR:-https://hf-mirror.com}"
python="${PYTHON:-$(command -v python3 || command -v python)}"
mkdir -p "$root"

size_of() { wc -c < "$1" | tr -d ' '; }

fetch() {
  local repo="$1" dir="$2" file="$3" url dest part remote
  mkdir -p "$root/$dir"
  url="$mirror/$repo/resolve/main/$file"
  dest="$root/$dir/$file"
  part="$dest.part"
  echo "GET $dir/$file"
  remote="$(curl -sI -L --max-time 30 "$url" | awk 'tolower($1)=="content-length:" {n=$2} END {print n}' | tr -d '\r' || true)"
  if [[ -n "$remote" && -f "$dest" && "$(size_of "$dest")" == "$remote" ]]; then
    echo "SKIP $file (already complete)"
    return 0
  fi
  rm -f "$part"
  curl -L --fail --retry 8 --retry-delay 2 --retry-all-errors \
    --connect-timeout 30 --silent --show-error \
    -o "$part" "$url"
  mv -f "$part" "$dest"
  echo "OK $(( $(size_of "$dest") / 1048576 )) MB  $file"
}

# Opus-MT: the fallback translator, and what SPEECH_MT=marian uses.
for f in config.json generation_config.json tokenizer_config.json vocab.json source.spm target.spm pytorch_model.bin; do
  fetch Helsinki-NLP/opus-mt-zh-en opus-mt-zh-en "$f"
done
for f in config.json generation_config.json tokenizer_config.json vocab.json source.spm target.spm pytorch_model.bin; do
  fetch Helsinki-NLP/opus-mt-en-zh opus-mt-en-zh "$f"
done

# English voice for the mms fallback TTS.
for f in config.json tokenizer_config.json special_tokens_map.json vocab.json model.safetensors; do
  fetch facebook/mms-tts-eng mms-tts-eng "$f"
done

# facebook/mms-tts-cmn is gated. This public Mandarin VITS is the Chinese voice.
# hf-mirror sends it back to huggingface.co, where curl's TLS handshake fails, so use urllib.
mkdir -p "$root/vits-cmn"
"$python" - "$root/vits-cmn" <<'PY'
import sys
import urllib.request
from pathlib import Path

dest = Path(sys.argv[1])
base = 'https://huggingface.co/BricksDisplay/vits-cmn/resolve/main/'
for name in ('config.json', 'tokenizer_config.json', 'special_tokens_map.json', 'vocab.json',
             'added_tokens.json', 'tokenizer.json', 'model.safetensors'):
    out = dest / name
    print('GET vits-cmn/' + name, flush=True)
    req = urllib.request.Request(base + name, headers={'User-Agent': 'Mozilla/5.0'})
    with urllib.request.urlopen(req, timeout=180) as r, open(out, 'wb') as f:
        while True:
            chunk = r.read(1024 * 1024)
            if not chunk:
                break
            f.write(chunk)
    print('OK', out.stat().st_size, name, flush=True)
PY
if [ "$(size_of "$root/vits-cmn/model.safetensors")" -lt 150000000 ]; then
  echo "vits-cmn download is incomplete" >&2
  exit 1
fi

# Qwen2.5-1.5B-Instruct is the default translator: Apache-2.0, knows both directions, and unlike
# Opus-MT it can be handed the previous sentence for context. About 3 GB.
echo "GET qwen2.5-1.5b-instruct from ModelScope"
"$python" - "$root/qwen2.5-1.5b-instruct" <<'PY'
import sys
from modelscope.hub.snapshot_download import snapshot_download

local = sys.argv[1]
for repo in ('Qwen/Qwen2.5-1.5B-Instruct', 'qwen/Qwen2.5-1.5B-Instruct'):
    try:
        snapshot_download(repo, local_dir=local)
        break
    except Exception as exc:
        print('retry', repo, exc, flush=True)
PY
if [ ! -f "$root/qwen2.5-1.5b-instruct/config.json" ]; then
  echo "Qwen2.5 download is incomplete (SPEECH_MT=marian keeps working without it)" >&2
  exit 1
fi

echo "GET sensevoice-small from ModelScope"
"$python" - "$root/sensevoice-small" <<'PY'
import sys
from modelscope.hub.snapshot_download import snapshot_download

snapshot_download('iic/SenseVoiceSmall', local_dir=sys.argv[1])
PY
if [ ! -f "$root/sensevoice-small/model.pt" ]; then
  echo "SenseVoice model.pt missing" >&2
  exit 1
fi

cat <<'MSG'

done. CosyVoice-300M-SFT is not fetched here (neither is it by download-models.ps1):
put iic/CosyVoice-300M-SFT under models/cosyvoice-300m-sft, otherwise Chinese/English voice
falls back to mms/vits and caption-only.
MSG
