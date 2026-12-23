mod agent_artwork;

use anyhow::{Context, Result, bail};
use axum::{
    Json, Router,
    body::{Body, Bytes},
    extract::{
        ConnectInfo, DefaultBodyLimit, Path as AxumPath, Query, Request as AxumRequest, State,
        WebSocketUpgrade,
        ws::{Message, WebSocket},
    },
    http::{HeaderMap, HeaderName, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use axum_server::tls_rustls::RustlsConfig;
use base64::{
    Engine as _,
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
};
use futures_util::SinkExt;
use isahc::{
    HttpClient,
    config::{RedirectPolicy, VersionNegotiation},
    prelude::*,
};
use jwt_simple::prelude::*;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::{HashMap, HashSet},
    fs::{self, DirBuilder, OpenOptions},
    io::Write,
    net::{IpAddr, SocketAddr},
    path::{Path, PathBuf},
    sync::Arc,
    time::{Duration, Instant},
};
#[cfg(unix)]
use std::{
    fs::Permissions,
    os::unix::fs::{DirBuilderExt, FileTypeExt, OpenOptionsExt, PermissionsExt},
    os::unix::net::UnixStream as StdUnixStream,
};
#[cfg(windows)]
use std::io::BufRead;
#[cfg(windows)]
use std::net::TcpStream as StdTcpStream;
use subtle::ConstantTimeEq;
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    sync::{Mutex, Notify, Semaphore, broadcast},
    task::JoinSet,
};
#[cfg(unix)]
use tokio::net::{UnixListener, UnixStream};
#[cfg(windows)]
use tokio::net::{TcpListener, TcpStream};
use uuid::Uuid;
use web_push::{
    ContentEncoding, IsahcWebPushClient, SubscriptionInfo, Urgency, VapidSignatureBuilder,
    WebPushClient, WebPushError, WebPushMessageBuilder,
};

const MAX_RPC: usize = 2 * 1024 * 1024;
const MAX_PROBE_RESPONSE: u64 = 4 * 1024 * 1024;
const PAIR_TTL: Duration = Duration::from_secs(300);
const MAX_DEVICES: usize = 32;
const MAX_WEBSOCKETS: usize = 64;
const MAX_DIAGRAM_SOURCE: usize = 8 * 1024;
const MAX_DIAGRAM_PNG: usize = 700 * 1024;
const EVENT_POLL: Duration = Duration::from_secs(1);
const WS_KEEPALIVE: Duration = Duration::from_secs(10);
const NOTIFICATION_POLL: Duration = Duration::from_secs(2);
const PUSH_TIMEOUT: Duration = Duration::from_secs(12);

#[derive(Clone)]
struct Gateway(Arc<Inner>);
struct Inner {
    directory: PathBuf,
    targets: Vec<ProbeTarget>,
    route_origins: Vec<String>,
    tls_identities: Vec<TlsIdentity>,
    persisted: Mutex<Persisted>,
    pairing: Mutex<Option<Pairing>>,
    pairing_updates: broadcast::Sender<PairingUpdate>,
    probe_limit: Arc<Semaphore>,
    websocket_limit: Arc<Semaphore>,
    diagram_limit: Arc<Semaphore>,
    shutdown: Arc<Notify>,
    push_client: IsahcWebPushClient,
    apns: Option<ApnsProvider>,
    fcm: Option<FcmProvider>,
    lan_info: Option<LanInfo>,
}
#[derive(Clone, Serialize)]
struct LanInfo {
    port: u16,
    tls_sha256: String,
    mdns_host: String,
    mdns_service: &'static str,
}
struct ApnsProvider {
    team_id: String,
    key_id: String,
    key_pem: String,
    client: HttpClient,
}
const DEFAULT_FCM_RELAY_URL: Option<&str> =
    Some("https://zedlink-fcm-relay.ananimka27.workers.dev/v1/push");

enum FcmProvider {
    Direct(FcmDirectProvider),
    Relay(FcmRelayProvider),
}
struct FcmDirectProvider {
    project_id: String,
    client_email: String,
    private_key_pem: String,
    token_uri: String,
    cached_token: Mutex<Option<(String, Instant)>>,
    client: HttpClient,
}
struct FcmRelayProvider {
    url: String,
    shared_secret: Option<String>,
    client: HttpClient,
}
#[derive(Clone)]
struct TlsIdentity {
    id: String,
    cert: PathBuf,
    key: PathBuf,
    config: RustlsConfig,
}
#[derive(Clone, Serialize, Deserialize)]
struct Persisted {
    gateway_id: Uuid,
    devices: Vec<Device>,
    #[serde(default)]
    vapid_private_key: String,
    #[serde(default)]
    push_subscriptions: Vec<PushSubscription>,
    #[serde(default)]
    apns_devices: Vec<ApnsDevice>,
    #[serde(default)]
    fcm_devices: Vec<FcmDevice>,
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
struct ApnsDevice {
    device_id: Uuid,
    token: String,
    environment: String,
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
struct FcmDevice {
    device_id: Uuid,
    token: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FcmRegistrationRequest {
    token: String,
}
#[derive(Clone, Serialize, Deserialize)]
struct Device {
    id: Uuid,
    name: String,
    digest: String,
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
struct PushSubscription {
    device_id: Uuid,
    subscription: SubscriptionInfo,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ApnsRegistrationRequest {
    token: String,
    environment: String,
}
struct Pairing {
    id: Uuid,
    digest: [u8; 32],
    watch_digest: [u8; 32],
    kind: PairingKind,
    expires: Instant,
    attempts: u8,
}
#[derive(Clone, Serialize)]
struct PairingUpdate {
    pairing_id: Uuid,
    status: &'static str,
    attempts_remaining: u8,
}
#[derive(Clone, Copy)]
enum PairingKind {
    Hex,
    Decimal,
}
#[derive(Deserialize)]
struct PairRequest {
    code: String,
    device_name: String,
}
#[derive(Deserialize)]
struct EventQuery {
    thread_id: String,
    after_sequence: Option<u64>,
    target_id: Option<String>,
}
#[derive(Deserialize)]
struct PairingEventQuery {
    pairing_id: String,
}
#[derive(Deserialize)]
struct UnsubscribeRequest {
    endpoint: String,
}
#[derive(Deserialize)]
struct NotificationTestRequest {
    endpoint: String,
}

#[derive(Clone, Default)]
struct ThreadObservation {
    status: String,
    approvals: HashSet<String>,
    inputs: HashSet<String>,
    had_error: bool,
    last_sequence: u64,
}

fn thread_notification(
    previous: &ThreadObservation,
    current: &ThreadObservation,
    stop_reason: Option<&str>,
) -> Option<&'static str> {
    if current
        .approvals
        .iter()
        .any(|id| !previous.approvals.contains(id))
    {
        Some("A Zed Agent session needs your approval.")
    } else if current
        .inputs
        .iter()
        .any(|id| !previous.inputs.contains(id))
    {
        Some("A Zed Agent session needs your input.")
    } else if let Some(reason) = stop_reason {
        match reason {
            "completed" if current.had_error => Some("A Zed Agent session failed."),
            "completed" => Some("A Zed Agent session completed."),
            "cancelled" => Some("A Zed Agent session was cancelled."),
            "max_turn_requests" => Some("A Zed Agent session reached its turn request limit."),
            "max_tokens" => Some("A Zed Agent session reached its output limit."),
            "refusal" => Some("A Zed Agent request was refused."),
            "error" => Some("A Zed Agent session stopped with an error."),
            _ => Some("A Zed Agent session stopped. Open it to review the reason."),
        }
    } else if !previous.had_error && current.had_error {
        Some("A Zed Agent session failed.")
    } else if previous.status == "Generating" && current.status == "Idle" {
        Some("A Zed Agent session stopped. Open it to review the result.")
    } else {
        None
    }
}

fn pending_approval_keys(snapshot: &Value) -> HashSet<String> {
    let mut keys = HashSet::new();
    let mut add = |rows: Option<&Vec<Value>>, child: &str| {
        for row in rows.into_iter().flatten() {
            if let Some(id) = row["approval_id"].as_str() {
                keys.insert(format!(
                    "{}:{child}:{}:{id}",
                    snapshot["epoch"], row["turn_id"]
                ));
            }
        }
    };
    add(snapshot["pending_approvals"].as_array(), "");
    for child in snapshot["subagents"].as_array().into_iter().flatten() {
        add(
            child["pending_approvals"].as_array(),
            child["session_id"].as_str().unwrap_or(""),
        );
    }
    keys
}

fn latest_stop_reason(events: &Value, through_sequence: u64) -> Option<&str> {
    events
        .as_array()?
        .iter()
        .rev()
        .find(|event| {
            event["kind"] == "turn.stopped"
                && event["sequence"]
                    .as_u64()
                    .is_some_and(|sequence| sequence <= through_sequence)
        })
        .and_then(|event| event["stop_reason"].as_str())
}

enum PushOutcome {
    Sent,
    Stale,
    Failed,
}

#[derive(Clone, Deserialize)]
struct TlsListenerConfig {
    id: String,
    bind: SocketAddr,
    #[serde(default)]
    cert: Option<PathBuf>,
    #[serde(default)]
    key: Option<PathBuf>,
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    insecure_loopback: bool,
}

enum ListenerTransport {
    Tls(RustlsConfig),
    LoopbackHttp,
}

#[derive(Deserialize)]
struct ListenerFile {
    version: u8,
    listeners: Vec<TlsListenerConfig>,
}

#[derive(Clone, Deserialize)]
struct ProbeTarget {
    id: String,
    label: String,
    probe: PathBuf,
}

#[derive(Deserialize)]
struct TargetFile {
    version: u8,
    targets: Vec<ProbeTarget>,
}

fn application(state: Gateway) -> Router {
    Router::new()
        .route("/", get(browser_page))
        .route("/app.js", get(browser_script))
        .route("/ui.js", get(browser_ui_bundle))
        .route("/style.css", get(browser_style))
        .route("/manifest.webmanifest", get(browser_manifest))
        .route("/service-worker.js", get(browser_service_worker))
        .route("/fonts/terminal-icons.woff2", get(browser_terminal_font))
        .route("/icons/agents/{file}", get(browser_agent_artwork))
        .route("/icons/icon-192.png", get(browser_icon_192))
        .route("/icons/icon-512.png", get(browser_icon_512))
        .route("/v1/gateway", get(info))
        .route("/v1/pair", post(pair))
        .route("/v1/pairing-events", get(pairing_events))
        .route(
            "/v1/rpc",
            post(rpc).layer(middleware::from_fn(rpc_no_store_and_gzip)),
        )
        .route("/v1/events", get(events))
        .route("/v1/notifications/config", get(notification_config))
        .route("/v1/notifications/subscribe", post(notification_subscribe))
        .route("/v1/notifications/status", post(notification_status))
        .route(
            "/v1/notifications/unsubscribe",
            post(notification_unsubscribe),
        )
        .route("/v1/notifications/test", post(notification_test))
        .route(
            "/v1/notifications/apns",
            get(apns_status).post(apns_register).delete(apns_unregister),
        )
        .route("/v1/notifications/apns/test", post(apns_test))
        .route(
            "/v1/notifications/fcm",
            get(fcm_status).post(fcm_register).delete(fcm_unregister),
        )
        .route("/v1/notifications/fcm/test", post(fcm_test))
        .layer(DefaultBodyLimit::max(MAX_RPC))
        .with_state(state)
}

async fn require_private_peer(
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    request: AxumRequest,
    next: Next,
) -> Response {
    if !private_ip(peer.ip()) {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"error": "PRIVATE_NETWORK_REQUIRED"})),
        )
            .into_response();
    }
    next.run(request).await
}

fn local_mdns_hostname() -> String {
    let raw = fs::read_to_string("/etc/hostname")
        .ok()
        .or_else(|| std::env::var("HOSTNAME").ok())
        .or_else(|| std::env::var("COMPUTERNAME").ok())
        .unwrap_or_else(|| "zedlink".to_owned());
    let first_label = raw.trim().split('.').next().unwrap_or("zedlink");
    let sanitized: String = first_label
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' {
                c.to_ascii_lowercase()
            } else {
                '-'
            }
        })
        .take(63)
        .collect();
    let trimmed = sanitized.trim_matches('-');
    let host = if trimmed.is_empty() {
        "zedlink"
    } else {
        trimmed
    };
    format!("{host}.local")
}

fn pem_cert_sha256_hex(cert_pem: &str) -> Result<String> {
    let mut b64 = String::new();
    let mut inside = false;
    for line in cert_pem.lines() {
        let trimmed = line.trim();
        if trimmed == "-----BEGIN CERTIFICATE-----" {
            inside = true;
            continue;
        }
        if trimmed == "-----END CERTIFICATE-----" {
            break;
        }
        if inside {
            b64.push_str(trimmed);
        }
    }
    if b64.is_empty() {
        bail!("LAN TLS certificate PEM contains no certificate block");
    }
    let der = STANDARD
        .decode(b64.as_bytes())
        .context("invalid LAN TLS certificate base64")?;
    Ok(hex::encode(Sha256::digest(&der)))
}

fn ensure_lan_tls_identity(directory: &Path, mdns_host: &str) -> Result<(PathBuf, PathBuf, String)> {
    if !directory.exists() {
        create_private_dir(directory)?;
    }
    if !is_private_dir_metadata(&fs::metadata(directory)?) {
        bail!("state directory must be private before generating LAN TLS key");
    }
    let cert_path = directory.join("lan-cert.pem");
    let key_path = directory.join("lan-key.pem");
    if cert_path.exists() && key_path.exists() {
        if is_private_file_metadata(&fs::metadata(&key_path)?) {
            if let Ok(cert_pem) = fs::read_to_string(&cert_path) {
                if let Ok(fp) = pem_cert_sha256_hex(&cert_pem) {
                    return Ok((cert_path, key_path, fp));
                }
            }
        }
    }
    let mut params = rcgen::CertificateParams::new(vec![
        mdns_host.to_owned(),
        "zedlink.local".to_owned(),
        "localhost".to_owned(),
        "127.0.0.1".to_owned(),
    ])
    .context("create LAN TLS certificate params")?;
    params.distinguished_name.push(
        rcgen::DnType::CommonName,
        format!("ZedLink Local ({mdns_host})"),
    );
    let key_pair = rcgen::KeyPair::generate_for(&rcgen::PKCS_ECDSA_P256_SHA256)
        .context("generate LAN TLS key pair")?;
    let cert = params
        .self_signed(&key_pair)
        .context("self-sign LAN TLS certificate")?;
    let cert_pem = cert.pem();
    let key_pem = key_pair.serialize_pem();
    let fp = hex::encode(Sha256::digest(cert.der().as_ref()));

    let tmp_key = directory.join(format!("lan-key-{}.tmp", Uuid::new_v4()));
    {
        let mut opts = OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        opts.mode(0o600);
        let mut f = opts.open(&tmp_key)?;
        set_private_file_permissions(&tmp_key)?;
        f.write_all(key_pem.as_bytes())?;
        f.sync_all()?;
    }
    #[cfg(windows)]
    if key_path.exists() {
        let _ = fs::remove_file(&key_path);
    }
    fs::rename(&tmp_key, &key_path)?;

    let tmp_cert = directory.join(format!("lan-cert-{}.tmp", Uuid::new_v4()));
    {
        let mut opts = OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        opts.mode(0o600);
        let mut f = opts.open(&tmp_cert)?;
        set_private_file_permissions(&tmp_cert)?;
        f.write_all(cert_pem.as_bytes())?;
        f.sync_all()?;
    }
    #[cfg(windows)]
    if cert_path.exists() {
        let _ = fs::remove_file(&cert_path);
    }
    fs::rename(&tmp_cert, &cert_path)?;
    Ok((cert_path, key_path, fp))
}

fn configured_lan_port() -> Result<Option<u16>> {
    match std::env::var("ZEDLINK_LAN_PORT") {
        Ok(raw) => {
            let trimmed = raw.trim();
            if trimmed.is_empty() || trimmed == "0" {
                return Ok(None);
            }
            let port: u16 = trimmed.parse().context("invalid ZEDLINK_LAN_PORT")?;
            Ok((port > 0).then_some(port))
        }
        Err(std::env::VarError::NotPresent) => Ok(None),
        Err(_) => bail!("invalid ZEDLINK_LAN_PORT"),
    }
}

fn start_mdns_advertiser(gateway_id: Uuid, lan_info: &LanInfo) -> Result<mdns_sd::ServiceDaemon> {
    let daemon = mdns_sd::ServiceDaemon::new().context("start mDNS daemon")?;
    // LAN TLS listener binds IPv4 0.0.0.0:<port>; keep mDNS IPv4-only so Android NsdManager
    // never resolves an unreachable IPv6 address.
    let _ = daemon.disable_interface(mdns_sd::IfKind::IPv6);
    let service_type = "_zedlink._tcp.local.";
    let short_id = &gateway_id.to_string()[..8];
    let instance_name = format!("zedlink-{short_id}");
    let host_fqdn = format!("{}.", lan_info.mdns_host.trim_end_matches('.'));
    let gateway_str = gateway_id.to_string();
    let properties = [
        ("v", "1"),
        ("gw", gateway_str.as_str()),
        ("fp", lan_info.tls_sha256.as_str()),
        ("host", lan_info.mdns_host.as_str()),
    ];
    let service_info = mdns_sd::ServiceInfo::new(
        service_type,
        &instance_name,
        &host_fqdn,
        (),
        lan_info.port,
        &properties[..],
    )
    .context("build mDNS service info")?
    .enable_addr_auto();
    daemon
        .register(service_info)
        .context("register _zedlink._tcp mDNS service")?;
    Ok(daemon)
}

