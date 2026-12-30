[CmdletBinding()]
param(
    [string]$InstallDirectory = (Join-Path $PSScriptRoot '../client/windowsApp/build/install/windowsApp'),
    [string]$FixtureRoot = [IO.Path]::GetTempPath()
)

$ErrorActionPreference = 'Stop'
$reader = (Resolve-Path -LiteralPath (Join-Path $InstallDirectory 'bin/windowsApp.bat')).Path
$sample = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../demo/reader-course-sample.md')).Path
$root = (Resolve-Path -LiteralPath $FixtureRoot).Path
$fixture = Join-Path $root ('reader-demo-' + [Guid]::NewGuid().ToString('N'))
New-Item -Path $fixture -ItemType Directory | Out-Null
$before = (Get-FileHash -LiteralPath $sample).Hash
$originalDatabase = $env:READER_LOCAL_DB
$note = 'Course-demo-note'

function Invoke-Reader([string[]]$CommandArgs) {
    $result = (& $reader @CommandArgs) -join "`n"
    if ($LASTEXITCODE -ne 0) { throw "Reader $($CommandArgs[0]) failed (exit $LASTEXITCODE): $result" }
    $result
}

try {
    $env:READER_LOCAL_DB = Join-Path $fixture 'reader.db'
    $document = Invoke-Reader @('import', $sample)
    if ($document -notmatch 'id=([0-9a-f-]+),.*version=([0-9a-f]{64})') { throw 'Unexpected import result.' }
    $documentId, $version = $Matches[1], $Matches[2]
    if ((Invoke-Reader @('process')) -notmatch 'Processed tasks: 1\b') { throw 'The demo import did not finish.' }
    $hit = Invoke-Reader @('search', 'POLARIS', $documentId)
    if ($hit -notmatch 'ordinal=(\d+).*POLARIS') { throw 'The demo paragraph was not found.' }
    $ordinal = $Matches[1]
    $null = Invoke-Reader @('note', $documentId, $version, $ordinal, $note)
    $null = Invoke-Reader @('position', $documentId, $version, $ordinal)
    if ((Invoke-Reader @('position', $documentId)) -notmatch "ordinal=$ordinal(?:,|\))") { throw 'The saved reading position was not restored.' }
    $export = Join-Path $fixture 'notes.md'
    $null = Invoke-Reader @('export', $documentId, $export)
    $markdown = Get-Content -Raw -Encoding utf8 -LiteralPath $export
    if (!$markdown.Contains($note) -or $markdown.Contains('POLARIS')) { throw 'The note export did not match the demo.' }
    if ((Get-FileHash -LiteralPath $sample).Hash -ne $before) { throw 'The source sample changed.' }
    Write-Output "Offline demo passed: imported, found paragraph $ordinal, reopened saved position, and exported the note. Fixture: $fixture"
}
finally {
    $env:READER_LOCAL_DB = $originalDatabase
}
