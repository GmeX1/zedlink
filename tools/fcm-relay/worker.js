// ZedLink Stateless FCM Push Relay (Cloudflare Worker)
// Zero npm dependencies; uses Web Crypto API for RS256 Google OAuth2 JWT signing.
// Secrets (set via `wrangler secret put` or Cloudflare Dashboard — never commit):
//   FCM_PROJECT_ID   - Firebase project_id
//   FCM_CLIENT_EMAIL - Service account client_email
//   FCM_PRIVATE_KEY  - Service account PKCS#8 private_key PEM
// Optional secret:
//   RELAY_SHARED_SECRET - If set, requires `Authorization: Bearer <secret>`

const EVENT_MESSAGES = Object.freeze({
  approval: {
    kind: "approval",
    body: "A Zed Agent session needs your approval.",
  },
  input: {
    kind: "input",
    body: "A Zed Agent session needs your input.",
  },
  completed: {
    kind: "status",
    body: "A Zed Agent session completed.",
  },
  failed: {
    kind: "status",
    body: "A Zed Agent session failed.",
  },
  cancelled: {
    kind: "status",
    body: "A Zed Agent session was cancelled.",
  },
  max_turn_requests: {
    kind: "status",
    body: "A Zed Agent session reached its turn request limit.",
  },
  max_tokens: {
    kind: "status",
    body: "A Zed Agent session reached its output limit.",
  },
  refusal: {
    kind: "status",
    body: "A Zed Agent request was refused.",
  },
  error: {
    kind: "status",
    body: "A Zed Agent session stopped with an error.",
  },
  stopped: {
    kind: "status",
    body: "A Zed Agent session stopped. Open it to review the result.",
  },
  test: {
    kind: "status",
    body: "Native push is ready for this device.",
  },
  status: {
    kind: "status",
    body: "A Zed Agent session updated.",
  },
});

const TOKEN_RE = /^[\x21-\x7e]{100,512}$/;
const UUID_RE = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
const TARGET_ID_RE = /^[a-zA-Z0-9._:-]{1,64}$/;
const THREAD_ID_RE = /^[a-zA-Z0-9._:-]{1,128}$/;

const MAX_BODY_BYTES = 2048;
const TOKEN_RATE_LIMIT_PER_MIN = 30;
const IP_RATE_LIMIT_PER_MIN = 120;
const RATE_WINDOW_MS = 60_000;

// In-isolate caches (reset cleanly on worker cold start)
let cachedOAuth = null; // { token: string, expiresAtMs: number }
let cachedSigningKey = null; // { pem: string, key: CryptoKey }
const rateBuckets = new Map(); // key -> { count: number, resetAtMs: number }

function jsonResponse(payload, status = 200) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
    },
  });
}

function timingSafeEqualString(a, b) {
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  if (ab.byteLength !== bb.byteLength) return false;
  if (typeof crypto.subtle.timingSafeEqual === "function") {
    return crypto.subtle.timingSafeEqual(ab, bb);
  }
  let diff = 0;
  for (let i = 0; i < ab.byteLength; i++) diff |= ab[i] ^ bb[i];
  return diff === 0;
}

function checkRateLimit(key, limit, nowMs) {
  if (rateBuckets.size >= 4096) {
    for (const [k, v] of rateBuckets.entries()) {
      if (v.resetAtMs <= nowMs) rateBuckets.delete(k);
    }
    while (rateBuckets.size >= 4096) {
      const oldestKey = rateBuckets.keys().next().value;
      if (oldestKey === undefined) break;
      rateBuckets.delete(oldestKey);
    }
  }
  const existing = rateBuckets.get(key);
  if (!existing || existing.resetAtMs <= nowMs) {
    rateBuckets.set(key, { count: 1, resetAtMs: nowMs + RATE_WINDOW_MS });
    return true;
  }
  if (existing.count >= limit) return false;
  existing.count += 1;
  return true;
}

async function readBodyWithLimit(request, maxBytes) {
  if (!request.body || typeof request.body.getReader !== "function") {
    const raw = await request.text();
    if (new TextEncoder().encode(raw).byteLength > maxBytes) {
      return null;
    }
    return raw;
  }
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => {});
        return null;
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const combined = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    combined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder().decode(combined);
}

