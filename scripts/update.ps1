# FocusGuard Non-Destructive Updater & Repair Tool (PowerShell 5.1 compatible)
# Preserves config.json, secret.key, partner.key, extension/token.json, schedules, channels, and Master Password.
param([switch]$Silent, [switch]$NoLaunchApp)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'common.ps1')

$DataDir = 'C:\ProgramData\FocusGuard'
$LockFile = Join-Path $DataDir 'updating.lock'
$LogFile = Join-Path $DataDir 'update.log'
$ErrFile = Join-Path $DataDir 'last-update-error.txt'

function Write-UpdateMsg([string]$Text, [string]$Color = 'Gray') {
    if ($Silent) {
        $ts = Get-Date -Format 'yyyy-MM-dd hh:mm:ss tt'
        Write-Output "[$ts] $Text"
    } else {
        Write-Host $Text -ForegroundColor $Color
    }
}

try {
    Assert-AdminElevation $PSCommandPath

    $RepoRoot = Split-Path -Parent $PSScriptRoot
    $NodeExe  = Resolve-MachineNodeExe
    $Version  = Get-FocusGuardVersion $RepoRoot
    $isSystem = [Security.Principal.WindowsIdentity]::GetCurrent().IsSystem

    $svc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
    if (-not (Test-Path (Join-Path $DataDir 'config.json')) -and -not $svc) {
        Write-UpdateMsg 'FocusGuard is not installed yet. Run Install-FocusGuard.cmd first.' 'Yellow'
        if (-not $Silent) { Read-Host 'Press Enter to exit' }
        exit 1
    }

    if (-not $Silent) { Write-Host '' }
    Write-UpdateMsg "=== FocusGuard Updater (target v$Version) ===" 'Cyan'
    Write-UpdateMsg 'All your schedules, blocked websites, YouTube channels, and Master Password will be preserved.' 'White'
    if (-not $Silent) { Write-Host '' }

    Write-UpdateMsg '[1/5] Checking local FocusGuard daemon...' 'Gray'
    $daemonReachable = $false
    $curStatus = $null
    if (-not $isSystem) {
        try {
            $curStatus = Invoke-RestMethod -Method Get -Uri 'http://127.0.0.1:48291/api/status' -TimeoutSec 2
            $daemonReachable = $true
        } catch {
            $daemonReachable = $false
        }
    }

    Write-UpdateMsg '[2/5] Preparing FocusGuardService for update...' 'Gray'
    if ($isSystem) {
        # In-app silent self-update spawned by FocusGuardService (already NT AUTHORITY\SYSTEM).
        Start-Sleep -Seconds 2
        Stop-Process -Name 'FocusGuardApp' -Force -ErrorAction SilentlyContinue
        Invoke-Native 'schtasks.exe' @('/Change', '/TN', 'FocusGuardWatchdog', '/DISABLE') | Out-Null
        if ($svc -and $svc.Status -ne 'Stopped') {
            Invoke-Native 'sc.exe' @('stop', 'FocusGuardService') | Out-Null
            for ($i = 0; $i -lt 30; $i++) {
                Start-Sleep -Milliseconds 500
                $cur = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
                if (-not $cur -or $cur.Status -eq 'Stopped') { break }
            }
        }
    } elseif ($daemonReachable) {
        $prepared = $false
        $tokenPath = Join-Path $DataDir 'extension\token.json'
        $localToken = ''
        if (Test-Path $tokenPath) {
            try {
                $tokObj = Get-Content -Path $tokenPath -Raw | ConvertFrom-Json
                if ($tokObj -and $tokObj.heartbeatToken) {
                    $localToken = [string]$tokObj.heartbeatToken
                } elseif ($tokObj -and $tokObj.token) {
                    $localToken = [string]$tokObj.token
                }
            } catch { }
        }

        if ($localToken) {
            try {
                $headers = @{ 'X-FocusGuard-Token' = $localToken }
                $resp = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:48291/api/maintenance/prepare-update' -Headers $headers -ContentType 'application/json' -Body '{}'
                if ($resp -and $resp.ok) { $prepared = $true }
            } catch {
                $prepared = $false
            }
        }

        # One-time fallback when upgrading from an older daemon build that required OTP/password for updates.
        if (-not $prepared) {
            Write-Host 'Upgrading from an older daemon version — one-time authorization required (future updates will not ask):' -ForegroundColor Yellow
            $partnerOn = ($curStatus -and $curStatus.partner -and $curStatus.partner.enabled)
            if ($partnerOn) {
                $pName = if ($curStatus.partner.partnerName) { $curStatus.partner.partnerName } else { 'Partner' }
                $pLabel = if ($curStatus.partner.providerLabel) { $curStatus.partner.providerLabel } elseif ($curStatus.partner.provider -eq 'email') { 'Email' } else { 'Telegram' }
                Write-Host "Accountability Partner Lock is active ($pName via $pLabel). Sending 6-digit approval code..." -ForegroundColor Cyan
                try {
                    Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:48291/api/partner/request-otp' -ContentType 'application/json' -Body '{"purpose":"update"}' | Out-Null
                    Write-Host "6-digit code sent to $pName on $pLabel (valid 5 min)." -ForegroundColor Green
                } catch {
                    $errMsg = $_.Exception.Message
                    if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $errMsg = $_.ErrorDetails.Message }
                    Write-Host "Could not send $pLabel code ($errMsg). You can use your 24-character Recovery Code." -ForegroundColor Yellow
                }
                $plain = Read-PlainSecret "Enter Partner 6-digit $pLabel code (or Recovery Code)"
            } else {
                $plain = Read-PlainSecret 'Enter Master Password (or Recovery Code) to authorize this one-time upgrade'
            }
            $body = @{ password = $plain } | ConvertTo-Json -Compress
            $plain = ''

            try {
                $resp = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:48291/api/maintenance/prepare-update' -ContentType 'application/json' -Body $body
                if (-not $resp.ok) { throw 'Update preparation was rejected.' }
            } catch {
                $msg = $_.Exception.Message
                if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $msg = $_.ErrorDetails.Message }
                throw "Update authorization failed: $msg"
            }
        }

        Write-Host 'Update prepared. Waiting for FocusGuardService to stop cleanly...'
        for ($i = 0; $i -lt 20; $i++) {
            Start-Sleep -Milliseconds 500
            $cur = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
            if (-not $cur -or $cur.Status -eq 'Stopped') { break }
        }
    } else {
        Write-Host 'Daemon is not responding on port 48291 — entering automatic Administrator repair mode...' -ForegroundColor Yellow

        # Take ownership & restore clean directory-inherited ACLs (preserves config.json, secret.key, partner.key, token.json).
        Invoke-Native 'takeown.exe' @('/F', $DataDir, '/A', '/R', '/D', 'Y') | Out-Null
        Invoke-Native 'icacls.exe' @($DataDir, '/inheritance:e', '/grant:r', 'NT AUTHORITY\SYSTEM:(OI)(CI)F', '/grant:r', 'BUILTIN\Administrators:(OI)(CI)F', '/grant:r', 'BUILTIN\Users:(OI)(CI)RX') | Out-Null
        Get-ChildItem -Path $DataDir -Force | Where-Object { $_.Name -ine 'secret.key' -and $_.Name -ine 'partner.key' } | ForEach-Object {
            Invoke-Native 'icacls.exe' @($_.FullName, '/reset', '/T', '/C') | Out-Null
        }

        # Restore hardened SYSTEM service DACL (and stop if running) via a one-shot SYSTEM task stored in C:\Windows\Temp.
        if ($svc) {
            $repairCmd = 'C:\Windows\Temp\fg-repair-stop.cmd'
            $repairDone = 'C:\Windows\Temp\fg-repair-stop.done'
            if (Test-Path $repairDone) { Remove-Item -Force $repairDone -ErrorAction SilentlyContinue }
            @(
                '@echo off',
                'schtasks.exe /Change /TN FocusGuardWatchdog /DISABLE >nul 2>&1',
                'sc.exe sdset FocusGuardService D:(A;;CCLCSWRPWPDTLOCRRC;;;SY)(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;BA)(A;;CCLCSWLOCRRC;;;AU) >nul 2>&1',
                'sc.exe stop FocusGuardService >nul 2>&1',
                "echo ok > `"$repairDone`""
            ) | Set-Content -Path $repairCmd -Encoding ASCII

            try {
                Invoke-Native 'schtasks.exe' @('/Create', '/TN', 'FocusGuardRepairStop', '/SC', 'ONCE', '/ST', '00:00', '/RU', 'SYSTEM', '/RL', 'HIGHEST', '/TR', $repairCmd, '/F') | Out-Null
                Invoke-Native 'schtasks.exe' @('/Run', '/TN', 'FocusGuardRepairStop') | Out-Null
                for ($i = 0; $i -lt 20; $i++) {
                    Start-Sleep -Milliseconds 500
                    $cur = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
                    if ((Test-Path $repairDone) -and (-not $cur -or $cur.Status -eq 'Stopped')) { break }
                }
            } finally {
                Invoke-Native 'schtasks.exe' @('/Delete', '/TN', 'FocusGuardRepairStop', '/F') | Out-Null
                if (Test-Path $repairCmd) { Remove-Item -Force $repairCmd -ErrorAction SilentlyContinue }
                if (Test-Path $repairDone) { Remove-Item -Force $repairDone -ErrorAction SilentlyContinue }
            }
        }
    }

    $cur = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
    if ($cur -and $cur.Status -ne 'Stopped') {
        throw 'FocusGuardService did not stop in time. Try running Update-FocusGuard.cmd once more.'
    }

    Write-UpdateMsg '[3/5] Updating runtime files & compiling FocusGuardService.exe + FocusGuardApp.exe...' 'Gray'
    Stop-Process -Name 'FocusGuardApp' -Force -ErrorAction SilentlyContinue
    & $NodeExe (Join-Path $RepoRoot 'scripts\generate-icons.js')
    if ($LASTEXITCODE -ne 0) { throw 'Failed to generate extension icons.' }

    Copy-FocusGuardRuntime -RepoRoot $RepoRoot -DataDir $DataDir -NodeExe $NodeExe
    $svcOut = Build-FocusGuardService -DataDir $DataDir
    $appOut = Build-FocusGuardApp -DataDir $DataDir
    Invoke-Native 'icacls.exe' @((Join-Path $DataDir 'secret.key'), '/inheritance:r', '/grant:r', 'NT AUTHORITY\SYSTEM:F') | Out-Null
    $partnerKeyPath = Join-Path $DataDir 'partner.key'
    if (Test-Path $partnerKeyPath) {
        Invoke-Native 'icacls.exe' @($partnerKeyPath, '/inheritance:r', '/grant:r', 'NT AUTHORITY\SYSTEM:F') | Out-Null
    }

    Write-UpdateMsg '[4/5] Starting FocusGuardService & registering Watchdog...' 'Gray'
    Invoke-Native 'sc.exe' @('config', 'FocusGuardService', 'binPath=', "`"$svcOut`"", 'start=', 'auto') | Out-Null
    Register-FocusGuardWatchdog -DataDir $DataDir
    $startCode = Invoke-Native 'sc.exe' @('start', 'FocusGuardService')
    if ($startCode -ne 0) { throw "Failed to start FocusGuardService (exit code $startCode)." }

    Write-UpdateMsg '[5/5] Registering Start Menu shortcuts & verifying daemon...' 'Gray'
    Register-WindowsIntegration -DataDir $DataDir -Version $Version

    $online = $false
    for ($i = 0; $i -lt 16; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            $st = Invoke-RestMethod -Method Get -Uri 'http://127.0.0.1:48291/api/status' -TimeoutSec 2
            if ($st) { $online = $true; break }
        } catch { }
    }

    if (-not $Silent) { Write-Host '' }
    if ($online) {
        if (Test-Path $ErrFile) { Remove-Item -Force $ErrFile -ErrorAction SilentlyContinue }
        Write-UpdateMsg "[OK] FocusGuard v$Version is updated and online!" 'Green'
        if (-not $NoLaunchApp -and -not $isSystem) {
            Start-Process $appOut
        }
    } else {
        Write-UpdateMsg '[WARN] FocusGuardService started, but daemon did not respond yet. Run Check-FocusGuard.cmd for details.' 'Yellow'
    }
    if (-not $Silent) {
        Write-Host 'Desktop & Start Menu -> FocusGuard shortcuts created (plus auto-start System Tray icon).' -ForegroundColor Cyan
        Write-Host ''
        Read-Host 'Press Enter to close'
    }
} catch {
    Write-UpdateMsg "UPDATE FAILED: $($_.Exception.Message)" 'Red'
    if ($Silent) {
        try { Set-Content -Path $ErrFile -Value $_.Exception.Message -Encoding UTF8 } catch { }
    }
    # Best-effort service restart so a failed update never leaves FocusGuardService dead.
    try {
        $svcExe = Join-Path $DataDir 'service\FocusGuardService.exe'
        $curSvc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
        if ($curSvc -and $curSvc.Status -eq 'Stopped' -and (Test-Path $svcExe)) {
            Invoke-Native 'sc.exe' @('start', 'FocusGuardService') | Out-Null
        }
    } catch { }
    if (-not $Silent) {
        Write-Host ''
        Read-Host 'Press Enter to close'
    }
    exit 1
} finally {
    if (Test-Path $LockFile) {
        Remove-Item -Force $LockFile -ErrorAction SilentlyContinue
    }
}
