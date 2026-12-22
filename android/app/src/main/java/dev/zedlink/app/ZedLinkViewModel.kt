package dev.zedlink.app

import android.app.Application
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import okhttp3.WebSocket

data class AppState(
    val profile: ConnectionProfile? = null,
    val profiles: List<ConnectionProfile> = emptyList(),
    val targets: List<ZedTarget> = emptyList(),
    val targetId: String? = null,
    val status: String = "Offline",
    val live: Boolean = false,
    val isDirectLan: Boolean = false,
    val activeEndpoint: String = "",
    val connecting: Boolean = false,
    val connectionBusy: Boolean = false,
    val connectionIssue: String = "",
    val threads: List<NativeThread> = emptyList(),
    val pinnedThreads: Set<String> = emptySet(),
    val recentThreadIds: List<String> = emptyList(),
    val updatedThreads: Set<String> = emptySet(),
    val selectedThreadId: String? = null,
    val snapshot: ThreadSnapshot? = null,
    val commands: List<NativeCommand> = emptyList(),
    val localConfirmation: NativeCommand? = null,
    val createAgents: List<AgentOption> = emptyList(),
    val createWorkspaces: List<WorkspaceOption> = emptyList(),
    val creatingThread: Boolean = false,
    val historyThreads: List<HistoryThread> = emptyList(),
    val historyLoading: Boolean = false,
    val historyOpeningId: String? = null,
    val historyError: String = "",
    val fcmSupported: Boolean = false,
    val fcmEnabled: Boolean = false,
    val fcmBusy: Boolean = false,
    val fcmMessage: String = "",
    val capabilities: Set<String> = emptySet(),
    val instanceId: String? = null,
    val epoch: String? = null,
    val draft: String = "",
    val delivery: String = "",
    val issue: String = "",
    val sending: Boolean = false,
    val pendingReview: Boolean = false,
    val canRetry: Boolean = false,
    val elicitations: List<NativeElicitation> = emptyList(),
    val resolvingElicitations: Set<String> = emptySet(),
    val queuedMessages: List<NativeQueueEntry> = emptyList(),
    val editReview: NativeEditReview? = null,
    val threadSettings: NativeThreadSettings? = null,
    val projectFiles: List<NativeProjectFile> = emptyList(),
    val changes: List<NativeChange> = emptyList(),
    val changesRevision: String? = null,
    val terminals: List<NativeTerminal> = emptyList(),
    val terminalSnapshot: NativeTerminalSnapshot? = null,
    val terminalInputPending: Boolean = false,
    val creatingTerminal: Boolean = false,
    val terminalInputUncertain: Boolean = false,
    val terminalDelivery: String = "",
    val terminalAcceptedDraft: String? = null,
    val configuredTasks: List<NativeConfiguredTask> = emptyList(),
    val debuggerCatalog: List<NativeDebugScenario> = emptyList(),
    val debuggerSessions: List<NativeDebuggerSession> = emptyList(),
    val notificationsEnabled: Boolean = false,
    val appearance: String = "dark",
    val updatingModel: Boolean = false,
    val projectFolderEntries: List<NativeProjectFile>? = null,
    val projectFolderTruncated: Boolean = false,
    val projectFolderLoading: Boolean = false,
    val projectFolderError: String = "",
    val projectFolderPath: String = "",
    val projectFilesTruncated: Boolean = false,
    val projectFilesLoading: Boolean = false,
    val projectFilesError: String = "",
    val previewReadable: Boolean = false,
    val previewLoading: Boolean = false,
    val previewTruncated: Boolean = false,
    val previewTitle: String = "",
    val previewContent: String = "",
    val previewError: String = "",
    val contextPaths: Set<String> = emptySet(),
    val contextScope: List<String?> = emptyList(),
    val attachments: List<PromptImageAttachment> = emptyList(),
    val supportsImages: Boolean? = null,
    val updateCheckMode: UpdateCheckMode = UpdateCheckMode.ON_OPEN,
    val updateIntervalHours: Int = AppUpdater.DEFAULT_INTERVAL_HOURS,
    val availableUpdate: AppUpdateInfo? = null,
    val updateChecking: Boolean = false,
    val updateDownloading: Boolean = false,
    val updateProgress: Float? = null,
    val updateStatusMessage: String = "",
    val updateDismissedVersion: String? = null,
    val showWhatsNew: Boolean = false,
)

internal fun AppState.clearProjectAccess() = copy(
    contextPaths = emptySet(), contextScope = emptyList(), attachments = emptyList(), supportsImages = null,
    projectFiles = emptyList(), projectFilesLoading = false, projectFilesError = "", projectFilesTruncated = false,
    projectFolderEntries = null, projectFolderPath = "", projectFolderLoading = false, projectFolderError = "", projectFolderTruncated = false,
    previewTitle = "", previewContent = "", previewLoading = false, previewReadable = false, previewError = "", previewTruncated = false,
    terminalSnapshot = null, terminals = emptyList(), terminalInputPending = false, terminalInputUncertain = false,
    terminalDelivery = "", terminalAcceptedDraft = null,
)

internal fun projectAccessScope(state: AppState) = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
internal fun terminalDraftKey(state: AppState) = "draft.${state.profile?.gatewayId}.${state.targetId}.${state.instanceId}.${state.epoch}.${state.terminalSnapshot?.terminal?.id}"