fn is_private_file_metadata(metadata: &fs::Metadata) -> bool {
    #[cfg(unix)]
    {
        metadata.is_file() && metadata.permissions().mode() & 0o077 == 0
    }
    #[cfg(not(unix))]
    {
        metadata.is_file()
    }
}

fn is_private_dir_metadata(metadata: &fs::Metadata) -> bool {
    #[cfg(unix)]
    {
        metadata.is_dir() && metadata.permissions().mode() & 0o077 == 0
    }
    #[cfg(not(unix))]
    {
        metadata.is_dir()
    }
}

fn create_private_dir(path: &Path) -> Result<()> {
    let mut builder = DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    builder.mode(0o700);
    builder.create(path)?;
    Ok(())
}

fn set_private_file_permissions(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        fs::set_permissions(path, Permissions::from_mode(0o600))?;
    }
    #[cfg(not(unix))]
    {
        let _ = path;
    }
    Ok(())
}

#[cfg(windows)]
#[derive(Serialize, Deserialize)]
struct WindowsLoopbackDescriptor {
    version: u8,
    port: u16,
    token: String,
}

#[cfg(windows)]
fn read_windows_descriptor(path: &Path) -> Result<WindowsLoopbackDescriptor> {
    let raw = fs::read_to_string(path).context("local bridge descriptor unavailable")?;
    let desc: WindowsLoopbackDescriptor =
        serde_json::from_str(&raw).context("invalid local bridge descriptor")?;
    if desc.version != 1 || desc.port == 0 || desc.token.len() < 32 || desc.token.len() > 128 {
        bail!("invalid local bridge descriptor");
    }
    Ok(desc)
}

#[cfg(windows)]
fn write_windows_descriptor(path: &Path, desc: &WindowsLoopbackDescriptor) -> Result<()> {
    let parent = path.parent().context("descriptor parent missing")?;
    let tmp = parent.join(format!("zedlink-desc-{}.tmp", Uuid::new_v4()));
    fs::write(&tmp, serde_json::to_vec(desc)?)?;
    let _ = fs::remove_file(path);
    fs::rename(&tmp, path)?;
    Ok(())
}

fn admin_endpoint_is_active(admin_socket: &Path) -> bool {
    #[cfg(unix)]
    {
        admin_socket.exists() && StdUnixStream::connect(admin_socket).is_ok()
    }
    #[cfg(windows)]
    {
        let Ok(desc) = read_windows_descriptor(admin_socket) else {
            return false;
        };
        let addr = SocketAddr::from(([127, 0, 0, 1], desc.port));
        let Ok(mut stream) = StdTcpStream::connect_timeout(&addr, Duration::from_millis(400)) else {
            return false;
        };
        let _ = stream.set_read_timeout(Some(Duration::from_millis(400)));
        let _ = stream.set_write_timeout(Some(Duration::from_millis(400)));
        let ping = format!("{}\n{{\"method\":\"devices\"}}\n", desc.token);
        if stream.write_all(ping.as_bytes()).is_err() || stream.flush().is_err() {
            return false;
        }
        let mut reader = std::io::BufReader::new(stream);
        let mut line = String::new();
        if reader.read_line(&mut line).is_err() {
            return false;
        }
        serde_json::from_str::<Value>(&line)
            .ok()
            .is_some_and(|val| val.get("gateway_id").and_then(Value::as_str).is_some())
    }
}

#[cfg(unix)]
type LocalStream = UnixStream;
#[cfg(windows)]
type LocalStream = TcpStream;

async fn connect_local_endpoint(path: &Path) -> Result<LocalStream> {
    #[cfg(unix)]
    {
        Ok(tokio::time::timeout(Duration::from_secs(3), UnixStream::connect(path)).await??)
    }
    #[cfg(windows)]
    {
        let desc = read_windows_descriptor(path)?;
        let mut stream = tokio::time::timeout(
            Duration::from_secs(3),
            TcpStream::connect(("127.0.0.1", desc.port)),
        )
        .await??;
        stream.write_all(desc.token.as_bytes()).await?;
        stream.write_all(b"\n").await?;
        Ok(stream)
    }
}

fn validate_listener(listener: &TlsListenerConfig) -> Result<()> {
    if listener.id.trim().is_empty() || listener.id.len() > 64 {
        bail!("listener id must contain 1 to 64 characters");
    }
    if listener.insecure_loopback {
        if !listener.bind.ip().is_loopback() {
            bail!(
                "loopback listener {} must bind a loopback address",
                listener.id
            );
        }
        if listener.cert.is_some() || listener.key.is_some() {
            bail!(
                "loopback listener {} must not specify TLS certificate or key paths",
                listener.id
            );
        }
        if listener.url.is_none() {
            bail!(
                "loopback listener {} must specify a trusted HTTPS public URL",
                listener.id
            );
        }
    } else {
        if !private_ip(listener.bind.ip()) {
            bail!(
                "listener {} must bind a loopback or private address",
                listener.id
            );
        }
        let Some(cert) = listener.cert.as_ref() else {
            bail!("listener {} certificate path is required", listener.id);
        };
        let Some(key) = listener.key.as_ref() else {
            bail!("listener {} private key path is required", listener.id);
        };
        if !cert.is_absolute() || !key.is_absolute() {
            bail!(
                "listener {} certificate and key paths must be absolute",
                listener.id
            );
        }
        if !is_private_file_metadata(&fs::metadata(key)?) {
            bail!(
                "listener {} TLS private key must be mode 0600 or stricter",
                listener.id
            );
        }
    }
    if let Some(origin) = &listener.url {
        let parsed = url::Url::parse(origin).context("invalid listener HTTPS origin")?;
        if parsed.scheme() != "https"
            || parsed.host_str().is_none()
            || parsed.username() != ""
            || parsed.password().is_some()
            || parsed.path() != "/"
            || parsed.query().is_some()
            || parsed.fragment().is_some()
        {
            bail!(
                "listener {} URL must be a trusted HTTPS origin",
                listener.id
            );
        }
    }
    Ok(())
}

async fn run_gateway(
    listeners: Vec<TlsListenerConfig>,
    targets: Vec<ProbeTarget>,
    directory: PathBuf,
) -> Result<()> {
    if listeners.is_empty() || listeners.len() > 16 {
        bail!("configure between 1 and 16 TLS listeners");
    }
    if !directory.is_absolute() {
        bail!("state path must be absolute");
    }
    let admin_socket = directory.join("admin.sock");
    if admin_endpoint_is_active(&admin_socket) {
        bail!("another ZedLink gateway already owns this state directory");
    }
    let mut addresses = HashSet::new();
    for listener in &listeners {
        validate_listener(listener)?;
        if !addresses.insert(listener.bind) {
            bail!("duplicate listener address: {}", listener.bind);
        }
    }

    let mut route_origins = listeners
        .iter()
        .filter_map(|listener| listener.url.clone())
        .collect::<Vec<_>>();
    route_origins.sort();
    route_origins.dedup();
    let mut servers_to_start = Vec::with_capacity(listeners.len());
    let mut tls_identities = Vec::new();
    for listener in listeners {
        if listener.insecure_loopback {
            servers_to_start.push((listener, ListenerTransport::LoopbackHttp));
        } else {
            let cert = listener
                .cert
                .clone()
                .context("validated TLS listener missing certificate path")?;
            let key = listener
                .key
                .clone()
                .context("validated TLS listener missing key path")?;
            let tls = RustlsConfig::from_pem_file(&cert, &key)
                .await
                .with_context(|| format!("load TLS identity for listener {}", listener.id))?;
            tls_identities.push(TlsIdentity {
                id: listener.id.clone(),
                cert,
                key,
                config: tls.clone(),
            });
            servers_to_start.push((listener, ListenerTransport::Tls(tls)));
        }
    }
    let lan_server = if let Some(lan_port) = configured_lan_port()? {
        if addresses.iter().any(|addr| addr.port() == lan_port) {
            eprintln!("WARNING: ZEDLINK_LAN_PORT {lan_port} collides with a configured listener; disabling Direct LAN listener");
            None
        } else {
            let lan_bind: SocketAddr = ([0, 0, 0, 0], lan_port).into();
            match std::net::TcpListener::bind(lan_bind) {
                Ok(listener) => {
                    if let Err(error) = listener.set_nonblocking(true) {
                        eprintln!(
                            "WARNING: Failed to configure Direct LAN listener on {lan_bind}: {error:#}; disabling Direct LAN listener"
                        );
                        None
                    } else {
                        let mdns_host = local_mdns_hostname();
                        let (cert, key, tls_sha256) =
                            ensure_lan_tls_identity(&directory, &mdns_host)?;
                        let tls = RustlsConfig::from_pem_file(&cert, &key)
                            .await
                            .context("load auto-generated LAN TLS identity")?;
                        let lan_info = LanInfo {
                            port: lan_port,
                            tls_sha256,
                            mdns_host,
                            mdns_service: "_zedlink._tcp",
                        };
                        Some((lan_port, listener, tls, lan_info))
                    }
                }
                Err(error) => {
                    eprintln!(
                        "WARNING: Failed to bind Direct LAN listener on {lan_bind}: {error:#}; disabling Direct LAN listener"
                    );
                    None
                }
            }
        }
    } else {
        None
    };

    let lan_info_for_state = lan_server.as_ref().map(|(_, _, _, info)| info.clone());
    let state = Gateway::load(
        directory,
        targets,
        route_origins,
        tls_identities,
        lan_info_for_state,
    )?;
    let mdns_daemon = if let Some((_, _, _, ref lan_info)) = lan_server {
        let gateway_id = state.0.persisted.lock().await.gateway_id;
        match start_mdns_advertiser(gateway_id, lan_info) {
            Ok(daemon) => {
                eprintln!(
                    "ZedLink mDNS advertising _zedlink._tcp on {}:{} (pin {}…)",
                    lan_info.mdns_host,
                    lan_info.port,
                    &lan_info.tls_sha256[..12]
                );
                Some(daemon)
            }
            Err(error) => {
                eprintln!("ZedLink mDNS advertisement unavailable: {error:#}");
                None
            }
        }
    } else {
        None
    };
    let admin = state.clone();
    tokio::spawn(async move {
        if let Err(error) = admin.admin_server().await {
            eprintln!("admin socket stopped: {error:#}");
        }
    });
    let notifications = state.clone();
    tokio::spawn(async move { notifications.notification_monitor().await });

    let mut servers = JoinSet::new();
    if let Some((lan_port, lan_listener, tls, _)) = lan_server {
        let lan_app = application(state.clone()).layer(middleware::from_fn(require_private_peer));
        eprintln!(
            "ZedLink route lan listening on https://0.0.0.0:{} (private/LAN peers only)",
            lan_port
        );
        // Isolate LAN TLS listener so a runtime error cannot terminate the primary gateway listener.
        tokio::spawn(async move {
            match axum_server::from_tcp_rustls(lan_listener, tls) {
                Ok(server) => {
                    if let Err(error) = server
                        .serve(lan_app.into_make_service_with_connect_info::<SocketAddr>())
                        .await
                    {
                        eprintln!("ZedLink LAN listener stopped: {error:#}");
                    }
                }
                Err(error) => {
                    eprintln!("ZedLink LAN listener failed to start: {error:#}");
                }
            }
        });
    }
    for (listener, transport) in servers_to_start {
        let app = application(state.clone());
        match transport {
            ListenerTransport::Tls(tls) => {
                eprintln!(
                    "ZedLink route {} listening on https://{}",
                    listener.id, listener.bind
                );
                servers.spawn(async move {
                    axum_server::bind_rustls(listener.bind, tls)
                        .serve(app.into_make_service())
                        .await
                        .with_context(|| format!("listener {} stopped", listener.id))
                });
            }
            ListenerTransport::LoopbackHttp => {
                let public_url = listener
                    .url
                    .as_deref()
                    .unwrap_or("https://reverse-proxy")
                    .to_owned();
                eprintln!(
                    "ZedLink route {} listening on http://{} (loopback behind {})",
                    listener.id, listener.bind, public_url
                );
                let tcp = tokio::net::TcpListener::bind(listener.bind)
                    .await
                    .with_context(|| {
                        format!(
                            "bind loopback listener {} on {}",
                            listener.id, listener.bind
                        )
                    })?;
                servers.spawn(async move {
                    axum::serve(tcp, app.into_make_service())
                        .await
                        .with_context(|| format!("listener {} stopped", listener.id))
                });
            }
        }
    }
    tokio::select! {
        result = servers.join_next() => {
            if let Some(daemon) = mdns_daemon {
                let _ = daemon.shutdown();
            }
            match result {
                Some(result) => result.context("gateway listener task failed")??,
                None => bail!("no gateway listener started"),
            }
        }
        _ = state.0.shutdown.notified() => {
            if let Some(daemon) = mdns_daemon {
                let _ = daemon.shutdown();
            }
            return Ok(());
        }
    }
    bail!("gateway listener stopped unexpectedly")
}

#[tokio::main]
async fn main() -> Result<()> {
    let args = std::env::args().skip(1).collect::<Vec<_>>();
    match args.first().map(String::as_str) {
        Some("serve") if args.len() == 6 => {
            let address: SocketAddr = args[1].parse().context("invalid listen address")?;
            let probe = PathBuf::from(&args[4]);
            let directory = PathBuf::from(&args[5]);
            run_gateway(
                vec![TlsListenerConfig {
                    id: "primary".into(),
                    bind: address,
                    cert: Some(PathBuf::from(&args[2])),
                    key: Some(PathBuf::from(&args[3])),
                    url: None,
                    insecure_loopback: false,
                }],
                vec![ProbeTarget {
                    id: "default".into(),
                    label: "This Zed".into(),
                    probe,
                }],
                directory,
            )
            .await
        }
        Some("serve-loopback") if args.len() == 5 => {
            let address: SocketAddr = args[1].parse().context("invalid listen address")?;
            let url = args[2].clone();
            let probe = PathBuf::from(&args[3]);
            let directory = PathBuf::from(&args[4]);
            run_gateway(
                vec![TlsListenerConfig {
                    id: "loopback".into(),
                    bind: address,
                    cert: None,
                    key: None,
                    url: Some(url),
                    insecure_loopback: true,
                }],
                vec![ProbeTarget {
                    id: "default".into(),
                    label: "This Zed".into(),
                    probe,
                }],
                directory,
            )
            .await
        }
        Some("serve-routes") if args.len() == 4 => {
            let path = PathBuf::from(&args[1]);
            if !path.is_absolute() {
                bail!("listener configuration path must be absolute");
            }
            if !is_private_file_metadata(&fs::metadata(&path)?) {
                bail!("listener configuration must be mode 0600 or stricter");
            }
            let config: ListenerFile = serde_json::from_slice(&fs::read(&path)?)
                .context("invalid listener configuration")?;
            if config.version != 1 {
                bail!("unsupported listener configuration version");
            }
            run_gateway(
                config.listeners,
                vec![ProbeTarget {
                    id: "default".into(),
                    label: "This Zed".into(),
                    probe: PathBuf::from(&args[2]),
                }],
                PathBuf::from(&args[3]),
            )
            .await
        }
        Some("serve-targets") if args.len() == 4 => {
            let listeners_path = PathBuf::from(&args[1]);
            let targets_path = PathBuf::from(&args[2]);
            for path in [&listeners_path, &targets_path] {
                if !path.is_absolute() {
                    bail!("configuration paths must be absolute");
                }
                if !is_private_file_metadata(&fs::metadata(path)?) {
                    bail!("configuration files must be mode 0600 or stricter");
                }
            }
            let listeners: ListenerFile = serde_json::from_slice(&fs::read(listeners_path)?)
                .context("invalid listener configuration")?;
            let targets: TargetFile = serde_json::from_slice(&fs::read(targets_path)?)
                .context("invalid target configuration")?;
            if listeners.version != 1 || targets.version != 1 {
                bail!("unsupported configuration version");
            }
            run_gateway(
                listeners.listeners,
                targets.targets,
                PathBuf::from(&args[3]),
            )
            .await
        }
        Some("admin") if args.len() >= 3 => {
            let command = match args[2].as_str() {
                "pair-code" if args.len() == 3 => json!({"method":"pair-code"}),
                "pair-short-code" if args.len() == 3 => json!({"method":"pair-short-code"}),
                "devices" if args.len() == 3 => json!({"method":"devices"}),
                "reload-tls" if args.len() == 3 => json!({"method":"reload-tls"}),
                "shutdown" if args.len() == 3 => json!({"method":"shutdown"}),
                "revoke" if args.len() == 4 => json!({"method":"revoke","device_id":args[3]}),
                _ => bail!(
                    "admin STATE_DIR pair-code|pair-short-code|devices|reload-tls|shutdown|revoke DEVICE_ID"
                ),
            };
            let mut stream =
                connect_local_endpoint(&Path::new(&args[1]).join("admin.sock")).await?;
            stream
                .write_all(serde_json::to_string(&command)?.as_bytes())
                .await?;
            stream.write_all(b"\n").await?;
            let mut response = String::new();
            BufReader::new(stream).read_line(&mut response).await?;
            print!("{response}");
            Ok(())
        }
        _ => bail!(
            "serve PRIVATE_IP:PORT CERT_PEM KEY_PEM PROBE_SOCKET STATE_DIR | serve-loopback LOOPBACK_IP:PORT PUBLIC_HTTPS_URL PROBE_SOCKET STATE_DIR | serve-routes LISTENERS_JSON PROBE_SOCKET STATE_DIR | serve-targets LISTENERS_JSON TARGETS_JSON STATE_DIR | admin STATE_DIR pair-code|pair-short-code|devices|reload-tls|shutdown|revoke DEVICE_ID"
        ),
    }
}
fn static_response(content_type: &'static str, body: &'static str) -> Response {
    let mut response = Response::new(Body::from(body));
    let headers = response.headers_mut();
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static(content_type));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        HeaderName::from_static("x-content-type-options"),
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        HeaderName::from_static("x-frame-options"),
        HeaderValue::from_static("DENY"),
    );
    headers.insert(
        HeaderName::from_static("referrer-policy"),
        HeaderValue::from_static("no-referrer"),
    );
    headers.insert(
        HeaderName::from_static("content-security-policy"),
        HeaderValue::from_static(
            "default-src 'none'; script-src 'self'; worker-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' blob:; font-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'",
        ),
    );
    response
}
async fn browser_page() -> Response {
    static_response(
        "text/html; charset=utf-8",
        include_str!("../web/index.html"),
    )
}
async fn browser_script() -> Response {
    static_response(
        "text/javascript; charset=utf-8",
        include_str!("../web/app.js"),
    )
}
async fn browser_ui_bundle() -> Response {
    static_response(
        "text/javascript; charset=utf-8",
        include_str!("../web/ui.js"),
    )
}
async fn browser_style() -> Response {
    static_response("text/css; charset=utf-8", include_str!("../web/style.css"))
}
async fn browser_manifest() -> Response {
    static_response(
        "application/manifest+json; charset=utf-8",
        include_str!("../web/manifest.webmanifest"),
    )
}
async fn browser_service_worker() -> Response {
    static_response(
        "text/javascript; charset=utf-8",
        include_str!("../web/service-worker.js"),
    )
}
fn static_bytes(content_type: &'static str, body: &'static [u8]) -> Response {
    let mut response = Response::new(Body::from(body));
    let headers = response.headers_mut();
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static(content_type));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(
        HeaderName::from_static("x-content-type-options"),
        HeaderValue::from_static("nosniff"),
    );
    response
}
async fn browser_terminal_font() -> Response {
    static_bytes(
        "font/woff2",
        include_bytes!("../web/fonts/terminal-icons.woff2"),
    )
}

