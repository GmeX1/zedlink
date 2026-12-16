# ZedLink — Setup Guide (Linux & Windows)

Step-by-step guide from download to controlling your live Zed Agent / ACP threads from a phone (PWA + Web Push).

---

## Linux (Arch / CachyOS / Ubuntu / Fedora / ...)

### Option A — From a prebuilt release archive (recommended, no Rust needed)

1. Download `zedlink-linux-x86_64.tar.gz` (and `SHA256SUMS`) from **GitHub Releases**, or let the installer download it automatically:
   ```bash
   git clone https://github.com/GmeX1/zedlink.git
   cd zedlink
   bash tools/setup_linux.sh --source release
   ```
   Or if you already extracted `zedlink-linux-x86_64.tar.gz`:
   ```bash
   cd zedlink-linux-x86_64
   bash tools/setup_linux.sh
   ```

### Option B — Build from source locally

Requirements: `git`, `rustup` (`stable` + toolchain from `zed-source/rust-toolchain.toml`), system build dependencies from Zed's `script/linux`, optionally `mold` and `sccache`.

```bash
git clone https://github.com/GmeX1/zedlink.git
cd zedlink
bash tools/setup_linux.sh --source build
```

### What `setup_linux.sh` does

- Installs patched Zed and `zedlink-gateway` (or links them with `--in-place`).
- Creates the desktop launcher **“ZedLink”** (`~/.local/share/applications/zedlink.desktop`) with the official ZedLink icon, plus CLI commands `zedlink-zed` and `zedlink-ctl` in `~/.local/bin/`.
- Safely configures `"zedlink"` in `~/.config/zed/settings.json` (`auto_expose`, `allow_all_workspaces` or `allowed_project_roots`, `state_directory`).
- Installs and starts the `systemd --user` service `zedlink-gateway.service` (`Restart=always`).
- Configures your chosen remote access method:
  - **`tailscale-funnel`** *(default)* — automatic HTTPS via `tailscale funnel --bg http://127.0.0.1:5790`
  - **`zrok`** — open-source `zrok2` tunnel (`zrok2 share public --headless -n public:<name> http://127.0.0.1:5790`), free permanent `https://<name>.shares.zrok.io` URL managed by `zedlink-zrok.service`, plays well alongside system TUN VPNs
  - **`cloudflare`** — Cloudflare Tunnel (`cloudflared`) in front of `127.0.0.1:5790`
  - **`custom-proxy`** — your own VPS with Caddy / Nginx + WireGuard / `frp` / `rathole` / `autossh -R`
  - **`direct-tls`** — private VPN (Tailnet / WireGuard) with direct TLS

### Daily commands (Linux)

```bash
zedlink-zed                  # Launch patched Zed (or use "ZedLink" in app menu)
zedlink-ctl status           # Check gateway, patched Zed, socket, and Funnel status
zedlink-ctl pair             # Generate a one-time pairing code (+ QR if qrencode/qrcode is installed)
zedlink-ctl restart-gateway  # Restart only zedlink-gateway (does not close Zed)
zedlink-ctl restart-all      # Restart gateway and relaunch patched Zed
zedlink-ctl logs             # Inspect recent gateway and restart logs
zedlink-ctl uninstall        # Remove launcher, CLI wrapper, and systemd service
```

---

## Windows (Native `zed.exe` + `zedlink-gateway.exe`)

No WSL2, Linux, or compiler is needed when using a prebuilt Windows release bundle.

### Option A — From a prebuilt Windows release archive (recommended)

