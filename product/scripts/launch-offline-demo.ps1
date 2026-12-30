[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$reader = Join-Path $PSScriptRoot 'windowsApp/bin/windowsApp.bat'
if (!(Test-Path -LiteralPath $reader -PathType Leaf)) { throw 'Run this script from a prepared demo package.' }
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java.exe' }
if ($env:JAVA_HOME) {
    if (!(Test-Path -LiteralPath $java -PathType Leaf)) { throw 'JAVA_HOME must point to Java 21 or newer.' }
} else {
    $command = Get-Command $java -ErrorAction SilentlyContinue
    if (!$command) { throw 'Java 21 or newer is required on PATH or via JAVA_HOME.' }
    $java = $command.Source
}
$startInfo = New-Object System.Diagnostics.ProcessStartInfo
$startInfo.FileName = $java
$startInfo.Arguments = '-XshowSettings:properties -version'
$startInfo.UseShellExecute = $false
$startInfo.RedirectStandardError = $true
$process = [System.Diagnostics.Process]::Start($startInfo)
$details = $process.StandardError.ReadToEnd()
$process.WaitForExit()
if ($process.ExitCode -ne 0 -or $details -notmatch 'java\.specification\.version\s*=\s*(\d+)') {
    throw 'Cannot verify the Java version.'
}
if ([int]$Matches[1] -lt 21) { throw 'Java 21 or newer is required.' }

$sessionRoot = Join-Path ([IO.Path]::GetTempPath()) ('reader-demo-' + [Guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $sessionRoot) { throw 'Demo session destination already exists.' }
New-Item -ItemType Directory -Path $sessionRoot -ErrorAction Stop | Out-Null
$originalDatabase = $env:READER_LOCAL_DB
try {
    $env:READER_LOCAL_DB = Join-Path $sessionRoot 'reader.db'
    Write-Output "Demo SQLite (new, isolated): $env:READER_LOCAL_DB"
    & $reader gui
    if ($LASTEXITCODE -ne 0) { throw "Windows reader exited with code $LASTEXITCODE." }
}
finally {
    $env:READER_LOCAL_DB = $originalDatabase
}