async fn browser_agent_artwork(AxumPath(file): AxumPath<String>) -> Response {
    let Some(bytes) = agent_artwork::get(&file) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let mut response = static_bytes("image/svg+xml", bytes);
    response.headers_mut().insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static("default-src 'none'; sandbox"),
    );
    response
}

async fn browser_icon_192() -> Response {
    static_bytes("image/png", include_bytes!("../web/icons/icon-192.png"))
}
async fn browser_icon_512() -> Response {
    static_bytes("image/png", include_bytes!("../web/icons/icon-512.png"))
}
fn private_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => {
            ip.is_loopback()
                || ip.is_private()
                || ip.is_link_local()
                || (ip.octets()[0] == 100 && (64..=127).contains(&ip.octets()[1]))
        }
        IpAddr::V6(ip) => {
            if let Some(v4) = ip.to_ipv4_mapped() {
                return private_ip(IpAddr::V4(v4));
            }
            ip.is_loopback()
                || (ip.segments()[0] & 0xfe00 == 0xfc00)
                || (ip.segments()[0] & 0xffc0 == 0xfe80)
        }
    }
}
fn digest(bytes: &[u8]) -> [u8; 32] {
    let mut hash = Sha256::new();
    hash.update(b"ZedLink gateway credential v1\0");
    hash.update(bytes);
    hash.finalize().into()
}
fn new_vapid_private_key() -> String {
    loop {
        let bytes: [u8; 32] = rand::random();
        let encoded = URL_SAFE_NO_PAD.encode(bytes);
        if VapidSignatureBuilder::from_base64_no_sub(&encoded).is_ok() {
            return encoded;
        }
    }
}

fn valid_apns_token(token: &str) -> bool {
    (32..=512).contains(&token.len())
        && token.len().is_multiple_of(2)
        && token.bytes().all(|byte| byte.is_ascii_hexdigit())
}

impl ApnsProvider {
    fn from_environment() -> Result<Option<Self>> {
        let key_file = match std::env::var("ZEDLINK_APNS_KEY_FILE") {
            Ok(path) => PathBuf::from(path),
            Err(std::env::VarError::NotPresent) => return Ok(None),
            Err(_) => bail!("invalid APNs key path"),
        };
        let team_id = std::env::var("ZEDLINK_APNS_TEAM_ID").context("APNs team ID missing")?;
        let key_id = std::env::var("ZEDLINK_APNS_KEY_ID").context("APNs key ID missing")?;
        if ![&team_id, &key_id].iter().all(|id| {
            id.len() == 10
                && id
                    .bytes()
                    .all(|byte| byte.is_ascii_uppercase() || byte.is_ascii_digit())
        }) {
            bail!("invalid APNs team or key ID");
        }
        let metadata = fs::metadata(&key_file).context("APNs key file unavailable")?;
        if !is_private_file_metadata(&metadata) {
            bail!("APNs key file must be private");
        }
        let key_pem = fs::read_to_string(key_file).context("APNs key file unreadable")?;
        ES256KeyPair::from_pem(&key_pem).context("invalid APNs signing key")?;
        let client = HttpClient::builder()
            .timeout(PUSH_TIMEOUT)
            .redirect_policy(RedirectPolicy::None)
            .version_negotiation(VersionNegotiation::http2())
            .build()
            .context("APNs HTTP/2 client unavailable")?;
        Ok(Some(Self {
            team_id,
            key_id,
            key_pem,
            client,
        }))
    }

    fn provider_token(&self) -> Result<String> {
        let key = ES256KeyPair::from_pem(&self.key_pem)?;
        let mut claims =
            Claims::create(jwt_simple::prelude::Duration::from_mins(50)).with_issuer(&self.team_id);
        claims.expires_at = None;
        claims.invalid_before = None;
        Ok(key.with_key_id(&self.key_id).sign(claims)?)
    }

    async fn send(
        &self,
        registration: &ApnsDevice,
        body: &str,
        gateway_id: &str,
        target_id: Option<&str>,
        thread_id: Option<&str>,
    ) -> PushOutcome {
        if !valid_apns_token(&registration.token) {
            return PushOutcome::Failed;
        }
        let Ok(token) = self.provider_token() else {
            return PushOutcome::Failed;
        };
        let host = if registration.environment == "sandbox" {
            "api.sandbox.push.apple.com"
        } else {
            "api.push.apple.com"
        };
        let payload = json!({"aps": {"alert": {"title": "ZedLink", "body": body},
            "sound": "default", "category": "ZEDLINK_REVIEW"},
            "gateway": gateway_id, "target": target_id, "thread": thread_id,
            "type": if thread_id.is_some() { "push" } else { "push_test" }});
        let request =
            isahc::Request::post(format!("https://{host}/3/device/{}", registration.token))
                .header("authorization", format!("bearer {token}"))
                .header("apns-topic", "dev.zedlink.app")
                .header("apns-push-type", "alert")
                .header("apns-expiration", "0")
                .header("content-type", "application/json")
                .body(payload.to_string());
        let Ok(request) = request else {
            return PushOutcome::Failed;
        };
        match tokio::time::timeout(PUSH_TIMEOUT, self.client.send_async(request)).await {
            Ok(Ok(response)) if response.status().is_success() => PushOutcome::Sent,
            Ok(Ok(response)) if response.status().as_u16() == 410 => PushOutcome::Stale,
            _ => PushOutcome::Failed,
        }
    }
}

#[derive(Deserialize)]
struct FcmServiceAccountFile {
    project_id: String,
    client_email: String,
    private_key: String,
    #[serde(default)]
    token_uri: Option<String>,
}

#[derive(Serialize, Deserialize)]
struct FcmOAuthClaims {
    scope: String,
}

fn valid_fcm_token(token: &str) -> bool {
    (20..=4096).contains(&token.len())
        && token
            .bytes()
            .all(|b| b.is_ascii_graphic() && !b.is_ascii_whitespace())
}

fn fcm_event_code(body: &str) -> &'static str {
    match body {
        "A Zed Agent session needs your approval." => "approval",
        "A Zed Agent session needs your input." => "input",
        "A Zed Agent session completed." => "completed",
        "A Zed Agent session failed." => "failed",
        "A Zed Agent session was cancelled." => "cancelled",
        "A Zed Agent session reached its turn request limit." => "max_turn_requests",
        "A Zed Agent session reached its output limit." => "max_tokens",
        "A Zed Agent request was refused." => "refusal",
        "A Zed Agent session stopped with an error." => "error",
        "A Zed Agent session stopped. Open it to review the result."
        | "A Zed Agent session stopped. Open it to review the reason." => "stopped",
        "Native push is ready for this device." => "test",
        _ => "status",
    }
}

fn parse_fcm_relay_url(raw: &str) -> Result<Option<String>> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.eq_ignore_ascii_case("off")
        || trimmed.eq_ignore_ascii_case("none")
        || trimmed.eq_ignore_ascii_case("disabled")
    {
        return Ok(None);
    }
    let mut parsed = url::Url::parse(trimmed).context("invalid ZEDLINK_FCM_RELAY_URL")?;
    if parsed.scheme() != "https"
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || parsed.host_str().is_none()
        || parsed.query().is_some()
        || parsed.fragment().is_some()
    {
        bail!("ZEDLINK_FCM_RELAY_URL must be an HTTPS URL without credentials or query");
    }
    if parsed.path().is_empty() || parsed.path() == "/" {
        parsed.set_path("/v1/push");
    }
    Ok(Some(parsed.to_string()))
}

impl FcmProvider {
    fn mode_name(&self) -> &'static str {
        match self {
            Self::Direct(_) => "direct",
            Self::Relay(_) => "relay",
        }
    }

    fn build_relay(raw_url: &str) -> Result<Option<Self>> {
        let Some(url) = parse_fcm_relay_url(raw_url)? else {
            return Ok(None);
        };
        let shared_secret = match std::env::var("ZEDLINK_FCM_RELAY_KEY") {
            Ok(raw) if !raw.trim().is_empty() => Some(raw.trim().to_owned()),
            Ok(_) | Err(std::env::VarError::NotPresent) => None,
            Err(_) => bail!("invalid ZEDLINK_FCM_RELAY_KEY"),
        };
        let client = HttpClient::builder()
            .timeout(PUSH_TIMEOUT)
            .redirect_policy(RedirectPolicy::None)
            .build()
            .context("FCM relay HTTP client unavailable")?;
        Ok(Some(Self::Relay(FcmRelayProvider {
            url,
            shared_secret,
            client,
        })))
    }

    fn load_direct(path: &Path) -> Result<Self> {
        let metadata = fs::metadata(path).context("FCM service account file unavailable")?;
        if !is_private_file_metadata(&metadata) {
            bail!("FCM service account file must be mode 0600 or stricter");
        }
        let parsed: FcmServiceAccountFile =
            serde_json::from_slice(&fs::read(path).context("FCM service account file unreadable")?)
                .context("invalid FCM service account JSON")?;
        if parsed.project_id.trim().is_empty()
            || !parsed
                .project_id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
            || !parsed.client_email.contains('@')
        {
            bail!("invalid FCM service account project_id or client_email");
        }
        RS256KeyPair::from_pem(&parsed.private_key).context("invalid FCM service account key")?;
        let token_uri = parsed
            .token_uri
            .filter(|u| u.starts_with("https://"))
            .unwrap_or_else(|| "https://oauth2.googleapis.com/token".to_owned());
        let client = HttpClient::builder()
            .timeout(PUSH_TIMEOUT)
            .redirect_policy(RedirectPolicy::None)
            .build()
            .context("FCM HTTP client unavailable")?;
        Ok(Self::Direct(FcmDirectProvider {
            project_id: parsed.project_id,
            client_email: parsed.client_email,
            private_key_pem: parsed.private_key,
            token_uri,
            cached_token: Mutex::new(None),
            client,
        }))
    }

    fn from_environment_or_dir(directory: &Path) -> Result<Option<Self>> {
        match std::env::var("ZEDLINK_FCM_SERVICE_ACCOUNT") {
            Ok(raw) if !raw.trim().is_empty() => {
                return Ok(Some(Self::load_direct(Path::new(raw.trim()))?));
            }
            Ok(_) | Err(std::env::VarError::NotPresent) => {}
            Err(_) => bail!("invalid ZEDLINK_FCM_SERVICE_ACCOUNT path"),
        }
        match std::env::var("ZEDLINK_FCM_RELAY_URL") {
            Ok(raw) => return Self::build_relay(&raw),
            Err(std::env::VarError::NotPresent) => {}
            Err(_) => bail!("invalid ZEDLINK_FCM_RELAY_URL"),
        }
        let candidate = directory.join("fcm-service-account.json");
        if candidate.exists() {
            return Ok(Some(Self::load_direct(&candidate)?));
        }
        if let Some(default_url) = option_env!("ZEDLINK_DEFAULT_FCM_RELAY_URL").or(DEFAULT_FCM_RELAY_URL) {
            return Self::build_relay(default_url);
        }
        Ok(None)
    }

    async fn send(
        &self,
        registration: &FcmDevice,
        body: &str,
        gateway_id: &str,
        target_id: Option<&str>,
        thread_id: Option<&str>,
    ) -> PushOutcome {
        match self {
            Self::Direct(direct) => {
                direct
                    .send(registration, body, gateway_id, target_id, thread_id)
                    .await
            }
            Self::Relay(relay) => {
                relay
                    .send(registration, body, gateway_id, target_id, thread_id)
                    .await
            }
        }
    }
}

impl FcmRelayProvider {
    async fn send(
        &self,
        registration: &FcmDevice,
        body: &str,
        gateway_id: &str,
        target_id: Option<&str>,
        thread_id: Option<&str>,
    ) -> PushOutcome {
        if !valid_fcm_token(&registration.token) {
            return PushOutcome::Failed;
        }
        let mut payload = serde_json::Map::new();
        payload.insert("token".into(), json!(registration.token));
        payload.insert("event".into(), json!(fcm_event_code(body)));
        payload.insert("gateway_id".into(), json!(gateway_id));
        if let Some(target_id) = target_id {
            payload.insert("target_id".into(), json!(target_id));
        }
        if let Some(thread_id) = thread_id {
            payload.insert("thread_id".into(), json!(thread_id));
        }
        let Ok(encoded) = serde_json::to_vec(&Value::Object(payload)) else {
            return PushOutcome::Failed;
        };
        let mut builder = isahc::Request::post(&self.url)
            .header("content-type", "application/json");
        if let Some(secret) = &self.shared_secret {
            builder = builder.header("authorization", format!("Bearer {secret}"));
        }
        let Ok(request) = builder.body(encoded) else {
            return PushOutcome::Failed;
        };
        match tokio::time::timeout(PUSH_TIMEOUT, self.client.send_async(request)).await {
            Ok(Ok(mut response)) => {
                let status = response.status().as_u16();
                if (200..300).contains(&status) {
                    return PushOutcome::Sent;
                }
                if status == 410 {
                    return PushOutcome::Stale;
                }
                let text = response.text().await.unwrap_or_default();
                if text.contains("UNREGISTERED") {
                    return PushOutcome::Stale;
                }
                PushOutcome::Failed
            }
            _ => PushOutcome::Failed,
        }
    }
}

impl FcmDirectProvider {
    async fn access_token(&self) -> Result<String> {
        {
            let guard = self.cached_token.lock().await;
            if let Some((token, expires_at)) = guard.as_ref() {
                if Instant::now() < *expires_at {
                    return Ok(token.clone());
                }
            }
        }
        let key = RS256KeyPair::from_pem(&self.private_key_pem)?;
        let claims = Claims::with_custom_claims(
            FcmOAuthClaims {
                scope: "https://www.googleapis.com/auth/firebase.messaging".to_owned(),
            },
            jwt_simple::prelude::Duration::from_mins(55),
        )
        .with_issuer(&self.client_email)
        .with_subject(&self.client_email)
        .with_audience(&self.token_uri);
        let assertion = key.sign(claims)?;
        let form = format!(
            "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion={assertion}"
        );
        let request = isahc::Request::post(&self.token_uri)
            .header("content-type", "application/x-www-form-urlencoded")
            .body(form)?;
        let mut response = tokio::time::timeout(PUSH_TIMEOUT, self.client.send_async(request))
            .await
            .context("FCM OAuth2 token request timed out")??;
        if !response.status().is_success() {
            bail!("FCM OAuth2 token exchange failed: HTTP {}", response.status());
        }
        let body: Value = serde_json::from_str(&response.text().await?)?;
        let token = body["access_token"]
            .as_str()
            .context("FCM OAuth2 response missing access_token")?
            .to_owned();
        let ttl = body["expires_in"].as_u64().unwrap_or(3600).saturating_sub(300).max(60);
        *self.cached_token.lock().await = Some((token.clone(), Instant::now() + Duration::from_secs(ttl)));
        Ok(token)
    }

