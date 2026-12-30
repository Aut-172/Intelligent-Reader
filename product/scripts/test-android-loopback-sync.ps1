[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][ValidatePattern('^emulator-[0-9]+$')][string]$EmulatorSerial,
    [string]$Gradle = 'gradle',
    [string[]]$GradleOptions = @(),
    [string]$Adb = 'adb',
    [string]$Maven = 'mvn',
    [string]$AppApk,
    [string]$TestApk,
    [switch]$CrossPlatform,
    [ValidateSet('RoundTrip', 'Revocation', 'Tombstone', 'Epoch')][string]$FaultScenario = 'RoundTrip',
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

function Invoke-WindowsPhase {
    param([string]$Phase, [hashtable]$Settings)
    $qualifiedClass = 'reader.windows.sync.RealAndroidWindowsProgressSyncTest'
    $previous = @{}
    $Settings['IR_CROSS_SYNC_PHASE'] = $Phase
    foreach ($name in $Settings.Keys) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name)
        [Environment]::SetEnvironmentVariable($name, $Settings[$name])
    }
    Push-Location -LiteralPath $repo
    try {
        $null = @(& $gradlePath -p product/client @GradleOptions ':windowsApp:test' --tests $qualifiedClass --rerun 2>&1)
        if ($LASTEXITCODE -ne 0) { throw "Windows sync phase $Phase failed; output withheld to protect fixture credentials." }
        $report = Join-Path $repo "product/client/windowsApp/build/test-results/test/TEST-$qualifiedClass.xml"
        [xml]$result = Get-Content -LiteralPath $report -Raw
        if ($result.testsuite.tests -ne '1' -or $result.testsuite.skipped -ne '0' -or
            $result.testsuite.failures -ne '0' -or $result.testsuite.errors -ne '0') {
            throw "Windows sync phase $Phase did not execute exactly one successful test."
        }
        Write-Host "Windows sync phase ${Phase}: OK."
    } finally {
        Pop-Location
        foreach ($name in $previous.Keys) {
            [Environment]::SetEnvironmentVariable($name, $previous[$name])
        }
    }
}

function Invoke-AndroidScenario {
    param([string]$TestClass, [object]$Session, [string[]]$TestArguments, [string]$Phase)
    $instrumentation = @(& $adbPath -s $EmulatorSerial shell am instrument -w -r `
        -e class $TestClass `
        -e origin $credentials.origin `
        -e sessionId $Session.sessionId `
        -e deviceId $Session.deviceId `
        -e accessToken $Session.accessToken @TestArguments `
        reader.androidapp.synclab.test/androidx.test.runner.AndroidJUnitRunner 2>&1)
    $instrumentationExit = $LASTEXITCODE
    $result = ($instrumentation | ForEach-Object { "$_" }) -join "`n"
    if ($instrumentationExit -ne 0 -or $result -notmatch '(?m)^OK \(1 test\)\s*$' -or
        $result -notmatch '(?m)^INSTRUMENTATION_CODE: -1\s*$' -or
        $result -notmatch ('(?m)^INSTRUMENTATION_STATUS: class=' + [regex]::Escape($TestClass) + '\s*$') -or
        $result -notmatch '(?m)^INSTRUMENTATION_STATUS_CODE: 0\s*$' -or
        $result -match '(?m)^INSTRUMENTATION_STATUS_CODE: -[1-9][0-9]*\s*$') {
        throw "Android instrumentation $Phase did not report one successful test; output withheld to protect fixture credentials."
    }
    Write-Host "Android sync scenario ${Phase}: OK."
}

if (([bool]$AppApk) -ne ([bool]$TestApk)) {
    throw 'Provide both -AppApk and -TestApk, or neither to build the syncLab APKs.'
}
if ($CrossPlatform -and $FaultScenario -ne 'RoundTrip') {
    throw 'Choose either -CrossPlatform or a named -FaultScenario.'
}
if ((@((Invoke-Adb @('get-state')) | ForEach-Object { "$_".Trim() }) -join '') -ne 'device') {
    throw 'The supplied emulator is not online.'
}
$emulatorFlag = @(Invoke-Adb @('shell', 'getprop', 'ro.kernel.qemu')) -join ''
if ($emulatorFlag.Trim() -ne '1') { throw 'Refusing to run on a non-emulator device.' }

