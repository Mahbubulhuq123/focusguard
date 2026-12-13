# FocusGuard Verified Uninstaller (Master Password or Accountability Partner Telegram OTP)
$ErrorActionPreference = 'Stop'

Write-Host ''
Write-Host '=== FocusGuard Uninstaller ===' -ForegroundColor Yellow

$protectionOn = $true
$partnerOn = $false
$partnerName = 'Partner'
$partnerLabel = 'Telegram'
try {
    $st = Invoke-RestMethod -Method Get -Uri 'http://127.0.0.1:48291/api/status' -TimeoutSec 2
    if ($st) {
        if ($null -ne $st.uninstallProtectionEnabled) {
            $protectionOn = [bool]$st.uninstallProtectionEnabled
        }
        if ($st.partner -and $st.partner.enabled) {
            $partnerOn = $true
            if ($st.partner.partnerName) { $partnerName = $st.partner.partnerName }
            if ($st.partner.providerLabel) {
                $partnerLabel = $st.partner.providerLabel
            } elseif ($st.partner.provider -eq 'email') {
                $partnerLabel = 'Email'
            }
        }
    }
} catch { }

if (-not $protectionOn) {
    Write-Host 'Uninstall Protection is currently OFF.' -ForegroundColor Cyan
    $confirm = Read-Host 'Type YES to uninstall FocusGuard'
    if ($confirm -ne 'YES') {
        Write-Host 'Uninstall cancelled.' -ForegroundColor Yellow
        exit 0
    }
    $body = '{}'
} else {
    if ($partnerOn) {
        Write-Host "Accountability Partner Lock is active ($partnerName via $partnerLabel)." -ForegroundColor Cyan
        Write-Host "Sending a 6-digit uninstall approval code to $partnerName on $partnerLabel..."
        try {
            Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:48291/api/partner/request-otp' -ContentType 'application/json' -Body '{"purpose":"uninstall"}' | Out-Null
            Write-Host "6-digit uninstall approval code sent to $partnerName on $partnerLabel (valid 5 min)." -ForegroundColor Green
        } catch {
            $errMsg = $_.Exception.Message
            if ($_.ErrorDetails -and $_.ErrorDetails.Message) { $errMsg = $_.ErrorDetails.Message }
            Write-Host "Could not send $partnerLabel code ($errMsg). You can still use your 24-character Recovery Code." -ForegroundColor Yellow
        }
        Write-Host ''
        $promptText = "Enter Partner 6-digit $partnerLabel code (or Recovery Code)"
    } else {
        Write-Host 'Removing FocusGuard requires your Master Password or 24-character Emergency Recovery Code.'
        Write-Host ''
        $promptText = 'Enter Master Password or Recovery Code'
    }

    $sec = Read-Host -Prompt $promptText -AsSecureString
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
    try {
        $plain = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }

    $body = @{ password = $plain } | ConvertTo-Json -Compress
    $plain = ''
}

try {
    $resp = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:48291/api/uninstall' -ContentType 'application/json' -Body $body
    if ($resp.ok) {
        Write-Host 'Password verified. Cleaning hosts, HKLM browser policies, watchdog task, and service...' -ForegroundColor Green
        Start-Sleep -Seconds 5
        $svc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
        if (-not $svc) {
            Write-Host 'FocusGuard has been cleanly uninstalled. Restart browsers to clear cached policies.' -ForegroundColor Green
        } else {
            Write-Host 'Cleanup is finishing in the background; re-check Services in a few seconds.' -ForegroundColor Cyan
        }
    }
} catch {
    $msg = $_.Exception.Message
    if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
        $msg = $_.ErrorDetails.Message
    }
    Write-Host "Uninstall rejected: $msg" -ForegroundColor Red
    exit 1
}
