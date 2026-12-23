# Shared PowerShell 5.1 helpers for FocusGuard installer & updater

function Invoke-Native([string]$Exe, [string[]]$Arguments) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $Exe @Arguments 2>&1 | Out-Null
        return $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
}

function Assert-AdminElevation([string]$ScriptPath) {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    if (-not ($identity.IsSystem -or $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator))) {
        Write-Host 'Requesting Administrator privileges...' -ForegroundColor Yellow
        Start-Process powershell.exe -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$ScriptPath`""
        exit 0
    }
}

function Resolve-MachineNodeExe {
    $defaultPath = 'C:\Program Files\nodejs\node.exe'
    if (Test-Path $defaultPath) { return $defaultPath }
    $cmd = Get-Command node -ErrorAction SilentlyContinue
    if ($cmd -and (Test-Path $cmd.Source)) {
        if ($cmd.Source -like "$env:USERPROFILE*") {
            Write-Host "WARNING: Node.js is installed under your user profile ($($cmd.Source)). A machine-wide install under C:\Program Files\nodejs\ is recommended for NT AUTHORITY\SYSTEM." -ForegroundColor Yellow
        }
        return $cmd.Source
    }
    throw 'Node.js not found. Install Node.js (LTS/Current) for all users first.'
}

function Read-PlainSecret([string]$Prompt) {
    $sec = Read-Host -Prompt $Prompt -AsSecureString
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
    try {
        return [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
}

function Get-FocusGuardVersion([string]$RepoRoot) {
    $pkgPath = Join-Path $RepoRoot 'package.json'
    if (Test-Path $pkgPath) {
        try {
            $pkg = Get-Content $pkgPath -Raw | ConvertFrom-Json
            if ($pkg.version) { return [string]$pkg.version }
        } catch { }
    }
    return '1.0.0'
}

function Stop-FocusGuardAppAndWait {
    # Give FocusGuardApp + watchdog up to 1.6s to notice updating.lock and release PROCESS_TERMINATE deny DACL cleanly.
    for ($i = 0; $i -lt 8; $i++) {
        if (-not (Get-Process -Name 'FocusGuardApp' -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 200
    }
    Stop-Process -Name 'FocusGuardApp' -Force -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 25; $i++) {
        if (-not (Get-Process -Name 'FocusGuardApp' -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 200
    }
    Start-Sleep -Milliseconds 300
}

function Stop-FocusGuardServiceAndWait {
    $svc = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
    if ($svc -and $svc.Status -ne 'Stopped') {
        Invoke-Native 'sc.exe' @('stop', 'FocusGuardService') | Out-Null
        for ($i = 0; $i -lt 30; $i++) {
            Start-Sleep -Milliseconds 500
            $cur = Get-Service -Name 'FocusGuardService' -ErrorAction SilentlyContinue
            if (-not $cur -or $cur.Status -eq 'Stopped') { break }
        }
    }
    # Ensure FocusGuardService.exe process and child daemon node.exe have released all file handles.
    for ($i = 0; $i -lt 25; $i++) {
        if (-not (Get-Process -Name 'FocusGuardService' -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 200
    }
    if (Get-Process -Name 'FocusGuardService' -ErrorAction SilentlyContinue) {
        Stop-Process -Name 'FocusGuardService' -Force -ErrorAction SilentlyContinue
        for ($i = 0; $i -lt 10; $i++) {
            if (-not (Get-Process -Name 'FocusGuardService' -ErrorAction SilentlyContinue)) { break }
            Start-Sleep -Milliseconds 200
        }
    }
    try {
        Get-CimInstance Win32_Process -Filter "Name='node.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.CommandLine -and $_.CommandLine -match 'FocusGuard\\daemon' } |
            ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    } catch { }
    Start-Sleep -Milliseconds 400
}

function Copy-FocusGuardRuntime([string]$RepoRoot, [string]$DataDir, [string]$NodeExe) {
    New-Item -ItemType Directory -Force -Path $DataDir | Out-Null
    Stop-FocusGuardServiceAndWait
    Stop-FocusGuardAppAndWait

    # Preserve existing extension/token.json during updates so browsers keep valid heartbeats.
    $tokenPath = Join-Path $DataDir 'extension\token.json'
    $savedToken = $null
    if (Test-Path $tokenPath) {
        $savedToken = Get-Content -Path $tokenPath -Raw
    }

    foreach ($sub in @('app', 'daemon', 'dashboard', 'extension', 'service')) {
        $src  = Join-Path $RepoRoot $sub
        $dest = Join-Path $DataDir $sub
        New-Item -ItemType Directory -Force -Path $dest | Out-Null
        $roboArgs = @($src, $dest, '/MIR', '/R:5', '/W:1', '/NFL', '/NDL', '/NJH', '/NJS', '/NP')
        if ($sub -eq 'app')       { $roboArgs += @('/XF', 'FocusGuardApp.exe') }
        if ($sub -eq 'extension') { $roboArgs += @('/XF', 'token.json') }
        if ($sub -eq 'service')   { $roboArgs += @('/XF', 'node-path.txt', 'FocusGuardService.exe') }
        $rc = Invoke-Native 'robocopy.exe' $roboArgs
        if ($rc -ge 8) {
            throw "Failed to sync $sub directory into $dest (robocopy exit code $rc)."
        }
    }

    if ($null -ne $savedToken) {
        Set-Content -Path $tokenPath -Value $savedToken -Encoding UTF8 -NoNewline
    }

    # Copy self-contained maintenance scripts and package.json into runtime directory.
    $scriptsDest = Join-Path $DataDir 'scripts'
    New-Item -ItemType Directory -Force -Path $scriptsDest | Out-Null
    foreach ($s in @('uninstall.ps1', 'doctor.ps1', 'watchdog.ps1')) {
        Copy-Item -Force (Join-Path $RepoRoot "scripts\$s") (Join-Path $scriptsDest $s)
    }
    $pkgSrc = Join-Path $RepoRoot 'package.json'
    if (Test-Path $pkgSrc) {
        Copy-Item -Force $pkgSrc (Join-Path $DataDir 'package.json')
    }

    # Record resolved node.exe path and trusted source repo path for in-app self-updates.
    Set-Content -Path (Join-Path $DataDir 'service\node-path.txt') -Value $NodeExe -Encoding UTF8 -NoNewline
    if ($RepoRoot -notlike "$DataDir\update-staging*") {
        Set-Content -Path (Join-Path $DataDir 'source-path.txt') -Value $RepoRoot -Encoding UTF8 -NoNewline
    }
}

function Build-FocusGuardService([string]$DataDir) {
    $cscExe = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
    if (-not (Test-Path $cscExe)) {
        throw ".NET Framework C# compiler not found at $cscExe."
    }
    $svcOut = Join-Path $DataDir 'service\FocusGuardService.exe'
    $svcSrc = Join-Path $DataDir 'service\FocusGuardService.cs'
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        & $cscExe /nologo /target:exe /r:System.ServiceProcess.dll "/out:$svcOut" $svcSrc
        if ($LASTEXITCODE -eq 0) { return $svcOut }
        Start-Sleep -Seconds 1
    }
    throw 'Failed to compile FocusGuardService.cs.'
}

function Build-FocusGuardApp([string]$DataDir) {
    $cscExe = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
    if (-not (Test-Path $cscExe)) {
        throw ".NET Framework C# compiler not found at $cscExe."
    }
    $appDir = Join-Path $DataDir 'app'
    $appOut = Join-Path $appDir 'FocusGuardApp.exe'
    $icoPath = Join-Path $appDir 'focusguard.ico'
    $wpfDir = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\WPF'
    $src1 = Join-Path $appDir 'Program.cs'
    $src2 = Join-Path $appDir 'ApiClient.cs'
    $src3 = Join-Path $appDir 'MainForm.cs'
    $src4 = Join-Path $appDir 'ProcessGuard.cs'
    $src5 = Join-Path $appDir 'ExtensionGuard.cs'
    $src6 = Join-Path $appDir 'AppCatalog.cs'
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        & $cscExe /nologo /target:winexe "/win32icon:$icoPath" /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll /r:System.Xml.dll "/r:$wpfDir\UIAutomationClient.dll" "/r:$wpfDir\UIAutomationTypes.dll" "/r:$wpfDir\WindowsBase.dll" "/out:$appOut" $src1 $src2 $src3 $src4 $src5 $src6
        if ($LASTEXITCODE -eq 0) { return $appOut }
        Start-Sleep -Seconds 1
    }
    throw 'Failed to compile FocusGuardApp.exe.'
}

function Register-FocusGuardWatchdog([string]$DataDir) {
    $tr = "powershell.exe -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File $DataDir\scripts\watchdog.ps1"
    $code = Invoke-Native 'schtasks.exe' @('/Create', '/TN', 'FocusGuardWatchdog', '/SC', 'MINUTE', '/MO', '1', '/RU', 'SYSTEM', '/RL', 'HIGHEST', '/TR', $tr, '/F')
    if ($code -ne 0) {
        Write-Host 'WARNING: Failed to register FocusGuardWatchdog scheduled task.' -ForegroundColor Yellow
    }
}

function Register-WindowsIntegration([string]$DataDir, [string]$Version) {
    $startDir = 'C:\ProgramData\Microsoft\Windows\Start Menu\Programs\FocusGuard'
    New-Item -ItemType Directory -Force -Path $startDir | Out-Null

    # Remove legacy localhost .url shortcut if upgrading from an older install.
    $legacyUrl = Join-Path $startDir 'FocusGuard Dashboard.url'
    if (Test-Path $legacyUrl) { Remove-Item -Force $legacyUrl -ErrorAction SilentlyContinue }

    $appExe = Join-Path $DataDir 'app\FocusGuardApp.exe'
    $appIco = Join-Path $DataDir 'app\focusguard.ico'
    $iconLoc = if (Test-Path $appIco) { "$appIco,0" } else { "$appExe,0" }
    $wsh = New-Object -ComObject WScript.Shell

    # Start Menu native desktop app shortcut.
    $appLink = $wsh.CreateShortcut((Join-Path $startDir 'FocusGuard.lnk'))
    $appLink.TargetPath = $appExe
    $appLink.WorkingDirectory = (Join-Path $DataDir 'app')
    $appLink.IconLocation = $iconLoc
    $appLink.Description = 'FocusGuard Study & Work Shield'
    $appLink.Save()

    # Public Desktop shortcut so FocusGuard is 1 click away like SaveGaze.
    $deskLink = $wsh.CreateShortcut('C:\Users\Public\Desktop\FocusGuard.lnk')
    $deskLink.TargetPath = $appExe
    $deskLink.WorkingDirectory = (Join-Path $DataDir 'app')
    $deskLink.IconLocation = $iconLoc
    $deskLink.Description = 'FocusGuard Study & Work Shield'
    $deskLink.Save()

    # Start tray icon quietly on Windows login.
    Set-ItemProperty -Path 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Run' -Name 'FocusGuardApp' -Value "`"$appExe`" --tray"

    # PowerShell shortcuts for Doctor & Password-Protected Uninstall.
    $docLink = $wsh.CreateShortcut((Join-Path $startDir 'FocusGuard Doctor.lnk'))
    $docLink.TargetPath = 'powershell.exe'
    $docLink.Arguments = "-NoProfile -ExecutionPolicy Bypass -File `"$DataDir\scripts\doctor.ps1`" -Pause"
    $docLink.Save()

    $uninstLink = $wsh.CreateShortcut((Join-Path $startDir 'Uninstall FocusGuard.lnk'))
    $uninstLink.TargetPath = 'powershell.exe'
    $uninstLink.Arguments = "-NoProfile -ExecutionPolicy Bypass -File `"$DataDir\scripts\uninstall.ps1`""
    $uninstLink.Save()

    # Register in Windows Settings -> Apps & Features (Uninstall still requires Master Password).
    $regPath = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\FocusGuard'
    New-Item -Path $regPath -Force | Out-Null
    Set-ItemProperty -Path $regPath -Name 'DisplayName' -Value 'FocusGuard'
    Set-ItemProperty -Path $regPath -Name 'DisplayVersion' -Value $Version
    Set-ItemProperty -Path $regPath -Name 'DisplayIcon' -Value $iconLoc
    Set-ItemProperty -Path $regPath -Name 'Publisher' -Value 'FocusGuard Local'
    Set-ItemProperty -Path $regPath -Name 'InstallLocation' -Value $DataDir
    Set-ItemProperty -Path $regPath -Name 'NoModify' -Value 1 -Type DWord
    Set-ItemProperty -Path $regPath -Name 'NoRepair' -Value 1 -Type DWord
    Set-ItemProperty -Path $regPath -Name 'UninstallString' -Value "powershell.exe -NoProfile -ExecutionPolicy Bypass -File `"$DataDir\scripts\uninstall.ps1`""
    try { Start-Process -FilePath 'ie4uinit.exe' -ArgumentList '-show' -WindowStyle Hidden -ErrorAction SilentlyContinue } catch { }
}
