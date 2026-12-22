package dev.zedlink.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest

enum class UpdateCheckMode(val key: String, val label: String) {
    ON_OPEN("on_open", "On open"),
    SCHEDULED("scheduled", "Scheduled"),
    MANUAL("manual", "Manual");

    companion object {
        fun fromKey(raw: String?): UpdateCheckMode = when (raw) {
            "daily", "scheduled" -> SCHEDULED
            "manual" -> MANUAL
            else -> ON_OPEN
        }
    }
}

data class AppUpdateInfo(
    val version: String,
    val releaseTag: String,
    val releaseUrl: String,
    val assetName: String,
    val downloadUrl: String,
    val sha256SumsUrl: String?,
    val assetSizeBytes: Long,
    val notes: String,
)

sealed class UpdateInstallOutcome {
    data object InstallerLaunched : UpdateInstallOutcome()
    data object NeedsInstallPermission : UpdateInstallOutcome()
    data class Failed(val message: String) : UpdateInstallOutcome()
}

object AppUpdater {
    const val GITHUB_REPO = "GmeX1/zedlink"
    private const val RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val PREF_FILE = "zedlink-profile"
    private const val KEY_MODE = "update_check_mode"
    private const val KEY_INTERVAL_HOURS = "update_interval_hours"
    private const val KEY_LAST_CHECK = "update_last_check_ms"
    private const val KEY_ETAG = "update_release_etag"
    private const val KEY_CACHED_JSON = "update_release_cached_json"
    private const val KEY_DISMISSED = "update_dismissed_version"
    private const val ON_OPEN_COOLDOWN_MS = 5 * 60 * 1000L
    const val DEFAULT_INTERVAL_HOURS = 24
    const val MIN_INTERVAL_HOURS = 1
    const val MAX_INTERVAL_HOURS = 720
    val INTERVAL_PRESET_HOURS = listOf(6, 12, 24, 72, 168)
    private const val MAX_APK_BYTES = 128L * 1024L * 1024L

    private val APK_ASSET_REGEX = Regex("^zedlink-android-([0-9]+(?:\\.[0-9]+)+)-(fcm|foss)\\.apk$")

    fun currentFlavor(): String = if (BuildConfig.FCM_FLAVOR) "fcm" else "foss"

    fun currentVersion(): String = normalizeVersion(BuildConfig.VERSION_NAME)

    internal fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").substringBefore('-').trim()

