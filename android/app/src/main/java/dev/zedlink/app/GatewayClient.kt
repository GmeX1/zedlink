package dev.zedlink.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class GatewayException(message: String, val code: String? = null) : IOException(message)

class GatewayClient(
    private val profile: ConnectionProfile,
    private val token: String?,
    private val targetId: String? = null,
    val tlsPinSha256: String? = null,
    connectTimeoutMs: Long = 10_000L,
    readTimeoutMs: Long = 20_000L,
) {
    private val origin = profile.endpoint.trimEnd('/')
    val endpointOrigin: String get() = origin
    val isDirectLan: Boolean get() = tlsPinSha256 != null

    private val httpClient: OkHttpClient = if (tlsPinSha256 != null) {
        PinnedTls.pinnedLanClient(tlsPinSha256, connectTimeoutMs, readTimeoutMs)
    } else {
        PinnedTls.standardClient(connectTimeoutMs, readTimeoutMs)
    }

    suspend fun discover(): GatewayDiscovery {
        val result = request("/v1/gateway")
        val gatewayId = result.optString("gateway_id").takeIf { it.isNotBlank() }
            ?: throw classifyNonJsonResponse(200, "application/json", isDirectLan)
        val lanObj = result.optJSONObject("lan")
        val lan = if (lanObj != null) {
            val port = lanObj.optInt("port", -1)
            val fp = PinnedTls.normalizePin(lanObj.optString("tls_sha256", ""))
            val mdnsHost = lanObj.optString("mdns_host", "").takeIf { it.isNotBlank() && it != "null" }
            if (port in 1..65535 && fp != null) LanRouteHint(port, fp, mdnsHost) else null
        } else null
        return GatewayDiscovery(gatewayId, lan)
    }

    suspend fun gatewayId(): String = discover().gatewayId

    suspend fun verifyIdentity(): GatewayDiscovery {
        val info = discover()
        if (!info.gatewayId.equals(profile.gatewayId, ignoreCase = true)) {
            throw GatewayException("Gateway identity changed. Pair this address again.")
        }
        return info
    }

    suspend fun pair(code: String, deviceName: String): Triple<String, String, LanRouteHint?> {
        val info = verifyIdentity()
        val body = JSONObject().put("code", code).put("device_name", deviceName)
        val result = request("/v1/pair", body)
        if (!result.optString("gateway_id").equals(profile.gatewayId, ignoreCase = true)) {
            throw GatewayException("Pairing identity did not match.")
        }
        val nextToken = result.optString("token")
        if (!nextToken.matches(Regex("[0-9a-f]{64}"))) {
            throw GatewayException("Gateway returned an invalid credential.")
        }
        return Triple(result.getString("device_id"), nextToken, info.lan)
    }

    suspend fun rpc(method: String, params: JSONObject = JSONObject(), requestId: String = UUID.randomUUID().toString()): JSONObject {
        val body = JSONObject()
            .put("version", 1)
            .put("request_id", requestId)
            .put("method", method)
            .put("params", params)
        if (method != "instance.list" && targetId != null) body.put("target_id", targetId)
        val envelope = request("/v1/rpc", body, authorized = true)
        if (envelope.optInt("version") != 1 || envelope.optString("request_id") != requestId) {
            throw GatewayException("Gateway response did not match this request.")
        }
        envelope.optJSONObject("error")?.let { throw GatewayException(apiMessage(it.optString("code")), it.optString("code")) }
        return envelope.optJSONObject("result") ?: throw GatewayException("Gateway response was incomplete.")
    }

    suspend fun fcmStatus(): Pair<Boolean, Boolean> {
        val result = request("/v1/notifications/fcm", authorized = true)
        return result.optBoolean("supported") to result.optBoolean("enabled")
    }

    suspend fun registerFcm(fcmToken: String): Boolean {
        val result = request("/v1/notifications/fcm", JSONObject().put("token", fcmToken), authorized = true)
        return result.optBoolean("enabled")
    }

    suspend fun unregisterFcm(): Boolean {
        val result = request("/v1/notifications/fcm", methodOverride = "DELETE", authorized = true)
        return !result.optBoolean("enabled", true)
    }

    suspend fun testFcm(): Boolean {
        val result = request("/v1/notifications/fcm/test", JSONObject(), authorized = true)
        return result.optBoolean("delivered")
    }

    fun eventStream(threadId: String, afterSequence: Int, onEvent: (JSONObject) -> Unit, onFailure: (Throwable) -> Unit): WebSocket {
        val credential = token ?: throw GatewayException("Pair this device first.")
        val base = URI(origin)
        val target = targetId?.let { "&target_id=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val url = "wss://${base.rawAuthority}/v1/events?thread_id=${java.net.URLEncoder.encode(threadId, "UTF-8")}&after_sequence=$afterSequence$target"
        val request = Request.Builder()
            .url(url)
            .header("skip_zrok_interstitial", "true")
            .header("Sec-WebSocket-Protocol", "zedlink-v1, zedlink-token-$credential")
            .build()
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        fun failed(error: Throwable) { if (completed.compareAndSet(false, true)) onFailure(error) }
        return httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val envelope = JSONObject(text)
                    envelope.optJSONObject("error")?.let { throw GatewayException(apiMessage(it.optString("code")), it.optString("code")) }
                    envelope.optJSONObject("result") ?: throw GatewayException("Gateway returned an invalid live update.")
                }.onSuccess(onEvent).onFailure(::failed)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { failed(GatewayException("Live connection closed. Reconnecting.")) }
            override fun onFailure(webSocket: WebSocket, throwable: Throwable, response: Response?) = failed(throwable)
        })
    }

    private suspend fun request(
        path: String,
        body: JSONObject? = null,
        authorized: Boolean = false,
        methodOverride: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val uri = ConnectionLinks.endpoint(origin)
        if (tlsPinSha256 != null && !PinnedTls.isPrivateIpLiteral(uri.host.orEmpty())) {
            throw GatewayException("Pinned TLS is restricted to private LAN addresses.")
        }
        val method = methodOverride ?: if (body == null) "GET" else "POST"
        val reqBuilder = Request.Builder()
            .url(origin + path)
            .header("Accept", "application/json")
            .header("skip_zrok_interstitial", "true")
        if (authorized) {
            val credential = token ?: throw GatewayException("Pair this device first.")
            reqBuilder.header("Authorization", "Bearer $credential")
        }
        when (method) {
            "GET" -> reqBuilder.get()
            "DELETE" -> reqBuilder.delete()
            else -> reqBuilder.method(method, (body?.toString() ?: "{}").toRequestBody(jsonMediaType))
        }
        val phase = if (body != null) "send" else "connect"
        val submissionStarted = body != null
        val call = httpClient.newCall(reqBuilder.build())
        try {
            suspendCancellableCoroutine<JSONObject> { cont ->
                cont.invokeOnCancellation { runCatching { call.cancel() } }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cont.isActive) return
                        if (e is java.net.SocketTimeoutException) {
                            val operation = when (path) { "/v1/gateway" -> "discovery"; "/v1/pair" -> "pairing"; else -> "request" }
                            cont.resumeWithException(GatewayTimeoutException(operation, phase, submissionStarted).apply { initCause(e) })
                        } else {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { res ->
                                val status = res.code
                                val contentType = res.header("Content-Type")
                                if (status in 300..399) throw classifyNonJsonResponse(status, contentType, isDirectLan)
                                val bytes = res.body?.use { responseBody ->
                                    val source = responseBody.source()
                                    source.request(4_194_305L)
                                    if (source.buffer.size > 4_194_304L) {
                                        throw GatewayException("Gateway response was too large.")
                                    }
                                    source.buffer.readByteArray()
                                } ?: ByteArray(0)
                                val objectValue = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }
                                    .getOrElse { throw classifyNonJsonResponse(status, contentType, isDirectLan) }
                                if (status !in 200..299) {
                                    val code = objectValue.optJSONObject("error")?.optString("code")?.takeIf { it.isNotBlank() }
                                        ?: objectValue.optString("error").takeIf { it.isNotBlank() }
                                        ?: throw classifyNonJsonResponse(status, contentType, isDirectLan)
                                    throw GatewayException(apiMessage(code), code)
                                }
                                if (cont.isActive) cont.resume(objectValue)
                            }
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resumeWithException(t)
                        }
                    }
                })
            }
        } catch (error: java.net.SocketTimeoutException) {
            if (error is GatewayTimeoutException) throw error
            val operation = when (path) { "/v1/gateway" -> "discovery"; "/v1/pair" -> "pairing"; else -> "request" }
            throw GatewayTimeoutException(operation, phase, submissionStarted).apply { initCause(error) }
        }
    }

    companion object {
        private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

        fun profileFromPairingLink(text: String): Pair<ConnectionProfile, String?> = ConnectionLinks.parse(text)

        internal fun classifyNonJsonResponse(
            status: Int,
            @Suppress("UNUSED_PARAMETER") contentType: String?,
            isDirectLan: Boolean,
        ): GatewayException = when {
            status in 300..399 -> if (!isDirectLan) {
                GatewayException(
                    "Network error (HTTP $status): unexpected redirect before reaching the gateway.",
                    "NETWORK_ERROR",
                )
            } else {
                GatewayException("Gateway redirects are not allowed.", "GATEWAY_REDIRECT")
            }
            !isDirectLan && status in setOf(502, 503, 504) -> GatewayException(
                "Tunnel error (HTTP $status): could not reach the desktop gateway.",
                "TUNNEL_ERROR",
            )
            !isDirectLan && status == 404 -> GatewayException(
                "Tunnel endpoint not found (HTTP 404). Check that the desktop tunnel is active.",
                "TUNNEL_NOT_FOUND",
            )
            !isDirectLan -> GatewayException(
                "Network error (HTTP $status): could not reach the gateway through the current network.",
                "NETWORK_ERROR",
            )
            status !in 200..299 -> GatewayException("Gateway returned HTTP $status.", "HTTP_$status")
            else -> GatewayException("Gateway returned an invalid response.", "INVALID_RESPONSE")
        }

        private fun apiMessage(code: String): String = when (code) {
            "UNAUTHENTICATED" -> "Device credential was revoked. Pair again."
            "THREAD_NOT_EXPOSED" -> "This thread is no longer exposed in desktop Zed."
            "INSTANCE_UNAVAILABLE" -> "Desktop Zed is unavailable."
            "RESYNC_REQUIRED" -> "Native event history changed; refreshing the conversation."
            "UNSUPPORTED_CAPABILITY" -> "This operation is unavailable in the current Zed build."
            "UNSUPPORTED_FILE" -> "This file is binary or is not UTF-8 text. Open it in desktop Zed."
            "FILE_UNAVAILABLE" -> "This file is missing or excluded from remote project access."
            "FILE_TOO_LARGE" -> "This file exceeds the supported size limit."
            "FCM_NOT_CONFIGURED" -> "FCM is not configured on this gateway."
            "NOTIFICATIONS_DISABLED" -> "FCM push is not registered for this device yet."
            "SUBSCRIPTION_EXPIRED" -> "FCM registration expired. Enable FCM push again."
            "PUSH_FAILED" -> "Gateway could not deliver push to Firebase."
            else -> code.ifBlank { "Gateway request failed." }
        }
    }
}
