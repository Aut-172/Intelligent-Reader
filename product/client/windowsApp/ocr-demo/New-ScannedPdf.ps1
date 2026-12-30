param([Parameter(Mandatory = $true)][string]$OutputPath)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$bitmap = [System.Drawing.Bitmap]::new(1600, 300)
$graphics = [System.Drawing.Graphics]::FromImage($bitmap)
$font = [System.Drawing.Font]::new('Arial', 64, [System.Drawing.FontStyle]::Bold)
$jpeg = [System.IO.MemoryStream]::new()
$pdf = [System.IO.MemoryStream]::new()
try {
    $graphics.Clear([System.Drawing.Color]::White)
    $graphics.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAlias
    $graphics.DrawString('SYNTHETIC ORCHID SEARCH', $font, [System.Drawing.Brushes]::Black, 25, 75)
    $bitmap.Save($jpeg, [System.Drawing.Imaging.ImageFormat]::Jpeg)

    $encoding = [System.Text.Encoding]::ASCII
    function Write-Ascii([string]$value) {
        $bytes = $encoding.GetBytes($value)
        $pdf.Write($bytes, 0, $bytes.Length)
    }
    $offsets = [System.Collections.Generic.List[long]]::new()
    function Start-Object([int]$number) {
        $offsets.Add($pdf.Position)
        Write-Ascii "$number 0 obj`n"
    }
    Write-Ascii "%PDF-1.4`n"
    Start-Object 1
    Write-Ascii "<</Type /Catalog /Pages 2 0 R>>`nendobj`n"
    Start-Object 2
    Write-Ascii "<</Type /Pages /Kids [3 0 R] /Count 1>>`nendobj`n"
    Start-Object 3
    Write-Ascii "<</Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources <</XObject <</Im0 5 0 R>>>> /Contents 4 0 R>>`nendobj`n"
    $content = "q 520 0 0 97.5 46 500 cm /Im0 Do Q`n"
    Start-Object 4
    Write-Ascii "<</Length $($encoding.GetByteCount($content))>>`nstream`n$content"
    Write-Ascii "endstream`nendobj`n"
    Start-Object 5
    Write-Ascii "<</Type /XObject /Subtype /Image /Width 1600 /Height 300 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length $($jpeg.Length)>>`nstream`n"
    $jpeg.Position = 0
    $jpeg.CopyTo($pdf)
    Write-Ascii "`nendstream`nendobj`n"
    $xref = $pdf.Position
    Write-Ascii "xref`n0 6`n0000000000 65535 f `n"
    foreach ($offset in $offsets) { Write-Ascii ("{0:D10} 00000 n `n" -f $offset) }
    Write-Ascii "trailer`n<</Size 6 /Root 1 0 R>>`nstartxref`n$xref`n%%EOF`n"

    $fullPath = [System.IO.Path]::GetFullPath($OutputPath)
    $file = [System.IO.File]::Open($fullPath, [System.IO.FileMode]::CreateNew)
    try {
        $pdf.Position = 0
        $pdf.CopyTo($file)
    } finally { $file.Dispose() }
    Write-Output $fullPath
} finally {
    $pdf.Dispose()
    $jpeg.Dispose()
    $font.Dispose()
    $graphics.Dispose()
    $bitmap.Dispose()
}
