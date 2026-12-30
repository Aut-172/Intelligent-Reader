[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$ZipPath
)

$ErrorActionPreference = 'Stop'
$archivePath = (Resolve-Path -LiteralPath $ZipPath -ErrorAction Stop).Path
if (!(Test-Path -LiteralPath $archivePath -PathType Leaf)) { throw 'ZipPath must be an existing file.' }

Add-Type -AssemblyName System.IO.Compression
$archive = [IO.Compression.ZipFile]::OpenRead($archivePath)
try {
    if ($archive.Entries.Count -eq 0) { throw 'The ZIP archive is empty.' }

    $root = $null
    $files = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $paths = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($entry in $archive.Entries) {
        $name = $entry.FullName
        if ($name.StartsWith('/') -or $name.EndsWith('//') -or $name.Contains('\') -or $name.Contains(':') -or $name -match '[\x00-\x1f<>"|?*]') {
            throw "Unsafe ZIP entry path: $name"
        }
        $isDirectory = $name.EndsWith('/')
        $segments = $name.TrimEnd('/').Split('/')
        if (($segments.Count -lt 2 -and !$isDirectory) -or @($segments | Where-Object { $_ -eq '' -or $_ -eq '.' -or $_ -eq '..' -or $_ -match '[. ]$' }).Count -gt 0) {
            throw "Unsafe ZIP entry path: $name"
        }
        if ($null -eq $root) { $root = $segments[0] }
        if (!$segments[0].Equals($root, [StringComparison]::Ordinal)) {
            throw "ZIP must have a single root directory: $name"
        }
        if (!$paths.Add($segments -join '/')) {
            throw "Duplicate ZIP entry: $name"
        }
        if ($segments.Count -eq 1) { continue }
        $relativePath = ($segments[1..($segments.Count - 1)] -join '/')
        if ($isDirectory) { continue }
        if (!$files.Add($relativePath)) { throw "Duplicate ZIP file: $name" }
        $fileName = $segments[-1]
        if ($fileName -match '(?i)(?:\.(?:db|sqlite|sqlite3)(?:-(?:wal|shm|journal))?|\.log(?:\.\d+)?)$') {
            throw "Local database or log must not be packaged: $name"
        }
    }

    $requiredFiles = @(
        'windowsApp/IntelligentReader.exe',
        'windowsApp/IntelligentReaderDemo.exe',
        'windowsApp/runtime/bin/server/jvm.dll',
        'windowsApp/runtime/lib/modules',
        'windowsApp/app/semantic-model/model.onnx',
        'windowsApp/app/tokenizer-native/tokenizers.dll',
        'windowsApp/app/tokenizer-native/libwinpthread-1.dll',
        'windowsApp/app/tokenizer-native/libgcc_s_seh-1.dll',
        'windowsApp/app/tokenizer-native/libstdc++-6.dll',
        'windowsApp/app/semantic-model/tokenizer.json',
        'demo/synthetic-scan.pdf',
        'demo/reader-lab-battery.md',
        'demo/reader-lab-thermal.md',
        'androidApp-debug.apk',
        'demo/一期重点演示.md'
    )
    foreach ($requiredFile in $requiredFiles) {
        if (!$files.Contains($requiredFile)) { throw "Required ZIP file missing: $root/$requiredFile" }
        if ($archive.GetEntry("$root/$requiredFile").Length -eq 0) { throw "Required ZIP file is empty: $root/$requiredFile" }
    }

    $digest = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash
    Write-Output "ZIP: $archivePath"
    Write-Output "SHA256: $digest"
    Write-Output "Root: $root"
    Write-Output "Entries: $($archive.Entries.Count); files: $($files.Count); required files: $($requiredFiles.Count)"
    Write-Output 'Offline demo package validation passed.'
}
finally {
    $archive.Dispose()
}