    internal fun compareVersions(a: String, b: String): Int {
        val left = normalizeVersion(a).split('.').map { it.toIntOrNull() ?: 0 }
        val right = normalizeVersion(b).split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(left.size, right.size)
        for (i in 0 until maxLen) {
            val l = left.getOrElse(i) { 0 }
            val r = right.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    internal fun isNewerVersion(candidate: String, current: String): Boolean =
        compareVersions(candidate, current) > 0

    internal fun isTrustedDownloadUrl(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase() ?: return false
        val path = parsed.path ?: ""
        return when {
            host == "github.com" -> path.startsWith("/$GITHUB_REPO/releases/", ignoreCase = true)
            host == "objects.githubusercontent.com" -> true
            host == "release-assets.githubusercontent.com" -> true
            host == "github-releases.githubusercontent.com" -> true
            else -> false
        }
    }

    internal data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long,
    )

    internal fun selectBestUpdate(
        releaseTag: String,
        htmlUrl: String?,
        draft: Boolean,
        notes: String,
        assets: List<ReleaseAsset>,
        flavor: String,
        currentVersion: String,
    ): AppUpdateInfo? {
        if (draft || releaseTag.isBlank()) return null
        val releaseUrl = htmlUrl?.takeIf { isTrustedDownloadUrl(it) }
            ?: "https://github.com/$GITHUB_REPO/releases/tag/$releaseTag"
        val sha256SumsUrl = assets.firstOrNull {
            it.name == "SHA256SUMS" && isTrustedDownloadUrl(it.downloadUrl)
        }?.downloadUrl

        var bestApk: AppUpdateInfo? = null
        for (asset in assets) {
            val match = APK_ASSET_REGEX.matchEntire(asset.name) ?: continue
            val version = match.groupValues[1]
            val assetFlavor = match.groupValues[2]
            if (!assetFlavor.equals(flavor, ignoreCase = true)) continue
            if (!isTrustedDownloadUrl(asset.downloadUrl)) continue
            if (asset.size !in 1L..MAX_APK_BYTES) continue
            if (bestApk == null || compareVersions(version, bestApk.version) > 0) {
                bestApk = AppUpdateInfo(
                    version = version,
                    releaseTag = releaseTag,
                    releaseUrl = releaseUrl,
                    assetName = asset.name,
                    downloadUrl = asset.downloadUrl,
                    sha256SumsUrl = sha256SumsUrl,
                    assetSizeBytes = asset.size,
                    notes = notes.trim().take(600),
                )
            }
        }
        val candidate = bestApk ?: return null
        return candidate.takeIf { isNewerVersion(it.version, currentVersion) }
    }

    internal fun parseReleaseJson(
        jsonText: String,
        flavor: String,
        currentVersion: String,
    ): AppUpdateInfo? = runCatching {
        val root = JSONObject(jsonText)
        val assetsArr = root.optJSONArray("assets") ?: return null
        val assets = (0 until assetsArr.length()).mapNotNull { i ->
            val row = assetsArr.optJSONObject(i) ?: return@mapNotNull null
            ReleaseAsset(
                name = row.optString("name"),
                downloadUrl = row.optString("browser_download_url"),
                size = row.optLong("size", 0L),
            )
        }
        selectBestUpdate(
            releaseTag = root.optString("tag_name"),
            htmlUrl = root.optString("html_url"),
            draft = root.optBoolean("draft", false),
            notes = root.optString("body"),
            assets = assets,
            flavor = flavor,
            currentVersion = currentVersion,
        )
    }.getOrNull()

    internal fun parseExpectedSha256(sumsText: String, assetName: String): String? {
        for (line in sumsText.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val hash = parts[0].lowercase()
            val file = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (file == assetName && hash.matches(Regex("[0-9a-f]{64}"))) {
                return hash
            }
        }
        return null
    }

    fun readMode(context: Context): UpdateCheckMode =
        UpdateCheckMode.fromKey(context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getString(KEY_MODE, null))

    fun writeMode(context: Context, mode: UpdateCheckMode) {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode.key).apply()
    }

    fun readIntervalHours(context: Context): Int =
        clampIntervalHours(
            context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                .getInt(KEY_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS),
        )

    fun writeIntervalHours(context: Context, hours: Int): Int {
        val clamped = clampIntervalHours(hours)
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putInt(KEY_INTERVAL_HOURS, clamped).apply()
        return clamped
    }

    internal fun clampIntervalHours(hours: Int): Int = hours.coerceIn(MIN_INTERVAL_HOURS, MAX_INTERVAL_HOURS)

    internal fun cooldownMs(mode: UpdateCheckMode, intervalHours: Int): Long? = when (mode) {
        UpdateCheckMode.ON_OPEN -> ON_OPEN_COOLDOWN_MS
        UpdateCheckMode.SCHEDULED -> clampIntervalHours(intervalHours) * 3_600_000L
        UpdateCheckMode.MANUAL -> null
    }

    internal fun formatInterval(hours: Int): String = when {
        hours >= 24 && hours % 24 == 0 -> {
            val days = hours / 24
            if (days == 1) "24h" else "${days}d"
        }
        else -> "${hours}h"
    }

    fun readDismissedVersion(context: Context): String? =
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getString(KEY_DISMISSED, null)

    fun writeDismissedVersion(context: Context, version: String?) {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().apply {
            if (version.isNullOrBlank()) remove(KEY_DISMISSED) else putString(KEY_DISMISSED, version)
        }.apply()
    }

    fun shouldAutoCheck(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val mode = UpdateCheckMode.fromKey(prefs.getString(KEY_MODE, null))
        val intervalHours = clampIntervalHours(prefs.getInt(KEY_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS))
        val cooldown = cooldownMs(mode, intervalHours) ?: return false
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        return nowMs - last >= cooldown
    }

