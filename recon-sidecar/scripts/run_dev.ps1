<#
  Runs the sidecar with the repository config.yaml (override with -Config or RECON_CONFIG).
  Use -Reload for uvicorn auto-reload while editing.
  Use -Background to detach and write stdout/stderr to logs/sidecar.log and logs/sidecar.err.
  logs/ is git-ignored: keep every run log there, never in the repository root.
#>
param(
  [string]$Config = 'config.yaml',
  [string]$Host_ = '',
  [int]$Port = 0,
  [switch]$Reload,
  [switch]$Background
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$python = Join-Path $root '.venv\Scripts\python.exe'
if (-not (Test-Path $python)) {
  throw "missing .venv; run scripts/setup_windows.ps1 first"
}

$env:RECON_CONFIG = (Resolve-Path $Config).Path
if ($Host_) { $env:RECON_SERVER__HOST = $Host_ }
if ($Port -gt 0) { $env:RECON_SERVER__PORT = "$Port" }

if ($Background) {
  $logs = Join-Path $root 'logs'
  New-Item -ItemType Directory -Force -Path $logs | Out-Null
  $out = Join-Path $logs 'sidecar.log'
  $err = Join-Path $logs 'sidecar.err'
  $proc = Start-Process -FilePath $python -ArgumentList '-m', 'recon.main' -WorkingDirectory $root `
    -RedirectStandardOutput $out -RedirectStandardError $err -WindowStyle Hidden -PassThru
  "started pid=$($proc.Id) stdout=$out stderr=$err"
}
elseif ($Reload) {
  & $python -m uvicorn recon.main:app --host 0.0.0.0 --port $(if ($Port -gt 0) { $Port } else { 9200 }) --reload
}
else {
  & $python -m recon.main
}
