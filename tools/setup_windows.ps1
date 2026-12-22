[CmdletBinding()]
param(
    [ValidateSet("auto", "local", "archive", "release", "build")]
    [string]$Source = "auto",

    [string]$Archive = "",
    [string]$Release = "latest",
    [string]$Repo = "GmeX1/zedlink",

    [ValidateSet("", "tailscale-funnel", "zrok", "cloudflare", "custom-proxy")]
    [string]$Exposure = "",

    [string]$PublicUrl = "",
    [string]$ZrokName = "",
    [string]$ListenAddr = "127.0.0.1:5790",
    [ValidateSet("all", "list")]
    [string]$Workspaces = "all",
    [string]$AllowedRoots = "",

    [switch]$NoRestart,
    [switch]$SkipPair,
    [switch]$Yes
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$script:InstalledReleaseTag = ""

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $ScriptDir
$InstallRoot = Join-Path $env:LOCALAPPDATA "ZedLink"
$BinDir = Join-Path $InstallRoot "bin"
$StateDir = Join-Path $InstallRoot "state"
$ProbeDir = Join-Path $StateDir "probe"
$ProbeSock = Join-Path $ProbeDir "zedlink.sock"
$RuntimePath = Join-Path $InstallRoot "runtime.json"
$TaskName = "ZedLinkGateway"
$ZrokTaskName = "ZedLinkZrok"

function Prompt-Text($Label, $DefaultValue) {
    if ($Yes) { return $DefaultValue }
    $ans = Read-Host "$Label [$DefaultValue]"
    if ([string]::IsNullOrWhiteSpace($ans)) { return $DefaultValue }
    return $ans.Trim()
}

function Prompt-Yes($Label, $DefaultYes = $true) {
    if ($Yes) { return $DefaultYes }
    $suffix = if ($DefaultYes) { "[Y/n]" } else { "[y/N]" }
    $ans = Read-Host "$Label $suffix"
    if ([string]::IsNullOrWhiteSpace($ans)) { return $DefaultYes }
    return $ans.Trim().ToLower() -in @("y", "yes")
}

function Find-LocalFile($Candidates) {
    foreach ($p in $Candidates) {
        if (Test-Path $p -PathType Leaf) { return (Resolve-Path $p).Path }
    }
    return $null
}

function Set-PrivateAcl($Directory) {
    New-Item -ItemType Directory -Force -Path $Directory | Out-Null
    $userSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    & icacls $Directory /inheritance:r /grant:r "*${userSid}:(OI)(CI)F" /grant:r "*S-1-5-18:(OI)(CI)F" | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "icacls failed for '$Directory' (exit $LASTEXITCODE)"
    }
}

function Install-FromZip($ZipPath) {
    if (-not (Test-Path $ZipPath)) { throw "Archive not found: $ZipPath" }
    $tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("zedlink-extract-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    try {
        Expand-Archive -Path $ZipPath -DestinationPath $tmp -Force
        $zed = Get-ChildItem -Path $tmp -Recurse -Filter "zed.exe" | Select-Object -First 1
        $gw = Get-ChildItem -Path $tmp -Recurse -Filter "zedlink-gateway.exe" | Select-Object -First 1
        if (-not $zed -or -not $gw) {
            throw "Archive does not contain both zed.exe and zedlink-gateway.exe"
        }
        New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
        Copy-Item -Force $zed.FullName (Join-Path $BinDir "zed.exe")
        Copy-Item -Force $gw.FullName (Join-Path $BinDir "zedlink-gateway.exe")
    } finally {
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmp
    }
}

