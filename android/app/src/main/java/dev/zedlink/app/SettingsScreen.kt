package dev.zedlink.app

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable internal fun SettingsScreen(state: AppState, model: ZedLinkViewModel, connections: () -> Unit) {
    val activity = LocalActivity.current as? MainActivity
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    var notificationRevision by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf("") }
    var cacheFeedback by remember { mutableStateOf("") }
    var logExportStatus by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<ConnectionProfile?>(null) }
    var diagnostics by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationRevision++
                model.refreshCacheSize()
            }
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.cacheSizeLabel.isEmpty()) {
        if (state.cacheSizeLabel.isEmpty()) model.refreshCacheSize()
    }
    // Refresh after system Settings, and after the activity's permission result.
    val permission = remember(notificationRevision, state.notificationsEnabled, model.notificationRevision) { model.approvalNotifications.generalDeliveryStatus() }
    removing?.let { profile -> ForgetAccessDialog(profile, { removing = null }) { model.forget(profile); removing = null } }
    if (diagnostics) SettingsDetailDialog("Diagnostics", { diagnostics = false }) {
        SettingsValue("Connection", state.status)
        SettingsValue("Active route", if (state.live) (if (state.isDirectLan) "Direct LAN (pinned TLS)" else "Remote HTTPS") else "Offline")
        if (state.activeEndpoint.isNotBlank()) SettingsValue("Active endpoint", state.activeEndpoint)
        state.profile?.let { profile ->
            SettingsValue("Gateway identity", profile.gatewayId, mono = true)
            SettingsValue("LAN discovery pin", if (profile.lanTlsSha256 != null) "${profile.lanTlsSha256.take(16)}… · port ${profile.lanPort ?: "?"}" else "Not advertised by gateway")
        }
        SettingsValue("Workspace", state.targets.firstOrNull { it.id == state.targetId }?.label ?: "Not selected")
        val prefix = if (state.live) "" else "Last known · "
        listOf("Files" to "project.files", "Terminal viewing" to "terminal.list", "Terminal input" to "terminal.input",
            "Debugger" to "debugger.snapshot", "Clipboard read" to "clipboard.read", "Clipboard write" to "clipboard.write").forEach { (label, id) ->
            SettingsValue(label, if (state.capabilities.isEmpty()) "Unknown" else prefix + if (id in state.capabilities) "Available" else "Unavailable")
        }
        Text("Change remote access permissions in desktop Zed.", color = Muted, fontSize = 12.sp)
        if (state.issue.isNotBlank()) Text(state.issue, color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.profile != null) TextButton(onClick = model::connect) { Text("Reconnect") }
            TextButton(onClick = {
                DiagnosticLog.exportAndShare(context, state).onFailure { err ->
                    logExportStatus = err.message ?: "Could not export diagnostic log."
                }.onSuccess {
                    logExportStatus = "Diagnostic log ready to share."
                }
            }) { Text("Export log file") }
        }
        if (logExportStatus.isNotBlank()) Text(logExportStatus, color = Muted, fontSize = 12.sp)
    }
    if (help) SettingsDetailDialog("Help & about", { help = false }) {
        SettingsValue("Version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        SettingsValue("Interface revision", BuildConfig.UI_REVISION)
        TextButton(onClick = { help = false; model.openWhatsNew() }) { Text("What's new") }
        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/${AppUpdater.GITHUB_REPO}/releases"))) }.onFailure { feedback = "No browser app found." } }) { Text("GitHub Releases") }
        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/${AppUpdater.GITHUB_REPO}/blob/main/SETUP.md"))) }.onFailure { feedback = "No browser app found." } }) { Text("Setup & pairing") }
        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/${AppUpdater.GITHUB_REPO}/blob/main/LICENSE"))) }.onFailure { feedback = "No browser app found." } }) { Text("License") }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 18.dp))
        SettingsSection("This device")
        SettingsValue("Appearance", state.appearance.replaceFirstChar { it.uppercase() })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system", "dark", "light").forEach { value ->
                FilterChip(selected = state.appearance == value, onClick = { model.setAppearance(value) },
                    label = { Text(value.replaceFirstChar { it.uppercase() }, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, maxLines = 1) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp))
            }
        }
        SettingsSection("Notifications")
        SettingsValue("Local Agent alerts", if (!permission.allowed) permission.message else if (state.notificationsEnabled) "Enabled" else "Disabled")
        Text("Approvals, input requests, completed or cancelled turns, request failures, and context compaction while the app receives Zed updates.", color = Muted, fontSize = 12.sp)
        if (permission.allowed && state.notificationsEnabled) {
            TextButton(onClick = { feedback = runCatching { model.approvalNotifications.sendTest(); "Test sent. Check Notification Center if no banner appears." }.getOrElse { it.message ?: "Test failed." } }) { Text("Send test notification") }
            TextButton(onClick = { feedback = runCatching { model.approvalNotifications.sendActivityTest(); "Activity test sent. Check Notification Center if no banner appears." }.getOrElse { it.message ?: "Test failed." } }) { Text("Test activity alert") }
            TextButton(onClick = { model.disableNotifications(); feedback = "" }) { Text("Disable alerts") }
        } else {
            if (permission.allowed || permission.requestable) TextButton(onClick = { activity?.enableApprovalNotifications(); feedback = "" }, enabled = activity != null) { Text("Enable alerts") }
            if (state.notificationsEnabled) TextButton(onClick = { model.disableNotifications() }) { Text("Disable alerts") }
        }
        TextButton(onClick = {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }.onFailure { feedback = "Could not open system notification settings." }
        }) { Text("System notification settings") }
        if (feedback.isNotBlank()) Text(feedback, fontSize = 12.sp)
        if (model.notificationMessage.isNotBlank()) Text(model.notificationMessage, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        if (state.notificationsEnabled) {
            SettingsValue("Agent approvals channel", model.approvalNotifications.deliveryStatus().message)
            SettingsValue("Agent activity channel", model.approvalNotifications.activityDeliveryStatus().message)
        }
        val fcmAvailableInBuild = FcmBridge.isAvailable(context)
        SettingsValue(
            "Native push (FCM)",
            when {
                !BuildConfig.FCM_FLAVOR -> "Not included in FOSS build"
                !fcmAvailableInBuild -> "FCM build missing google-services.json"
                !state.live -> "Connect to check gateway FCM status"
                !state.fcmSupported -> "Gateway FCM not configured (place fcm-service-account.json on host)"
                state.fcmEnabled -> "Enabled (background push active)"
                else -> "Ready · disabled"
            },
        )
        if (fcmAvailableInBuild && state.live && state.fcmSupported) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.fcmEnabled) {
                    TextButton(onClick = model::testFcmPush, enabled = !state.fcmBusy) { Text("Test FCM push") }
                    TextButton(onClick = model::disableFcmPush, enabled = !state.fcmBusy) { Text("Disable FCM") }
                } else {
                    TextButton(onClick = { activity?.enableFcmNotifications() ?: model.enableFcmPush() }, enabled = !state.fcmBusy) { Text("Enable FCM push") }
                }
            }
        }
        if (state.fcmMessage.isNotBlank()) Text(state.fcmMessage, color = Muted, fontSize = 12.sp)
        SettingsValue("Watch alerts", "Phone mirroring only")
        Text("Direct LAN connects locally over Wi-Fi/hotspot using pinned TLS without manual certificates. FCM wakes the app in the background with zero battery drain.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
        SettingsSection("Connection & access")
        SettingsValue(state.profile?.name ?: "No connection", state.status)
        TextButton(onClick = connections) { Text("Manage connections") }
        TextButton(onClick = { diagnostics = true }) { Text("Diagnostics") }
        state.profile?.let { profile -> TextButton(onClick = { removing = profile }) { Text("Remove local access", color = MaterialTheme.colorScheme.error) } }
        SettingsSection("Storage & cache")
        SettingsValue("Offline & media cache", state.cacheSizeLabel.ifBlank { "Calculating…" })
        Text("Caches recent sessions, transcripts (last 15), and images locally for instant open and offline reading. Cleared automatically when removing access or stopping exposure.", color = Muted, fontSize = 12.sp)
        TextButton(
            onClick = { model.clearCache(); cacheFeedback = "Local cache cleared." },
            enabled = state.cacheSizeLabel != "Empty",
        ) { Text("Clear cache") }
        if (cacheFeedback.isNotBlank()) Text(cacheFeedback, color = Muted, fontSize = 12.sp)
        SettingsSection("Updates")
        SettingsValue(
            "App version",
            state.availableUpdate?.let { "v${BuildConfig.VERSION_NAME} → v${it.version} available" }
                ?: "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        )
        Text("Check automatically", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UpdateCheckMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.updateCheckMode == mode,
                    onClick = { model.setUpdateCheckMode(mode) },
                    label = { Text(mode.label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, maxLines = 1) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                )
            }
        }
        if (state.updateCheckMode == UpdateCheckMode.SCHEDULED) {
            var customHoursText by remember(state.updateIntervalHours) { mutableStateOf(state.updateIntervalHours.toString()) }
            Text("Check interval (currently every ${AppUpdater.formatInterval(state.updateIntervalHours)})", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppUpdater.INTERVAL_PRESET_HOURS.forEach { preset ->
                    FilterChip(
                        selected = state.updateIntervalHours == preset,
                        onClick = {
                            model.setUpdateIntervalHours(preset)
                            customHoursText = preset.toString()
                        },
                        label = { Text(AppUpdater.formatInterval(preset), maxLines = 1) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = customHoursText,
                    onValueChange = { input -> customHoursText = input.filter { it.isDigit() }.take(3) },
                    label = { Text("Custom hours (${AppUpdater.MIN_INTERVAL_HOURS}–${AppUpdater.MAX_INTERVAL_HOURS})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                )
                val parsed = customHoursText.toIntOrNull()
                TextButton(
                    onClick = { parsed?.let(model::setUpdateIntervalHours) },
                    enabled = parsed != null && parsed in AppUpdater.MIN_INTERVAL_HOURS..AppUpdater.MAX_INTERVAL_HOURS && parsed != state.updateIntervalHours,
                ) { Text("Apply") }
            }
        } else if (state.updateCheckMode == UpdateCheckMode.MANUAL) {
            Text("Automatic checks are off. Tap Check now below whenever you want to check.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        }
        if (state.updateDownloading) {
            val progress = state.updateProgress
            Spacer(Modifier.height(6.dp))
            if (progress != null && progress > 0f) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
            if (state.availableUpdate != null) {
                Button(
                    onClick = { model.downloadAndInstallUpdate(context) },
                    enabled = !state.updateDownloading,
                ) { Text("Install v${state.availableUpdate.version}") }
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(state.availableUpdate.releaseUrl)))
                        }.onFailure { feedback = "No browser app found." }
                    },
                    enabled = !state.updateDownloading,
                ) { Text("Release page") }
            }
            TextButton(
                onClick = { model.checkForUpdates(manual = true) },
                enabled = !state.updateChecking && !state.updateDownloading,
            ) { Text(if (state.updateChecking) "Checking…" else "Check now") }
            TextButton(onClick = model::openWhatsNew) { Text("What's new") }
        }
        if (state.updateStatusMessage.isNotBlank()) {
            Text(state.updateStatusMessage, color = Muted, fontSize = 12.sp)
        }
        state.availableUpdate?.notes?.takeIf { it.isNotBlank() }?.let { notes ->
            Text(notes, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        }
        SettingsSection("Support")
        TextButton(onClick = {
            DiagnosticLog.exportAndShare(context, state).onFailure { err ->
                logExportStatus = err.message ?: "Could not export diagnostic log."
            }.onSuccess {
                logExportStatus = "Diagnostic log ready to share (chat content and secrets excluded)."
            }
        }) { Text("Export diagnostic log file") }
        if (logExportStatus.isNotBlank()) Text(logExportStatus, color = Muted, fontSize = 12.sp)
        TextButton(onClick = { help = true }) { Text("Help & about") }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable private fun SettingsSection(title: String) {
    Text(title.uppercase(), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 22.dp, bottom = 8.dp))
}
@Composable private fun SettingsValue(label: String, value: String, mono: Boolean = false) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Surface)
        .padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(label, fontWeight = FontWeight.Medium)
        Text(
            value,
            color = Muted,
            fontSize = if (mono) 12.sp else 13.sp,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
        )
    }
}
@Composable private fun SettingsDetailDialog(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()), content = content)
    }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}
