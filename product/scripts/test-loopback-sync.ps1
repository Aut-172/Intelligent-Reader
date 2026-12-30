[CmdletBinding()]
param(
    [string]$Gradle = 'gradle',
    [string[]]$GradleOptions = @(),
    [string]$FixtureRoot = [IO.Path]::GetTempPath()
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$mavenPath = (Get-Command -CommandType Application mvn | Select-Object -First 1).Source
$gradlePath = (Get-Command -CommandType Application $Gradle | Select-Object -First 1).Source
$root = (Resolve-Path -LiteralPath $FixtureRoot).Path
$fixture = Join-Path $root ('reader-sync-' + [Guid]::NewGuid().ToString('N'))
New-Item -Path $fixture -ItemType Directory | Out-Null
$ready = Join-Path $fixture 'ready.json'
$done = Join-Path $fixture 'done'
$previous = $env:READER_SYNC_FIXTURE_DIR
$server = $null
$serverResult = $null
$locationPushed = $false

try {
    $env:READER_SYNC_FIXTURE_DIR = $fixture
    $server = Start-Job -ArgumentList $repo, $mavenPath, $fixture -ScriptBlock {
        param($repo, $mavenPath, $fixture)
        $env:READER_SYNC_FIXTURE_DIR = $fixture
        Set-Location -LiteralPath $repo
        & $mavenPath -B -ntp -f product/server/pom.xml '-Dtest=TwoClientSyncFixtureTest' test 2>&1
        if ($LASTEXITCODE -ne 0) { throw "Maven fixture failed (exit $LASTEXITCODE)" }
    }
    $remaining = [Diagnostics.Stopwatch]::StartNew()
    while (!(Test-Path -LiteralPath $ready -PathType Leaf)) {
        if ($server.State -notin 'NotStarted', 'Running' -or $remaining.Elapsed.TotalSeconds -ge 120) {
            throw 'The isolated sync gateway did not become ready within 120 seconds.'
        }
        Start-Sleep -Milliseconds 200
    }

    Push-Location -LiteralPath $repo
    $locationPushed = $true
    & $gradlePath -p product/client @GradleOptions ':windowsApp:test' --tests reader.windows.sync.RealHttpTwoClientProgressSyncTest --rerun
    if ($LASTEXITCODE -ne 0) { throw "Windows sync scenario failed (exit $LASTEXITCODE)" }
    $serverResult = Wait-Job -Job $server -Timeout 45
    if ($serverResult.State -ne 'Completed') { throw 'Maven did not confirm the Windows sync scenario.' }
    Receive-Job -Job $server | Select-Object -Last 10
}
finally {
    if ($locationPushed) { Pop-Location }
    $env:READER_SYNC_FIXTURE_DIR = $previous
    if ($server -and !$serverResult) {
        if (!(Test-Path -LiteralPath $done)) { New-Item -Path $done -ItemType File -ErrorAction SilentlyContinue | Out-Null }
        $serverResult = Wait-Job -Job $server -Timeout 30
    }
    if ($server) {
        if ($server.State -ne 'Completed') { Receive-Job -Job $server -ErrorAction Continue | Select-Object -Last 24 }
        Remove-Job -Job $server -Force
    }
    foreach ($name in 'ready.tmp', 'ready.json', 'done.tmp', 'done') {
        $path = Join-Path $fixture $name
        if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path }
    }
    if (!(Get-ChildItem -LiteralPath $fixture -Force)) { Remove-Item -LiteralPath $fixture }
}
