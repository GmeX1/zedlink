#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${1:-$REPO_ROOT/dist}"
ZED_BIN="${ZEDLINK_ZED_BIN:-$REPO_ROOT/zed-source/target/release-fast/zed}"
GW_BIN="${ZEDLINK_GATEWAY_BIN:-$REPO_ROOT/gateway/target/release/zedlink-gateway}"
ICON_FILE="$REPO_ROOT/zed-source/crates/zed/resources/app-icon-preview.png"

[[ -x "$ZED_BIN" ]] || { printf 'ERROR: Patched Zed binary not found: %s\n' "$ZED_BIN" >&2; exit 1; }
[[ -x "$GW_BIN" ]] || { printf 'ERROR: Gateway binary not found: %s\n' "$GW_BIN" >&2; exit 1; }

mkdir -p "$OUT_DIR"
STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

BUNDLE="$STAGE/zedlink-linux-x86_64"
mkdir -p "$BUNDLE/bin" "$BUNDLE/tools" "$BUNDLE/assets"

install -m 755 "$ZED_BIN" "$BUNDLE/bin/zed"
install -m 755 "$GW_BIN" "$BUNDLE/bin/zedlink-gateway"
if command -v strip >/dev/null 2>&1; then
  strip "$BUNDLE/bin/zed" "$BUNDLE/bin/zedlink-gateway" 2>/dev/null || true
fi
install -m 755 "$REPO_ROOT/tools/setup_linux.sh" "$BUNDLE/tools/setup_linux.sh"
install -m 755 "$REPO_ROOT/tools/zedlink-ctl" "$BUNDLE/tools/zedlink-ctl"
if [[ -f "$ICON_FILE" ]]; then
  install -m 644 "$ICON_FILE" "$BUNDLE/assets/zedlink-zed.png"
fi

cat > "$BUNDLE/README_QUICKSTART.txt" <<'EOF'
ZedLink Linux Prebuilt Bundle (x86_64)
======================================

Quick start:
  1. Extract this archive anywhere.
  2. Run:
       bash tools/setup_linux.sh
  3. Follow the prompts (Tailscale Funnel, Cloudflare Tunnel, or your own reverse proxy).
  4. Open "ZedLink — Patched Zed" from your application menu and pair your phone with:
       zedlink-ctl pair
EOF

ARCHIVE="$OUT_DIR/zedlink-linux-x86_64.tar.gz"
tar czf "$ARCHIVE" -C "$STAGE" "zedlink-linux-x86_64"
(cd "$OUT_DIR" && sha256sum "zedlink-linux-x86_64.tar.gz" > SHA256SUMS)

ls -lh "$ARCHIVE" "$OUT_DIR/SHA256SUMS"
cat "$OUT_DIR/SHA256SUMS"
