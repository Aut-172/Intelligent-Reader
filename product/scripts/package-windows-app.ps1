[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$OutputRoot,
    [string]$InstallDirectory = (Join-Path $PSScriptRoot '../client/windowsApp/build/install/windowsApp')
)

$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'Windows app images must be built on Windows.' }

$destinationRoot = (Resolve-Path -LiteralPath $OutputRoot).Path
if (!(Test-Path -LiteralPath $destinationRoot -PathType Container)) { throw 'OutputRoot must be an existing directory.' }
$distribution = (Resolve-Path -LiteralPath $InstallDirectory).Path
if (!(Test-Path -LiteralPath $distribution -PathType Container)) { throw 'InstallDirectory must be a directory.' }
if ($destinationRoot.Equals($distribution, [StringComparison]::OrdinalIgnoreCase) -or
    $destinationRoot.StartsWith($distribution.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'OutputRoot must not be inside the Windows distribution.'
}

$lib = Join-Path $distribution 'lib'
$jar = Join-Path $lib 'windowsApp.jar'
if (!(Test-Path -LiteralPath (Join-Path $distribution 'bin/windowsApp.bat') -PathType Leaf) -or
    !(Test-Path -LiteralPath $lib -PathType Container) -or
    !(Test-Path -LiteralPath $jar -PathType Leaf)) { throw 'Windows installDist output is incomplete.' }
$libraries = @(Get-ChildItem -LiteralPath $lib -File -Recurse)
if ($libraries.Count -eq 0 -or @($libraries | Where-Object Extension -eq '.jar').Count -lt 2) {
    throw 'Windows installDist libraries are incomplete.'
}

$jpackage = (Get-Command jpackage -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$jarTool = Join-Path (Split-Path -Parent $jpackage) 'jar.exe'
if (!(Test-Path -LiteralPath $jarTool -PathType Leaf)) { throw 'The JDK jar tool is missing.' }
$version = (& $jpackage --version) -join ''
if ($LASTEXITCODE -ne 0 -or $version -notmatch '^21(?:\.|$)') { throw "JDK 21 jpackage is required (found $version)." }
$entries = & $jarTool tf $jar
if ($LASTEXITCODE -ne 0 -or $entries -notcontains 'reader/windows/DesktopPackageLauncher.class') {
    throw 'windowsApp.jar must contain reader.windows.DesktopPackageLauncher; rebuild installDist first.'
}

$package = Join-Path $destinationRoot ('reader-windows-' + [Guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $package) { throw 'Package destination already exists.' }
New-Item -ItemType Directory -Path $package -ErrorAction Stop | Out-Null
$launcher = Join-Path $PSScriptRoot 'windows-demo-launcher.properties'
& $jpackage --type app-image --name IntelligentReader --dest $package --input $lib `
    --main-jar windowsApp.jar --main-class reader.windows.DesktopPackageLauncher `
    --add-modules java.se,jdk.unsupported,jdk.crypto.ec,jdk.charsets `
    --add-launcher "IntelligentReaderDemo=$launcher"
if ($LASTEXITCODE -ne 0) { throw "jpackage failed (exit $LASTEXITCODE); partial output remains at $package" }

$image = Join-Path $package 'IntelligentReader'
foreach ($relative in @(
    'IntelligentReader.exe', 'IntelligentReaderDemo.exe',
    'app/IntelligentReader.cfg', 'app/IntelligentReaderDemo.cfg',
    'runtime/bin/java.dll', 'runtime/bin/server/jvm.dll',
    'runtime/lib/modules', 'runtime/release'
)) {
    $file = Join-Path $image $relative
    if (!(Test-Path -LiteralPath $file -PathType Leaf) -or (Get-Item -LiteralPath $file).Length -eq 0) {
        throw "Packaged app is missing or empty: $relative (partial output: $package)"
    }
}
foreach ($library in $libraries) {
    $relative = $library.FullName.Substring($lib.Length).TrimStart('\', '/')
    $copy = Join-Path (Join-Path $image 'app') $relative
    if (!(Test-Path -LiteralPath $copy -PathType Leaf) -or
        (Get-FileHash -LiteralPath $library.FullName).Hash -ne (Get-FileHash -LiteralPath $copy).Hash) {
        throw "Packaged library is missing or changed: $relative (partial output: $package)"
    }
}
$tokenizers = @($libraries | Where-Object Name -like 'tokenizers-*.jar')
if ($tokenizers.Count -ne 1) { throw 'Expected a single tokenizer JAR in the Windows distribution.' }
$nativeFolder = Join-Path $image 'app/tokenizer-native'
New-Item -ItemType Directory -Path $nativeFolder | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
$tokenizerJar = [IO.Compression.ZipFile]::OpenRead($tokenizers[0].FullName)
try {
    foreach ($name in 'tokenizers.dll', 'libwinpthread-1.dll', 'libgcc_s_seh-1.dll', 'libstdc++-6.dll') {
        $entry = $tokenizerJar.GetEntry("native/lib/win-x86_64/cpu/$name")
        if (!$entry -or $entry.Length -eq 0) { throw "Tokenizer JAR is missing the Windows CPU library: $name" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $nativeFolder $name))
    }
} finally { $tokenizerJar.Dispose() }
foreach ($name in @('IntelligentReader', 'IntelligentReaderDemo')) {
    $config = Get-Content -Raw -LiteralPath (Join-Path $image "app/$name.cfg")
    if (!$config.Contains('reader.windows.DesktopPackageLauncher')) {
        throw "Packaged launcher has the wrong main class: $name (partial output: $package)"
    }
    if (($name -eq 'IntelligentReaderDemo') -ne $config.Contains('--demo')) {
        throw "Packaged launcher has the wrong demo arguments: $name (partial output: $package)"
    }
}
$nativeLibraries = @(Get-ChildItem -LiteralPath (Join-Path $image 'runtime') -Filter '*.dll' -File -Recurse)
if ($nativeLibraries.Count -eq 0 -or @($nativeLibraries | Where-Object Length -eq 0).Count -ne 0) {
    throw "Packaged runtime DLLs are incomplete (partial output: $package)"
}

Write-Output $package
