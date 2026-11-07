# Downloads the weights server.py reads from .\models
# Hugging Face's own client stalls on the large files here; curl does not.
$ErrorActionPreference = "Stop"
$root = Join-Path $PSScriptRoot "models"
$mirror = "https://hf-mirror.com"

$files = @(
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "generation_config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "tokenizer_config.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "vocab.json" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "source.spm" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "target.spm" },
  @{ repo = "Helsinki-NLP/opus-mt-zh-en"; dir = "opus-mt-zh-en"; file = "pytorch_model.bin" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "config.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "tokenizer_config.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "special_tokens_map.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "vocab.json" },
  @{ repo = "facebook/mms-tts-eng"; dir = "mms-tts-eng"; file = "model.safetensors" }
)

foreach ($item in $files) {
  $destDir = Join-Path $root $item.dir
  New-Item -ItemType Directory -Force -Path $destDir | Out-Null
  $dest = Join-Path $destDir $item.file
  $url = "$mirror/$($item.repo)/resolve/main/$($item.file)"
  Write-Host "GET $($item.dir)/$($item.file)"
  & curl.exe -L --fail --retry 8 --retry-delay 2 --retry-all-errors -C - --silent --show-error -o $dest $url
  if ($LASTEXITCODE -ne 0) {
    throw "download failed: $($item.file)"
  }
  $len = (Get-Item $dest).Length
  Write-Host ("OK {0:N1} MB  {1}" -f ($len / 1MB), $item.file)
}

Write-Host "GET sensevoice-small from ModelScope"
$sense = Join-Path $root "sensevoice-small"
python -c "from modelscope.hub.snapshot_download import snapshot_download; snapshot_download('iic/SenseVoiceSmall', local_dir=r'$sense')"
if (-not (Test-Path (Join-Path $sense "model.pt"))) {
  throw "SenseVoice model.pt missing"
}
Write-Host "OK sensevoice-small"
