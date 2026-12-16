#!/usr/bin/env bash
set -euo pipefail

# Deploy the ZedLink Cloudflare Worker FCM push relay and upload secrets
# from a local Firebase service account JSON without printing secret values.
#
# Usage:
#   bash tools/fcm-relay/deploy.sh [path/to/fcm-service-account.json]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SA_PATH="${1:-${ZEDLINK_FCM_SERVICE_ACCOUNT:-$HOME/.local/state/zedlink/fcm-service-account.json}}"

if [[ ! -f "$SA_PATH" ]]; then
  printf 'ERROR: Firebase service account JSON not found: %s\n' "$SA_PATH" >&2
  exit 1
fi

if command -v wrangler >/dev/null 2>&1; then
  WRANGLER=(wrangler)
elif command -v npx >/dev/null 2>&1; then
  WRANGLER=(npx --yes wrangler)
else
  printf 'ERROR: Neither wrangler nor npx found. Install Node.js or deploy worker.js via Cloudflare Dashboard.\n' >&2
  exit 1
fi

cd "$SCRIPT_DIR"

printf 'Deploying zedlink-fcm-relay Worker...\n'
"${WRANGLER[@]}" deploy

printf 'Uploading Firebase credentials as encrypted Worker secrets...\n'
python3 - "$SA_PATH" <<'PY' | "${WRANGLER[@]}" secret bulk
import json, sys
data = json.load(open(sys.argv[1], "r", encoding="utf-8"))
for key in ("project_id", "client_email", "private_key"):
    if not data.get(key):
        raise SystemExit(f"Missing {key} in service account JSON")
payload = {
    "FCM_PROJECT_ID": data["project_id"],
    "FCM_CLIENT_EMAIL": data["client_email"],
    "FCM_PRIVATE_KEY": data["private_key"],
}
if data.get("token_uri"):
    payload["FCM_TOKEN_URI"] = data["token_uri"]
print(json.dumps(payload))
PY

printf 'Done! Test with: curl -s https://<your-worker-url>/health\n'
