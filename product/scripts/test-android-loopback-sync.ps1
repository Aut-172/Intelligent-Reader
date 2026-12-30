[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][ValidatePattern('^emulator-[0-9]+$')][string]$EmulatorSerial,
    [string]$Gradle = 'gradle',
    [string[]]$GradleOptions = @(),
    [string]$Adb = 'adb',
    [string]$Maven = 'mvn',
    [string]$AppApk,
    [string]$TestApk,
    [string]$FixtureRoot = [IO.Path]::GetTempPath()
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$adbPath = (Get-Command -CommandType Application $Adb | Select-Object -First 1).Source
$mavenPath = (Get-Command -CommandType Application $Maven | Select-Object -First 1).Source

function Invoke-Adb {
    param([string[]]$Arguments)
    $output = @(& $adbPath -s $EmulatorSerial @Arguments 2>&1)
    if ($LASTEXITCODE -ne 0) { throw 'ADB command failed; output withheld to protect fixture credentials.' }
    return $output
}

if (([bool]$AppApk) -ne ([bool]$TestApk)) {
    throw 'Provide both -AppApk and -TestApk, or neither to build the syncLab APKs.'
}
if ((@((Invoke-Adb @('get-state')) | ForEach-Object { "$_".Trim() }) -join '') -ne 'device') {
    throw 'The supplied emulator is not online.'
}
$emulatorFlag = @(Invoke-Adb @('shell', 'getprop', 'ro.kernel.qemu')) -join ''
if ($emulatorFlag.Trim() -ne '1') { throw 'Refusing to run on a non-emulator device.' }

if (!$AppApk) {
    $gradlePath = (Get-Command -CommandType Application $Gradle | Select-Object -First 1).Source
    Push-Location -LiteralPath $repo
    try {
        $null = @(& $gradlePath -p product/client -Pandroid -PsyncLabTest @GradleOptions ':androidApp:assembleSyncLab' ':androidApp:assembleSyncLabAndroidTest' 2>&1)
        if ($LASTEXITCODE -ne 0) { throw 'The syncLab APK build failed.' }
    } finally {
        Pop-Location
    }
    $AppApk = Join-Path $repo 'product/client/androidApp/build/outputs/apk/syncLab/androidApp-syncLab.apk'
    $TestApk = Join-Path $repo 'product/client/androidApp/build/outputs/apk/androidTest/syncLab/androidApp-syncLab-androidTest.apk'
}
$AppApk = (Resolve-Path -LiteralPath $AppApk).Path
$TestApk = (Resolve-Path -LiteralPath $TestApk).Path
if (!(Test-Path -LiteralPath $AppApk -PathType Leaf) -or
    !(Test-Path -LiteralPath $TestApk -PathType Leaf)) {
    throw 'Both APK paths must refer to files.'
}
$root = (Resolve-Path -LiteralPath $FixtureRoot).Path
$fixture = Join-Path $root ('reader-android-sync-' + [Guid]::NewGuid().ToString('N'))
New-Item -Path $fixture -ItemType Directory | Out-Null
$ready = Join-Path $fixture 'ready.json'
$done = Join-Path $fixture 'done'
$server = $null
$reverseOwned = $false