function Download-ReleaseZip {
    $resolvedTag = $Release
    if ($Release -eq "latest") {
        try {
            $relInfo = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers @{ "User-Agent" = "ZedLink-Windows" } -TimeoutSec 10
            if ($relInfo.tag_name) { $resolvedTag = "$($relInfo.tag_name)" }
        } catch {}
    }
    $script:InstalledReleaseTag = if ($resolvedTag -and $resolvedTag -ne "latest") { $resolvedTag } else { "" }
    $baseUrl = if ($Release -eq "latest") {
        "https://github.com/$Repo/releases/latest/download"
    } else {
        "https://github.com/$Repo/releases/download/$Release"
    }
    $tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("zedlink-dl-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    $prevProgress = $ProgressPreference
    $ProgressPreference = "SilentlyContinue"
    try {
        $zipFile = Join-Path $tmp "zedlink-windows-x86_64.zip"
        $sumsFile = Join-Path $tmp "SHA256SUMS"
        Write-Host "Downloading $baseUrl/zedlink-windows-x86_64.zip ..."
        Invoke-WebRequest -Uri "$baseUrl/zedlink-windows-x86_64.zip" -OutFile $zipFile -UseBasicParsing
        try {
            Invoke-WebRequest -Uri "$baseUrl/SHA256SUMS" -OutFile $sumsFile -UseBasicParsing
        } catch {
            throw "Failed to download SHA256SUMS ($($_.Exception.Message)); aborting installation."
        }
        $expectedLine = Get-Content $sumsFile | Where-Object { $_ -match "^[0-9a-fA-F]{64}\s+\*?zedlink-windows-x86_64\.zip$" } | Select-Object -First 1
        if (-not $expectedLine) {
            throw "SHA256SUMS does not contain a valid checksum for zedlink-windows-x86_64.zip."
        }
        $expectedHash = ($expectedLine -split "\s+")[0].ToLower()
        $actualHash = (Get-FileHash -Algorithm SHA256 -Path $zipFile).Hash.ToLower()
        if ($expectedHash -ne $actualHash) {
            throw "SHA256 mismatch! Expected $expectedHash, got $actualHash"
        }
        Write-Host "SHA256 verified OK."
        Install-FromZip $zipFile
    } finally {
        $ProgressPreference = $prevProgress
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmp
    }
}

Write-Host ""
Write-Host "=== ZedLink Windows Setup ==="
Write-Host "Bundle / repository: $RepoRoot"
Write-Host ""

$localZed = Find-LocalFile @(
    (Join-Path $RepoRoot "bin\zed.exe"),
    (Join-Path $RepoRoot "zed-source\target\release-fast\zed.exe"),
    (Join-Path $RepoRoot "zed-source\target\release\zed.exe")
)
$localGw = Find-LocalFile @(
    (Join-Path $RepoRoot "bin\zedlink-gateway.exe"),
    (Join-Path $RepoRoot "gateway\target\release\zedlink-gateway.exe")
)

if ($Archive) { $Source = "archive" }
if ($Source -eq "auto") {
    if ($localZed -and $localGw) {
        $Source = "local"
    } elseif (-not $Yes) {
        Write-Host "No prebuilt binaries found locally."
        Write-Host "  1) Download prebuilt release from GitHub ($Repo)"
        Write-Host "  2) Build from source locally (requires Rust + Visual Studio C++ Build Tools)"
        $choice = Prompt-Text "Choose binary source (1 or 2)" "1"
        $Source = if ($choice -eq "2") { "build" } else { "release" }
    } else {
        $Source = "release"
    }
}

switch ($Source) {
    "local" {
        if (-not $localZed -or -not $localGw) { throw "Local binaries zed.exe / zedlink-gateway.exe not found." }
        New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
        Copy-Item -Force $localZed (Join-Path $BinDir "zed.exe")
        Copy-Item -Force $localGw (Join-Path $BinDir "zedlink-gateway.exe")
    }
    "archive" {
        Install-FromZip $Archive
    }
    "release" {
        Download-ReleaseZip
    }
    "build" {
        if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
            throw "Rust (cargo) is required for -Source build. Install rustup + MSVC Build Tools or use -Source release."
        }
        Push-Location (Join-Path $RepoRoot "gateway")
        try { & cargo build --release } finally { Pop-Location }
        Push-Location (Join-Path $RepoRoot "zed-source")
        try { & cargo build --profile release-fast -p zed --locked } finally { Pop-Location }
        New-Item -ItemType Directory -Force -Path $BinDir | Out-Null
        Copy-Item -Force (Join-Path $RepoRoot "zed-source\target\release-fast\zed.exe") (Join-Path $BinDir "zed.exe")
        Copy-Item -Force (Join-Path $RepoRoot "gateway\target\release\zedlink-gateway.exe") (Join-Path $BinDir "zedlink-gateway.exe")
    }
}