    async fn send(
        &self,
        registration: &FcmDevice,
        body: &str,
        gateway_id: &str,
        target_id: Option<&str>,
        thread_id: Option<&str>,
    ) -> PushOutcome {
        if !valid_fcm_token(&registration.token) {
            return PushOutcome::Failed;
        }
        let kind = if body == "A Zed Agent session needs your approval." {
            "approval"
        } else if body == "A Zed Agent session needs your input." {
            "input"
        } else {
            "status"
        };
        let mut data = serde_json::Map::new();
        data.insert("title".into(), json!("ZedLink"));
        data.insert("body".into(), json!(body));
        data.insert("kind".into(), json!(kind));
        data.insert("gateway_id".into(), json!(gateway_id));
        if let Some(target_id) = target_id {
            data.insert("target_id".into(), json!(target_id));
        }
        if let Some(thread_id) = thread_id {
            data.insert("thread_id".into(), json!(thread_id));
        }
        let payload = json!({
            "message": {
                "token": registration.token,
                "android": {
                    "priority": "high",
                    "ttl": "300s"
                },
                "data": Value::Object(data)
            }
        });
        let Ok(encoded) = serde_json::to_vec(&payload) else {
            return PushOutcome::Failed;
        };
        let url = format!(
            "https://fcm.googleapis.com/v1/projects/{}/messages:send",
            self.project_id
        );
        for attempt in 0..2 {
            let Ok(access_token) = self.access_token().await else {
                return PushOutcome::Failed;
            };
            let Ok(request) = isahc::Request::post(&url)
                .header("authorization", format!("Bearer {access_token}"))
                .header("content-type", "application/json")
                .body(encoded.clone())
            else {
                return PushOutcome::Failed;
            };
            match tokio::time::timeout(PUSH_TIMEOUT, self.client.send_async(request)).await {
                Ok(Ok(mut response)) => {
                    let status = response.status().as_u16();
                    if (200..300).contains(&status) {
                        return PushOutcome::Sent;
                    }
                    let text = response.text().await.unwrap_or_default();
                    if text.contains("UNREGISTERED") {
                        return PushOutcome::Stale;
                    }
                    if status == 401 && attempt == 0 {
                        *self.cached_token.lock().await = None;
                        continue;
                    }
                    return PushOutcome::Failed;
                }
                _ => return PushOutcome::Failed,
            }
        }
        PushOutcome::Failed
    }
}

fn valid_subscription(subscription: &SubscriptionInfo) -> bool {
    let public_key = URL_SAFE_NO_PAD.decode(subscription.keys.p256dh.as_bytes());
    let auth = URL_SAFE_NO_PAD.decode(subscription.keys.auth.as_bytes());
    let trusted_endpoint = url::Url::parse(&subscription.endpoint)
        .ok()
        .filter(|endpoint| {
            endpoint.scheme() == "https"
                && endpoint.username().is_empty()
                && endpoint.password().is_none()
                && endpoint.port_or_known_default() == Some(443)
        })
        .and_then(|endpoint| endpoint.host_str().map(str::to_owned))
        .is_some_and(|host| {
            host == "fcm.googleapis.com"
                || host == "push.apple.com"
                || host.ends_with(".push.apple.com")
                || host == "push.services.mozilla.com"
                || host.ends_with(".push.services.mozilla.com")
        });
    trusted_endpoint
        && subscription.endpoint.len() <= 2048
        && !subscription.keys.p256dh.is_empty()
        && subscription.keys.p256dh.len() <= 256
        && !subscription.keys.auth.is_empty()
        && subscription.keys.auth.len() <= 256
        && matches!(public_key.as_deref(), Ok([4, ..]) if public_key.as_ref().is_ok_and(|key| key.len() == 65))
        && auth.as_ref().is_ok_and(|secret| secret.len() == 16)
}
fn save(directory: &Path, state: &Persisted) -> Result<()> {
    let temporary = directory.join(format!("state-{}.tmp", Uuid::new_v4()));
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    options.mode(0o600);
    let mut file = options.open(&temporary)?;
    set_private_file_permissions(&temporary)?;
    file.write_all(&serde_json::to_vec(state)?)?;
    file.sync_all()?;
    drop(file);
    let destination = directory.join("state.json");
    #[cfg(windows)]
    if destination.exists() {
        let _ = fs::remove_file(&destination);
    }
    fs::rename(&temporary, &destination)?;
    #[cfg(unix)]
    fs::File::open(directory)?.sync_all()?;
    Ok(())
}
impl Gateway {
    fn load(
        directory: PathBuf,
        targets: Vec<ProbeTarget>,
        route_origins: Vec<String>,
        tls_identities: Vec<TlsIdentity>,
        lan_info: Option<LanInfo>,
    ) -> Result<Self> {
        if targets.is_empty() || targets.len() > 16 {
            bail!("configure between 1 and 16 Zed targets");
        }
        let mut target_ids = HashSet::new();
        for target in &targets {
            if target.id.is_empty()
                || target.id.len() > 64
                || !target
                    .id
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
                || target.label.trim().is_empty()
                || target.label.len() > 80
                || !target_ids.insert(target.id.clone())
                || !target.probe.is_absolute()
            {
                bail!("invalid or duplicate Zed target");
            }
            let probe_dir = target.probe.parent().context("probe parent missing")?;
            if !probe_dir.exists() {
                create_private_dir(probe_dir)?;
            }
            let probe_parent = fs::metadata(probe_dir)?;
            if !is_private_dir_metadata(&probe_parent) {
                bail!(
                    "native probes must be in private directories with private socket permissions"
                );
            }
            if target.probe.exists() {
                validate_probe_socket(&target.probe)?;
            }
        }
        if !directory.exists() {
            create_private_dir(&directory)?;
        }
        let metadata = fs::metadata(&directory)?;
        if !is_private_dir_metadata(&metadata) {
            bail!("state directory must be private");
        }
        let file = directory.join("state.json");
        let mut persisted: Persisted = if file.exists() {
            let metadata = fs::metadata(&file)?;
            if !is_private_file_metadata(&metadata) {
                bail!("state file must be private");
            }
            serde_json::from_slice(&fs::read(file)?)?
        } else {
            let initial = Persisted {
                gateway_id: Uuid::new_v4(),
                devices: vec![],
                vapid_private_key: new_vapid_private_key(),
                push_subscriptions: vec![],
                apns_devices: vec![],
                fcm_devices: vec![],
            };
            save(&directory, &initial)?;
            initial
        };
        if persisted.vapid_private_key.is_empty() {
            persisted.vapid_private_key = new_vapid_private_key();
            save(&directory, &persisted)?;
        }
        VapidSignatureBuilder::from_base64_no_sub(&persisted.vapid_private_key)
            .context("invalid saved Web Push key")?;
        let fcm = FcmProvider::from_environment_or_dir(&directory)?;
        if let Some(ref provider) = fcm {
            eprintln!("ZedLink FCM notifications enabled (mode: {})", provider.mode_name());
        }
        let (pairing_updates, _) = broadcast::channel(16);
        Ok(Self(Arc::new(Inner {
            directory,
            targets,
            route_origins,
            tls_identities,
            persisted: Mutex::new(persisted),
            pairing: Mutex::new(None),
            pairing_updates,
            probe_limit: Arc::new(Semaphore::new(16)),
            websocket_limit: Arc::new(Semaphore::new(MAX_WEBSOCKETS)),
            diagram_limit: Arc::new(Semaphore::new(2)),
            shutdown: Arc::new(Notify::new()),
            push_client: IsahcWebPushClient::new().context("Web Push client unavailable")?,
            apns: ApnsProvider::from_environment()?,
            fcm,
            lan_info,
        })))
    }
    async fn authorize(&self, headers: &HeaderMap) -> Option<Uuid> {
        let token = headers
            .get("authorization")?
            .to_str()
            .ok()?
            .strip_prefix("Bearer ")?;
        self.authorize_token(token).await
    }
    async fn authorize_token(&self, token: &str) -> Option<Uuid> {
        let bytes = hex::decode(token).ok()?;
        if bytes.len() != 32 {
            return None;
        }
        let hash = digest(&bytes);
        self.0
            .persisted
            .lock()
            .await
            .devices
            .iter()
            .find_map(|device| {
                let stored = hex::decode(&device.digest).ok()?;
                (stored.len() == 32 && bool::from(stored.ct_eq(&hash))).then_some(device.id)
            })
    }
    fn target(&self, target_id: Option<&str>) -> Result<&ProbeTarget> {
        match target_id {
            Some(id) => self
                .0
                .targets
                .iter()
                .find(|target| target.id == id)
                .context("unknown Zed target"),
            None => self.0.targets.first().context("no Zed target configured"),
        }
    }

    async fn probe(&self, target_id: Option<&str>, request: &Value) -> Result<Value> {
        let _permit = self
            .0
            .probe_limit
            .clone()
            .try_acquire_owned()
            .context("probe request limit reached")?;
        let encoded = serde_json::to_vec(request)?;
        if encoded.len() > MAX_RPC {
            bail!("oversized probe request");
        }
        let probe = self.target(target_id)?.probe.clone();
        validate_probe_socket(&probe)?;
        let mut stream = connect_local_endpoint(&probe).await?;
        stream.write_all(&encoded).await?;
        stream.write_all(b"\n").await?;
        let mut response = Vec::new();
        tokio::time::timeout(Duration::from_secs(6), async {
            BufReader::new(stream)
                .take(MAX_PROBE_RESPONSE + 1)
                .read_until(b'\n', &mut response)
                .await
        })
        .await??;
        if response.len() as u64 > MAX_PROBE_RESPONSE || !response.ends_with(b"\n") {
            bail!("invalid probe response");
        }
        let response: Value = serde_json::from_slice(&response)?;
        if response["version"] != 1
            || response["request_id"] != request["request_id"]
            || response.get("result").is_some() == response.get("error").is_some()
        {
            bail!("invalid probe response envelope");
        }
        Ok(response)
    }

    async fn instance_list(&self) -> Value {
        let mut targets = Vec::with_capacity(self.0.targets.len());
        for target in &self.0.targets {
            let request = json!({
                "version": 1,
                "request_id": Uuid::new_v4().to_string(),
                "method": "instance.info",
                "params": {},
            });
            let mut item = json!({
                "target_id": target.id,
                "label": target.label,
                "available": false,
            });
            if let Ok(response) = self.probe(Some(&target.id), &request).await
                && let Some(result) = response.get("result")
            {
                item["available"] = json!(true);
                for field in ["instance_id", "epoch", "capabilities", "project"] {
                    if let Some(value) = result.get(field) {
                        item[field] = value.clone();
                    }
                }
            }
            targets.push(item);
        }
        json!({
            "targets": targets,
            "default_target_id": self.0.targets.first().map(|target| target.id.as_str()),
        })
    }
    async fn admin_server(&self) -> Result<()> {
        let path = self.0.directory.join("admin.sock");
        if path.exists() {
            fs::remove_file(&path)?;
        }
        #[cfg(unix)]
        {
            let listener = UnixListener::bind(&path)?;
            set_private_file_permissions(&path)?;
            loop {
                let (stream, _) = listener.accept().await?;
                let state = self.clone();
                tokio::spawn(async move {
                    if let Err(error) = state.admin_command(stream, None).await {
                        eprintln!("admin command failed: {error:#}");
                    }
                });
            }
        }
        #[cfg(windows)]
        {
            let listener = TcpListener::bind(("127.0.0.1", 0)).await?;
            let port = listener.local_addr()?.port();
            let token_bytes: [u8; 32] = rand::random();
            let token = Arc::new(hex::encode(token_bytes));
            write_windows_descriptor(
                &path,
                &WindowsLoopbackDescriptor {
                    version: 1,
                    port,
                    token: (*token).clone(),
                },
            )?;
            loop {
                let (stream, _) = listener.accept().await?;
                let state = self.clone();
                let expected_token = token.clone();
                tokio::spawn(async move {
                    if let Err(error) = state.admin_command(stream, Some(expected_token)).await {
                        eprintln!("admin command failed: {error:#}");
                    }
                });
            }
        }
    }
    async fn admin_command(
        &self,
        stream: LocalStream,
        expected_token: Option<Arc<String>>,
    ) -> Result<()> {
        let mut reader = BufReader::new(stream);
        if let Some(expected) = expected_token {
            let mut token_line = Vec::new();
            (&mut reader)
                .take(129)
                .read_until(b'\n', &mut token_line)
                .await?;
            if !token_line.ends_with(b"\n") {
                bail!("unauthorized admin connection");
            }
            let provided = std::str::from_utf8(&token_line)
                .ok()
                .map(str::trim_end)
                .unwrap_or("");
            if provided.as_bytes().len() != expected.as_bytes().len()
                || !bool::from(provided.as_bytes().ct_eq(expected.as_bytes()))
            {
                bail!("unauthorized admin token");
            }
        }
        let mut request = Vec::new();
        (&mut reader)
            .take(1025)
            .read_until(b'\n', &mut request)
            .await?;
        if request.len() > 1024 || !request.ends_with(b"\n") {
            bail!("invalid admin request");
        }
        let request: Value = serde_json::from_slice(&request)?;
        let shutdown = request["method"].as_str() == Some("shutdown");
        let response = match request["method"].as_str() {
            Some("pair-code") => {
                let code: [u8; 32] = rand::random();
                let watch_token: [u8; 32] = rand::random();
                let id = Uuid::new_v4();
                let mut pairing = self.0.pairing.lock().await;
                if let Some(previous) = pairing.as_ref() {
                    drop(self.0.pairing_updates.send(PairingUpdate {
                        pairing_id: previous.id,
                        status: "replaced",
                        attempts_remaining: 0,
                    }));
                }
                *pairing = Some(Pairing {
                    id,
                    digest: digest(&code),
                    watch_digest: digest(&watch_token),
                    kind: PairingKind::Hex,
                    expires: Instant::now() + PAIR_TTL,
                    attempts: 0,
                });
                json!({"code":hex::encode(code),"pairing_id":id,
                    "watch_token":hex::encode(watch_token),"expires_seconds":PAIR_TTL.as_secs()})
            }
            Some("pair-short-code") => {
                let code = format!("{:010}", rand::random_range(0..10_000_000_000_u64));
                let watch_token: [u8; 32] = rand::random();
                let id = Uuid::new_v4();
                let mut pairing = self.0.pairing.lock().await;
                if let Some(previous) = pairing.as_ref() {
                    drop(self.0.pairing_updates.send(PairingUpdate {
                        pairing_id: previous.id,
                        status: "replaced",
                        attempts_remaining: 0,
                    }));
                }
                *pairing = Some(Pairing {
                    id,
                    digest: digest(code.as_bytes()),
                    watch_digest: digest(&watch_token),
                    kind: PairingKind::Decimal,
                    expires: Instant::now() + PAIR_TTL,
                    attempts: 0,
                });
                json!({"code":code,"pairing_id":id,
                    "watch_token":hex::encode(watch_token),"expires_seconds":PAIR_TTL.as_secs()})
            }
            Some("devices") => {
                let persisted = self.0.persisted.lock().await;
                json!({"gateway_id":persisted.gateway_id,
                    "devices":persisted.devices.iter().map(|device| json!({
                        "id":device.id,
                        "name":device.name,
                        "notifications":persisted.push_subscriptions.iter().any(|subscription| subscription.device_id == device.id)
                            || persisted.apns_devices.iter().any(|registration| registration.device_id == device.id)
                            || persisted.fcm_devices.iter().any(|registration| registration.device_id == device.id)
                    })).collect::<Vec<_>>()})
            }
            Some("shutdown") => json!({"stopping":true}),
            Some("reload-tls") => {
                let mut replacements = Vec::with_capacity(self.0.tls_identities.len());
                for identity in &self.0.tls_identities {
                    let replacement = RustlsConfig::from_pem_file(&identity.cert, &identity.key)
                        .await
                        .with_context(|| {
                            format!("reload TLS identity for listener {}", identity.id)
                        })?;
                    replacements.push(replacement);
                }
                let mut listeners = Vec::with_capacity(replacements.len());
                for (identity, replacement) in self.0.tls_identities.iter().zip(replacements) {
                    identity.config.reload_from_config(replacement.get_inner());
                    listeners.push(identity.id.clone());
                }
                json!({"reloaded":true,"listeners":listeners})
            }
            Some("revoke") => {
                let id =
                    Uuid::parse_str(request["device_id"].as_str().context("device ID missing")?)?;
                let mut persisted = self.0.persisted.lock().await;
                let mut next = persisted.clone();
                let before = next.devices.len();
                next.devices.retain(|device| device.id != id);
                next.push_subscriptions
                    .retain(|subscription| subscription.device_id != id);
                next.apns_devices
                    .retain(|registration| registration.device_id != id);
                next.fcm_devices
                    .retain(|registration| registration.device_id != id);
                if next.devices.len() != before {
                    save(&self.0.directory, &next)?;
                    *persisted = next;
                }
                json!({"revoked":persisted.devices.len()!=before})
            }
            _ => json!({"error":"INVALID_REQUEST"}),
        };
        let mut stream = reader.into_inner();
        stream
            .write_all(serde_json::to_string(&response)?.as_bytes())
            .await?;
        stream.write_all(b"\n").await?;
        if shutdown {
            self.0.shutdown.notify_one();
        }
        Ok(())
    }

