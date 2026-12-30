package dev.zedlink.app

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class WhatsNewItem(
    val title: String,
    val detail: String,
)

data class WhatsNewRelease(
    val versionCode: Int,
    val versionName: String,
    val summary: String,
    val items: List<WhatsNewItem>,
)

object WhatsNew {
    internal const val KEY_LAST_SEEN_VERSION_CODE = "whats_new_last_seen_code"
    private val EXISTING_USER_MARKER_KEYS = listOf(
        "profiles",
        "active_profile",
        "active_gateway",
        "appearance",
        "update_check_mode",
        "endpoint",
    )

    val releases: List<WhatsNewRelease> = listOf(
        WhatsNewRelease(
            versionCode = 46,
            versionName = "0.5.8",
            summary = "Zed-style context usage ring, collapsible long commands and code blocks, live-update reliability fixes, and audit hardening.",
            items = listOf(
                WhatsNewItem(
                    title = "Context usage ring",
                    detail = "Added a circular context gauge next to the model bar above the input box. Tap it to view Context usage details (tokens, percentage, input/output split) and run /compact safely without touching drafts or attachments.",
                ),
                WhatsNewItem(
                    title = "Collapsible long commands and code blocks",
                    detail = "Long inline scripts in tool cards, approval prompts, and code blocks collapse to a compact preview and expand on tap with one-tap copy, staying open while streaming.",
                ),
                WhatsNewItem(
                    title = "Fixed live-update stalls and session status",
                    detail = "Detects missed sequence updates on WebSocket keepalives, resyncs cleanly with backoff on RESYNC_REQUIRED, refreshes sessions immediately on return so completed threads show New activity instead of stale Running · 0s, and ticks active timers smoothly.",
                ),
            ),
        ),
        WhatsNewRelease(
            versionCode = 44,
            versionName = "0.5.6",
            summary = "Hotfix for cold-start crash when reopening ZedLink with a paired profile.",
            items = listOf(
                WhatsNewItem(
                    title = "Fixed cold-start NullPointerException",
                    detail = "Moved all ViewModel properties (including sessionCounts) above the init block so paired profiles no longer crash when connect() runs during process startup.",
                ),
            ),
        ),
        WhatsNewRelease(
            versionCode = 43,
            versionName = "0.5.5",
            summary = "Offline & instant 2-level caching, lower battery/network usage, batched session counts, and clearer network vs tunnel errors.",
            items = listOf(
                WhatsNewItem(
                    title = "Instant session, transcript, and media cache",
                    detail = "Keeps the session list, last 15 transcripts (read-only offline), images, Mermaid diagrams, and parsed markdown cached locally with a Clear cache button in Settings.",
                ),
                WhatsNewItem(
                    title = "Quiet background & adaptive polling",
                    detail = "Pauses polling and WebSockets shortly after leaving the app (FCM still delivers background alerts), skips empty WebSocket frames, compresses RPC responses with gzip, and throttles redundant refreshes.",
                ),
                WhatsNewItem(
                    title = "Batched session counts & clearer error diagnostics",
                    detail = "Bundles approval and input counts into session list responses to eliminate reconnect request bursts, and distinguishes tunnel errors from network errors without blaming the gateway.",
                ),
                WhatsNewItem(
                    title = "Smarter LAN checks & lower display drain",
                    detail = "Skips mDNS/LAN probes on cellular-only networks, removes continuous 120 Hz spinner/pulse animations, and eliminates repeated disk writes for unchanged titles and alerts.",
                ),
            ),
        ),
        WhatsNewRelease(
            versionCode = 41,
            versionName = "0.5.3",
            summary = "Full security & reliability audit fixes, Android 15 dialog bounds, file browser overhaul, and UI polish.",
            items = listOf(
                WhatsNewItem(
                    title = "Android 15 fullscreen dialogs & file browser",
                    detail = "Fixed bottom cutoff in Project Files, History, Subagents, and Connections; text previews now highlight off the main thread with timeouts and cancellation.",
                ),
                WhatsNewItem(
                    title = "Larger images & steady ImageViewer toolbar",
                    detail = "Raised RPC response cap to 4 MiB so images up to 2 MiB load reliably, hoisted viewers out of scrolling lists, and fixed Zoom/Fit button shift.",
                ),
                WhatsNewItem(
                    title = "Smoother composer & failover recovery",
                    detail = "Stopped IME cursor jumps during fast typing, fixed send deadlock across Direct LAN/Remote failover, and preserved drafts typed while sending.",
                ),
                WhatsNewItem(
                    title = "Fail-closed security & diagnostics",
                    detail = "Enforced SHA-256 checksums in the updater, verified gateway identity before push title fetches, and redacted private hostnames and IPv6 in logs.",
                ),
                WhatsNewItem(
                    title = "Interface polish",
                    detail = "Material 3 Agent history dialog, icons in Session actions menu, single-line session search, centered empty terminal copy, and monospace Gateway ID.",
                ),
            ),
        ),
        WhatsNewRelease(
            versionCode = 38,
            versionName = "0.5.0",
            summary = "Zed v1.33.0 bridge, scoped image viewer, durable delivery receipts, and live turn timer.",
            items = listOf(
                WhatsNewItem(
                    title = "In-chat & project image viewer",
                    detail = "View screenshots and images in conversations or the project file browser with fullscreen pinch-to-zoom, gallery view, Save, and Share.",
                ),
                WhatsNewItem(
                    title = "Durable send receipts",
                    detail = "Unconfirmed messages stay tracked across reconnects and app restarts with Check, Retry, and Clear controls so turns are never duplicated.",
                ),
                WhatsNewItem(
                    title = "Live running timer",
                    detail = "See how long an active agent turn has been running right in the session list and conversation header.",
                ),
                WhatsNewItem(
                    title = "Native Zed thinking effort",
                    detail = "Adjust thinking effort levels for native Zed Agent models in Agent Settings alongside full ACP configuration options.",
                ),
                WhatsNewItem(
                    title = "Zed v1.33.0 compatibility",
                    detail = "Updated desktop bridge with in-flight settings double-tap protection and What's New release notes in Settings.",
                ),
            ),
        ),
        WhatsNewRelease(
            versionCode = 37,
            versionName = "0.4.5",
            summary = "Direct LAN auto-discovery, FCM background push, and smoother mobile chat.",
            items = listOf(
                WhatsNewItem(
                    title = "Direct LAN & automatic failover",
                    detail = "Connect directly over local Wi-Fi or hotspot with pinned TLS and seamlessly switch between LAN and remote routes.",
                ),
                WhatsNewItem(
                    title = "In-app GitHub Releases updater",
                    detail = "Check for new builds automatically or on demand with SHA-256 verification before installing.",
                ),
                WhatsNewItem(
                    title = "Saved chat history & ACP settings",
                    detail = "Open saved Zed chats remotely and configure ACP agent options directly from the phone.",
                ),
            ),
        ),
    )

