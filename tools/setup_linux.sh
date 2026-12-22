#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

SOURCE_MODE="auto"
ARCHIVE_PATH=""
RELEASE_TAG="latest"
GITHUB_REPO="${ZEDLINK_GITHUB_REPO:-GmeX1/zedlink}"
INSTALL_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/zedlink/bin"
IN_PLACE=false
EXPOSURE=""
PUBLIC_URL=""
ZROK_NAME=""
ZROK_BIN=""
LISTEN_ADDR="127.0.0.1:5790"
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/zedlink"
CONFIG_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/zedlink"
WORKSPACES_MODE="all"
ALLOWED_ROOTS=""
NO_RESTART=false
SKIP_PAIR=false
ACCEPT_DEFAULTS=false

usage() {
  cat <<'EOF'
Usage: bash tools/setup_linux.sh [options]

End-to-end Linux installer for ZedLink (Patched Zed + zedlink-gateway + PWA).

Binary source:
  --source MODE          auto | local | archive | release | build (default: auto)
  --archive PATH         Install prebuilt binaries from a local .tar.gz archive
  --release TAG          Download prebuilt release from GitHub (default: latest)
  --repo OWNER/REPO      GitHub repository for releases (default: GmeX1/zedlink)
  --in-place             Point launcher & service directly at repo target/ binaries

Network exposure:
  --exposure MODE        tailscale-funnel | zrok | cloudflare | custom-proxy | direct-tls
  --public-url URL       Public https:// URL (required for cloudflare/custom-proxy)
  --zrok-name NAME       Reserved zrok2 public name (optional for --exposure zrok)
  --listen HOST:PORT     Loopback listen address (default: 127.0.0.1:5790)

Zed & workflow options:
  --workspaces MODE      all | list (default: all)
  --allowed-roots PATHS  Comma-separated project roots when --workspaces list
  --no-restart           Install launcher/CLI/config without restarting running Zed/gateway
  --skip-pair            Skip pairing prompt at the end
  --yes                  Non-interactive mode using safe defaults
  -h, --help             Show this help
EOF
}

while (($#)); do
  case "$1" in
    --source) shift; SOURCE_MODE="${1:?--source requires a value}" ;;
    --archive) shift; ARCHIVE_PATH="${1:?--archive requires a path}"; SOURCE_MODE="archive" ;;
    --release) shift; RELEASE_TAG="${1:?--release requires a tag}"; SOURCE_MODE="release" ;;
    --repo) shift; GITHUB_REPO="${1:?--repo requires OWNER/REPO}" ;;
    --in-place) IN_PLACE=true ;;
    --exposure) shift; EXPOSURE="${1:?--exposure requires a mode}" ;;
    --public-url) shift; PUBLIC_URL="${1:?--public-url requires an https:// URL}" ;;
    --zrok-name) shift; ZROK_NAME="${1:?--zrok-name requires a name}" ;;
    --listen) shift; LISTEN_ADDR="${1:?--listen requires HOST:PORT}" ;;
    --workspaces) shift; WORKSPACES_MODE="${1:?--workspaces requires all or list}" ;;
    --allowed-roots) shift; ALLOWED_ROOTS="${1:?--allowed-roots requires paths}"; WORKSPACES_MODE="list" ;;
    --no-restart) NO_RESTART=true ;;
    --skip-pair) SKIP_PAIR=true ;;
    --yes) ACCEPT_DEFAULTS=true ;;
    -h|--help) usage; exit 0 ;;
    *) printf 'Unknown option: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

prompt_line() {
  local label="$1"
  local default_val="$2"
  if $ACCEPT_DEFAULTS; then
    printf '%s' "$default_val"
    return
  fi
  local answer
  read -r -p "$label [$default_val]: " answer
  printf '%s' "${answer:-$default_val}"
}

