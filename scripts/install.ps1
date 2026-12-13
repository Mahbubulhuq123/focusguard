# FocusGuard Windows 10 Pro Installer (PowerShell 5.1 compatible)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')

Assert-AdminElevation $PSCommandPath

try {
    $RepoRoot = Split-Path -Parent $PSScriptRoot
    $DataDir  = 'C:\ProgramData\FocusGuard'
    $NodeExe  = Resolve-MachineNodeExe
    $Version  = Get-FocusGuardVersion $RepoRoot

    # Guard against wiping existing schedules, channels, and passwords on re-run.
    if (Test-Path (Join-Path $DataDir 'config.json')) {
        Write-Host ''
        Write-Host 'FocusGuard is already installed at C:\ProgramData\FocusGuard.' -ForegroundColor Yellow
        Write-Host 'To update without losing your schedules, channels, or Master Password, run Update-FocusGuard.cmd instead.' -ForegroundColor Cyan
        Write-Host 'To start fresh, uninstall first via Uninstall-FocusGuard.cmd.'
        Read-Host 'Press Enter to exit'
        exit 1
    }

    Write-Host ''
    Write-Host "=== FocusGuard v$Version Installer ===" -ForegroundColor Cyan
    Write-Host 'Set an initial Master Password (min 8 chars). After install, you can keep Master Password or switch to Zero-Setup Telegram / Email Partner Lock inside FocusGuard.'
    Write-Host ''

    $pass1 = ''
    while ($true) {
        $pass1 = Read-PlainSecret 'Enter Master Password (min 8 chars)'
        if ($pass1.Length -lt 8) {
            Write-Host 'Password must be at least 8 characters.' -ForegroundColor Red
            continue
        }
        $pass2 = Read-PlainSecret 'Confirm Master Password'
        if ($pass1 -ne $pass2) {
            Write-Host 'Passwords do not match. Try again.' -ForegroundColor Red
            continue
        }
        break
    }

    # Generate fresh extension PNG icons.
    & $NodeExe (Join-Path $RepoRoot 'scripts\generate-icons.js')
    if ($LASTEXITCODE -ne 0) { throw 'Failed to generate extension icons.' }

    Stop-Process -Name 'FocusGuardApp' -Force -ErrorAction SilentlyContinue
    Copy-FocusGuardRuntime -RepoRoot $RepoRoot -DataDir $DataDir -NodeExe $NodeExe
    $svcOut = Build-FocusGuardService -DataDir $DataDir
    $appOut = Build-FocusGuardApp -DataDir $DataDir

    # Initialize signed config, secret.key, extension/token.json, and one-time Recovery Code.
    $env:FOCUSGUARD_INIT_PASSWORD = $pass1
    try {
        $recoveryCode = (& $NodeExe (Join-Path $RepoRoot 'scripts\init-config.js') $DataDir).Trim()
        if ($LASTEXITCODE -ne 0 -or -not $recoveryCode) { throw 'Failed to initialize config.' }
    } finally {
        Remove-Item Env:FOCUSGUARD_INIT_PASSWORD -ErrorAction SilentlyContinue
        $pass1 = ''
        $pass2 = ''
    }

    # Protect secret.key immediately so only SYSTEM can read it.
    Invoke-Native 'icacls.exe' @((Join-Path $DataDir 'secret.key'), '/inheritance:r', '/grant:r', 'NT AUTHORITY\SYSTEM:F') | Out-Null

    # Register & start FocusGuardService under NT AUTHORITY\SYSTEM with automatic failure recovery.
    $existingSvc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
    if (-not $existingSvc) {
        $cCode = Invoke-Native 'sc.exe' @('create', 'FocusGuardService', 'binPath=', "`"$svcOut`"", 'start=', 'auto', 'obj=', 'LocalSystem', 'DisplayName=', 'FocusGuard Enforcement Service')
        if ($cCode -ne 0) { throw "Failed to create FocusGuardService (exit code $cCode)." }
    } else {
        Invoke-Native 'sc.exe' @('config', 'FocusGuardService', 'binPath=', "`"$svcOut`"", 'start=', 'auto') | Out-Null
    }
    Invoke-Native 'sc.exe' @('failure', 'FocusGuardService', 'reset=', '86400', 'actions=', 'restart/3000/restart/3000/restart/5000') | Out-Null
    $sCode = Invoke-Native 'sc.exe' @('start', 'FocusGuardService')
    if ($sCode -ne 0) { throw "Failed to start FocusGuardService (exit code $sCode)." }

    Register-FocusGuardWatchdog -DataDir $DataDir
    Register-WindowsIntegration -DataDir $DataDir -Version $Version

    Write-Host ''
    Write-Host '================================================================' -ForegroundColor Green
    Write-Host " FocusGuard v$Version Installed & Running!" -ForegroundColor Green
    Write-Host '================================================================' -ForegroundColor Green
    Write-Host ''
    Write-Host 'SAVE THIS ONE-TIME EMERGENCY RECOVERY CODE OFFLINE:' -ForegroundColor Yellow
    Write-Host "  $recoveryCode" -ForegroundColor White
    Write-Host ''
    Write-Host 'Shortcuts added to Desktop & Start Menu -> FocusGuard (native offline desktop app + system tray).'
    Write-Host 'Next steps (opening FocusGuard desktop app now):'
    Write-Host ' 1. Open brave://extensions, edge://extensions, and chrome://extensions.'
    Write-Host ' 2. Enable Developer Mode and click "Load unpacked" -> C:\ProgramData\FocusGuard\extension'
    Write-Host ' 3. Confirm green Online heartbeat badges in FocusGuard.'
    Write-Host ' 4. Click "Activate Shield Lock" (with your Master Password) to lock browser policies & ACLs.'
    Write-Host ''

    Start-Sleep -Seconds 2
    Start-Process $appOut
    Read-Host 'Press Enter after you have saved your Emergency Recovery Code'
} catch {
    Write-Host ''
    Write-Host "INSTALL FAILED: $($_.Exception.Message)" -ForegroundColor Red
    Write-Host ''
    Read-Host 'Press Enter to close'
    exit 1
}
