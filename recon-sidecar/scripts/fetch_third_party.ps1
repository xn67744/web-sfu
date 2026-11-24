<#
  Fetches the third-party source and model weights that are deliberately NOT committed.

  third_party/ is git-ignored: the VGGT checkout alone is ~60 MB of example images/videos and the
  weights are ~4.8 GB, so the repository only carries this script. Run it once after cloning,
  before the first session.

    powershell -ExecutionPolicy Bypass -File scripts/fetch_third_party.ps1

  -VggtRef pins the upstream tag/branch when you need a reproducible build (default: main).
  -SkipWeights only refreshes the source, e.g. on a machine whose weights are already in place.
#>
param(
  [string]$VggtRepo = 'https://github.com/facebookresearch/vggt.git',
  [string]$VggtRef = 'main',
  [string]$WeightsRepo = 'facebook/VGGT-1B',
  [switch]$SkipWeights
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$git = (Get-Command git -ErrorAction SilentlyContinue).Source
if (-not $git) {
  $git = @(
    'C:\Program Files\Git\cmd\git.exe',
    'C:\Program Files (x86)\Git\cmd\git.exe',
    (Join-Path $env:LOCALAPPDATA 'Programs\Git\cmd\git.exe')
  ) | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $git) { throw "git not found; install Git for Windows (or add it to PATH) and re-run" }

$third = Join-Path $root 'third_party'
New-Item -ItemType Directory -Force -Path $third | Out-Null

$src = Join-Path $third 'vggt-main'
if (Test-Path (Join-Path $src 'vggt')) {
  Write-Host "==> third_party\vggt-main already present"
}
else {
  Write-Host "==> cloning $VggtRepo ($VggtRef) into third_party\vggt-main"
  if (Test-Path $src) { Remove-Item $src -Recurse -Force }
  & $git clone --depth 1 --branch $VggtRef $VggtRepo $src
  if ($LASTEXITCODE -ne 0) { throw "git clone failed with exit code $LASTEXITCODE" }
}

if ($SkipWeights) {
  Write-Host "==> skipping weights (-SkipWeights)"
  return
}

$weights = Join-Path $third 'vggt-weights'
if (Test-Path (Join-Path $weights 'model.safetensors')) {
  Write-Host "==> third_party\vggt-weights already present"
  return
}

$python = Join-Path $root '.venv\Scripts\python.exe'
if (-not (Test-Path $python)) {
  throw "missing .venv; run scripts/setup_windows.ps1 first, or re-run with -SkipWeights"
}

Write-Host "==> downloading $WeightsRepo into third_party\vggt-weights (~4.8 GB, one-off)"
New-Item -ItemType Directory -Force -Path $weights | Out-Null
& $python -m pip install --upgrade huggingface_hub
& $python -c "from huggingface_hub import snapshot_download; snapshot_download('$WeightsRepo', local_dir=r'$weights')"
if ($LASTEXITCODE -ne 0) { throw "weight download failed with exit code $LASTEXITCODE" }

Write-Host ""
Write-Host "done. third_party/ is git-ignored: nothing here belongs in a commit."