prompt_yes() {
  local label="$1"
  local default_yes="$2"
  if $ACCEPT_DEFAULTS; then
    [[ "$default_yes" == "yes" ]]
    return
  fi
  local answer
  if [[ "$default_yes" == "yes" ]]; then
    read -r -p "$label [Y/n]: " answer
    [[ -z "$answer" || "$answer" =~ ^[Yy]([Ee][Ss])?$ ]]
  else
    read -r -p "$label [y/N]: " answer
    [[ "$answer" =~ ^[Yy]([Ee][Ss])?$ ]]
  fi
}

find_local_zed() {
  for candidate in \
    "$REPO_ROOT/bin/zed" \
    "$REPO_ROOT/zed-source/target/release-fast/zed" \
    "$REPO_ROOT/zed-source/target/release/zed" \
    "$REPO_ROOT/zed-source/target/debug/zed"; do
    if [[ -x "$candidate" ]]; then
      printf '%s' "$candidate"
      return 0
    fi
  done
  return 1
}

find_local_gateway() {
  for candidate in \
    "$REPO_ROOT/bin/zedlink-gateway" \
    "$REPO_ROOT/gateway/target/release/zedlink-gateway" \
    "$REPO_ROOT/gateway/target/debug/zedlink-gateway"; do
    if [[ -x "$candidate" ]]; then
      printf '%s' "$candidate"
      return 0
    fi
  done
  return 1
}

find_icon_source() {
  for candidate in \
    "$REPO_ROOT/assets/zedlink-icon.png" \
    "$REPO_ROOT/gateway/web/icons/icon-512.png" \
    "$REPO_ROOT/zed-source/crates/zed/resources/app-icon-preview.png" \
    "$REPO_ROOT/zed-source/crates/zed/resources/app-icon.png" \
    "/usr/share/icons/hicolor/512x512/apps/zed.png"; do
    if [[ -f "$candidate" ]]; then
      printf '%s' "$candidate"
      return 0
    fi
  done
  return 1
}

install_from_archive() {
  local archive="$1"
  local tmp_dir
  tmp_dir="$(mktemp -d)"
  tar xzf "$archive" -C "$tmp_dir"
  local extracted_zed extracted_gw
  extracted_zed="$(find "$tmp_dir" -type f -name 'zed' | head -n 1)"
  extracted_gw="$(find "$tmp_dir" -type f -name 'zedlink-gateway' | head -n 1)"
  if [[ -z "$extracted_zed" || -z "$extracted_gw" ]]; then
    rm -rf "$tmp_dir"
    printf 'ERROR: Archive does not contain both zed and zedlink-gateway binaries.\n' >&2
    exit 1
  fi
  mkdir -p "$INSTALL_DIR"
  install -m 755 "$extracted_zed" "$INSTALL_DIR/zed"
  install -m 755 "$extracted_gw" "$INSTALL_DIR/zedlink-gateway"
  local extracted_icon
  extracted_icon="$(find "$tmp_dir" -type f \( -name 'zedlink-icon.png' -o -name 'icon-512.png' \) | head -n 1 || true)"
  if [[ -n "$extracted_icon" ]]; then
    install -m 644 "$extracted_icon" "$INSTALL_DIR/zedlink-icon.png"
    ICON_SOURCE="$INSTALL_DIR/zedlink-icon.png"
  fi
  rm -rf "$tmp_dir"
  ZED_BIN="$INSTALL_DIR/zed"
  GW_BIN="$INSTALL_DIR/zedlink-gateway"
}

