[CmdletBinding(DefaultParameterSetName = 'Development')]
param(
    [Parameter(Mandatory = $true)][string]$OutputRoot,
    [Parameter(ParameterSetName = 'Development')]
    [string]$InstallDirectory = (Join-Path $PSScriptRoot '../client/windowsApp/build/install/windowsApp'),
    [Parameter(Mandatory = $true, ParameterSetName = 'Native')][string]$WindowsAppImage,
    [string]$AndroidApk = (Join-Path $PSScriptRoot '../client/androidApp/build/outputs/apk/debug/androidApp-debug.apk')
)

$ErrorActionPreference = 'Stop'
$destinationRoot = (Resolve-Path -LiteralPath $OutputRoot).Path
if (!(Test-Path -LiteralPath $destinationRoot -PathType Container)) { throw 'OutputRoot must be an existing directory.' }
$native = $PSCmdlet.ParameterSetName -eq 'Native'
$windows = (Resolve-Path -LiteralPath $(if ($native) { $WindowsAppImage } else { $InstallDirectory })).Path
$apk = (Resolve-Path -LiteralPath $AndroidApk).Path
if ($native) {
    foreach ($required in 'IntelligentReader.exe', 'IntelligentReaderDemo.exe', 'runtime/bin/server/jvm.dll') {
        if (!(Test-Path -LiteralPath (Join-Path $windows $required) -PathType Leaf)) { throw "Native Windows image missing $required." }
    }
} elseif (!(Test-Path -LiteralPath (Join-Path $windows 'bin/windowsApp.bat') -PathType Leaf) -or
    !(Test-Path -LiteralPath (Join-Path $windows 'lib') -PathType Container)) { throw 'Windows installDist output is incomplete.' }
if (!(Test-Path -LiteralPath $apk -PathType Leaf)) { throw 'Android debug APK is missing.' }
if ($destinationRoot.Equals($windows, [StringComparison]::OrdinalIgnoreCase) -or
    $destinationRoot.StartsWith($windows.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'OutputRoot must not be inside the Windows distribution.'
}

$package = Join-Path $destinationRoot ('reader-offline-demo-' + [Guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $package) { throw 'Package destination already exists.' }
New-Item -ItemType Directory -Path $package -ErrorAction Stop | Out-Null
New-Item -ItemType Directory -Path (Join-Path $package 'demo') -ErrorAction Stop | Out-Null
Copy-Item -LiteralPath $windows -Destination (Join-Path $package 'windowsApp') -Recurse -ErrorAction Stop
Copy-Item -LiteralPath $apk -Destination (Join-Path $package 'androidApp-debug.apk') -ErrorAction Stop
foreach ($sample in 'reader-course-sample.md', 'reader-lab-battery.md', 'reader-lab-thermal.md') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot "../demo/$sample") -Destination (Join-Path $package "demo/$sample") -ErrorAction Stop
}
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '../demo/README.md') -Destination (Join-Path $package 'demo/README.md') -ErrorAction Stop
if (!$native) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'launch-offline-demo.ps1') -Destination (Join-Path $package 'launch-offline-demo.ps1') -ErrorAction Stop
}
Write-Output "Offline demo package: $package"
