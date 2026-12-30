param(
    [Parameter(Mandatory = $true)][string]$AppDirectory,
    [Parameter(Mandatory = $true)][string]$WorkDirectory,
    [Parameter(Mandatory = $true)][string]$Tesseract,
    [Parameter(Mandatory = $true)][string]$Tessdata,
    [string]$Java = 'java',
    [string]$Language = 'eng'
)

$ErrorActionPreference = 'Stop'
$app = [System.IO.Path]::GetFullPath($AppDirectory)
$engine = [System.IO.Path]::GetFullPath($Tesseract)
$models = [System.IO.Path]::GetFullPath($Tessdata)
if ($Language -notmatch '^[A-Za-z0-9_]+$') { throw 'Use one installed language model.' }
if (!(Test-Path -LiteralPath (Join-Path $app 'windowsApp.jar') -PathType Leaf) -or
    !(Test-Path -LiteralPath $engine -PathType Leaf) -or
    !(Test-Path -LiteralPath (Join-Path $models "$Language.traineddata") -PathType Leaf)) {
    throw 'Missing app JAR, Tesseract executable, or requested language model.'
}
$work = [System.IO.Path]::GetFullPath($WorkDirectory)
if (Test-Path -LiteralPath $work) { throw 'WorkDirectory must be new; no existing files will be touched.' }
[System.IO.Directory]::CreateDirectory($work) | Out-Null
$env:READER_OCR_TESSERACT = $engine
$env:READER_OCR_TESSDATA = $models
$env:READER_OCR_LANG = $Language
$env:READER_LOCAL_DB = Join-Path $work 'reader.db'
$pdf = Join-Path $work 'synthetic-scan.pdf'
& (Join-Path $PSScriptRoot 'New-ScannedPdf.ps1') -OutputPath $pdf | Out-Null

function Invoke-Reader([string[]]$arguments) {
    $output = & $Java -cp (Join-Path $app '*') reader.windows.ReaderCliKt @arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Reader CLI failed ($LASTEXITCODE): $output" }
    $output
}

$imported = Invoke-Reader @('import', $pdf)
$imported | Out-Host
if (($imported -join ' ') -notmatch 'Document\(id=([a-f0-9-]{36}),') { throw 'Import did not return a document ID.' }
$id = $Matches[1]
Invoke-Reader @('process') | Out-Host
$document = Invoke-Reader @('list')
$document | Out-Host
$hits = Invoke-Reader @('search', 'ORCHID', $id)
$hits | Out-Host
if (($document -join ' ') -notmatch 'status=READY, degradation=null' -or
    ($hits -join ' ') -notmatch 'page=1, heading=null, text=.*ORCHID') {
    throw 'OCR did not produce a searchable, non-degraded document.'
}
Write-Output "PASS: image-only PDF indexed and ORCHID searchable; document ID: $id; synthetic files: $work"