download_release_archive() {
  command -v curl >/dev/null || { printf 'ERROR: curl is required to download releases.\n' >&2; exit 1; }
  local dl_dir
  dl_dir="$(mktemp -d)"
  local resolved_tag="$RELEASE_TAG"
  if [[ "$RELEASE_TAG" == "latest" ]]; then
    resolved_tag="$(curl -fsSI --max-time 8 "https://github.com/$GITHUB_REPO/releases/latest" 2>/dev/null \
      | awk -F'/tag/' 'tolower($0) ~ /^location:/ { gsub(/\r/, "", $2); print $2; exit }' || true)"
  fi
  INSTALLED_RELEASE_TAG="${resolved_tag:-}"
  local base_url
  if [[ "$RELEASE_TAG" == "latest" ]]; then
    base_url="https://github.com/$GITHUB_REPO/releases/latest/download"
  else
    base_url="https://github.com/$GITHUB_REPO/releases/download/$RELEASE_TAG"
  fi
  local archive_file="$dl_dir/zedlink-linux-x86_64.tar.gz"
  local sums_file="$dl_dir/SHA256SUMS"
  printf 'Downloading %s/zedlink-linux-x86_64.tar.gz ...\n' "$base_url"
  if ! curl -fL --progress-bar "$base_url/zedlink-linux-x86_64.tar.gz" -o "$archive_file"; then
    rm -rf "$dl_dir"
    exit 1
  fi
  if curl -fsSL "$base_url/SHA256SUMS" -o "$sums_file" 2>/dev/null; then
    printf 'Verifying SHA256 checksum...\n'
    if ! (cd "$dl_dir" && grep 'zedlink-linux-x86_64.tar.gz' SHA256SUMS | sha256sum -c -); then
      rm -rf "$dl_dir"
      exit 1
    fi
  else
    printf 'Warning: SHA256SUMS not found in release; continuing without checksum verification.\n' >&2
  fi
  install_from_archive "$archive_file"
  rm -rf "$dl_dir"
}

printf '\n=== ZedLink Linux Setup ===\n'
printf 'Repository / bundle: %s\n\n' "$REPO_ROOT"

ZED_BIN=""
GW_BIN=""
INSTALLED_RELEASE_TAG=""
ICON_SOURCE="$(find_icon_source || true)"

if [[ "$SOURCE_MODE" == "auto" ]]; then
  if find_local_zed >/dev/null 2>&1 && find_local_gateway >/dev/null 2>&1; then
    SOURCE_MODE="local"
  elif ! $ACCEPT_DEFAULTS; then
    printf 'No prebuilt binaries found locally.\n'
    printf '  1) Download prebuilt release from GitHub (%s)\n' "$GITHUB_REPO"
    printf '  2) Build from source locally (requires Rust + ~16 GB RAM)\n'
    choice="$(prompt_line 'Choose binary source (1 or 2)' '1')"
    if [[ "$choice" == "2" ]]; then SOURCE_MODE="build"; else SOURCE_MODE="release"; fi
  else
    SOURCE_MODE="release"
  fi
fi

case "$SOURCE_MODE" in
  local)
    local_zed="$(find_local_zed)"
    local_gw="$(find_local_gateway)"
    if $IN_PLACE; then
      ZED_BIN="$local_zed"
      GW_BIN="$local_gw"
    else
      mkdir -p "$INSTALL_DIR"
      install -m 755 "$local_zed" "$INSTALL_DIR/zed"
      install -m 755 "$local_gw" "$INSTALL_DIR/zedlink-gateway"
      ZED_BIN="$INSTALL_DIR/zed"
      GW_BIN="$INSTALL_DIR/zedlink-gateway"
    fi
    ;;
  archive)
    [[ -f "$ARCHIVE_PATH" ]] || { printf 'ERROR: Archive not found: %s\n' "$ARCHIVE_PATH" >&2; exit 1; }
    install_from_archive "$ARCHIVE_PATH"
    ;;
  release)
    download_release_archive
    ;;
  build)
    bash "$REPO_ROOT/tools/install_linux.sh"
    local_zed="$(find_local_zed)"
    local_gw="$(find_local_gateway)"
    if $IN_PLACE; then
      ZED_BIN="$local_zed"
      GW_BIN="$local_gw"
    else
      mkdir -p "$INSTALL_DIR"
      install -m 755 "$local_zed" "$INSTALL_DIR/zed"
      install -m 755 "$local_gw" "$INSTALL_DIR/zedlink-gateway"
      ZED_BIN="$INSTALL_DIR/zed"
      GW_BIN="$INSTALL_DIR/zedlink-gateway"
    fi
    ;;
  *)
    printf 'ERROR: Unsupported --source: %s\n' "$SOURCE_MODE" >&2
    exit 2
    ;;
esac

printf 'Using patched Zed:    %s\n' "$ZED_BIN"
printf 'Using gateway binary: %s\n\n' "$GW_BIN"

