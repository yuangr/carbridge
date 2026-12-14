param(
    [string]$HostIp = '0.0.0.0',
    [int]$RtspPort = 7000,
    [int]$EventPort = 5001,
    [int]$DataPort = 6030,
    [int]$TimingPort = 6020,
    [int]$KeepAlivePort = 5020,
    [int]$WebPort = 8765,
    [ValidateSet('baseline', 'viewareas')]
    [string]$Mode = 'baseline',
    [switch]$OmitEchoConnId,
    [string]$JavaPath = 'C:\Program Files\Android\Android Studio\jbr',
    [string]$StateDir = 'C:\Users\yuan_guangrong\.gemini\antigravity\brain\63d877dc-8d01-4f11-88dd-ca974349cd3f\scratch\win_test_platform'
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$javac = Join-Path $JavaPath 'bin\javac.exe'
$jbrJava = Join-Path $JavaPath 'bin\java.exe'

New-Item -ItemType Directory -Force -Path $StateDir | Out-Null
$classesDir = Join-Path $StateDir 'classes'
New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

if (Test-Path -LiteralPath $javac) {
    Write-Output "=== Pre-compiling Java domain + BenchSenderRunner (--release 11) ==="
    $domainFiles = @(Get-ChildItem -LiteralPath (Join-Path $repoRoot 'src\dev\carbridge\probe\domain') -Filter '*.java' | ForEach-Object FullName)
    $runnerFile = Join-Path $PSScriptRoot 'BenchSenderRunner.java'
    & $javac -encoding UTF-8 --release 11 -d $classesDir @domainFiles $runnerFile
    if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }
} else {
    Write-Warning "Android Studio JBR javac not found at $javac; Web UI self-test disabled."
}

foreach ($p in @($RtspPort, $EventPort, $DataPort, $WebPort)) {
    $busy = Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue
    if ($busy) {
        $pids = ($busy | Select-Object -ExpandProperty OwningProcess -Unique) -join ','
        throw "TCP port $p is already in use by PID(s): $pids"
    }
}

$lanIps = @(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
    Select-Object -ExpandProperty IPAddress)

Write-Output ""
Write-Output "======================================================================"
Write-Output "CarPlay Windows Test Platform Starting"
Write-Output "Web Console (Local) : http://127.0.0.1:$WebPort"
foreach ($ip in $lanIps) {
    Write-Output "Web Console (LAN)   : http://$ip`:$WebPort"
}
Write-Output "CarPlay TCP Ports   : RTSP=$RtspPort, Event=$EventPort, VideoData=$DataPort"
Write-Output "CarPlay UDP Ports   : Timing=$TimingPort, KeepAlive=$KeepAlivePort"
Write-Output "State & Captures    : $StateDir"
Write-Output "ADB Reverse Helper  : powershell -ExecutionPolicy Bypass -File tools\setup_adb_reverse.ps1"
Write-Output "======================================================================"
Write-Output ""

$pyArgs = @(
    'run', '--with', 'av', '--with', 'pillow', '--with', 'cryptography', '--no-project',
    'python', '-u', (Join-Path $PSScriptRoot 'carplay_test_platform.py'),
    '--host', $HostIp,
    '--rtsp-port', "$RtspPort",
    '--event-port', "$EventPort",
    '--data-port', "$DataPort",
    '--timing-port', "$TimingPort",
    '--keepalive-port', "$KeepAlivePort",
    '--web-port', "$WebPort",
    '--mode', $Mode,
    '--state-dir', $StateDir,
    '--java-classes-dir', $classesDir,
    '--jbr-java', $jbrJava
)
if ($OmitEchoConnId) {
    $pyArgs += '--omit-echo-conn-id'
}

& uv @pyArgs
exit $LASTEXITCODE
