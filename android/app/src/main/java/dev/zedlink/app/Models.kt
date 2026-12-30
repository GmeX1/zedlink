package dev.zedlink.app

data class ConnectionProfile(
    val name: String,
    val endpoint: String,
    val gatewayId: String,
    val id: String = java.util.UUID.randomUUID().toString(),
    val route: String = "Private HTTPS",
    val lanTlsSha256: String? = null,
    val lanPort: Int? = null,
    val lanMdnsHost: String? = null,
)

data class LanRouteHint(
    val port: Int,
    val tlsSha256: String,
    val mdnsHost: String?,
)

data class GatewayDiscovery(
    val gatewayId: String,
    val lan: LanRouteHint? = null,
)

data class ZedTarget(val id: String, val label: String, val available: Boolean)
data class AgentOption(val id: String, val name: String, val kind: String)
data class WorkspaceOption(val workspaceId: String, val projectName: String, val projectRoot: String)
data class HistoryThread(
    val id: String,
    val title: String,
    val updatedAtMs: Long?,
    val projectName: String?,
    val projectRoot: String?,
    val workspaceOpen: Boolean,
)

data class NativeThread(
    val id: String,
    val title: String,
    val status: String,
    val currentTurnId: Int?,
    val agentName: String = "Zed Agent", val retrying: Boolean = false, val failed: Boolean = false,
    val approvalCount: Int? = null, val inputCount: Int? = null,
    val isExternalAcp: Boolean = false,
    val projectName: String? = null,
    val projectRoot: String? = null,
    val workspaceId: String? = null,
    val updatedAtMs: Long? = null,
    val lastSequence: Int? = null,
    val lastActivityMs: Long? = null,
    val runningObservedMs: Long? = null,
    val runningObservedAtMs: Long? = null,
)

/**
 * Returns true only when a background session had a meaningful activity change.
 * Ignores sub-5s updatedAtMs clock jitter (from Instant::elapsed arithmetic),
 * null<->0 count transitions when leaving a thread, and resolved approvals/inputs.
 */
fun hasNewSessionActivity(previous: NativeThread, current: NativeThread): Boolean {
    if (previous.status != current.status) return true
    if (previous.currentTurnId != current.currentTurnId) return true
    if (previous.lastSequence != null && current.lastSequence != null &&
        current.lastSequence > previous.lastSequence
    ) {
        return true
    }
    if ((current.approvalCount ?: 0) > (previous.approvalCount ?: 0)) return true
    if ((current.inputCount ?: 0) > (previous.inputCount ?: 0)) return true
    if (!previous.failed && current.failed) return true
    if (previous.updatedAtMs != null && current.updatedAtMs != null &&
        current.updatedAtMs - previous.updatedAtMs > 5_000L
    ) {
        return true
    }
    return false
}

/**
 * Right after closing a thread, ignore pure updatedAtMs jitter, but still surface
 * real transitions (such as Generating -> Idle, a newer sequence, or new approvals/inputs).
 */
fun hasAuthoritativeProgressAfterClose(previous: NativeThread, current: NativeThread): Boolean {
    if (previous.status != current.status) return true
    if (previous.currentTurnId != current.currentTurnId) return true
    if (previous.lastSequence != null && current.lastSequence != null &&
        current.lastSequence > previous.lastSequence
    ) {
        return true
    }
    if ((current.approvalCount ?: 0) > (previous.approvalCount ?: 0)) return true
    if ((current.inputCount ?: 0) > (previous.inputCount ?: 0)) return true
    if (!previous.failed && current.failed) return true
    return false
}