# --- Exposure mode selection ---
if [[ -z "$EXPOSURE" ]]; then
  if $ACCEPT_DEFAULTS; then
    EXPOSURE="tailscale-funnel"
  else
    printf 'Select remote access mode for your phone:\n'
    printf '  1) tailscale-funnel  — Automatic HTTPS via Tailscale Funnel\n'
    printf '  2) zrok              — Open-source zrok2 tunnel (free permanent HTTPS, VPN-friendly)\n'
    printf '  3) cloudflare        — Cloudflare Tunnel (cloudflared) in front of loopback\n'
    printf '  4) custom-proxy      — Your own VPS / Caddy / Nginx / frp / autossh\n'
    printf '  5) direct-tls        — Private VPN (Tailnet / WireGuard) with direct TLS\n'
    choice="$(prompt_line 'Choose exposure mode (1-5)' '1')"
    case "$choice" in
      1|tailscale-funnel) EXPOSURE="tailscale-funnel" ;;
      2|zrok) EXPOSURE="zrok" ;;
      3|cloudflare) EXPOSURE="cloudflare" ;;
      4|custom-proxy) EXPOSURE="custom-proxy" ;;
      5|direct-tls) EXPOSURE="direct-tls" ;;
      *) printf 'ERROR: Invalid exposure choice: %s\n' "$choice" >&2; exit 2 ;;
    esac
  fi
fi

if [[ "$EXPOSURE" == "direct-tls" ]]; then
  printf 'Launching private direct-TLS configurator (zedlink_manager.py)...\n'
  python3 "$REPO_ROOT/tools/zedlink_manager.py" configure
  python3 "$REPO_ROOT/tools/zedlink_manager.py" install-launcher
  python3 "$REPO_ROOT/tools/zedlink_manager.py" install-cli
  exit 0
fi

if [[ "$EXPOSURE" == "tailscale-funnel" ]]; then
  if [[ -z "$PUBLIC_URL" ]]; then
    if ! command -v tailscale >/dev/null 2>&1; then
      printf 'ERROR: tailscale CLI not found. Install Tailscale or pick --exposure cloudflare / custom-proxy.\n' >&2
      exit 1
    fi
    ts_dns="$(tailscale status --json | python3 -c 'import json,sys; d=json.load(sys.stdin); print((d.get("Self",{}).get("DNSName") or "").rstrip("."))')"
    if [[ -z "$ts_dns" ]]; then
      printf 'ERROR: Could not read Tailscale MagicDNS hostname. Run "sudo tailscale up" and enable MagicDNS/Funnel.\n' >&2
      exit 1
    fi
    PUBLIC_URL="https://$ts_dns"
  fi
  if ! $NO_RESTART; then
    printf 'Configuring Tailscale Funnel -> http://%s ...\n' "$LISTEN_ADDR"
    tailscale funnel --bg "http://$LISTEN_ADDR" || {
      printf 'WARNING: tailscale funnel command failed. Make sure Funnel is enabled in Tailscale Admin Console.\n' >&2
    }
  fi