try {
    $server = Start-Job -ArgumentList $repo, $mavenPath, $fixture -ScriptBlock {
        param($repo, $mavenPath, $fixture)
        $env:READER_ANDROID_SYNC_FIXTURE_DIR = $fixture
        Set-Location -LiteralPath $repo
        $null = @(& $mavenPath -B -ntp -f product/server/pom.xml '-Dtest=AndroidSyncFixtureTest' test 2>&1)
        if ($LASTEXITCODE -ne 0) { throw 'Android server fixture failed.' }
    }
    $startup = [Diagnostics.Stopwatch]::StartNew()
    while (!(Test-Path -LiteralPath $ready -PathType Leaf)) {
        if ($server.State -notin 'NotStarted', 'Running' -or $startup.Elapsed.TotalSeconds -ge 120) {
            throw 'The isolated Android sync gateway did not become ready within 120 seconds.'
        }
        Start-Sleep -Milliseconds 200
    }

    $credentials = Get-Content -LiteralPath $ready -Raw | ConvertFrom-Json
    if ($credentials.origin -notmatch '^http://127\.0\.0\.1:([0-9]{1,5})$') {
        throw 'Fixture origin must be loopback HTTP.'
    }
    $port = [int]$Matches[1]
    if ($port -lt 1 -or $port -gt 65535) { throw 'Invalid fixture port.' }
    foreach ($session in @($credentials.first, $credentials.second)) {
        if (!$session -or !$session.accessToken -or
            !([Guid]::TryParse($session.sessionId, [ref]([Guid]::Empty))) -or
            !([Guid]::TryParse($session.deviceId, [ref]([Guid]::Empty)))) {
            throw 'Fixture session is incomplete.'
        }
    }
    if ($credentials.first.sessionId -eq $credentials.second.sessionId) {
        throw 'Fixture requires two distinct synthetic sessions.'
    }

    $null = Invoke-Adb @('reverse', '--no-rebind', "tcp:$port", "tcp:$port")
    $reverseOwned = $true
    $null = Invoke-Adb @('install', '-r', $AppApk)
    $null = Invoke-Adb @('install', '-r', $TestApk)

    $instrumentation = @(& $adbPath -s $EmulatorSerial shell am instrument -w -r `
        -e class reader.androidapp.ProgressLabRoundTripDeviceTest `
        -e origin $credentials.origin `
        -e sessionId $credentials.first.sessionId `
        -e deviceId $credentials.first.deviceId `
        -e accessToken $credentials.first.accessToken `
        -e observerSessionId $credentials.second.sessionId `
        -e observerDeviceId $credentials.second.deviceId `
        -e observerAccessToken $credentials.second.accessToken `
        reader.androidapp.synclab.test/androidx.test.runner.AndroidJUnitRunner 2>&1)
    $instrumentationExit = $LASTEXITCODE
    $result = ($instrumentation | ForEach-Object { "$_" }) -join "`n"
    $testCount = [regex]::Match($result, '(?m)^OK \(([1-9][0-9]*) tests?\)\s*$')
    if ($instrumentationExit -ne 0 -or !$testCount.Success -or
        $result -notmatch '(?m)^INSTRUMENTATION_CODE: -1\s*$' -or
        $result -notmatch '(?m)^INSTRUMENTATION_STATUS: class=reader\.androidapp\.ProgressLabRoundTripDeviceTest\s*$') {
        throw 'Android instrumentation did not report a successful test run; output withheld to protect fixture credentials.'
    }

    [IO.File]::WriteAllText((Join-Path $fixture 'done.tmp'), 'passed')
    Move-Item -LiteralPath (Join-Path $fixture 'done.tmp') -Destination $done
    $completed = Wait-Job -Job $server -Timeout 45
    if (!$completed -or $completed.State -ne 'Completed') {
        throw 'Maven did not confirm the Android sync scenario.'
    }
    Write-Host "Android sync instrumentation: OK ($($testCount.Groups[1].Value) tests). Server fixture passed."
}
finally {
    if ($reverseOwned) {
        $null = @(& $adbPath -s $EmulatorSerial reverse --remove "tcp:$port" 2>&1)
    }
    if ($server) {
        if (!(Test-Path -LiteralPath $done -PathType Leaf)) {
            [IO.File]::WriteAllText($done, 'failed')
        }
        $null = Wait-Job -Job $server -Timeout 30
        if ($server.State -in 'NotStarted', 'Running') { Stop-Job -Job $server }
        $null = Receive-Job -Job $server -ErrorAction SilentlyContinue
        Remove-Job -Job $server -Force
    }
    foreach ($name in 'ready.tmp', 'ready.json', 'done.tmp', 'done') {
        $path = Join-Path $fixture $name
        if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path }
    }
    if (!(Get-ChildItem -LiteralPath $fixture -Force)) { Remove-Item -LiteralPath $fixture }
}
