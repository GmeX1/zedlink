[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet("status", "pair", "start-gateway", "stop-gateway", "restart-gateway", "restart-zed", "restart-all", "logs", "uninstall", "help")]
    [string]$Command = "status",

    [int]$Delay = 3
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$InstallRoot = Join-Path $env:LOCALAPPDATA "ZedLink"
$RuntimePath = Join-Path $InstallRoot "runtime.json"
$TaskName = "ZedLinkGateway"

function Load-Runtime {
    if (-not (Test-Path $RuntimePath)) {
        throw "ZedLink is not configured yet ($RuntimePath missing). Run setup_windows.ps1 first."
    }
    return Get-Content -Raw -Path $RuntimePath | ConvertFrom-Json
}

function Stop-GatewayProcess($cfg) {
    try {
        if (Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue) {
            Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue | Out-Null
        }
    } catch {}
    $adminFile = Join-Path $cfg.state_dir "admin.sock"
    if ((Test-Path $adminFile) -and (Test-Path $cfg.gateway_bin)) {
        try { & $cfg.gateway_bin admin $cfg.state_dir shutdown | Out-Null } catch {}
        Start-Sleep -Milliseconds 400
    }
    Get-Process -Name "zedlink-gateway" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
}

function Start-GatewayProcess($cfg) {
    if (-not (Test-Path $cfg.gateway_bin)) {
        throw "Gateway binary not found: $($cfg.gateway_bin)"
    }
    $task = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
    if ($task) {
        Start-ScheduledTask -TaskName $TaskName
    } else {
        $args = @(
            "serve-loopback",
            $cfg.listen_addr,
            $cfg.public_url,
            $cfg.probe_sock,
            $cfg.state_dir
        )
        Start-Process -FilePath $cfg.gateway_bin -ArgumentList $args -WindowStyle Hidden
    }
    $healthUrl = "http://$($cfg.listen_addr)/v1/gateway"
    for ($i = 0; $i -lt 30; $i++) {
        try {
            $resp = Invoke-RestMethod -Uri $healthUrl -TimeoutSec 2
            if ($resp.gateway_id) {
                Write-Host "zedlink-gateway is UP on http://$($cfg.listen_addr) (public: $($cfg.public_url))"
                return
            }
        } catch {}
        Start-Sleep -Milliseconds 250
    }
    throw "zedlink-gateway did not respond on $healthUrl"
}

function Show-Status($cfg) {
    Write-Host "=== Configuration ==="
    Write-Host "Zed binary:   $($cfg.zed_bin)"
    Write-Host "Gateway bin:  $($cfg.gateway_bin)"
    Write-Host "Exposure:     $($cfg.exposure)"
    Write-Host "Public URL:   $($cfg.public_url)"
    Write-Host "Listen addr:  $($cfg.listen_addr)"
    Write-Host "State dir:    $($cfg.state_dir)"
    Write-Host ""
    Write-Host "=== Gateway ==="
    $gwProc = Get-Process -Name "zedlink-gateway" -ErrorAction SilentlyContinue
    if ($gwProc) {
        Write-Host "Process: running (PID $($gwProc.Id -join ', '))"
    } else {
        Write-Host "Process: NOT running"
    }
    try {
        $info = Invoke-RestMethod -Uri "http://$($cfg.listen_addr)/v1/gateway" -TimeoutSec 3
        Write-Host "Health:  OK (gateway_id=$($info.gateway_id))"
    } catch {
        Write-Host "Health:  UNREACHABLE on http://$($cfg.listen_addr)/v1/gateway"
    }
    Write-Host ""
    Write-Host "=== Patched Zed ==="
    $zedProc = Get-Process -Name "zed" -ErrorAction SilentlyContinue
    if ($zedProc) {
        Write-Host "Process: running (PID $($zedProc.Id -join ', '))"
    } else {
        Write-Host "Process: NOT running"
    }
    if (Test-Path $cfg.probe_sock) {
        Write-Host "Probe:   ready ($($cfg.probe_sock))"
    } else {
        Write-Host "Probe:   missing ($($cfg.probe_sock))"
    }
    if ($cfg.exposure -eq "tailscale-funnel" -and (Get-Command tailscale -ErrorAction SilentlyContinue)) {
        Write-Host ""
        Write-Host "=== Tailscale Funnel ==="
        & tailscale funnel status
    }
}