$ZedBin = Join-Path $BinDir "zed.exe"
$GwBin = Join-Path $BinDir "zedlink-gateway.exe"
Copy-Item -Force (Join-Path $ScriptDir "zedlink-ctl.ps1") (Join-Path $InstallRoot "zedlink-ctl.ps1")

Write-Host "Installed patched Zed: $ZedBin"
Write-Host "Installed gateway:     $GwBin"
Write-Host ""

# --- Exposure mode ---
if (-not $Exposure) {
    if ($Yes) {
        $Exposure = "tailscale-funnel"
    } else {
        Write-Host "Select remote access mode for your phone:"
        Write-Host "  1) tailscale-funnel  — Automatic HTTPS via Tailscale Funnel"
        Write-Host "  2) zrok              — Open-source zrok2 tunnel (free permanent HTTPS, VPN-friendly)"
        Write-Host "  3) cloudflare        — Cloudflare Tunnel (cloudflared) in front of loopback"
        Write-Host "  4) custom-proxy      — Your own VPS / Caddy / Nginx / frp / autossh"
        $choice = Prompt-Text "Choose exposure mode (1-4)" "1"
        $Exposure = switch ($choice) {
            "2" { "zrok" }
            "3" { "cloudflare" }
            "4" { "custom-proxy" }
            default { "tailscale-funnel" }
        }
    }
}

$ZrokBin = ""
if ($Exposure -eq "tailscale-funnel") {
    if (-not $PublicUrl) {
        if (-not (Get-Command tailscale -ErrorAction SilentlyContinue)) {
            throw "tailscale.exe not found. Install Tailscale for Windows or choose -Exposure zrok / cloudflare / custom-proxy."
        }
        $ts = (& tailscale status --json) | ConvertFrom-Json
        $rawDns = if ($ts -and $ts.Self) { $ts.Self.DNSName } else { $null }
        if ([string]::IsNullOrWhiteSpace($rawDns)) {
            throw "Could not determine Tailscale MagicDNS hostname. Sign into Tailscale and enable MagicDNS first."
        }
        $dns = "$rawDns".TrimEnd(".")
        $PublicUrl = "https://$dns"
    }
    if (-not $NoRestart) {
        Write-Host "Configuring Tailscale Funnel -> http://$ListenAddr ..."
        & tailscale funnel --bg "http://$ListenAddr"
    }
} elseif ($Exposure -eq "zrok") {
    $zrokCmd = Get-Command zrok2 -ErrorAction SilentlyContinue
    if (-not $zrokCmd) { $zrokCmd = Get-Command zrok -ErrorAction SilentlyContinue }
    if (-not $zrokCmd) {
        throw "zrok2.exe not found. Download zrok v2 from https://github.com/openziti/zrok/releases, add it to PATH, and run 'zrok2 enable <TOKEN>'."
    }
    $ZrokBin = $zrokCmd.Source
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $statusText = (& $ZrokBin status 2>&1) -join "`n"
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($statusText -notmatch "Account Token") {
        throw "zrok2 is not enabled yet. Sign up at https://myzrok.io and run: zrok2 enable <ACCOUNT_TOKEN>"
    }
    if (-not $ZrokName) {
        $rand = -join ((97..122) + (48..57) | Get-Random -Count 8 | ForEach-Object { [char]$_ })
        $ZrokName = Prompt-Text "Enter reserved zrok2 name (subdomain under .shares.zrok.io)" "zedlink-$rand"
    }
    if ($ZrokName -notmatch "^[a-zA-Z0-9:_-]+$") {
        throw "Invalid zrok2 name (allowed: letters, digits, :, _, -): $ZrokName"
    }
    $zrokPlain = ($ZrokName -split ":")[-1]
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $existingNames = (& $ZrokBin list names 2>&1) -join "`n"
    } finally {
        $ErrorActionPreference = $prevEap
    }
    if ($existingNames -notmatch "(?m)(^|\s)$([Regex]::Escape($zrokPlain))(\s|$)") {
        Write-Host "Reserving permanent zrok2 name '$zrokPlain'..."
        & $ZrokBin create name $zrokPlain
    }
    if (-not $PublicUrl) {
        $PublicUrl = "https://$zrokPlain.shares.zrok.io"
    }
} else {
    if (-not $PublicUrl) {
        $PublicUrl = Prompt-Text "Enter your public HTTPS URL (e.g. https://zed.example.com)" ""
    }
    if ($PublicUrl -notmatch "^https://\S+$") {
        throw "PublicUrl must start with https:// (got: $PublicUrl)"
    }
}
$PublicUrl = $PublicUrl.TrimEnd("/")