if (!$AppApk -or $CrossPlatform) {
    $gradlePath = (Get-Command -CommandType Application $Gradle | Select-Object -First 1).Source
}
if (!$AppApk) {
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
    $server = Start-Job -ArgumentList $repo, $mavenPath, $fixture, $FaultScenario -ScriptBlock {
        param($repo, $mavenPath, $fixture, $FaultScenario)
        $env:READER_ANDROID_SYNC_FIXTURE_DIR = $fixture
        $env:READER_ANDROID_SYNC_FAULT_SCENARIO = $FaultScenario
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

    $testClass = 'reader.androidapp.ProgressLabRoundTripDeviceTest'
    $android = $credentials.first
    $testArguments = @('-e', 'observerSessionId', $credentials.second.sessionId,
        '-e', 'observerDeviceId', $credentials.second.deviceId,
        '-e', 'observerAccessToken', $credentials.second.accessToken)
    if ($CrossPlatform) {
        $testClass = 'reader.androidapp.CrossPlatformProgressSyncDeviceTest'
        $android = $credentials.second
        $sampleId = [Guid]::NewGuid().ToString()
        $testArguments = @('-e', 'sampleId', $sampleId)
        $windowsSettings = @{
            IR_CROSS_SYNC_URL = $credentials.origin
            IR_CROSS_SYNC_SESSION_ID = $credentials.first.sessionId
            IR_CROSS_SYNC_DEVICE_ID = $credentials.first.deviceId
            IR_CROSS_SYNC_ACCESS_TOKEN = $credentials.first.accessToken
            IR_CROSS_SYNC_SAMPLE_ID = $sampleId
            IR_CROSS_SYNC_DIR = $fixture
        }
        Invoke-WindowsPhase -Phase 'windows-seed' -Settings $windowsSettings
    }

    if ($FaultScenario -ne 'RoundTrip') {
        $testClass = "reader.androidapp.ProgressLab${FaultScenario}DeviceTest"
    }
    if ($FaultScenario -eq 'Epoch') {
        $runId = [Guid]::NewGuid().ToString()
        $epochArgs = $testArguments + @('-e', 'faultRunId', $runId)
        Invoke-AndroidScenario $testClass $android ($epochArgs + @('-e', 'faultPhase', 'prepare')) 'Epoch/prepare'
        [IO.File]::WriteAllText((Join-Path $fixture 'advance-epoch'), 'advance')
        $epochReady = Join-Path $fixture 'epoch-advanced'
        $transition = [Diagnostics.Stopwatch]::StartNew()
        while (!(Test-Path -LiteralPath $epochReady -PathType Leaf)) {
            if ($server.State -ne 'Running' -or $transition.Elapsed.TotalSeconds -ge 30) {
                throw 'The isolated sync gateway did not advance its epoch.'
            }
            Start-Sleep -Milliseconds 100
        }
        $epoch = (Get-Content -LiteralPath $epochReady -Raw).Trim()
        if ($epoch -ne '2') { throw 'Unexpected isolated fixture epoch.' }
        Invoke-AndroidScenario $testClass $android ($epochArgs + @('-e', 'faultPhase', 'verify')) 'Epoch/verify'
    } else {
        $phase = if ($CrossPlatform) { 'CrossPlatform' } else { $FaultScenario }
        Invoke-AndroidScenario $testClass $android $testArguments $phase
    }

    if ($CrossPlatform) { Invoke-WindowsPhase -Phase 'windows-confirm' -Settings $windowsSettings }

    [IO.File]::WriteAllText((Join-Path $fixture 'done.tmp'), 'passed')
    Move-Item -LiteralPath (Join-Path $fixture 'done.tmp') -Destination $done
    $completed = Wait-Job -Job $server -Timeout 45
    if (!$completed -or $completed.State -ne 'Completed') {
        throw 'Maven did not confirm the Android sync scenario.'
    }
    Write-Host 'Server fixture passed.'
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
    $files = @('ready.tmp', 'ready.json', 'done.tmp', 'done', 'advance-epoch', 'epoch-advanced.tmp', 'epoch-advanced')
    if ($CrossPlatform -and $sampleId) {
        $files += @('windows.sqlite', 'windows.sqlite-shm', 'windows.sqlite-wal', 'windows.sqlite-journal',
            'windows-seed.json', 'windows-seed.json.tmp', 'windows-confirm.json', 'windows-confirm.json.tmp',
            "reader-sync-example-$sampleId.txt")
    }
    foreach ($name in $files) {
        $path = Join-Path $fixture $name
        if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path }
    }
    if (!(Get-ChildItem -LiteralPath $fixture -Force)) { Remove-Item -LiteralPath $fixture }
}