function Invoke-Pair($cfg) {
    $raw = & $cfg.gateway_bin admin $cfg.state_dir pair-short-code
    $pair = $raw | ConvertFrom-Json
    $gatewayId = ""
    try {
        $info = Invoke-RestMethod -Uri "http://$($cfg.listen_addr)/v1/gateway" -TimeoutSec 3
        $gatewayId = $info.gateway_id
    } catch {}
    $code = "$($pair.code)"
    $formatted = if ($code.Length -eq 10) { "$($code.Substring(0,5)) $($code.Substring(5,5))" } else { $code }
    Write-Host ""
    Write-Host "=== ZedLink Pair a Device ==="
    Write-Host "URL:        $($cfg.public_url)"
    Write-Host "Gateway ID: $gatewayId"
    Write-Host "Pair code:  $formatted  (valid for 5 minutes, single-use)"
    Write-Host ""
    Write-Host "On your phone: open $($cfg.public_url), install as Home Screen app, and enter the code above."
}

function Restart-PatchedZed($cfg, $delaySec) {
    if ($delaySec -gt 0) {
        Write-Host "Restarting patched Zed in ${delaySec}s..."
        Start-Sleep -Seconds $delaySec
    }
    Get-Process -Name "zed" -ErrorAction SilentlyContinue | Stop-Process -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 1
    Start-Process -FilePath $cfg.zed_bin
    Write-Host "Launched patched Zed: $($cfg.zed_bin)"
}

function Uninstall-ZedLink {
    $cfg = $null
    if (Test-Path $RuntimePath) { $cfg = Load-Runtime }
    if ($cfg) { Stop-GatewayProcess $cfg }
    try {
        Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
    } catch {}
    $startMenu = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\ZedLink.lnk"
    $desktop = Join-Path ([Environment]::GetFolderPath("Desktop")) "ZedLink.lnk"
    $legacyStartMenu = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\ZedLink — Patched Zed.lnk"
    $legacyDesktop = Join-Path ([Environment]::GetFolderPath("Desktop")) "ZedLink — Patched Zed.lnk"
    Remove-Item -Force -ErrorAction SilentlyContinue $startMenu, $desktop, $legacyStartMenu, $legacyDesktop
    Write-Host "Removed ZedLink shortcuts and Scheduled Task ($TaskName)."
    Write-Host "Preserved Zed settings and $InstallRoot\state."
}

if ($Command -eq "help") {
    Write-Host "Usage: powershell -File zedlink-ctl.ps1 <status|pair|start-gateway|stop-gateway|restart-gateway|restart-zed|restart-all|uninstall> [-Delay N]"
    exit 0
}

if ($Command -eq "uninstall") {
    Uninstall-ZedLink
    exit 0
}

$cfg = Load-Runtime
switch ($Command) {
    "status"          { Show-Status $cfg }
    "pair"            { Invoke-Pair $cfg }
    "start-gateway"   { Start-GatewayProcess $cfg }
    "stop-gateway"    { Stop-GatewayProcess $cfg; Write-Host "Gateway stopped." }
    "restart-gateway" { Stop-GatewayProcess $cfg; Start-GatewayProcess $cfg }
    "restart-zed"     { Restart-PatchedZed $cfg $Delay }
    "restart-all"     { Stop-GatewayProcess $cfg; Start-GatewayProcess $cfg; Restart-PatchedZed $cfg $Delay }
    "logs"            { Write-Host "State directory: $($cfg.state_dir)"; Get-ChildItem $cfg.state_dir }
}
