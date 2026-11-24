<#
  Single SFU load-test scenario. Prerequisites:
    1) mvn -DskipTests -DskipSip package        (from repository root, JDK 21)
    2) mvn -DskipTests -DskipSip test-compile   (from webrtc-sfu-server)
    3) mvn -DskipSip dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile=tools/loadtest/cp.txt
    4) start a dedicated server on 8093, save its PID in logs/load-server.pid

  Every run writes three artefacts under logs/:
    scenario-<Label>.log   client stdout: setup progress, 1 Hz metric CSV, final status
    metrics-<Label>.json   machine-readable samples + scenario parameters + errors
    cpu-<Label>.csv        SFU process CPU (%) sampled at 1 Hz during the run
#>
param(
  [string]$Label = 'scenario',
  [int]$Rooms = 1,
  [int]$Publishers = 4,
  [int]$Viewers = 1,
  [ValidateSet('high','mid','low')][string]$Quality = 'high',
  [ValidateSet('auto','forward','mid','low','800','300')][string]$SubQuality = 'auto',
  [int]$Duration = 20,
  [int]$Fps = 10,
  [int]$Width = 320,
  [int]$Height = 180,
  [int]$Threads = 8,
  [string]$Port = '8093'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$serverDir = Join-Path $root 'webrtc-sfu-module-java/webrtc-sfu-server'
$logDir = Join-Path $PSScriptRoot 'logs'
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

$health = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/actuator/health" -TimeoutSec 5
if ($health.status -ne 'UP') { throw "SFU on port $Port is not UP" }
$serverPid = [int](((Get-Content (Join-Path $logDir 'load-server.pid') -Raw) -replace '[^0-9]', ''))
if (-not (Get-Process -Id $serverPid -ErrorAction SilentlyContinue)) { throw 'load-server.pid points to a dead process' }

$cpuOut = Join-Path $logDir "cpu-$Label.csv"
$job = Start-Job -ArgumentList @($serverPid, $cpuOut) -ScriptBlock {
  param($p, $out)
  $prev = (Get-Process -Id $p -ErrorAction SilentlyContinue).CPU
  "t_sec,cpu_percent,cpu_cores" | Set-Content -Encoding UTF8 $out
  for ($i = 1; $i -le 300; $i++) {
    Start-Sleep 1
    $cur = (Get-Process -Id $p -ErrorAction SilentlyContinue).CPU
    if ($null -eq $cur) { break }
    $cores = [Environment]::ProcessorCount
    "$i,$([math]::Round(($cur - $prev) / $cores * 100, 1)),$cores" | Add-Content -Encoding UTF8 $out
    $prev = $cur
  }
}

try {
  $classpath = "target/test-classes;target/classes;$(Get-Content (Join-Path $PSScriptRoot 'cp.txt') -Raw)"
  $out = Join-Path $logDir "metrics-$Label.json"
  $clientLog = Join-Path $logDir "scenario-$Label.log"
  $javaArgs = @(
    '-Xmx3g', '-cp', $classpath, 'com.mti.webrtc.sfu.it.SfuLoadClient',
    '--rooms', $Rooms, '--publishers', $Publishers, '--viewers', $Viewers,
    '--quality', $Quality, '--sub-quality', $SubQuality, '--duration', $Duration,
    '--fps', $Fps, '--width', $Width, '--height', $Height, '--threads', $Threads,
    '--label', $Label, '--out', $out,
    '--ws', "ws://127.0.0.1:$Port/ws", '--api', "http://127.0.0.1:$Port/api/server"
  )
  Push-Location $serverDir
  try {
    & 'C:\Program Files\Java\jdk-21\bin\java.exe' @javaArgs 2>&1 | Tee-Object -FilePath $clientLog
  }
  finally { Pop-Location }
  Write-Output "SCENARIO=$Label log=$clientLog metrics=$out cpu=$cpuOut"
}
finally {
  Stop-Job $job -ErrorAction SilentlyContinue
  Remove-Job $job -Force -ErrorAction SilentlyContinue
}