    fun cleanupOldApks(context: Context, keepFileName: String? = null) {
        val dir = File(context.cacheDir, "updates")
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.name != keepFileName) runCatching { file.delete() }
        }
    }

    suspend fun checkLatest(context: Context): Result<AppUpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            val etag = prefs.getString(KEY_ETAG, null)
            val cachedJson = prefs.getString(KEY_CACHED_JSON, null)
            val client = PinnedTls.standardClient(connectTimeoutMs = 8_000L, readTimeoutMs = 12_000L)
            val request = Request.Builder()
                .url(RELEASES_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ZedLink-Android/${BuildConfig.VERSION_NAME}")
                .apply { if (!etag.isNullOrBlank() && !cachedJson.isNullOrBlank()) header("If-None-Match", etag) }
                .build()

            val bodyJson = client.newCall(request).execute().use { response ->
                when (response.code) {
                    304 -> cachedJson ?: throw IllegalStateException("Release cache missing.")
                    in 200..299 -> {
                        val text = response.body?.string().orEmpty()
                        val nextEtag = response.header("ETag")
                        prefs.edit()
                            .putString(KEY_CACHED_JSON, text)
                            .apply { if (!nextEtag.isNullOrBlank()) putString(KEY_ETAG, nextEtag) }
                            .apply()
                        text
                    }
                    403, 429 -> throw IllegalStateException("GitHub API rate limit reached. Try again later.")
                    else -> throw IllegalStateException("Update check failed (HTTP ${response.code}).")
                }
            }
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            parseReleaseJson(bodyJson, currentFlavor(), currentVersion())
        }
    }

    private fun executeTrustedGet(client: okhttp3.OkHttpClient, initialUrl: String): okhttp3.Response {
        var currentUrl = initialUrl
        repeat(5) {
            require(isTrustedDownloadUrl(currentUrl)) { "Untrusted update download URL." }
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "ZedLink-Android/${BuildConfig.VERSION_NAME}")
                .build()
            val response = client.newCall(req).execute()
            if (response.code in setOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Update redirect missing Location header (HTTP ${response.code}).")
                }
                val resolved = runCatching { URI(currentUrl).resolve(location).toString() }.getOrNull()
                    ?: throw IllegalStateException("Invalid update redirect URL.")
                currentUrl = resolved
            } else {
                return response
            }
        }
        throw IllegalStateException("Too many redirects while downloading update.")
    }

    suspend fun downloadVerifiedApk(
        context: Context,
        update: AppUpdateInfo,
        onProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        require(isTrustedDownloadUrl(update.downloadUrl)) { "Untrusted update download URL." }
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val targetFile = File(updatesDir, update.assetName)
        val tempFile = File(updatesDir, "${update.assetName}.part")
        cleanupOldApks(context, keepFileName = update.assetName)

        val client = PinnedTls.standardClient(connectTimeoutMs = 12_000L, readTimeoutMs = 45_000L)
        val sumsUrl = update.sha256SumsUrl
            ?: throw IllegalStateException("Missing SHA256SUMS URL for ${update.assetName}.")
        val expectedHash = executeTrustedGet(client, sumsUrl).use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Could not download SHA256SUMS (HTTP ${resp.code}).")
            }
            val text = resp.body?.string().orEmpty().take(65_536)
            parseExpectedSha256(text, update.assetName)
        } ?: throw IllegalStateException("Missing SHA-256 checksum for ${update.assetName}.")

        // Reuse already downloaded & SHA-256 verified APK (e.g. after returning from install permission settings).
        if (targetFile.isFile && targetFile.length() > 0L && sha256File(targetFile) == expectedHash) {
            onProgress(1f)
            return@withContext targetFile
        }

        executeTrustedGet(client, update.downloadUrl).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("APK download failed (HTTP ${resp.code}).")
            val body = resp.body ?: throw IllegalStateException("Empty APK response.")
            val total = body.contentLength().takeIf { it > 0L } ?: update.assetSizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReported = -1f
            FileOutputStream(tempFile).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        downloaded += read
                        if (downloaded > MAX_APK_BYTES) {
                            throw IllegalStateException("Downloaded APK exceeds size limit.")
                        }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                        if (total > 0L) {
                            val pct = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            if (pct - lastReported >= 0.02f || pct >= 1f) {
                                lastReported = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (actualHash != expectedHash) {
                tempFile.delete()
                throw IllegalStateException("SHA-256 checksum mismatch. Update aborted for safety.")
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(1f)
            targetFile
        }
    }

    fun launchInstaller(context: Context, apkFile: File): UpdateInstallOutcome {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
            return UpdateInstallOutcome.NeedsInstallPermission
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(installIntent)
            UpdateInstallOutcome.InstallerLaunched
        }.getOrElse { error ->
            UpdateInstallOutcome.Failed(error.message ?: "Could not launch Android installer.")
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
