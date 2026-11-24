# Downloads the weights server.py reads from .\models
# Hugging Face's own client stalls on the large files here; curl does not.
$ErrorActionPreference = "Stop"
$root = Join-Path $PSScriptRoot "models"
$mirror = "https://hf-mirror.com"

# Windows ships curl.exe; Linux/macOS pwsh only has `curl`. Same binary, different name.
$curl = if (Get-Command curl.exe -ErrorAction SilentlyContinue) { 'curl.exe' } else { 'curl' }

$files = @(
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "generation_config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "tokenizer_config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "vocab.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "source.spm" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "target.spm" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "pytorch_model.bin" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "generation_config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "tokenizer_config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "vocab.json" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "source.spm" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "target.spm" },
  @{ repo = "Helsinki-NLP/opus-mt-en-zh"; dir = "opus-mt-en-zh"; file = "pytorch_model.bin" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "config.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "tokenizer_config.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "special_tokens_map.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "vocab.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "model.safetensors" }
)

# facebook/mms-tts-cmn is gated. This public Mandarin VITS is the Chinese voice.
# hf-mirror sends it back to huggingface.co, and curl's TLS handshake fails there.
$vits = Join-Path $root "vits-cmn"
New-Item -ItemType Directory -Force -Path $vits | Out-Null
python -c @"
import urllib.request
from pathlib import Path
dest = Path(r'$vits')
base = 'https://huggingface.co/BricksDisplay/vits-cmn/resolve/main/'
names = ['config.json','tokenizer_config.json','special_tokens_map.json','vocab.json','added_tokens.json','tokenizer.json','model.safetensors']
for name in names:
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
"@
if ((Get-Item (Join-Path $vits "model.safetensors")).Length -lt 150000000) {
  throw "vits-cmn download is incomplete"
}

foreach ($item in $files) {
  $destDir = Join-Path $root $item.dir
  New-Item -ItemType Directory -Force -Path $destDir | Out-Null
  $dest = Join-Path $destDir $item.file
  $url = "$mirror/$($item.repo)/resolve/main/$($item.file)"
  Write-Host "GET $($item.dir)/$($item.file)"
  & $curl -L --fail --retry 8 --retry-delay 2 --retry-all-errors -C - --silent --show-error -o $dest $url
  if ($LASTEXITCODE -ne 0) {
    throw "download failed: $($item.file)"
  }
  $len = (Get-Item $dest).Length
  Write-Host ("OK {0:N1} MB  {1}" -f ($len / 1MB), $item.file)
}

# Qwen2.5-1.5B-Instruct is the default translator: Apache-2.0, knows both directions, and unlike
# Opus-MT it can be handed the previous sentence for context. About 3 GB, 3.1 GB on disk.
Write-Host "GET qwen2.5-1.5b-instruct from ModelScope"
$qwen = Join-Path $root "qwen2.5-1.5b-instruct"
python -c @"
from modelscope.hub.snapshot_download import snapshot_download
for repo in ('Qwen/Qwen2.5-1.5B-Instruct', 'qwen/Qwen2.5-1.5B-Instruct'):
    try:
        snapshot_download(repo, local_dir=r'$qwen')
        break
    except Exception as exc:
        print('retry', repo, exc, flush=True)
"@
if (-not (Test-Path (Join-Path $qwen "config.json"))) {
  throw "Qwen2.5 download is incomplete (SPEECH_MT=marian keeps working without it)"
}
Write-Host "OK qwen2.5-1.5b-instruct"

Write-Host "GET sensevoice-small from ModelScope"
$sense = Join-Path $root "sensevoice-small"
python -c "from modelscope.hub.snapshot_download import snapshot_download; snapshot_download('iic/SenseVoiceSmall', local_dir=r'$sense')"
if (-not (Test-Path (Join-Path $sense "model.pt"))) {
  throw "SenseVoice model.pt missing"
}
Write-Host "OK sensevoice-small"