    fn vapid_public_key(&self, persisted: &Persisted) -> Result<String> {
        let builder = VapidSignatureBuilder::from_base64_no_sub(&persisted.vapid_private_key)?;
        Ok(URL_SAFE_NO_PAD.encode(builder.get_public_key()))
    }

    async fn send_push(
        &self,
        record: &PushSubscription,
        body: &str,
        thread_id: Option<&str>,
        target_id: Option<&str>,
    ) -> PushOutcome {
        let private_key = self.0.persisted.lock().await.vapid_private_key.clone();
        let signature = match VapidSignatureBuilder::from_base64(&private_key, &record.subscription)
            .and_then(|builder| builder.build())
        {
            Ok(signature) => signature,
            Err(_) => return PushOutcome::Failed,
        };
        let is_urgent = matches!(
            body,
            "A Zed Agent session needs your approval." | "A Zed Agent session needs your input."
        );
        let kind = match body {
            "A Zed Agent session needs your approval." => "approval",
            "A Zed Agent session needs your input." => "input",
            _ => "status",
        };
        let payload = json!({
            "title": "ZedLink",
            "body": body,
            "tag": thread_id.map_or_else(|| "zedlink-test".to_owned(), |id| format!("zedlink-thread-{id}")),
            "thread_id": thread_id,
            "target_id": target_id,
            "kind": kind,
        });
        let encoded = match serde_json::to_vec(&payload) {
            Ok(encoded) => encoded,
            Err(_) => return PushOutcome::Failed,
        };
        let mut builder = WebPushMessageBuilder::new(&record.subscription);
        builder.set_payload(ContentEncoding::Aes128Gcm, &encoded);
        builder.set_ttl(300);
        builder.set_urgency(if is_urgent {
            Urgency::High
        } else {
            Urgency::Normal
        });
        builder.set_vapid_signature(signature);
        let message = match builder.build() {
            Ok(message) => message,
            Err(_) => return PushOutcome::Failed,
        };
        match tokio::time::timeout(PUSH_TIMEOUT, self.0.push_client.send(message)).await {
            Ok(Ok(())) => PushOutcome::Sent,
            Ok(Err(WebPushError::EndpointNotFound(_) | WebPushError::EndpointNotValid(_))) => {
                PushOutcome::Stale
            }
            _ => PushOutcome::Failed,
        }
    }

    async fn notify_all(&self, body: &'static str, target_id: &str, thread_id: &str) {
        let persisted = self.0.persisted.lock().await;
        let subscriptions = persisted.push_subscriptions.clone();
        let apns_devices = persisted.apns_devices.clone();
        let fcm_devices = persisted.fcm_devices.clone();
        let gateway_id = persisted.gateway_id.to_string();
        drop(persisted);
        let mut stale = HashSet::new();
        for record in subscriptions {
            if matches!(
                self.send_push(&record, body, Some(thread_id), Some(target_id))
                    .await,
                PushOutcome::Stale
            ) {
                stale.insert(record.subscription.endpoint);
            }
        }
        if !stale.is_empty() {
            let mut persisted = self.0.persisted.lock().await;
            let mut next = persisted.clone();
            next.push_subscriptions
                .retain(|record| !stale.contains(&record.subscription.endpoint));
            if save(&self.0.directory, &next).is_ok() {
                *persisted = next;
            }
        }
        if let Some(provider) = &self.0.apns {
            let mut expired = HashSet::new();
            for registration in apns_devices {
                if matches!(
                    provider
                        .send(
                            &registration,
                            body,
                            &gateway_id,
                            Some(target_id),
                            Some(thread_id)
                        )
                        .await,
                    PushOutcome::Stale
                ) {
                    expired.insert(registration.token);
                }
            }
            if !expired.is_empty() {
                let mut persisted = self.0.persisted.lock().await;
                let mut next = persisted.clone();
                next.apns_devices
                    .retain(|registration| !expired.contains(&registration.token));
                if save(&self.0.directory, &next).is_ok() {
                    *persisted = next;
                }
            }
        }
        if let Some(provider) = &self.0.fcm {
            let mut expired = HashSet::new();
            for registration in fcm_devices {
                if matches!(
                    provider
                        .send(
                            &registration,
                            body,
                            &gateway_id,
                            Some(target_id),
                            Some(thread_id)
                        )
                        .await,
                    PushOutcome::Stale
                ) {
                    expired.insert(registration.token);
                }
            }
            if !expired.is_empty() {
                let mut persisted = self.0.persisted.lock().await;
                let mut next = persisted.clone();
                next.fcm_devices
                    .retain(|registration| !expired.contains(&registration.token));
                if save(&self.0.directory, &next).is_ok() {
                    *persisted = next;
                }
            }
        }
    }

    async fn enrich_thread_counts(
        &self,
        target_id: Option<&str>,
        instance_id: &str,
        epoch: &str,
        threads: &mut [Value],
        mut want_approvals: bool,
        mut want_inputs: bool,
    ) {
        if instance_id.is_empty() || epoch.is_empty() {
            return;
        }
        for thread in threads.iter_mut().take(64) {
            if !want_approvals && !want_inputs {
                break;
            }
            let Some(thread_id) = thread["thread_id"].as_str().map(str::to_owned) else {
                continue;
            };
            let params = json!({
                "thread_id": thread_id,
                "instance_id": instance_id,
                "epoch": epoch,
            });
            let approvals_fut = async {
                if want_approvals {
                    let req = json!({
                        "version": 1,
                        "request_id": Uuid::new_v4().to_string(),
                        "method": "thread.approvals",
                        "params": params.clone(),
                    });
                    self.probe(target_id, &req).await.ok()
                } else {
                    None
                }
            };
            let inputs_fut = async {
                if want_inputs {
                    let req = json!({
                        "version": 1,
                        "request_id": Uuid::new_v4().to_string(),
                        "method": "thread.elicitations",
                        "params": params,
                    });
                    self.probe(target_id, &req).await.ok()
                } else {
                    None
                }
            };
            let (approvals_resp, inputs_resp) = tokio::join!(approvals_fut, inputs_fut);
            let (approvals_supported, inputs_supported) =
                apply_thread_count_responses(thread, approvals_resp.as_ref(), inputs_resp.as_ref());
            want_approvals &= approvals_supported;
            want_inputs &= inputs_supported;
        }
    }

    async fn notification_monitor(&self) {
        let mut prior = HashMap::<String, ThreadObservation>::new();
        let mut interval = tokio::time::interval(NOTIFICATION_POLL);
        loop {
            interval.tick().await;
            let persisted = self.0.persisted.lock().await;
            let no_subscribers = persisted.push_subscriptions.is_empty()
                && (self.0.apns.is_none() || persisted.apns_devices.is_empty())
                && (self.0.fcm.is_none() || persisted.fcm_devices.is_empty());
            drop(persisted);
            if no_subscribers {
                prior.clear();
                continue;
            }
            let mut current = prior.clone();
            for target in &self.0.targets {
                let request = json!({
                    "version": 1,
                    "request_id": Uuid::new_v4().to_string(),
                    "method": "thread.list",
                    "params": {},
                });
                let Ok(response) = self.probe(Some(&target.id), &request).await else {
                    continue;
                };
                let Some(threads) = response["result"]["threads"].as_array() else {
                    continue;
                };
                let (Some(instance), Some(epoch)) = (
                    response["result"]["instance_id"].as_str(),
                    response["result"]["epoch"].as_str(),
                ) else {
                    continue;
                };
                current.retain(|key, _| !key.starts_with(&format!("{}:", target.id)));
                for thread in threads {
                    let Some(thread_id) = thread["thread_id"].as_str() else {
                        continue;
                    };
                    let snapshot_request = json!({
                        "version": 1,
                        "request_id": Uuid::new_v4().to_string(),
                        "method": "thread.snapshot",
                        "params": {"thread_id": thread_id, "tail_entry_count": 1},
                    });
                    let key = format!("{}:{instance}:{epoch}:{thread_id}", target.id);
                    let (approvals, last_sequence, status, had_error) =
                        match self.probe(Some(&target.id), &snapshot_request).await {
                            Ok(snapshot) => {
                                let Some(result) = snapshot.get("result").filter(|result| {
                                    result["pending_approvals"].is_array()
                                        && result["instance_id"].as_str() == Some(instance)
                                        && result["epoch"].as_str() == Some(epoch)
                                }) else {
                                    if let Some(previous) = prior.get(&key) {
                                        current.insert(key, previous.clone());
                                    }
                                    continue;
                                };
                                (
                                    pending_approval_keys(result),
                                    result["last_sequence"].as_u64().unwrap_or(0),
                                    result["status"].as_str().unwrap_or("Unknown").to_owned(),
                                    result["had_error"].as_bool().unwrap_or(false),
                                )
                            }
                            Err(_) => {
                                if let Some(previous) = prior.get(&key) {
                                    current.insert(key, previous.clone());
                                }
                                continue;
                            }
                        };
                    let inputs = self.probe(Some(&target.id), &json!({
                            "version": 1,
                            "request_id": Uuid::new_v4().to_string(),
                            "method": "thread.elicitations",
                            "params": {"thread_id": thread_id, "instance_id": instance, "epoch": epoch},
                        })).await.ok()
                        .and_then(|response| response["result"]["elicitations"].as_array().map(|rows| rows.iter()
                                .take(128)
                                .filter(|row| row["status"] == "pending")
                                .filter_map(|row| row["elicitation_id"].as_str().map(str::to_owned))
                                .collect::<HashSet<_>>()))
                        .unwrap_or_else(|| prior.get(&key).map(|previous| previous.inputs.clone()).unwrap_or_default());
                    let observation = ThreadObservation {
                        status,
                        approvals,
                        inputs,
                        had_error,
                        last_sequence,
                    };
                    let stop_reason = if let Some(previous) = prior.get(&key) {
                        let events_request = json!({
                            "version": 1,
                            "request_id": Uuid::new_v4().to_string(),
                            "method": "thread.events",
                            "params": {"thread_id": thread_id, "after_sequence": previous.last_sequence},
                        });
                        self.probe(Some(&target.id), &events_request)
                            .await
                            .ok()
                            .filter(|events| {
                                events["result"]["instance_id"].as_str() == Some(instance)
                                    && events["result"]["epoch"].as_str() == Some(epoch)
                            })
                            .and_then(|events| {
                                latest_stop_reason(&events["result"]["events"], last_sequence)
                                    .map(str::to_owned)
                            })
                    } else {
                        None
                    };
                    let initial = ThreadObservation {
                        had_error: observation.had_error,
                        ..ThreadObservation::default()
                    };
                    if let Some(body) = thread_notification(
                        prior.get(&key).unwrap_or(&initial),
                        &observation,
                        stop_reason.as_deref(),
                    ) {
                        self.notify_all(body, &target.id, thread_id).await;
                    }
                    current.insert(key, observation);
                }
            }
            prior = current;
        }
    }
}

fn validate_probe_socket(probe: &Path) -> Result<()> {
    let metadata = fs::metadata(probe).context("native probe socket unavailable")?;
    let parent = fs::metadata(probe.parent().context("probe parent missing")?)?;
    #[cfg(unix)]
    if !metadata.file_type().is_socket()
        || metadata.permissions().mode() & 0o077 != 0
        || !parent.is_dir()
        || parent.permissions().mode() & 0o077 != 0
    {
        bail!("native probe must be in a private directory with private socket permissions");
    }
    #[cfg(windows)]
    {
        if !metadata.is_file() || !parent.is_dir() {
            bail!("native probe descriptor must be a file inside a directory");
        }
        let _ = read_windows_descriptor(probe)?;
    }
    Ok(())
}
async fn info(State(state): State<Gateway>) -> Json<Value> {
    let mut payload = json!({
        "version": 1,
        "gateway_id": state.0.persisted.lock().await.gateway_id,
        "route_origins": state.0.route_origins,
    });
    if let Some(lan) = &state.0.lan_info {
        payload["lan"] = json!(lan);
    }
    Json(payload)
}
async fn pair(State(state): State<Gateway>, Json(request): Json<PairRequest>) -> impl IntoResponse {
    if request.device_name.trim().is_empty() || request.device_name.len() > 64 {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    }
    let mut pairing = state.0.pairing.lock().await;
    let Some(active) = pairing.as_mut() else {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"error":"PAIRING_UNAVAILABLE"})),
        );
    };
    if Instant::now() >= active.expires || active.attempts >= 5 {
        drop(state.0.pairing_updates.send(PairingUpdate {
            pairing_id: active.id,
            status: "expired",
            attempts_remaining: 0,
        }));
        *pairing = None;
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"error":"PAIRING_EXPIRED"})),
        );
    }
    active.attempts += 1;
    let valid = match active.kind {
        PairingKind::Hex => {
            let decoded = hex::decode(&request.code).unwrap_or_default();
            decoded.len() == 32 && bool::from(active.digest.ct_eq(&digest(&decoded)))
        }
        PairingKind::Decimal => {
            request.code.len() == 10
                && request.code.bytes().all(|byte| byte.is_ascii_digit())
                && bool::from(active.digest.ct_eq(&digest(request.code.as_bytes())))
        }
    };
    if !valid {
        drop(state.0.pairing_updates.send(PairingUpdate {
            pairing_id: active.id,
            status: "attempt_failed",
            attempts_remaining: 5_u8.saturating_sub(active.attempts),
        }));
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"error":"PAIRING_INVALID"})),
        );
    }
    let mut persisted = state.0.persisted.lock().await;
    if persisted.devices.len() >= MAX_DEVICES {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({"error":"RATE_LIMITED"})),
        );
    }
    let token: [u8; 32] = rand::random();
    let id = Uuid::new_v4();
    let mut next = persisted.clone();
    next.devices.push(Device {
        id,
        name: request.device_name,
        digest: hex::encode(digest(&token)),
    });
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    drop(state.0.pairing_updates.send(PairingUpdate {
        pairing_id: active.id,
        status: "paired",
        attempts_remaining: 5_u8.saturating_sub(active.attempts),
    }));
    *pairing = None;
    (
        StatusCode::OK,
        Json(json!({"device_id":id,"token":hex::encode(token),"gateway_id":persisted.gateway_id})),
    )
}

async fn pairing_events(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Query(query): Query<PairingEventQuery>,
    upgrade: WebSocketUpgrade,
) -> Response {
    let Ok(pairing_id) = Uuid::parse_str(&query.pairing_id) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let watch_token = headers
        .get(header::SEC_WEBSOCKET_PROTOCOL)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| {
            value.split(',').map(str::trim).find_map(|protocol| {
                protocol
                    .strip_prefix("zedlink-pairing-token-")
                    .map(str::to_owned)
            })
        })
        .and_then(|token| hex::decode(token).ok());
    let Some(watch_token) = watch_token.filter(|token| token.len() == 32) else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    let watch_digest = digest(&watch_token);
    let receiver = state.0.pairing_updates.subscribe();
    let mut pairing = state.0.pairing.lock().await;
    let Some(active) = pairing.as_ref() else {
        return StatusCode::GONE.into_response();
    };
    if active.id != pairing_id || !bool::from(active.watch_digest.ct_eq(&watch_digest)) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    if Instant::now() >= active.expires {
        drop(state.0.pairing_updates.send(PairingUpdate {
            pairing_id,
            status: "expired",
            attempts_remaining: 0,
        }));
        *pairing = None;
        return StatusCode::GONE.into_response();
    }
    drop(pairing);
    let Ok(permit) = state.0.websocket_limit.clone().try_acquire_owned() else {
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    };
    upgrade
        .protocols(["zedlink-pairing-v1"])
        .on_upgrade(move |socket| pairing_event_stream(socket, state, pairing_id, receiver, permit))
        .into_response()
}

async fn send_pairing_event(socket: &mut WebSocket, event: Value) -> bool {
    tokio::time::timeout(
        Duration::from_secs(5),
        socket.send(Message::Text(event.to_string().into())),
    )
    .await
    .is_ok_and(|result| result.is_ok())
}