fun formatRelativeTime(timestampMs: Long?, nowMs: Long = System.currentTimeMillis()): String? {
    if (timestampMs == null || timestampMs <= 0L) return null
    val diffSec = ((nowMs - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "just now"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86400L -> "${diffSec / 3600L}h ago"
        diffSec < 86400L * 30L -> "${diffSec / 86400L}d ago"
        else -> "${diffSec / (86400L * 30L)}mo ago"
    }
}

fun formatElapsedDuration(durationMs: Long?): String? {
    if (durationMs == null || durationMs < 0L) return null
    val totalSec = durationMs / 1000L
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

enum class SessionActivity(val label: String) {
    APPROVAL("Approval needed"), INPUT("Input needed"), FAILED("Request failed"),
    RETRYING("Retrying"), GENERATING("Generating"), READY("Ready"), UNKNOWN("Unknown");
    val attention get() = this in listOf(APPROVAL, INPUT, FAILED)
    val running get() = this in listOf(RETRYING, GENERATING)
    val group get() = if (attention) "Needs attention" else if (running) "Running" else "Ready & other"
    companion object {
        fun from(thread: NativeThread) = when {
            (thread.approvalCount ?: 0) > 0 -> APPROVAL
            (thread.inputCount ?: 0) > 0 -> INPUT
            thread.retrying -> RETRYING
            thread.status == "Idle" && thread.failed -> FAILED
            thread.status == "Generating" -> GENERATING
            thread.status == "Idle" -> READY
            else -> UNKNOWN
        }
    }
}

data class NativeCommand(
    val name: String,
    val description: String,
    val category: String,
    val requiresArgument: Boolean,
    val inputHint: String? = null, val execution: String = "prompt",
    val confirmation: String? = null, val warning: String? = null,
)

data class NativeApproval(
    val id: String,
    val turnId: Int?,
    val toolName: String,
    val display: String,
    val rawInput: String?,
    val detailsTruncated: Boolean,
    val subagentId: String?,
    val authorizationKind: String,
    val decisions: List<NativeApprovalDecision>,
)

data class NativeApprovalDecision(
    val optionId: String,
    val label: String,
    val optionKind: String,
    val choiceIndex: Int?,
    val selectedPatternIndices: List<Int>,
    val action: String?,
) {
    val isRejecting: Boolean get() = optionKind.startsWith("reject")
    val displayLabel: String get() = action?.let { "${if (it == "allow") "Allow" else "Deny"} · $label" } ?: label
}

data class NativeElicitationField(
    val id: String, val title: String, val type: String, val required: Boolean, val choices: List<String>,
    val defaultValue: String? = null, val defaultArray: List<String>? = null,
    val minimum: Double? = null, val maximum: Double? = null,
    val minLength: Int? = null, val maxLength: Int? = null,
)
data class NativeElicitation(
    val id: String, val message: String, val url: String?, val fields: List<NativeElicitationField>,
)
data class NativeQueueEntry(val id: Int, val preview: String, val steer: Boolean, val text: String = preview)
data class NativeEditReview(
    val changedFiles: Int, val linesAdded: Int, val linesRemoved: Int,
    val threadId: String, val instanceId: String, val epoch: String, val sequence: Int,
) {
    fun matches(snapshot: ThreadSnapshot?) = snapshot != null && snapshot.threadId == threadId &&
        snapshot.instanceId == instanceId && snapshot.epoch == epoch && snapshot.lastSequence == sequence
    val summary get() = "$changedFiles ${if (changedFiles == 1) "file" else "files"} · +$linesAdded −$linesRemoved"
}
data class NativeModelOption(val id: String, val modelId: String, val providerId: String, val name: String)
data class NativeAgentProfile(val id: String, val name: String)
data class NativeThinkingEffort(val id: String, val name: String, val isDefault: Boolean = false)
data class AcpConfigChoice(val value: String, val label: String, val group: String? = null)
data class AcpConfigOption(
    val id: String,
    val label: String,
    val kind: String, // "select", "boolean", "mode"
    val currentValue: String? = null,
    val currentBool: Boolean? = null,
    val readOnly: Boolean = false,
    val choices: List<AcpConfigChoice> = emptyList(),
)
data class NativeThreadSettings(
    val modelId: String?, val providerId: String?, val models: List<NativeModelOption>,
    val usedTokens: Int?, val maxTokens: Int?,
    val profileId: String? = null, val profiles: List<NativeAgentProfile> = emptyList(),
    val thinkingEnabled: Boolean? = null, val thinkingSupported: Boolean = false, val thinkingCanDisable: Boolean = false,
    val thinkingEffort: String? = null,
    val thinkingEfforts: List<NativeThinkingEffort> = emptyList(),
    val configurationOwner: String = "native",
    val editable: Boolean = true,
    val acpConfigOptions: List<AcpConfigOption> = emptyList(),
    val acpActiveModelLabel: String? = null,
    val acpEffortLabel: String? = null,
)
data class NativeRewindPoint(val id: String, val entryIndex: Int, val entriesRemoved: Int)
data class NativeSubagent(val id: String, val title: String, val status: String, val currentTurnId: Int?, val entries: List<String>,
    val entryStartIndex: Int = 0, val totalEntries: Int = 0, val entriesTruncated: Boolean = false) {
    val isActive: Boolean get() = currentTurnId != null || status.lowercase() in listOf("pending", "running", "inprogress", "in progress", "waiting", "generating")
}
data class NativeProjectFile(val id: String, val kind: String, val size: Int?)
data class NativeChange(val id: String, val status: String, val staging: String)
data class NativeEntryMeta(
    val kind: String,
    val callId: String?,
    val elicitationId: String?,
    val imageIds: List<String> = emptyList(),
) {
    companion object {
        fun page(value: org.json.JSONArray?, count: Int): List<NativeEntryMeta?> {
            if (value == null || value.length() != count) return List(count) { null }
            return (0 until count).map { index ->
                value.optJSONObject(index)?.let { row ->
                    NativeEntryMeta(
                        row.optString("kind"),
                        row.optString("call_id").takeIf(String::isNotBlank),
                        row.optString("elicitation_id").takeIf(String::isNotBlank),
                        row.optJSONArray("image_ids")?.let { ids ->
                            (0 until ids.length()).mapNotNull { ids.opt(it) as? String }
                                .filter { it.toULongOrNull() != null }
                                .distinct()
                        }.orEmpty(),
                    )
                }
            }
        }
    }
}
data class PromptImageAttachment(val id: String = java.util.UUID.randomUUID().toString(), val name: String, val mimeType: String, val data: ByteArray)

data class NativeAgentError(val kind: String, val title: String, val message: String, val retrying: Boolean) {
    companion object {
        fun decode(snapshot: org.json.JSONObject): NativeAgentError? {
            val error = snapshot.optJSONObject("agent_error")
            if (error != null && error.opt("title") is String && error.opt("message") is String) {
                return NativeAgentError(error.optString("kind", "agent_error"), error.getString("title"),
                    error.getString("message"), error.optBoolean("retrying"))
            }
            return if (snapshot.optBoolean("had_error")) NativeAgentError("agent_error", "Agent request failed",
                "The last native Zed Agent turn failed. Open desktop Zed for additional details.", false) else null
        }
    }
}

data class ContextUsage(
    val usedTokens: Long,
    val maxTokens: Long,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
) {
    val valid: Boolean get() = maxTokens > 0L && usedTokens >= 0L
    val ratio: Float get() = if (maxTokens > 0L) (usedTokens.toFloat() / maxTokens.toFloat()).coerceAtLeast(0f) else 0f
    val percent: Int get() = kotlin.math.round(ratio * 100f).toInt().coerceAtLeast(0)
    val isWarning: Boolean get() = valid && ratio >= 0.85f
    val isExceeded: Boolean get() = valid && usedTokens >= maxTokens
    val remainingTokens: Long get() = (maxTokens - usedTokens).coerceAtLeast(0L)

    companion object {
        fun decode(obj: org.json.JSONObject?): ContextUsage? {
            if (obj == null) return null
            val max = obj.optLong("max_tokens", -1L)
            val used = obj.optLong("used_tokens", -1L)
            if (max <= 0L || used < 0L) return null
            val input = if (obj.has("input_tokens") && !obj.isNull("input_tokens")) {
                obj.optLong("input_tokens", -1L).takeIf { it >= 0L }
            } else null
            val output = if (obj.has("output_tokens") && !obj.isNull("output_tokens")) {
                obj.optLong("output_tokens", -1L).takeIf { it >= 0L }
            } else null
            return ContextUsage(used, max, input, output)
        }

        fun fromSettings(settings: NativeThreadSettings?): ContextUsage? {
            val used = settings?.usedTokens ?: return null
            val max = settings.maxTokens ?: return null
            if (max <= 0 || used < 0) return null
            return ContextUsage(used.toLong(), max.toLong())
        }
    }
}

fun formatTokenCount(tokens: Long): String {
    if (tokens < 1_000L) return tokens.toString()
    if (tokens < 1_000_000L) {
        val k = tokens / 1_000.0
        val rounded = kotlin.math.round(k * 10.0) / 10.0
        if (rounded >= 1_000.0) return "1M"
        return if (rounded % 1.0 == 0.0) "${rounded.toLong()}k" else String.format(java.util.Locale.US, "%.1fk", rounded)
    }
    val m = tokens / 1_000_000.0
    val rounded = kotlin.math.round(m * 10.0) / 10.0
    return if (rounded % 1.0 == 0.0) "${rounded.toLong()}M" else String.format(java.util.Locale.US, "%.1fM", rounded)
}

data class ThreadSnapshot(
    val threadId: String,
    val title: String,
    val status: String,
    val currentTurnId: Int?,
    val instanceId: String,
    val epoch: String,
    val lastSequence: Int,
    val entries: List<String>,
    val entryStartIndex: Int,
    val totalEntries: Int,
    val hasOlderEntries: Boolean,
    val activityEntries: List<String>,
    val truncated: Boolean,
    val activityTruncated: Boolean,
    val approvals: List<NativeApproval>,
    val rewindPoints: List<NativeRewindPoint>,
    val subagents: List<NativeSubagent>,
    val agentError: NativeAgentError? = null,
    val entryMeta: List<NativeEntryMeta?> = emptyList(),
    val activityPhase: String? = null,
    val draftText: String? = null,
    val draftRevision: Long? = null,
    val draftHasMentions: Boolean = false,
    val runningObservedMs: Long? = null,
    val contextUsage: ContextUsage? = null,
) {
    val isBusy: Boolean get() = status == "Generating" || currentTurnId != null
    fun waitingForUser(inputs: List<NativeElicitation>) =
        approvals.isNotEmpty() || inputs.isNotEmpty() || activityPhase == "waiting_for_approval"
}

enum class EntryKind { USER, ASSISTANT, TOOL, PLAN, APPROVAL, CONTEXT, OTHER }

data class NativeTerminal(
    val id: String,
    val title: String,
    val workingDirectory: String?,
    val taskLabel: String?,
    val taskState: String?,
)
data class NativeTerminalRun(val text: String, val foreground: String, val background: String, val bold: Boolean, val italic: Boolean, val underline: Boolean, val dim: Boolean)
data class NativeTerminalSnapshot(val terminal: NativeTerminal, val content: String, val truncated: Boolean, val styledRuns: List<NativeTerminalRun> = emptyList())
data class NativeConfiguredTask(val id: String, val label: String, val source: String)
data class NativeDebugScenario(val id: String, val label: String, val adapter: String, val source: String)
data class NativeDebuggerThread(val id: Long, val name: String, val status: String)
data class NativeDebuggerSession(
    val id: String,
    val label: String,
    val adapter: String,
    val terminated: Boolean,
    val canRestart: Boolean,
    val canStepBack: Boolean,
    val threads: List<NativeDebuggerThread>,
)

data class NativeEntry(
    val kind: EntryKind,
    val label: String,
    val body: String,
    val reasoning: List<String>,
    val toolName: String? = null,
    val toolStatus: String? = null,
    val toolCommand: String? = null,
    val toolDetails: String? = null,
) {
    companion object {
        private const val MAX_ENTRY_CACHE_SIZE = 200
        private const val MAX_ENTRY_CACHE_CHARS = 512_000
        private const val MAX_CACHED_ENTRY_LENGTH = 65_536
        private val entryCacheLock = Any()
        private var entryCacheChars = 0
        private val entryCache = object : LinkedHashMap<Pair<String, String>, NativeEntry>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, NativeEntry>?): Boolean {
                if (eldest != null && size > MAX_ENTRY_CACHE_SIZE) {
                    entryCacheChars = (entryCacheChars - eldest.key.first.length).coerceAtLeast(0)
                    return true
                }
                return false
            }
        }

        fun clearCache() {
            synchronized(entryCacheLock) {
                entryCache.clear()
                entryCacheChars = 0
            }
        }

        internal fun cachedEntryCount(): Int = synchronized(entryCacheLock) { entryCache.size }
        private val prefixes = listOf(
            Triple("## User\n\n", EntryKind.USER, "You"),
            Triple("## User (checkpoint)\n\n", EntryKind.USER, "You · checkpoint"),
            Triple("## Assistant\n\n", EntryKind.ASSISTANT, "Zed Agent"),
            Triple("## Input Requested\n\n", EntryKind.APPROVAL, "Input requested"),
            Triple("## Plan\n\n", EntryKind.PLAN, "Plan"),
            Triple("## Context Compaction", EntryKind.CONTEXT, "Context"),
        )

        fun parse(markdown: String, assistantLabel: String = "Zed Agent"): NativeEntry {
            val cacheKey = if (markdown.length <= MAX_CACHED_ENTRY_LENGTH) markdown to assistantLabel else null
            if (cacheKey != null) {
                synchronized(entryCacheLock) { entryCache[cacheKey] }?.let { return it }
            }
            val parsed = parseUncached(markdown, assistantLabel)
            if (cacheKey != null) {
                synchronized(entryCacheLock) {
                    if (!entryCache.containsKey(cacheKey)) {
                        val iter = entryCache.entries.iterator()
                        while (iter.hasNext() && entryCacheChars + markdown.length > MAX_ENTRY_CACHE_CHARS) {
                            val oldest = iter.next()
                            entryCacheChars = (entryCacheChars - oldest.key.first.length).coerceAtLeast(0)
                            iter.remove()
                        }
                        entryCache[cacheKey] = parsed
                        entryCacheChars += markdown.length
                    } else {
                        entryCache[cacheKey] = parsed
                    }
                }
            }
            return parsed
        }

        private fun parseUncached(markdown: String, assistantLabel: String): NativeEntry {
            val match = prefixes.firstOrNull { markdown.startsWith(it.first) }
            if (match != null) {
                val payload = markdown.drop(match.first.length)
                val label = if (match.second == EntryKind.ASSISTANT) assistantLabel else match.third
                return NativeEntry(match.second, label, removeReasoning(payload).trim(), extractReasoning(payload))
            }
            val reasoning = extractReasoning(markdown)
            val cleaned = removeReasoning(markdown).trim()
            if (cleaned.startsWith("**Tool Call: ")) {
                val knownStatusMarker = Regex(
                    "\\*\\*\\nStatus: (?:Completed|In Progress|InProgress|Pending|Waiting for confirmation|Paused|Failed|Rejected|Canceled)(?:\\n|$)"
                ).find(cleaned, startIndex = 13)?.range?.first
                val closeMarker = knownStatusMarker ?: cleaned.indexOf("**\n", startIndex = 13)
                val first = cleaned.lineSequence().firstOrNull().orEmpty()
                val (rawCommand, rest) = when {
                    closeMarker > 13 -> cleaned.substring(13, closeMarker).trim() to cleaned.substring(closeMarker + 3)
                    cleaned.endsWith("**") && cleaned.length > 15 -> cleaned.substring(13, cleaned.length - 2).trim() to ""
                    else -> first.removePrefix("**Tool Call: ").removeSuffix("**").trim() to cleaned.substringAfter('\n', "")
                }
                val compactName = rawCommand
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                    .ifBlank { rawCommand.trim() }
                val firstRestLine = rest.lineSequence().firstOrNull()
                val status = firstRestLine?.takeIf { it.startsWith("Status: ") }?.removePrefix("Status: ")?.trim()
                val details = (if (status != null) rest.substringAfter('\n', "") else rest).trim()
                return NativeEntry(
                    kind = EntryKind.TOOL,
                    label = "Zed tool",
                    body = cleaned,
                    reasoning = reasoning,
                    toolName = compactName,
                    toolStatus = status,
                    toolCommand = rawCommand.takeIf { it.isNotBlank() },
                    toolDetails = details.takeIf { it.isNotBlank() },
                )
            }
            return NativeEntry(EntryKind.OTHER, "Native entry", cleaned, reasoning)
        }

        private fun extractReasoning(markdown: String): List<String> {
            val values = mutableListOf<String>()
            var cursor = 0
            while (true) {
                val start = markdown.indexOf("<thinking>\n", cursor)
                if (start < 0) break
                val contentStart = start + "<thinking>\n".length
                val end = markdown.indexOf("\n</thinking>", contentStart)
                val value = if (end < 0) markdown.substring(contentStart).trim() else markdown.substring(contentStart, end).trim()
                if (value.isNotEmpty()) values += value
                if (end < 0) break
                cursor = end + "\n</thinking>".length
            }
            return java.util.Collections.unmodifiableList(values)
        }

        private fun removeReasoning(markdown: String): String {
            var result = markdown
            while (true) {
                val start = result.indexOf("<thinking>\n")
                if (start < 0) break
                val end = result.indexOf("\n</thinking>", start + 11)
                result = if (end < 0) result.substring(0, start)
                else result.removeRange(start, end + "\n</thinking>".length)
            }
            return result
        }
    }
}