# --- Private state directories with Windows ACL ---
Set-PrivateAcl $StateDir
Set-PrivateAcl $ProbeDir

# --- Update %APPDATA%\Zed\settings.json safely ---
$ZedSettingsPath = Join-Path $env:APPDATA "Zed\settings.json"
New-Item -ItemType Directory -Force -Path (Split-Path $ZedSettingsPath) | Out-Null

$settingsObj = @{}
$canWriteSettings = $true
if (Test-Path $ZedSettingsPath) {
    try {
        $rawSettings = Get-Content -Raw -Path $ZedSettingsPath
        $parsed = $rawSettings | ConvertFrom-Json
        foreach ($prop in $parsed.PSObject.Properties) {
            $settingsObj[$prop.Name] = $prop.Value
        }
    } catch {
        $canWriteSettings = $false
        Write-Warning "$ZedSettingsPath contains JSONC comments or syntax; leaving it untouched."
        Write-Host "Please add this block to $ZedSettingsPath :"
        Write-Host (@{
            auto_update = $false
            zedlink = @{
                enabled = $true
                state_directory = $StateDir
                auto_expose = $true
                allow_all_workspaces = ($Workspaces -eq "all")
                start_gateway_on_launch = $false
            }
        } | ConvertTo-Json -Depth 4)
    }
}

