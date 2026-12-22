param(
    [string]$SdkPath="$env:LOCALAPPDATA\Android\Sdk",
    [string]$JavaPath=$(if($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\javac.exe") -and (& "$env:JAVA_HOME\bin\javac.exe" -version 2>&1) -notmatch '1\.8'){$env:JAVA_HOME}else{'C:\Program Files\Android\Android Studio\jbr'}),
    [string]$BuildToolsVersion='36.1.0',
    [string]$SigningKeystore='',
    [string]$ExpectedSignerSha256='',
    [switch]$TestOnly
)
$ErrorActionPreference='Stop'
$taskProject=$PSScriptRoot
$taskBuild=Join-Path $taskProject ('build\run-'+[Guid]::NewGuid().ToString('N'))
$taskOutput=Join-Path $taskProject 'out'
$taskTools=Join-Path $SdkPath "build-tools\$BuildToolsVersion"
$taskPlatform=Join-Path $SdkPath 'platforms\android-36\android.jar'
$taskJava=Join-Path $JavaPath 'bin\java.exe'
$taskJavac=Join-Path $JavaPath 'bin\javac.exe'
$taskJar=Join-Path $JavaPath 'bin\jar.exe'
function Run-Native([string]$Executable,[string[]]$Arguments){
    # javac writes deprecation notes to stderr; with $ErrorActionPreference='Stop' those notes become
    # terminating errors and abort the build before packaging. Keep them non-terminating here and
    # rely on the exit code, which is the actual success signal.
    $taskPreviousPreference=$ErrorActionPreference
    $ErrorActionPreference='Continue'
    & $Executable @Arguments
    $taskExitCode=$LASTEXITCODE
    $ErrorActionPreference=$taskPreviousPreference
    if($taskExitCode -ne 0){throw "Tool failed ($taskExitCode): $Executable"}
}
$taskDependencies=@($taskJava,$taskJavac)
if(-not $TestOnly){$taskDependencies+=@($taskJar,$taskPlatform,(Join-Path $taskTools 'aapt2.exe'))}
foreach($taskPath in $taskDependencies){
    if(-not(Test-Path -LiteralPath $taskPath)){throw "Missing build dependency: $taskPath"}
}
foreach($taskPart in @('classes','dex','tests')){New-Item -ItemType Directory -Force -Path (Join-Path $taskBuild $taskPart)|Out-Null}
New-Item -ItemType Directory -Force -Path $taskOutput|Out-Null
try{
$taskManifest=[xml](Get-Content -LiteralPath "$taskProject\AndroidManifest.xml" -Raw)
$taskVersion=$taskManifest.DocumentElement.GetAttribute('versionName','http://schemas.android.com/apk/res/android')
if($taskVersion -notmatch '^[0-9]+\.[0-9]+\.[0-9]+$'){throw 'Unexpected versionName'}
$taskVersionCode=$taskManifest.DocumentElement.GetAttribute('versionCode','http://schemas.android.com/apk/res/android')
if($taskVersionCode -notmatch '^[1-9][0-9]*$'){throw 'Unexpected versionCode'}
$taskVersionCodeInt=[int]$taskVersionCode
$taskGenerated=Join-Path $taskBuild 'Version.java'
"package dev.carbridge.probe; public final class Version { public static final String NAME = `"$taskVersion`"; private Version(){} }" | Set-Content -Encoding ascii $taskGenerated
$taskDomain=@(Get-ChildItem -LiteralPath "$taskProject\src\dev\carbridge\probe\domain" -Recurse -Filter '*.java' | ForEach-Object FullName)
$taskTestSources=@($taskDomain)+@(Get-ChildItem -LiteralPath "$taskProject\tests" -Recurse -Filter '*.java' | ForEach-Object FullName)
Run-Native $taskJavac (@('-encoding','UTF-8','--release','11','-d',"$taskBuild\tests")+$taskTestSources)
Run-Native $taskJava @('-cp',"$taskBuild\tests",'ProbeTests')
if($TestOnly){Write-Output 'Domain tests complete; existing APK and signing outputs untouched.';return}
Copy-Item -LiteralPath $taskPlatform -Destination "$taskBuild\android.jar"
$taskPlatform="$taskBuild\android.jar"
$taskSources=@(Get-ChildItem -LiteralPath "$taskProject\src" -Recurse -Filter '*.java' | ForEach-Object FullName)+@($taskGenerated)
$taskSourceArgFile=Join-Path $taskBuild 'sources.txt'
[string[]]$taskQuotedSources=@($taskSources | ForEach-Object {'"'+($_ -replace '\\','/')+'"'})
[IO.File]::WriteAllLines($taskSourceArgFile,$taskQuotedSources,[Text.UTF8Encoding]::new($false))
Run-Native $taskJavac @('-encoding','UTF-8','--release','11','-classpath',$taskPlatform,'-d',"$taskBuild\classes","@$taskSourceArgFile")
$taskClassesJar=Join-Path $taskBuild 'classes.jar'
Run-Native $taskJar @('cfM',$taskClassesJar,'-C',"$taskBuild\classes",'.')
Run-Native $taskJava @('-cp',"$taskTools\lib\d8.jar",'com.android.tools.r8.D8','--lib',$taskPlatform,'--min-api','31','--output',"$taskBuild\dex",$taskClassesJar)
$taskLinkArgs=@('link','-o',"$taskBuild\unsigned.apk",'-I',$taskPlatform,'--manifest',"$taskProject\AndroidManifest.xml")
if(Test-Path -LiteralPath "$taskProject\res"){
    Run-Native "$taskTools\aapt2.exe" @('compile','--dir',"$taskProject\res",'-o',"$taskBuild\res.zip")
    $taskLinkArgs+="$taskBuild\res.zip"
}
Run-Native "$taskTools\aapt2.exe" $taskLinkArgs
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$taskZip=[System.IO.Compression.ZipFile]::Open("$taskBuild\unsigned.apk",[System.IO.Compression.ZipArchiveMode]::Update)
try{[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($taskZip,"$taskBuild\dex\classes.dex",'classes.dex')|Out-Null}finally{$taskZip.Dispose()}
Run-Native "$taskTools\zipalign.exe" @('-f','4',"$taskBuild\unsigned.apk","$taskBuild\aligned.apk")
$taskKeyDir=Join-Path $taskProject '.local-signing'
$taskKey=if($SigningKeystore){$SigningKeystore}else{Join-Path $taskKeyDir 'probe-debug.p12'}
if($SigningKeystore -and -not(Test-Path -LiteralPath $taskKey)){throw 'Provided signing keystore is missing'}
if(-not $SigningKeystore -and -not(Test-Path -LiteralPath $taskKey)){
    New-Item -ItemType Directory -Force -Path $taskKeyDir|Out-Null
    Run-Native "$JavaPath\bin\keytool.exe" @('-genkeypair','-keystore',$taskKey,'-storetype','PKCS12','-storepass','android','-keypass','android','-alias','probe','-keyalg','RSA','-keysize','2048','-validity','3650','-dname','CN=CarBridge Local Research,OU=Research,O=Local')
}
$taskApk=Join-Path $taskOutput "carbridge-$taskVersion.apk"
$taskPass=if($env:CARBRIDGE_SIGNING_PASSWORD){'env:CARBRIDGE_SIGNING_PASSWORD'}else{'pass:android'}
Run-Native $taskJava @('-jar',"$taskTools\lib\apksigner.jar",'sign','--ks',$taskKey,'--ks-key-alias','probe','--ks-pass',$taskPass,'--key-pass',$taskPass,'--out',$taskApk,"$taskBuild\aligned.apk")
$taskVerify=@(& $taskJava -jar "$taskTools\lib\apksigner.jar" verify --verbose --print-certs $taskApk)
if($LASTEXITCODE -ne 0){throw 'APK signature verification failed'}
$taskVerify|Write-Output
$taskCertLine=$taskVerify | Where-Object {$_ -match '^Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]{64})$'} | Select-Object -First 1
if(-not $taskCertLine){throw 'Signing certificate digest missing'}
$taskCertDigest=($taskCertLine -split ': ',2)[1]
if(-not $ExpectedSignerSha256 -and (Test-Path -LiteralPath "$taskProject\signing-certificate.sha256")){
    $ExpectedSignerSha256=(Get-Content -LiteralPath "$taskProject\signing-certificate.sha256" -Raw).Trim()
}
if($ExpectedSignerSha256 -and $taskCertDigest -ne $ExpectedSignerSha256){throw 'APK signing certificate differs from the expected update identity'}
$taskMeta=[ordered]@{version=$taskVersion;version_code=$taskVersionCodeInt;package='dev.carbridge.probe';sha256=(Get-FileHash -LiteralPath $taskApk -Algorithm SHA256).Hash;bytes=(Get-Item -LiteralPath $taskApk).Length;build_tools=$BuildToolsVersion;target_sdk=36;test_command='ProbeTests';built_utc=[DateTime]::UtcNow.ToString('o')}
$taskMeta|ConvertTo-Json|Set-Content -Encoding utf8 (Join-Path $taskOutput 'build-info.json')
"$($taskMeta.sha256.ToLowerInvariant())  carbridge-$taskVersion.apk" | Set-Content -Encoding ascii (Join-Path $taskOutput 'SHA256SUMS.txt')
Write-Output "Built and signature-verified: $taskApk"
}finally{
    if(Test-Path -LiteralPath $taskBuild){Remove-Item -LiteralPath $taskBuild -Recurse -Force -ErrorAction SilentlyContinue}
}
