param(
    [string]$AdbPath = 'D:\Data\Android\platform-tools\adb.exe',
    [string]$Serial = '',
    [int]$RtspPort = 7000,
    [int]$EventPort = 5001,
    [int]$DataPort = 6030,
    [int]$WebPort = 8765
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $AdbPath)) {
    throw "adb.exe not found at $AdbPath"
}

$lines = @(& $AdbPath devices | Select-Object -Skip 1 | Where-Object { $_ -match '\S+\s+device$' })
if (-not $Serial) {
    $physical = @($lines | Where-Object { $_ -notmatch '^emulator-' })
    if ($physical.Count -gt 0) {
        $Serial = ($physical[0] -split '\s+')[0]
    } elseif ($lines.Count -gt 0) {
        $Serial = ($lines[0] -split '\s+')[0]
    }
}

if (-not $Serial) {
    throw "No online ADB device found. Connect your phone via USB Debugging first."
}

Write-Output "Configuring adb reverse on device: $Serial"
foreach ($port in @($RtspPort, $EventPort, $DataPort, $WebPort)) {
    & $AdbPath -s $Serial reverse "tcp:$port" "tcp:$port"
    if ($LASTEXITCODE -ne 0) {
        throw "adb reverse failed for tcp:$port"
    }
}

Write-Output "Active adb reverse rules ($Serial):"
& $AdbPath -s $Serial reverse --list
