package dev.zedlink.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Local bounded cache and privacy-preserving resolver for session titles shown in notifications.
 * Titles are never sent through third-party push relays; background FCM resolves them locally
 * or directly from the user's own paired gateway.
 */
object SessionTitleCache {
    private const val PREFS = "zedlink-notifications"
    private const val KEY_TITLES = "session-titles-v1"
    private const val MAX_ENTRIES = 64
    private const val MAX_TITLE_LENGTH = 120
    private val GENERIC_TITLES = setOf("untitled agent thread", "new thread", "agent thread")
    private val memCache = ConcurrentHashMap<String, String>()
    @Volatile private var loaded = false

    private fun ensureLoaded(context: Context): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(prefs.getString(KEY_TITLES, "{}") ?: "{}") }.getOrDefault(JSONObject())
        if (!loaded) {
            root.keys().forEach { key ->
                sanitizeTitle(root.optJSONObject(key)?.optString("t"))?.let { memCache[key] = it }
            }
            loaded = true
        }
        return root
    }

    internal fun sanitizeTitle(raw: String?): String? {
        val cleaned = raw
            ?.replace(Regex("[\\r\\n\\t]+"), " ")
            ?.replace(Regex("\\s{2,}"), " ")
            ?.trim()
            ?: return null
        if (cleaned.isEmpty()) return null
        return if (cleaned.length <= MAX_TITLE_LENGTH) cleaned else cleaned.take(MAX_TITLE_LENGTH - 1).trimEnd() + "…"
    }

    internal fun isGenericTitle(title: String?): Boolean {
        val normalized = sanitizeTitle(title)?.lowercase() ?: return true
        return normalized in GENERIC_TITLES
    }

    private fun entryKey(gatewayId: String, threadId: String): String =
        "${gatewayId.lowercase()}:$threadId"

    @Synchronized
    fun put(context: Context, gatewayId: String?, threadId: String?, title: String?) {
        if (gatewayId.isNullOrBlank() || threadId.isNullOrBlank()) return
        val clean = sanitizeTitle(title) ?: return
        putAll(context, gatewayId, listOf(threadId to clean))
    }

    @Synchronized
    fun putAll(context: Context, gatewayId: String?, entries: List<Pair<String, String?>>) {
        if (gatewayId.isNullOrBlank() || entries.isEmpty()) return
        val loadedRoot = if (!loaded) ensureLoaded(context) else null
        val updates = mutableListOf<Pair<String, String>>()
        for ((threadId, rawTitle) in entries) {
            if (threadId.isBlank()) continue
            val clean = sanitizeTitle(rawTitle) ?: continue
            val key = entryKey(gatewayId, threadId)
            val existingTitle = memCache[key]
            if (existingTitle == clean) continue
            // Never overwrite a real title with a generic placeholder.
            if (existingTitle != null && !isGenericTitle(existingTitle) && isGenericTitle(clean)) continue
            updates += key to clean
        }
        if (updates.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = loadedRoot ?: ensureLoaded(context)
        val now = System.currentTimeMillis()
        for ((key, clean) in updates) {
            root.put(key, JSONObject().put("t", clean).put("ts", now))
            memCache[key] = clean
        }
        if (root.length() > MAX_ENTRIES) {
            val ordered = root.keys().asSequence().map { key ->
                key to (root.optJSONObject(key)?.optLong("ts", 0L) ?: 0L)
            }.sortedBy { it.second }.toList()
            ordered.take((ordered.size - MAX_ENTRIES).coerceAtLeast(0)).forEach { (key, _) ->
                root.remove(key)
                memCache.remove(key)
            }
        }
        prefs.edit().putString(KEY_TITLES, root.toString()).apply()
    }

    @Synchronized
    fun clearThread(context: Context, gatewayId: String?, threadId: String?) {
        if (gatewayId.isNullOrBlank() || threadId.isNullOrBlank()) return
        val key = entryKey(gatewayId, threadId)
        memCache.remove(key)
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(prefs.getString(KEY_TITLES, "{}") ?: "{}") }.getOrNull() ?: return
        if (root.remove(key) != null) {
            prefs.edit().putString(KEY_TITLES, root.toString()).apply()
        }
    }

    @Synchronized
    fun clearAll(context: Context) {
        memCache.clear()
        loaded = true
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_TITLES).apply()
    }

    @Synchronized
    fun get(context: Context, gatewayId: String?, threadId: String?): String? {
        if (gatewayId.isNullOrBlank() || threadId.isNullOrBlank()) return null
        if (!loaded) ensureLoaded(context)
        return memCache[entryKey(gatewayId, threadId)]
    }

    @Synchronized
    fun clearGateway(context: Context, gatewayId: String?) {
        if (gatewayId.isNullOrBlank()) return
        val prefix = "${gatewayId.lowercase()}:"
        memCache.keys.removeAll { it.startsWith(prefix) }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(prefs.getString(KEY_TITLES, "{}") ?: "{}") }.getOrNull() ?: return
        val toRemove = root.keys().asSequence().filter { it.startsWith(prefix) }.toList()
        if (toRemove.isEmpty()) return
        toRemove.forEach { root.remove(it) }
        prefs.edit().putString(KEY_TITLES, root.toString()).apply()
    }

    /**
     * Resolves the latest session title directly from the paired gateway within a strict timeout,
     * falling back to the local cache if offline or timed out.
     */
    suspend fun resolveForPush(
        context: Context,
        gatewayId: String?,
        targetId: String?,
        threadId: String?,
    ): String? {
        if (gatewayId.isNullOrBlank() || threadId.isNullOrBlank()) return null
        val cached = get(context, gatewayId, threadId)
        val live = withContext(Dispatchers.IO) {
            withTimeoutOrNull(1_800L) {
                fetchLiveTitle(context.applicationContext, gatewayId, targetId, threadId)
            }
        }
        return live ?: cached
    }

    private suspend fun fetchLiveTitle(
        context: Context,
        gatewayId: String,
        targetId: String?,
        threadId: String,
    ): String? {
        val profile = findProfile(context, gatewayId) ?: return null
        val token = TokenVault.read(context, profile.gatewayId) ?: return null
        val prefs = context.getSharedPreferences("zedlink-profile", Context.MODE_PRIVATE)
        val resolvedTarget = targetId?.takeIf { it.isNotBlank() }
            ?: prefs.getString("target.${profile.gatewayId}", null)
        val pin = PinnedTls.normalizePin(profile.lanTlsSha256)
        val lastLan = prefs.getString(LanDiscovery.lastLanPrefKey(profile.gatewayId), null)
            ?.takeIf { it.startsWith("https://") }

        val candidates = buildList {
            if (lastLan != null && pin != null && LanDiscovery.isLocalNetworkAvailable(context)) {
                add(Triple(lastLan, pin, 800L))
            }
            add(Triple(profile.endpoint.trimEnd('/'), null, 1_200L))
        }

        for ((endpoint, tlsPin, connectTimeoutMs) in candidates) {
            val result = runCatching {
                val client = GatewayClient(
                    profile = profile.copy(endpoint = endpoint),
                    token = token,
                    targetId = resolvedTarget,
                    tlsPinSha256 = tlsPin,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = 1_400L,
                )
                client.verifyIdentity()
                client.rpc("thread.list")
            }.getOrNull() ?: continue

            val rows = result.optJSONArray("threads") ?: continue
            val pairs = mutableListOf<Pair<String, String?>>()
            var matched: String? = null
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.optString("thread_id")
                if (id.isBlank()) continue
                val title = sanitizeTitle(row.optString("title"))
                pairs += id to title
                if (id == threadId && title != null) matched = title
            }
            if (pairs.isNotEmpty()) putAll(context, gatewayId, pairs)
            if (matched != null) return matched
        }
        return null
    }

    private fun findProfile(context: Context, gatewayId: String): ConnectionProfile? {
        val prefs = context.getSharedPreferences("zedlink-profile", Context.MODE_PRIVATE)
        val saved = runCatching {
            val raw = prefs.getString("profiles", null) ?: return@runCatching emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val row = arr.optJSONObject(idx) ?: return@mapNotNull null
                val endpoint = row.optString("endpoint")
                val gw = row.optString("gateway_id")
                if (endpoint.isBlank() || gw.isBlank()) null else ConnectionProfile(
                    name = row.optString("name", "Desktop"),
                    endpoint = endpoint,
                    gatewayId = gw,
                    id = row.optString("id"),
                    route = row.optString("route", "Private HTTPS"),
                    lanTlsSha256 = row.optString("lan_tls_sha256").takeIf { it.isNotBlank() },
                    lanPort = row.optInt("lan_port", -1).takeIf { it in 1..65535 },
                    lanMdnsHost = row.optString("lan_mdns_host").takeIf { it.isNotBlank() },
                )
            }
        }.getOrDefault(emptyList())
        return saved.firstOrNull { it.gatewayId.equals(gatewayId, ignoreCase = true) }
    }

    fun formatLocalNotification(
        statusTitle: String,
        fallbackBody: String,
        sessionTitle: String?,
        detailSuffix: String? = null,
    ): Pair<String, String> {
        val clean = sanitizeTitle(sessionTitle)
        if (clean == null) return "ZedLink · $statusTitle" to fallbackBody
        val body = if (detailSuffix.isNullOrBlank()) clean else "$clean — $detailSuffix"
        return statusTitle to body
    }

    fun formatPushNotification(
        rawTitle: String,
        rawBody: String,
        sessionTitle: String?,
    ): Pair<String, String> {
        val clean = sanitizeTitle(sessionTitle) ?: return rawTitle to rawBody
        if (rawBody == "Native push is ready for this device.") return rawTitle to rawBody
        val statusTitle = when {
            rawBody == "A Zed Agent session completed." -> "Session completed"
            rawBody == "A Zed Agent session needs your approval." -> "Approval needed"
            rawBody == "A Zed Agent session needs your input." -> "Input needed"
            rawBody == "A Zed Agent session failed." -> "Session failed"
            rawBody == "A Zed Agent session was cancelled." -> "Session cancelled"
            rawBody == "A Zed Agent session reached its turn request limit." -> "Turn limit reached"
            rawBody == "A Zed Agent session reached its output limit." -> "Output limit reached"
            rawBody == "A Zed Agent request was refused." -> "Request refused"
            rawBody == "A Zed Agent session stopped with an error." -> "Session error"
            rawBody.startsWith("A Zed Agent session stopped.") -> "Session stopped"
            rawBody == "A Zed Agent session updated." -> "Session updated"
            else -> return "ZedLink · $clean" to rawBody
        }
        return statusTitle to clean
    }
}
