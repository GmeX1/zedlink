package dev.zedlink.app

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Local-only, strictly sanitized ring-buffer diagnostic log and crash capture.
 * Never records chat transcripts, bearer tokens, pairing codes, private endpoints, or file contents.
 * Exported only when the user explicitly taps "Export log file".
 */
object DiagnosticLog {
    private const val MAX_LINES = 200
    private const val MAX_LINE_CHARS = 240
    private const val MAX_CRASH_CHARS = 6000
    private const val LOG_DIR = "logs"
    private const val LOG_FILE = "diagnostics.log"
    private const val CRASH_FILE = "last-crash.txt"

    private val URL_RE = Regex("https?://\\S+|wss?://\\S+", RegexOption.IGNORE_CASE)
    private val BEARER_RE = Regex("Bearer\\s+\\S+", RegexOption.IGNORE_CASE)
    private val LONG_HEX_RE = Regex("\\b[0-9a-fA-F]{32,}\\b")
    private val PRIVATE_IP_RE = Regex(
        "\\b(?:10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|192\\.168\\.\\d{1,3}\\.\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[0-1])\\.\\d{1,3}\\.\\d{1,3}|100\\.(?:6[4-9]|[7-9]\\d|1[0-1]\\d|12[0-7])\\.\\d{1,3}\\.\\d{1,3})\\b",
    )
    private val PRIVATE_HOST_RE = Regex(
        "(?i)\\b[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:shares\\.zrok\\.io|zrok\\.io|ts\\.net|local)\\b",
    )
    // Match IPv6 literals (>= 3 colons, compressed "::", or hex-letter groups) without touching HH:MM:SS timestamps.
    private val IPV6_RE = Regex(
        "(?i)(?<![0-9a-f:])(?:(?:[0-9a-f]{1,4}:){3,7}[0-9a-f]{1,4}|(?:[0-9a-f]{1,4}:){1,7}:|:(?::[0-9a-f]{1,4}){1,7}|(?:[0-9a-f]{1,4}:){1,6}:[0-9a-f]{1,4}|(?:[0-9a-f]{1,4}:){1,5}(?::[0-9a-f]{1,4}){1,2}|(?:[0-9a-f]{1,4}:){1,4}(?::[0-9a-f]{1,4}){1,3}|(?:[0-9a-f]{1,4}:){1,3}(?::[0-9a-f]{1,4}){1,4}|(?:[0-9a-f]{1,4}:){1,2}(?::[0-9a-f]{1,4}){1,5}|[0-9a-f]{1,4}:(?::[0-9a-f]{1,4}){1,6}|::1)(?![0-9a-f:])",
    )