@Composable internal fun ForgetAccessDialog(profile: ConnectionProfile, close: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Remove local access?") }, text = {
        Text("This removes the saved credential and every local address for ${profile.name}'s gateway. You will need to pair again. It does not revoke the device on the gateway or stop Zed.")
    }, confirmButton = { TextButton(onClick = confirm) { Text("Remove", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
@Composable internal fun AgentSettingsDialog(state: AppState, model: ZedLinkViewModel, close: () -> Unit) {
    SettingsDetailDialog("Agent settings", close) {
        val thread = state.threads.firstOrNull { it.id == state.selectedThreadId }
        val settings = state.threadSettings
        val external = thread?.isExternalAcp == true || settings?.configurationOwner == "external_agent"
        val editable = state.live && state.snapshot?.status == "Idle" && !state.updatingModel &&
            "thread.settings.update" in state.capabilities && (settings?.editable != false)
        val contextUsage = state.snapshot?.contextUsage ?: ContextUsage.fromSettings(settings)
        if (external) {
            val acpOptions = settings?.acpConfigOptions.orEmpty()
            if (acpOptions.isEmpty()) {
                if (contextUsage != null) {
                    SettingsValue("Context usage", "${contextUsage.percent}% · ${formatTokenCount(contextUsage.usedTokens)} / ${formatTokenCount(contextUsage.maxTokens)}")
                }
                Text("${thread?.agentName ?: "This agent"} manages its model and configuration in desktop Zed.")
                return@SettingsDetailDialog
            }
            if (contextUsage != null) {
                SettingsValue("Context usage", "${contextUsage.percent}% · ${formatTokenCount(contextUsage.usedTokens)} / ${formatTokenCount(contextUsage.maxTokens)}")
            }
            acpOptions.forEach { option ->
                val optEditable = editable && !option.readOnly
                if (option.kind == "boolean") {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(option.label, modifier = Modifier.weight(1f))
                        Switch(
                            checked = option.currentBool == true,
                            onCheckedChange = { next -> model.updateAcpConfigOption(option.id, next) },
                            enabled = optEditable,
                        )
                    }
                } else {
                    var expanded by remember(option.id) { mutableStateOf(false) }
                    val currentLabel = option.choices.firstOrNull { it.value == option.currentValue }?.label
                        ?: option.currentValue ?: "Unavailable"
                    SettingsValue(option.label, currentLabel)
                    Box {
                        TextButton(onClick = { expanded = true }, enabled = optEditable && option.choices.isNotEmpty()) {
                            Text("Change ${option.label.lowercase()}")
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            option.choices.forEach { choice ->
                                val prefix = if (choice.value == option.currentValue) "✓ " else ""
                                val groupSuffix = choice.group?.let { " · $it" }.orEmpty()
                                DropdownMenuItem(
                                    text = { Text("$prefix${choice.label}$groupSuffix") },
                                    onClick = {
                                        expanded = false
                                        if (choice.value != option.currentValue) {
                                            model.updateAcpConfigOption(option.id, choice.value)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (settings?.editable == false) Text("${thread?.agentName ?: "This agent"} reports read-only configuration for this session.", color = Muted, fontSize = 12.sp)
            if (state.snapshot?.status != "Idle") Text("Settings are locked while the Agent turn is running.", color = Muted, fontSize = 12.sp)
            if (state.updatingModel) Text("Applying in Zed…")
            if (state.issue.isNotBlank()) Text(state.issue, color = MaterialTheme.colorScheme.error)
            return@SettingsDetailDialog
        }
        if (!state.live && settings == null) {
            Text("Offline · Connect to view or change agent settings.", color = Muted)
            return@SettingsDetailDialog
        }
        if (!state.live) {
            Text("Offline · Showing cached read-only settings.", color = Warning, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
        }
        if (settings == null || settings.models.isEmpty()) Text("This agent does not advertise a remote model selector. Configure it in desktop Zed.")
        settings?.let {
            SettingsValue(
                "Context usage",
                contextUsage?.let { u -> "${u.percent}% · ${formatTokenCount(u.usedTokens)} / ${formatTokenCount(u.maxTokens)}" } ?: "Unavailable",
            )
            if (it.profiles.isNotEmpty()) {
                SettingsValue("Agent profile", it.profiles.firstOrNull { profile -> profile.id == it.profileId }?.name ?: "Unavailable")
                it.profiles.forEach { profile -> TextButton(onClick = { model.updateAgentSettings(profileId = profile.id) }, enabled = editable) { Text((if (profile.id == it.profileId) "✓ " else "") + profile.name) } }
            }
            if (it.thinkingSupported && it.thinkingEnabled != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Model thinking", modifier = Modifier.weight(1f))
                    Switch(it.thinkingEnabled, { value -> model.updateAgentSettings(thinking = value) }, enabled = editable && it.thinkingCanDisable)
                }
                if (!it.thinkingCanDisable) Text("This model requires thinking.", color = Muted, fontSize = 12.sp)
            }
            if (it.thinkingEfforts.isNotEmpty() && it.thinkingEnabled != false) {
                val activeEffort = it.thinkingEfforts.firstOrNull { effort -> effort.id == it.thinkingEffort }
                    ?: it.thinkingEfforts.firstOrNull { effort -> effort.isDefault }
                SettingsValue("Thinking effort", activeEffort?.name ?: "Default")
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    it.thinkingEfforts.forEach { effort ->
                        FilterChip(
                            selected = effort.id == (it.thinkingEffort ?: activeEffort?.id),
                            onClick = {
                                if (effort.id != it.thinkingEffort) {
                                    model.updateAgentSettings(thinkingEffort = effort.id)
                                }
                            },
                            enabled = editable,
                            label = { Text(effort.name, maxLines = 1) },
                            shape = RoundedCornerShape(10.dp),
                        )
                    }
                }
            }
            it.models.forEach { option ->
                TextButton(onClick = { model.selectModel(option) }, enabled = editable) {
                    Text((if (option.modelId == it.modelId && option.providerId == it.providerId) "✓ " else "") + "${option.name} · ${option.providerId}")
                }
            }
        }
        if (state.updatingModel) Text("Applying in Zed…")
        if (state.issue.isNotBlank()) Text(state.issue, color = MaterialTheme.colorScheme.error)
    }
}