async fn pairing_event_stream(
    mut socket: WebSocket,
    state: Gateway,
    pairing_id: Uuid,
    mut receiver: broadcast::Receiver<PairingUpdate>,
    _permit: tokio::sync::OwnedSemaphorePermit,
) {
    let mut interval = tokio::time::interval(Duration::from_secs(1));
    loop {
        tokio::select! {
            update = receiver.recv() => {
                match update {
                    Ok(update) if update.pairing_id == pairing_id => {
                        let terminal = matches!(update.status, "paired" | "expired" | "replaced");
                        if !send_pairing_event(&mut socket, json!({
                            "pairing_id": update.pairing_id,
                            "status": update.status,
                            "attempts_remaining": update.attempts_remaining,
                        })).await || terminal {
                            break;
                        }
                    }
                    Ok(_) => {}
                    Err(broadcast::error::RecvError::Lagged(_)) => {}
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            _ = interval.tick() => {
                let (status, expires_seconds, attempts_remaining) = {
                    let mut pairing = state.0.pairing.lock().await;
                    match pairing.as_ref() {
                        Some(active) if active.id == pairing_id && Instant::now() < active.expires => (
                            "active",
                            active.expires.saturating_duration_since(Instant::now()).as_secs(),
                            5_u8.saturating_sub(active.attempts),
                        ),
                        Some(active) if active.id == pairing_id => {
                            *pairing = None;
                            ("expired", 0, 0)
                        }
                        _ => ("replaced", 0, 0),
                    }
                };
                if status == "expired" {
                    drop(state.0.pairing_updates.send(PairingUpdate {
                        pairing_id,
                        status,
                        attempts_remaining,
                    }));
                }
                if !send_pairing_event(&mut socket, json!({
                    "pairing_id": pairing_id,
                    "status": status,
                    "expires_seconds": expires_seconds,
                    "attempts_remaining": attempts_remaining,
                })).await || status != "active" {
                    break;
                }
            }
        }
    }
    if let Err(error) = socket.close().await {
        eprintln!("pairing event stream close failed: {error}");
    }
}

async fn notification_config(
    State(state): State<Gateway>,
    headers: HeaderMap,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let persisted = state.0.persisted.lock().await;
    let public_key = match state.vapid_public_key(&persisted) {
        Ok(public_key) => public_key,
        Err(_) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(json!({"error":"INTERNAL_ERROR"})),
            );
        }
    };
    let enabled = persisted
        .push_subscriptions
        .iter()
        .any(|subscription| subscription.device_id == device_id);
    (
        StatusCode::OK,
        Json(json!({
            "version": 1,
            "supported": true,
            "enabled": enabled,
            "application_server_key": public_key,
        })),
    )
}

async fn notification_subscribe(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Json(subscription): Json<SubscriptionInfo>,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    if !valid_subscription(&subscription) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_SUBSCRIPTION"})),
        );
    }
    let mut persisted = state.0.persisted.lock().await;
    let mut next = persisted.clone();
    next.push_subscriptions
        .retain(|record| record.subscription.endpoint != subscription.endpoint);
    next.push_subscriptions.push(PushSubscription {
        device_id,
        subscription,
    });
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    (StatusCode::OK, Json(json!({"enabled":true})))
}

async fn notification_unsubscribe(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Json(request): Json<UnsubscribeRequest>,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    if request.endpoint.is_empty() || request.endpoint.len() > 2048 {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    }
    let mut persisted = state.0.persisted.lock().await;
    let mut next = persisted.clone();
    next.push_subscriptions.retain(|record| {
        record.device_id != device_id || record.subscription.endpoint != request.endpoint
    });
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    (StatusCode::OK, Json(json!({"enabled":false})))
}

async fn notification_status(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Json(request): Json<UnsubscribeRequest>,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    if request.endpoint.is_empty() || request.endpoint.len() > 2048 {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    }
    let enabled = state
        .0
        .persisted
        .lock()
        .await
        .push_subscriptions
        .iter()
        .any(|record| {
            record.device_id == device_id && record.subscription.endpoint == request.endpoint
        });
    (StatusCode::OK, Json(json!({"enabled":enabled})))
}

async fn notification_test(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Json(request): Json<NotificationTestRequest>,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let subscription = state
        .0
        .persisted
        .lock()
        .await
        .push_subscriptions
        .iter()
        .find(|record| {
            record.device_id == device_id && record.subscription.endpoint == request.endpoint
        })
        .cloned();
    let Some(subscription) = subscription else {
        return (
            StatusCode::CONFLICT,
            Json(json!({"error":"NOTIFICATIONS_DISABLED"})),
        );
    };
    match state
        .send_push(
            &subscription,
            "Notifications are ready for this device.",
            None,
            None,
        )
        .await
    {
        PushOutcome::Sent => (StatusCode::OK, Json(json!({"delivered":true}))),
        PushOutcome::Stale => (
            StatusCode::GONE,
            Json(json!({"error":"SUBSCRIPTION_EXPIRED"})),
        ),
        PushOutcome::Failed => (
            StatusCode::BAD_GATEWAY,
            Json(json!({"error":"PUSH_DELIVERY_FAILED"})),
        ),
    }
}

async fn apns_status(State(state): State<Gateway>, headers: HeaderMap) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let enabled = state
        .0
        .persisted
        .lock()
        .await
        .apns_devices
        .iter()
        .any(|record| record.device_id == device_id);
    (
        StatusCode::OK,
        Json(json!({"supported":state.0.apns.is_some(), "enabled":enabled})),
    )
}

async fn apns_register(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Json(request): Json<ApnsRegistrationRequest>,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    if state.0.apns.is_none() {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error":"APNS_NOT_CONFIGURED"})),
        );
    }
    if !valid_apns_token(&request.token)
        || !matches!(request.environment.as_str(), "sandbox" | "production")
    {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    }
    let token = request.token.to_ascii_lowercase();
    let mut persisted = state.0.persisted.lock().await;
    let mut next = persisted.clone();
    next.apns_devices
        .retain(|record| record.device_id != device_id && record.token != token);
    next.apns_devices.push(ApnsDevice {
        device_id,
        token,
        environment: request.environment,
    });
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    (StatusCode::OK, Json(json!({"enabled":true})))
}

async fn apns_unregister(State(state): State<Gateway>, headers: HeaderMap) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let mut persisted = state.0.persisted.lock().await;
    let mut next = persisted.clone();
    next.apns_devices
        .retain(|record| record.device_id != device_id);
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    (StatusCode::OK, Json(json!({"enabled":false})))
}

async fn apns_test(State(state): State<Gateway>, headers: HeaderMap) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let Some(provider) = &state.0.apns else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error":"APNS_NOT_CONFIGURED"})),
        );
    };
    let registration = state
        .0
        .persisted
        .lock()
        .await
        .apns_devices
        .iter()
        .find(|record| record.device_id == device_id)
        .cloned();
    let Some(registration) = registration else {
        return (
            StatusCode::CONFLICT,
            Json(json!({"error":"NOTIFICATIONS_DISABLED"})),
        );
    };
    let gateway_id = state.0.persisted.lock().await.gateway_id.to_string();
    match provider
        .send(
            &registration,
            "Native push is ready for this device.",
            &gateway_id,
            None,
            None,
        )
        .await
    {
        PushOutcome::Sent => (StatusCode::OK, Json(json!({"delivered":true}))),
        PushOutcome::Stale => {
            let mut persisted = state.0.persisted.lock().await;
            let mut next = persisted.clone();
            next.apns_devices
                .retain(|record| record.token != registration.token);
            if save(&state.0.directory, &next).is_ok() {
                *persisted = next;
            }
            (
                StatusCode::GONE,
                Json(json!({"error":"SUBSCRIPTION_EXPIRED"})),
            )
        }
        PushOutcome::Failed => (
            StatusCode::BAD_GATEWAY,
            Json(json!({"error":"PUSH_FAILED"})),
        ),
    }
}

async fn fcm_status(State(state): State<Gateway>, headers: HeaderMap) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let enabled = state
        .0
        .persisted
        .lock()
        .await
        .fcm_devices
        .iter()
        .any(|record| record.device_id == device_id);
    let fcm_mode = state
        .0
        .fcm
        .as_ref()
        .map(FcmProvider::mode_name)
        .unwrap_or("none");
    (
        StatusCode::OK,
        Json(json!({"supported": state.0.fcm.is_some(), "enabled": enabled, "mode": fcm_mode})),
    )
}

async fn fcm_register(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Json(request): Json<FcmRegistrationRequest>,
) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    if state.0.fcm.is_none() {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error":"FCM_NOT_CONFIGURED"})),
        );
    }
    if !valid_fcm_token(&request.token) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    }
    let mut persisted = state.0.persisted.lock().await;
    let mut next = persisted.clone();
    next.fcm_devices
        .retain(|record| record.device_id != device_id && record.token != request.token);
    next.fcm_devices.push(FcmDevice {
        device_id,
        token: request.token,
    });
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    (StatusCode::OK, Json(json!({"enabled":true})))
}

async fn fcm_unregister(State(state): State<Gateway>, headers: HeaderMap) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let mut persisted = state.0.persisted.lock().await;
    let mut next = persisted.clone();
    next.fcm_devices
        .retain(|record| record.device_id != device_id);
    if save(&state.0.directory, &next).is_err() {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error":"INTERNAL_ERROR"})),
        );
    }
    *persisted = next;
    (StatusCode::OK, Json(json!({"enabled":false})))
}

async fn fcm_test(State(state): State<Gateway>, headers: HeaderMap) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    let Some(provider) = &state.0.fcm else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error":"FCM_NOT_CONFIGURED"})),
        );
    };
    let registration = state
        .0
        .persisted
        .lock()
        .await
        .fcm_devices
        .iter()
        .find(|record| record.device_id == device_id)
        .cloned();
    let Some(registration) = registration else {
        return (
            StatusCode::CONFLICT,
            Json(json!({"error":"NOTIFICATIONS_DISABLED"})),
        );
    };
    let gateway_id = state.0.persisted.lock().await.gateway_id.to_string();
    match provider
        .send(
            &registration,
            "Native push is ready for this device.",
            &gateway_id,
            None,
            None,
        )
        .await
    {
        PushOutcome::Sent => (StatusCode::OK, Json(json!({"delivered":true}))),
        PushOutcome::Stale => {
            let mut persisted = state.0.persisted.lock().await;
            let mut next = persisted.clone();
            next.fcm_devices
                .retain(|record| record.token != registration.token);
            if save(&state.0.directory, &next).is_ok() {
                *persisted = next;
            }
            (
                StatusCode::GONE,
                Json(json!({"error":"SUBSCRIPTION_EXPIRED"})),
            )
        }
        PushOutcome::Failed => (
            StatusCode::BAD_GATEWAY,
            Json(json!({"error":"PUSH_FAILED"})),
        ),
    }
}

fn accepts_gzip(headers: &HeaderMap) -> bool {
    let mut has_positive = false;
    let mut has_zero = false;
    for entry in headers
        .get_all(header::ACCEPT_ENCODING)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|raw| raw.split(','))
    {
        let mut parts = entry.trim().split(';');
        let encoding = parts.next().unwrap_or("").trim();
        if !encoding.eq_ignore_ascii_case("gzip") {
            continue;
        }
        let mut q = 1.0_f32;
        let mut valid = true;
        for param in parts {
            let trimmed = param.trim();
            if trimmed.is_empty() {
                continue;
            }
            let Some((key, val)) = trimmed.split_once('=') else {
                valid = false;
                break;
            };
            if key.trim().eq_ignore_ascii_case("q") {
                match val.trim().parse::<f32>() {
                    Ok(parsed) if parsed.is_finite() && (0.0..=1.0).contains(&parsed) => {
                        q = parsed;
                    }
                    _ => {
                        valid = false;
                        break;
                    }
                }
            }
        }
        if !valid {
            continue;
        }
        if q == 0.0 {
            has_zero = true;
        } else {
            has_positive = true;
        }
    }
    has_positive && !has_zero
}

fn compress_gzip_if_smaller(raw: &[u8]) -> Option<Vec<u8>> {
    if raw.len() < 1024 {
        return None;
    }
    let mut encoder = flate2::write::GzEncoder::new(
        Vec::with_capacity(raw.len() / 2),
        flate2::Compression::fast(),
    );
    encoder.write_all(raw).ok()?;
    let compressed = encoder.finish().ok()?;
    (compressed.len() < raw.len()).then_some(compressed)
}

async fn rpc_no_store_and_gzip(request: AxumRequest, next: Next) -> Response {
    let wants_gzip = accepts_gzip(request.headers());
    let mut response = next.run(request).await;
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("no-store"),
    );
    response.headers_mut().append(
        header::VARY,
        HeaderValue::from_static("Accept-Encoding"),
    );
    if !wants_gzip || response.headers().contains_key(header::CONTENT_ENCODING) {
        return response;
    }
    let (mut parts, body) = response.into_parts();
    let Ok(bytes) = axum::body::to_bytes(body, MAX_PROBE_RESPONSE as usize + 65_536).await else {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            [
                (header::CACHE_CONTROL, "no-store"),
                (header::VARY, "Accept-Encoding"),
            ],
            Json(json!({"error":"INTERNAL_ERROR"})),
        )
            .into_response();
    };
    let compressed = if bytes.len() >= 64 * 1024 {
        let input = bytes.clone();
        tokio::task::spawn_blocking(move || compress_gzip_if_smaller(&input))
            .await
            .ok()
            .flatten()
    } else {
        compress_gzip_if_smaller(&bytes)
    };
    if let Some(compressed) = compressed {
        parts.headers.remove(header::CONTENT_LENGTH);
        parts.headers.insert(
            header::CONTENT_ENCODING,
            HeaderValue::from_static("gzip"),
        );
        Response::from_parts(parts, Body::from(compressed))
    } else {
        Response::from_parts(parts, Body::from(bytes))
    }
}

fn apply_thread_count_responses(
    thread: &mut Value,
    approvals_resp: Option<&Value>,
    elicitations_resp: Option<&Value>,
) -> (bool, bool) {
    let mut approvals_supported = true;
    let mut inputs_supported = true;
    if let Some(resp) = approvals_resp {
        if resp["error"]["code"] == "UNSUPPORTED_CAPABILITY" {
            approvals_supported = false;
        } else if let Some(rows) = resp["result"]["approvals"].as_array()
            && let Some(obj) = thread.as_object_mut()
        {
            obj.insert("approval_count".to_owned(), json!(rows.len()));
        }
    }
    if let Some(resp) = elicitations_resp {
        if resp["error"]["code"] == "UNSUPPORTED_CAPABILITY" {
            inputs_supported = false;
        } else if let Some(rows) = resp["result"]["elicitations"].as_array()
            && let Some(obj) = thread.as_object_mut()
        {
            let count = rows.iter().filter(|row| row["status"] == "pending").count();
            obj.insert("input_count".to_owned(), json!(count));
        }
    }
    (approvals_supported, inputs_supported)
}

fn is_benign_ws_close_error(error: &axum::Error) -> bool {
    let lower = error.to_string().to_ascii_lowercase();
    lower.contains("broken pipe")
        || lower.contains("connection reset")
        || lower.contains("alreadyclosed")
        || lower.contains("connectionclosed")
        || lower.contains("not connected")
}

fn should_emit_event_frame(
    sent_initial: bool,
    has_error: bool,
    has_events: bool,
    sequence_changed: bool,
    identity_changed: bool,
    elapsed_since_send: Duration,
    keepalive: Duration,
) -> bool {
    !sent_initial
        || has_error
        || has_events
        || sequence_changed
        || identity_changed
        || elapsed_since_send >= keepalive
}

