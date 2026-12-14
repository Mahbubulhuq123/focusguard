# FocusGuard Diagnostics / Health Check (PowerShell 5.1 compatible, read-only)
param([switch]$Pause)

$ErrorActionPreference = 'SilentlyContinue'
$DataDir = 'C:\ProgramData\FocusGuard'
$HostsPath = 'C:\Windows\System32\drivers\etc\hosts'

function Write-Check([string]$Level, [string]$Label, [string]$Detail) {
    $color = switch ($Level) {
        'OK'   { 'Green' }
        'WARN' { 'Yellow' }
        default { 'Red' }
    }
    Write-Host ("[{0,-4}] {1}: {2}" -f $Level, $Label, $Detail) -ForegroundColor $color
}

Write-Host ''
Write-Host '=== FocusGuard Doctor ===' -ForegroundColor Cyan

# 1. Windows Service
$svc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
if (-not $svc) {
    Write-Check 'FAIL' 'Windows Service' 'FocusGuardService is not installed (run Install-FocusGuard.cmd).'
} elseif ($svc.Status -eq 'Running') {
    Write-Check 'OK' 'Windows Service' 'FocusGuardService is Running.'
} else {
    Write-Check 'FAIL' 'Windows Service' "FocusGuardService status is $($svc.Status)."
}

# 2. Watchdog Scheduled Task
$taskOut = (schtasks.exe /Query /TN 'FocusGuardWatchdog' /FO LIST 2>&1 | Out-String)
if ($LASTEXITCODE -eq 0 -and $taskOut) {
    $m = [regex]::Match($taskOut, '(?m)^Status:\s*(.+)$')
    $statusLine = if ($m.Success) { $m.Groups[1].Value.Trim() } else { 'Registered' }
    Write-Check 'OK' 'Watchdog Task' "FocusGuardWatchdog present ($statusLine)."
} elseif ($taskOut -match 'Access is denied') {
    Write-Check 'OK' 'Watchdog Task' 'FocusGuardWatchdog exists (SYSTEM-owned; run elevated for details).'
} else {
    Write-Check 'WARN' 'Watchdog Task' 'FocusGuardWatchdog scheduled task not found (run Update-FocusGuard.cmd to repair).'
}

# 3. Local Daemon API
$status = $null
try {
    $status = Invoke-RestMethod -Method Get -Uri 'http://127.0.0.1:48291/api/status' -TimeoutSec 3
    $modeText = if ($status.active) { "ACTIVE ($($status.activeScheduleName))" } else { 'Idle (Free Time)' }
    Write-Check 'OK' 'Local Daemon' "v$($status.version) online on 127.0.0.1:48291 — $modeText"
    if ($status.clockTampered) {
        Write-Check 'FAIL' 'Clock Guard' "Clock tamper lock active: $($status.clockTamperReason)"
    } else {
        Write-Check 'OK' 'Clock Guard' 'System clock healthy.'
    }
    if ($status.configTampered) {
        Write-Check 'FAIL' 'Config HMAC' 'Config signature mismatch — fail-closed lock active.'
    } else {
        Write-Check 'OK' 'Config HMAC' 'Integrity verified.'
    }
    if ($status.shieldLocked) {
        Write-Check 'OK' 'Shield Lock' 'HKLM policies & ACLs locked.'
    } else {
        Write-Check 'WARN' 'Shield Lock' 'Not activated yet — load extension in browsers, then click Activate Shield Lock in dashboard.'
    }

    if ($status.partner -and $status.partner.enabled) {
        $pName = if ($status.partner.partnerName) { $status.partner.partnerName } else { 'Partner' }
        $pLabel = if ($status.partner.providerLabel) { $status.partner.providerLabel } elseif ($status.partner.provider -eq 'email') { 'Email' } else { 'Telegram' }
        $emNote = ''
        if ($status.partner.emergencyReady) {
            $emNote = ' [72h Emergency Escape READY]'
        } elseif ([long]$status.partner.emergencyUnlockAt -gt [long]$status.serverTime) {
            $emNote = ' [72h Emergency Escape running]'
        }
        Write-Check 'OK' 'Protection Mode' "Active ($pName via $pLabel OTP + Tamper Alerts)$emNote"
    } else {
        Write-Check 'OK' 'Protection Mode' 'Master Password'
    }

    foreach ($b in @('brave', 'edge', 'chrome')) {
        $hb = $status.heartbeats.$b
        if ($hb.online) {
            Write-Check 'OK' "Heartbeat ($b)" 'Extension online.'
        } elseif ($hb.running) {
            Write-Check 'FAIL' "Heartbeat ($b)" 'Browser is running without extension heartbeat (YouTube fail-closed if focus active).'
        } else {
            Write-Check 'OK' "Heartbeat ($b)" 'Browser closed.'
        }
    }
} catch {
    Write-Check 'FAIL' 'Local Daemon' 'Not responding at http://127.0.0.1:48291/api/status.'
}

# 4. HKLM Browser Policies
$policyMap = @{
    Chrome = 'HKLM:\SOFTWARE\Policies\Google\Chrome'
    Brave  = 'HKLM:\SOFTWARE\Policies\BraveSoftware\Brave'
    Edge   = 'HKLM:\SOFTWARE\Policies\Microsoft\Edge'
}
foreach ($name in @('Brave', 'Edge', 'Chrome')) {
    $p = Get-ItemProperty -Path $policyMap[$name] -ErrorAction SilentlyContinue
    if ($p -and $p.DnsOverHttpsMode -eq 'off' -and $p.IncognitoModeAvailability -eq 1) {
        $hasBlocklist = Test-Path "$($policyMap[$name])\URLBlocklist"
        $extState = if ($hasBlocklist) { 'legacy URLBlocklist present (will clear on next tick)' } else { '//extensions unlocked' }
        Write-Check 'OK' "HKLM Policy ($name)" "DoH=off, Incognito=disabled, $extState."
    } else {
        Write-Check 'WARN' "HKLM Policy ($name)" 'Shield policies not active.'
    }
}

# 5. Windows hosts file
if (Test-Path $HostsPath) {
    $rawHosts = Get-Content -Path $HostsPath -Raw
    if ($rawHosts -and $rawHosts.Contains('# >>> FOCUSGUARD START >>>')) {
        $count = ([regex]::Matches($rawHosts, '^0\.0\.0\.0 ', [System.Text.RegularExpressions.RegexOptions]::Multiline)).Count
        Write-Check 'OK' 'Windows hosts' "FocusGuard block section active ($count IPv4 entries)."
    } else {
        Write-Check 'OK' 'Windows hosts' 'Clean (no active FocusGuard entries).'
    }
}

# 6. Recent Service Log
$logPath = Join-Path $DataDir 'service.log'
if (Test-Path $logPath) {
    Write-Host ''
    Write-Host '--- Recent service.log (last 8 lines) ---' -ForegroundColor DarkGray
    Get-Content -Path $logPath -Tail 8 | ForEach-Object { Write-Host "  $_" -ForegroundColor Gray }
}

Write-Host ''
if ($Pause) {
    Read-Host 'Press Enter to close'
}
