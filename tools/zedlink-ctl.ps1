[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet("status", "pair", "start-gateway", "stop-gateway", "restart-gateway", "restart-zed", "restart-all", "logs", "run-zrok", "check-update", "update", "notify-update", "enable-update-notifications", "disable-update-notifications", "uninstall", "help")]
    [string]$Command = "status",

    [int]$Delay = 3,
    [switch]$Force,
    [switch]$NoRestart
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$InstallRoot = Join-Path $env:LOCALAPPDATA "ZedLink"
$RuntimePath = Join-Path $InstallRoot "runtime.json"
$TaskName = "ZedLinkGateway"
$ZrokTaskName = "ZedLinkZrok"
$UpdateTaskName = "ZedLinkUpdateCheck"

function Load-Runtime {
    if (-not (Test-Path $RuntimePath)) {
        throw "ZedLink is not configured yet ($RuntimePath missing). Run setup_windows.ps1 first."
    }
    return Get-Content -Raw -Path $RuntimePath | ConvertFrom-Json
}

function Stop-GatewayProcess($cfg) {
    try {
        if (Get-ScheduledTask -TaskName $ZrokTaskName -ErrorAction SilentlyContinue) {
            Stop-ScheduledTask -TaskName $ZrokTaskName -ErrorAction SilentlyContinue | Out-Null
        }
    } catch {}
    if ($cfg.exposure -eq "zrok") {
        try {
            Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe'" -ErrorAction SilentlyContinue |
                Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -match "zedlink-ctl\.ps1.*run-zrok" } |
                ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
        } catch {}
        Get-Process -Name "zrok2","zrok" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
        $zrokBin = if ($cfg.PSObject.Properties["zrok_bin"]) { $cfg.zrok_bin } else { $null }
        $zrokName = if ($cfg.PSObject.Properties["zrok_name"]) { $cfg.zrok_name } else { $null }
        if ($zrokBin -and $zrokName -and (Test-Path $zrokBin)) {
            $nameSel = if ($zrokName -match ":") { $zrokName } else { "public:$zrokName" }
            $prevEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try { & $zrokBin delete share $nameSel 2>&1 | Out-Null } catch {} finally { $ErrorActionPreference = $prevEap }
        }
    }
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
    $lanPort = if ($cfg.PSObject.Properties["lan_port"] -and $cfg.lan_port) { "$($cfg.lan_port)" } else { "5791" }
    $env:ZEDLINK_LAN_PORT = $lanPort
    $task = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
    if ($task) {
        Start-ScheduledTask -TaskName $TaskName
    } else {
        $argLine = "serve-loopback $($cfg.listen_addr) $($cfg.public_url) `"$($cfg.probe_sock)`" `"$($cfg.state_dir)`""
        Start-Process -FilePath $cfg.gateway_bin -ArgumentList $argLine -WindowStyle Hidden
    }
    $healthUrl = "http://$($cfg.listen_addr)/v1/gateway"
    for ($i = 0; $i -lt 30; $i++) {
        try {
            $resp = Invoke-RestMethod -Uri $healthUrl -TimeoutSec 2
            if ($resp.gateway_id) {
                Write-Host "zedlink-gateway is UP on http://$($cfg.listen_addr) (public: $($cfg.public_url))"
                if ($cfg.exposure -eq "zrok") {
                    $zrokBin = if ($cfg.PSObject.Properties["zrok_bin"]) { $cfg.zrok_bin } else { $null }
                    $zrokName = if ($cfg.PSObject.Properties["zrok_name"]) { $cfg.zrok_name } else { $null }
                    $zrokTask = Get-ScheduledTask -TaskName $ZrokTaskName -ErrorAction SilentlyContinue
                    if ($zrokTask) {
                        Start-ScheduledTask -TaskName $ZrokTaskName
                    } elseif ($zrokBin -and $zrokName) {
                        Start-Process -FilePath "powershell.exe" -ArgumentList "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$PSCommandPath`" run-zrok" -WindowStyle Hidden
                    }
                }
                return
            }
        } catch {}
        Start-Sleep -Milliseconds 250
    }
    throw "zedlink-gateway did not respond on $healthUrl"
}

function Get-GitHubRepo($cfg) {
    if ($cfg.PSObject.Properties["github_repo"] -and $cfg.github_repo) { return "$($cfg.github_repo)" }
    return "GmeX1/zedlink"
}

function Get-InstalledVersion($cfg) {
    $verFile = Join-Path $cfg.state_dir "release-version"
    if (Test-Path $verFile) {
        $v = (Get-Content -Raw -Path $verFile).Trim()
        if ($v) { return $v }
    }
    if ($cfg.PSObject.Properties["release_tag"] -and $cfg.release_tag) {
        return "$($cfg.release_tag)".Trim()
    }
    return ""
}