elif [[ "$EXPOSURE" == "zrok" ]]; then
  ZROK_BIN="$(command -v zrok2 2>/dev/null || command -v zrok 2>/dev/null || true)"
  if [[ -z "$ZROK_BIN" && -x "$HOME/.local/bin/zrok2" ]]; then
    ZROK_BIN="$HOME/.local/bin/zrok2"
  fi
  if [[ -z "$ZROK_BIN" ]]; then
    printf 'ERROR: zrok2 CLI not found. Install zrok v2 from https://github.com/openziti/zrok/releases into ~/.local/bin/zrok2 and run "zrok2 enable <TOKEN>".\n' >&2
    exit 1
  fi
  if ! "$ZROK_BIN" status 2>&1 | grep -q 'Account Token'; then
    printf 'ERROR: zrok2 environment is not enabled yet. Sign up at https://myzrok.io and run: %s enable <ACCOUNT_TOKEN>\n' "$ZROK_BIN" >&2
    exit 1
  fi
  if [[ -z "$ZROK_NAME" ]]; then
    default_zrok_name="zedlink-$(python3 -c 'import secrets,string; print("".join(secrets.choice(string.ascii_lowercase+string.digits) for _ in range(8)))')"
    ZROK_NAME="$(prompt_line 'Enter reserved zrok2 name (subdomain under .shares.zrok.io)' "$default_zrok_name")"
  fi
  if [[ ! "$ZROK_NAME" =~ ^[a-zA-Z0-9:_-]+$ ]]; then
    printf 'ERROR: Invalid zrok2 name (allowed: letters, digits, :, _, -): %s\n' "$ZROK_NAME" >&2
    exit 1
  fi
  zrok_plain="${ZROK_NAME#*:}"
  if ! "$ZROK_BIN" list names 2>/dev/null | grep -Eq "(^|[[:space:]])${zrok_plain}([[:space:]]|$)"; then
    printf 'Reserving permanent zrok2 name "%s"...\n' "$zrok_plain"
    "$ZROK_BIN" create name "$zrok_plain"
  fi
  if [[ -z "$PUBLIC_URL" ]]; then
    PUBLIC_URL="https://${zrok_plain}.shares.zrok.io"
  fi
