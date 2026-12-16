# ZedLink FCM Push Relay (Cloudflare Worker)

Stateless, privacy-first push relay that forwards fixed ZedLink notification events (`approval`, `input`, `completed`, `failed`, `error`, `test`, ...) from self-hosted `zedlink-gateway` instances to Firebase Cloud Messaging HTTP v1 — without distributing `fcm-service-account.json` to users.

## Security & privacy properties

- **No chat content ever leaves your workstation:** the relay rejects arbitrary `title`/`body` text and only accepts an allowlisted `event` enum, mapping it to fixed generic strings (`"A Zed Agent session needs your approval."`, etc.).
- **Zero credentials in the APK or git:** `fcm-service-account.json` lives solely as encrypted Cloudflare Worker secrets (`FCM_PROJECT_ID`, `FCM_CLIENT_EMAIL`, `FCM_PRIVATE_KEY`).
- **Per-IP & per-token rate limiting** built in, plus optional `RELAY_SHARED_SECRET` (`Authorization: Bearer ...`) for private deployments.
- **Automatic stale-token pruning:** maps Firebase `UNREGISTERED` responses to HTTP `410 Gone` so `zedlink-gateway` removes dead registrations.

## Deploy (Option A — Wrangler CLI)

1. Authenticate once:
   ```bash
   npx wrangler login
   ```
2. Deploy the Worker and upload encrypted secrets from your local service account file:
   ```bash
   bash tools/fcm-relay/deploy.sh ~/.local/state/zedlink/fcm-service-account.json
   ```
3. Verify health:
   ```bash
   curl -s https://zedlink-fcm-relay.<your-subdomain>.workers.dev/health
   # {"ok":true,"service":"zedlink-fcm-relay","version":1}
   ```

## Deploy (Option B — Cloudflare Dashboard, no Node.js needed)

1. Open **Cloudflare Dashboard → Workers & Pages → Create → Create Worker**, name it `zedlink-fcm-relay`, and paste the contents of `worker.js`.
2. Go to **Settings → Variables and Secrets** and add **encrypted Secrets**:
   - `FCM_PROJECT_ID` — `project_id` from your Firebase service account JSON
   - `FCM_CLIENT_EMAIL` — `client_email`
   - `FCM_PRIVATE_KEY` — `private_key` (full PEM including `-----BEGIN PRIVATE KEY-----` ... `-----END PRIVATE KEY-----`)
   - *(optional)* `RELAY_SHARED_SECRET` — shared bearer token if you want a private relay
3. Click **Deploy** and check `https://zedlink-fcm-relay.<your-subdomain>.workers.dev/health`.

## Configure `zedlink-gateway`

Set `ZEDLINK_FCM_RELAY_URL` to your Worker's `/v1/push` endpoint:

```bash
ZEDLINK_FCM_RELAY_URL="https://zedlink-fcm-relay.<your-subdomain>.workers.dev/v1/push"
# Optional if RELAY_SHARED_SECRET is configured:
# ZEDLINK_FCM_RELAY_KEY="<your-secret>"
```

To disable FCM completely even when a default relay URL is compiled in:

```bash
ZEDLINK_FCM_RELAY_URL=off
```

*(If a local `fcm-service-account.json` or `ZEDLINK_FCM_SERVICE_ACCOUNT` is present on the host, `zedlink-gateway` uses direct FCM unless `ZEDLINK_FCM_RELAY_URL` is explicitly set.)*