function Get-LatestRelease($repo, $timeoutSec = 8) {
    try {
        $resp = Invoke-RestMethod -Uri "https://api.github.com/repos/$repo/releases/latest" -Headers @{ "User-Agent" = "ZedLink-Windows"; "Accept" = "application/vnd.github+json" } -TimeoutSec $timeoutSec
        if ($resp.tag_name) {
            return @{
                tag = "$($resp.tag_name)"
                url = if ($resp.html_url) { "$($resp.html_url)" } else { "https://github.com/$repo/releases/tag/$($resp.tag_name)" }
            }
        }
    } catch {}
    return $null
}

function Get-CachedLatestTag($cfg) {
    $cacheFile = Join-Path $cfg.state_dir "last-update-check.json"
    $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    if (Test-Path $cacheFile) {
        try {
            $cached = Get-Content -Raw -Path $cacheFile | ConvertFrom-Json
            if ($cached.tag -and $cached.ts -and (($now - [long]$cached.ts) -lt 21600)) {
                return "$($cached.tag)"
            }
        } catch {}
    }
    $rel = Get-LatestRelease (Get-GitHubRepo $cfg) 2
    if ($rel) {
        try {
            @{ ts = $now; tag = $rel.tag } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $cacheFile
        } catch {}
        return $rel.tag
    }
    return ""
}

function Invoke-CheckUpdate($cfg) {
    $repo = Get-GitHubRepo $cfg
    $current = Get-InstalledVersion $cfg
    $rel = Get-LatestRelease $repo 10
    if (-not $rel) {
        throw "Could not query latest release from GitHub ($repo)."
    }
    $cacheFile = Join-Path $cfg.state_dir "last-update-check.json"
    try {
        @{ ts = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds(); tag = $rel.tag } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $cacheFile
    } catch {}
    Write-Host "Repository: $repo"
    Write-Host "Installed:  $(if ($current) { $current } else { 'unknown' })"
    Write-Host "Latest:     $($rel.tag)"
    Write-Host "Release:    $($rel.url)"
    if ($current -and $current -eq $rel.tag) {
        Write-Host "Status:     Up to date."
    } else {
        Write-Host "Status:     Update available! Run: powershell -File `"$PSCommandPath`" update"
    }
}

function Invoke-Update($cfg) {
    $repo = Get-GitHubRepo $cfg
    $current = Get-InstalledVersion $cfg
    $rel = Get-LatestRelease $repo 12
    if (-not $rel) {
        throw "Could not query latest release from GitHub ($repo)."
    }
    if (-not $Force -and $current -and $current -eq $rel.tag) {
        Write-Host "ZedLink is already up to date ($current). Use -Force to reinstall."
        return
    }
    $baseUrl = "https://github.com/$repo/releases/download/$($rel.tag)"
    $tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("zedlink-upd-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    $prevProgress = $ProgressPreference
    $ProgressPreference = "SilentlyContinue"
    try {
        $zipFile = Join-Path $tmp "zedlink-windows-x86_64.zip"
        $sumsFile = Join-Path $tmp "SHA256SUMS"
        Write-Host "Downloading $($rel.tag) ($baseUrl/zedlink-windows-x86_64.zip)..."
        Invoke-WebRequest -Uri "$baseUrl/zedlink-windows-x86_64.zip" -OutFile $zipFile -UseBasicParsing
        try {
            Invoke-WebRequest -Uri "$baseUrl/SHA256SUMS" -OutFile $sumsFile -UseBasicParsing
        } catch {
            throw "Failed to download SHA256SUMS ($($_.Exception.Message)); aborting update."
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
        $extractDir = Join-Path $tmp "extract"
        Expand-Archive -Path $zipFile -DestinationPath $extractDir -Force
        $newZed = Get-ChildItem -Path $extractDir -Recurse -Filter "zed.exe" | Select-Object -First 1
        $newGw = Get-ChildItem -Path $extractDir -Recurse -Filter "zedlink-gateway.exe" | Select-Object -First 1
        $newCtl = Get-ChildItem -Path $extractDir -Recurse -Filter "zedlink-ctl.ps1" | Select-Object -First 1
        if (-not $newZed -or -not $newGw) {
            throw "Release archive is missing zed.exe or zedlink-gateway.exe"
        }

        $gwWasRunning = [bool](Get-Process -Name "zedlink-gateway" -ErrorAction SilentlyContinue)
        Stop-GatewayProcess $cfg
        Copy-Item -Force $newGw.FullName $cfg.gateway_bin
        if ($newCtl) {
            Copy-Item -Force $newCtl.FullName (Join-Path $InstallRoot "zedlink-ctl.ps1")
        }

        $zedUpdated = $false
        if (Get-Process -Name "zed" -ErrorAction SilentlyContinue) {
            $staged = "$($cfg.zed_bin).new"
            Copy-Item -Force $newZed.FullName $staged
            $rel.tag | Set-Content -Encoding ASCII -Path "$($cfg.zed_bin).new.version"
            Write-Warning "zed.exe is currently running (Windows locks active executables)."
            Write-Host "Staged new zed.exe at: $staged"
            Write-Host "When ready, run: powershell -File `"$PSCommandPath`" restart-zed"
            Write-Host "(It will close Zed, swap in the new zed.exe, and relaunch it.)"
        } else {
            Copy-Item -Force $newZed.FullName $cfg.zed_bin
            $zedUpdated = $true
        }

        if ($zedUpdated) {
            $rel.tag | Set-Content -Encoding ASCII -Path (Join-Path $cfg.state_dir "release-version")
        }
        try {
            @{ ts = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds(); tag = $rel.tag } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path (Join-Path $cfg.state_dir "last-update-check.json")
        } catch {}

        if (-not $NoRestart -and $gwWasRunning) {
            Start-GatewayProcess $cfg
        }
        Write-Host ""
        Write-Host "Updated zedlink-gateway.exe to $($rel.tag)."
        if ($zedUpdated) {
            Write-Host "Updated zed.exe to $($rel.tag). Launch ZedLink from Desktop or Start Menu."
        }
    } finally {
        $ProgressPreference = $prevProgress
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $tmp
    }
}

