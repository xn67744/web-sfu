# Downloads the weights server.py reads from .\models
# Hugging Face's own client stalls on the large files here; curl does not.
# Do not pass -C - to curl: hf-mirror.com rejects Range requests (curl exit 33).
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
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "model.safetensors" },
  # facebook/mms-tts-cmn is gated. This public Mandarin VITS is the Chinese voice.
  # Same mirror as the files above; huggingface.co is unreachable from some servers.
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "config.json" },
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "tokenizer_config.json" },
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "special_tokens_map.json" },
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "vocab.json" },
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "added_tokens.json" },
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "tokenizer.json" },
  @{ repo = "BricksDisplay/vits-cmn"; dir = "vits-cmn"; file = "model.safetensors" }
)

foreach ($item in $files) {
  $destDir = Join-Path $root $item.dir
  New-Item -ItemType Directory -Force -Path $destDir | Out-Null
  $dest = Join-Path $destDir $item.file
  $part = "$dest.part"
  $url = "$mirror/$($item.repo)/resolve/main/$($item.file)"
  Write-Host "GET $($item.dir)/$($item.file)"
  if (Test-Path $dest) {
    $match = & $curl -sI -L --max-time 30 $url | Select-String -Pattern '(?i)^content-length:\s*(\d+)' | Select-Object -Last 1
    $remote = if ($match) { $match.Matches.Groups[1].Value } else { $null }
    if ($remote -and ((Get-Item $dest).Length -eq [int64]$remote)) {
      Write-Host "SKIP $($item.file) (already complete)"
      continue
    }
  }
  if (Test-Path $part) { Remove-Item -Force $part }
  & $curl -L --fail --retry 8 --retry-delay 2 --retry-all-errors --connect-timeout 30 --silent --show-error -o $part $url
  if ($LASTEXITCODE -ne 0) {
    throw "download failed: $($item.file)"
  }
  Move-Item -Force $part $dest
  $len = (Get-Item $dest).Length
  Write-Host ("OK {0:N1} MB  {1}" -f ($len / 1MB), $item.file)
}

$vitsModel = Join-Path $root "vits-cmn\model.safetensors"
if (-not (Test-Path $vitsModel) -or (Get-Item $vitsModel).Length -lt 150000000) {
  throw "vits-cmn download is incomplete"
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