if ($canWriteSettings) {
    if (-not $settingsObj.ContainsKey("auto_update")) {
        $settingsObj["auto_update"] = $false
    }
    $zedlinkCfg = @{}
    if ($settingsObj.ContainsKey("zedlink") -and $settingsObj["zedlink"]) {
        foreach ($prop in $settingsObj["zedlink"].PSObject.Properties) {
            $zedlinkCfg[$prop.Name] = $prop.Value
        }
    }
    $zedlinkCfg["enabled"] = $true
    $zedlinkCfg["state_directory"] = $StateDir
    if (-not $zedlinkCfg.ContainsKey("auto_expose")) { $zedlinkCfg["auto_expose"] = $true }
    if (-not $zedlinkCfg.ContainsKey("start_gateway_on_launch")) { $zedlinkCfg["start_gateway_on_launch"] = $false }
    if ($Workspaces -eq "all" -and [string]::IsNullOrWhiteSpace($AllowedRoots)) {
        $zedlinkCfg["allow_all_workspaces"] = $true
    } else {
        $zedlinkCfg["allow_all_workspaces"] = $false
        $zedlinkCfg["allowed_project_roots"] = @($AllowedRoots -split "," | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    }
    $settingsObj["zedlink"] = $zedlinkCfg
    if (Test-Path $ZedSettingsPath) {
        Copy-Item -Force $ZedSettingsPath "$ZedSettingsPath.zedlink-bak"
    }
    [System.IO.File]::WriteAllText(
        $ZedSettingsPath,
        ($settingsObj | ConvertTo-Json -Depth 8) + "`n",
        [System.Text.UTF8Encoding]::new($false)
    )
    Write-Host "Updated Zed settings: $ZedSettingsPath"
}

# --- Save runtime.json ---
$LanPort = 5791
$runtime = @{
    zed_bin = $ZedBin
    gateway_bin = $GwBin
    state_dir = $StateDir
    probe_sock = $ProbeSock
    listen_addr = $ListenAddr
    lan_port = $LanPort
    public_url = $PublicUrl
    exposure = $Exposure
    zrok_bin = $ZrokBin
    zrok_name = $ZrokName
    github_repo = $Repo
    release_tag = $script:InstalledReleaseTag
}
$runtime | ConvertTo-Json -Depth 4 | Set-Content -Encoding UTF8 -Path $RuntimePath
if ($script:InstalledReleaseTag) {
    $script:InstalledReleaseTag | Set-Content -Encoding ASCII -Path (Join-Path $StateDir "release-version")
}

# --- Create Start Menu & Desktop shortcuts ---
$wsh = New-Object -ComObject WScript.Shell
foreach ($shortcutPath in @(
    (Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\ZedLink.lnk"),
    (Join-Path ([Environment]::GetFolderPath("Desktop")) "ZedLink.lnk")
)) {
    $sc = $wsh.CreateShortcut($shortcutPath)
    $sc.TargetPath = $ZedBin
    $sc.WorkingDirectory = $env:USERPROFILE
    $sc.Description = "Zed v1.33.0 with native ZedLink remote Agent bridge"
    $sc.IconLocation = "$ZedBin,0"
    $sc.Save()
    Write-Host "Created shortcut: $shortcutPath"
}

# --- Register Scheduled Task for zedlink-gateway.exe ---
[Environment]::SetEnvironmentVariable("ZEDLINK_LAN_PORT", "$LanPort", "User")
$gwArgs = "serve-loopback $ListenAddr $PublicUrl `"$ProbeSock`" `"$StateDir`""
$action = New-ScheduledTaskAction -Execute $GwBin -Argument $gwArgs
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit (New-TimeSpan -Days 3650)
try {
    Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Settings $settings -Description "ZedLink Gateway ($Exposure)" -Force | Out-Null
    Write-Host "Registered Scheduled Task: $TaskName (starts automatically at logon)"
} catch {
    Write-Warning "Could not register Scheduled Task ($($_.Exception.Message)); gateway can still be started via zedlink-ctl.ps1."
}

if ($Exposure -eq "zrok" -and $ZrokBin -and $ZrokName) {
    $nameSel = if ($ZrokName -match ":") { $ZrokName } else { "public:$ZrokName" }
    $ctlPath = Join-Path $InstallRoot "zedlink-ctl.ps1"
    $zrokArgs = "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$ctlPath`" run-zrok"
    $zrokAction = New-ScheduledTaskAction -Execute "powershell.exe" -Argument $zrokArgs
    $zrokSettings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 5) -ExecutionTimeLimit (New-TimeSpan -Days 3650)
    try {
        Register-ScheduledTask -TaskName $ZrokTaskName -Action $zrokAction -Trigger $trigger -Settings $zrokSettings -Description "ZedLink zrok2 Tunnel ($nameSel)" -Force | Out-Null
        Write-Host "Registered Scheduled Task: $ZrokTaskName (starts automatically at logon with stale-share cleanup and backoff)"
    } catch {
        Write-Warning "Could not register Scheduled Task $ZrokTaskName ($($_.Exception.Message))."
    }
}

if (-not $NoRestart) {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $InstallRoot "zedlink-ctl.ps1") restart-gateway
    try {
        & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $InstallRoot "zedlink-ctl.ps1") enable-update-notifications
    } catch {
        Write-Warning "Could not register update notification task ($($_.Exception.Message))."
    }
}

if ($Exposure -eq "cloudflare") {
    Write-Host ""
    Write-Host "=== Cloudflare Tunnel next step ==="
    Write-Host "Point your Cloudflare Tunnel to http://$ListenAddr (for $PublicUrl), e.g.:"
    Write-Host "  cloudflared tunnel run <YOUR_TUNNEL_NAME>"
} elseif ($Exposure -eq "custom-proxy") {
    Write-Host ""
    Write-Host "=== Custom Reverse Proxy (VPS) next step ==="
    Write-Host "Forward $ListenAddr to your VPS (WireGuard / frp / rathole / autossh -R) and proxy $($PublicUrl -replace '^https://','') -> http://$ListenAddr."
}

Write-Host ""
Write-Host "=== Setup complete ==="
Write-Host "1. Open 'ZedLink' from Desktop or Start Menu."
Write-Host "2. Check status: powershell -File `"$InstallRoot\zedlink-ctl.ps1`" status"
Write-Host "3. Pair phone:   powershell -File `"$InstallRoot\zedlink-ctl.ps1`" pair"

if (-not $SkipPair -and -not $NoRestart -and (Prompt-Yes "Generate a pairing code for your phone now?" $true)) {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $InstallRoot "zedlink-ctl.ps1") pair
}