function Invoke-NotifyUpdate($cfg) {
    $repo = Get-GitHubRepo $cfg
    $current = Get-InstalledVersion $cfg
    $rel = Get-LatestRelease $repo 10
    if (-not $rel) { return }

    $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    try {
        @{ ts = $now; tag = $rel.tag } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path (Join-Path $cfg.state_dir "last-update-check.json")
    } catch {}

    if (-not $Force -and $current -and $current -eq $rel.tag) { return }

    $notifiedFile = Join-Path $cfg.state_dir "last-update-notified.json"
    if (-not $Force -and (Test-Path $notifiedFile)) {
        try {
            $prev = Get-Content -Raw -Path $notifiedFile | ConvertFrom-Json
            if ($prev.tag -eq $rel.tag -and $prev.ts -and (($now - [long]$prev.ts) -lt 86400)) { return }
        } catch {}
    }
    try {
        @{ ts = $now; tag = $rel.tag } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $notifiedFile
    } catch {}

    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing

    $notify = New-Object System.Windows.Forms.NotifyIcon
    $timer = New-Object System.Windows.Forms.Timer
    $ctx = New-Object System.Windows.Forms.ApplicationContext
    $script:updateClicked = $false
    try {
        $notify.Icon = if (Test-Path $cfg.zed_bin) {
            [System.Drawing.Icon]::ExtractAssociatedIcon($cfg.zed_bin)
        } else {
            [System.Drawing.SystemIcons]::Information
        }
        $notify.Text = "ZedLink Update"
        $notify.Visible = $true

        $notify.add_BalloonTipClicked({
            $script:updateClicked = $true
            $timer.Stop()
            $ctx.ExitThread()
        })
        $notify.add_BalloonTipClosed({
            $timer.Stop()
            $ctx.ExitThread()
        })
        $timer.Interval = 60000
        $timer.add_Tick({
            $timer.Stop()
            $ctx.ExitThread()
        })
        $timer.Start()

        $fromLabel = if ($current) { $current } else { "installed" }
        $notify.ShowBalloonTip(
            15000,
            "ZedLink update available",
            "$fromLabel -> $($rel.tag). Click to update and restart ZedLink.",
            [System.Windows.Forms.ToolTipIcon]::Info
        )
        [System.Windows.Forms.Application]::Run($ctx)

        if ($script:updateClicked) {
            $answer = [System.Windows.Forms.MessageBox]::Show(
                "A new ZedLink release is available:`n`n  $fromLabel -> $($rel.tag)`n`nDownload, verify SHA-256, update binaries, and restart gateway & Zed now?",
                "ZedLink Update",
                [System.Windows.Forms.MessageBoxButtons]::YesNo,
                [System.Windows.Forms.MessageBoxIcon]::Question
            )
            if ($answer -eq [System.Windows.Forms.DialogResult]::Yes) {
                $notify.ShowBalloonTip(5000, "Updating ZedLink...", "Downloading and verifying $($rel.tag)...", [System.Windows.Forms.ToolTipIcon]::Info)
                try {
                    Invoke-Update $cfg
                    Restart-PatchedZed $cfg 2
                    $notify.ShowBalloonTip(8000, "ZedLink updated to $($rel.tag)", "Gateway and patched Zed have been restarted.", [System.Windows.Forms.ToolTipIcon]::Info)
                    Start-Sleep -Seconds 3
                } catch {
                    [System.Windows.Forms.MessageBox]::Show(
                        "Update failed: $($_.Exception.Message)",
                        "ZedLink Update",
                        [System.Windows.Forms.MessageBoxButtons]::OK,
                        [System.Windows.Forms.MessageBoxIcon]::Error
                    ) | Out-Null
                }
            }
        }
    } finally {
        $timer.Dispose()
        $notify.Visible = $false
        $notify.Dispose()
        $ctx.Dispose()
    }
}

