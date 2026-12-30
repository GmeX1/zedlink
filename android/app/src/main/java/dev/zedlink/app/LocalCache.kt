package dev.zedlink.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class CacheFileEntry(
    val id: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

data class CachedSessions(
    val gatewayId: String,
    val targetId: String,
    val instanceId: String?,
    val epoch: String?,
    val savedAtMs: Long,
    val threads: List<NativeThread>,
)

data class ThreadRamBundle(
    val snapshot: ThreadSnapshot,
    val commands: List<NativeCommand> = emptyList(),
    val commandsFetchedAtMs: Long = 0L,
    val settings: NativeThreadSettings? = null,
    val settingsFetchedAtMs: Long = 0L,
    val supportsImages: Boolean? = null,
    val elicitations: List<NativeElicitation> = emptyList(),
    val queuedMessages: List<NativeQueueEntry> = emptyList(),
    val editReview: NativeEditReview? = null,
    val auxFetchedAtMs: Long = 0L,
    val editReviewFetchedAtMs: Long = 0L,
)

object LocalCachePolicy {
    const val MAX_SNAPSHOT_FILES = 15
    const val MAX_SNAPSHOT_BYTES = 20L * 1024L * 1024L
    const val MAX_SNAPSHOT_AGE_MS = 7L * 24L * 60L * 60L * 1000L

    const val MAX_MEDIA_FILES = 256
    const val MAX_MEDIA_BYTES = 48L * 1024L * 1024L
    const val MAX_MEDIA_AGE_MS = 14L * 24L * 60L * 60L * 1000L

    fun stableHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(24)
    }

    fun pruneFilesByBudget(
        files: List<CacheFileEntry>,
        maxFiles: Int,
        maxBytes: Long,
        maxAgeMs: Long,
        nowMs: Long,
    ): List<String> {
        val toDelete = mutableListOf<String>()
        val kept = mutableListOf<CacheFileEntry>()
        for (entry in files) {
            if (maxAgeMs > 0L && nowMs - entry.lastModifiedMs > maxAgeMs) {
                toDelete += entry.id
            } else {
                kept += entry
            }
        }
        kept.sortBy { it.lastModifiedMs }
        var totalBytes = kept.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        var remaining = kept.size
        var index = 0
        while (index < kept.size && (remaining > maxFiles || totalBytes > maxBytes)) {
            val victim = kept[index]
            toDelete += victim.id
            totalBytes -= victim.sizeBytes.coerceAtLeast(0L)
            remaining -= 1
            index += 1
        }
        return toDelete
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "Empty"
        val kb = bytes / 1024.0
        if (kb < 1.0) return "$bytes B"
        if (kb < 1024.0) return "${kb.toInt()} KB"
        val mb = kb / 1024.0
        return if (mb < 10.0) "%.1f MB".format(java.util.Locale.US, mb) else "${mb.toInt()} MB"
    }

    fun isSnapshotFreshForThread(
        cached: ThreadSnapshot,
        instanceId: String?,
        epoch: String?,
        thread: NativeThread?,
    ): Boolean {
        if (instanceId.isNullOrBlank() || epoch.isNullOrBlank() || thread == null) return false
        if (cached.instanceId != instanceId || cached.epoch != epoch) return false
        if (cached.isBusy) return false
        if (cached.approvals.isNotEmpty()) return false
        if (cached.subagents.any { it.isActive }) return false
        if ((thread.approvalCount ?: 0) != 0 || (thread.inputCount ?: 0) != 0) return false
        if (cached.title != thread.title) return false
        val listedSeq = thread.lastSequence ?: return false
        if (cached.lastSequence != listedSeq) return false
        if (cached.status != thread.status) return false
        if (cached.currentTurnId != thread.currentTurnId) return false
        return true
    }
}

/**
 * Two-level local cache (bounded RAM LRU + private disk cache under cacheDir/zedlink-cache).
 * Disk snapshots NEVER persist actionable approvals, rewind points, elicitations, or edit reviews.
 */
