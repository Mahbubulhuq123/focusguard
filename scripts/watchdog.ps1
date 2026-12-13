# FocusGuard Watchdog (invoked every minute under NT AUTHORITY\SYSTEM)
$svc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
if ($svc -and $svc.Status -ne 'Running') {
    Start-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
}
