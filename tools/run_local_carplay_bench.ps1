param(
    [string]$JavaPath = 'C:\Program Files\Android\Android Studio\jbr',
    [string]$BenchOutDir = 'C:\Users\yuan_guangrong\.gemini\antigravity\brain\63d877dc-8d01-4f11-88dd-ca974349cd3f\scratch\bench_out'
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$javac = Join-Path $JavaPath 'bin\javac.exe'
$java = Join-Path $JavaPath 'bin\java.exe'

if (-not (Test-Path -LiteralPath $javac)) { throw "Missing javac: $javac" }
if (-not (Test-Path -LiteralPath $java)) { throw "Missing java: $java" }

$classesDir = Join-Path $BenchOutDir 'classes'
New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

Write-Output "=== Compiling domain + BenchSenderRunner (--release 11) ==="
$domainFiles = @(Get-ChildItem -LiteralPath (Join-Path $repoRoot 'src\dev\carbridge\probe\domain') -Filter '*.java' | ForEach-Object FullName)
$runnerFile = Join-Path $PSScriptRoot 'BenchSenderRunner.java'
& $javac -encoding UTF-8 --release 11 -d $classesDir @domainFiles $runnerFile
if ($LASTEXITCODE -ne 0) { throw "javac failed with exit code $LASTEXITCODE" }

function Invoke-BenchScenario {
    param(
        [string]$Name,
        [string]$Mode,
        [bool]$Baseline,
        [bool]$DeferSetup,
        [bool]$OmitEchoConnId,
        [string]$SenderPairingFile,
        [string]$ServerPairingFile,
        [int]$DurationMs = 3800
    )

    Write-Output ""
    Write-Output "======================================================================"
    Write-Output "SCENARIO: $Name"
    Write-Output "======================================================================"

    $h264Path = Join-Path $BenchOutDir "$Name.h264"
    $serverReportPath = Join-Path $BenchOutDir "$Name.receiver.json"
    $decodeReportPath = Join-Path $BenchOutDir "$Name.decode.json"
    $ppmPath = Join-Path $BenchOutDir "$Name.frame0.ppm"
    $senderLogPath = Join-Path $BenchOutDir "$Name.sender.log"
    $serverLogPath = Join-Path $BenchOutDir "$Name.receiver.err.log"

    Remove-Item -LiteralPath $h264Path,$serverReportPath,$decodeReportPath,$ppmPath,$senderLogPath,$serverLogPath -ErrorAction SilentlyContinue

    $rxArgs = @(
        '-u',
        (Join-Path $PSScriptRoot 'carplay_bench_receiver.py'),
        '--host', '127.0.0.1',
        '--rtsp-port', '0',
        '--mode', $Mode,
        '--out-h264', $h264Path,
        '--report-json', $serverReportPath,
        '--timeout-sec', '20'
    )
    if ($OmitEchoConnId) { $rxArgs += '--omit-echo-conn-id' }
    if ($ServerPairingFile) { $rxArgs += @('--pairing-file', $ServerPairingFile) }

    $stdoutPortFile = Join-Path $BenchOutDir "$Name.receiver.out.log"
    Remove-Item -LiteralPath $stdoutPortFile -ErrorAction SilentlyContinue

    $rxProc = Start-Process -FilePath 'python' -ArgumentList $rxArgs -RedirectStandardOutput $stdoutPortFile -RedirectStandardError $serverLogPath -NoNewWindow -PassThru
    $boundPort = 0
    for ($i = 0; $i -lt 50; $i++) {
        Start-Sleep -Milliseconds 100
        if (Test-Path -LiteralPath $stdoutPortFile) {
            $txt = Get-Content -LiteralPath $stdoutPortFile -Raw -ErrorAction SilentlyContinue
            if ($txt -match 'READY_PORT=(\d+)') {
                $boundPort = [int]$Matches[1]
                break
            }
        }
        if ($rxProc.HasExited) { break }
    }
    if ($boundPort -le 0) {
        if (-not $rxProc.HasExited) { Stop-Process -Id $rxProc.Id -Force }
        throw "Receiver failed to bind RTSP port for $Name"
    }
    Write-Output "Receiver listening on 127.0.0.1:$boundPort"

    $javaArgs = @(
        '-cp', $classesDir,
        'tools.BenchSenderRunner',
        '--host', '127.0.0.1',
        '--port', "$boundPort",
        '--local-ip', '127.0.0.1',
        '--baseline', ($Baseline.ToString().ToLowerInvariant()),
        '--defer-setup', ($DeferSetup.ToString().ToLowerInvariant()),
        '--duration-ms', "$DurationMs"
    )
    if ($SenderPairingFile) { $javaArgs += @('--pairing-file', $SenderPairingFile) }

    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $java @javaArgs 2>&1 | Tee-Object -FilePath $senderLogPath
    $javaExit = $LASTEXITCODE
    $ErrorActionPreference = $prevPref

    if (-not $rxProc.WaitForExit(8000)) {
        Stop-Process -Id $rxProc.Id -Force
        Write-Output "[WARN] Receiver process forced stop after timeout"
    }
    Write-Output "Sender exit=$javaExit, Receiver exit=$($rxProc.ExitCode)"

    if (Test-Path -LiteralPath $serverLogPath) {
        $errTxt = (Get-Content -LiteralPath $serverLogPath -Raw -ErrorAction SilentlyContinue)
        if ($errTxt -and $errTxt.Trim().Length -gt 0) {
            Write-Output "Receiver stderr:"
            Write-Output $errTxt
        }
    }

    if (Test-Path -LiteralPath $serverReportPath) {
        Write-Output "--- Receiver Protocol Audit ($serverReportPath) ---"
        Get-Content -LiteralPath $serverReportPath -Raw
    }

    if (Test-Path -LiteralPath $h264Path) {
        Write-Output "--- Independent FFmpeg/PyAV H.264 Decode Check ---"
        $prevPref2 = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        & uv run --with av --no-project python (Join-Path $PSScriptRoot 'verify_h264_decode.py') $h264Path --out-json $decodeReportPath --dump-ppm $ppmPath
        $decExit = $LASTEXITCODE
        $ErrorActionPreference = $prevPref2
        Write-Output "verify_h264_decode exit=$decExit"
    } else {
        Write-Output "[FAIL] No .h264 output produced at $h264Path"
    }
}

$senderPersist = Join-Path $BenchOutDir 'shared_sender_pairing.properties'
$serverPersist = Join-Path $BenchOutDir 'shared_server_pairing.json'
Remove-Item -LiteralPath $senderPersist,$serverPersist -ErrorAction SilentlyContinue

Invoke-BenchScenario `
    -Name 'scenario1_baseline_v119_attempt1' `
    -Mode 'baseline' `
    -Baseline $true `
    -DeferSetup $true `
    -OmitEchoConnId $false `
    -SenderPairingFile $senderPersist `
    -ServerPairingFile $serverPersist `
    -DurationMs 3800

Invoke-BenchScenario `
    -Name 'scenario2_viewareas_2736x800' `
    -Mode 'viewareas' `
    -Baseline $false `
    -DeferSetup $false `
    -OmitEchoConnId $false `
    -SenderPairingFile '' `
    -ServerPairingFile '' `
    -DurationMs 3500

Invoke-BenchScenario `
    -Name 'scenario3_persistent_verify_bmw_no_echoid' `
    -Mode 'baseline' `
    -Baseline $true `
    -DeferSetup $true `
    -OmitEchoConnId $true `
    -SenderPairingFile $senderPersist `
    -ServerPairingFile $serverPersist `
    -DurationMs 3800
