# FocusGuard Windows Release Packager (PowerShell 5.1 compatible)
param(
    [switch]$SkipCheck
)

$ErrorActionPreference = 'Stop'

$RepoRoot = Split-Path -Parent $PSScriptRoot
$PkgJson  = Get-Content -Path (Join-Path $RepoRoot 'package.json') -Raw | ConvertFrom-Json
$Version  = [string]$PkgJson.version
if (-not $Version) {
    throw 'Could not read version from package.json.'
}

if (-not $SkipCheck) {
    Write-Host "Running full verification suite before packaging FocusGuard v$Version..." -ForegroundColor Cyan
    Push-Location $RepoRoot
    try {
        & node (Join-Path $RepoRoot 'scripts\verify.js')
        if ($LASTEXITCODE -ne 0) {
            throw "Verification failed (exit code $LASTEXITCODE)."
        }
    } finally {
        Pop-Location
    }
}

$TempRoot    = [IO.Path]::Combine([IO.Path]::GetTempPath(), 'focusguard-pkg-' + [Guid]::NewGuid().ToString('N'))
$StageAppDir = Join-Path $TempRoot "FocusGuard-v$Version"
$DistDir     = Join-Path $RepoRoot 'dist'
$ZipPath     = Join-Path $DistDir "FocusGuard-Windows-v$Version.zip"

try {
    New-Item -ItemType Directory -Path $StageAppDir -Force | Out-Null

    $RootFiles = @(
        'Install-FocusGuard.cmd',
        'Update-FocusGuard.cmd',
        'Uninstall-FocusGuard.cmd',
        'Check-FocusGuard.cmd',
        'README.md',
        'LICENSE',
        'package.json'
    )
    foreach ($f in $RootFiles) {
        $src = Join-Path $RepoRoot $f
        if (-not (Test-Path $src)) {
            throw "Missing required release file: $f"
        }
        Copy-Item -Path $src -Destination (Join-Path $StageAppDir $f) -Force
    }

    $Dirs = @('app', 'assets', 'daemon', 'dashboard', 'extension', 'scripts', 'service')
    foreach ($d in $Dirs) {
        $srcDir = Join-Path $RepoRoot $d
        if (-not (Test-Path $srcDir)) {
            throw "Missing required release directory: $d"
        }
        Copy-Item -Path $srcDir -Destination (Join-Path $StageAppDir $d) -Recurse -Force
    }

    # Remove dev-only packager and any temporary/log artifacts from the staged release.
    $DevPackager = Join-Path $StageAppDir 'scripts\package-release.ps1'
    if (Test-Path $DevPackager) {
        Remove-Item -Path $DevPackager -Force
    }
    Get-ChildItem -Path $StageAppDir -Recurse -File -Include '*.log', '*.log.old', '*.tmp' | Remove-Item -Force -ErrorAction SilentlyContinue

    $RequiredStaged = @(
        'app\FocusGuardApp.exe',
        'service\FocusGuardService.exe',
        'extension\manifest.json',
        'extension\icons\icon-128.png',
        'Install-FocusGuard.cmd',
        'daemon\server.js',
        'LICENSE'
    )
    foreach ($rel in $RequiredStaged) {
        $full = Join-Path $StageAppDir $rel
        if (-not (Test-Path $full)) {
            throw "Missing required staged artifact: $rel (run npm run check first)."
        }
    }

    if (-not (Test-Path $DistDir)) {
        New-Item -ItemType Directory -Path $DistDir -Force | Out-Null
    }
    if (Test-Path $ZipPath) {
        Remove-Item -Path $ZipPath -Force
    }

    Compress-Archive -Path $StageAppDir -DestinationPath $ZipPath -CompressionLevel Optimal -Force

    $SizeKB = [Math]::Round(((Get-Item $ZipPath).Length / 1KB), 1)
    Write-Host ''
    Write-Host "Packaged release: $ZipPath ($SizeKB KB)" -ForegroundColor Green
} finally {
    if (Test-Path $TempRoot) {
        Remove-Item -Path $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