1. Download and extract `zedlink-windows-x86_64.zip` from **GitHub Releases**.
2. Open **PowerShell** in the extracted folder and run:
   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\setup_windows.ps1
   ```
   *(Or download directly from a cloned repo with `-Source release`.)*

### Option B — Build from source on Windows

Requirements: `git`, `rustup` (`x86_64-pc-windows-msvc`), Visual Studio C++ Build Tools + Windows SDK (per Zed's Windows build docs).

```powershell
powershell -ExecutionPolicy Bypass -File tools\setup_windows.ps1 -Source build
```

### What `setup_windows.ps1` does

- Installs `zed.exe`, `zedlink-gateway.exe`, and `zedlink-ctl.ps1` into `%LOCALAPPDATA%\ZedLink\`.
- Locks `%LOCALAPPDATA%\ZedLink\state` with a per-user Windows ACL (`icacls`), where the native bridge stores its per-boot loopback port and 256-bit secret token.
- Safely adds `"zedlink"` to `%APPDATA%\Zed\settings.json` (creates `.zedlink-bak` backup; leaves JSONC files untouched and prints the snippet).
- Creates **“ZedLink”** shortcuts in the **Start Menu** and on the **Desktop**.
- Registers the `ZedLinkGateway` Scheduled Task (auto-starts at logon) and configures `tailscale-funnel`, `zrok` (with companion `ZedLinkZrok` Scheduled Task), `cloudflare`, or `custom-proxy`.

### Daily commands (Windows)

```powershell
powershell -File "$env:LOCALAPPDATA\ZedLink\zedlink-ctl.ps1" status
powershell -File "$env:LOCALAPPDATA\ZedLink\zedlink-ctl.ps1" pair
powershell -File "$env:LOCALAPPDATA\ZedLink\zedlink-ctl.ps1" restart-gateway
powershell -File "$env:LOCALAPPDATA\ZedLink\zedlink-ctl.ps1" restart-all
powershell -File "$env:LOCALAPPDATA\ZedLink\zedlink-ctl.ps1" uninstall
```

---

## Pairing your phone (PWA)

1. Launch **“ZedLink”** on your computer and open any project/chat.
2. Run `zedlink-ctl pair` (Linux) or `zedlink-ctl.ps1 pair` (Windows) to get your URL, Gateway ID, and 10-digit one-time code.
3. On your phone, open the HTTPS URL in Chrome (Android) or Safari (iOS), tap **Install / Add to Home Screen**, open the installed app, and enter the code.
4. Enable notifications under **Settings → Notifications → Enable notifications**.

---

## Packaging release archives (maintainers)

- **Linux:** `bash tools/package_release_linux.sh` → produces `dist/zedlink-linux-x86_64.tar.gz` + `dist/SHA256SUMS`.
- **Windows:** `powershell -ExecutionPolicy Bypass -File tools\package_release_windows.ps1` → produces `dist\zedlink-windows-x86_64.zip` + `dist\SHA256SUMS`.

---

## Android Native App: Direct LAN/Hotspot & Push Notifications (`fcm` / `foss`)

### Direct LAN & Phone Hotspot (zero manual certificates)

When `ZEDLINK_LAN_PORT` is set (enabled by default at `5791` in `zedlink-ctl` / `setup_linux.sh`):
- `zedlink-gateway` automatically generates a self-signed ECDSA P-256 certificate (`~/.local/state/zedlink/lan-cert.pem` + `lan-key.pem`), listens for **private/LAN peers only** on TLS port `5791`, advertises `_zedlink._tcp` via mDNS, and publishes its SHA-256 certificate fingerprint in `GET /v1/gateway`.
- The Android app learns the fingerprint automatically when paired and connects directly over home Wi-Fi, guest Wi-Fi, or your phone's hotspot via `NsdManager` + pinned TLS (no manual CA install), seamlessly falling back to Tailscale Funnel / Cloudflare / VPS when away.

### Android build flavors (`fcm` vs `foss`)

- **FCM flavor (`assembleFcmDebug` / `assembleFcmRelease`):** native background push via Firebase Cloud Messaging HTTP v1 (zero background service / battery drain).
  - **Recommended (Cloudflare Worker Push Relay — zero Firebase setup for end users):**
    - Deploy the stateless relay in `tools/fcm-relay/` (`bash tools/fcm-relay/deploy.sh ~/.local/state/zedlink/fcm-service-account.json` or paste `tools/fcm-relay/worker.js` in Cloudflare Dashboard and add `FCM_PROJECT_ID`, `FCM_CLIENT_EMAIL`, `FCM_PRIVATE_KEY` as encrypted secrets).
    - Point `zedlink-gateway` to the relay via `ZEDLINK_FCM_RELAY_URL="https://<your-worker>.workers.dev/v1/push"` (or bake it in at build time via `ZEDLINK_DEFAULT_FCM_RELAY_URL=...`; users can opt out with `ZEDLINK_FCM_RELAY_URL=off`).
    - The relay only accepts an allowlisted event enum (`approval`, `input`, `completed`, `failed`, ...) — no chat text ever leaves your workstation.
  - **Direct self-hosted FCM (no relay):**
    1. Create a Firebase project in Firebase Console and register Android app `dev.zedlink.app`.
    2. Download `google-services.json` and place it at `android/app/src/fcm/google-services.json` (gitignored), then rebuild the `fcm` APK.
    3. In Firebase Console → **Project Settings → Service accounts → Generate new private key**, download the JSON and save it on the gateway host as `~/.local/state/zedlink/fcm-service-account.json` (`chmod 600`) or pass its path in `ZEDLINK_FCM_SERVICE_ACCOUNT`, then restart `zedlink-gateway`.
- **FOSS flavor (`assembleFossDebug` / `assembleFossRelease`):** zero Google / Firebase SDK dependencies.
