[CmdletBinding()]
param(
    [string]$OutDir = "",
    [string]$ZedBin = "",
    [string]$GatewayBin = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
if (-not $OutDir) { $OutDir = Join-Path $RepoRoot "dist" }
if (-not $ZedBin) { $ZedBin = Join-Path $RepoRoot "zed-source\target\release-fast\zed.exe" }
if (-not $GatewayBin) { $GatewayBin = Join-Path $RepoRoot "gateway\target\release\zedlink-gateway.exe" }

if (-not (Test-Path $ZedBin)) { throw "Patched Zed binary not found: $ZedBin" }
if (-not (Test-Path $GatewayBin)) { throw "Gateway binary not found: $GatewayBin" }

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$stage = Join-Path ([System.IO.Path]::GetTempPath()) ("zedlink-pkg-" + [Guid]::NewGuid().ToString("N"))
$bundle = Join-Path $stage "zedlink-windows-x86_64"
New-Item -ItemType Directory -Force -Path (Join-Path $bundle "bin"), (Join-Path $bundle "tools") | Out-Null

try {
    Copy-Item -Force $ZedBin (Join-Path $bundle "bin\zed.exe")
    Copy-Item -Force $GatewayBin (Join-Path $bundle "bin\zedlink-gateway.exe")
    Copy-Item -Force (Join-Path $RepoRoot "tools\setup_windows.ps1") (Join-Path $bundle "tools\setup_windows.ps1")
    Copy-Item -Force (Join-Path $RepoRoot "tools\zedlink-ctl.ps1") (Join-Path $bundle "tools\zedlink-ctl.ps1")

    @"
ZedLink Windows Prebuilt Bundle (x86_64)
========================================

Quick start:
  1. Extract this ZIP anywhere.
  2. Right-click tools\setup_windows.ps1 -> Run with PowerShell (or run in PowerShell):
       powershell -ExecutionPolicy Bypass -File tools\setup_windows.ps1
  3. Choose Tailscale Funnel, Cloudflare Tunnel, or your own VPS reverse proxy.
  4. Launch "ZedLink — Patched Zed" from Desktop / Start Menu and enter the pairing code on your phone.
"@ | Set-Content -Encoding UTF8 -Path (Join-Path $bundle "README_QUICKSTART.txt")

    $zipPath = Join-Path $OutDir "zedlink-windows-x86_64.zip"
    if (Test-Path $zipPath) { Remove-Item -Force $zipPath }
    Compress-Archive -Path $bundle -DestinationPath $zipPath -CompressionLevel Optimal

    $hash = (Get-FileHash -Algorithm SHA256 -Path $zipPath).Hash.ToLower()
    "$hash  zedlink-windows-x86_64.zip" | Set-Content -Encoding ASCII -Path (Join-Path $OutDir "SHA256SUMS")
    Get-Item $zipPath, (Join-Path $OutDir "SHA256SUMS")
    Get-Content (Join-Path $OutDir "SHA256SUMS")
} finally {
    Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $stage
}