class LocalCache(context: Context) {
    private val appContext = context.applicationContext
    private val rootDir = File(appContext.cacheDir, "zedlink-cache")
    private val diskLock = Any()
    @Volatile private var clearEpoch = 0L
    private var snapshotWritesSincePrune = 0
    private var mediaWritesSincePrune = 0

    private data class MermaidPayload(val bytes: ByteArray, val bitmap: Bitmap)

    private val threadRamLock = Any()
    private val threadRamCache = object : LinkedHashMap<String, ThreadRamBundle>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ThreadRamBundle>?): Boolean =
            size > MAX_RAM_THREADS
    }

    private data class CachedList<T>(val savedAtMs: Long, val entries: List<T>, val truncated: Boolean)
    private data class CachedFilePreview(val savedAtMs: Long, val content: String, val truncated: Boolean)

    private val dirRamLock = Any()
    private val directoryRamCache = object : LinkedHashMap<String, CachedList<NativeProjectFile>>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedList<NativeProjectFile>>?): Boolean =
            size > MAX_DIR_ENTRIES
    }

    private val fileRamLock = Any()
    private val filePreviewRamCache = object : LinkedHashMap<String, CachedFilePreview>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedFilePreview>?): Boolean =
            size > MAX_FILE_ENTRIES
    }

    private val mediaRamCache = object : LruCache<String, ImagePayload>(
        ((Runtime.getRuntime().maxMemory() / 1024L) / 8L).toInt().coerceIn(8 * 1024, 28 * 1024),
    ) {
        override fun sizeOf(key: String, value: ImagePayload): Int =
            ((value.bitmap.allocationByteCount.toLong() + value.bytes.size.toLong()) / 1024L).toInt().coerceAtLeast(1)
    }

    private val mermaidRamCache = object : LruCache<String, MermaidPayload>(8 * 1024) {
        override fun sizeOf(key: String, value: MermaidPayload): Int =
            ((value.bitmap.allocationByteCount.toLong() + value.bytes.size.toLong()) / 1024L).toInt().coerceAtLeast(1)
    }

    private fun gatewayDir(gatewayId: String): File =
        File(rootDir, LocalCachePolicy.stableHash(gatewayId.lowercase()))

    private fun sessionsFile(gatewayId: String, targetId: String): File =
        File(File(gatewayDir(gatewayId), "sessions"), "${LocalCachePolicy.stableHash(targetId)}.json")

    private fun snapshotFile(gatewayId: String, targetId: String, threadId: String): File =
        File(File(gatewayDir(gatewayId), "snapshots"), "${LocalCachePolicy.stableHash("$targetId\n$threadId")}.json")

    private fun mediaFile(gatewayId: String, bucket: String, key: String, mime: String? = null): File {
        val ext = when (mime) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }
        return File(
            File(File(gatewayDir(gatewayId), "media"), LocalCachePolicy.stableHash(bucket)),
            "${LocalCachePolicy.stableHash(key)}.$ext",
        )
    }

    private fun findMediaFile(gatewayId: String, bucket: String, key: String): File? {
        val dir = File(File(gatewayDir(gatewayId), "media"), LocalCachePolicy.stableHash(bucket))
        if (!dir.isDirectory) return null
        val hash = LocalCachePolicy.stableHash(key)
        return listOf("png", "webp", "jpg").map { File(dir, "$hash.$it") }.firstOrNull { it.isFile && it.length() > 0L }
    }

    private fun mermaidFile(gatewayId: String, key: String): File =
        File(File(File(gatewayDir(gatewayId), "media"), "mermaid"), "${LocalCachePolicy.stableHash(key)}.png")

    private fun threadRamKey(gatewayId: String?, targetId: String?, threadId: String): String =
        "${gatewayId.orEmpty().lowercase()}\n${targetId.orEmpty()}\n$threadId"

    private fun writeAtomically(target: File, bytes: ByteArray, expectedEpoch: Long): Boolean {
        synchronized(diskLock) {
            if (clearEpoch != expectedEpoch) return false
            val parent = target.parentFile ?: return false
            parent.mkdirs()
            if (!parent.isDirectory) return false
            val tmp = File(parent, "${target.name}.${System.nanoTime()}.tmp")
            return runCatching {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                true
            }.onFailure {
                runCatching { tmp.delete() }
            }.getOrDefault(false)
        }
    }

    // ---- RAM Thread bundles ----

    fun getThreadRam(gatewayId: String?, targetId: String?, threadId: String): ThreadRamBundle? {
        if (gatewayId.isNullOrBlank() || targetId.isNullOrBlank() || threadId.isBlank()) return null
        val key = threadRamKey(gatewayId, targetId, threadId)
        synchronized(threadRamLock) { return threadRamCache[key] }
    }

    fun putThreadRam(gatewayId: String?, targetId: String?, bundle: ThreadRamBundle) {
        if (gatewayId.isNullOrBlank() || targetId.isNullOrBlank() || bundle.snapshot.threadId.isBlank()) return
        val key = threadRamKey(gatewayId, targetId, bundle.snapshot.threadId)
        synchronized(threadRamLock) { threadRamCache[key] = bundle }
    }

    // ---- Disk Sessions ----

    fun saveSessions(
        gatewayId: String,
        targetId: String,
        instanceId: String?,
        epoch: String?,
        threads: List<NativeThread>,
    ) {
        if (gatewayId.isBlank() || targetId.isBlank()) return
        val arr = JSONArray()
        for (thread in threads) {
            arr.put(
                JSONObject()
                    .put("id", thread.id)
                    .put("title", thread.title)
                    .put("status", thread.status)
                    .apply {
                        thread.currentTurnId?.let { put("current_turn_id", it) }
                        put("agent_name", thread.agentName)
                        put("retrying", thread.retrying)
                        put("failed", thread.failed)
                        put("is_external_acp", thread.isExternalAcp)
                        thread.projectName?.let { put("project_name", it) }
                        thread.projectRoot?.let { put("project_root", it) }
                        thread.workspaceId?.let { put("workspace_id", it) }
                        thread.updatedAtMs?.let { put("updated_at_ms", it) }
                        thread.lastSequence?.let { put("last_sequence", it) }
                        thread.lastActivityMs?.let { put("last_activity_ms", it) }
                        thread.runningObservedMs?.let { put("running_observed_ms", it) }
                    },
            )
        }
        val payload = JSONObject()
            .put("gateway_id", gatewayId)
            .put("target_id", targetId)
            .apply {
                instanceId?.let { put("instance_id", it) }
                epoch?.let { put("epoch", it) }
            }
            .put("saved_at_ms", System.currentTimeMillis())
            .put("threads", arr)
        val epoch = clearEpoch
        writeAtomically(sessionsFile(gatewayId, targetId), payload.toString().toByteArray(Charsets.UTF_8), epoch)
    }

    fun loadSessions(gatewayId: String, targetId: String): CachedSessions? {
        if (gatewayId.isBlank() || targetId.isBlank()) return null
        val file = sessionsFile(gatewayId, targetId)
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("saved_at_ms", 0L)
            if (savedAt > 0L && System.currentTimeMillis() - savedAt > LocalCachePolicy.MAX_SNAPSHOT_AGE_MS) {
                runCatching { file.delete() }
                return null
            }
            val arr = root.optJSONArray("threads") ?: return null
            val threads = (0 until arr.length()).mapNotNull { i ->
                val row = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = row.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                NativeThread(
                    id = id,
                    title = row.optString("title", "Untitled Agent thread"),
                    status = row.optString("status", "Unknown"),
                    currentTurnId = if (row.has("current_turn_id") && !row.isNull("current_turn_id")) row.optInt("current_turn_id") else null,
                    agentName = row.optString("agent_name", "Zed Agent"),
                    retrying = row.optBoolean("retrying", false),
                    failed = row.optBoolean("failed", false),
                    approvalCount = null,
                    inputCount = null,
                    isExternalAcp = row.optBoolean("is_external_acp", false),
                    projectName = row.optString("project_name").takeIf { it.isNotBlank() && it != "null" },
                    projectRoot = row.optString("project_root").takeIf { it.isNotBlank() && it != "null" },
                    workspaceId = row.optString("workspace_id").takeIf { it.isNotBlank() && it != "null" },
                    updatedAtMs = if (row.has("updated_at_ms") && !row.isNull("updated_at_ms")) row.optLong("updated_at_ms") else null,
                    lastSequence = if (row.has("last_sequence") && !row.isNull("last_sequence")) row.optInt("last_sequence") else null,
                    lastActivityMs = if (row.has("last_activity_ms") && !row.isNull("last_activity_ms")) row.optLong("last_activity_ms") else null,
                    runningObservedMs = if (row.has("running_observed_ms") && !row.isNull("running_observed_ms")) row.optLong("running_observed_ms") else null,
                )
            }
            CachedSessions(
                gatewayId = root.optString("gateway_id", gatewayId),
                targetId = root.optString("target_id", targetId),
                instanceId = root.optString("instance_id").takeIf { it.isNotBlank() && it != "null" },
                epoch = root.optString("epoch").takeIf { it.isNotBlank() && it != "null" },
                savedAtMs = savedAt,
                threads = threads,
            )
        }.getOrNull()
    }

    // ---- Disk Thread Snapshots ----

    fun saveSnapshotDisk(gatewayId: String, targetId: String, snapshot: ThreadSnapshot): Boolean {
        if (gatewayId.isBlank() || targetId.isBlank() || snapshot.threadId.isBlank()) return false
        val entriesArr = JSONArray()
        snapshot.entries.forEach { entriesArr.put(it) }
        val activityArr = JSONArray()
        snapshot.activityEntries.forEach { activityArr.put(it) }
        val metaArr = JSONArray()
        snapshot.entryMeta.forEach { meta ->
            if (meta == null) {
                metaArr.put(JSONObject.NULL)
            } else {
                val ids = JSONArray()
                meta.imageIds.forEach { ids.put(it) }
                metaArr.put(
                    JSONObject()
                        .put("kind", meta.kind)
                        .apply {
                            meta.callId?.let { put("call_id", it) }
                            meta.elicitationId?.let { put("elicitation_id", it) }
                            if (ids.length() > 0) put("image_ids", ids)
                        },
                )
            }
        }
        val subagentsArr = JSONArray()
        snapshot.subagents.forEach { child ->
            val childEntries = JSONArray()
            child.entries.forEach { childEntries.put(it) }
            subagentsArr.put(
                JSONObject()
                    .put("id", child.id)
                    .put("title", child.title)
                    .put("status", child.status)
                    .apply { child.currentTurnId?.let { put("current_turn_id", it) } }
                    .put("entries", childEntries)
                    .put("entry_start_index", child.entryStartIndex)
                    .put("total_entries", child.totalEntries)
                    .put("entries_truncated", child.entriesTruncated),
            )
        }
        val payload = JSONObject()
            .put("thread_id", snapshot.threadId)
            .put("title", snapshot.title)
            .put("status", snapshot.status)
            .apply { snapshot.currentTurnId?.let { put("current_turn_id", it) } }
            .put("instance_id", snapshot.instanceId)
            .put("epoch", snapshot.epoch)
            .put("last_sequence", snapshot.lastSequence)
            .put("entries", entriesArr)
            .put("entry_start_index", snapshot.entryStartIndex)
            .put("total_entries", snapshot.totalEntries)
            .put("has_older_entries", snapshot.hasOlderEntries)
            .put("activity_entries", activityArr)
            .put("truncated", snapshot.truncated)
            .put("activity_truncated", snapshot.activityTruncated)
            .put("subagents", subagentsArr)
            .put("entry_meta", metaArr)
            .apply {
                snapshot.agentError?.let { err ->
                    put(
                        "agent_error",
                        JSONObject()
                            .put("kind", err.kind)
                            .put("title", err.title)
                            .put("message", err.message)
                            .put("retrying", err.retrying),
                    )
                }
                snapshot.activityPhase?.let { put("activity_phase", it) }
                snapshot.runningObservedMs?.let { put("running_observed_ms", it) }
                snapshot.contextUsage?.let { usage ->
                    put(
                        "context_usage",
                        JSONObject()
                            .put("used_tokens", usage.usedTokens)
                            .put("max_tokens", usage.maxTokens)
                            .apply {
                                usage.inputTokens?.let { put("input_tokens", it) }
                                usage.outputTokens?.let { put("output_tokens", it) }
                            },
                    )
                }
            }
            .put("saved_at_ms", System.currentTimeMillis())

        val target = snapshotFile(gatewayId, targetId, snapshot.threadId)
        val encoded = payload.toString().toByteArray(Charsets.UTF_8)
        if (encoded.size > 4 * 1024 * 1024) return false
        val epoch = clearEpoch
        val ok = writeAtomically(target, encoded, epoch)
        if (ok) {
            synchronized(diskLock) {
                if (clearEpoch == epoch) {
                    snapshotWritesSincePrune++
                    if (snapshotWritesSincePrune >= 5) {
                        snapshotWritesSincePrune = 0
                        pruneSnapshotsLocked()
                    }
                }
            }
        }
        return ok
    }

    fun loadSnapshotDisk(gatewayId: String, targetId: String, threadId: String): ThreadSnapshot? {
        if (gatewayId.isBlank() || targetId.isBlank() || threadId.isBlank()) return null
        val file = snapshotFile(gatewayId, targetId, threadId)
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("saved_at_ms", 0L)
            if (savedAt > 0L && System.currentTimeMillis() - savedAt > LocalCachePolicy.MAX_SNAPSHOT_AGE_MS) {
                runCatching { file.delete() }
                return null
            }
            val loadedThreadId = root.optString("thread_id")
            if (loadedThreadId != threadId) return null
            val entriesArr = root.optJSONArray("entries") ?: return null
            val entries = (0 until entriesArr.length()).map { entriesArr.optString(it) }
            val activityArr = root.optJSONArray("activity_entries")
            val activity = if (activityArr == null) emptyList() else (0 until activityArr.length()).map { activityArr.optString(it) }
            val meta = NativeEntryMeta.page(root.optJSONArray("entry_meta"), entries.size)
            val subArr = root.optJSONArray("subagents")
            val subagents = if (subArr == null) emptyList() else (0 until subArr.length()).mapNotNull { i ->
                val row = subArr.optJSONObject(i) ?: return@mapNotNull null
                val sid = row.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val se = row.optJSONArray("entries")
                NativeSubagent(
                    id = sid,
                    title = row.optString("title", "Parallel agent"),
                    status = row.optString("status", "Unknown"),
                    currentTurnId = if (row.has("current_turn_id") && !row.isNull("current_turn_id")) row.optInt("current_turn_id") else null,
                    entries = if (se == null) emptyList() else (0 until se.length()).map { se.optString(it) },
                    entryStartIndex = row.optInt("entry_start_index", 0),
                    totalEntries = row.optInt("total_entries", 0),
                    entriesTruncated = row.optBoolean("entries_truncated", false),
                )
            }
            val errObj = root.optJSONObject("agent_error")
            val agentError = errObj?.let {
                NativeAgentError(
                    kind = it.optString("kind", "agent_error"),
                    title = it.optString("title", "Agent request failed"),
                    message = it.optString("message", ""),
                    retrying = it.optBoolean("retrying", false),
                )
            }
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            // Never restore actionable approvals or rewind points from disk cache.
            ThreadSnapshot(
                threadId = loadedThreadId,
                title = root.optString("title", "Untitled Agent thread"),
                status = root.optString("status", "Unknown"),
                currentTurnId = if (root.has("current_turn_id") && !root.isNull("current_turn_id")) root.optInt("current_turn_id") else null,
                instanceId = root.optString("instance_id"),
                epoch = root.optString("epoch"),
                lastSequence = root.optInt("last_sequence", 0),
                entries = entries,
                entryStartIndex = root.optInt("entry_start_index", 0),
                totalEntries = root.optInt("total_entries", entries.size),
                hasOlderEntries = root.optBoolean("has_older_entries", false),
                activityEntries = activity,
                truncated = root.optBoolean("truncated", false),
                activityTruncated = root.optBoolean("activity_truncated", false),
                approvals = emptyList(),
                rewindPoints = emptyList(),
                subagents = subagents,
                agentError = agentError,
                entryMeta = meta,
                activityPhase = root.optString("activity_phase").takeIf { it.isNotBlank() && it != "null" },
                runningObservedMs = if (root.has("running_observed_ms") && !root.isNull("running_observed_ms")) root.optLong("running_observed_ms") else null,
                contextUsage = ContextUsage.decode(root.optJSONObject("context_usage")),
            )
        }.getOrNull()
    }

    private fun pruneSnapshotsLocked() {
        val all = collectFiles { dir -> dir.name == "snapshots" }
        val victims = LocalCachePolicy.pruneFilesByBudget(
            files = all.map { CacheFileEntry(it.absolutePath, it.length(), it.lastModified()) },
            maxFiles = LocalCachePolicy.MAX_SNAPSHOT_FILES,
            maxBytes = LocalCachePolicy.MAX_SNAPSHOT_BYTES,
            maxAgeMs = LocalCachePolicy.MAX_SNAPSHOT_AGE_MS,
            nowMs = System.currentTimeMillis(),
        )
        victims.forEach { path -> runCatching { File(path).delete() } }
    }

    // ---- Images & Mermaid ----

    internal fun peekImageRam(key: String): ImagePayload? = mediaRamCache.get(key)

    internal fun putImageRamOnly(key: String, payload: ImagePayload) {
        mediaRamCache.put(key, payload)
    }

    internal fun loadImageDisk(gatewayId: String, bucket: String, key: String): ImagePayload? {
        mediaRamCache.get(key)?.let { return it }
        val file = synchronized(diskLock) { findMediaFile(gatewayId, bucket, key) } ?: return null
        return runCatching {
            val bytes = synchronized(diskLock) { if (file.isFile) file.readBytes() else return null }
            val mime = when (file.extension.lowercase()) {
                "png" -> "image/png"
                "webp" -> "image/webp"
                else -> "image/jpeg"
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192 ||
                bounds.outWidth.toLong() * bounds.outHeight.toLong() > 16_000_000L
            ) {
                synchronized(diskLock) { runCatching { file.delete() } }
                return null
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            synchronized(diskLock) { runCatching { file.setLastModified(System.currentTimeMillis()) } }
            ImagePayload(bytes, mime, bitmap).also { mediaRamCache.put(key, it) }
        }.getOrNull()
    }

    internal fun putImage(gatewayId: String, bucket: String, key: String, payload: ImagePayload) {
        mediaRamCache.put(key, payload)
        if (gatewayId.isBlank() || payload.bytes.size > 2 * 1024 * 1024) return
        val epoch = clearEpoch
        val ok = writeAtomically(mediaFile(gatewayId, bucket, key, payload.mime), payload.bytes, epoch)
        if (ok) {
            synchronized(diskLock) {
                if (clearEpoch == epoch) {
                    mediaWritesSincePrune++
                    if (mediaWritesSincePrune >= 5) {
                        mediaWritesSincePrune = 0
                        pruneMediaLocked()
                    }
                }
            }
        }
    }

    fun peekMermaidBitmap(key: String): Bitmap? = mermaidRamCache.get(key)?.bitmap

    fun loadMermaidDiskBitmap(gatewayId: String, key: String): Bitmap? {
        mermaidRamCache.get(key)?.let { return it.bitmap }
        val file = mermaidFile(gatewayId, key)
        val bytes = synchronized(diskLock) {
            if (!file.isFile || file.length() !in 24L..(700L * 1024L)) return null
            runCatching { file.readBytes() }.getOrNull()
        } ?: return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096) {
                synchronized(diskLock) { runCatching { file.delete() } }
                return null
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            synchronized(diskLock) { runCatching { file.setLastModified(System.currentTimeMillis()) } }
            mermaidRamCache.put(key, MermaidPayload(bytes, bitmap))
            bitmap
        }.getOrNull()
    }

    fun putMermaid(gatewayId: String, key: String, bytes: ByteArray, bitmap: Bitmap) {
        mermaidRamCache.put(key, MermaidPayload(bytes, bitmap))
        if (gatewayId.isBlank() || bytes.size !in 24..(700 * 1024)) return
        val epoch = clearEpoch
        val ok = writeAtomically(mermaidFile(gatewayId, key), bytes, epoch)
        if (ok) {
            synchronized(diskLock) {
                if (clearEpoch == epoch) {
                    mediaWritesSincePrune++
                    if (mediaWritesSincePrune >= 5) {
                        mediaWritesSincePrune = 0
                        pruneMediaLocked()
                    }
                }
            }
        }
    }

    private fun pruneMediaLocked() {
        val all = collectFiles { dir -> dir.name == "media" || dir.parentFile?.name == "media" }
        val victims = LocalCachePolicy.pruneFilesByBudget(
            files = all.map { CacheFileEntry(it.absolutePath, it.length(), it.lastModified()) },
            maxFiles = LocalCachePolicy.MAX_MEDIA_FILES,
            maxBytes = LocalCachePolicy.MAX_MEDIA_BYTES,
            maxAgeMs = LocalCachePolicy.MAX_MEDIA_AGE_MS,
            nowMs = System.currentTimeMillis(),
        )
        victims.forEach { path -> runCatching { File(path).delete() } }
    }

    // ---- Project Directories & File Previews (RAM only, TTL 60s) ----

    fun getDirectory(scopeKey: String, path: String, maxAgeMs: Long = 60_000L): Pair<List<NativeProjectFile>, Boolean>? {
        val key = "$scopeKey\n$path"
        val entry = synchronized(dirRamLock) { directoryRamCache[key] } ?: return null
        if (System.currentTimeMillis() - entry.savedAtMs > maxAgeMs) {
            synchronized(dirRamLock) { directoryRamCache.remove(key) }
            return null
        }
        return entry.entries to entry.truncated
    }

    fun putDirectory(scopeKey: String, path: String, entries: List<NativeProjectFile>, truncated: Boolean) {
        val key = "$scopeKey\n$path"
        synchronized(dirRamLock) { directoryRamCache[key] = CachedList(System.currentTimeMillis(), entries, truncated) }
    }

    fun getFilePreview(scopeKey: String, path: String, maxAgeMs: Long = 60_000L): Pair<String, Boolean>? {
        val key = "$scopeKey\n$path"
        val entry = synchronized(fileRamLock) { filePreviewRamCache[key] } ?: return null
        if (System.currentTimeMillis() - entry.savedAtMs > maxAgeMs) {
            synchronized(fileRamLock) { filePreviewRamCache.remove(key) }
            return null
        }
        return entry.content to entry.truncated
    }

    fun putFilePreview(scopeKey: String, path: String, content: String, truncated: Boolean) {
        if (content.length > 300_000) return
        val key = "$scopeKey\n$path"
        synchronized(fileRamLock) { filePreviewRamCache[key] = CachedFilePreview(System.currentTimeMillis(), content, truncated) }
    }

    fun invalidateProjectCaches(gatewayId: String?, targetId: String?, threadId: String?) {
        val gwPrefix = "${gatewayId.orEmpty()}|"
        val scopePrefix = if (targetId.isNullOrBlank()) gwPrefix else "${gatewayId.orEmpty()}|$targetId|"
        val threadNeedle = threadId.orEmpty()
        synchronized(dirRamLock) {
            directoryRamCache.keys.removeAll { it.startsWith(scopePrefix) && (threadNeedle.isEmpty() || it.contains("|$threadNeedle|") || it.contains("|$threadNeedle\n")) }
        }
        synchronized(fileRamLock) {
            filePreviewRamCache.keys.removeAll { it.startsWith(scopePrefix) && (threadNeedle.isEmpty() || it.contains("|$threadNeedle|") || it.contains("|$threadNeedle\n")) }
        }
        val mediaGwPrefix = "${gatewayId.orEmpty().lowercase()}|"
        val mediaKeys = mediaRamCache.snapshot().keys
        for (key in mediaKeys) {
            if (key.startsWith(mediaGwPrefix) &&
                key.contains("|project.image|") &&
                (targetId.isNullOrBlank() || key.startsWith("$mediaGwPrefix$targetId|")) &&
                (threadNeedle.isEmpty() || key.contains("|$threadNeedle|"))
            ) {
                mediaRamCache.remove(key)
            }
        }
    }

    // ---- Cleanup & Sizing ----

    fun clearThreadRam(gatewayId: String?, targetId: String?, threadId: String?) {
        if (gatewayId.isNullOrBlank() || threadId.isNullOrBlank()) return
        clearEpoch++
        val gwLower = gatewayId.lowercase()
        synchronized(threadRamLock) {
            val prefix = "$gwLower\n"
            threadRamCache.keys.removeAll { it.startsWith(prefix) && it.endsWith("\n$threadId") }
        }
        val mediaPrefix = "$gwLower|"
        mediaRamCache.snapshot().keys.forEach { key ->
            if (key.startsWith(mediaPrefix) && key.contains("|$threadId|")) {
                mediaRamCache.remove(key)
            }
        }
        invalidateProjectCaches(gatewayId, targetId, threadId)
        MarkdownDocument.clearCache()
        NativeEntry.clearCache()
    }

    fun clearThreadDisk(gatewayId: String?, targetId: String?, threadId: String?) {
        if (gatewayId.isNullOrBlank() || threadId.isNullOrBlank()) return
        synchronized(diskLock) {
            if (!targetId.isNullOrBlank()) {
                runCatching { snapshotFile(gatewayId, targetId, threadId).delete() }
            } else {
                val dir = File(gatewayDir(gatewayId), "snapshots")
                if (dir.isDirectory) dir.listFiles()?.forEach { file ->
                    val matches = runCatching { JSONObject(file.readText(Charsets.UTF_8)).optString("thread_id") == threadId }.getOrDefault(false)
                    if (matches) runCatching { file.delete() }
                }
            }
            runCatching { File(File(gatewayDir(gatewayId), "media"), LocalCachePolicy.stableHash(threadId)).deleteRecursively() }
        }
    }

    fun clearGatewayRam(gatewayId: String?) {
        if (gatewayId.isNullOrBlank()) return
        clearEpoch++
        val gwLower = gatewayId.lowercase()
        val prefix = "$gwLower\n"
        synchronized(threadRamLock) {
            threadRamCache.keys.removeAll { it.startsWith(prefix) }
        }
        val mediaPrefix = "$gwLower|"
        mediaRamCache.snapshot().keys.forEach { key ->
            if (key.startsWith(mediaPrefix)) mediaRamCache.remove(key)
        }
        synchronized(dirRamLock) { directoryRamCache.clear() }
        synchronized(fileRamLock) { filePreviewRamCache.clear() }
        mermaidRamCache.evictAll()
        MarkdownDocument.clearCache()
        NativeEntry.clearCache()
    }

    fun clearGatewayDisk(gatewayId: String?) {
        if (gatewayId.isNullOrBlank()) return
        synchronized(diskLock) {
            runCatching { gatewayDir(gatewayId).deleteRecursively() }
        }
    }

    fun clearAll() {
        clearEpoch++
        synchronized(threadRamLock) { threadRamCache.clear() }
        synchronized(dirRamLock) { directoryRamCache.clear() }
        synchronized(fileRamLock) { filePreviewRamCache.clear() }
        mediaRamCache.evictAll()
        mermaidRamCache.evictAll()
        MarkdownDocument.clearCache()
        NativeEntry.clearCache()
        synchronized(diskLock) {
            runCatching { rootDir.deleteRecursively() }
            runCatching { File(appContext.cacheDir, "shared-images").deleteRecursively() }
        }
    }

    fun diskSizeBytes(): Long = synchronized(diskLock) {
        if (!rootDir.isDirectory) return 0L
        var total = 0L
        rootDir.walkTopDown().forEach { file ->
            if (file.isFile) total += file.length()
        }
        total
    }

    private fun collectFiles(matchParent: (File) -> Boolean): List<File> {
        if (!rootDir.isDirectory) return emptyList()
        return rootDir.walkTopDown().filter { file ->
            file.isFile && !file.name.endsWith(".tmp") && file.parentFile?.let(matchParent) == true
        }.toList()
    }

    companion object {
        private const val MAX_RAM_THREADS = 15
        private const val MAX_DIR_ENTRIES = 40
        private const val MAX_FILE_ENTRIES = 16
    }
}
