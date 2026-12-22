Add-Type -AssemblyName System.Drawing

$root = 'C:\Users\user\.gemini\antigravity\scratch\focusguard'
$srcFile = Join-Path $root 'assets\icon.jpg'
$src = [System.Drawing.Bitmap]::FromFile($srcFile)

function Save-ResizedPng([System.Drawing.Bitmap]$img, [int]$size, [string]$outPath) {
    $dir = Split-Path -Parent $outPath
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $bmp = New-Object System.Drawing.Bitmap($size, $size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.DrawImage($img, 0, 0, $size, $size)
    $g.Dispose()
    $bmp.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
}

# 1. PC Extension PNGs (16, 48, 128)
$extDir = Join-Path $root 'extension\icons'
foreach ($sz in @(16, 48, 128)) {
    Save-ResizedPng $src $sz (Join-Path $extDir "icon-$sz.png")
}

# 2. Android legacy mipmap PNGs
$resDir = Join-Path $root 'android\app\src\main\res'
$densities = @{
    'mipmap-mdpi'    = 48
    'mipmap-hdpi'    = 72
    'mipmap-xhdpi'   = 96
    'mipmap-xxhdpi'  = 144
    'mipmap-xxxhdpi' = 192
}
foreach ($kv in $densities.GetEnumerator()) {
    Save-ResizedPng $src $kv.Value (Join-Path $resDir "$($kv.Key)\ic_launcher.png")
}

# 3. Android Adaptive Icon Foreground (432x432 with #0C121E background + centered 68% artwork)
$fgPath = Join-Path $resDir 'drawable\ic_launcher_foreground.png'
$fgBmp = New-Object System.Drawing.Bitmap(432, 432, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
$fgG = [System.Drawing.Graphics]::FromImage($fgBmp)
$fgG.Clear([System.Drawing.Color]::FromArgb(255, 12, 18, 30))
$fgG.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
$fgG.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
$fgG.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
$pad = 64
$fgG.DrawImage($src, $pad, $pad, 432 - 2 * $pad, 432 - 2 * $pad)
$fgG.Dispose()
$fgBmp.Save($fgPath, [System.Drawing.Imaging.ImageFormat]::Png)
$fgBmp.Dispose()

$src.Dispose()
Write-Output 'All PNGs generated.'