function Enable-UpdateNotifications {
    $ctlPath = Join-Path $InstallRoot "zedlink-ctl.ps1"
    $args = "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$ctlPath`" notify-update"
    $action = New-ScheduledTaskAction -Execute "powershell.exe" -Argument $args
    $trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
    $trigger.Delay = "PT3M"
    $trigger.Repetition = (New-ScheduledTaskTrigger -Once -At (Get-Date) -RepetitionInterval (New-TimeSpan -Hours 6) -RepetitionDuration (New-TimeSpan -Days 3650)).Repetition
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable
    Register-ScheduledTask -TaskName $UpdateTaskName -Action $action -Trigger $trigger -Settings $settings -Description "Periodic ZedLink Update Check (every 6 hours)" -Force | Out-Null
    Write-Host "Enabled periodic Windows desktop update notifications ($UpdateTaskName, every 6h)."
}

function Disable-UpdateNotifications {
    Unregister-ScheduledTask -TaskName $UpdateTaskName -Confirm:$false -ErrorAction SilentlyContinue
    Write-Host "Disabled Windows desktop update notifications ($UpdateTaskName)."
}

function Show-Status($cfg) {
    $current = Get-InstalledVersion $cfg
    $latestCached = Get-CachedLatestTag $cfg
    Write-Host "=== Configuration ==="
    Write-Host "Version:      $(if ($current) { $current } else { 'unknown' })"
    if ($latestCached -and $latestCached -ne $current) {
        Write-Host "Update:       $latestCached available (run: powershell -File `"$PSCommandPath`" update)"
    }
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
    } elseif ($cfg.exposure -eq "zrok") {
        Write-Host ""
        Write-Host "=== zrok2 Tunnel ==="
        $zProc = @(Get-Process -Name "zrok2","zrok" -ErrorAction SilentlyContinue)
        if ($zProc) {
            Write-Host "Process: running (PID $($zProc.Id -join ', '))"
        } else {
            Write-Host "Process: NOT running"
        }
        try {
            $pub = Invoke-RestMethod -Uri "$($cfg.public_url)/v1/gateway" -Headers @{ "skip_zrok_interstitial" = "true" } -TimeoutSec 6
            Write-Host "Public:  OK ($($cfg.public_url)/v1/gateway, gateway_id=$($pub.gateway_id))"
        } catch {
            Write-Host "Public:  UNREACHABLE ($($cfg.public_url)/v1/gateway)"
        }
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
    $baseUrl = "$($cfg.public_url)".TrimEnd("/")
    $pairUrl = if ($baseUrl -and $code -and $gatewayId) { "$baseUrl/#v=1&gateway=$gatewayId&pair=$code" } else { $baseUrl }
    Write-Host ""
    Write-Host "=== ZedLink Pair a Device ==="
    Write-Host "URL:        $($cfg.public_url)"
    Write-Host "Gateway ID: $gatewayId"
    Write-Host "Pair code:  $formatted  (valid for 5 minutes, single-use)"
    Write-Host "Pair link:  $pairUrl"
    Write-Host ""
    Write-Host "On your phone: paste Pair link in ZedLink Android app or open URL in browser."
}

function Restart-PatchedZed($cfg, $delaySec) {
    if ($delaySec -gt 0) {
        Write-Host "Restarting patched Zed in ${delaySec}s..."
        Start-Sleep -Seconds $delaySec
    }
    Get-Process -Name "zed" -ErrorAction SilentlyContinue | Stop-Process -ErrorAction SilentlyContinue
    $exited = $false
    for ($i = 0; $i -lt 40; $i++) {
        if (-not (Get-Process -Name "zed" -ErrorAction SilentlyContinue)) {
            $exited = $true
            break
        }
        Start-Sleep -Milliseconds 250
    }
    if (-not $exited) {
        throw "Timed out waiting for zed.exe to exit; staged update was not applied."
    }
    $staged = "$($cfg.zed_bin).new"
    if (Test-Path $staged) {
        Move-Item -Force $staged $cfg.zed_bin
        $stagedVer = "$staged.version"
        if (Test-Path $stagedVer) {
            (Get-Content -Raw -Path $stagedVer).Trim() | Set-Content -Encoding ASCII -Path (Join-Path $cfg.state_dir "release-version")
            Remove-Item -Force -ErrorAction SilentlyContinue $stagedVer
        }
        Write-Host "Applied staged zed.exe update."
    }
    Start-Process -FilePath $cfg.zed_bin
    Write-Host "Launched patched Zed: $($cfg.zed_bin)"
}

function Invoke-RunZrok($cfg) {
    $zrokBin = if ($cfg.PSObject.Properties["zrok_bin"]) { $cfg.zrok_bin } else { $null }
    $zrokName = if ($cfg.PSObject.Properties["zrok_name"]) { $cfg.zrok_name } else { $null }
    if (-not $zrokBin -or -not (Test-Path $zrokBin)) {
        throw "zrok2 binary not found ($zrokBin)."
    }
    if (-not $zrokName) {
        throw "zrok_name is not configured in $RuntimePath."
    }
    $nameSel = if ($zrokName -match ":") { $zrokName } else { "public:$zrokName" }
    $logFile = Join-Path $cfg.state_dir "zrok.log"
    $delaySec = 15
    $maxDelaySec = 180

    while ($true) {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $exitCode = 1
        $startedAt = Get-Date
        try {
            $ts = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
            Add-Content -Path $logFile -Value "[$ts] Releasing any stale share on $nameSel and starting zrok2..."
            $innerEap = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try {
                & $zrokBin delete share $nameSel 2>&1 | Out-Null
            } finally {
                $ErrorActionPreference = $innerEap
            }
            & $zrokBin share public --headless -n $nameSel "http://$($cfg.listen_addr)" *>> $logFile
            $exitCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $prevEap
        }

        if ($exitCode -eq 0) {
            break
        }
        $ts = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
        if ($exitCode -eq 2) {
            Add-Content -Path $logFile -Value "[$ts] zrok2 exited with permanent error (exit 2); stopping retries to prevent HTTP 429."
            exit 2
        }
        if (((Get-Date) - $startedAt).TotalSeconds -ge 60) {
            $delaySec = 15
        }
        Add-Content -Path $logFile -Value "[$ts] zrok2 exited with code $exitCode; retrying in ${delaySec}s..."
        Start-Sleep -Seconds $delaySec
        $delaySec = [Math]::Min($delaySec * 2, $maxDelaySec)
    }
}

function Uninstall-ZedLink {
    $cfg = $null
    if (Test-Path $RuntimePath) { $cfg = Load-Runtime }
    if ($cfg) { Stop-GatewayProcess $cfg }
    try {
        Unregister-ScheduledTask -TaskName $UpdateTaskName -Confirm:$false -ErrorAction SilentlyContinue
        Unregister-ScheduledTask -TaskName $ZrokTaskName -Confirm:$false -ErrorAction SilentlyContinue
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
    Write-Host "Usage: powershell -File zedlink-ctl.ps1 <status|pair|start-gateway|stop-gateway|restart-gateway|restart-zed|restart-all|check-update|update|notify-update|enable-update-notifications|disable-update-notifications|uninstall> [-Delay N] [-Force] [-NoRestart]"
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
    "run-zrok"        { Invoke-RunZrok $cfg }
    "check-update"    { Invoke-CheckUpdate $cfg }
    "update"          { Invoke-Update $cfg }
    "notify-update"   { Invoke-NotifyUpdate $cfg }
    "enable-update-notifications"  { Enable-UpdateNotifications }
    "disable-update-notifications" { Disable-UpdateNotifications }
    "logs"            {
        Write-Host "State directory: $($cfg.state_dir)"
        Get-ChildItem $cfg.state_dir
        $zrokLog = Join-Path $cfg.state_dir "zrok.log"
        if (Test-Path $zrokLog) {
            Write-Host ""
            Write-Host "=== zrok.log (last 30 lines) ==="
            Get-Content -Path $zrokLog -Tail 30
        }
    }
}