class ZedLinkViewModel(application: Application) : AndroidViewModel(application) {
    private val terminalPreferences = application.getSharedPreferences("zedlink-terminal", 0)
    var state by mutableStateOf(AppState())
        private set
    // Isolated from AppState so typing in the composer does not recompose the message list.
    var draftText by mutableStateOf("")
        private set
    var notificationRevision by mutableStateOf(0)
        private set
    var notificationMessage by mutableStateOf("")
        private set
    fun notificationPermissionResult(allowed: Boolean) {
        notificationRevision++
        notificationMessage = if (allowed) "" else "Permission was not granted. Allow notifications in Android Settings."
        if (allowed) enableNotifications()
    }
    // Only UI lifecycle state is saved; pairing secrets remain memory-only.
    var pairingScanInFlight by mutableStateOf(false)
    var pairingScanIssue by mutableStateOf("")
        private set
    fun clearPairingScanIssue() { pairingScanIssue = "" }
    fun reportPairingScanIssue(message: String) {
        pairingScanInFlight = false
        pairingScanIssue = message
        state = state.clearProjectAccess().copy(selectedThreadId = null)
        pairingImportPending = true
        pairingImportRevision++
    }
    var pairingImportPending by mutableStateOf(false)
    var pairingImportRevision by mutableStateOf(0)
        private set
    fun importPairingLink(value: String) {
        runCatching { ConnectionLinks.parse(value) }.onSuccess { (profile, code) ->
            pairingScanIssue = ""
            pairingDraft = ConnectionDraft(endpoint = profile.endpoint, gateway = profile.gatewayId, code = code.orEmpty())
            state = state.clearProjectAccess().copy(selectedThreadId = null)
            pairingImportPending = true
            pairingImportRevision++
        }.onFailure { reportPairingScanIssue("Pairing link is invalid. Use the workstation QR or HTTPS pairing link.") }
    }
    var pairingDraft by mutableStateOf(ConnectionDraft())
    val approvalNotifications = ApprovalNotifications(application)
    private val lanDiscovery = LanDiscovery(application)
    fun enableNotifications() { approvalNotifications.enable(); state = state.copy(notificationsEnabled = true); approvalNotifications.update(state) }
    fun disableNotifications() { approvalNotifications.disable(); state = state.copy(notificationsEnabled = false) }
    private var directoryRequest = 0
    private var directoryJob: Job? = null
    private var previewRequest = 0
    private var previewJob: Job? = null
    private var client: GatewayClient? = null
    private var activeTlsPin: String? = null
    private var activeRouteEndpoint: String? = null
    var externalDraftRevision by mutableIntStateOf(0)
        private set
    private var draftPushJob: Job? = null
    private val draftPersistJobs = mutableMapOf<String, Job>()
    private var cachedDraftKeyScope: Triple<String?, String?, String?>? = null
    private var cachedDraftKey: String? = null
    private var draftSyncThreadId: String? = null
    private var draftSyncRevision: Long = 0L
    private var draftLastSyncedText: String = ""
    private var draftLastLocalEditAt: Long = 0L
    private var draftLastSentText: String = ""
    private var draftLastSentAt: Long = 0L
    private var suppressDraftPush: Boolean = false
    private var wsFailureStreak: Int = 0
    suspend fun renderMermaid(source: String): ByteArray? {
        if (!state.live || source.toByteArray(Charsets.UTF_8).size > 8 * 1024) return null
        val activeClient = client ?: return null
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        val result = runCatching { activeClient.rpc("diagram.render", JSONObject().put("source", source)) }.getOrNull() ?: return null
        if (activeClient !== client || scope != listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) return null
        if (result.optString("mime_type") != "image/png") return null
        val encoded = result.optString("png_base64")
        if (encoded.length > 960_000) return null
        val bytes = runCatching { android.util.Base64.decode(encoded, android.util.Base64.DEFAULT) }.getOrNull() ?: return null
        if (bytes.size !in 24..(700 * 1024) || !bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))) return null
        fun dimension(offset: Int): Long = (0..3).fold(0L) { value, index ->
            (value shl 8) or (bytes[offset + index].toLong() and 0xff)
        }
        return bytes.takeIf { dimension(16) in 1L..1200L && dimension(20) in 1L..800L }
    }
    private var pollJob: Job? = null
    private var connectionJob: Job? = null
    private var connectionGeneration = 0L
    private var eventSocket: WebSocket? = null
    private var eventStreamLive = false
    private var eventStreamGeneration = 0L
    private var pendingId: String? = null
    private var pendingText: String? = null
    private var pendingScope: List<String?>? = null
    private var pendingContextPaths: Set<String> = emptySet()
    private var pendingAttachments: List<PromptImageAttachment> = emptyList()
    private var pendingLocalConfirmed = false
    private var localConfirmationScope: List<String?>? = null
    private var localConfirmationText = ""
    private var lastCommandsRefresh = 0L
    private var recentlyClosedThreadId: String? = null
    private val preferences = application.getSharedPreferences("zedlink-profile", 0)

    init {
        DiagnosticLog.install(application)
        DiagnosticLog.record("app", "init v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        val saved = loadProfiles()
        val preferred = loadProfile(saved)
        AppUpdater.cleanupOldApks(application)
        val shouldShowWhatsNew = WhatsNew.shouldShowOnLaunch(preferences, BuildConfig.VERSION_CODE)
        if (!shouldShowWhatsNew && preferences.getInt(WhatsNew.KEY_LAST_SEEN_VERSION_CODE, 0) == 0) {
            WhatsNew.markSeen(preferences, BuildConfig.VERSION_CODE)
        }
        state = state.copy(
            profile = preferred,
            profiles = saved,
            notificationsEnabled = approvalNotifications.enabled,
            appearance = preferences.getString("appearance", "dark") ?: "dark",
            updateCheckMode = AppUpdater.readMode(application),
            updateIntervalHours = AppUpdater.readIntervalHours(application),
            updateDismissedVersion = AppUpdater.readDismissedVersion(application),
            showWhatsNew = shouldShowWhatsNew,
        )
        preferred?.let { profile ->
            if (TokenVault.read(application, profile.gatewayId) != null) connect()
        }
    }

    fun openWhatsNew() {
        state = state.copy(showWhatsNew = true)
    }

    fun dismissWhatsNew() {
        WhatsNew.markSeen(preferences, BuildConfig.VERSION_CODE)
        state = state.copy(showWhatsNew = false)
    }

    fun setUpdateCheckMode(mode: UpdateCheckMode) {
        AppUpdater.writeMode(getApplication(), mode)
        state = state.copy(updateCheckMode = mode)
    }

    fun setUpdateIntervalHours(hours: Int) {
        val clamped = AppUpdater.writeIntervalHours(getApplication(), hours)
        state = state.copy(updateIntervalHours = clamped)
    }

    fun dismissUpdateBanner() {
        val version = state.availableUpdate?.version ?: return
        AppUpdater.writeDismissedVersion(getApplication(), version)
        state = state.copy(updateDismissedVersion = version)
    }

    fun checkForUpdates(manual: Boolean = false) = viewModelScope.launch {
        if (state.updateChecking || state.updateDownloading) return@launch
        val app = getApplication<Application>()
        if (!manual && !AppUpdater.shouldAutoCheck(app)) return@launch
        state = state.copy(
            updateChecking = true,
            updateStatusMessage = if (manual) "Checking GitHub Releases…" else state.updateStatusMessage,
        )
        val result = AppUpdater.checkLatest(app)
        result.onSuccess { info ->
            val message = when {
                info != null -> "Update v${info.version} (${AppUpdater.currentFlavor()}) is available."
                manual -> "You're up to date (v${BuildConfig.VERSION_NAME})."
                else -> ""
            }
            state = state.copy(
                updateChecking = false,
                availableUpdate = info,
                updateStatusMessage = message,
            )
        }.onFailure { error ->
            state = state.copy(
                updateChecking = false,
                updateStatusMessage = if (manual) (error.message ?: "Update check failed.") else state.updateStatusMessage,
            )
        }
    }

    fun downloadAndInstallUpdate(context: android.content.Context) = viewModelScope.launch {
        val update = state.availableUpdate ?: return@launch
        if (state.updateDownloading) return@launch
        val appContext = context.applicationContext
        state = state.copy(
            updateDownloading = true,
            updateProgress = 0f,
            updateStatusMessage = "Downloading v${update.version}…",
        )
        try {
            val apkFile = AppUpdater.downloadVerifiedApk(appContext, update) { progress ->
                viewModelScope.launch {
                    if (state.updateDownloading) {
                        state = state.copy(updateProgress = progress)
                    }
                }
            }
            state = state.copy(
                updateDownloading = false,
                updateProgress = null,
                updateStatusMessage = "SHA-256 verified. Opening Android installer…",
            )
            when (val outcome = AppUpdater.launchInstaller(appContext, apkFile)) {
                UpdateInstallOutcome.InstallerLaunched -> {
                    state = state.copy(updateStatusMessage = "Installer opened for v${update.version}.")
                }
                UpdateInstallOutcome.NeedsInstallPermission -> {
                    state = state.copy(
                        updateStatusMessage = "Allow “Install unknown apps” for ZedLink, then tap Install update again.",
                    )
                }
                is UpdateInstallOutcome.Failed -> {
                    state = state.copy(updateStatusMessage = outcome.message)
                }
            }
        } catch (error: Exception) {
            DiagnosticLog.record("update", "install_failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            state = state.copy(
                updateDownloading = false,
                updateProgress = null,
                updateStatusMessage = error.message ?: "Could not download update.",
            )
        }
    }

    fun setAppearance(value: String) {
        if (value !in setOf("system", "dark", "light")) return
        preferences.edit().putString("appearance", value).apply()
        state = state.copy(appearance = value)
    }

    fun applyPairingLink(text: String): Pair<ConnectionProfile, String?> = GatewayClient.profileFromPairingLink(text)

    fun pair(profile: ConnectionProfile, code: String, deviceName: String, finished: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (state.connectionBusy || state.connecting) return@launch
        val generation = connectionGeneration
        state = state.copy(connectionBusy = true, connectionIssue = "")
        try {
            val (_, token, lanHint) = GatewayClient(profile, null).pair(code.trim(), deviceName.trim().ifBlank { "Android" })
            if (generation != connectionGeneration) return@launch
            TokenVault.write(getApplication(), profile.gatewayId, token)
            val enriched = if (lanHint != null) {
                profile.copy(lanTlsSha256 = lanHint.tlsSha256, lanPort = lanHint.port, lanMdnsHost = lanHint.mdnsHost)
            } else profile
            val saved = saveProfile(enriched)
            state = state.copy(profiles = loadProfiles(), connectionBusy = false)
            connect(saved)
            finished(true)
        } catch (error: Exception) {
            if (generation == connectionGeneration) {
                state = state.copy(connectionIssue = connectionFailure(error))
                finished(false)
            }
        } finally { if (generation == connectionGeneration) state = state.copy(connectionBusy = false) }
    }

    fun updateRoute(profile: ConnectionProfile, finished: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (state.connectionBusy || state.connecting) return@launch
        val generation = connectionGeneration
        state = state.copy(connectionBusy = true, connectionIssue = "")
        try {
            val info = GatewayClient(profile, null).discover()
            if (generation != connectionGeneration) return@launch
            if (!info.gatewayId.equals(profile.gatewayId, ignoreCase = true)) throw GatewayException("This address belongs to a different gateway. No credential was sent.")
            if (TokenVault.read(getApplication(), profile.gatewayId) == null) throw GatewayException("The saved credential is missing. Pair this device again.")
            val enriched = if (info.lan != null) {
                profile.copy(lanTlsSha256 = info.lan.tlsSha256, lanPort = info.lan.port, lanMdnsHost = info.lan.mdnsHost)
            } else profile
            val saved = saveProfile(enriched)
            state = state.copy(profiles = loadProfiles(), connectionBusy = false)
            connect(saved)
            finished(true)
        } catch (error: Exception) {
            if (generation == connectionGeneration) { state = state.copy(connectionIssue = connectionFailure(error)); finished(false) }
        } finally { if (generation == connectionGeneration) state = state.copy(connectionBusy = false) }
    }

    private fun updateProfileLanHint(profile: ConnectionProfile, lan: LanRouteHint?): ConnectionProfile {
        if (lan == null) return profile
        if (profile.lanTlsSha256 == lan.tlsSha256 && profile.lanPort == lan.port && profile.lanMdnsHost == lan.mdnsHost) return profile
        val updated = profile.copy(lanTlsSha256 = lan.tlsSha256, lanPort = lan.port, lanMdnsHost = lan.mdnsHost)
        val saved = saveProfile(updated)
        state = state.copy(profile = if (state.profile?.id == saved.id) saved else state.profile, profiles = loadProfiles())
        return saved
    }

    private suspend fun buildPreferredClient(profile: ConnectionProfile, token: String, targetId: String? = null): Pair<GatewayClient, ResolvedRoute> {
        val preferred = lanDiscovery.resolvePreferredRoute(profile)
        val primaryClient = GatewayClient(
            profile = profile.copy(endpoint = preferred.endpoint),
            token = token,
            targetId = targetId,
            tlsPinSha256 = preferred.tlsPinSha256,
        )
        return primaryClient to preferred
    }

    fun connect() {
        if (connectionJob?.isActive == true || state.connectionBusy) return
        requestedTerminalId = null
        // Cold-start notification intents consume their receipt after ViewModel initialization.
        approvalNotifications.clear(preserveReceipts = true)
        val initialProfile = state.profile ?: return
        pollJob?.cancel(); eventSocket?.cancel()
        val generation = ++connectionGeneration
        client = null; eventStreamLive = false; activeTlsPin = null; activeRouteEndpoint = null
        val token = TokenVault.read(getApplication(), initialProfile.gatewayId) ?: run {
            state = state.copy(status = "Pair this device", live = false, isDirectLan = false, connecting = false); return
        }
        connectionJob = viewModelScope.launch {
            state = state.copy(status = "Connecting…", live = false, isDirectLan = false, connecting = true, issue = "")
            try {
                var profile = initialProfile
                var (discovery, route) = buildPreferredClient(profile, token)
                val registry = try {
                    val gwInfo = discovery.verifyIdentity()
                    profile = updateProfileLanHint(profile, gwInfo.lan)
                    discovery.rpc("instance.list")
                } catch (lanError: Exception) {
                    if (!route.isDirectLan) throw lanError
                    lanDiscovery.clearCache(profile.gatewayId)
                    route = ResolvedRoute(profile.endpoint.trimEnd('/'), null, isDirectLan = false)
                    discovery = GatewayClient(profile, token)
                    val gwInfo = discovery.verifyIdentity()
                    profile = updateProfileLanHint(profile, gwInfo.lan)
                    discovery.rpc("instance.list")
                }
                if (generation != connectionGeneration) return@launch
                // Only probe Direct LAN a second time when a new/changed LAN hint was just learned over Remote.
                val lanHintChanged = profile.lanTlsSha256 != initialProfile.lanTlsSha256 || profile.lanPort != initialProfile.lanPort
                if (!route.isDirectLan && lanHintChanged && profile.lanTlsSha256 != null && profile.lanPort != null) {
                    val promoted = lanDiscovery.resolvePreferredRoute(profile, probeTimeoutMs = 1_200L)
                    if (promoted.isDirectLan) {
                        route = promoted
                    }
                }
                val targets = registry.optJSONArray("targets").objects().mapNotNull { row ->
                    val id = row.optString("target_id")
                    val label = row.optString("label")
                    if (id.isBlank() || label.isBlank()) null else ZedTarget(id, label, row.optBoolean("available"))
                }
                if (targets.isEmpty()) throw GatewayException("This gateway has no configured Zed targets.")
                val savedTarget = preferences.getString("target.${profile.gatewayId}", null)
                val preferredTarget = state.targetId ?: savedTarget ?: registry.optString("default_target_id").takeIf { it.isNotBlank() }
                // Show the discovered choices even when a formerly selected workspace was removed.
                state = state.copy(targets = targets)
                val selectedTarget = if (preferredTarget != null) {
                    targets.firstOrNull { it.id == preferredTarget }
                        ?: run {
                            state = state.clearProjectAccess().copy(targetId = null, instanceId = null, epoch = null,
                                selectedThreadId = null, threads = emptyList(), snapshot = null, capabilities = emptySet(),
                                commands = emptyList(), elicitations = emptyList(), queuedMessages = emptyList(), editReview = null)
                            throw GatewayException("The saved workspace is no longer configured. Choose a workspace in Connections.")
                        }
                } else targets.firstOrNull { it.available } ?: targets.first()
                preferences.edit().putString("target.${profile.gatewayId}", selectedTarget.id).apply()
                val next = GatewayClient(
                    profile = profile.copy(endpoint = route.endpoint),
                    token = token,
                    targetId = selectedTarget.id,
                    tlsPinSha256 = route.tlsPinSha256,
                )
                val info = next.rpc("instance.info")
                if (generation != connectionGeneration) return@launch
                client = next
                activeTlsPin = route.tlsPinSha256
                activeRouteEndpoint = route.endpoint
                val sameEpoch = state.targetId == selectedTarget.id && state.instanceId == info.getString("instance_id") && state.epoch == info.getString("epoch")
                if (!sameEpoch) state = state.clearProjectAccess().copy(
                    snapshot = null,
                    commands = emptyList(),
                    threadSettings = null,
                    elicitations = emptyList(),
                    queuedMessages = emptyList(),
                    editReview = null,
                )
                state = state.copy(
                    status = "Loading sessions…", live = false, isDirectLan = route.isDirectLan, activeEndpoint = route.endpoint, connecting = true,
                    targets = targets, targetId = selectedTarget.id,
                    instanceId = info.getString("instance_id"), epoch = info.getString("epoch"),
                    capabilities = info.optJSONArray("capabilities").strings().toSet(), issue = "",
                )
                loadThreads()
                if (generation != connectionGeneration) return@launch
                if (state.selectedThreadId != null) loadSnapshot(state.selectedThreadId!!)
                if (generation != connectionGeneration) return@launch
                state = state.copy(status = if (route.isDirectLan) "Connected · Direct LAN" else "Connected · Remote", live = true, isDirectLan = route.isDirectLan, activeEndpoint = route.endpoint, connecting = false)
                DiagnosticLog.record("conn", "connected route=${if (route.isDirectLan) "direct_lan" else "remote"} caps=${state.capabilities.size}")
                pollJob = viewModelScope.launch { poll(generation) }
                if (state.selectedThreadId != null) restoreReceipt()
                refreshFcmStatus()
            } catch (error: Exception) {
                DiagnosticLog.record("conn", "connect_failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                if (generation == connectionGeneration) state = state.copy(status = "Connection failed", live = false, isDirectLan = false, connecting = false, issue = connectionFailure(error))
            }
        }
    }

    fun refresh() = connect()

    fun loadCreateOptions() = viewModelScope.launch {
        if ("thread.create.options" !in state.capabilities) {
            state = state.copy(createAgents = listOf(AgentOption("zed-agent", "Zed Agent", "zed")), createWorkspaces = emptyList())
            return@launch
        }
        val activeClient = client ?: return@launch
        try {
            val result = activeClient.rpc("thread.create.options", JSONObject()
                .put("instance_id", state.instanceId).put("epoch", state.epoch))
            checkIdentity(result)
            val agents = result.optJSONArray("agents").objects().mapNotNull { row ->
                val id = row.optString("id"); val name = row.optString("name")
                if (id.isBlank() || name.isBlank()) null else AgentOption(id, name, row.optString("kind", "external_acp"))
            }
            val workspaces = result.optJSONArray("projects").objects().mapNotNull { row ->
                val root = row.optStringOrNull("project_root")
                if (root == null) null else WorkspaceOption(
                    row.optStringOrNull("workspace_id").orEmpty(),
                    row.optStringOrNull("name") ?: root.trimEnd('/').substringAfterLast('/').ifBlank { root },
                    root,
                )
            }
            state = state.copy(createAgents = agents, createWorkspaces = workspaces)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun createThread(title: String, agentId: String, workspace: WorkspaceOption? = null) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        val generation = connectionGeneration
        if (state.creatingThread || "thread.create" !in state.capabilities) return@launch
        val requestId = UUID.randomUUID().toString()
        state = state.copy(creatingThread = true, issue = "")
        try {
            repeat(40) {
                if (generation != connectionGeneration || activeClient !== client) return@launch
                val params = JSONObject().put("instance_id", instance).put("epoch", epoch)
                    .put("title", title.trim().ifEmpty { JSONObject.NULL }).put("agent_id", agentId)
                    .apply {
                        workspace?.let {
                            put("project_root", it.projectRoot)
                            if (it.workspaceId.isNotBlank()) put("workspace_id", it.workspaceId)
                        }
                    }
                val result = activeClient.rpc("thread.create", params, requestId)
                if (generation != connectionGeneration || activeClient !== client) return@launch
                if (result.optString("outcome") == "ready" && result.optString("thread_id").isNotBlank()) {
                    loadThreads(); selectThread(result.getString("thread_id")); return@launch
                }
                if (result.optString("outcome") != "creating") throw GatewayException("Zed returned an invalid creation state.")
                delay(250)
            }
            throw GatewayException("Zed is still creating the session. Refresh to check its status.")
        } catch (error: Exception) { if (generation == connectionGeneration) state = state.copy(issue = error.message.orEmpty()) }
        finally { if (generation == connectionGeneration) state = state.copy(creatingThread = false) }
    }

    fun loadHistoryList() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val generation = connectionGeneration
        if (!state.live || "thread.history_list" !in state.capabilities) return@launch
        state = state.copy(historyLoading = true, historyError = "")
        try {
            val result = activeClient.rpc("thread.history_list", JSONObject())
            if (generation != connectionGeneration || activeClient !== client) return@launch
            checkIdentity(result)
            val rows = result.optJSONArray("threads").objects().mapNotNull { row ->
                val historyId = row.optStringOrNull("history_id")
                if (historyId == null) null else HistoryThread(
                    id = historyId,
                    title = row.optStringOrNull("title") ?: "Untitled Agent thread",
                    updatedAtMs = row.optLong("updated_at_ms", 0L).takeIf { it > 0L },
                    projectName = row.optStringOrNull("project_name"),
                    projectRoot = row.optStringOrNull("project_root"),
                    workspaceOpen = row.optBoolean("workspace_open", true),
                )
            }
            state = state.copy(historyThreads = rows, historyLoading = false)
        } catch (error: Exception) {
            if (generation == connectionGeneration) {
                state = state.copy(historyLoading = false, historyError = error.message ?: "Could not load history.")
            }
        }
    }

    fun openHistoryThread(entry: HistoryThread, onOpened: () -> Unit = {}) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        val generation = connectionGeneration
        if (!state.live || state.historyOpeningId != null || "thread.open_history" !in state.capabilities) return@launch
        val requestId = UUID.randomUUID().toString()
        state = state.copy(historyOpeningId = entry.id, historyError = "")
        try {
            repeat(120) {
                if (generation != connectionGeneration || activeClient !== client) return@launch
                val result = activeClient.rpc("thread.open_history", JSONObject()
                    .put("instance_id", instance).put("epoch", epoch).put("history_id", entry.id), requestId)
                if (generation != connectionGeneration || activeClient !== client) return@launch
                if (result.optString("outcome") == "ready" && result.optString("thread_id").isNotBlank()) {
                    val openedId = result.getString("thread_id")
                    loadThreads()
                    if (generation != connectionGeneration || activeClient !== client) return@launch
                    state = state.copy(historyOpeningId = null)
                    if (state.threads.any { it.id == openedId }) {
                        selectThread(openedId)
                        onOpened()
                    } else {
                        state = state.copy(historyError = "Saved chat opened in Zed, but is not yet exposed. Refresh sessions.")
                    }
                    return@launch
                }
                if (result.optString("outcome") != "loading") throw GatewayException("Zed returned an invalid history open state.")
                delay(500)
            }
            throw GatewayException("Timed out waiting for Zed to open the saved chat.")
        } catch (error: Exception) {
            if (generation == connectionGeneration) {
                state = state.copy(historyOpeningId = null, historyError = error.message ?: "Could not open saved chat.")
            }
        } finally {
            if (state.historyOpeningId == entry.id) state = state.copy(historyOpeningId = null)
        }
    }

    fun selectTarget(id: String) {
        if (state.connecting || state.connectionBusy) return
        approvalNotifications.clear(); directoryRequest += 1; previewRequest += 1
        val target = state.targets.firstOrNull { it.id == id && it.available } ?: return
        val profile = state.profile ?: return
        pollJob?.cancel(); client = null; pendingId = null; pendingText = null
        preferences.edit().putString("target.${profile.gatewayId}", target.id).apply()
        state = state.clearProjectAccess().copy(
            targetId = target.id,
            delivery = "",
            sending = false,
            pendingReview = false,
            canRetry = false,
            elicitations = emptyList(),
            queuedMessages = emptyList(),
            editReview = null,
            threadSettings = null,
            threads = emptyList(),
            selectedThreadId = null,
            updatedThreads = emptySet(),
            pinnedThreads = emptySet(),
            snapshot = null,
            commands = emptyList(),
            instanceId = null,
            epoch = null,
            live = false,
        )
        connect()
    }

    fun connect(profile: ConnectionProfile) {
        if (state.connectionBusy || state.connecting) return
        connectionGeneration++; connectionJob?.cancel(); connectionJob = null
        if (state.profile?.gatewayId?.equals(profile.gatewayId, true) != true) {
            pollJob?.cancel(); client = null; pendingId = null; pendingText = null
            state = state.clearProjectAccess().copy(
                profile = profile,
                threads = emptyList(),
                selectedThreadId = null,
                updatedThreads = emptySet(),
                pinnedThreads = emptySet(),
                snapshot = null,
                commands = emptyList(),
                capabilities = emptySet(),
                targets = emptyList(),
                targetId = null,
                instanceId = null,
                epoch = null,
                issue = "",
                delivery = "",
                sending = false,
                pendingReview = false,
                canRetry = false,
                fcmSupported = false,
                fcmEnabled = false,
                fcmMessage = "",
            )
        }
        state = state.copy(profile = profile)
        preferences.edit().putString("active_profile", profile.id).putString("active_gateway", profile.gatewayId).apply()
        connect()
    }

    fun selectThread(id: String) = viewModelScope.launch {
        if (state.threads.none { it.id == id }) return@launch
        if (recentlyClosedThreadId == id) recentlyClosedThreadId = null
        if (state.selectedThreadId != id) {
            childHistory.clear()
            resetDraftSync(id)
        }
        approvalNotifications.cancelFcmThreadNotification(id)
        val recent = (listOf(id) + state.recentThreadIds.filter { it != id }).take(20)
        preferences.edit().putString(sessionRecentKey(), recent.joinToString("\n")).apply()
        val generation = connectionGeneration
        val draft = resolveDraftStorageKey(state.profile?.gatewayId, state.targetId, id)?.let { preferences.getString(it, "") }.orEmpty()
        draftText = draft
        externalDraftRevision++
        previewJob?.cancel(); directoryJob?.cancel()
        previewRequest += 1; directoryRequest += 1
        state = state.clearProjectAccess().copy(
            selectedThreadId = id,
            recentThreadIds = recent,
            snapshot = null,
            commands = emptyList(),
            elicitations = emptyList(),
            queuedMessages = emptyList(),
            editReview = null,
            threadSettings = null,
            delivery = "",
            pendingReview = false,
            canRetry = false,
            issue = "",
            sending = false,
            updatedThreads = state.updatedThreads - id,
        )
        restoreReceipt()
        runCatching { loadSnapshot(id); if (generation == connectionGeneration && state.selectedThreadId == id) loadCommands(id) }
            .onFailure { if (generation == connectionGeneration && state.selectedThreadId == id) state = state.copy(issue = it.message.orEmpty()) }
        if (generation == connectionGeneration && state.selectedThreadId == id) startEventStream(id)
    }

    fun closeThread() {
        val closedId = state.selectedThreadId
        recentlyClosedThreadId = closedId
        eventStreamGeneration++
        draftPushJob?.cancel()
        draftPushJob = null
        approvalNotifications.cancelFcmThreadNotification(closedId)
        approvalNotifications.clear()
        eventSocket?.cancel()
        eventSocket = null
        eventStreamLive = false
        state = state.clearProjectAccess().copy(
            selectedThreadId = null,
            snapshot = null,
            commands = emptyList(),
            delivery = "",
            pendingReview = false,
            canRetry = false,
            updatedThreads = state.updatedThreads - setOfNotNull(closedId),
        )
    }

    private suspend fun pullRemoteDraft(threadId: String) {
        val activeClient = client ?: return
        if ("thread.draft" !in state.capabilities || state.selectedThreadId != threadId) return
        val result = runCatching { activeClient.rpc("thread.draft", JSONObject().put("thread_id", threadId)) }.getOrNull() ?: return
        if (state.selectedThreadId != threadId) return
        applyRemoteDraft(
            threadId,
            if (result.isNull("text")) null else result.optString("text"),
            result.optLong("revision", 0L),
            result.optBoolean("has_mentions", false),
        )
    }

    private fun startEventStream(threadId: String) {
        val streamGeneration = ++eventStreamGeneration
        eventSocket?.cancel()
        val activeClient = client ?: return
        val generation = connectionGeneration
        eventSocket = activeClient.eventStream(threadId, state.snapshot?.lastSequence ?: 0, { result ->
            viewModelScope.launch {
                if (streamGeneration != eventStreamGeneration || generation != connectionGeneration || activeClient !== client || state.selectedThreadId != threadId) return@launch
                eventStreamLive = true
                wsFailureStreak = 0
                if (state.issue.startsWith("Live updates reconnecting") || state.issue.contains("timed out", true)) {
                    state = state.copy(issue = "")
                }
                runCatching {
                    checkIdentity(result)
                    val events = result.optJSONArray("events").objects()
                    if (events.isEmpty()) return@runCatching
                    approvalNotifications.notifyTurnEvents(state, threadId, events)
                    if (events.any { it.optString("kind") == "entry.removed" }) {
                        state = state.copy(snapshot = null)
                    }
                    val hasDraftChange = events.any { it.optString("kind") == "draft.changed" }
                    val hasNonDraftEvent = events.any { it.optString("kind") != "draft.changed" }
                    if (hasDraftChange) pullRemoteDraft(threadId)
                    if (hasNonDraftEvent) loadSnapshot(threadId)
                }
                    .onFailure { err ->
                        if (err.message?.contains("Desktop Zed restarted") == true) {
                            connect()
                        } else {
                            state = state.copy(issue = err.message.orEmpty())
                        }
                    }
            }
        }, { error -> viewModelScope.launch {
            if (streamGeneration != eventStreamGeneration || generation != connectionGeneration || activeClient !== client || state.selectedThreadId != threadId) return@launch
            eventStreamLive = false
            wsFailureStreak++
            DiagnosticLog.record("ws", "error streak=$wsFailureStreak ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            if (state.selectedThreadId == threadId) {
                state = state.copy(issue = "Live updates reconnecting: ${error.message}")
                if (wsFailureStreak >= 2 && error !is GatewayException) {
                    wsFailureStreak = 0
                    if (attemptRouteFailover(generation)) return@launch
                }
                delay(1_500)
                if (streamGeneration == eventStreamGeneration && generation == connectionGeneration && activeClient === client && state.selectedThreadId == threadId && !eventStreamLive) startEventStream(threadId)
            }
        } })
    }

    fun renameSelectedThread(proposedTitle: String) = viewModelScope.launch {
        val title = proposedTitle.trim()
        val activeClient = client ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        if (title.isEmpty() || "thread.rename" !in state.capabilities) return@launch
        try {
            val result = activeClient.rpc("thread.rename", JSONObject()
                .put("instance_id", instance).put("epoch", epoch)
                .put("thread_id", threadId).put("title", title))
            if (result.optString("outcome") != "requested") throw GatewayException("Zed did not accept the title change.")
            loadThreads()
            state = state.copy(delivery = "Session renamed in desktop Zed.", issue = "")
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun unexposeSelectedThread() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        if ("thread.unexpose" !in state.capabilities) return@launch
        try {
            val result = activeClient.rpc("thread.unexpose", JSONObject()
                .put("instance_id", instance).put("epoch", epoch).put("thread_id", threadId))
            if (result.optString("outcome") != "unexposed") throw GatewayException("Zed did not stop exposure.")
            closeThread()
            state = state.copy(delivery = "Remote exposure stopped. The Agent thread remains open in desktop Zed.", issue = "")
            loadThreads()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    private fun resolveDraftStorageKey(gateway: String?, target: String?, thread: String?): String? {
        val scope = Triple(gateway, target, thread)
        if (cachedDraftKeyScope == scope) return cachedDraftKey
        val key = draftStorageKey(gateway, target, thread)
        cachedDraftKeyScope = scope
        cachedDraftKey = key
        return key
    }

    private fun persistDraftDebounced(key: String?, value: String) {
        if (key == null) return
        draftPersistJobs[key]?.cancel()
        val job = viewModelScope.launch {
            delay(250)
            withContext(Dispatchers.IO) {
                preferences.edit().putString(key, value).apply()
            }
            if (draftPersistJobs[key] === coroutineContext[Job]) {
                draftPersistJobs.remove(key)
            }
        }
        draftPersistJobs[key] = job
    }

    private fun resetDraftSync(threadId: String?) {
        draftPushJob?.cancel()
        draftPushJob = null
        draftSyncThreadId = threadId
        draftSyncRevision = 0L
        draftLastSyncedText = ""
        draftLastLocalEditAt = 0L
    }

    private fun applyRemoteDraft(threadId: String, text: String?, revision: Long, hasMentions: Boolean) {
        if (threadId != state.selectedThreadId || hasMentions || text == null) return
        if (draftSyncThreadId != threadId) resetDraftSync(threadId)
        if (revision < draftSyncRevision) return
        if (draftLastSentText.isNotEmpty() && text == draftLastSentText && System.currentTimeMillis() - draftLastSentAt < 10_000L) {
            return
        }
        val current = draftText
        if (current == text) {
            draftLastSyncedText = text
            draftSyncRevision = maxOf(draftSyncRevision, revision)
            return
        }
        // Preserve a locally persisted offline draft when desktop reports an unedited empty draft.
        if (text.isEmpty() && revision == 0L && current.isNotEmpty() && draftLastSyncedText.isEmpty()) {
            return
        }
        val activelyTyping = draftPushJob?.isActive == true || (System.currentTimeMillis() - draftLastLocalEditAt < 2_000L)
        if (activelyTyping) return
        val hasUnsyncedLocal = current.isNotEmpty() && current != draftLastSyncedText && draftLastLocalEditAt > 0L
        if (hasUnsyncedLocal) return
        suppressDraftPush = true
        draftText = text
        externalDraftRevision++
        persistDraftDebounced(resolveDraftStorageKey(state.profile?.gatewayId, state.targetId, threadId), text)
        suppressDraftPush = false
        draftLastSyncedText = text
        draftSyncRevision = maxOf(draftSyncRevision, revision)
    }

    private fun clearRemoteDraft(threadId: String) {
        val activeClient = client ?: return
        val instance = state.instanceId ?: return
        val epoch = state.epoch ?: return
        if ("thread.draft.set" !in state.capabilities) return
        viewModelScope.launch {
            runCatching {
                val res = activeClient.rpc("thread.draft.set", JSONObject()
                    .put("instance_id", instance).put("epoch", epoch)
                    .put("thread_id", threadId).put("text", ""))
                val rev = res.optLong("revision", 0L)
                if (draftSyncThreadId == threadId && rev > 0L) {
                    draftSyncRevision = maxOf(draftSyncRevision, rev)
                    draftLastSyncedText = ""
                }
            }
        }
    }

    fun replaceDraft(value: String) {
        if (draftText == value) return
        setDraft(value)
        externalDraftRevision++
    }

    fun setDraft(value: String) {
        if (draftText == value) return
        draftText = value
        val threadId = state.selectedThreadId
        persistDraftDebounced(resolveDraftStorageKey(state.profile?.gatewayId, state.targetId, threadId), value)
        if (suppressDraftPush || threadId == null || !state.live || "thread.draft.set" !in state.capabilities) return
        if (draftSyncThreadId != threadId) resetDraftSync(threadId)
        draftLastLocalEditAt = System.currentTimeMillis()
        draftPushJob?.cancel()
        val activeClient = client ?: return
        val instance = state.instanceId ?: return
        val epoch = state.epoch ?: return
        draftPushJob = viewModelScope.launch {
            delay(450)
            if (state.selectedThreadId != threadId || value == draftLastSyncedText) return@launch
            runCatching {
                val res = activeClient.rpc("thread.draft.set", JSONObject()
                    .put("instance_id", instance).put("epoch", epoch)
                    .put("thread_id", threadId).put("text", value))
                if (draftSyncThreadId == threadId) {
                    draftLastSyncedText = value
                    val rev = res.optLong("revision", 0L)
                    if (rev > 0L) draftSyncRevision = maxOf(draftSyncRevision, rev)
                }
            }
        }
    }

    fun reportIssue(message: String) {
        if (message.isNotBlank()) DiagnosticLog.record("issue", message)
        state = state.copy(issue = message)
    }

    fun addImage(data: ByteArray) {
        if ("thread.attachments" !in state.capabilities || state.supportsImages == false) {
            reportIssue("This thread or model does not support image attachments.")
            return
        }
        val maxTotalBytes = 1_350 * 1024
        val existingBytes = state.attachments.sumOf { it.data.size }
        if (data.size > 1024 * 1024 || state.attachments.size + state.contextPaths.size >= 8) {
            reportIssue("Use at most eight attachments, each image up to 1 MiB.")
            return
        }
        if (existingBytes + data.size > maxTotalBytes) {
            reportIssue("Combined image attachments exceed the 1.35 MiB request limit. Send these first or remove an image.")
            return
        }
        state = state.copy(attachments = state.attachments + PromptImageAttachment(
            name = "image-${state.attachments.size + 1}.jpg", mimeType = "image/jpeg", data = data))
    }

    fun removeImage(id: String) { state = state.copy(attachments = state.attachments.filterNot { it.id == id }) }

    fun insertCommand(command: NativeCommand) = replaceDraft("/${command.name}${if (command.requiresArgument) " " else ""}")

    fun prepareSubagentTask() = replaceDraft("Use the native spawn_agent tool to delegate the following task to a child Zed Agent. Keep the child scoped to this project and return its result in this conversation:\n\nTask: ")

    fun dismissLocalCommand() { state = state.copy(localConfirmation = null) }
    fun confirmLocalCommand() {
        if (state.localConfirmation == null || draftText.trim() != localConfirmationText || localConfirmationScope != listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) { dismissLocalCommand(); return }
        dismissLocalCommand(); send(localConfirmed = true)
    }

    private fun receiptKey(): String? =
        resolveDraftStorageKey(state.profile?.gatewayId, state.targetId, state.selectedThreadId)?.let { "receipt.$it" }

    fun restoreReceipt() {
        val key = receiptKey() ?: return
        val saved = preferences.getString(key, null) ?: return
        val receipt = runCatching { JSONObject(saved) }.getOrNull()
        val scope = projectAccessScope(state)
        val id = receipt?.optString("id").orEmpty()
        val same = receipt?.optString("instance") == state.instanceId && receipt?.optString("epoch") == state.epoch
        state = state.copy(
            pendingReview = true,
            sending = false,
            canRetry = same && pendingScope == scope && pendingId == id && pendingText != null,
            delivery = "Delivery unknown. Check the desktop conversation. Nothing was resent.",
        )
        val active = client ?: return
        if (!same || id.isBlank()) return
        viewModelScope.launch {
            val result = runCatching {
                active.rpc(
                    "request.status",
                    JSONObject()
                        .put("instance_id", scope[2])
                        .put("epoch", scope[3])
                        .put("original_request_id", id),
                )
            }.getOrNull()
            if (active !== client || scope != projectAccessScope(state) || preferences.getString(key, null) != saved || state.sending) {
                return@launch
            }
            if (result?.optBoolean("known") == true) {
                state = state.copy(
                    delivery = "Zed recorded this request (${result.optString("outcome")}). Check the conversation before clearing.",
                    canRetry = false,
                )
            }
        }
    }

    fun acknowledgeReceipt() {
        if (state.sending || !state.pendingReview) return
        val key = receiptKey() ?: return
        preferences.edit().remove(key).apply()
        pendingId = null
        pendingText = null
        pendingAttachments = emptyList()
        pendingContextPaths = emptySet()
        state = state.copy(
            pendingReview = false,
            canRetry = false,
            delivery = "Cleared locally. Nothing was resent.",
        )
    }

    fun send(localConfirmed: Boolean = false) = viewModelScope.launch {
        val text = draftText.trim()
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        val activeClient = client ?: return@launch
        val generation = connectionGeneration
        val submissionScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
        val submittedDraft = draftText
        fun sameScope() = generation == connectionGeneration &&
            submissionScope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (state.sending) return@launch
        val key = receiptKey() ?: return@launch
        if (preferences.contains(key)) {
            restoreReceipt()
            return@launch
        }
        if ((text.isEmpty() && state.attachments.isEmpty() && state.contextPaths.isEmpty()) || state.sending || !state.live) return@launch
        val command = state.commands.firstOrNull { "/${it.name}" == text && it.execution == "local" }
        if (command != null && !localConfirmed) {
            localConfirmationText = text
            localConfirmationScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
            state = state.copy(localConfirmation = command); return@launch
        }
        if (command != null && (state.contextPaths.isNotEmpty() || state.attachments.isNotEmpty())) { state = state.copy(issue = "Run local commands without attachments."); return@launch }
        if (state.contextPaths.isNotEmpty() && scopedAttachments(state.contextPaths, state.contextScope, projectAccessScope(state)).isEmpty()) {
            state = state.copy(contextPaths = emptySet(), contextScope = emptyList(), issue = "Attached files belong to another session. Select files again before sending.")
            return@launch
        }
        if (state.contextPaths.isNotEmpty() && "thread.attachments" !in state.capabilities) {
            state = state.copy(contextPaths = emptySet(), contextScope = emptyList(), issue = "Prompt attachments are unavailable in this Zed session. Your message was not sent; send it without attachments or enable them in desktop Zed.")
            return@launch
        }
        if (state.attachments.isNotEmpty() && ("thread.attachments" !in state.capabilities || state.supportsImages == false)) {
            state = state.copy(issue = "The selected model does not support images. Remove the image or select a supported model.")
            return@launch
        }
        val effectiveText = when {
            text.isNotEmpty() -> text
            state.attachments.size == 1 -> "Attached image."
            state.attachments.size > 1 -> "Attached ${state.attachments.size} images."
            else -> "Attached context."
        }
        pendingLocalConfirmed = localConfirmed
        val requestId = UUID.randomUUID().toString()
        pendingId = requestId; pendingText = effectiveText
        pendingScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
        pendingContextPaths = state.contextPaths.toSet()
        pendingAttachments = state.attachments.toList()
        state = state.copy(sending = true, delivery = "Sending to native Zed…")
        val receipt = JSONObject().put("id", requestId).put("instance", instance).put("epoch", epoch).toString()
        val recorded = withContext(Dispatchers.IO) { preferences.edit().putString(key, receipt).commit() }
        if (!sameScope() || pendingId != requestId || !recorded) {
            if (preferences.getString(key, null) == receipt) preferences.edit().remove(key).apply()
            if (sameScope()) state = state.copy(sending = false, delivery = "Could not record delivery. Message was not sent.")
            else if (state.sending && state.selectedThreadId == threadId) state = state.copy(sending = false)
            return@launch
        }
        try {
            val result = activeClient.rpc("thread.send", JSONObject()
                .put("instance_id", instance).put("epoch", epoch).put("thread_id", threadId).put("text", effectiveText)
                .apply {
                    if (pendingContextPaths.isNotEmpty()) put("context_paths", JSONArray(pendingContextPaths.toList()))
                    if (pendingAttachments.isNotEmpty()) put("uploads", JSONArray(pendingAttachments.map { image -> JSONObject()
                        .put("name", image.name).put("mime_type", image.mimeType)
                        .put("data", Base64.encodeToString(image.data, Base64.NO_WRAP)) }))
                    if (pendingLocalConfirmed) put("local_confirmed", true)
                }, requestId)
            if (!sameScope() || pendingId != requestId) {
                if (state.sending && state.selectedThreadId == threadId) state = state.copy(sending = false)
                return@launch
            }
            val sentContextPaths = pendingContextPaths
            val sentImageIds = pendingAttachments.map { it.id }.toSet()
            preferences.edit().remove(key).apply()
            pendingId = null; pendingText = null
            pendingContextPaths = emptySet(); pendingAttachments = emptyList()
            draftPushJob?.cancel()
            draftPushJob = null
            draftLastSentText = effectiveText
            draftLastSentAt = System.currentTimeMillis()
            if (draftText == submittedDraft) {
                suppressDraftPush = true
                replaceDraft("")
                suppressDraftPush = false
                draftLastSyncedText = ""
                clearRemoteDraft(threadId)
            }
            state = state.copy(sending = false, pendingReview = false, canRetry = false,
                contextPaths = if (state.contextPaths == sentContextPaths) emptySet() else state.contextPaths,
                attachments = state.attachments.filterNot { it.id in sentImageIds },
                delivery = if (result.optString("outcome") == "queued")
                "Queued in desktop Zed." else "Received by desktop Zed. Watching native progress.")
            if (result.optString("outcome") == "local_completed" || result.optString("outcome") == "desktop_review_required") {
                state = state.copy(delivery = if (text == "/not-helpful") "Complete the feedback form in desktop Zed." else "Desktop action completed.")
                if (text == "/remote-control") { closeThread(); loadThreads(); return@launch }
            }
            loadSnapshot(threadId)
        } catch (error: Exception) {
            if (!sameScope() || pendingId != requestId) {
                if (state.sending && state.selectedThreadId == threadId) state = state.copy(sending = false)
                return@launch
            }
            val rejectedCode = (error as? GatewayException)?.code
            DiagnosticLog.record(
                "send",
                "failed code=${rejectedCode ?: error.javaClass.simpleName} has_text=${text.isNotEmpty()} images=${pendingAttachments.size} files=${pendingContextPaths.size}: ${error.message.orEmpty()}",
            )
            val deterministicRejection = rejectedCode in setOf(
                "INVALID_REQUEST",
                "PAYLOAD_TOO_LARGE",
                "UNSUPPORTED_FILE",
                "UNSUPPORTED_CAPABILITY",
                "THREAD_NOT_EXPOSED",
                "RATE_LIMITED",
            )
            if (deterministicRejection) {
                preferences.edit().remove(key).apply()
                pendingId = null; pendingText = null
                pendingContextPaths = emptySet(); pendingAttachments = emptyList()
                state = state.copy(
                    sending = false,
                    pendingReview = false,
                    canRetry = false,
                    delivery = "",
                    issue = "Message not sent: ${error.message ?: rejectedCode}.",
                )
            } else {
                state = state.copy(
                    sending = false,
                    pendingReview = true,
                    canRetry = true,
                    delivery = "Delivery unknown: ${error.message}. Check desktop Zed before retrying.",
                )
            }
        }
    }

    fun retryPending() = viewModelScope.launch {
        if (!state.canRetry) return@launch
        val id = pendingId ?: return@launch
        val text = pendingText ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        val activeClient = client ?: return@launch
        if (state.sending || !state.live) return@launch
        val generation = connectionGeneration
        val retryScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
        val retryDraft = draftText
        fun sameScope() = generation == connectionGeneration && pendingId == id &&
            retryScope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (pendingScope != listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)) {
            state = state.copy(delivery = "Delivery remains unknown for the original Zed instance/session. The request was not resent.")
            return@launch
        }
        state = state.copy(sending = true)
        try {
            activeClient.rpc("thread.send", JSONObject().put("instance_id", instance).put("epoch", epoch)
                .put("thread_id", threadId).put("text", text).apply {
                    if (pendingContextPaths.isNotEmpty()) put("context_paths", JSONArray(pendingContextPaths.toList()))
                    if (pendingAttachments.isNotEmpty()) put("uploads", JSONArray(pendingAttachments.map { image -> JSONObject()
                        .put("name", image.name).put("mime_type", image.mimeType)
                        .put("data", Base64.encodeToString(image.data, Base64.NO_WRAP)) }))
                    if (pendingLocalConfirmed) put("local_confirmed", true)
                }, id)
            if (!sameScope()) {
                if (state.sending && state.selectedThreadId == threadId) state = state.copy(sending = false)
                return@launch
            }
            val sentContextPaths = pendingContextPaths
            val sentImageIds = pendingAttachments.map { it.id }.toSet()
            receiptKey()?.let { preferences.edit().remove(it).apply() }
            pendingId = null; pendingText = null
            pendingContextPaths = emptySet(); pendingAttachments = emptyList()
            draftPushJob?.cancel()
            draftPushJob = null
            draftLastSentText = text
            draftLastSentAt = System.currentTimeMillis()
            if (draftText == retryDraft && retryDraft.trim() == text) {
                suppressDraftPush = true
                replaceDraft("")
                suppressDraftPush = false
                draftLastSyncedText = ""
                clearRemoteDraft(threadId)
            }
            state = state.copy(sending = false, pendingReview = false, canRetry = false,
                contextPaths = if (state.contextPaths == sentContextPaths) emptySet() else state.contextPaths,
                attachments = state.attachments.filterNot { it.id in sentImageIds }, delivery = "Request reached desktop Zed.")
            loadSnapshot(threadId)
        } catch (error: Exception) {
            if (!sameScope()) {
                if (state.sending && state.selectedThreadId == threadId) state = state.copy(sending = false)
                return@launch
            }
            val rejectedCode = (error as? GatewayException)?.code
            val deterministicRejection = rejectedCode in setOf(
                "INVALID_REQUEST",
                "PAYLOAD_TOO_LARGE",
                "UNSUPPORTED_FILE",
                "UNSUPPORTED_CAPABILITY",
                "THREAD_NOT_EXPOSED",
                "RATE_LIMITED",
            )
            if (deterministicRejection) {
                receiptKey()?.let { preferences.edit().remove(it).apply() }
                pendingId = null; pendingText = null
                pendingContextPaths = emptySet(); pendingAttachments = emptyList()
                state = state.copy(sending = false, pendingReview = false, canRetry = false, delivery = "", issue = "Message not sent: ${error.message ?: rejectedCode}.")
            } else {
                state = state.copy(sending = false, pendingReview = true, canRetry = true, issue = error.message.orEmpty())
            }
        }
    }

    fun cancel() = viewModelScope.launch {
        val snapshot = state.snapshot ?: return@launch
        val turn = snapshot.currentTurnId ?: return@launch
        try {
            client?.rpc("thread.cancel", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", snapshot.threadId).put("turn_id", turn))
            state = state.copy(delivery = "Stop requested for this desktop Zed turn.")
            loadSnapshot(snapshot.threadId)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun loadEarlierHistory() = viewModelScope.launch {
        val old = state.snapshot ?: return@launch
        val activeClient = client ?: return@launch
        if (old.entryStartIndex <= 0 || "thread.history" !in state.capabilities) return@launch
        try {
            val result = activeClient.rpc("thread.history", JSONObject()
                .put("thread_id", old.threadId).put("before_entry_index", old.entryStartIndex))
            checkIdentity(result)
            val current = state.snapshot
            if (state.selectedThreadId != old.threadId || current == null
                || current.threadId != old.threadId || current.entryStartIndex != old.entryStartIndex
                || result.optString("thread_id") != old.threadId
                || result.optInt("entry_end_index", -1) != old.entryStartIndex) return@launch
            val start = result.optInt("entry_start_index", -1)
            val entries = result.optJSONArray("entries_markdown").strings()
            if (start < 0 || start + entries.size != old.entryStartIndex) return@launch
            val pageMeta = NativeEntryMeta.page(result.optJSONArray("entries_meta"), entries.size)
            val currentMeta = current.entryMeta.takeIf { it.size == current.entries.size } ?: List(current.entries.size) { null }
            state = state.copy(snapshot = current.copy(
                entries = entries + current.entries,
                entryMeta = pageMeta + currentMeta,
                entryStartIndex = start,
                totalEntries = maxOf(current.totalEntries, result.optInt("total_entries")),
                hasOlderEntries = start > 0,
                truncated = start > 0,
            ))
        } catch (error: Exception) {
            DiagnosticLog.record("history", "load_earlier_failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            state = state.copy(issue = error.message.orEmpty())
        }
    }

    fun forget() {
        approvalNotifications.clear()
        state.profile?.let(::forget)
    }

    fun removeConnection(profile: ConnectionProfile) {
        if (state.connectionBusy || state.connecting) return
        val remaining = loadProfiles().filterNot { it.id == profile.id }
        val linked = remaining.any { it.gatewayId.equals(profile.gatewayId, true) }
        if (!linked) {
            TokenVault.clear(getApplication(), profile.gatewayId)
            SessionTitleCache.clearGateway(getApplication(), profile.gatewayId)
        }
        persistProfiles(remaining)
        if (state.profile?.id != profile.id) { state = state.copy(profiles = remaining); return }
        connectionGeneration++; connectionJob?.cancel(); connectionJob = null
        pollJob?.cancel(); eventSocket?.cancel(); eventSocket = null; eventStreamLive = false; client = null
        approvalNotifications.clear()
        val next = remaining.firstOrNull()
        preferences.edit().putString("active_profile", next?.id).putString("active_gateway", next?.gatewayId).apply()
        state = AppState(profile = next, profiles = remaining, appearance = state.appearance,
            notificationsEnabled = approvalNotifications.enabled, status = if (next == null) "Pair this device" else "Offline")
    }

    fun forget(profile: ConnectionProfile) {
        val active = state.profile?.gatewayId?.equals(profile.gatewayId, true) == true
        if (active) {
            connectionGeneration++; connectionJob?.cancel(); connectionJob = null
            approvalNotifications.clear()
            pollJob?.cancel(); eventSocket?.cancel(); eventSocket = null; eventStreamLive = false; client = null
        }
        TokenVault.clear(getApplication(), profile.gatewayId)
        SessionTitleCache.clearGateway(getApplication(), profile.gatewayId)
        val remaining = loadProfiles().filterNot { it.gatewayId.equals(profile.gatewayId, true) }
        persistProfiles(remaining)
        if (!active) { state = state.copy(profiles = remaining); return }
        val next = remaining.firstOrNull()
        preferences.edit().putString("active_profile", next?.id).putString("active_gateway", next?.gatewayId).apply()
        state = AppState(profile = next, profiles = remaining, appearance = state.appearance,
            notificationsEnabled = approvalNotifications.enabled, status = if (next == null) "Pair this device" else "Offline")
    }

    private suspend fun attemptRouteFailover(generation: Long): Boolean {
        val profile = state.profile ?: return false
        val token = TokenVault.read(getApplication(), profile.gatewayId) ?: return false
        val targetId = state.targetId ?: return false
        if (client?.isDirectLan == true) {
            lanDiscovery.clearCache(profile.gatewayId)
        }
        // Try Direct LAN first (great for metro hotspot when Funnel drops); otherwise fallback to remote Funnel.
        val lanCandidate = lanDiscovery.resolvePreferredRoute(profile, probeTimeoutMs = 1_500L)
        val candidates = buildList {
            if (lanCandidate.isDirectLan) add(lanCandidate)
            add(ResolvedRoute(profile.endpoint.trimEnd('/'), null, isDirectLan = false))
        }
        for (candidate in candidates) {
            if (generation != connectionGeneration) return false
            val probeClient = GatewayClient(
                profile = profile.copy(endpoint = candidate.endpoint),
                token = token,
                targetId = targetId,
                tlsPinSha256 = candidate.tlsPinSha256,
                connectTimeoutMs = 4_000L,
                readTimeoutMs = 10_000L,
            )
            val probeInfo = runCatching {
                val gwInfo = probeClient.verifyIdentity()
                updateProfileLanHint(profile, gwInfo.lan)
                probeClient.rpc("instance.info")
            }.getOrNull()
            if (probeInfo != null && generation == connectionGeneration) {
                val nextInstance = probeInfo.optString("instance_id").ifBlank { state.instanceId.orEmpty() }
                val nextEpoch = probeInfo.optString("epoch").ifBlank { state.epoch.orEmpty() }
                val nextCaps = probeInfo.optJSONArray("capabilities").strings().toSet()
                client = GatewayClient(
                    profile = profile.copy(endpoint = candidate.endpoint),
                    token = token,
                    targetId = targetId,
                    tlsPinSha256 = candidate.tlsPinSha256,
                )
                activeTlsPin = candidate.tlsPinSha256
                activeRouteEndpoint = candidate.endpoint
                val restarted = nextInstance != state.instanceId || nextEpoch != state.epoch
                state = state.copy(
                    live = true,
                    isDirectLan = candidate.isDirectLan,
                    activeEndpoint = candidate.endpoint,
                    status = if (candidate.isDirectLan) "Connected · Direct LAN" else "Connected · Remote",
                    instanceId = nextInstance.ifBlank { state.instanceId },
                    epoch = nextEpoch.ifBlank { state.epoch },
                    capabilities = if (nextCaps.isNotEmpty()) nextCaps else state.capabilities,
                    snapshot = if (restarted) null else state.snapshot,
                    issue = "",
                )
                state.selectedThreadId?.let { startEventStream(it) }
                return true
            }
        }
        return false
    }

    private suspend fun poll(generation: Long) {
        var consecutiveErrors = 0
        while (viewModelScope.isActive && generation == connectionGeneration) {
            try {
                val selected = state.selectedThreadId
                val activeClient = client ?: return
                if (selected == null) loadThreads() else {
                    val events = activeClient.rpc("thread.events", JSONObject().put("thread_id", selected)
                        .put("after_sequence", state.snapshot?.lastSequence ?: 0))
                    if (generation != connectionGeneration) return
                    checkIdentity(events)
                    val eventRows = events.optJSONArray("events").objects()
                    approvalNotifications.notifyTurnEvents(state, selected, eventRows)
                    if (eventRows.any { it.optString("kind") == "entry.removed" }) {
                        state = state.copy(snapshot = null)
                    }
                    if (eventRows.isNotEmpty() || state.snapshot?.isBusy == true || (state.snapshot?.subagents?.isNotEmpty() == true && System.currentTimeMillis() - lastChildSnapshot > 3000)) loadSnapshot(selected)
                }
                if (state.selectedThreadId != null && System.currentTimeMillis() - lastCommandsRefresh >= 5000) loadCommands(state.selectedThreadId!!)
                if (generation != connectionGeneration) return
                consecutiveErrors = 0
                val routeStatus = if (client?.isDirectLan == true) "Connected · Direct LAN" else "Connected · Remote"
                state = state.copy(live = true, isDirectLan = client?.isDirectLan == true, status = routeStatus, issue = "")
            } catch (error: Exception) {
                if (generation != connectionGeneration) return
                if (error.message?.contains("no longer exposed") == true) {
                    state = state.copy(selectedThreadId = null, snapshot = null, commands = emptyList(), issue = error.message.orEmpty())
                    runCatching { loadThreads() }
                } else if (error.message?.contains("event history changed") == true && state.selectedThreadId != null) {
                    state = state.copy(snapshot = null)
                    runCatching { loadSnapshot(state.selectedThreadId!!) }
                } else if (error.message?.contains("Desktop Zed restarted") == true) {
                    connect()
                    return
                } else if (error is GatewayException && error.code in setOf("UNAUTHENTICATED", "INSTANCE_UNAVAILABLE", "THREAD_NOT_EXPOSED")) {
                    state = state.copy(live = false, status = if (error.code == "UNAUTHENTICATED") "Pair this device" else "Zed unavailable", issue = error.message.orEmpty())
                } else {
                    consecutiveErrors++
                    val switched = if (consecutiveErrors >= 1 && error !is GatewayException) attemptRouteFailover(generation) else false
                    if (!switched && generation == connectionGeneration) {
                        state = state.copy(live = false, status = "Reconnecting", issue = error.message.orEmpty())
                    }
                }
            }
            delay(if (state.live) if (eventStreamLive) 10_000 else 1_000 else 3_000)
        }
    }

    private suspend fun loadThreads() {
        val rpcClient = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)
        val result = rpcClient.rpc("thread.list")
        if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
        checkIdentity(result)
        val threads = result.optJSONArray("threads").objects().mapNotNull { row ->
            val id = row.optString("thread_id"); if (id.isBlank()) null else NativeThread(
                id, row.optString("title", "Untitled Agent thread"), row.optString("status", "Unknown"), row.optIntOrNull("current_turn_id"),
                row.optJSONObject("agent")?.optString("name")?.takeIf { it.isNotBlank() } ?: "Zed Agent",
                row.optJSONObject("retry_status") != null, row.optBoolean("had_error") || row.optJSONObject("agent_error") != null,
                isExternalAcp = row.optJSONObject("agent")?.optString("kind") == "external_acp",
                projectName = row.optStringOrNull("project_name"),
                projectRoot = row.optStringOrNull("project_root"),
                workspaceId = row.optStringOrNull("workspace_id"),
                updatedAtMs = row.optLong("updated_at_ms", 0L).takeIf { it > 0L },
                lastSequence = row.optIntOrNull("last_sequence"),
                lastActivityMs = row.optLong("last_activity_ms", 0L).takeIf { it > 0L },
                runningObservedMs = row.optLong("running_observed_ms", -1L).takeIf { it >= 0L },
            )
        }.map { thread ->
            if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
            if (state.selectedThreadId != null) thread else {
                val cacheKey = (scope + thread.id).joinToString("\n")
                val cached = sessionCounts[cacheKey]
                if (cached != null && System.currentTimeMillis() - cached.first < 5000 && cached.second.currentTurnId == thread.currentTurnId && cached.second.status == thread.status) {
                    thread.copy(approvalCount = cached.second.approvalCount, inputCount = cached.second.inputCount)
                } else {
                    val params = JSONObject().put("thread_id", thread.id).put("instance_id", state.instanceId).put("epoch", state.epoch)
                    val approvals = if ("thread.approvals" in state.capabilities) rpcClient.rpc("thread.approvals", params).optJSONArray("approvals")?.length() else null
                    if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
                    val inputs = if ("thread.elicitations" in state.capabilities) rpcClient.rpc("thread.elicitations", params).optJSONArray("elicitations").objects().count { it.optString("status") == "pending" } else null
                    thread.copy(approvalCount = approvals, inputCount = inputs).also { sessionCounts[cacheKey] = System.currentTimeMillis() to it }
                }
            }
        }
        if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
        SessionTitleCache.putAll(getApplication(), state.profile?.gatewayId, threads.map { it.id to it.title })
        val suppressedId = recentlyClosedThreadId
        recentlyClosedThreadId = null
        val changed = threads.filter { thread ->
            thread.id != state.selectedThreadId &&
                thread.id != suppressedId &&
                state.threads.any { it.id == thread.id && hasNewSessionActivity(it, thread) }
        }.map { it.id }.toSet()
        val selected = state.selectedThreadId?.takeIf { id -> threads.any { it.id == id } }
        val activeIds = threads.mapTo(mutableSetOf()) { it.id }
        state = state.copy(threads = threads, selectedThreadId = selected,
            pinnedThreads = preferences.getStringSet(sessionPinsKey(), emptySet()).orEmpty().toSet(),
            recentThreadIds = preferences.getString(sessionRecentKey(), "").orEmpty().lines().filter { it.isNotBlank() },
            updatedThreads = ((state.updatedThreads + changed) intersect activeIds) - setOfNotNull(selected, suppressedId),
            snapshot = if (selected == null) null else state.snapshot)
    }

    private val sessionCounts = mutableMapOf<String, Pair<Long, NativeThread>>()
    private fun sessionPinsKey() = "sessionPins." + listOf(state.profile?.gatewayId, state.targetId).joinToString("\n")
    private fun sessionRecentKey() = "sessionRecent." + listOf(state.profile?.gatewayId, state.targetId).joinToString("\n")
    fun toggleSessionPin(id: String) {
        val pins = if (id in state.pinnedThreads) state.pinnedThreads - id else state.pinnedThreads + id
        preferences.edit().putStringSet(sessionPinsKey(), pins).apply()
        state = state.copy(pinnedThreads = pins)
    }

    private suspend fun loadSnapshot(id: String) {
        val transport = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        fun current() = scope == listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (!current()) return
        val params = JSONObject().put("thread_id", id)
        if (state.snapshot?.threadId == id) params.put("tail_entry_count", 16)
        val result = transport.rpc("thread.snapshot", params)
        if (!current()) return
        checkIdentity(result)
        if (state.selectedThreadId != id) return
        val pageEntries = result.optJSONArray("entries_markdown").strings()
        val pageMeta = NativeEntryMeta.page(result.optJSONArray("entries_meta"), pageEntries.size)
        val pageStart = result.optInt("entry_start_index", 0)
        val pageEnd = result.optInt("entry_end_index", pageStart + pageEntries.size)
        val totalEntries = result.optInt("total_entries", pageEnd)
        if (pageStart < 0 || pageEnd != pageStart + pageEntries.size || totalEntries < pageEnd) {
            throw GatewayException("Invalid transcript page from desktop Zed.")
        }
        val old = state.snapshot
        if (old?.threadId == id && old.instanceId == state.instanceId && old.epoch == state.epoch && result.optInt("last_sequence") < old.lastSequence) return
        val canMerge = old?.instanceId == state.instanceId && old?.epoch == state.epoch && old?.threadId == id && pageStart >= old.entryStartIndex
            && pageStart <= old.entryStartIndex + old.entries.size
        val mergedStart = if (canMerge) old!!.entryStartIndex else pageStart
        val mergedEntries = if (canMerge) old!!.entries.take(pageStart - old.entryStartIndex) + pageEntries else pageEntries
        val mergedMeta = if (canMerge) {
            val prefixCount = pageStart - old!!.entryStartIndex
            val previous = old.entryMeta.takeIf { it.size == old.entries.size } ?: List(old.entries.size) { null }
            previous.take(prefixCount) + pageMeta
        } else pageMeta
        val approvalRows = result.optJSONArray("pending_approvals").objects() +
            result.optJSONArray("subagents").objects().flatMap { child ->
                child.optJSONArray("pending_approvals").objects()
            }
        val approvals = approvalRows.mapNotNull { row ->
            val approvalId = row.optString("approval_id"); if (approvalId.isBlank()) null else NativeApproval(
                approvalId, row.optIntOrNull("turn_id"), row.optString("tool_name", "Zed tool"),
                row.optString("display", "Permission requested"), row.opt("raw_input")?.takeUnless { it == JSONObject.NULL }?.toString(),
                row.optBoolean("details_truncated", true), row.optString("subagent_id").takeIf { it.isNotBlank() },
                row.optString("authorization_kind", "permission_grant"),
                row.optJSONObject("permission_options")?.optJSONArray("decisions").objects().mapNotNull { decision ->
                    val optionId = decision.optString("option_id")
                    if (optionId.isBlank()) null else NativeApprovalDecision(
                        optionId, decision.optString("label", "Choose"), decision.optString("option_kind", "unknown"),
                        decision.optIntOrNull("choice_index"),
                        decision.optJSONArray("selected_pattern_indices").integers(),
                        if (decision.isNull("action")) null else decision.optString("action").takeIf { it.isNotBlank() })
                })
        }
        val resolvedTitle = result.optString("title").takeIf { it.isNotBlank() && it != "null" }
            ?: state.snapshot?.takeIf { it.threadId == id }?.title
            ?: state.threads.firstOrNull { it.id == id }?.title
            ?: "Untitled Agent thread"
        val resolvedStatus = result.optString("status", "Unknown")
        val resolvedTurnId = result.optIntOrNull("current_turn_id")
        val resolvedError = NativeAgentError.decode(result)
        val resolvedRunningObservedMs = result.optLong("running_observed_ms", -1L).takeIf { it >= 0L }
        SessionTitleCache.put(getApplication(), state.profile?.gatewayId, id, resolvedTitle)
        val syncedThreads = state.threads.map { existing ->
            if (existing.id == id) existing.copy(
                title = resolvedTitle,
                status = resolvedStatus,
                currentTurnId = resolvedTurnId,
                failed = resolvedError != null && !resolvedError.retrying,
                approvalCount = approvals.size,
                runningObservedMs = resolvedRunningObservedMs,
            ) else existing
        }
        state = state.copy(threads = syncedThreads, snapshot = ThreadSnapshot(
            id, resolvedTitle, resolvedStatus,
            resolvedTurnId, state.instanceId.orEmpty(), state.epoch.orEmpty(),
            result.optInt("last_sequence"), mergedEntries,
            mergedStart, totalEntries, mergedStart > 0,
            result.optJSONArray("activity_entries_markdown").strings(), result.optBoolean("truncated"),
            result.optBoolean("activity_truncated"), approvals,
            result.optJSONArray("rewind_points").objects().mapNotNull { row ->
                val clientId = row.optString("client_user_message_id")
                if (clientId.isBlank()) null else NativeRewindPoint(clientId, row.optInt("entry_index"), row.optInt("entries_removed"))
            }, result.optJSONArray("subagents").objects().mapNotNull { row ->
                val sessionId = row.optString("session_id")
                if (sessionId.isBlank()) null else NativeSubagent(sessionId, row.optString("title", row.optString("label", "Parallel agent")),
                    row.optString("status", "Unknown"), row.optIntOrNull("current_turn_id"), row.optJSONArray("entries_markdown").strings(), row.optInt("entry_start_index"), row.optInt("total_entries"), row.optBoolean("entries_truncated"))
            }.associateBy { it.id }.values.map { child ->
                val history = childHistory[child.id]
                val merged = if (history != null && history.scope == childScope() && history.start <= child.entryStartIndex && history.end >= child.entryStartIndex && history.end <= child.totalEntries)
                    child.copy(entries = history.entries.take(child.entryStartIndex - history.start) + child.entries, entryStartIndex = history.start, entriesTruncated = history.start > 0)
                else child
                childHistory[child.id] = ChildHistory(childScope(), merged.entryStartIndex, merged.entryStartIndex + merged.entries.size, merged.entries)
                merged
            }, agentError = resolvedError, entryMeta = mergedMeta,
            activityPhase = result.optJSONObject("activity")?.optString("phase"),
            draftText = if (result.isNull("draft_text")) null else result.optString("draft_text"),
            draftRevision = if (result.isNull("draft_revision")) null else result.optLong("draft_revision", 0L),
            draftHasMentions = result.optBoolean("draft_has_mentions", false),
            runningObservedMs = resolvedRunningObservedMs))
        if (!result.isNull("draft_text")) {
            applyRemoteDraft(
                id,
                result.optString("draft_text"),
                result.optLong("draft_revision", 0L),
                result.optBoolean("draft_has_mentions", false),
            )
        }
        lastChildSnapshot = System.currentTimeMillis()
        approvalNotifications.update(state)
        approvalNotifications.notifyCompaction(state, id, state.snapshot?.currentTurnId,
            result.optJSONObject("activity")?.optString("phase").orEmpty())
        loadAuxiliaryState(id)
    }

    private suspend fun loadAuxiliaryState(id: String) {
        if (System.currentTimeMillis() - lastCommandsRefresh >= 5000) loadCommands(id)
        val activeClient = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        fun current() = scope == listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (!current()) return
        val base = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", id)
        var elicitations = emptyList<NativeElicitation>()
        var queued = emptyList<NativeQueueEntry>()
        var review: NativeEditReview? = null
        var settings: NativeThreadSettings? = null
        var supportsImages = state.supportsImages
        if ("thread.elicitations" in state.capabilities) {
            val result = activeClient.rpc("thread.elicitations", JSONObject(base.toString()))
            if (!current()) return
            elicitations = result.optJSONArray("elicitations").objects().mapNotNull { row ->
                if (row.optString("status") != "pending") return@mapNotNull null
                val request = row.optJSONObject("request") ?: return@mapNotNull null
                val schema = request.optJSONObject("requestedSchema")
                val required = schema?.optJSONArray("required").strings().toSet()
                val properties = schema?.optJSONObject("properties")
                val fields = properties?.keys()?.asSequence()?.mapNotNull { name ->
                    val field = properties.optJSONObject(name) ?: return@mapNotNull null
                    val items = field.optJSONObject("items")
                    val choices = listOf(
                        field.optJSONArray("enum").strings(),
                        field.optJSONArray("oneOf").objects().mapNotNull { it.opt("const")?.toString() },
                        (items?.optJSONArray("enum")).strings(),
                        (items?.optJSONArray("oneOf")).objects().mapNotNull { it.opt("const")?.toString() },
                    ).flatten()
                    NativeElicitationField(name, field.optString("title", name), field.optString("type", "string"),
                        name in required, choices,
                        field.opt("default")?.takeIf { it != JSONObject.NULL && it !is JSONArray }?.toString(),
                        field.optJSONArray("default")?.strings(),
                        field.opt("minimum")?.let { (it as? Number)?.toDouble() }, field.opt("maximum")?.let { (it as? Number)?.toDouble() },
                        field.opt("minLength")?.let { (it as? Number)?.toInt() }, field.opt("maxLength")?.let { (it as? Number)?.toInt() })
                }?.sortedBy { it.id }?.toList().orEmpty()
                NativeElicitation(row.optString("elicitation_id"), request.optString("message", "Agent needs more information"),
                    request.optString("url").takeIf { it.isNotBlank() }, fields)
            }
        }
        if ("thread.queue" in state.capabilities) {
            val result = activeClient.rpc("thread.queue", JSONObject(base.toString()))
            if (!current()) return
            queued = result.optJSONArray("entries").objects().map { row ->
                val preview = row.optString("preview", "Attachment")
                val fullText = row.optString("text").takeIf { it.isNotBlank() } ?: preview
                NativeQueueEntry(row.optInt("index"), preview, row.optBoolean("steer"), fullText)
            }
        }
        if ("thread.edit_review" in state.capabilities && state.threads.firstOrNull { it.id == id }?.isExternalAcp != true) {
            val snapshot = state.snapshot?.takeIf { it.threadId == id }
            val result = activeClient.rpc("thread.edit_review", JSONObject(base.toString()))
            if (!current()) return
            if (snapshot != null && result.optBoolean("pending")) {
                review = NativeEditReview(result.optInt("changed_files"), result.optInt("lines_added"),
                    result.optInt("lines_removed"), id, snapshot.instanceId, snapshot.epoch, snapshot.lastSequence)
            }
        }
        if ("thread.settings" in state.capabilities) {
            val result = activeClient.rpc("thread.settings", JSONObject(base.toString()))
            if (!current()) return
            supportsImages = if (result.isNull("supports_images")) null else result.optBoolean("supports_images")
            settings = parseThreadSettings(result)
        }
        if (current()) {
            state = state.copy(elicitations = elicitations, queuedMessages = queued, editReview = review,
                threadSettings = settings, supportsImages = supportsImages)
            approvalNotifications.notifyInputs(state, id, elicitations.map { it.id })
        }
    }

    private fun parseThreadSettings(result: JSONObject): NativeThreadSettings {
        val selected = result.optJSONObject("model")
        val usage = result.optJSONObject("context_usage")
        val acpOptions = result.optJSONArray("config_options").objects().mapNotNull { row ->
            val optId = row.optStringOrNull("id")
            val optKind = row.optStringOrNull("kind")
            if (optId == null || optKind == null) return@mapNotNull null
            val label = row.optStringOrNull("name") ?: optId
            val readOnly = row.optBoolean("read_only", false)
            if (optKind == "boolean") {
                AcpConfigOption(
                    id = optId,
                    label = label,
                    kind = "boolean",
                    currentBool = row.optBoolean("current_value", false),
                    readOnly = readOnly,
                )
            } else {
                val choices = mutableListOf<AcpConfigChoice>()
                val groups = row.optJSONArray("groups").objects()
                if (groups.isNotEmpty()) {
                    groups.forEach { group ->
                        val groupName = group.optStringOrNull("name") ?: group.optStringOrNull("id")
                        group.optJSONArray("options").objects().forEach { item ->
                            val v = item.optStringOrNull("value")
                            if (v != null) choices += AcpConfigChoice(v, item.optStringOrNull("name") ?: v, groupName)
                        }
                    }
                } else {
                    row.optJSONArray("options").objects().forEach { item ->
                        val v = item.optStringOrNull("value")
                        if (v != null) choices += AcpConfigChoice(v, item.optStringOrNull("name") ?: v)
                    }
                }
                AcpConfigOption(
                    id = optId,
                    label = label,
                    kind = "select",
                    currentValue = row.optStringOrNull("current_value"),
                    readOnly = readOnly,
                    choices = choices,
                )
            }
        }
        val modelOpt = acpOptions.firstOrNull { it.id.equals("model", true) || it.label.contains("model", true) }
        val acpModelLabel = selected?.optStringOrNull("name")
            ?: modelOpt?.choices?.firstOrNull { it.value == modelOpt.currentValue }?.label
            ?: modelOpt?.currentValue
        val effortOpt = acpOptions.firstOrNull { opt ->
            val id = opt.id.lowercase()
            val label = opt.label.lowercase()
            id in setOf("thought_level", "reasoning_effort", "thinking_level", "effort", "thinking") ||
                label.contains("thinking") || label.contains("reasoning") || label.contains("effort")
        }
        val acpEffortLabel = when {
            effortOpt == null -> null
            effortOpt.kind == "boolean" -> if (effortOpt.currentBool == true) "Thinking" else null
            else -> effortOpt.choices.firstOrNull { it.value == effortOpt.currentValue }?.label
                ?: effortOpt.currentValue?.replaceFirstChar { it.uppercase() }
        }
        return NativeThreadSettings(
            selected?.optStringOrNull("id"),
            selected?.optStringOrNull("provider_id"),
            result.optJSONArray("models").objects().mapNotNull { row ->
                val modelId = row.optStringOrNull("id")
                val providerId = row.optStringOrNull("provider_id")
                if (modelId == null || providerId == null) null else NativeModelOption("$providerId\n$modelId", modelId, providerId, row.optStringOrNull("name") ?: modelId)
            },
            usage?.optInt("used_tokens"),
            usage?.optInt("max_tokens"),
            result.optStringOrNull("profile_id"),
            result.optJSONArray("profiles").objects().mapNotNull { row ->
                val profileId = row.optStringOrNull("id")
                if (profileId == null) null else NativeAgentProfile(profileId, row.optStringOrNull("name") ?: profileId)
            },
            if (result.isNull("thinking_enabled")) null else result.optBoolean("thinking_enabled"),
            result.optBoolean("thinking_supported"),
            result.optBoolean("thinking_can_disable"),
            thinkingEffort = result.optStringOrNull("thinking_effort"),
            thinkingEfforts = result.optJSONArray("thinking_efforts").objects().mapNotNull { row ->
                val effortId = row.optStringOrNull("id")
                if (effortId == null) null else NativeThinkingEffort(
                    effortId,
                    row.optStringOrNull("name") ?: effortId,
                    row.optBoolean("default", false),
                )
            },
            configurationOwner = result.optStringOrNull("configuration_owner") ?: "native",
            editable = result.optBoolean("editable", true),
            acpConfigOptions = acpOptions,
            acpActiveModelLabel = acpModelLabel,
            acpEffortLabel = acpEffortLabel,
        )
    }

    fun respondElicitation(item: NativeElicitation, action: String, content: JSONObject = JSONObject()) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        val key = (scope + item.id).joinToString("\n")
        if (!state.live || "elicitation.respond" !in state.capabilities || key in state.resolvingElicitations || state.elicitations.none { it.id == item.id }) return@launch
        val rpcClient = client ?: return@launch
        state = state.copy(resolvingElicitations = state.resolvingElicitations + key)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        try {
            val result = rpcClient.rpc("elicitation.respond", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("elicitation_id", item.id).put("action", action).put("content", content))
            if (current()) {
                require(result.optString("outcome") == "resolved") { "Zed did not confirm this response." }
                loadAuxiliaryState(threadId)
            }
        } catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty()) }
        finally { state = state.copy(resolvingElicitations = state.resolvingElicitations - key) }
    }

    fun clearQueue() = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        try { client?.rpc("thread.queue.clear", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", threadId)); loadAuxiliaryState(threadId) }
        catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun resolveEditReview(review: NativeEditReview, action: String) = viewModelScope.launch {
        if (!state.live || "thread.edit_review.respond" !in state.capabilities || review != state.editReview ||
            review.threadId != state.selectedThreadId || !review.matches(state.snapshot)) return@launch
        try {
            client?.rpc("thread.edit_review.respond", JSONObject().put("instance_id", review.instanceId)
                .put("epoch", review.epoch).put("thread_id", review.threadId).put("action", action)
                .put("expected_last_sequence", review.sequence))
            if (review.threadId == state.selectedThreadId) loadAuxiliaryState(review.threadId)
        } catch (error: Exception) { if (review.threadId == state.selectedThreadId) state = state.copy(issue = error.message.orEmpty()) }
    }

    fun rewind(point: NativeRewindPoint) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        try {
            client?.rpc("thread.rewind", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("client_user_message_id", point.id)
                .put("expected_last_sequence", state.snapshot?.lastSequence ?: 0))
            state = state.copy(snapshot = null)
            loadSnapshot(threadId)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    private data class ChildHistory(val scope: List<Any?>, val start: Int, val end: Int, val entries: List<String>)
    private var lastChildSnapshot = 0L
    private val childHistory = mutableMapOf<String, ChildHistory>()
    var loadingChildHistory by mutableStateOf(false)
        private set
    private fun childScope(): List<Any?> = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)

    fun loadEarlierSubagent(childId: String) = viewModelScope.launch {
        val child = state.snapshot?.subagents?.firstOrNull { it.id == childId } ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val activeClient = client ?: return@launch
        if (loadingChildHistory || child.entryStartIndex <= 0) return@launch
        val scope = childScope(); loadingChildHistory = true
        try {
            val result = activeClient.rpc("thread.history", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("subagent_id", childId).put("before_entry_index", child.entryStartIndex))
            if (scope != childScope() || result.optString("thread_id") != threadId || result.optString("subagent_id") != childId) return@launch
            val start = result.optInt("entry_start_index", -1); val end = result.optInt("entry_end_index", -1)
            val entries = result.optJSONArray("entries_markdown").strings()
            if (start < 0 || end != child.entryStartIndex || start + entries.size != end) return@launch
            childHistory[childId] = ChildHistory(scope, start, child.entryStartIndex + child.entries.size, entries + child.entries)
            loadSnapshot(threadId)
        } catch (error: Exception) { if (scope == childScope()) state = state.copy(issue = error.message.orEmpty()) }
        finally { loadingChildHistory = false }
    }

    fun cancelSubagent(subagent: NativeSubagent) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val turnId = subagent.currentTurnId ?: return@launch
        try { client?.rpc("subagent.cancel", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
            .put("thread_id", threadId).put("subagent_id", subagent.id).put("turn_id", turnId)); loadSnapshot(threadId) }
        catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun selectModel(option: NativeModelOption) = updateAgentSettings(modelOption = option)

    fun updateAgentSettings(
        modelOption: NativeModelOption? = null,
        profileId: String? = null,
        thinking: Boolean? = null,
        thinkingEffort: String? = null,
    ) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val frozenClient = client ?: return@launch
        if (!state.live || state.snapshot?.threadId != threadId || state.snapshot?.status != "Idle" || state.updatingModel ||
            "thread.settings.update" !in state.capabilities) return@launch
        val settings = state.threadSettings ?: return@launch
        if (modelOption != null && modelOption !in settings.models) return@launch
        if (profileId != null && settings.profiles.none { it.id == profileId }) return@launch
        if (thinking != null && (!settings.thinkingSupported || (!thinking && !settings.thinkingCanDisable))) return@launch
        if (thinkingEffort != null && settings.thinkingEfforts.none { it.id == thinkingEffort }) return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        state = state.copy(updatingModel = true)
        try {
            frozenClient.rpc("thread.settings.update", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3])
                .put("thread_id", threadId).apply {
                    modelOption?.let { put("provider_id", it.providerId); put("model_id", it.modelId) }
                    profileId?.let { put("profile_id", it) }
                    thinking?.let { put("thinking_enabled", it) }
                    thinkingEffort?.let { put("thinking_effort", it) }
                })
            if (current()) loadAuxiliaryState(threadId)
        } catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty()) }
        finally { state = state.copy(updatingModel = false) }
    }

    fun updateAcpConfigOption(configId: String, value: Any) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val frozenClient = client ?: return@launch
        if (!state.live || state.snapshot?.threadId != threadId || state.snapshot?.status != "Idle" || state.updatingModel ||
            "thread.settings.update" !in state.capabilities) return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        state = state.copy(updatingModel = true)
        try {
            val change = JSONObject().put("config_id", configId).put("value", value)
            val result = frozenClient.rpc("thread.settings.update", JSONObject()
                .put("instance_id", scope[2]).put("epoch", scope[3])
                .put("thread_id", threadId)
                .put("config_options", JSONArray().put(change)))
            if (current()) {
                val returned = result.optJSONObject("settings") ?: result
                if (returned.has("config_options")) {
                    val existing = state.threadSettings
                    val parsed = parseThreadSettings(returned)
                    state = state.copy(threadSettings = parsed.copy(
                        usedTokens = parsed.usedTokens ?: existing?.usedTokens,
                        maxTokens = parsed.maxTokens ?: existing?.maxTokens,
                    ))
                } else {
                    loadAuxiliaryState(threadId)
                }
            }
        } catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty()) }
        finally { state = state.copy(updatingModel = false) }
    }

    private fun fcmDesiredKey(gatewayId: String?): String? = gatewayId?.lowercase()?.let { "fcm_desired.$it" }

    fun reportFcmPermissionDenied() {
        state = state.copy(fcmMessage = "Notification permission was denied. Allow notifications in Android Settings to enable FCM.")
    }

    fun refreshFcmStatus() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val gatewayId = state.profile?.gatewayId ?: return@launch
        val defaultDesired = BuildConfig.FCM_FLAVOR && approvalNotifications.generalDeliveryStatus().allowed
        val desired = fcmDesiredKey(gatewayId)?.let { preferences.getBoolean(it, defaultDesired) } ?: defaultDesired
        runCatching { activeClient.fcmStatus() }.onSuccess { (supported, enabled) ->
            if (activeClient !== client) return@onSuccess
            state = state.copy(fcmSupported = supported, fcmEnabled = enabled)
            if (supported && (enabled || desired) && FcmBridge.isAvailable(getApplication())) {
                // Auto-enable by default in FCM builds (unless explicitly disabled) and keep token fresh after rotation.
                val tok = runCatching { FcmBridge.fetchToken(getApplication()) }.getOrNull()
                    ?: preferences.getString("fcm_last_token", null)
                if (!tok.isNullOrBlank()) {
                    runCatching { activeClient.registerFcm(tok) }.onSuccess { ok ->
                        if (activeClient === client && ok) state = state.copy(fcmEnabled = true)
                    }
                }
            }
        }
    }

    fun enableFcmPush() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val gatewayId = state.profile?.gatewayId ?: return@launch
        if (state.fcmBusy) return@launch
        if (!FcmBridge.isAvailable(getApplication())) {
            state = state.copy(fcmMessage = FcmBridge.unavailableReason(getApplication()))
            return@launch
        }
        state = state.copy(fcmBusy = true, fcmMessage = "")
        try {
            val token = FcmBridge.fetchToken(getApplication())
                ?: throw GatewayException("Could not obtain an FCM device token. Check Google Play Services and google-services.json.")
            val enabled = activeClient.registerFcm(token)
            if (activeClient !== client) return@launch
            if (enabled) fcmDesiredKey(gatewayId)?.let { preferences.edit().putBoolean(it, true).apply() }
            state = state.copy(fcmEnabled = enabled, fcmMessage = if (enabled) "FCM background push enabled." else "Gateway did not enable FCM.")
        } catch (error: Exception) {
            if (activeClient === client) state = state.copy(fcmMessage = error.message ?: "Could not enable FCM push.")
        } finally {
            state = state.copy(fcmBusy = false)
        }
    }

    fun disableFcmPush() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val gatewayId = state.profile?.gatewayId ?: return@launch
        if (state.fcmBusy) return@launch
        state = state.copy(fcmBusy = true, fcmMessage = "")
        try {
            activeClient.unregisterFcm()
            if (activeClient !== client) return@launch
            fcmDesiredKey(gatewayId)?.let { preferences.edit().putBoolean(it, false).apply() }
            state = state.copy(fcmEnabled = false, fcmMessage = "FCM background push disabled.")
        } catch (error: Exception) {
            if (activeClient === client) state = state.copy(fcmMessage = error.message ?: "Could not disable FCM push.")
        } finally {
            state = state.copy(fcmBusy = false)
        }
    }

    fun testFcmPush() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        if (state.fcmBusy) return@launch
        state = state.copy(fcmBusy = true, fcmMessage = "")
        try {
            val ok = activeClient.testFcm()
            if (activeClient === client) {
                state = state.copy(fcmMessage = if (ok) "Test FCM push sent by gateway." else "Gateway could not deliver test FCM push.")
            }
        } catch (error: Exception) {
            if (activeClient === client) state = state.copy(fcmMessage = error.message ?: "Test FCM push failed.")
        } finally {
            state = state.copy(fcmBusy = false)
        }
    }

    fun openThreadFromPush(gatewayId: String?, targetId: String?, threadId: String?) = viewModelScope.launch {
        if (threadId.isNullOrBlank()) return@launch
        if (!state.live && !state.connecting && state.profile != null) {
            connect()
        }
        for (attempt in 0 until 80) {
            if (!state.connecting) break
            delay(250)
        }
        if (!gatewayId.isNullOrBlank() && state.profile?.gatewayId?.equals(gatewayId, true) != true) {
            val matched = state.profiles.firstOrNull { it.gatewayId.equals(gatewayId, true) }
            if (matched != null) {
                connect(matched)
                for (attempt in 0 until 80) {
                    if (!state.connecting) break
                    delay(250)
                }
            }
        }
        if (!targetId.isNullOrBlank() && state.targetId != targetId && state.targets.any { it.id == targetId && it.available }) {
            selectTarget(targetId)
            for (attempt in 0 until 80) {
                if (!state.connecting) break
                delay(250)
            }
        }
        if (state.live && state.threads.none { it.id == threadId }) {
            runCatching { loadThreads() }
        }
        if (state.threads.any { it.id == threadId }) {
            selectThread(threadId)
        }
    }

    fun loadProjectContext(openDiff: Boolean = false) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val activeClient = client ?: return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        state = state.copy(projectFilesLoading = true, projectFilesError = "")
        try {
            val info = activeClient.rpc("instance.info")
            if (!current()) return@launch
            checkIdentity(info)
            state = state.copy(capabilities = info.optJSONArray("capabilities").strings().toSet())
            val base = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", threadId)
            var files = state.projectFiles; var entries = state.changes; var revision = state.changesRevision
            var terminals = emptyList<NativeTerminal>(); var configuredTasks = state.configuredTasks; var debuggerCatalog = state.debuggerCatalog; var debuggerSessions = state.debuggerSessions
            if ("project.files" in state.capabilities) {
                val result = activeClient.rpc("project.files", JSONObject(base.toString()))
                if (!current()) return@launch
                files = result.optJSONArray("entries").objects().mapNotNull { row ->
                    val path = row.optString("path"); if (path.isBlank()) null else NativeProjectFile(path, row.optString("kind", "file"), row.optIntOrNull("size")) }
                state = state.copy(projectFiles = files, projectFilesTruncated = result.optBoolean("truncated"), projectFilesLoading = false)
            }
            if ("changes.snapshot" in state.capabilities) {
                val result = activeClient.rpc("changes.snapshot", JSONObject(base.toString()))
                revision = result.optJSONObject("repository")?.optString("revision")
                entries = result.optJSONArray("entries").objects().mapNotNull { row -> val path = row.optString("path"); if (path.isBlank()) null else NativeChange(path, row.optString("status", "changed"), row.optString("staging", "unstaged")) }
            }
            if ("terminal.list" in state.capabilities) {
                terminals = activeClient.rpc("terminal.list", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("terminals").objects().mapNotNull(::decodeTerminal)
            }
            configuredTasks = if ("task.catalog" in state.capabilities) {
                activeClient.rpc("task.catalog", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("tasks").objects().mapNotNull { row ->
                        val id = row.optString("task_id"); val label = row.optString("label")
                        if (id.isBlank() || label.isBlank()) null else NativeConfiguredTask(id, label, row.optString("source", "project"))
                    }
            } else emptyList()
            debuggerCatalog = if ("debugger.catalog" in state.capabilities) {
                activeClient.rpc("debugger.catalog", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("scenarios").objects().mapNotNull { row ->
                        val id = row.optString("scenario_id"); val label = row.optString("label")
                        if (id.isBlank() || label.isBlank()) null else NativeDebugScenario(id, label, row.optString("adapter", "DAP"), row.optString("source", "project"))
                    }
            } else emptyList()
            debuggerSessions = if ("debugger.snapshot" in state.capabilities) {
                activeClient.rpc("debugger.snapshot", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("sessions").objects().mapNotNull(::decodeDebuggerSession)
            } else emptyList()
            if (!current()) return@launch
            val staleDiff = revision != state.changesRevision && state.previewTitle == "Working tree diff"
            state = state.copy(projectFiles = files, changes = entries, changesRevision = revision, terminals = terminals,
                previewTitle = if (staleDiff) "" else state.previewTitle,
                previewContent = if (staleDiff) "" else state.previewContent,
                previewLoading = if (staleDiff) false else state.previewLoading,
                previewTruncated = if (staleDiff) false else state.previewTruncated,
                terminalSnapshot = state.terminalSnapshot?.takeIf { snapshot -> terminals.any { it.id == snapshot.terminal.id } },
                configuredTasks = configuredTasks, debuggerCatalog = debuggerCatalog, debuggerSessions = debuggerSessions)
            if (openDiff && revision != null && entries.isNotEmpty()) loadDiff()
            if (state.terminalSnapshot == null) {
                val remembered = preferences.getString(terminalRecoveryKey(), null)
                terminals.firstOrNull { it.id == remembered }?.let { loadTerminal(it) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty(),
            projectFilesError = if (state.projectFilesLoading) error.message ?: "Project catalog unavailable." else state.projectFilesError) }
        finally { if (current()) state = state.copy(projectFilesLoading = false) }
    }
    suspend fun transferClipboard(text: String? = null): String? {
        val method = if (text == null) "clipboard.read" else "clipboard.write"
        val transport = client ?: return null
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (method !in state.capabilities || state.selectedThreadId == null) { state = state.copy(issue = "Enable Remote Clipboard in desktop ZedLink settings."); return null }
        if (text != null && (text.toByteArray().size > 65536 || text.contains('\u0000'))) { state = state.copy(issue = "Clipboard exceeds 64 KiB or contains a null character."); return null }
        return try {
            val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", state.selectedThreadId)
            if (text != null) params.put("text", text)
            val result = transport.rpc(method, params)
            if (transport !== client || scope != listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) return null
            if (text != null) text else result.getString("text").also { require(it.toByteArray().size <= 65536) }
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()); null }
    }
    private fun terminalRecoveryKey() = "terminal.${state.profile?.gatewayId}.${state.targetId}.${state.instanceId}.${state.epoch}"
    private var requestedTerminalId: String? = null
    private var requestedTerminalSize: Triple<String, Int, Int>? = null
    fun createTerminal() = viewModelScope.launch {
        val transport = client ?: return@launch
        val thread = state.selectedThreadId ?: return@launch
        if (!state.live || state.creatingTerminal || "terminal.create" !in state.capabilities) return@launch
        val scope = projectAccessScope(state)
        val receiptKey = "terminal-create.${scope.joinToString(".")}"
        val requestId = preferences.getString(receiptKey, null) ?: UUID.randomUUID().toString()
        state = state.copy(creatingTerminal = true)
        try {
            val saved = withContext(Dispatchers.IO) { preferences.edit().putString(receiptKey, requestId).commit() }
            if (!saved) throw GatewayException("Cannot save terminal creation receipt. Nothing was sent.")
            val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", thread)
            repeat(10) {
                if (scope != projectAccessScope(state) || transport !== client || !state.live || "terminal.create" !in state.capabilities) return@launch
                val result = transport.rpc("terminal.create", params, requestId)
                if (scope != projectAccessScope(state) || transport !== client) return@launch
                if (result.optString("outcome") == "ready") {
                    val terminal = result.optJSONObject("terminal")?.let(::decodeTerminal)
                        ?: throw GatewayException("Invalid terminal creation response. Check desktop Zed.")
                    state = state.copy(terminals = state.terminals.filterNot { it.id == terminal.id } + terminal)
                    loadTerminal(terminal).join()
                    preferences.edit().remove(receiptKey).apply()
                    return@launch
                }
                if (result.optString("outcome") != "pending") throw GatewayException("Terminal creation result is unknown. Check desktop Zed.")
                delay(500)
            }
            state = state.copy(issue = "Terminal is still starting. Tap New terminal again to check the same request.")
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (scope == projectAccessScope(state)) state = state.copy(issue = "${error.message.orEmpty()} New terminal will check the same request; it will not create a duplicate.")
        } finally { state = state.copy(creatingTerminal = false) }
    }

    fun loadTerminal(terminal: NativeTerminal, refresh: Boolean = false): Job = viewModelScope.launch {
        if (refresh && requestedTerminalId != terminal.id) return@launch
        if (!refresh) {
            requestedTerminalId = terminal.id
            if (state.terminalSnapshot?.terminal?.id != terminal.id) state = state.copy(terminalSnapshot = null,
                terminalInputPending = false, terminalInputUncertain = false, terminalDelivery = "", terminalAcceptedDraft = null)
        }
        val transport = client ?: return@launch
        val recoveryKey = terminalRecoveryKey()
        try {
        val result = transport.rpc("terminal.snapshot", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("terminal_id", terminal.id))
        if (requestedTerminalId != terminal.id || transport !== client || recoveryKey != terminalRecoveryKey() || state.terminals.none { it.id == terminal.id }) return@launch
        val decoded = result.optJSONObject("terminal")?.let(::decodeTerminal) ?: throw GatewayException("Zed returned an invalid terminal snapshot.")
        val runs = result.optJSONArray("styled_runs") ?: JSONArray()
        val styles = (0 until minOf(runs.length(), 2048)).mapNotNull { index ->
            val row = runs.optJSONObject(index) ?: return@mapNotNull null
            NativeTerminalRun(row.optString("text"), row.optString("foreground"), row.optString("background"), row.optBoolean("bold"), row.optBoolean("italic"), row.optBoolean("underline"), row.optBoolean("dim"))
        }
        preferences.edit().putString(recoveryKey, terminal.id).apply()
        val next = state.copy(terminalSnapshot = NativeTerminalSnapshot(decoded, result.optString("content"), result.optBoolean("truncated"), styles))
        val uncertain = terminalPreferences.getString("delivery.${terminalDraftKey(next)}", null) != null
        state = next.copy(terminalInputUncertain = uncertain && !next.terminalInputPending,
            terminalDelivery = if (uncertain && !next.terminalInputPending) "Delivery unknown. Check desktop Zed before sending more input." else next.terminalDelivery)
    } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) } }
    private val terminalInputMutex = Mutex()
    private var terminalInputGeneration = 0
    fun sendTerminalInput(input: String, appendReturn: Boolean = true, draft: String? = null): kotlinx.coroutines.Deferred<Boolean> {
        val terminal = state.terminalSnapshot?.terminal
        val instance = state.instanceId
        val epoch = state.epoch
        val transport = client
        val generation = terminalInputGeneration
        val draftKey = terminalDraftKey(state)
        return viewModelScope.async {
            terminalInputMutex.withLock {
                if (generation != terminalInputGeneration || state.terminalInputUncertain || state.terminalInputPending || terminal == null || transport == null || !state.live || input.isEmpty() || "terminal.input" !in state.capabilities ||
                    instance != state.instanceId || epoch != state.epoch || transport !== client || terminal.id != state.terminalSnapshot?.terminal?.id) return@withLock false
                state = state.copy(terminalInputPending = true, terminalDelivery = "Sending terminal input…", terminalAcceptedDraft = null)
                try {
                    val recorded = withContext(Dispatchers.IO) { terminalPreferences.edit().putString("delivery.$draftKey", "pending").commit() }
                    if (!recorded || instance != state.instanceId || epoch != state.epoch || transport !== client ||
                        terminal.id != state.terminalSnapshot?.terminal?.id || !state.live || "terminal.input" !in state.capabilities) {
                        terminalPreferences.edit().remove("delivery.$draftKey").apply()
                        if (terminalDraftKey(state) == draftKey) state = state.copy(terminalDelivery = "Input not sent. Reconnect or check device storage.", issue = "Input not sent. Your draft is retained.")
                        return@withLock false
                    }
                    val params = JSONObject().put("instance_id", instance).put("epoch", epoch)
                        .put("terminal_id", terminal.id).put("input", if (appendReturn) "$input\r" else input)
                    requestedTerminalSize?.takeIf { it.first == terminal.id }?.let { size ->
                        params.put("columns", size.second).put("rows", size.third)
                    }
                    val accepted = transport.rpc("terminal.input", params, UUID.randomUUID().toString())
                    if (accepted.optString("outcome") != "accepted") throw GatewayException("Zed did not confirm terminal input.")
                    val savedDraft = terminalPreferences.getString(draftKey, "")
                    terminalPreferences.edit().remove("delivery.$draftKey").apply {
                        if (draft != null && savedDraft == draft) remove(draftKey)
                    }.apply()
                    if (instance != state.instanceId || epoch != state.epoch || transport !== client || terminal.id != state.terminalSnapshot?.terminal?.id) return@withLock false
                    state = state.copy(terminalDelivery = "Input accepted by Zed", terminalAcceptedDraft = draft, terminalInputUncertain = false,
                        issue = if (state.issue.startsWith("Terminal input rejected.") || state.issue.startsWith("Terminal delivery unknown.")) "" else state.issue)
                    loadTerminal(terminal, refresh = true)
                    true
                } catch (cancelled: CancellationException) {
                    if (terminalDraftKey(state) == draftKey) state = state.copy(terminalInputUncertain = true, terminalDelivery = "Delivery unknown. Check desktop Zed before sending more input.")
                    throw cancelled
                }
                catch (error: Exception) {
                    terminalInputGeneration += 1
                    val rejected = terminalInputRejected((error as? GatewayException)?.code)
                    if (rejected) terminalPreferences.edit().remove("delivery.$draftKey").apply()
                    else terminalPreferences.edit().putString("delivery.$draftKey", "unknown").apply()
                    if (instance == state.instanceId && epoch == state.epoch && transport === client && terminal.id == state.terminalSnapshot?.terminal?.id) {
                        val message = if (rejected) "Terminal input rejected. Your draft is retained: ${error.message.orEmpty()}"
                            else "Terminal delivery unknown. Your draft is retained. Check desktop Zed before resending; the command may have run: ${error.message.orEmpty()}"
                        state = state.copy(issue = message, terminalDelivery = message, terminalInputUncertain = !rejected,
                            capabilities = if ((error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY") state.capabilities - "terminal.input" else state.capabilities)
                    }
                    false
                } finally {
                    if (terminalDraftKey(state) == draftKey) state = state.copy(terminalInputPending = false)
                }
            }
        }
    }
    fun acknowledgeTerminalDelivery() {
        if (state.terminalInputPending || !state.terminalInputUncertain) return
        terminalPreferences.edit().remove("delivery.${terminalDraftKey(state)}").apply()
        state = state.copy(terminalInputUncertain = false, terminalDelivery = "Previous input reviewed. Nothing was resent.",
            issue = if (state.issue.startsWith("Terminal delivery unknown.")) "" else state.issue)
    }
    fun resizeTerminal(columns: Int, rows: Int) = viewModelScope.launch {
        val terminal = state.terminalSnapshot?.terminal ?: return@launch
        val transport = client ?: return@launch
        val safeColumns = columns.coerceIn(24, 120)
        val safeRows = rows.coerceIn(8, 80)
        val requested = Triple(terminal.id, safeColumns, safeRows)
        if (!state.live || "terminal.resize" !in state.capabilities || requestedTerminalSize == requested) return@launch
        requestedTerminalSize = requested
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, terminal.id)
        try {
            transport.rpc("terminal.resize", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("terminal_id", terminal.id).put("columns", safeColumns).put("rows", safeRows), UUID.randomUUID().toString())
            if (transport === client && scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.terminalSnapshot?.terminal?.id)) {
                delay(100)
                loadTerminal(terminal, refresh = true)
            }
        } catch (error: Exception) {
            if ((error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY") {
                state = state.copy(capabilities = state.capabilities - "terminal.resize")
            } else if (transport === client) state = state.copy(issue = "Could not fit the terminal to this screen: ${error.message.orEmpty()}")
        }
    }
    fun stopTerminalTask() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val terminal = state.terminalSnapshot?.terminal ?: return@launch
        if ("task.stop" !in state.capabilities) return@launch
        try {
            activeClient.rpc("task.stop", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("terminal_id", terminal.id), UUID.randomUUID().toString())
            delay(150); loadProjectContext(); loadTerminal(terminal, refresh = true)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    private fun decodeTerminal(row: JSONObject): NativeTerminal? {
        val id = row.optString("terminal_id"); if (id.isBlank()) return null
        val task = row.optJSONObject("task")
        return NativeTerminal(id, row.optString("title", "Terminal"), row.optString("working_directory").takeIf { it.isNotBlank() },
            task?.optString("label")?.takeIf { it.isNotBlank() }, task?.optJSONObject("status")?.optString("state")?.takeIf { it.isNotBlank() })
    }
    fun runConfiguredTask(task: NativeConfiguredTask) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        if ("task.run" !in state.capabilities) return@launch
        try {
            activeClient.rpc("task.run", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("task_id", task.id), UUID.randomUUID().toString())
            delay(250); loadProjectContext()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    fun controlDebugger(session: NativeDebuggerSession, action: String, thread: NativeDebuggerThread? = null) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        if ("debugger.control" !in state.capabilities) return@launch
        val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
            .put("session_id", session.id).put("action", action)
        if (thread != null) params.put("thread_id", thread.id)
        try {
            activeClient.rpc("debugger.control", params, UUID.randomUUID().toString())
            delay(180); loadProjectContext()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    fun launchDebugger(scenario: NativeDebugScenario) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        if ("debugger.launch" !in state.capabilities) return@launch
        try {
            activeClient.rpc("debugger.launch", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("scenario_id", scenario.id), UUID.randomUUID().toString())
            delay(350); loadProjectContext()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    private fun decodeDebuggerSession(row: JSONObject): NativeDebuggerSession? {
        val id = row.optString("session_id"); if (id.isBlank()) return null
        val capabilities = row.optJSONObject("capabilities")
        val threads = row.optJSONArray("threads").objects().mapNotNull { thread ->
            if (!thread.has("thread_id")) null else NativeDebuggerThread(thread.optLong("thread_id"),
                thread.optString("name", "Thread ${thread.optLong("thread_id")}"), thread.optString("status", "unknown"))
        }
        return NativeDebuggerSession(id, row.optString("label", "Debugger"), row.optString("adapter", "DAP"),
            row.optBoolean("terminated"), capabilities?.optBoolean("restart") ?: false,
            capabilities?.optBoolean("step_back") ?: false, threads)
    }
    fun loadDirectory(path: String): Job {
        directoryJob?.cancel()
        val job = viewModelScope.launch {
            val request = ++directoryRequest
            val scope = projectAccessScope(state)
            fun current() = request == directoryRequest && scope == projectAccessScope(state)
            state = state.copy(projectFolderEntries = null, projectFolderPath = path, projectFolderTruncated = false,
                projectFolderLoading = true, projectFolderError = "")
            val transport = client
            val unavailable = when {
                !state.live || transport == null -> "Reconnect to browse this workspace."
                state.selectedThreadId == null -> "Open an exposed session to browse its project."
                "project.directory" !in state.capabilities && "project.files" !in state.capabilities -> "Enable project file access in desktop ZedLink settings."
                else -> null
            }
            if (unavailable != null) {
                state = state.copy(projectFolderLoading = false, projectFolderError = unavailable)
                return@launch
            }
            if ("project.directory" !in state.capabilities) {
                val prefix = if (path.isEmpty()) "" else "$path/"
                state = state.copy(projectFolderLoading = false, projectFolderEntries = state.projectFiles.filter {
                    it.id.startsWith(prefix) && !it.id.removePrefix(prefix).contains('/')
                }, projectFolderTruncated = state.projectFilesTruncated)
                return@launch
            }
            try {
                val result = withTimeout(15_000L) {
                    transport!!.rpc("project.directory", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3]).put("thread_id", scope[4]).put("path", path))
                }
                if (!current()) return@launch
                if (result.optString("directory") != path || result.optJSONArray("entries") == null) throw GatewayException("Invalid directory listing")
                val files = result.optJSONArray("entries").objects().mapNotNull { row ->
                    val name = row.optString("path"); if (name.isBlank()) null else NativeProjectFile(name, row.optString("kind", "file"), row.optIntOrNull("size")) }
                state = state.copy(projectFolderEntries = files, projectFolderLoading = false, projectFolderTruncated = result.optBoolean("truncated"))
            } catch (cancelled: CancellationException) {
                if (current()) state = state.copy(projectFolderLoading = false)
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.record("files", "project.directory_failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                if (current()) state = state.copy(projectFolderLoading = false, projectFolderError = error.message ?: "Folder unavailable.")
            }
        }
        directoryJob = job
        return job
    }
    private val imageRequests = kotlinx.coroutines.sync.Semaphore(2)

    internal suspend fun fetchImage(source: ImageSource, thumbnail: Boolean): ImagePayload {
        val transport = checkNotNull(client)
        fun current() = transport === client && state.live && projectAccessScope(state) == source.scope &&
            source.method in state.capabilities
        imageRequests.acquire()
        try {
            check(current())
            val params = JSONObject()
                .put("instance_id", state.instanceId)
                .put("epoch", state.epoch)
                .put("thread_id", state.selectedThreadId)
                .put("thumbnail", thumbnail)
            if (source.path != null) params.put("path", source.path)
            else params.put("entry_index", source.entryIndex).put("image_id", source.id)
            val result = transport.rpc(source.method, params)
            val payload = withContext(Dispatchers.Default) { decodeImagePayload(result) }
            check(current())
            return payload
        } finally {
            imageRequests.release()
        }
    }

    fun clearPreview() {
        previewJob?.cancel()
        previewJob = null
        previewRequest += 1
        state = state.copy(previewLoading = false, previewError = "")
    }

    fun previewFile(path: String): Job {
        previewJob?.cancel()
        val job = viewModelScope.launch {
            val scope = projectAccessScope(state)
            val request = ++previewRequest
            state = state.copy(previewTitle = path, previewContent = "", previewReadable = false, previewLoading = true, previewTruncated = false, previewError = "")
            fun current() = request == previewRequest && scope == projectAccessScope(state)
            val transport = client
            val unavailable = when {
                !state.live || transport == null -> "Reconnect to read this file."
                state.selectedThreadId == null -> "Open an exposed session first."
                "project.file" !in state.capabilities -> "File reading is unavailable. Enable project file access in desktop ZedLink settings."
                else -> null
            }
            if (unavailable != null) {
                state = state.copy(previewLoading = false, previewError = unavailable)
                return@launch
            }
            try {
                val result = withTimeout(15_000L) {
                    transport!!.rpc("project.file", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3]).put("thread_id", scope[4]).put("path", path))
                }
                if (!current()) return@launch
                if (result.optString("path") != path || result.opt("content") !is String) throw GatewayException("Invalid file preview")
                state = state.copy(previewContent = result.getString("content"), previewReadable = true, previewLoading = false, previewTruncated = result.optBoolean("truncated"))
            } catch (cancelled: CancellationException) {
                if (current()) state = state.copy(previewLoading = false)
                throw cancelled
            } catch (error: Exception) {
                DiagnosticLog.record("files", "project.file_failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                if (current()) state = state.copy(previewLoading = false, previewError = error.message ?: "File unavailable.")
            }
        }
        previewJob = job
        return job
    }
    fun toggleContextPath(path: String) {
        if (path in state.contextPaths) {
            state = state.copy(contextPaths = state.contextPaths - path)
        } else if (state.live && state.selectedThreadId != null && "project.file" in state.capabilities && "thread.attachments" in state.capabilities &&
            path == state.previewTitle && state.previewReadable && !state.previewTruncated && state.previewError.isBlank()) {
            state = state.copy(contextPaths = state.contextPaths + path, contextScope = projectAccessScope(state))
        }
    }
    fun loadDiff() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val revision = state.changesRevision ?: return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (!state.live || "changes.diff" !in state.capabilities) return@launch
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId) && revision == state.changesRevision && activeClient === client
        state = state.copy(previewTitle = "Working tree diff", previewContent = "", previewLoading = true, previewTruncated = false)
        try {
            repeat(40) {
                val result = activeClient.rpc("changes.diff", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3])
                    .put("thread_id", scope[4]).put("revision", revision))
                if (!current()) return@launch
                if (result.optString("revision") != revision) throw GatewayException("Diff revision changed. Refresh Changes.")
                when (result.optString("outcome")) {
                    "ready" -> {
                        state = state.copy(previewContent = result.optString("diff").ifEmpty { "No textual diff at this revision." },
                            previewLoading = false, previewTruncated = result.optBoolean("truncated"))
                        return@launch
                    }
                    "loading" -> delay(250)
                    else -> throw GatewayException("Diff is unavailable at this revision.")
                }
            }
            throw GatewayException("Diff is still loading. Refresh again to check its status.")
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty(), previewLoading = false) }
    }
    fun mutateChange(change: NativeChange) = viewModelScope.launch { try {
        val activeClient = client ?: return@launch
        val method = if (change.staging == "staged") "changes.unstage" else "changes.stage"
        activeClient.rpc(method, JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", state.selectedThreadId)
            .put("revision", state.changesRevision).put("paths", JSONArray(listOf(change.id))), UUID.randomUUID().toString())
        loadProjectContext()
    } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) } }

    fun refreshCommands() = viewModelScope.launch {
        val id = state.selectedThreadId ?: return@launch
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        runCatching { loadCommands(id) }.onFailure {
            if (scope == listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) state = state.copy(issue = it.message.orEmpty())
        }
    }

    private suspend fun loadCommands(id: String) {
        if ("thread.commands" !in state.capabilities) return
        val activeClient = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        val result = activeClient.rpc("thread.commands", JSONObject().put("instance_id", state.instanceId)
            .put("epoch", state.epoch).put("thread_id", id))
        if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) return
        lastCommandsRefresh = System.currentTimeMillis()
        state = state.copy(commands = result.optJSONArray("commands").objects().mapNotNull { row ->
            val name = row.optString("name"); if (name.isBlank()) null else NativeCommand(name,
                row.optString("description", "Zed Agent command"), row.optString("category", "agent"),
                row.optBoolean("requires_argument"), row.optString("input_hint").takeIf { it.isNotBlank() && it != "null" },
                row.optString("execution", "prompt"), row.optString("confirmation").takeIf { it.isNotBlank() }, row.optString("warning").takeIf { it.isNotBlank() && it != "null" })
        }.sortedBy { it.name })
    }

    private fun checkIdentity(result: JSONObject) {
        if (result.optString("instance_id") != state.instanceId || result.optString("epoch") != state.epoch) {
            throw GatewayException("Desktop Zed restarted. Reconnect before sending.")
        }
    }

    fun expiredNotification() {
        state = state.copy(issue = "This notification expired or was already opened. Open the session to review current requests.")
    }
    fun handleApprovalNotification(data: Map<String, String>, action: String) = viewModelScope.launch {
        fun matches() = data["gateway"] == state.profile?.gatewayId && data["target"] == state.targetId &&
            data["instance"] == state.instanceId && data["epoch"] == state.epoch
        // A notification can cold-start the app before its saved connection has loaded.
        for (attempt in 0 until 80) {
            if (!state.connecting) break
            delay(250)
        }
        if (state.connecting) {
            state = state.copy(issue = "Connection is still restoring. Open the session to review current requests.")
            return@launch
        }
        val thread = data["thread"] ?: return@launch
        if (!matches() || state.threads.none { it.id == thread }) {
            state = state.copy(issue = "This notification belongs to an older or different connection. Open the session to review current requests.")
            return@launch
        }
        selectThread(thread).join()
        if (!matches() || !state.live || state.issue.isNotBlank() || state.selectedThreadId != thread || state.snapshot == null) return@launch
        if (action != "approve" && action != "deny") return@launch
        val approval = state.snapshot?.approvals?.firstOrNull { it.id == data["approval"] && it.turnId.toString() == data["turn"] && it.subagentId.orEmpty() == data["child"] }
        val kind = if (action == "approve") "allow_once" else "reject_once"
        val decision = approval?.decisions?.firstOrNull { it.optionId == data["option"] && it.optionKind == kind && it.choiceIndex == null && it.selectedPatternIndices.isEmpty() && it.action == null }
        if (approval == null || decision == null || approval.detailsTruncated || approval.authorizationKind != "permission_grant") {
            state = state.copy(issue = "This approval changed or was already resolved. Review the current session.")
            return@launch
        }
        respondApproval(approval, decision).join()
    }

    fun respondApproval(approval: NativeApproval, decision: NativeApprovalDecision) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val turnId = approval.turnId ?: return@launch
        if ("approval.respond" !in state.capabilities) return@launch
        try {
            val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("turn_id", turnId)
                .put("approval_id", approval.id).put("option_id", decision.optionId)
            decision.choiceIndex?.let { params.put("choice_index", it) }
            if (decision.selectedPatternIndices.isNotEmpty()) {
                params.put("selected_pattern_indices", JSONArray(decision.selectedPatternIndices))
            }
            approval.subagentId?.let { params.put("subagent_id", it) }
            val result = activeClient.rpc("approval.respond", params)
            if (result.optString("outcome") != "resolved") throw GatewayException("Zed returned an invalid approval state.")
            state = state.copy(delivery = "Sent “${decision.displayLabel}” to desktop Zed.", issue = "")
            loadSnapshot(threadId)
        } catch (error: Exception) {
            DiagnosticLog.record("approval", "respond_failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            state = state.copy(issue = error.message.orEmpty())
            runCatching { loadSnapshot(threadId) }
        }
    }

    private fun saveProfile(profile: ConnectionProfile): ConnectionProfile {
        val profiles = loadProfiles()
        val saved = ConnectionProfiles.profileForSave(profile, profiles)
        persistProfiles(profiles.filterNot { it.id == saved.id } + saved)
        return saved
    }

    private fun loadProfiles(): List<ConnectionProfile> {
        val saved = runCatching {
            preferences.getString("profiles", null)?.let(::JSONArray)?.objects()?.mapNotNull { row ->
                val endpoint = row.optString("endpoint")
                val gateway = row.optString("gateway_id")
                if (endpoint.isBlank() || gateway.isBlank()) null else ConnectionProfile(
                    row.optString("name", "Desktop"), endpoint, gateway,
                    row.optString("id").ifBlank { java.util.UUID.nameUUIDFromBytes("$gateway|$endpoint".toByteArray()).toString() },
                    row.optString("route", "Private HTTPS"),
                    lanTlsSha256 = row.optString("lan_tls_sha256").takeIf { it.isNotBlank() },
                    lanPort = row.optIntOrNull("lan_port")?.takeIf { it in 1..65535 },
                    lanMdnsHost = row.optString("lan_mdns_host").takeIf { it.isNotBlank() },
                )
            }
        }.getOrNull().orEmpty()
        if (saved.isNotEmpty()) return saved
        val endpoint = preferences.getString("endpoint", null) ?: return emptyList()
        val gateway = preferences.getString("gateway", null) ?: return emptyList()
        val migrated = listOf(ConnectionProfile(preferences.getString("name", "Desktop")!!, endpoint, gateway))
        // Scope the old credential while its legacy gateway identity still exists.
        TokenVault.read(getApplication(), gateway)
        persistProfiles(migrated)
        return migrated
    }

    override fun onCleared() {
        eventStreamGeneration++
        eventSocket?.cancel(); eventSocket = null
        pollJob?.cancel(); connectionJob?.cancel()
        super.onCleared()
    }

    private fun persistProfiles(profiles: List<ConnectionProfile>) {
        val rows = JSONArray()
        profiles.forEach { profile ->
            rows.put(JSONObject()
                .put("name", profile.name)
                .put("endpoint", profile.endpoint)
                .put("gateway_id", profile.gatewayId)
                .put("id", profile.id)
                .put("route", profile.route)
                .apply {
                    profile.lanTlsSha256?.let { put("lan_tls_sha256", it) }
                    profile.lanPort?.let { put("lan_port", it) }
                    profile.lanMdnsHost?.let { put("lan_mdns_host", it) }
                })
        }
        // Empty saved profiles must not resurrect a removed legacy connection.
        preferences.edit().putString("profiles", rows.toString())
            .remove("endpoint").remove("gateway").remove("name").apply()
    }

    private fun loadProfile(profiles: List<ConnectionProfile>): ConnectionProfile? {
        val active = preferences.getString("active_gateway", null)
        return profiles.firstOrNull { it.id == preferences.getString("active_profile", null) }
            ?: profiles.firstOrNull { it.gatewayId == active } ?: profiles.firstOrNull()
    }
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }
private fun JSONArray?.integers(): List<Int> = if (this == null) emptyList() else (0 until length()).mapNotNull { index ->
    if (isNull(index)) null else optInt(index)
}
private fun JSONObject.optIntOrNull(key: String): Int? = if (!has(key) || isNull(key)) null else optInt(key)
private fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }
