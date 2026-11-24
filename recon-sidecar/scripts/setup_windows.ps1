<#
  Creates a Python 3.11 virtual environment for the recon sidecar and installs CUDA PyTorch.
  No WSL2 / Docker required: aiortc and OpenCV ship Windows wheels.
#>
param(
  [string]$Python = 'py -3.11',
  [string]$TorchIndex = 'https://download.pytorch.org/whl/cu124',
  [switch]$SkipTorch
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not (Test-Path '.venv')) {
  Write-Host "==> creating .venv with $Python"
  & py -3.11 -m venv .venv
}
$python = Join-Path $root '.venv\Scripts\python.exe'
if (-not (Test-Path $python)) { throw "venv python not found at $python" }

& $python -m pip install --upgrade pip wheel setuptools

if (-not $SkipTorch) {
  Write-Host "==> installing CUDA PyTorch from $TorchIndex"
  & $python -m pip install torch --index-url $TorchIndex
}

Write-Host "==> installing recon-sidecar (editable, with dev + gl extras)"
& $python -m pip install -e ".[dev,gl]"

Write-Host "==> self-check"
& $python -c "import sys, cv2, numpy, aiortc, av; print('python', sys.version.split()[0]); print('opencv', cv2.__version__); print('numpy', numpy.__version__); print('aiortc', aiortc.__version__)"
& $python -c "import torch; print('torch', torch.__version__, 'cuda_available', torch.cuda.is_available()); print('device', torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'cpu')"
if (Get-Command nvidia-smi -ErrorAction SilentlyContinue) { nvidia-smi --query-gpu=name,memory.total,driver_version --format=csv }

Write-Host ""
Write-Host "done. next:"
Write-Host "  # one-off: third_party/ is git-ignored (VGGT source + ~4.8 GB weights)"
Write-Host "  powershell -ExecutionPolicy Bypass -File scripts/fetch_third_party.ps1"
Write-Host "  powershell -ExecutionPolicy Bypass -File scripts/run_dev.ps1"
Write-Host "  # file replay:  `$env:RECON_SOURCE__KIND='file'; `$env:RECON_SOURCE__FILE='D:\samples\room.mp4'"