async fn rpc(State(state): State<Gateway>, headers: HeaderMap, body: Bytes) -> impl IntoResponse {
    let Some(device_id) = state.authorize(&headers).await else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({"error":"UNAUTHENTICATED"})),
        );
    };
    if body.len() > MAX_RPC {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(json!({"error":"PAYLOAD_TOO_LARGE"})),
        );
    }
    let mut request: Value = match serde_json::from_slice(&body) {
        Ok(request) => request,
        Err(_) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"error":"INVALID_REQUEST"})),
            );
        }
    };
    let Some(method) = request["method"].as_str().map(str::to_owned) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    };
    if !matches!(
        method.as_str(),
        "instance.list"
            | "session.resume"
            | "diagram.render"
            | "instance.info"
            | "thread.list"
            | "thread.history_list"
            | "thread.open_history"
            | "thread.create"
            | "thread.create.options"
            | "thread.rename"
            | "thread.unexpose"
            | "thread.snapshot"
            | "thread.history"
            | "thread.image"
            | "thread.events"
            | "thread.commands"
            | "thread.settings"
            | "thread.settings.update"
            | "thread.draft"
            | "thread.draft.set"
            | "thread.elicitations"
            | "elicitation.respond"
            | "thread.queue"
            | "thread.queue.clear"
            | "thread.queue.remove"
            | "thread.edit_review"
            | "thread.edit_review.respond"
            | "terminal.list"
            | "terminal.snapshot"
            | "clipboard.read"
            | "clipboard.write"
            | "terminal.input"
            | "terminal.create"
            | "terminal.resize"
            | "task.list"
            | "task.stop"
            | "task.catalog"
            | "task.run"
            | "debugger.catalog"
            | "debugger.launch"
            | "debugger.snapshot"
            | "debugger.control"
            | "thread.approvals"
            | "approval.respond"
            | "project.files"
            | "project.directory"
            | "project.file"
            | "project.image"
            | "project.search"
            | "changes.snapshot"
            | "changes.diff"
            | "changes.stage"
            | "changes.unstage"
            | "thread.send"
            | "thread.cancel"
            | "subagent.cancel"
            | "thread.rewind_image"
            | "thread.rewind"
            | "request.status"
    ) {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({"error":"UNSUPPORTED_CAPABILITY"})),
        );
    }
    let Some(original_request_id) = request["request_id"]
        .as_str()
        .filter(|id| !id.is_empty() && id.len() <= 80)
        .map(str::to_owned)
    else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    };
    let target_id = request
        .get("target_id")
        .and_then(Value::as_str)
        .map(str::to_owned);
    if target_id
        .as_ref()
        .is_some_and(|id| id.is_empty() || id.len() > 64)
    {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"error":"INVALID_REQUEST"})),
        );
    }
    if let Some(object) = request.as_object_mut() {
        object.remove("target_id");
    }
    if method == "diagram.render" {
        if state.target(target_id.as_deref()).is_err() {
            return (
                StatusCode::NOT_FOUND,
                Json(json!({"error":"UNKNOWN_TARGET"})),
            );
        }
        let source = request["params"]["source"].as_str().unwrap_or("");
        if source.is_empty() || source.len() > MAX_DIAGRAM_SOURCE {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"error":"INVALID_DIAGRAM"})),
            );
        }
        let Ok(permit) = state.0.diagram_limit.clone().try_acquire_owned() else {
            return (
                StatusCode::TOO_MANY_REQUESTS,
                Json(json!({"error":"RENDER_BUSY"})),
            );
        };
        let source = source.to_owned();
        // Rendering can be expensive. Keep it off the async gateway workers and
        // bound the raster size and response before returning anything to a client.
        let rendered = tokio::task::spawn_blocking(move || {
            let _permit = permit;
            render_mermaid_png(&source)
        })
        .await;
        let Ok(Some(png)) = rendered else {
            return (
                StatusCode::UNPROCESSABLE_ENTITY,
                Json(json!({"error":"INVALID_DIAGRAM"})),
            );
        };
        if png.len() > MAX_DIAGRAM_PNG {
            return (
                StatusCode::PAYLOAD_TOO_LARGE,
                Json(json!({"error":"DIAGRAM_TOO_LARGE"})),
            );
        }
        return (
            StatusCode::OK,
            Json(json!({
                "version": 1, "request_id": original_request_id,
                "result": {"mime_type":"image/png", "png_base64": STANDARD.encode(png)}
            })),
        );
    }
    if method == "instance.list" {
        let result = state.instance_list().await;
        return (
            StatusCode::OK,
            Json(json!({"version":1,"request_id":original_request_id,"result":result})),
        );
    }
    if method == "session.resume" {
        let Some(target_id) = target_id.as_deref() else {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"error":"INVALID_REQUEST"})),
            );
        };
        let Ok(target) = state.target(Some(target_id)) else {
            return (
                StatusCode::NOT_FOUND,
                Json(json!({"error":"UNKNOWN_TARGET"})),
            );
        };
        let params = &request["params"];
        let thread_id = params["thread_id"].as_str();
        let pending_id = params["pending_request_id"].as_str();
        if thread_id.is_some_and(|id| id.is_empty() || id.len() > 128)
            || pending_id.is_some_and(|id| id.is_empty() || id.len() > 80)
            || params
                .get("thread_id")
                .is_some_and(|value| !value.is_null() && !value.is_string())
            || params
                .get("pending_request_id")
                .is_some_and(|value| !value.is_null() && !value.is_string())
        {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"error":"INVALID_REQUEST"})),
            );
        }
        let native_request = |method: &str, params: Value| {
            json!({
                "version": 1, "request_id": Uuid::new_v4().to_string(), "method": method, "params": params,
            })
        };
        let info_response = state
            .probe(Some(target_id), &native_request("instance.info", json!({})))
            .await;
        let Ok(info_response) = info_response else {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({"error":"INSTANCE_UNAVAILABLE"})),
            );
        };
        let Some(info) = info_response.get("result") else {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({"error":"INSTANCE_UNAVAILABLE"})),
            );
        };
        let list_response = state
            .probe(Some(target_id), &native_request("thread.list", json!({})))
            .await;
        let Ok(list_response) = list_response else {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({"error":"INSTANCE_UNAVAILABLE"})),
            );
        };
        let Some(list) = list_response.get("result") else {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({"error":"INSTANCE_UNAVAILABLE"})),
            );
        };
        if !info["instance_id"].is_string()
            || !info["epoch"].is_string()
            || !list["threads"].is_array()
            || info["instance_id"] != list["instance_id"]
            || info["epoch"] != list["epoch"]
        {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({"error":"INSTANCE_UNAVAILABLE"})),
            );
        }
        let mut snapshot = Value::Null;
        if let Some(thread_id) = thread_id
            && list["threads"].as_array().is_some_and(|threads| {
                threads
                    .iter()
                    .any(|thread| thread["thread_id"] == thread_id)
            })
        {
            let tail_count = if params["instance_id"] == info["instance_id"]
                && params["epoch"] == info["epoch"]
            {
                16
            } else {
                64
            };
            let response = state
                .probe(
                    Some(target_id),
                    &native_request(
                        "thread.snapshot",
                        json!({
                            "thread_id": thread_id, "tail_entry_count": tail_count,
                        }),
                    ),
                )
                .await;
            if let Ok(response) = response
                && let Some(result) = response.get("result")
                && result["instance_id"] == info["instance_id"]
                && result["epoch"] == info["epoch"]
                && result["thread_id"] == thread_id
            {
                snapshot = result.clone();
            }
        }
        let mut pending_status = Value::Null;
        if let Some(pending_id) = pending_id {
            let response = state
                .probe(
                    Some(target_id),
                    &native_request(
                        "request.status",
                        json!({
                            "instance_id": info["instance_id"], "epoch": info["epoch"],
                            "original_request_id": format!("{device_id}:{pending_id}"),
                        }),
                    ),
                )
                .await;
            if let Ok(response) = response
                && let Some(result) = response.get("result")
            {
                pending_status = result.clone();
            }
        }
        let mut threads = list["threads"].clone();
        if thread_id.is_none() || params["include_counts"].as_bool() == Some(true) {
            let want_approvals = info["capabilities"]
                .as_array()
                .is_some_and(|caps| caps.iter().any(|cap| cap == "thread.approvals"));
            let want_inputs = info["capabilities"]
                .as_array()
                .is_some_and(|caps| caps.iter().any(|cap| cap == "thread.elicitations"));
            if let Some(rows) = threads.as_array_mut() {
                state
                    .enrich_thread_counts(
                        Some(target_id),
                        info["instance_id"].as_str().unwrap_or(""),
                        info["epoch"].as_str().unwrap_or(""),
                        rows,
                        want_approvals,
                        want_inputs,
                    )
                    .await;
            }
        }
        let mut result = json!({
            "instance_id": info["instance_id"], "epoch": info["epoch"], "capabilities": info["capabilities"],
            "target": {"target_id": target_id, "label": target.label, "available": true},
            "threads": threads, "snapshot": snapshot, "pending_status": pending_status,
        });
        // Leave room for the RPC envelope inside the client's 4 MiB response cap.
        let max_result_size = MAX_PROBE_RESPONSE as usize - 512;
        if serde_json::to_vec(&result).is_ok_and(|body| body.len() > max_result_size) {
            result["snapshot"] = Value::Null;
        }
        if serde_json::to_vec(&result).is_ok_and(|body| body.len() > max_result_size) {
            return (
                StatusCode::PAYLOAD_TOO_LARGE,
                Json(json!({"error":"RESPONSE_TOO_LARGE"})),
            );
        }
        return (
            StatusCode::OK,
            Json(json!({"version":1,"request_id":original_request_id,"result":result})),
        );
    }
    if matches!(
        method.as_str(),
        "thread.send"
            | "thread.create"
            | "thread.open_history"
            | "thread.rewind"
            | "thread.rewind_image"
            | "thread.edit_review.respond"
            | "clipboard.write"
            | "terminal.input"
            | "terminal.create"
            | "terminal.resize"
            | "task.stop"
            | "task.run"
            | "debugger.launch"
            | "debugger.control"
            | "changes.stage"
            | "changes.unstage"
    ) {
        request["request_id"] = json!(format!("{device_id}:{original_request_id}"));
    } else if matches!(method.as_str(), "request.status" | "thread.queue.remove") {
        let Some(original_send_id) = request["params"]["original_request_id"]
            .as_str()
            .filter(|id| !id.is_empty() && id.len() <= 80)
            .map(str::to_owned)
        else {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"error":"INVALID_REQUEST"})),
            );
        };
        request["params"]["original_request_id"] = json!(format!("{device_id}:{original_send_id}"));
    }
    let include_counts =
        method == "thread.list" && request["params"]["include_counts"].as_bool() == Some(true);
    if method == "thread.list"
        && let Some(params) = request.get_mut("params").and_then(Value::as_object_mut)
    {
        params.remove("include_counts");
    }
    match state.probe(target_id.as_deref(), &request).await {
        Ok(mut response) => {
            if include_counts {
                let instance_id = response["result"]["instance_id"]
                    .as_str()
                    .unwrap_or("")
                    .to_owned();
                let epoch = response["result"]["epoch"]
                    .as_str()
                    .unwrap_or("")
                    .to_owned();
                if !instance_id.is_empty()
                    && !epoch.is_empty()
                    && let Some(rows) = response["result"]["threads"].as_array_mut()
                {
                    state
                        .enrich_thread_counts(
                            target_id.as_deref(),
                            &instance_id,
                            &epoch,
                            rows,
                            true,
                            true,
                        )
                        .await;
                }
            }
            response["request_id"] = json!(original_request_id);
            (StatusCode::OK, Json(response))
        }
        Err(_) => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error":"INSTANCE_UNAVAILABLE"})),
        ),
    }
}