    private val lock = Any()
    private val memoryRing = ArrayDeque<String>(MAX_LINES)
    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "zedlink-diag-log").apply { isDaemon = true }
    }
    @Volatile private var appContext: Context? = null
    @Volatile private var crashHandlerInstalled = false

    internal fun sanitize(raw: String): String {
        val collapsed = raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        val redacted = collapsed
            .replace(BEARER_RE, "Bearer <redacted>")
            .replace(URL_RE, "<url>")
            .replace(LONG_HEX_RE, "<hex>")
            .replace(PRIVATE_HOST_RE, "<host>")
            .replace(IPV6_RE, "<ip>")
            .replace(PRIVATE_IP_RE, "<ip>")
        return if (redacted.length <= MAX_LINE_CHARS) redacted else redacted.take(MAX_LINE_CHARS - 1) + "…"
    }

    internal fun formatTimestamp(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(nowMs))
    }

    private fun logFile(context: Context): File = File(File(context.cacheDir, LOG_DIR), LOG_FILE)

    fun install(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        synchronized(lock) {
            if (memoryRing.isEmpty()) {
                val file = logFile(ctx)
                if (file.isFile) {
                    runCatching {
                        file.readLines().takeLast(MAX_LINES).forEach { memoryRing.addLast(it) }
                    }
                }
            }
        }
        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { recordCrash(ctx, thread.name, throwable) }
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    fun record(category: String, message: String, nowMs: Long = System.currentTimeMillis()) {
        val entry = "${formatTimestamp(nowMs)} [$category] ${sanitize(message)}"
        val ctx = appContext
        val snapshot = synchronized(lock) {
            while (memoryRing.size >= MAX_LINES) memoryRing.removeFirst()
            memoryRing.addLast(entry)
            if (ctx != null) memoryRing.joinToString("\n") + "\n" else null
        }
        if (ctx != null && snapshot != null) {
            writeExecutor.execute {
                runCatching {
                    val dir = File(ctx.cacheDir, LOG_DIR).apply { mkdirs() }
                    File(dir, LOG_FILE).writeText(snapshot, Charsets.UTF_8)
                }
            }
        }
    }

    private fun recordCrash(context: Context, threadName: String, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val sanitizedStack = sw.toString()
            .lineSequence()
            .take(60)
            .joinToString("\n") { sanitize(it) }
            .take(MAX_CRASH_CHARS)
        val body = buildString {
            appendLine("Crash time: ${formatTimestamp()}")
            appendLine("Thread: ${sanitize(threadName)}")
            appendLine("App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) / ${BuildConfig.UI_REVISION}")
            appendLine("Android API: ${Build.VERSION.SDK_INT}")
            appendLine()
            append(sanitizedStack)
        }
        val dir = File(context.cacheDir, LOG_DIR).apply { mkdirs() }
        File(dir, CRASH_FILE).writeText(body, Charsets.UTF_8)
    }

    internal fun buildReportText(
        headerLines: List<String>,
        events: List<String>,
        lastCrash: String?,
    ): String = buildString {
        appendLine("=== ZedLink Diagnostic Log ===")
        appendLine("Note: Chat messages, secrets, tokens, and private URLs are omitted.")
        appendLine()
        appendLine("--- Environment ---")
        headerLines.forEach { appendLine(it) }
        appendLine()
        appendLine("--- Recent Events (${events.size}) ---")
        if (events.isEmpty()) {
            appendLine("(no events recorded)")
        } else {
            events.forEach { appendLine(it) }
        }
        if (!lastCrash.isNullOrBlank()) {
            appendLine()
            appendLine("--- Last Uncaught Crash ---")
            appendLine(lastCrash.trim())
        }
    }

    fun exportAndShare(context: Context, state: AppState): Result<File> = runCatching {
        val ctx = context.applicationContext
        val dir = File(ctx.cacheDir, LOG_DIR).apply { mkdirs() }
        // Clean previous exported files so cache stays tiny.
        dir.listFiles()?.filter { it.name.startsWith("zedlink-log-") && it.name.endsWith(".txt") }
            ?.forEach { runCatching { it.delete() } }

        val events = synchronized(lock) { memoryRing.toList() }
        val lastCrash = File(dir, CRASH_FILE).takeIf { it.isFile }?.runCatching { readText(Charsets.UTF_8) }?.getOrNull()
        val routeKind = when {
            !state.live -> "offline"
            state.isDirectLan -> "direct_lan"
            else -> "remote_https"
        }
        val headers = listOf(
            "Generated (UTC): ${formatTimestamp()}",
            "App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            "UI revision: ${BuildConfig.UI_REVISION}",
            "Flavor: ${if (BuildConfig.FCM_FLAVOR) "fcm" else "foss"}",
            "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "Device: ${Build.MANUFACTURER} ${Build.MODEL}",
            "Connection status: ${sanitize(state.status)}",
            "Route kind: $routeKind",
            "Capabilities count: ${state.capabilities.size}",
            "Attachments supported: ${state.supportsImages}",
            "FCM supported/enabled: ${state.fcmSupported}/${state.fcmEnabled}",
            "Local alerts enabled: ${state.notificationsEnabled}",
            "Update mode: ${state.updateCheckMode.key} (interval=${state.updateIntervalHours}h)",
            "Last issue: ${if (state.issue.isBlank()) "none" else sanitize(state.issue)}",
            "Last delivery: ${if (state.delivery.isBlank()) "none" else sanitize(state.delivery)}",
        )
        val report = buildReportText(headers, events, lastCrash)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val outFile = File(dir, "zedlink-log-$stamp.txt")
        outFile.writeText(report, Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "ZedLink diagnostic log (${BuildConfig.VERSION_NAME})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(share, "Share ZedLink diagnostic log").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        outFile
    }

    internal fun clearMemoryForTest() {
        synchronized(lock) { memoryRing.clear() }
    }
}