else
  if [[ -z "$PUBLIC_URL" ]]; then
    PUBLIC_URL="$(prompt_line 'Enter your public HTTPS URL (e.g. https://zed.example.com)' '')"
  fi
  if [[ ! "$PUBLIC_URL" =~ ^https://[^[:space:]]+$ ]]; then
    printf 'ERROR: --public-url must start with https:// (got: %s)\n' "$PUBLIC_URL" >&2
    exit 1
  fi
fi

PUBLIC_URL="${PUBLIC_URL%/}"
if [[ ! "$LISTEN_ADDR" =~ ^[0-9a-zA-Z.:[\]-]+:[0-9]+$ ]]; then
  printf 'ERROR: Invalid listen address: %s\n' "$LISTEN_ADDR" >&2
  exit 1
fi

# --- Configure ~/.config/zed/settings.json safely ---
mkdir -p "$STATE_DIR" "$STATE_DIR/probe" "$CONFIG_DIR"
chmod 700 "$STATE_DIR" "$STATE_DIR/probe" "$CONFIG_DIR"

ZED_SETTINGS="${XDG_CONFIG_HOME:-$HOME/.config}/zed/settings.json"
python3 - "$ZED_SETTINGS" "$STATE_DIR" "$WORKSPACES_MODE" "$ALLOWED_ROOTS" <<'PY'
import json, pathlib, shutil, sys

settings_path = pathlib.Path(sys.argv[1])
state_dir = sys.argv[2]
ws_mode = sys.argv[3]
allowed_raw = sys.argv[4]

settings_path.parent.mkdir(parents=True, exist_ok=True)
data = {}
if settings_path.exists():
    raw = settings_path.read_text(encoding="utf-8")
    try:
        data = json.loads(raw)
    except json.JSONDecodeError:
        print(f"NOTE: {settings_path} contains JSONC comments; leaving it untouched.")
        print("Ensure it includes this block:")
        block = {
            "auto_update": False,
            "zedlink": {
                "enabled": True,
                "state_directory": state_dir,
                "auto_expose": True,
                "allow_all_workspaces": ws_mode == "all",
                "start_gateway_on_launch": False,
            },
        }
        print(json.dumps(block, indent=2))
        sys.exit(0)
    if not isinstance(data, dict):
        print(f"NOTE: {settings_path} is not a JSON object; skipping automatic edit.")
        sys.exit(0)

zedlink = dict(data.get("zedlink") or {})
zedlink["enabled"] = True
zedlink["state_directory"] = state_dir
zedlink.setdefault("auto_expose", True)
zedlink.setdefault("start_gateway_on_launch", False)
if ws_mode == "all":
    zedlink["allow_all_workspaces"] = True
else:
    roots = [str(pathlib.Path(p.strip()).expanduser().resolve()) for p in allowed_raw.split(",") if p.strip()]
    zedlink["allow_all_workspaces"] = False
    zedlink["allowed_project_roots"] = roots

updated = dict(data)
updated.setdefault("auto_update", False)
updated["zedlink"] = zedlink

if updated != data:
    if settings_path.exists():
        shutil.copy2(settings_path, settings_path.with_suffix(".json.zedlink-bak"))
    settings_path.write_text(json.dumps(updated, indent=2) + "\n", encoding="utf-8")
    print(f"Updated Zed settings: {settings_path}")
else:
    print(f"Zed settings already configured: {settings_path}")
PY

# --- Write runtime.env ---
{
  printf 'ZEDLINK_ZED_BIN=%q\n' "$ZED_BIN"
  printf 'ZEDLINK_GATEWAY_BIN=%q\n' "$GW_BIN"
  printf 'ZEDLINK_STATE_DIR=%q\n' "$STATE_DIR"
  printf 'ZEDLINK_PROBE_SOCK=%q\n' "$STATE_DIR/probe/zedlink.sock"
  printf 'ZEDLINK_LISTEN_ADDR=%q\n' "$LISTEN_ADDR"
  printf 'ZEDLINK_LAN_PORT=%q\n' "${ZEDLINK_LAN_PORT:-5791}"
  printf 'ZEDLINK_PUBLIC_URL=%q\n' "$PUBLIC_URL"
  printf 'ZEDLINK_EXPOSURE=%q\n' "$EXPOSURE"
  printf 'ZEDLINK_ZROK_BIN=%q\n' "$ZROK_BIN"
  printf 'ZEDLINK_ZROK_NAME=%q\n' "$ZROK_NAME"
  printf 'ZEDLINK_GITHUB_REPO=%q\n' "$GITHUB_REPO"
} > "$CONFIG_DIR/runtime.env"
chmod 600 "$CONFIG_DIR/runtime.env"
if [[ -n "$INSTALLED_RELEASE_TAG" ]]; then
  printf '%s\n' "$INSTALLED_RELEASE_TAG" > "$STATE_DIR/release-version"
fi

# --- Install CLI wrappers ---
LOCAL_BIN="$HOME/.local/bin"
mkdir -p "$LOCAL_BIN"

escaped_zed_bin="$(printf '%q' "$ZED_BIN")"
cat > "$LOCAL_BIN/zedlink-zed" <<EOF
#!/usr/bin/env bash
set -euo pipefail

ZED_BIN=$escaped_zed_bin
ZED_CLI=""

for candidate in \\
  "\$(dirname "\$ZED_BIN")/cli" \\
  "\$(dirname "\$ZED_BIN")/zed-cli" \\
  "\$(command -v zeditor 2>/dev/null || true)" \\
  "\$(command -v zed 2>/dev/null || true)"; do
  if [[ -n "\$candidate" && -x "\$candidate" ]]; then
    cand_real="\$(readlink -f "\$candidate" 2>/dev/null || printf '%s' "\$candidate")"
    self_real="\$(readlink -f "\$0" 2>/dev/null || printf '%s' "\$0")"
    zed_real="\$(readlink -f "\$ZED_BIN" 2>/dev/null || printf '%s' "\$ZED_BIN")"
    if [[ "\$cand_real" != "\$self_real" && "\$cand_real" != "\$zed_real" ]]; then
      if "\$candidate" --help 2>&1 | grep -q -- '--zed'; then
        ZED_CLI="\$candidate"
        break
      fi
    fi
  fi
done

if [[ -x "$HOME/.local/bin/zedlink-ctl" ]]; then
  ("$HOME/.local/bin/zedlink-ctl" notify-update >/dev/null 2>&1 &)
fi

if [[ -n "\$ZED_CLI" ]]; then
  exec "\$ZED_CLI" --zed "\$ZED_BIN" "\$@"
fi
exec "\$ZED_BIN" "\$@"
EOF
chmod 755 "$LOCAL_BIN/zedlink-zed"

install -m 755 "$SCRIPT_DIR/zedlink-ctl" "$LOCAL_BIN/zedlink-ctl"

# --- Install icon & .desktop launcher ---
ICON_NAME="zed"
if [[ -n "$ICON_SOURCE" && -f "$ICON_SOURCE" ]]; then
  ICON_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/icons/hicolor/512x512/apps"
  mkdir -p "$ICON_DIR"
  install -m 644 "$ICON_SOURCE" "$ICON_DIR/zedlink.png"
  rm -f "$ICON_DIR/zedlink-zed.png"
  ICON_NAME="$ICON_DIR/zedlink.png"
fi

APPS_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$APPS_DIR"
rm -f "$APPS_DIR/zedlink-patched-zed.desktop"
DESKTOP_FILE="$APPS_DIR/zedlink.desktop"
cat > "$DESKTOP_FILE" <<EOF
[Desktop Entry]
Version=1.0
Type=Application
Name=ZedLink
GenericName=Remote-Controlled Code Editor
Comment=Zed v1.33.0 with native ZedLink remote Agent bridge
TryExec=$LOCAL_BIN/zedlink-zed
Exec=$LOCAL_BIN/zedlink-zed %U
Icon=$ICON_NAME
StartupNotify=true
StartupWMClass=dev.zed.Zed
Categories=Utility;TextEditor;Development;IDE;
Keywords=zed;zedlink;agent;remote;
Actions=NewWorkspace;

[Desktop Action NewWorkspace]
Name=Open a new workspace
Exec=$LOCAL_BIN/zedlink-zed --new %U
EOF
chmod 644 "$DESKTOP_FILE"

if command -v update-desktop-database >/dev/null 2>&1; then
  update-desktop-database "$APPS_DIR" 2>/dev/null || true
fi
if command -v gtk-update-icon-cache >/dev/null 2>&1; then
  gtk-update-icon-cache -f -t "${XDG_DATA_HOME:-$HOME/.local/share}/icons/hicolor" 2>/dev/null || true
fi
if command -v kbuildsycoca6 >/dev/null 2>&1; then
  kbuildsycoca6 --noincremental >/dev/null 2>&1 || true
fi

printf 'Installed desktop launcher: %s\n' "$DESKTOP_FILE"
printf 'Installed CLI commands:     %s/zedlink-zed, %s/zedlink-ctl\n' "$LOCAL_BIN" "$LOCAL_BIN"

# --- Install / start systemd user service ---
if ! $NO_RESTART; then
  "$LOCAL_BIN/zedlink-ctl" restart-gateway
  "$LOCAL_BIN/zedlink-ctl" enable-update-notifications || true
else
  printf 'Skipped restarting gateway/Zed (--no-restart). Service unit will use %s.\n' "$CONFIG_DIR/runtime.env"
fi

# --- Print provider-specific instructions ---
if [[ "$EXPOSURE" == "cloudflare" ]]; then
  cat <<EOF

=== Cloudflare Tunnel next step ===
Point your Cloudflare Tunnel to http://$LISTEN_ADDR (for $PUBLIC_URL), for example:
  cloudflared tunnel run <YOUR_TUNNEL_NAME>
(Or for a temporary test URL: cloudflared tunnel --url http://$LISTEN_ADDR)
EOF
elif [[ "$EXPOSURE" == "custom-proxy" ]]; then
  cat <<EOF

=== Custom Reverse Proxy (VPS) next step ===
1. Forward 127.0.0.1:5790 from this host to your VPS (via WireGuard, frp, rathole, or autossh -R).
2. Example Caddyfile on your VPS:
   ${PUBLIC_URL#https://} {
       reverse_proxy 127.0.0.1:5790
   }
EOF
fi

cat <<EOF

=== Setup complete ===
1. Launch "ZedLink" from your application menu (or run: zedlink-zed).
2. Check health anytime with: zedlink-ctl status
3. Pair your phone with:      zedlink-ctl pair
EOF

if ! $SKIP_PAIR && ! $NO_RESTART && prompt_yes "Generate a pairing code / QR for your phone now?" "yes"; then
  "$LOCAL_BIN/zedlink-ctl" pair
fi
