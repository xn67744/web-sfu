<#
  Reproduces the standard capacity suite in REPORT.md against the dedicated SFU on port 8093.
  Run from anywhere:  powershell -ExecutionPolicy Bypass -File tools/loadtest/run-all.ps1
  Override -Port / -Duration if needed. Results land in tools/loadtest/logs/.
#>
param(
  [string]$Port = '8093',
  [int]$Duration = 20,
  [int]$Fps = 10,
  [int]$Width = 320,
  [int]$Height = 180
)

$script = Join-Path $PSScriptRoot 'run-scenario.ps1'
$cases = @(
  @{ L='A04-high'; R=1;  P=4;  V=1;  Q='high'; S='auto' },
  @{ L='A08-high'; R=1;  P=8;  V=1;  Q='high'; S='auto' },
  @{ L='A16-high'; R=1;  P=16; V=1;  Q='high'; S='auto' },
  @{ L='A08-mid';  R=1;  P=8;  V=1;  Q='mid';  S='auto' },
  @{ L='A08-low';  R=1;  P=8;  V=1;  Q='low';  S='auto' },
  @{ L='A16-mid';  R=1;  P=16; V=1;  Q='mid';  S='auto' },
  @{ L='A32-low';  R=1;  P=32; V=1;  Q='low';  S='auto' },
  @{ L='A08-high-t800'; R=1; P=8; V=1; Q='high'; S='800' },
  @{ L='A08-high-t300'; R=1; P=8; V=1; Q='high'; S='300' },
  @{ L='R05x04-high'; R=5;  P=4; V=1; Q='high'; S='auto' },
  @{ L='R10x04-high'; R=10; P=4; V=1; Q='high'; S='auto' },
  @{ L='R10x04-low';  R=10; P=4; V=1; Q='low';  S='auto' },
  @{ L='R20x04-low';  R=20; P=4; V=1; Q='low';  S='auto' }
)

foreach ($c in $cases) {
  Write-Output "=== $($c.L) ==="
  & $script -Label $c.L -Rooms $c.R -Publishers $c.P -Viewers $c.V -Quality $c.Q -SubQuality $c.S `
    -Duration $Duration -Fps $Fps -Width $Width -Height $Height -Port $Port 2>&1 |
    Select-String -Pattern '^LOAD start|^LOAD publishers|^LOAD media|^LOAD done|^t_sec|^SCENARIO='
  Start-Sleep 3
}