fn render_mermaid_png(source: &str) -> Option<Vec<u8>> {
    use merman::svg::{HeadlessRenderer, SvgPipeline};
    use resvg::{tiny_skia, usvg};
    if source.is_empty() || source.len() > MAX_DIAGRAM_SOURCE {
        return None;
    }
    let svg = HeadlessRenderer::new()
        .with_strict_parsing()
        .with_vendored_text_measurer()
        .render_svg_with_pipeline_sync(source, &SvgPipeline::resvg_safe())
        .ok()
        .flatten()?;
    if svg.len() > 4 * 1024 * 1024 {
        return None;
    }
    let mut fonts = usvg::fontdb::Database::new();
    fonts.load_system_fonts();
    let options = usvg::Options {
        fontdb: Arc::new(fonts),
        // Mermaid text is client supplied. Never let SVG hrefs read host files.
        image_href_resolver: usvg::ImageHrefResolver {
            resolve_data: usvg::ImageHrefResolver::default_data_resolver(),
            resolve_string: Box::new(|_, _| None),
        },
        ..Default::default()
    };
    let tree = usvg::Tree::from_str(&svg, &options).ok()?;
    let size = tree.size();
    let scale = (1200.0 / size.width()).min(800.0 / size.height()).min(2.0);
    if !scale.is_finite() || scale <= 0.0 {
        return None;
    }
    let width = (size.width() * scale).ceil().max(1.0) as u32;
    let height = (size.height() * scale).ceil().max(1.0) as u32;
    let mut pixmap = tiny_skia::Pixmap::new(width, height)?;
    pixmap.fill(tiny_skia::Color::WHITE);
    resvg::render(
        &tree,
        tiny_skia::Transform::from_scale(scale, scale),
        &mut pixmap.as_mut(),
    );
    pixmap.encode_png().ok()
}
async fn events(
    State(state): State<Gateway>,
    headers: HeaderMap,
    Query(query): Query<EventQuery>,
    upgrade: WebSocketUpgrade,
) -> impl IntoResponse {
    let websocket_token = headers
        .get(header::SEC_WEBSOCKET_PROTOCOL)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| {
            value
                .split(',')
                .map(str::trim)
                .find_map(|protocol| protocol.strip_prefix("zedlink-token-").map(str::to_owned))
        });
    let device_id = if let Some(device_id) = state.authorize(&headers).await {
        Some(device_id)
    } else if let Some(token) = websocket_token.as_deref() {
        state.authorize_token(token).await
    } else {
        None
    };
    let Some(device_id) = device_id else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    if query.thread_id.is_empty() || query.thread_id.len() > 128 {
        return StatusCode::BAD_REQUEST.into_response();
    }
    if state.target(query.target_id.as_deref()).is_err() {
        return StatusCode::NOT_FOUND.into_response();
    }
    let Ok(permit) = state.0.websocket_limit.clone().try_acquire_owned() else {
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    };
    upgrade
        .protocols(["zedlink-v1"])
        .on_upgrade(move |socket| event_stream(socket, state, device_id, query, permit))
        .into_response()
}
async fn event_stream(
    mut socket: WebSocket,
    state: Gateway,
    device_id: Uuid,
    query: EventQuery,
    _permit: tokio::sync::OwnedSemaphorePermit,
) {
    let mut sequence = query.after_sequence.unwrap_or(0);
    let mut sent_initial = false;
    let mut last_sent_at = Instant::now();
    let mut last_identity: Option<(String, String)> = None;
    let mut interval = tokio::time::interval(EVENT_POLL);
    let mut peer_closed = false;
    'stream: loop {
        tokio::select! {
            biased;
            incoming = socket.recv() => match incoming {
                Some(Ok(Message::Ping(payload))) => {
                    if !tokio::time::timeout(Duration::from_secs(5), socket.send(Message::Pong(payload)))
                        .await
                        .is_ok_and(|result| result.is_ok())
                    {
                        peer_closed = true;
                        break;
                    }
                    continue;
                }
                Some(Ok(Message::Close(_))) | Some(Err(_)) | None => {
                    peer_closed = true;
                    break;
                }
                Some(Ok(_)) => continue,
            },
            _ = interval.tick() => {}
        }
        if !state
            .0
            .persisted
            .lock()
            .await
            .devices
            .iter()
            .any(|device| device.id == device_id)
        {
            break;
        }
        let request = json!({"version":1,"request_id":Uuid::new_v4().to_string(),
            "method":"thread.events","params":{"thread_id":query.thread_id,"after_sequence":sequence}});
        // The native probe can take six seconds. Keep reading the socket while it
        // is pending so a client heartbeat is answered without waiting for Zed.
        let probe = state.probe(query.target_id.as_deref(), &request);
        tokio::pin!(probe);
        let response = loop {
            tokio::select! {
                incoming = socket.recv() => match incoming {
                    Some(Ok(Message::Ping(payload))) => {
                        if !tokio::time::timeout(Duration::from_secs(5), socket.send(Message::Pong(payload)))
                            .await.is_ok_and(|result| result.is_ok()) {
                            peer_closed = true;
                            break 'stream;
                        }
                    }
                    Some(Ok(Message::Close(_))) | Some(Err(_)) | None => {
                        peer_closed = true;
                        break 'stream;
                    }
                    Some(Ok(_)) => {}
                },
                result = &mut probe => break result,
            }
        };
        let response = match response {
            Ok(response) => response,
            Err(_) => json!({"version":1,"error":{"code":"INSTANCE_UNAVAILABLE"}}),
        };
        // A device may be revoked while the native poll is in flight.
        if !state
            .0
            .persisted
            .lock()
            .await
            .devices
            .iter()
            .any(|device| device.id == device_id)
        {
            break;
        }
        let prev_sequence = sequence;
        if let Some(next) = response["result"]["last_sequence"].as_u64() {
            sequence = next;
        }
        let stop = response.get("error").is_some();
        let has_events = response["result"]["events"]
            .as_array()
            .is_some_and(|events| !events.is_empty());
        let sequence_changed = sequence != prev_sequence;
        let cur_identity = match (
            response["result"]["instance_id"].as_str(),
            response["result"]["epoch"].as_str(),
        ) {
            (Some(instance), Some(epoch)) => Some((instance.to_owned(), epoch.to_owned())),
            _ => None,
        };
        let identity_changed = cur_identity.is_some() && cur_identity != last_identity;
        let should_send = should_emit_event_frame(
            sent_initial,
            stop,
            has_events,
            sequence_changed,
            identity_changed,
            last_sent_at.elapsed(),
            WS_KEEPALIVE,
        );
        if should_send {
            sent_initial = true;
            last_sent_at = Instant::now();
            if cur_identity.is_some() {
                last_identity = cur_identity;
            }
            let send_failed = tokio::time::timeout(
                Duration::from_secs(5),
                socket.send(Message::Text(response.to_string().into())),
            )
            .await
            .map_or(true, |result| result.is_err());
            if send_failed {
                peer_closed = true;
                break;
            }
            if stop {
                break;
            }
        }
    }
    if !peer_closed
        && let Ok(Err(error)) = tokio::time::timeout(Duration::from_secs(2), socket.close()).await
        && !is_benign_ws_close_error(&error)
    {
        eprintln!("event stream close failed: {error}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn renders_bounded_agent_diagrams_without_a_model() {
        for source in [
            "flowchart LR\n  Phone --> Gateway --> Zed",
            "pie title Work\n  \"Done\" : 75\n  \"Remaining\" : 25",
        ] {
            let png = render_mermaid_png(source).expect("Mermaid should render");
            assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
            assert!(png.len() <= MAX_DIAGRAM_PNG);
            let width = u32::from_be_bytes(png[16..20].try_into().unwrap());
            let height = u32::from_be_bytes(png[20..24].try_into().unwrap());
            assert!((1..=1200).contains(&width));
            assert!((1..=800).contains(&height));
        }
        assert!(render_mermaid_png("ordinary prose").is_none());
        assert!(render_mermaid_png(&"x".repeat(MAX_DIAGRAM_SOURCE + 1)).is_none());
    }

    #[test]
    fn creates_stable_vapid_key_pair() {
        let private_key = new_vapid_private_key();
        let first = VapidSignatureBuilder::from_base64_no_sub(&private_key).unwrap();
        let second = VapidSignatureBuilder::from_base64_no_sub(&private_key).unwrap();
        assert_eq!(first.get_public_key(), second.get_public_key());
        assert_eq!(first.get_public_key().len(), 65);
    }

    #[test]
    fn validates_web_push_subscription_shape() {
        let subscription = SubscriptionInfo::new(
            "https://fcm.googleapis.com/device".to_owned(),
            URL_SAFE_NO_PAD.encode([4_u8].into_iter().chain([7_u8; 64]).collect::<Vec<_>>()),
            URL_SAFE_NO_PAD.encode([9_u8; 16]),
        );
        assert!(valid_subscription(&subscription));

        let mut insecure = subscription.clone();
        insecure.endpoint = "http://push.example.test/device".into();
        assert!(!valid_subscription(&insecure));

        let mut private_endpoint = subscription.clone();
        private_endpoint.endpoint = "https://127.0.0.1/device".into();
        assert!(!valid_subscription(&private_endpoint));

        let mut malformed = subscription;
        malformed.keys.p256dh = URL_SAFE_NO_PAD.encode([4_u8; 32]);
        assert!(!valid_subscription(&malformed));
    }

    #[test]
    fn apns_tokens_are_bounded_and_provider_claims_are_scoped() -> Result<()> {
        assert!(valid_apns_token(&"ab".repeat(32)));
        assert!(!valid_apns_token("ab/../device"));
        assert!(!valid_apns_token(&"ab".repeat(257)));
        let provider = ApnsProvider {
            team_id: "ABCDEFGHIJ".into(),
            key_id: "KLMNOPQRST".into(),
            key_pem: ES256KeyPair::generate().to_pem()?,
            client: HttpClient::new()?,
        };
        let signed = provider.provider_token()?;
        let parts = signed.split('.').collect::<Vec<_>>();
        assert_eq!(parts.len(), 3);
        let header: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[0])?)?;
        let claims: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(parts[1])?)?;
        assert_eq!(header["alg"], "ES256");
        assert_eq!(header["kid"], "KLMNOPQRST");
        assert_eq!(claims["iss"], "ABCDEFGHIJ");
        assert!(claims["iat"].is_number());
        assert!(claims.get("exp").is_none());
        Ok(())
    }

    #[test]
    fn loads_state_from_before_notifications() {
        let gateway_id = Uuid::new_v4();
        let state: Persisted = serde_json::from_value(json!({
            "gateway_id": gateway_id,
            "devices": [],
        }))
        .unwrap();
        assert_eq!(state.gateway_id, gateway_id);
        assert!(state.vapid_private_key.is_empty());
        assert!(state.push_subscriptions.is_empty());
        assert!(state.apns_devices.is_empty());
    }

    #[test]
    fn detects_replaced_and_child_approvals_without_count_changes() {
        let before = json!({"epoch":"a", "pending_approvals":[{"approval_id":"old","turn_id":1}]});
        let after = json!({"epoch":"a", "subagents":[{"session_id":"child","pending_approvals":[{"approval_id":"new","turn_id":2}]}]});
        let previous = ThreadObservation {
            approvals: pending_approval_keys(&before),
            ..Default::default()
        };
        let current = ThreadObservation {
            approvals: pending_approval_keys(&after),
            ..Default::default()
        };
        assert_eq!(previous.approvals.len(), current.approvals.len());
        assert_eq!(
            thread_notification(&previous, &current, None),
            Some("A Zed Agent session needs your approval.")
        );
        assert_eq!(thread_notification(&current, &current, None), None);
        assert_eq!(
            thread_notification(&ThreadObservation::default(), &current, None),
            Some("A Zed Agent session needs your approval.")
        );
    }

    #[test]
    fn chooses_failure_notification_before_generic_completion() {
        let generating = ThreadObservation {
            status: "Generating".into(),
            approvals: HashSet::new(),
            inputs: HashSet::new(),
            had_error: false,
            last_sequence: 1,
        };
        let failed = ThreadObservation {
            status: "Idle".into(),
            approvals: HashSet::new(),
            inputs: HashSet::new(),
            had_error: true,
            last_sequence: 2,
        };
        assert_eq!(
            thread_notification(&generating, &failed, Some("error")),
            Some("A Zed Agent session stopped with an error.")
        );
        assert_eq!(thread_notification(&failed, &failed, None), None);
    }

    #[test]
    fn distinguishes_native_completion_cancellation_and_unknown_stop() {
        let running = ThreadObservation {
            status: "Generating".into(),
            last_sequence: 4,
            ..Default::default()
        };
        let idle = ThreadObservation {
            status: "Idle".into(),
            last_sequence: 5,
            ..Default::default()
        };
        assert_eq!(
            thread_notification(&running, &idle, Some("completed")),
            Some("A Zed Agent session completed.")
        );
        assert_eq!(
            thread_notification(&running, &idle, Some("cancelled")),
            Some("A Zed Agent session was cancelled.")
        );
        assert_eq!(
            thread_notification(&running, &idle, Some("max_turn_requests")),
            Some("A Zed Agent session reached its turn request limit.")
        );
        assert_eq!(
            thread_notification(&running, &idle, None),
            Some("A Zed Agent session stopped. Open it to review the result.")
        );
        assert_eq!(thread_notification(&idle, &idle, None), None);
    }

    #[test]
    fn detects_new_input_without_repeating_existing_request() {
        let waiting = ThreadObservation {
            inputs: HashSet::from(["request-a".into()]),
            ..Default::default()
        };
        assert_eq!(
            thread_notification(&ThreadObservation::default(), &waiting, None),
            Some("A Zed Agent session needs your input.")
        );
        assert_eq!(thread_notification(&waiting, &waiting, None), None);
    }

    #[test]
    fn stop_reason_is_bounded_by_authoritative_snapshot_sequence() {
        let events = json!([
            {"sequence": 4, "kind": "turn.stopped", "stop_reason": "completed"},
            {"sequence": 5, "kind": "status.changed"},
            {"sequence": 6, "kind": "turn.stopped", "stop_reason": "cancelled"},
        ]);
        assert_eq!(latest_stop_reason(&events, 5), Some("completed"));
        assert_eq!(latest_stop_reason(&events, 6), Some("cancelled"));
        assert_eq!(latest_stop_reason(&events, 3), None);
    }

    #[test]
    fn validates_insecure_loopback_listener_strictly() {
        let valid_v4 = TlsListenerConfig {
            id: "funnel".into(),
            bind: "127.0.0.1:5790".parse().unwrap(),
            cert: None,
            key: None,
            url: Some("https://host.tailnet.ts.net".into()),
            insecure_loopback: true,
        };
        assert!(validate_listener(&valid_v4).is_ok());

        let valid_v6 = TlsListenerConfig {
            bind: "[::1]:5790".parse().unwrap(),
            ..valid_v4.clone()
        };
        assert!(validate_listener(&valid_v6).is_ok());

        for non_loopback in ["0.0.0.0:5790", "192.168.1.10:5790", "100.64.0.5:5790"] {
            let bad_bind = TlsListenerConfig {
                bind: non_loopback.parse().unwrap(),
                ..valid_v4.clone()
            };
            assert!(
                validate_listener(&bad_bind).is_err(),
                "must reject non-loopback bind {non_loopback}"
            );
        }

        let missing_url = TlsListenerConfig {
            url: None,
            ..valid_v4.clone()
        };
        assert!(validate_listener(&missing_url).is_err());

        let http_url = TlsListenerConfig {
            url: Some("http://host.tailnet.ts.net".into()),
            ..valid_v4.clone()
        };
        assert!(validate_listener(&http_url).is_err());

        let with_cert = TlsListenerConfig {
            cert: Some(PathBuf::from("/tmp/cert.pem")),
            ..valid_v4.clone()
        };
        assert!(validate_listener(&with_cert).is_err());

        let tls_without_paths = TlsListenerConfig {
            insecure_loopback: false,
            ..valid_v4
        };
        assert!(validate_listener(&tls_without_paths).is_err());
    }

    #[test]
    fn private_ip_accepts_lan_and_rejects_public() {
        for allowed in [
            "127.0.0.1",
            "10.250.184.24",
            "192.168.1.42",
            "172.16.0.5",
            "100.101.23.36",
            "169.254.1.2",
            "::1",
            "::ffff:192.168.1.5",
            "fe80::1",
        ] {
            let ip: IpAddr = allowed.parse().unwrap();
            assert!(private_ip(ip), "expected private IP: {allowed}");
        }
        for denied in ["8.8.8.8", "1.1.1.1", "203.0.113.10", "2606:4700::1111"] {
            let ip: IpAddr = denied.parse().unwrap();
            assert!(!private_ip(ip), "expected public IP rejected: {denied}");
        }
    }

    #[test]
    fn generates_and_reloads_lan_tls_identity_deterministically() {
        let dir = std::env::temp_dir().join(format!("zedlink-lan-test-{}", Uuid::new_v4()));
        let (cert1, key1, fp1) = ensure_lan_tls_identity(&dir, "test-host.local").unwrap();
        assert_eq!(fp1.len(), 64);
        assert!(fp1.bytes().all(|b| b.is_ascii_hexdigit()));
        let (cert2, key2, fp2) = ensure_lan_tls_identity(&dir, "test-host.local").unwrap();
        assert_eq!(cert1, cert2);
        assert_eq!(key1, key2);
        assert_eq!(fp1, fp2);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn validates_fcm_tokens() {
        assert!(valid_fcm_token("fcm_token_example_0123456789:APA91bExampleToken"));
        assert!(!valid_fcm_token("short"));
        assert!(!valid_fcm_token("contains whitespace token 1234567890"));
    }

    #[test]
    fn parses_fcm_relay_urls_and_event_codes() {
        assert_eq!(parse_fcm_relay_url("off").unwrap(), None);
        assert_eq!(parse_fcm_relay_url("NONE").unwrap(), None);
        assert_eq!(parse_fcm_relay_url("  ").unwrap(), None);
        assert_eq!(
            parse_fcm_relay_url("https://relay.example.workers.dev").unwrap().as_deref(),
            Some("https://relay.example.workers.dev/v1/push")
        );
        assert_eq!(
            parse_fcm_relay_url("https://relay.example.workers.dev/v1/push").unwrap().as_deref(),
            Some("https://relay.example.workers.dev/v1/push")
        );
        assert!(parse_fcm_relay_url("http://relay.example.workers.dev/v1/push").is_err());
        assert!(parse_fcm_relay_url("https://user:pass@relay.example.workers.dev/v1/push").is_err());
        assert!(parse_fcm_relay_url("https://relay.example.workers.dev/v1/push?foo=bar").is_err());

        assert_eq!(fcm_event_code("A Zed Agent session needs your approval."), "approval");
        assert_eq!(fcm_event_code("A Zed Agent session needs your input."), "input");
        assert_eq!(fcm_event_code("A Zed Agent session completed."), "completed");
        assert_eq!(fcm_event_code("A Zed Agent session failed."), "failed");
        assert_eq!(fcm_event_code("Native push is ready for this device."), "test");
        assert_eq!(fcm_event_code("Something unexpected"), "status");
    }

    #[test]
    fn accepts_gzip_header_parsing() {
        let mut h = HeaderMap::new();
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip"));
        assert!(accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("deflate, br, gzip"));
        assert!(accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("GZIP"));
        assert!(accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=0"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=0.0"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=0.00"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=0.000"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("br, deflate"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=NaN"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=inf"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=abc"));
        assert!(!accepts_gzip(&h));

        h.insert(header::ACCEPT_ENCODING, HeaderValue::from_static("gzip;q=1, gzip;q=0"));
        assert!(!accepts_gzip(&h));
    }

    #[test]
    fn compresses_large_json_and_skips_tiny_or_incompressible() {
        use std::io::Read;

        let tiny = b"{\"ok\":true}".repeat(10);
        assert!(tiny.len() < 1024);
        assert!(compress_gzip_if_smaller(&tiny).is_none());

        let mut incompressible = Vec::with_capacity(2048);
        let mut seed = b"zedlink-seed".to_vec();
        while incompressible.len() < 2048 {
            let digest = Sha256::digest(&seed);
            incompressible.extend_from_slice(&digest);
            seed = digest.to_vec();
        }
        assert!(compress_gzip_if_smaller(&incompressible).is_none());

        let large = serde_json::to_vec(&json!({
            "entries": vec!["Repeated transcript markdown paragraph for gzip check."; 64]
        }))
        .unwrap();
        assert!(large.len() >= 1024);
        let compressed = compress_gzip_if_smaller(&large).expect("expected gzip output");
        assert!(compressed.len() < large.len());
        let mut decoder = flate2::read::GzDecoder::new(compressed.as_slice());
        let mut decoded = Vec::new();
        decoder.read_to_end(&mut decoded).unwrap();
        assert_eq!(decoded, large);
    }

    #[test]
    fn event_stream_suppresses_idle_empty_frames_until_keepalive() {
        let keepalive = WS_KEEPALIVE;
        assert!(should_emit_event_frame(
            false, false, false, false, false, Duration::from_secs(0), keepalive
        ));
        assert!(!should_emit_event_frame(
            true, false, false, false, false, Duration::from_secs(5), keepalive
        ));
        assert!(should_emit_event_frame(
            true, true, false, false, false, Duration::from_secs(1), keepalive
        ));
        assert!(should_emit_event_frame(
            true, false, true, false, false, Duration::from_secs(1), keepalive
        ));
        assert!(should_emit_event_frame(
            true, false, false, true, false, Duration::from_secs(1), keepalive
        ));
        assert!(should_emit_event_frame(
            true, false, false, false, true, Duration::from_secs(1), keepalive
        ));
        assert!(should_emit_event_frame(
            true, false, false, false, false, Duration::from_secs(10), keepalive
        ));
    }

    #[test]
    fn enriches_thread_counts_and_stops_on_unsupported_capability() {
        let mut thread = json!({"thread_id": "t1", "status": "Idle"});
        let approvals = json!({"result": {"approvals": [{"id": "a1"}, {"id": "a2"}]}});
        let elicitations = json!({"result": {"elicitations": [
            {"status": "pending"},
            {"status": "answered"},
            {"status": "pending"},
        ]}});
        assert_eq!(
            apply_thread_count_responses(&mut thread, Some(&approvals), Some(&elicitations)),
            (true, true)
        );
        assert_eq!(thread["approval_count"], json!(2));
        assert_eq!(thread["input_count"], json!(2));

        let mut unsupported_thread = json!({"thread_id": "t2", "status": "Idle"});
        let unsupported_approvals = json!({"error": {"code": "UNSUPPORTED_CAPABILITY"}});
        let unsupported_inputs = json!({"error": {"code": "UNSUPPORTED_CAPABILITY"}});
        assert_eq!(
            apply_thread_count_responses(
                &mut unsupported_thread,
                Some(&unsupported_approvals),
                Some(&unsupported_inputs),
            ),
            (false, false)
        );
        assert!(unsupported_thread.get("approval_count").is_none());
        assert!(unsupported_thread.get("input_count").is_none());
    }

    #[test]
    fn benign_ws_close_error_classifier_matches_peer_gone_errors() {
        assert!(is_benign_ws_close_error(&axum::Error::new(
            std::io::Error::new(std::io::ErrorKind::BrokenPipe, "Broken pipe (os error 32)")
        )));
        assert!(is_benign_ws_close_error(&axum::Error::new(
            std::io::Error::new(std::io::ErrorKind::ConnectionReset, "Connection reset by peer")
        )));
        assert!(is_benign_ws_close_error(&axum::Error::new(
            std::io::Error::new(std::io::ErrorKind::NotConnected, "not connected")
        )));
        assert!(is_benign_ws_close_error(&axum::Error::new(
            std::io::Error::other("AlreadyClosed")
        )));
        assert!(is_benign_ws_close_error(&axum::Error::new(
            std::io::Error::other("ConnectionClosed")
        )));
        assert!(!is_benign_ws_close_error(&axum::Error::new(
            std::io::Error::other("unexpected protocol violation")
        )));
    }
}