    internal fun shouldShowForState(
        lastSeenCode: Int,
        hasExistingUserData: Boolean,
        latestReleaseCode: Int,
    ): Boolean {
        if (latestReleaseCode <= 0) return false
        if (lastSeenCode > 0) return lastSeenCode < latestReleaseCode
        return hasExistingUserData
    }

    fun shouldShowOnLaunch(preferences: SharedPreferences, currentVersionCode: Int): Boolean {
        val latestCode = releases.firstOrNull()?.versionCode ?: currentVersionCode
        val lastSeen = preferences.getInt(KEY_LAST_SEEN_VERSION_CODE, 0)
        val hasExisting = EXISTING_USER_MARKER_KEYS.any { preferences.contains(it) }
        return shouldShowForState(lastSeen, hasExisting, minOf(latestCode, currentVersionCode))
    }

    fun markSeen(preferences: SharedPreferences, versionCode: Int) {
        preferences.edit().putInt(KEY_LAST_SEEN_VERSION_CODE, versionCode).apply()
    }
}

@Composable
internal fun WhatsNewDialog(
    releases: List<WhatsNewRelease>,
    currentVersionCode: Int,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("What's new", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                releases.firstOrNull()?.let { latest ->
                    Text(
                        "v${latest.versionName}",
                        color = Blue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Blue.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                releases.forEachIndexed { index, release ->
                    if (index > 0) {
                        HorizontalDivider(color = Line)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Version ${release.versionName}",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                color = if (release.versionCode == currentVersionCode) Blue else Ink,
                            )
                            if (release.versionCode == currentVersionCode) {
                                Text("CURRENT", color = Blue, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        if (release.summary.isNotBlank()) {
                            Text(release.summary, color = Muted, fontSize = 12.sp)
                        }
                        release.items.forEach { item ->
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Raised)
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(item.title, fontWeight = FontWeight.Medium, fontSize = 13.sp, color = Ink)
                                Text(item.detail, color = Muted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Got it") }
        },
    )
}