function base64UrlEncode(bytes) {
  let binary = "";
  const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < arr.byteLength; i++) {
    binary += String.fromCharCode(arr[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64UrlEncodeJson(obj) {
  return base64UrlEncode(new TextEncoder().encode(JSON.stringify(obj)));
}

function pemToDerBytes(pem) {
  const normalized = pem.replace(/\\n/g, "\n");
  const stripped = normalized
    .replace(/-----BEGIN [A-Z0-9 ]+-----/g, "")
    .replace(/-----END [A-Z0-9 ]+-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(stripped);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

async function importSigningKey(pem) {
  if (cachedSigningKey && cachedSigningKey.pem === pem) {
    return cachedSigningKey.key;
  }
  const der = pemToDerBytes(pem);
  const key = await crypto.subtle.importKey(
    "pkcs8",
    der,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  cachedSigningKey = { pem, key };
  return key;
}

async function getOAuthAccessToken(env, forceRefresh = false) {
  const nowMs = Date.now();
  if (!forceRefresh && cachedOAuth && nowMs < cachedOAuth.expiresAtMs) {
    return cachedOAuth.token;
  }
  const tokenUri = env.FCM_TOKEN_URI || "https://oauth2.googleapis.com/token";
  const iat = Math.floor(nowMs / 1000);
  const exp = iat + 3300; // 55 minutes

  const headerB64 = base64UrlEncodeJson({ alg: "RS256", typ: "JWT" });
  const claimsB64 = base64UrlEncodeJson({
    iss: env.FCM_CLIENT_EMAIL,
    sub: env.FCM_CLIENT_EMAIL,
    aud: tokenUri,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    iat,
    exp,
  });
  const signingInput = `${headerB64}.${claimsB64}`;
  const key = await importSigningKey(env.FCM_PRIVATE_KEY);
  const sig = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    key,
    new TextEncoder().encode(signingInput)
  );
  const assertion = `${signingInput}.${base64UrlEncode(sig)}`;

  const form = `grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=${assertion}`;
  const resp = await fetch(tokenUri, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: form,
  });
  if (!resp.ok) {
    throw new Error(`OAuth2 token exchange failed: HTTP ${resp.status}`);
  }
  const data = await resp.json();
  if (!data || typeof data.access_token !== "string") {
    throw new Error("OAuth2 response missing access_token");
  }
  const ttlSec = Math.max(60, Number(data.expires_in || 3600) - 300);
  cachedOAuth = { token: data.access_token, expiresAtMs: nowMs + ttlSec * 1000 };
  return cachedOAuth.token;
}

async function sendToFcm(env, token, dataMap) {
  const url = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(env.FCM_PROJECT_ID)}/messages:send`;
  const body = JSON.stringify({
    message: {
      token,
      android: {
        priority: "high",
        ttl: "300s",
      },
      data: dataMap,
    },
  });

  for (let attempt = 0; attempt < 2; attempt++) {
    const accessToken = await getOAuthAccessToken(env, attempt > 0);
    const resp = await fetch(url, {
      method: "POST",
      headers: {
        authorization: `Bearer ${accessToken}`,
        "content-type": "application/json",
      },
      body,
    });
    if (resp.ok) {
      return { outcome: "sent" };
    }
    const text = await resp.text().catch(() => "");
    if (resp.status === 404 || text.includes("UNREGISTERED")) {
      return { outcome: "unregistered" };
    }
    if (resp.status === 401 && attempt === 0) {
      cachedOAuth = null;
      continue;
    }
    if (resp.status === 400 && text.includes("INVALID_ARGUMENT")) {
      return { outcome: "invalid_token" };
    }
    return { outcome: "upstream_error", status: resp.status };
  }
  return { outcome: "upstream_error", status: 502 };
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (request.method === "GET" && (url.pathname === "/" || url.pathname === "/health")) {
      const configured = Boolean(env.FCM_PROJECT_ID && env.FCM_CLIENT_EMAIL && env.FCM_PRIVATE_KEY);
      return jsonResponse({ ok: configured, service: "zedlink-fcm-relay", version: 1 }, configured ? 200 : 503);
    }

    if (request.method !== "POST" || url.pathname !== "/v1/push") {
      return jsonResponse({ error: "NOT_FOUND" }, 404);
    }

    if (!env.FCM_PROJECT_ID || !env.FCM_CLIENT_EMAIL || !env.FCM_PRIVATE_KEY) {
      return jsonResponse({ error: "RELAY_NOT_CONFIGURED" }, 503);
    }

    if (env.RELAY_SHARED_SECRET) {
      const auth = request.headers.get("authorization") || "";
      const expected = `Bearer ${env.RELAY_SHARED_SECRET}`;
      if (!timingSafeEqualString(auth, expected)) {
        return jsonResponse({ error: "UNAUTHORIZED" }, 401);
      }
    }

    const nowMs = Date.now();
    const clientIp = request.headers.get("cf-connecting-ip") || "unknown";
    if (!checkRateLimit(`ip:${clientIp}`, IP_RATE_LIMIT_PER_MIN, nowMs)) {
      return jsonResponse({ error: "RATE_LIMITED" }, 429);
    }

    const contentLength = Number(request.headers.get("content-length") || "0");
    if (contentLength > MAX_BODY_BYTES) {
      return jsonResponse({ error: "PAYLOAD_TOO_LARGE" }, 413);
    }

    const rawBody = await readBodyWithLimit(request, MAX_BODY_BYTES);
    if (rawBody === null) {
      return jsonResponse({ error: "PAYLOAD_TOO_LARGE" }, 413);
    }

    let payload;
    try {
      payload = JSON.parse(rawBody);
    } catch {
      return jsonResponse({ error: "INVALID_JSON" }, 400);
    }

    if (!payload || typeof payload !== "object") {
      return jsonResponse({ error: "INVALID_REQUEST" }, 400);
    }

    const token = typeof payload.token === "string" ? payload.token : "";
    const event = typeof payload.event === "string" ? payload.event : "";
    const gatewayId = typeof payload.gateway_id === "string" ? payload.gateway_id : "";
    const targetId = typeof payload.target_id === "string" ? payload.target_id : "";
    const threadId = typeof payload.thread_id === "string" ? payload.thread_id : "";

    if (!TOKEN_RE.test(token)) {
      return jsonResponse({ error: "INVALID_TOKEN" }, 400);
    }
    const spec = Object.prototype.hasOwnProperty.call(EVENT_MESSAGES, event)
      ? EVENT_MESSAGES[event]
      : null;
    if (!spec) {
      return jsonResponse({ error: "INVALID_EVENT" }, 400);
    }
    if (gatewayId && !UUID_RE.test(gatewayId)) {
      return jsonResponse({ error: "INVALID_GATEWAY_ID" }, 400);
    }
    if (targetId && !TARGET_ID_RE.test(targetId)) {
      return jsonResponse({ error: "INVALID_TARGET_ID" }, 400);
    }
    if (threadId && !THREAD_ID_RE.test(threadId)) {
      return jsonResponse({ error: "INVALID_THREAD_ID" }, 400);
    }

    if (!checkRateLimit(`tok:${token.slice(-32)}`, TOKEN_RATE_LIMIT_PER_MIN, nowMs)) {
      return jsonResponse({ error: "RATE_LIMITED" }, 429);
    }

    const dataMap = {
      title: "ZedLink",
      body: spec.body,
      kind: spec.kind,
    };
    if (gatewayId) dataMap.gateway_id = gatewayId;
    if (targetId) dataMap.target_id = targetId;
    if (threadId) dataMap.thread_id = threadId;

    try {
      const result = await sendToFcm(env, token, dataMap);
      if (result.outcome === "sent") {
        return jsonResponse({ delivered: true }, 200);
      }
      if (result.outcome === "unregistered") {
        return jsonResponse({ error: "UNREGISTERED" }, 410);
      }
      if (result.outcome === "invalid_token") {
        return jsonResponse({ error: "INVALID_TOKEN" }, 400);
      }
      return jsonResponse({ error: "FCM_UPSTREAM_ERROR" }, 502);
    } catch {
      return jsonResponse({ error: "FCM_RELAY_ERROR" }, 502);
    }
  },
};
