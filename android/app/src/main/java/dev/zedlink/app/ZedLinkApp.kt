package dev.zedlink.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip

private enum class Tab { Sessions, Connections, Settings }
private val terminalIconsFontFamily = FontFamily(Font(R.font.terminal_icons))

@Composable
fun ZedLinkApp(model: ZedLinkViewModel) {
    val state = model.state
    var tab by rememberSaveable { mutableStateOf(Tab.Sessions) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun selectTab(next: Tab) {
        focus.clearFocus()
        keyboard?.hide()
        tab = next
    }
    LaunchedEffect(model.pairingImportRevision) { if (model.pairingImportRevision > 0) selectTab(Tab.Connections) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    model.onAppForegrounded()
                    model.checkForUpdates(manual = false)
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    model.onAppBackgrounded()
                }
                else -> Unit
            }
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    BackHandler(state.selectedThreadId == null && tab != Tab.Sessions) { selectTab(Tab.Sessions) }
    val mermaidRenderer: suspend (String) -> Bitmap? = remember(model) { { source -> model.renderMermaidBitmap(source) } }
    val mermaidCachePeek: (String) -> Bitmap? = remember(model) { { source -> model.peekCachedMermaidBitmap(source) } }
    ZedLinkTheme(state.appearance) {
        CompositionLocalProvider(
            LocalMermaidRenderer provides mermaidRenderer,
            LocalMermaidCachePeek provides mermaidCachePeek,
            LocalMermaidScope provides listOf(state.profile?.gatewayId, state.targetId, state.selectedThreadId).joinToString("|"),
            LocalMermaidLive provides state.live,
        ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Black) {
            BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding()) {
                val wide = maxWidth >= 600.dp
                val destination: @Composable () -> Unit = {
                    when {
                        state.selectedThreadId != null -> ConversationScreen(state, model)
                        tab == Tab.Sessions -> SessionsScreen(state, model, { selectTab(Tab.Connections) }, { selectTab(Tab.Settings) })
                        tab == Tab.Connections -> ConnectionsScreen(state, model)
                        else -> SettingsScreen(state, model) { selectTab(Tab.Connections) }
                    }
                }
                if (state.selectedThreadId != null) destination()
                else if (wide) Row(Modifier.fillMaxSize()) {
                    PrimaryRail(tab, ::selectTab)
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 900.dp).fillMaxSize()) { destination() }
                    }
                } else Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) { destination() }
                    PrimaryBar(tab, ::selectTab)
                }
            }
            if (state.showWhatsNew) {
                WhatsNewDialog(WhatsNew.releases, BuildConfig.VERSION_CODE, model::dismissWhatsNew)
            }
        }
        }
    }
}

@Composable
private fun PrimaryBar(selected: Tab, onSelect: (Tab) -> Unit) {
    HorizontalDivider(color = Line)
    NavigationBar(containerColor = Surface, tonalElevation = 0.dp) {
        listOf(Triple(Tab.Sessions, Icons.Default.Forum, "Sessions"), Triple(Tab.Connections, Icons.Default.Language, "Connections"),
            Triple(Tab.Settings, Icons.Default.Settings, "Settings")).forEach { (tab, icon, label) ->
            NavigationBarItem(selected = selected == tab, onClick = { onSelect(tab) },
                icon = { Icon(icon, contentDescription = null) }, label = { Text(label) })
        }
    }
}

@Composable
private fun PrimaryRail(selected: Tab, onSelect: (Tab) -> Unit) {
    NavigationRail(Modifier.navigationBarsPadding(), containerColor = Surface, windowInsets = WindowInsets(0, 0, 0, 0)) {
        Spacer(Modifier.height(16.dp))
        listOf(Triple(Tab.Sessions, Icons.Default.Forum, "Sessions"), Triple(Tab.Connections, Icons.Default.Language, "Connections"),
            Triple(Tab.Settings, Icons.Default.Settings, "Settings")).forEach { (tab, icon, label) ->
            NavigationRailItem(selected = selected == tab, onClick = { onSelect(tab) },
                icon = { Icon(icon, contentDescription = null) }, label = { Text(label) })
        }
    }
}

@Composable
private fun SessionsScreen(
    state: AppState,
    model: ZedLinkViewModel,
    showConnections: () -> Unit,
    showSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("All") }
    var showingNew by remember { mutableStateOf(false) }
    var showingHistory by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val anyRunning = state.live && state.threads.any { SessionActivity.from(it).running }
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(lifecycle, anyRunning) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(if (anyRunning) 1_000L else 30_000L)
            }
        }
    }
    val focusManager = LocalFocusManager.current
    val threads = remember(state.threads, state.pinnedThreads, query, filter) {
        state.threads.filter {
            val activity = SessionActivity.from(it)
            ("${it.title} ${it.projectName.orEmpty()} ${it.projectRoot.orEmpty()} ${it.agentName} ${it.id}".contains(query, true)) &&
                (filter == "All" || filter == "Needs attention" && activity.attention || filter == "Running" && activity.running || filter == "Pinned" && it.id in state.pinnedThreads)
        }.sortedWith(
            compareByDescending<NativeThread> { it.id in state.pinnedThreads }
                .thenByDescending { it.updatedAtMs ?: 0L }
                .thenBy { it.title.lowercase() }
        )
    }
    val recentThreads = remember(threads, state.recentThreadIds, query, filter) {
        if (query.isBlank() && filter == "All") state.recentThreadIds.mapNotNull { id -> threads.firstOrNull { it.id == id } }.take(3) else emptyList()
    }
    val recentIds = remember(recentThreads) { recentThreads.map { it.id }.toSet() }
    val groupedThreads = remember(threads, recentIds) {
        listOf("Needs attention", "Running", "Ready & other").associateWith { group ->
            threads.filter { SessionActivity.from(it).group == group && it.id !in recentIds }
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Header("Sessions", "") {
                IconButton(onClick = model::refresh, enabled = state.profile != null) { Icon(Icons.Default.Refresh, "Refresh sessions") }
            }
            if (state.profile != null) ConnectionStrip(state, model)
            state.availableUpdate?.takeIf { state.updateDismissedVersion != it.version }?.let { update ->
                val shape = RoundedCornerShape(14.dp)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(shape).background(Surface).border(1.dp, Blue.copy(alpha = 0.5f), shape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Update available · v${update.version}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Blue)
                            if (state.updateStatusMessage.isNotBlank()) {
                                Text(state.updateStatusMessage, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        IconButton(onClick = model::dismissUpdateBanner, enabled = !state.updateDownloading) {
                            Icon(Icons.Default.Close, "Dismiss update", tint = Muted, modifier = Modifier.size(18.dp))
                        }
                    }
                    if (state.updateDownloading) {
                        val progress = state.updateProgress
                        if (progress != null && progress > 0f) {
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { model.downloadAndInstallUpdate(context) },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) { Text("Install update", fontSize = 12.sp) }
                            TextButton(onClick = showSettings) { Text("Details", fontSize = 12.sp) }
                        }
                    }
                }
            }
            if (state.issue.isNotBlank()) Notice(state.issue)
            OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                label = { Text("Search sessions or projects", maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Clear search") }
                },
                singleLine = true, shape = RoundedCornerShape(16.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("All", "Needs attention", "Running", "Pinned").forEach { label ->
                    FilterChip(selected = filter == label, onClick = { filter = label; focusManager.clearFocus() },
                        label = { Text(label) }, shape = RoundedCornerShape(12.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
            if (state.live && ("thread.create" in state.capabilities || "thread.history_list" in state.capabilities)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if ("thread.create" in state.capabilities) {
                        OutlinedButton(onClick = { showingNew = true }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("New session", maxLines = 1)
                        }
                    }
                    if ("thread.history_list" in state.capabilities) {
                        OutlinedButton(onClick = { showingHistory = true; model.loadHistoryList() }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.History, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("History", maxLines = 1)
                        }
                    }
                }
            }
        }
        if (recentThreads.isNotEmpty()) {
            item { SectionHeading("RECENTLY OPENED", recentThreads.size.toString()) }
            items(recentThreads, key = { "recent:${it.id}" }) { thread ->
                ThreadRow(thread, state.live, thread.id in state.pinnedThreads, thread.id in state.updatedThreads, nowMs, { model.toggleSessionPin(thread.id) }) {
                    focusManager.clearFocus(force = true); model.selectThread(thread.id)
                }
            }
        }
        if (threads.isEmpty()) item {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (state.profile == null) "Choose a connection" else if (state.threads.isEmpty()) { if (state.live) "No exposed sessions" else "Sessions unavailable" } else "No matching sessions", fontSize = 19.sp)
                when {
                    state.threads.isNotEmpty() -> {
                        Text("Try another search or filter.", color = Muted)
                        OutlinedButton(onClick = { query = ""; filter = "All"; focusManager.clearFocus() }) { Text("Show all sessions") }
                    }
                    state.profile == null -> {
                        Text("Pair a private gateway in Connections.", color = Muted)
                        Button(onClick = showConnections) { Text("Open Connections") }
                    }
                    state.live -> Text("Open a conversation in desktop Zed and enter /remote-control to see it here.", color = Muted)
                    else -> {
                        Text("Reconnect to refresh your sessions.", color = Muted)
                        OutlinedButton(onClick = model::refresh, enabled = !state.connecting) { Text("Reconnect") }
                    }
                }
            }
        }
        listOf("Needs attention", "Running", "Ready & other").forEach { group ->
            val rows = groupedThreads[group].orEmpty()
            if (rows.isNotEmpty()) {
                item { SectionHeading(group.uppercase(), rows.size.toString()) }
                items(rows, key = { it.id }) { thread ->
                    ThreadRow(thread, state.live, thread.id in state.pinnedThreads, thread.id in state.updatedThreads, nowMs, { model.toggleSessionPin(thread.id) }) {
                        focusManager.clearFocus(force = true); model.selectThread(thread.id)
                    }
                }
            }
        }
    }
    if (showingNew) NewSessionDialog(state, model) { showingNew = false }
    if (showingHistory) HistoryDialog(state, model) { showingHistory = false }
}

@Composable
private fun HistoryDialog(state: AppState, model: ZedLinkViewModel, dismiss: () -> Unit) {
    var search by remember { mutableStateOf("") }
    val filtered = state.historyThreads.filter { entry ->
        search.isBlank() || "${entry.title} ${entry.projectName.orEmpty()} ${entry.projectRoot.orEmpty()}".contains(search, true)
    }
    FullscreenDialog(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "Close history", tint = Ink) }
                Text("Saved chat history", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.weight(1f))
                IconButton(onClick = model::loadHistoryList, enabled = !state.historyLoading) {
                    Icon(Icons.Default.Refresh, "Refresh history", tint = Ink)
                }
            }
            HorizontalDivider(color = Line)
            OutlinedTextField(
                search, { search = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                label = { Text("Search saved chats or projects") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = { if (search.isNotEmpty()) IconButton(onClick = { search = "" }) { Icon(Icons.Default.Close, "Clear") } },
                singleLine = true, shape = RoundedCornerShape(14.dp),
            )
            if (state.historyError.isNotBlank()) Notice(state.historyError)
            if (state.historyLoading || state.historyOpeningId != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                    if (!state.historyLoading && filtered.isEmpty()) {
                        item {
                            Text(
                                if (state.historyThreads.isEmpty()) "No saved chats found in allowed Zed projects." else "No saved chats match your search.",
                                color = Muted,
                            )
                        }
                    }
                    items(filtered, key = { it.id }) { entry ->
                        val opening = state.historyOpeningId == entry.id
                        val age = formatRelativeTime(entry.updatedAtMs)
                        val meta = listOfNotNull(
                            entry.projectName,
                            if (!entry.workspaceOpen) "Closed project" else null,
                            age,
                        ).joinToString(" · ")
                        val shape = RoundedCornerShape(14.dp)
                        Column(
                            Modifier.fillMaxWidth().clip(shape).background(Surface).border(1.dp, Line, shape)
                                .clickable(enabled = state.live && state.historyOpeningId == null && "thread.open_history" in state.capabilities) {
                                    model.openHistoryThread(entry) { dismiss() }
                                }.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(entry.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (opening) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            }
                            if (meta.isNotBlank()) Text(meta, color = Muted, fontSize = 12.sp)
                        }
                }
            }
        }
    }
}

@Composable
private fun NewSessionDialog(state: AppState, model: ZedLinkViewModel, dismiss: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var agentId by remember { mutableStateOf("zed-agent") }
    var expanded by remember { mutableStateOf(false) }
    var selectedWorkspaceId by remember { mutableStateOf<String?>(null) }
    var workspaceExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.loadCreateOptions() }
    LaunchedEffect(state.createAgents) {
        if (state.createAgents.none { it.id == agentId }) agentId = state.createAgents.firstOrNull()?.id ?: "zed-agent"
    }
    LaunchedEffect(state.createWorkspaces) {
        if (selectedWorkspaceId == null || state.createWorkspaces.none { it.workspaceId == selectedWorkspaceId }) {
            selectedWorkspaceId = state.createWorkspaces.firstOrNull()?.workspaceId
        }
    }
    val chosenWorkspace = state.createWorkspaces.firstOrNull { it.workspaceId == selectedWorkspaceId }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("New Agent session") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(title, { title = it }, label = { Text("Optional title") }, singleLine = true)
                if (state.createWorkspaces.isNotEmpty()) {
                    Box {
                        OutlinedButton(onClick = { workspaceExpanded = true }, Modifier.fillMaxWidth()) {
                            Text("Project · ${chosenWorkspace?.projectName ?: "Choose project"}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        DropdownMenu(expanded = workspaceExpanded, onDismissRequest = { workspaceExpanded = false }) {
                            state.createWorkspaces.forEach { ws ->
                                DropdownMenuItem(
                                    text = { Column { Text(ws.projectName); Text(ws.projectRoot, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                                    onClick = { selectedWorkspaceId = ws.workspaceId; workspaceExpanded = false },
                                )
                            }
                        }
                    }
                }
                Box {
                    OutlinedButton(onClick = { expanded = true }, Modifier.fillMaxWidth()) {
                        Text(state.createAgents.firstOrNull { it.id == agentId }?.name ?: "Choose agent")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        state.createAgents.forEach { agent ->
                            DropdownMenuItem(text = { Text("${agent.name}${if (agent.kind == "external_acp") " · ACP" else ""}") },
                                onClick = { agentId = agent.id; expanded = false })
                        }
                    }
                }
                Text("The agent, model, tools, permissions, and project remain configured in desktop Zed.", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = state.createAgents.isNotEmpty() && !state.creatingThread, onClick = {
                model.createThread(title, agentId, chosenWorkspace); dismiss()
            }) { Text("CREATE") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("CANCEL") } },
        containerColor = Surface,
    )
}

@Composable
private fun ConnectionStrip(state: AppState, model: ZedLinkViewModel) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .clip(RoundedCornerShape(14.dp)).background(Surface).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            TextButton(onClick = { expanded = true }) {
                Text("${state.profile?.name} › ${state.targets.firstOrNull { it.id == state.targetId }?.label ?: "Workspace"} ▾", color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text(state.profile?.endpoint.orEmpty()) }, onClick = {}, enabled = false)
                state.targets.forEach { target -> DropdownMenuItem(text = { Text(target.label + if (target.available) "" else " · unavailable") }, enabled = target.available, onClick = { expanded = false; model.selectTarget(target.id) }) }
            }
        }
        Box(Modifier.size(7.dp).background(if (state.live) Green else Warning, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(if (state.live) (if (state.isDirectLan) "Direct LAN" else "Remote") else state.status, color = if (state.live) Green else Warning,
            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 112.dp))
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
internal fun ThreadRow(thread: NativeThread, live: Boolean, pinned: Boolean, updated: Boolean, nowMs: Long = System.currentTimeMillis(), togglePin: () -> Unit, open: () -> Unit) {
    val activity = SessionActivity.from(thread)
    val tint = if (activity.attention) Warning else if (activity.running) Blue else Muted
    val shape = RoundedCornerShape(16.dp)
    Row(Modifier.padding(horizontal = 16.dp, vertical = 5.dp).fillMaxWidth()
        .clip(shape).background(Surface).border(1.dp, Line, shape),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).testTag("thread-${thread.id}").clickable(onClick = open).padding(start = 16.dp, end = 4.dp, top = 14.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            val count = when {
                activity == SessionActivity.APPROVAL && thread.approvalCount != null -> " (${thread.approvalCount})"
                activity == SessionActivity.INPUT && thread.inputCount != null -> " (${thread.inputCount})"
                else -> ""
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(7.dp).background(tint, CircleShape))
                Text(thread.agentName.uppercase(), style = monoLabel(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("${if (live) "" else "Last known · "}${activity.label}$count", color = tint, fontSize = 11.sp, modifier = Modifier.widthIn(max = 150.dp))
            }
            Text(thread.title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            val liveRunningMs = thread.runningObservedMs?.let { base ->
                val delta = thread.runningObservedAtMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
                base + delta
            }
            val runningLabel = if (live && activity.running) formatElapsedDuration(liveRunningMs)?.let { "Running · $it" } else null
            val ageLabel = runningLabel ?: formatRelativeTime(thread.updatedAtMs ?: thread.lastActivityMs, nowMs)
            val metaLine = listOfNotNull(thread.projectName, ageLabel).joinToString(" · ")
            if (metaLine.isNotBlank()) Text(
                metaLine,
                color = if (live && runningLabel != null) Blue else Muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (updated) Text("New activity", color = Blue, fontSize = 12.sp)
        }
        IconButton(onClick = togglePin) { Icon(Icons.Default.PushPin, if (pinned) "Unpin session" else "Pin session", tint = if (pinned) Blue else Subtle, modifier = Modifier.size(18.dp)) }
    }
}

@Composable
private fun ConversationScreen(state: AppState, model: ZedLinkViewModel) {
    val snapshot = state.snapshot?.takeIf { it.threadId == state.selectedThreadId }
    val context = LocalContext.current
    val imageScope = rememberCoroutineScope()
    val stableThreadScope = listOf(state.profile?.gatewayId, state.targetId, state.selectedThreadId)
    var showImages by remember(stableThreadScope) { mutableStateOf(false) }
    var viewingImage by remember(stableThreadScope) { mutableStateOf<ImageSource?>(null) }
    val hasSnapshotImages = snapshot?.entryMeta?.any { it?.imageIds?.isNotEmpty() == true } == true
    val canOpenConversationImages = snapshot != null && ((state.live && "thread.image" in state.capabilities) || hasSnapshotImages)
    if (showImages && canOpenConversationImages && snapshot != null) {
        ConversationImages(snapshot, model) { showImages = false }
    }
    viewingImage?.let { source ->
        ImageViewer(source, model) { viewingImage = null }
    }
    var imageToReview by remember(state.selectedThreadId) { mutableStateOf<Bitmap?>(null) }
    var imageLoading by remember { mutableStateOf(false) }
    fun reviewImage(uri: android.net.Uri?) {
        if (uri == null || imageLoading) return
        imageLoading = true
        imageScope.launch {
            imageToReview = runCatching { loadPromptBitmap(context, uri) }.getOrNull()
            if (imageToReview == null) model.reportIssue("This image could not be opened. Check the source app's sharing permission.")
            imageLoading = false
        }
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { reviewImage(it) }
    fun pasteImage() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        var uri: android.net.Uri? = null
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val candidate = clip.getItemAt(i)?.uri
                if (candidate != null) {
                    uri = candidate
                    break
                }
            }
        }
        if (uri == null) model.reportIssue("The phone clipboard does not contain an image.") else reviewImage(uri)
    }
    imageToReview?.let { bitmap -> ImageAnnotationDialog(bitmap, { imageToReview = null }) { data ->
        model.addImage(data); imageToReview = null
    } }
    var showCommands by remember(state.selectedThreadId) { mutableStateOf(false) }
    var commandsOpenedBySlash by remember(state.selectedThreadId) { mutableStateOf(false) }
    var chosenSlashDraft by remember(state.selectedThreadId) { mutableStateOf("") }
    state.localConfirmation?.let { command -> AlertDialog(onDismissRequest = model::dismissLocalCommand, title = { Text("Run desktop action?") },
        text = { Text(command.confirmation ?: "Confirm this desktop action.") },
        confirmButton = { TextButton(onClick = model::confirmLocalCommand) { Text("Run /${command.name}") } },
        dismissButton = { TextButton(onClick = model::dismissLocalCommand) { Text("Cancel") } }) }
    var showClipboard by remember(state.selectedThreadId) { mutableStateOf(false) }
    if (showClipboard) RemoteClipboardDialog(state, model, model::replaceDraft, { showClipboard = false }, "prompt")
    var showActions by remember(state.selectedThreadId) { mutableStateOf(false) }
    var searchOpen by rememberSaveable(state.selectedThreadId) { mutableStateOf(false) }
    var showRename by remember(state.selectedThreadId) { mutableStateOf(false) }
    var showUnexpose by remember(state.selectedThreadId) { mutableStateOf(false) }
    var showContextPage by remember(state.selectedThreadId) { mutableStateOf<String?>(null) }
    var showAgentHistory by remember(state.selectedThreadId) { mutableStateOf(false) }
    var historyChildId by remember(state.selectedThreadId) { mutableStateOf<String?>(null) }
    var lastKnownTitle by remember(state.selectedThreadId, state.instanceId, state.epoch) { mutableStateOf(state.threads.firstOrNull { it.id == state.selectedThreadId }?.title ?: "Agent thread") }
    LaunchedEffect(snapshot?.title) { if (snapshot?.threadId == state.selectedThreadId) snapshot?.title?.takeIf { it.isNotBlank() }?.let { lastKnownTitle = it } }
    BackHandler(enabled = showContextPage == null) {
        when {
            showCommands -> {
                showCommands = false
                commandsOpenedBySlash = false
                if (model.draftText.startsWith("/")) chosenSlashDraft = model.draftText
            }
            searchOpen -> searchOpen = false
            else -> model.closeThread()
        }
    }
    if (showAgentHistory) AlertDialog(
        onDismissRequest = { showAgentHistory = false },
        title = { Text("Agent history") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
                items(snapshot?.subagents.orEmpty(), key = { it.id }) { child ->
                    TextButton(
                        onClick = { historyChildId = child.id; showAgentHistory = false },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(child.title)
                            Text(child.status, color = Muted, style = monoLabel())
                        }
                    }
                }
                if (snapshot?.subagents.isNullOrEmpty()) item {
                    Text("No parallel agents in this conversation yet.", color = Muted)
                }
            }
        },
        confirmButton = { TextButton(onClick = { showAgentHistory = false }) { Text("Close") } },
        containerColor = Surface,
    )
    historyChildId?.let { id -> SubagentReader(id, model) { historyChildId = null } }
    var showAgentSettings by remember(state.selectedThreadId) { mutableStateOf(false) }
    if (showAgentSettings) AgentSettingsDialog(state, model) { showAgentSettings = false }
    var showContextUsage by remember(state.selectedThreadId) { mutableStateOf(false) }
    val activeContextUsage = snapshot?.contextUsage ?: ContextUsage.fromSettings(state.threadSettings)
    LaunchedEffect(activeContextUsage == null) {
        if (activeContextUsage == null && showContextUsage) showContextUsage = false
    }
    if (showContextUsage && activeContextUsage != null) {
        ContextUsageDialog(
            usage = activeContextUsage,
            state = state,
            model = model,
            onDismiss = { showContextUsage = false },
        )
    }
    var proposedTitle by remember(snapshot?.threadId) { mutableStateOf(snapshot?.title.orEmpty()) }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = model::closeThread) { Icon(Icons.Default.ArrowBack, "Sessions", tint = Ink) }
            Column(Modifier.weight(1f)) {
                ConversationPhase(state, snapshot)
            }
            Row {
                IconButton(onClick = { showContextPage = "Changes"; model.loadProjectContext() }) { Icon(Icons.Default.Edit, "Project changes", tint = Ink) }
                IconButton(onClick = { showContextPage = "Terminal"; model.loadProjectContext() }) { Icon(Icons.Default.GridView, "Workspace", tint = Ink) }
            }
            Box {
                IconButton(onClick = { showActions = true }) { Icon(Icons.Default.MoreVert, "Session actions", tint = Ink) }
                DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                    DropdownMenuItem(text = { Text("Find in conversation") }, leadingIcon = { Icon(Icons.Default.Search, null) },
                        enabled = snapshot != null, onClick = { showActions = false; searchOpen = true })
                    if (canOpenConversationImages || (state.live && "thread.image" in state.capabilities)) {
                        DropdownMenuItem(
                            text = { Text("Conversation images") },
                            leadingIcon = { Icon(Icons.Default.PhotoLibrary, null) },
                            enabled = snapshot != null,
                            onClick = { showActions = false; showImages = true },
                        )
                    }
                    DropdownMenuItem(text = { Text("Agent history") }, leadingIcon = { Icon(Icons.Default.History, null) }, onClick = { showActions = false; showAgentHistory = true })
                    DropdownMenuItem(text = { Text("Agent settings") }, leadingIcon = { Icon(Icons.Default.Tune, null) }, onClick = { showActions = false; model.refreshThreadSettings(); showAgentSettings = true })
                    if (state.pendingReview && !state.sending) {
                        DropdownMenuItem(text = { Text("Check delivery") }, onClick = { showActions = false; model.restoreReceipt() })
                        DropdownMenuItem(text = { Text("I checked Zed · clear locally") }, onClick = { showActions = false; model.acknowledgeReceipt() })
                    }
                    if (state.canRetry && state.live && !state.sending) {
                        DropdownMenuItem(text = { Text("Retry original request") }, onClick = { showActions = false; model.retryPending() })
                    }
                    if (state.delivery.isNotBlank()) {
                        DropdownMenuItem(text = { Text(state.delivery) }, enabled = false, onClick = {})
                    }
                    DropdownMenuItem(text = { Text("Rename session") }, leadingIcon = { Icon(Icons.Default.Edit, null) },
                        enabled = state.live && !state.snapshotFromCache && "thread.rename" in state.capabilities,
                        onClick = { proposedTitle = snapshot?.title.orEmpty(); showActions = false; showRename = true })
                    DropdownMenuItem(text = { Text("Stop exposing") }, leadingIcon = { Icon(Icons.Default.VisibilityOff, null) },
                        enabled = state.live && !state.snapshotFromCache && "thread.unexpose" in state.capabilities,
                        onClick = { showActions = false; showUnexpose = true })
                }
            }
        }
        Text(lastKnownTitle, fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
        Rule()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (snapshot == null) {
                if ((state.live || state.connecting) && state.issue.isBlank()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Ink) }
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            if (!state.live) "Not cached for offline reading" else "Could not load conversation",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                        )
                        Text(
                            if (!state.live) "Reconnect to download this transcript." else state.issue.ifBlank { "Try reconnecting to desktop Zed." },
                            color = Muted,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = model::refresh, enabled = !state.connecting) { Text(if (!state.live) "Reconnect" else "Retry") }
                            TextButton(onClick = model::closeThread) { Text("Back to sessions") }
                        }
                    }
                }
            } else Messages(snapshot, model, searchOpen, { searchOpen = false }, {
                showContextPage = "Changes"
                model.loadProjectContext(openDiff = true)
            }, onOpenImage = { viewingImage = it }, modifier = Modifier.fillMaxSize())
            if (state.issue.isNotBlank()) {
                Notice(
                    text = state.issue,
                    modifier = Modifier.align(Alignment.TopCenter),
                    floating = true,
                )
            }
            if (state.delivery.isNotBlank() && (!state.live || state.sending || state.pendingReview)) {
                if (state.pendingReview && !state.sending) {
                    Surface(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = Raised,
                        shadowElevation = 6.dp,
                        border = androidx.compose.foundation.BorderStroke(1.dp, Warning.copy(alpha = 0.6f)),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(state.delivery, color = Warning, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = model::restoreReceipt) { Text("Check", fontSize = 12.sp) }
                                if (state.canRetry && state.live) {
                                    Button(
                                        onClick = model::retryPending,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    ) { Text("Retry original", fontSize = 12.sp) }
                                }
                                TextButton(onClick = model::acknowledgeReceipt) { Text("Clear locally", fontSize = 12.sp) }
                            }
                        }
                    }
                } else {
                    Notice(
                        text = state.delivery,
                        modifier = Modifier.align(Alignment.BottomCenter),
                        floating = true,
                        dismissible = !state.sending,
                    )
                }
            }
        }
        snapshot?.agentError?.let { error ->
            val clipboard = LocalClipboardManager.current
            var copiedError by remember(error) { mutableStateOf(false) }
            LaunchedEffect(copiedError) { if (copiedError) { delay(2000); copiedError = false } }
            Column(Modifier.fillMaxWidth().background(Surface).padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(error.title, color = Warning, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString("${error.title}\n${error.message}"))
                            copiedError = true
                        },
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            if (copiedError) Icons.Default.Check else Icons.Default.ContentCopy,
                            if (copiedError) "Copied error" else "Copy error",
                            tint = if (copiedError) Green else Muted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                SelectionContainer {
                    Column(Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState())) {
                        Text(error.message, color = Warning, fontSize = 12.sp)
                    }
                }
                if (error.retrying) Text("Desktop Zed is retrying this request.", color = Muted, fontSize = 12.sp)
            }
        }
        if (state.attachments.isNotEmpty() || state.contextPaths.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.attachments.forEach { image -> AssistChip(onClick = { model.removeImage(image.id) },
                    label = { Text(image.name) }, leadingIcon = { Icon(Icons.Default.Close, "Remove image", Modifier.size(16.dp)) }) }
                state.contextPaths.sorted().forEach { path -> AssistChip(onClick = { model.toggleContextPath(path) },
                    label = { Text(path, maxLines = 1) }, leadingIcon = { Icon(Icons.Default.Close, "Remove file", Modifier.size(16.dp)) }) }
            }
        }
        if (showCommands) CommandList(
            commands = state.commands,
            slashOnly = commandsOpenedBySlash,
            slashFilter = if (commandsOpenedBySlash && model.draftText.startsWith("/")) model.draftText.removePrefix("/") else "",
            delegate = { model.prepareSubagentTask(); showCommands = false; commandsOpenedBySlash = false },
            clipboard = { showClipboard = true; showCommands = false; commandsOpenedBySlash = false },
            attachImage = { showCommands = false; commandsOpenedBySlash = false; imagePicker.launch("image/*") },
            pasteImage = { showCommands = false; commandsOpenedBySlash = false; pasteImage() },
            recover = { model.refresh(); showCommands = false; commandsOpenedBySlash = false },
        ) {
            model.insertCommand(it)
            chosenSlashDraft = model.draftText
            showCommands = false
            commandsOpenedBySlash = false
        }
        Composer(
            state = state,
            model = model,
            commands = {
                val next = !showCommands
                showCommands = next
                commandsOpenedBySlash = false
                if (!next && model.draftText.startsWith("/")) chosenSlashDraft = model.draftText
                if (next) model.refreshCommands()
            },
            attachImage = { imagePicker.launch("image/*") },
            onReceiveImageUri = { reviewImage(it) },
            imageLoading = imageLoading,
            chosenSlashDraft = chosenSlashDraft,
            commandsOpenedBySlash = commandsOpenedBySlash,
            onSlashTriggered = {
                val alreadyOpen = commandsOpenedBySlash
                showCommands = true
                commandsOpenedBySlash = true
                if (!alreadyOpen) model.refreshCommands()
            },
            onSlashDismissed = {
                showCommands = false
                commandsOpenedBySlash = false
            },
            onClearChosenSlash = { chosenSlashDraft = "" },
            onSubmitted = {
                showCommands = false
                commandsOpenedBySlash = false
                chosenSlashDraft = model.draftText
            },
            onOpenSettings = { model.refreshThreadSettings(); showAgentSettings = true },
            contextUsage = activeContextUsage,
            onOpenContextUsage = { showContextUsage = true },
        )
    }
    if (showContextPage != null) {
        ProjectContextScreen(state, model, showContextPage ?: "Terminal") { showContextPage = null }
    }
    }
    if (showRename) AlertDialog(
        onDismissRequest = { showRename = false },
        title = { Text("Rename session") },
        text = { OutlinedTextField(proposedTitle, { proposedTitle = it }, label = { Text("Session title") }, singleLine = true) },
        confirmButton = { TextButton(enabled = proposedTitle.isNotBlank(), onClick = {
            model.renameSelectedThread(proposedTitle); showRename = false
        }) { Text("RENAME") } },
        dismissButton = { TextButton(onClick = { showRename = false }) { Text("CANCEL") } },
        containerColor = Surface,
    )
    if (showUnexpose) AlertDialog(
        onDismissRequest = { showUnexpose = false },
        title = { Text("Stop exposing this session?") },
        text = { Text("The Agent keeps running in desktop Zed. Remote access to this session stops.") },
        confirmButton = { TextButton(onClick = { model.unexposeSelectedThread(); showUnexpose = false }) { Text("STOP EXPOSING") } },
        dismissButton = { TextButton(onClick = { showUnexpose = false }) { Text("CANCEL") } },
        containerColor = Surface,
    )
}

@Composable
internal fun ProjectContextScreen(state: AppState, model: ZedLinkViewModel, initialPage: String = "Terminal", close: () -> Unit) {
    var page by rememberSaveable(state.selectedThreadId, initialPage) { mutableStateOf(initialPage) }
    var selectedDiffPath by remember(state.selectedThreadId) { mutableStateOf<String?>(null) }
    var fullFiles by remember { mutableStateOf(false) }
    var terminalOnly by rememberSaveable { mutableStateOf(false) }
    val keyboardVisible = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
    if (fullFiles) ProjectFileBrowser(state, model) { fullFiles = false }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    fun closeWorkspace() { keyboard?.hide(); focus.clearFocus(); close() }
    BackHandler(onBack = ::closeWorkspace)
    // Use the activity window and its IME insets, rather than a second dialog window.
    Box(Modifier.fillMaxSize()) {
        Surface(color = Black, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (terminalOnly) "Terminal" else "Workspace", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (page == "Terminal") IconButton(onClick = { terminalOnly = !terminalOnly }) {
                        Icon(if (terminalOnly) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            if (terminalOnly) "Show workspace tabs" else "Expand terminal")
                    }
                    IconButton(onClick = ::closeWorkspace) { Icon(Icons.Default.Close, "Close workspace") }
                }
                if (!terminalOnly && !(page == "Terminal" && keyboardVisible)) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    listOf("Files", "Changes", "Terminal", "Tasks", "Debug").forEach { label ->
                        val selected = page == label
                        val underline = Ink
                        TextButton(onClick = { page = label }, shape = RectangleShape,
                            modifier = Modifier.heightIn(min = 44.dp).drawBehind {
                                if (selected) drawRect(underline, topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - 2.dp.toPx()),
                                    size = androidx.compose.ui.geometry.Size(size.width, 2.dp.toPx()))
                            }) { Text(label, color = if (selected) Ink else Muted, fontSize = 12.sp) }
                    }
                }
                Rule()
                if (page != "Terminal" && !state.live) Notice("Offline · Showing last known workspace state. Reconnect to refresh or run actions.")
                if (page != "Terminal" && state.issue.isNotBlank()) Notice(state.issue)
                if (page == "Terminal") {
                    Box(Modifier.weight(1f)) { TerminalScreen(state, model) }
                } else Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    when (page) {
                        "Files" -> {
                            Text("PROJECT FILES", style = monoLabel(), modifier = Modifier.padding(top = 12.dp))
                            TextButton(onClick = { fullFiles = true }) {
                                Icon(Icons.Default.FolderOpen, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Browse files and folders")
                            }
                        }
                        "Changes" -> {
                            if (state.live) state.editReview?.let { EditReviewCard(it, model) }
                            Text("GIT CHANGES · ${state.changes.size} ${if (state.changes.size == 1) "FILE" else "FILES"}",
                                style = monoLabel(), modifier = Modifier.padding(top = 12.dp))
                            TextButton(onClick = model::loadDiff, enabled = state.live && state.changesRevision != null && "changes.diff" in state.capabilities && !state.previewLoading) { Text("LOAD FULL DIFF") }
                            if (state.previewLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (state.changes.isEmpty()) Text(if (state.live) "No working tree changes" else "Offline · Working tree changes unavailable", color = Muted)
                            state.changes.forEach { change ->
                                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).clickable { selectedDiffPath = change.id; if (state.previewTitle != "Working tree diff") model.loadDiff() }) {
                                        Text(change.id, maxLines = 2, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                        Text("${change.status} · ${change.staging}", color = Muted, fontSize = 11.sp)
                                    }
                                    TextButton(onClick = { model.mutateChange(change) },
                                        enabled = state.live && ((if (change.staging == "staged") "changes.unstage" else "changes.stage") in state.capabilities)) {
                                        Text(if (change.staging == "staged") "UNSTAGE" else "STAGE")
                                    }
                                }
                                Rule()
                            }
                            if (state.previewTitle == "Working tree diff" && state.previewContent.isNotEmpty()) {
                                val selected = selectedDiffPath?.let { path -> diffSection(state.previewContent, path) }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(selectedDiffPath ?: state.previewTitle, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(top = 14.dp))
                                    if (selectedDiffPath != null) TextButton(onClick = { selectedDiffPath = null }) { Text("ALL FILES") }
                                }
                                if (selectedDiffPath != null && selected == null) Text("This file is outside the loaded diff. Showing the available diff.", color = Warning, fontSize = 11.sp)
                                if (state.previewTruncated) Text("Partial diff · native size limit", color = Warning, fontSize = 11.sp)
                                val shown = selected ?: state.previewContent
                                val added = shown.lineSequence().count { it.startsWith("+") && !it.startsWith("+++") }
                                val removed = shown.lineSequence().count { it.startsWith("-") && !it.startsWith("---") }
                                Text("+$added  −$removed in loaded diff", color = Muted, fontSize = 11.sp)
                                SelectionContainer { Text(shown, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                            }
                        }
                        "Tasks" -> {
                            if ("task.catalog" in state.capabilities) {
                                Text("RUN CONFIGURED TASK", style = monoLabel(), modifier = Modifier.padding(top = 12.dp))
                                if (state.configuredTasks.isEmpty()) {
                                    Text("No configured Zed tasks are available for this project.", color = Muted, fontSize = 12.sp)
                                }
                                state.configuredTasks.forEach { task ->
                                    TextButton(onClick = { model.runConfiguredTask(task) }, enabled = state.live && !state.snapshotFromCache && "task.run" in state.capabilities,
                                        modifier = Modifier.fillMaxWidth()) {
                                        Row(Modifier.fillMaxWidth()) {
                                            Text(task.label, modifier = Modifier.weight(1f), maxLines = 1)
                                            Text(task.source.uppercase(), color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                        }
                                    }
                                }
                            }
                            if (state.live && "task.catalog" !in state.capabilities) Text("Enable Start Configured Tasks in desktop ZedLink settings.", color = Muted)
                        }
                        "Debug" -> {
                            Text("DEBUGGER", style = monoLabel(), modifier = Modifier.padding(top = 12.dp))
                            if (!state.live) {
                                Text("Reconnect to view or control debugger sessions.", color = Muted, fontSize = 12.sp)
                            } else if ("debugger.catalog" !in state.capabilities) {
                                Text("Enable Start Configured Debuggers in desktop ZedLink settings and restart patched Zed.", color = Muted, fontSize = 12.sp)
                            } else if (state.debuggerCatalog.isEmpty()) {
                                Text("No configured Zed debuggers are available for this project.", color = Muted, fontSize = 12.sp)
                            }
                            state.debuggerCatalog.forEach { scenario ->
                                TextButton(onClick = { model.launchDebugger(scenario) }, enabled = state.live && !state.snapshotFromCache && "debugger.launch" in state.capabilities,
                                    modifier = Modifier.fillMaxWidth()) {
                                    Row(Modifier.fillMaxWidth()) {
                                        Text(scenario.label, modifier = Modifier.weight(1f), maxLines = 1)
                                        Text(scenario.adapter.uppercase(), color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                            if (state.live && "debugger.snapshot" !in state.capabilities) {
                                Text("Enable View Debugger Sessions in desktop ZedLink settings and restart patched Zed.", color = Muted, fontSize = 12.sp)
                            } else if (state.live && state.debuggerSessions.isEmpty()) {
                                Text("No debugger session is running in this Zed project.", color = Muted, fontSize = 12.sp)
                            }
                            state.debuggerSessions.forEach { debugger ->
                                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(debugger.label, fontWeight = FontWeight.SemiBold)
                                            Text(debugger.adapter, color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                        }
                                        if (!debugger.terminated) {
                                            if (debugger.canRestart) {
                                                TextButton(onClick = { model.controlDebugger(debugger, "restart") }, enabled = state.live && !state.snapshotFromCache && "debugger.control" in state.capabilities) { Text("RESTART") }
                                            }
                                            TextButton(onClick = { model.controlDebugger(debugger, "stop") }, enabled = state.live && !state.snapshotFromCache && "debugger.control" in state.capabilities) { Text("STOP", color = MaterialTheme.colorScheme.error) }
                                        }
                                    }
                                    debugger.threads.forEach { thread ->
                                        Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp)) {
                                            Text("${thread.name} · ${thread.status.uppercase()}", fontSize = 12.sp)
                                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                                if (thread.status == "running") {
                                                    TextButton(onClick = { model.controlDebugger(debugger, "pause", thread) }, enabled = state.live && !state.snapshotFromCache && "debugger.control" in state.capabilities) { Text("PAUSE") }
                                                } else if (thread.status == "stopped") {
                                                    listOf("continue" to "CONTINUE", "step_over" to "OVER", "step_in" to "INTO", "step_out" to "OUT").forEach { (action, label) ->
                                                        TextButton(onClick = { model.controlDebugger(debugger, action, thread) }, enabled = state.live && !state.snapshotFromCache && "debugger.control" in state.capabilities) { Text(label) }
                                                    }
                                                    if (debugger.canStepBack) {
                                                        TextButton(onClick = { model.controlDebugger(debugger, "step_back", thread) }, enabled = state.live && !state.snapshotFromCache && "debugger.control" in state.capabilities) { Text("BACK") }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun diffSection(content: String, path: String): String? {
    val sections = content.split(Regex("(?m)(?=^diff --git )"))
    return sections.firstOrNull { section ->
        val header = section.lineSequence().firstOrNull().orEmpty()
        header.endsWith(" b/$path") || header.endsWith(" \"b/$path\"")
    }?.takeIf { it.startsWith("diff --git ") }
}

@Composable
private fun ConversationPhase(state: AppState, snapshot: ThreadSnapshot?) {
    val waiting = state.live && !state.snapshotFromCache && snapshot?.waitingForUser(state.elicitations) == true
    val working = state.live && !state.snapshotFromCache && snapshot?.isBusy == true && !waiting && snapshot.activityPhase != "paused_tool"
    val observedBaseMs = snapshot?.runningObservedMs
    val baseUptime = remember(working, observedBaseMs) { android.os.SystemClock.elapsedRealtime() }
    var elapsedTickMs by remember(working, observedBaseMs) { mutableLongStateOf(observedBaseMs ?: -1L) }
    val lifecycle = LocalLifecycleOwner.current
    LaunchedEffect(lifecycle, working, observedBaseMs) {
        if (working && observedBaseMs != null) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                elapsedTickMs = observedBaseMs + (android.os.SystemClock.elapsedRealtime() - baseUptime)
                while (true) {
                    delay(1000)
                    elapsedTickMs = observedBaseMs + (android.os.SystemClock.elapsedRealtime() - baseUptime)
                }
            }
        }
    }
    val runningSuffix = if (working && observedBaseMs != null) {
        formatElapsedDuration(elapsedTickMs)?.let { " · $it" }.orEmpty()
    } else ""
    val label = when {
        !state.live && state.connecting && snapshot != null -> "Cached · Connecting…"
        !state.live && snapshot != null -> "Cached · Offline"
        !state.live -> state.status
        snapshot == null -> "Loading conversation…"
        state.snapshotFromCache && state.syncingSnapshot -> "Cached · Syncing…"
        state.snapshotFromCache && !state.syncingSnapshot -> "Cached · Sync failed"
        waiting -> "Waiting for you"
        snapshot.activityPhase == "paused_tool" -> "Tool paused"
        working -> (if (snapshot.activityPhase == "compacting") "Compacting context" else "Working") + runningSuffix
        snapshot.agentError?.retrying == true -> "Retrying"
        snapshot.agentError != null -> "Request failed"
        snapshot.status == "Idle" -> "Ready"
        else -> snapshot.status
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (waiting) Icon(Icons.Default.PanTool, null, Modifier.size(14.dp), tint = Warning)
        if (working) {
            Box(Modifier.size(8.dp).background(Blue, CircleShape))
        }
        Text(label, color = if (waiting || !state.live || state.snapshotFromCache) Warning else Muted, fontSize = 11.sp)
    }
}

@Composable
private fun Messages(snapshot: ThreadSnapshot, model: ZedLinkViewModel, searchOpen: Boolean, closeSearch: () -> Unit, openChanges: () -> Unit, onOpenImage: (ImageSource) -> Unit, modifier: Modifier = Modifier) {
    var selectedChildId by remember(snapshot.threadId) { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val scrollScope = rememberCoroutineScope()
    var rewindPoint by remember { mutableStateOf<NativeRewindPoint?>(null) }
    var following by remember(snapshot.threadId) { mutableStateOf(true) }
    var lastReadTotal by remember(snapshot.threadId) { mutableIntStateOf(snapshot.totalEntries) }
    var searchQuery by rememberSaveable(snapshot.threadId) { mutableStateOf("") }
    var chosenMatch by remember(snapshot.threadId) { mutableIntStateOf(-1) }
    val matches = remember(snapshot.entries, snapshot.entryStartIndex, searchQuery) {
        if (searchQuery.isBlank()) emptyList() else snapshot.entries.indices
            .filter { snapshot.entries[it].contains(searchQuery, ignoreCase = true) }
            .map { snapshot.entryStartIndex + it }
    }
    val activeChildren = remember(snapshot.subagents, snapshot.approvals) {
        snapshot.subagents.filter { child -> child.isActive || snapshot.approvals.any { it.subagentId == child.id } }
    }
    val isLive = model.state.live
    val isCachedSnapshot = model.state.snapshotFromCache
    val canMutateLive = isLive && !isCachedSnapshot
    val canLoadImages = (isLive && "thread.image" in model.state.capabilities) || !isLive
    val canRewind = canMutateLive && !snapshot.isBusy && "thread.rewind" in model.state.capabilities
    val agentLabel = remember(model.state.threads, snapshot.threadId) {
        model.state.threads.firstOrNull { it.id == snapshot.threadId }?.agentName ?: "Zed Agent"
    }
    val scope = remember(model.state.profile?.gatewayId, model.state.targetId, model.state.instanceId, model.state.epoch, model.state.selectedThreadId) {
        projectAccessScope(model.state)
    }
    val rewindByIndex = remember(snapshot.rewindPoints) {
        snapshot.rewindPoints.associateBy { it.entryIndex }
    }
    val headerCount = (if (snapshot.hasOlderEntries) 1 else 0) + (if (activeChildren.isNotEmpty()) 1 else 0) + activeChildren.size
    val rootApprovals = remember(snapshot.approvals) {
        snapshot.approvals.filter { it.subagentId == null }.associateBy { it.id }
    }
    val activeThinking = canMutateLive && snapshot.isBusy && !snapshot.waitingForUser(model.state.elicitations) &&
        snapshot.activityPhase != "paused_tool"
    val approvalOffsets = remember(snapshot.entries, snapshot.entryMeta, rootApprovals) {
        snapshot.entries.indices.filter { snapshot.entryMeta.getOrNull(it)?.callId?.let(rootApprovals::containsKey) == true }
    }
    fun entryPosition(offset: Int) = headerCount + offset + approvalOffsets.count { it < offset }
    val fallbackStart = headerCount + snapshot.entries.size + approvalOffsets.size
    val linkedApprovalIds = remember(snapshot.entryMeta) { snapshot.entryMeta.mapNotNull { it?.callId }.toSet() }
    val linkedQuestionIds = remember(snapshot.entryMeta) { snapshot.entryMeta.mapNotNull { it?.elicitationId }.toSet() }
    val fallbackApprovals = remember(snapshot.approvals, linkedApprovalIds) {
        snapshot.approvals.filter { it.subagentId != null || it.id !in linkedApprovalIds }
    }
    val fallbackQuestions = remember(model.state.elicitations, linkedQuestionIds) {
        model.state.elicitations.filter { it.id !in linkedQuestionIds }
    }
    val hasEditReview = model.state.live && model.state.editReview != null
    val bottomIndex = fallbackStart + fallbackApprovals.size + fallbackQuestions.size +
        (if (hasEditReview) 1 else 0) + (if (model.state.queuedMessages.isNotEmpty()) 1 else 0)
    val firstApproval = snapshot.approvals.firstOrNull()?.takeIf { model.state.live }
    val firstQuestion = model.state.elicitations.firstOrNull()?.takeIf { model.state.live }
    val reviewTargetIndex = when {
        firstApproval != null -> snapshot.entryMeta.indexOfFirst { firstApproval.subagentId == null && it?.callId == firstApproval.id }
            .takeIf { it >= 0 }?.let { entryPosition(it) + 1 }
            ?: fallbackApprovals.indexOfFirst { it.id == firstApproval.id }.takeIf { it >= 0 }
                ?.let { fallbackStart + it }
        firstQuestion != null -> snapshot.entryMeta.indexOfFirst { it?.elicitationId == firstQuestion.id }
            .takeIf { it >= 0 }?.let { entryPosition(it) }
            ?: fallbackQuestions.indexOfFirst { it.id == firstQuestion.id }.takeIf { it >= 0 }
                ?.let { fallbackStart + fallbackApprovals.size + it }
        else -> null
    }
    fun jumpToMatch(index: Int) {
        val absolute = matches.getOrNull(index) ?: return
        chosenMatch = absolute
        following = false
        scrollScope.launch { list.scrollToItem(entryPosition(absolute - snapshot.entryStartIndex)) }
    }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, canScroll) ->
            if (scrolling) following = !canScroll
        }
    }
    LaunchedEffect(snapshot.totalEntries, following) { if (following) lastReadTotal = snapshot.totalEntries }
    LaunchedEffect(snapshot.threadId, snapshot.entries.lastOrNull(), bottomIndex, following) {
        if (following) list.scrollToItem(bottomIndex)
    }
    Column(modifier.fillMaxWidth()) {
    if (searchOpen) {
        val searchFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { searchFocus.requestFocus() }
        OutlinedTextField(searchQuery, { searchQuery = it; chosenMatch = -1 },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).focusRequester(searchFocus),
            label = { Text("Find in loaded conversation") }, singleLine = true,
            trailingIcon = {
                IconButton(onClick = { searchQuery = ""; chosenMatch = -1; closeSearch() }) {
                    Icon(Icons.Default.Close, "Close search")
                }
            })
        if (searchQuery.isNotBlank()) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val selected = matches.indexOf(chosenMatch)
            Text(if (matches.isEmpty()) "No matches in loaded entries" else "${if (selected < 0) 0 else selected + 1} of ${matches.size}",
                color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { jumpToMatch(if (selected <= 0) matches.lastIndex else selected - 1) }, enabled = matches.isNotEmpty()) { Text("Previous") }
            TextButton(onClick = { jumpToMatch(if (selected < 0 || selected == matches.lastIndex) 0 else selected + 1) }, enabled = matches.isNotEmpty()) { Text("Next") }
        }
    }
    val prevUserIndices = remember(snapshot.entries) {
        var lastUser: Int? = null
        snapshot.entries.mapIndexed { idx, entry ->
            val current = lastUser
            if (entry.startsWith("## User")) lastUser = idx
            current
        }
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("chat-transcript"), state = list, contentPadding = PaddingValues(bottom = 10.dp)) {
        if (snapshot.hasOlderEntries) item {
            TextButton(
                onClick = model::loadEarlierHistory,
                enabled = canMutateLive,
                shape = androidx.compose.ui.graphics.RectangleShape,
            ) {
                Text("LOAD EARLIER CONVERSATION · ${snapshot.entryStartIndex} REMAINING", color = Muted)
            }
        }
        if (activeChildren.isNotEmpty()) item("child-heading") {
            val activeCount = if (canMutateLive) snapshot.subagents.count { it.isActive } else 0
            Text(
                if (canMutateLive) "PARALLEL AGENTS · $activeCount ACTIVE" else "PARALLEL AGENTS · ${activeChildren.size}",
                color = Muted,
                style = monoLabel(),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        items(activeChildren, key = { "subagent:${it.id}" }) { child ->
            val needsApproval = canMutateLive && snapshot.approvals.any { it.subagentId == child.id }
            Row(Modifier.fillMaxWidth().clickable { selectedChildId = child.id }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (needsApproval) { Icon(Icons.Default.Warning, contentDescription = "Approval needed", tint = Warning); Spacer(Modifier.width(10.dp)) }
                else if (canMutateLive && child.isActive) { Box(Modifier.size(8.dp).background(Blue, CircleShape)); Spacer(Modifier.width(10.dp)) }
                Column(Modifier.weight(1f)) {
                    Text(child.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${if (needsApproval) "Approval needed" else child.status} · ${if (child.totalEntries > 0) child.totalEntries else child.entries.size} entries", color = Muted, style = monoLabel())
                }
                Icon(Icons.Default.ChevronRight, contentDescription = "View agent activity")
            }
            HorizontalDivider(color = Line)
        }
        snapshot.entries.forEachIndexed { index, markdown ->
            val absoluteIndex = snapshot.entryStartIndex + index
            val meta = snapshot.entryMeta.getOrNull(index)
            item(key = absoluteIndex) {
                val question = model.state.elicitations.firstOrNull { it.id == meta?.elicitationId }
                if (question != null) ElicitationCard(question, model)
                else {
                    val prevUserIdx = prevUserIndices.getOrNull(index)
                    val parsedEntry = remember(markdown, agentLabel) { NativeEntry.parse(markdown, agentLabel) }
                    val scrollToUserAction = remember(prevUserIdx, headerCount, approvalOffsets) {
                        prevUserIdx?.let { userOffset ->
                            {
                                following = false
                                scrollScope.launch { list.scrollToItem(entryPosition(userOffset)) }
                                Unit
                            }
                        }
                    }
                    Message(
                        parsedEntry,
                        activeThinking && index == snapshot.entries.lastIndex,
                        onScrollToUser = scrollToUserAction,
                    )
                }
                if (canLoadImages) {
                    meta?.imageIds?.forEach { id ->
                        val imageSource = remember(scope, absoluteIndex, id) { ImageSource(scope, absoluteIndex, id) }
                        ImageThumbnail(imageSource, model, onOpen = { onOpenImage(imageSource) })
                    }
                }
                rewindByIndex[absoluteIndex]?.let { point ->
                    if (canRewind) {
                        TextButton(onClick = { rewindPoint = point }) { Text("REWIND CONVERSATION HERE", color = Warning) }
                    }
                }
            }
            meta?.callId?.let(rootApprovals::get)?.let { approval ->
                item(key = "linked-approval:$absoluteIndex:${approval.id}") { ApprovalCard(approval, model) }
            }
        }
        items(fallbackApprovals, key = { "approval:${it.subagentId}:${it.turnId}:${it.id}" }) { ApprovalCard(it, model) }
        items(fallbackQuestions, key = { "elicitation:${it.id}" }) { ElicitationCard(it, model) }
        if (hasEditReview) model.state.editReview?.let { review ->
            item("edit-review") {
                if ("changes.snapshot" in model.state.capabilities) {
                    TextButton(onClick = openChanges, modifier = Modifier.fillMaxWidth()) {
                        Text("Review edits · ${review.summary}", modifier = Modifier.weight(1f))
                        Icon(Icons.Default.ChevronRight, null)
                    }
                } else EditReviewCard(review, model)
            }
        }
        if (model.state.queuedMessages.isNotEmpty()) item("queue") { QueueCard(model.state.queuedMessages, model) }
        item("transcript-bottom") { Spacer(Modifier.height(1.dp)) }
    }
    val reviewOffscreen by remember(reviewTargetIndex) {
        derivedStateOf {
            reviewTargetIndex != null && list.layoutInfo.visibleItemsInfo.none { it.index == reviewTargetIndex }
        }
    }
    val canScrollUp by remember { derivedStateOf { list.canScrollBackward } }
    AnimatedVisibility(reviewOffscreen,
        enter = fadeIn(), exit = fadeOut()) {
        TextButton(onClick = {
            reviewTargetIndex?.let { index ->
                following = false
                scrollScope.launch { list.scrollToItem(index) }
            }
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
            Icon(Icons.Default.Warning, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Review pending action")
        }
    }
    val lastUserOffset = remember(snapshot.entries) { snapshot.entries.indices.lastOrNull { snapshot.entries[it].startsWith("## User") } }
    if (!following || canScrollUp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canScrollUp) {
                TextButton(onClick = { following = false; scrollScope.launch { list.scrollToItem(0) } }) {
                    Icon(Icons.Default.VerticalAlignTop, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Top", fontSize = 12.sp)
                }
            }
            if (lastUserOffset != null) {
                TextButton(onClick = { following = false; scrollScope.launch { list.scrollToItem(entryPosition(lastUserOffset)) } }) {
                    Icon(Icons.Default.ArrowUpward, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("User", fontSize = 12.sp)
                }
            }
            if (!following) {
                val unread = (snapshot.totalEntries - lastReadTotal).coerceAtLeast(0)
                TextButton(onClick = { following = true }) {
                    Icon(Icons.Default.ArrowDownward, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp))
                    Text(if (unread > 0) "Latest ($unread)" else "Latest", fontSize = 12.sp)
                }
            }
        }
    }
    }
    selectedChildId?.let { id ->
        SubagentReader(id, model) { selectedChildId = null }
    }
    rewindPoint?.let { point -> AlertDialog(
        onDismissRequest = { rewindPoint = null }, title = { Text("Rewind this conversation?") },
        text = { Text("Messages and Agent edits after this point may be removed.") },
        confirmButton = { TextButton(onClick = { rewindPoint = null; model.rewind(point) }) { Text("REWIND") } },
        dismissButton = { TextButton(onClick = { rewindPoint = null }) { Text("CANCEL") } }, containerColor = Surface,
    ) }
}

@Composable
private fun ElicitationCard(item: NativeElicitation, model: ZedLinkViewModel) {
    val scope = listOf(model.state.profile?.gatewayId, model.state.targetId, model.state.instanceId, model.state.epoch, model.state.selectedThreadId)
    val values = remember(item.id, scope) { mutableStateMapOf<String, String>() }
    val selections = remember(item.id, scope) { mutableStateMapOf<String, Set<String>>() }
    var validation by remember(item.id, scope) { mutableStateOf("") }
    val submitting = (scope + item.id).joinToString("\n") in model.state.resolvingElicitations
    val enabled = model.state.live && "elicitation.respond" in model.state.capabilities && !submitting
    Column(Modifier.fillMaxWidth().background(Surface).border(1.dp, Warning).padding(14.dp)) {
        Text("INPUT REQUESTED", color = Warning, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        Text(item.message, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 8.dp))
        item.url?.let { Text(it, color = Blue, fontSize = 12.sp) }
        item.fields.forEach { field ->
            val title = field.title + if (field.required) " *" else ""
            when {
                field.type == "boolean" -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(ElicitationForm.value(field, values) == "true", { values[field.id] = it.toString() }, enabled = enabled)
                    Text(title)
                }
                field.type == "array" && field.choices.isNotEmpty() -> {
                    Text(title)
                    field.choices.forEach { choice ->
                        val selected = selections[field.id] ?: field.defaultArray.orEmpty().toSet()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(choice in selected, { selections[field.id] = if (it) selected + choice else selected - choice }, enabled = enabled)
                            Text(choice)
                        }
                    }
                }
                field.choices.isNotEmpty() -> {
                    var expanded by remember(item.id, field.id) { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { expanded = true }, enabled = enabled) { Text("$title: ${ElicitationForm.value(field, values).ifEmpty { "No value" }}") }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            if (!field.required) DropdownMenuItem(text = { Text("No value") }, onClick = { values[field.id] = ""; expanded = false })
                            field.choices.forEach { choice -> DropdownMenuItem(text = { Text(choice) }, onClick = { values[field.id] = choice; expanded = false }) }
                        }
                    }
                }
                else -> OutlinedTextField(ElicitationForm.value(field, values), { values[field.id] = it }, label = { Text(title) }, enabled = enabled, modifier = Modifier.fillMaxWidth())
            }
        }
        if (validation.isNotEmpty()) Text(validation, color = Warning)
        if (submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { model.respondElicitation(item, "decline") }, enabled = enabled) { Text("DECLINE") }
            Button(onClick = {
                try { val content = ElicitationForm.content(item.fields, values, selections); validation = ""; model.respondElicitation(item, "accept", org.json.JSONObject(content)) }
                catch (error: IllegalArgumentException) { validation = error.message.orEmpty() }
            }, enabled = enabled, shape = androidx.compose.ui.graphics.RectangleShape) { Text("SUBMIT") }
        }
    }
}

@Composable
private fun EditReviewCard(review: NativeEditReview, model: ZedLinkViewModel) {
    val enabled = model.state.live && review.matches(model.state.snapshot) && "thread.edit_review.respond" in model.state.capabilities
    Column(Modifier.fillMaxWidth().background(Surface).border(1.dp, Line).padding(14.dp)) {
        Text("REVIEW AGENT EDITS", style = monoLabel())
        Text(review.summary, color = Muted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(enabled = enabled, onClick = { model.resolveEditReview(review, "reject_all") }) { Text("REJECT ALL") }
            Button(enabled = enabled, onClick = { model.resolveEditReview(review, "keep_all") }, shape = androidx.compose.ui.graphics.RectangleShape) { Text("KEEP ALL") }
        }
    }
}

@Composable
private fun QueueCard(entries: List<NativeQueueEntry>, model: ZedLinkViewModel) {
    val clipboard = LocalClipboardManager.current
    var copiedId by remember(entries) { mutableStateOf<Int?>(null) }
    LaunchedEffect(copiedId) {
        if (copiedId != null) {
            delay(2000)
            copiedId = null
        }
    }
    Column(Modifier.fillMaxWidth().background(Surface).border(1.dp, Line).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("${entries.size} QUEUED MESSAGE${if (entries.size == 1) "" else "S"}", style = monoLabel())
        entries.forEach { entry ->
            var expanded by remember(entry.id, entry.text) { mutableStateOf(false) }
            val isCopied = copiedId == entry.id
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SelectionContainer(Modifier.weight(1f)) {
                    Text(
                        entry.text,
                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                        color = Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable { expanded = !expanded },
                    )
                }
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(entry.text))
                        copiedId = entry.id
                    },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        if (isCopied) Icons.Default.Check else Icons.Default.ContentCopy,
                        if (isCopied) "Copied queued message" else "Copy queued message",
                        tint = if (isCopied) Green else Muted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        TextButton(
            onClick = model::clearQueue,
            enabled = model.state.live && !model.state.snapshotFromCache,
        ) { Text("CLEAR QUEUE") }
    }
}

@Composable
internal fun Message(entry: NativeEntry, thinkingLive: Boolean = false, onScrollToUser: (() -> Unit)? = null) {
    var reasoningExpanded by remember(thinkingLive) { mutableStateOf(thinkingLive) }
    when (entry.kind) {
        EntryKind.TOOL -> ToolCard(entry)
        EntryKind.USER -> Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Spacer(Modifier.width(42.dp))
            Column(Modifier.weight(1f).wrapContentWidth(Alignment.End).widthIn(max = 760.dp)
                .background(Raised, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 11.dp)) {
                Text(entry.label.uppercase(), color = Subtle, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold)
                SelectionContainer { MarkdownLikeText(entry.body) }
            }
        }
        else -> Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(entry.label.uppercase(), color = if (entry.kind == EntryKind.ASSISTANT) Blue else Subtle,
                fontSize = 10.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
            if (entry.reasoning.isNotEmpty()) {
                TextButton(onClick = { reasoningExpanded = !reasoningExpanded }, shape = androidx.compose.ui.graphics.RectangleShape) {
                    Text(if (reasoningExpanded) "HIDE THINKING" else "SHOW THINKING", color = Muted)
                }
                if (reasoningExpanded) entry.reasoning.forEach { thought ->
                    SelectionContainer { MarkdownLikeText(thought, Modifier.padding(vertical = 6.dp)) }
                }
            }
            SelectionContainer { MarkdownLikeText(entry.body) }
            if (entry.kind == EntryKind.ASSISTANT && entry.body.isNotEmpty()) {
                val clipboard = LocalClipboardManager.current
                var copied by remember { mutableStateOf(false) }
                LaunchedEffect(copied) { if (copied) { delay(2000); copied = false } }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(entry.body)); copied = true }) {
                        Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (copied) "Copied" else "Copy reply")
                    }
                    if (onScrollToUser != null) {
                        TextButton(onClick = onScrollToUser) {
                            Icon(Icons.Default.ArrowUpward, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("User message")
                        }
                    }
                }
            }
        }
    }
    Rule(14.dp)
}

@Composable
private fun ToolCard(entry: NativeEntry) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    var copiedCommand by remember(entry.toolCommand) { mutableStateOf(false) }
    LaunchedEffect(copiedCommand) { if (copiedCommand) { delay(1800); copiedCommand = false } }
    val (icon, tint) = when (entry.toolStatus) {
        "Completed" -> Icons.Default.CheckCircle to Green
        "In Progress", "InProgress" -> Icons.Default.PlayArrow to Blue
        "Pending" -> Icons.Default.Schedule to Muted
        "Waiting for confirmation" -> Icons.Default.PanTool to Warning
        "Paused" -> Icons.Default.Pause to Warning
        "Failed" -> Icons.Default.ErrorOutline to MaterialTheme.colorScheme.error
        "Rejected", "Canceled" -> Icons.Default.Block to Muted
        else -> Icons.Default.Build to Muted
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Hide details" else "Show details") { expanded = !expanded }
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(18.dp), tint = tint)
            Column(Modifier.weight(1f)) {
                Text(
                    entry.toolName ?: "Native tool",
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(entry.toolStatus ?: "Status unavailable", color = tint, fontSize = 12.sp)
            }
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = Muted)
        }
        if (expanded) {
            val command = entry.toolCommand
            val details = entry.toolDetails
            val showCommandBox = command != null && (command.contains('\n') || command.length > 80 || details == null)
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showCommandBox && command != null) {
                    Column(Modifier.fillMaxWidth().background(Surface).border(1.dp, Line).padding(10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Command", color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                            TextButton(
                                onClick = { clipboard.setText(AnnotatedString(command)); copiedCommand = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text(if (copiedCommand) "Copied" else "Copy", fontSize = 11.sp) }
                        }
                        SelectionContainer {
                            Text(command, color = Ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = true)
                        }
                    }
                }
                if (details != null) {
                    SelectionContainer { MarkdownLikeText(details) }
                } else if (!showCommandBox) {
                    SelectionContainer { MarkdownLikeText(entry.body) }
                }
            }
        }
    }
}

@Composable
private fun MarkdownLikeText(text: String, modifier: Modifier = Modifier) {
    NativeMarkdown(text, modifier, Ink, Muted, Line, Surface)
}

@Composable
private fun ApprovalCard(approval: NativeApproval, model: ZedLinkViewModel) {
    val clipboard = LocalClipboardManager.current
    var displayExpanded by remember(approval.id, approval.display) { mutableStateOf(false) }
    var inputExpanded by remember(approval.id, approval.rawInput) { mutableStateOf(false) }
    var copiedInput by remember(approval.id, approval.rawInput) { mutableStateOf(false) }
    LaunchedEffect(copiedInput) { if (copiedInput) { delay(1800); copiedInput = false } }
    val displayIsLong = remember(approval.display) {
        approval.display.count { it == '\n' } >= 3 || approval.display.length > 220
    }
    val rawInputPreview = remember(approval.rawInput) {
        approval.rawInput?.let {
            CollapsibleTextPolicy.preview(
                text = it,
                maxLinesBeforeCollapse = CollapsibleTextPolicy.APPROVAL_INPUT_COLLAPSE_MIN_LINES,
                previewLines = CollapsibleTextPolicy.APPROVAL_INPUT_PREVIEW_LINES,
                maxCharsBeforeCollapse = CollapsibleTextPolicy.APPROVAL_INPUT_COLLAPSE_MIN_CHARS,
                previewChars = CollapsibleTextPolicy.APPROVAL_INPUT_PREVIEW_CHARS,
            )
        }
    }
    Column(Modifier.fillMaxWidth().background(Surface).border(1.dp, Warning).padding(14.dp)) {
        Text(if (approval.authorizationKind == "action_choice") "CHOOSE AN ACTION" else "PERMISSION REQUESTED",
            color = Warning, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        Text(approval.toolName, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 7.dp))
        Text(
            approval.display,
            color = Muted,
            maxLines = if (displayIsLong && !displayExpanded) 3 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
            modifier = if (displayIsLong) Modifier.fillMaxWidth().clickable { displayExpanded = !displayExpanded } else Modifier.fillMaxWidth(),
        )
        if (displayIsLong) {
            TextButton(
                onClick = { displayExpanded = !displayExpanded },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
            ) { Text(if (displayExpanded) "Hide summary" else "Show full summary", fontSize = 11.sp) }
        }
        approval.rawInput?.let { raw ->
            val preview = rawInputPreview
            val inputSizeHint = if (preview != null && preview.totalLines == 1) "${raw.length} chars" else "${preview?.totalLines ?: 0} lines"
            Column(Modifier.fillMaxWidth().padding(top = 8.dp).background(Black).border(1.dp, Line).padding(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val label = if (preview?.truncated == true) "Arguments · $inputSizeHint" else "Arguments"
                    Text(label, color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = { clipboard.setText(AnnotatedString(raw)); copiedInput = true },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) { Text(if (copiedInput) "Copied" else "Copy", fontSize = 11.sp) }
                }
                val shown = if (preview?.truncated == true && !inputExpanded) preview.text else raw
                SelectionContainer {
                    Text(
                        shown,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = if (preview?.truncated == true && !inputExpanded) {
                            Modifier.fillMaxWidth().clickable { inputExpanded = true }
                        } else Modifier.fillMaxWidth(),
                    )
                }
                if (preview?.truncated == true) {
                    TextButton(
                        onClick = { inputExpanded = !inputExpanded },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                    ) { Text(if (inputExpanded) "Show less" else "Show full command ($inputSizeHint)", fontSize = 11.sp) }
                }
            }
        }
        if (approval.decisions.isEmpty()) {
            Text("Update patched Zed to resolve this request remotely.", color = Warning, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
        } else approval.decisions.forEach { decision ->
            Button(
                onClick = { model.respondApproval(approval, decision) },
                enabled = model.state.live && "approval.respond" in model.state.capabilities &&
                    (!approval.detailsTruncated || (decision.isRejecting && approval.authorizationKind != "action_choice")),
                shape = androidx.compose.ui.graphics.RectangleShape,
                modifier = Modifier.fillMaxWidth().padding(top = 7.dp),
            ) { Text(decision.displayLabel) }
        }
    }
}

@Composable
private fun CommandList(
    commands: List<NativeCommand>,
    slashOnly: Boolean = false,
    slashFilter: String = "",
    delegate: () -> Unit,
    clipboard: () -> Unit,
    attachImage: () -> Unit,
    pasteImage: () -> Unit,
    recover: () -> Unit,
    choose: (NativeCommand) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val activeFilter = if (slashOnly) slashFilter else search
    val filteredCommands = remember(commands, activeFilter) {
        if (activeFilter.isBlank()) commands
        else commands
            .filter { it.name.contains(activeFilter, true) || it.description.contains(activeFilter, true) }
            .sortedBy { if (it.name.startsWith(activeFilter, true)) 0 else 1 }
    }
    if (slashOnly && filteredCommands.isEmpty() && (commands.isNotEmpty() || activeFilter.isNotBlank())) return
    Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).border(1.dp, Line).background(Raised).verticalScroll(rememberScrollState())) {
        if (!slashOnly) {
            OutlinedTextField(search, { search = it }, label = { Text("Search commands and skills") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            if (search.isBlank()) {
                Row(Modifier.fillMaxWidth().clickable(onClick = delegate).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.AccountTree, null, tint = Blue, modifier = Modifier.size(19.dp))
                    Column(Modifier.padding(start = 11.dp)) {
                        Text("Delegate a parallel task", fontWeight = FontWeight.SemiBold)
                        Text("Ask native Zed to use spawn_agent", color = Muted, fontSize = 12.sp)
                    }
                }
                Rule()
                TextButton(onClick = attachImage) { Icon(Icons.Default.AddPhotoAlternate, null); Text("Attach and annotate image") }
                TextButton(onClick = pasteImage) { Icon(Icons.Default.ContentPaste, null); Text("Paste image from phone") }
                TextButton(onClick = clipboard) { Text("Remote clipboard") }
                TextButton(onClick = recover) { Text("Recover session") }
            }
        }
        if (commands.isEmpty()) Text(
            if (LocalMermaidLive.current) "No commands are advertised by this native thread." else "Offline · Reconnect to load commands.",
            color = Muted,
            modifier = Modifier.padding(14.dp),
        )
        filteredCommands.forEach { command ->
            Column(Modifier.fillMaxWidth().clickable { choose(command) }.padding(12.dp)) {
                Text("/${command.name}", fontFamily = FontFamily.Monospace, modifier = Modifier.fillMaxWidth())
                Column(Modifier.fillMaxWidth()) {
                    Text(command.description, color = Muted, fontSize = 12.sp)
                    command.inputHint?.let { Text(it, color = Blue, fontSize = 11.sp) }
                    command.warning?.let { Text(it, color = Warning, fontSize = 11.sp) }
                    Text(command.category, color = Muted, fontSize = 10.sp)
                }
            }
            Rule()
        }
    }
}

@Composable
private fun ContextUsageRing(
    usage: ContextUsage,
    modifier: Modifier = Modifier,
) {
    val errorColor = MaterialTheme.colorScheme.error
    val progressColor = when {
        usage.isExceeded -> errorColor
        usage.isWarning -> Warning
        else -> Ink.copy(alpha = 0.78f)
    }
    val trackColor = Muted.copy(alpha = 0.28f)
    val sweep = 360f * usage.ratio.coerceIn(0f, 1f)
    Canvas(modifier.size(16.dp)) {
        val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            style = stroke,
        )
        if (sweep > 0f) {
            drawArc(
                color = progressColor,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                style = stroke,
            )
        }
    }
}

@Composable
private fun ContextUsageBadge(
    usage: ContextUsage,
    onClick: () -> Unit,
) {
    val errorColor = MaterialTheme.colorScheme.error
    val labelColor = when {
        usage.isExceeded -> errorColor
        usage.isWarning -> Warning
        else -> Muted
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClickLabel = "Context usage", onClick = onClick)
            .semantics {
                contentDescription = "Context usage ${usage.percent} percent, ${formatTokenCount(usage.usedTokens)} of ${formatTokenCount(usage.maxTokens)} tokens"
            }
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        ContextUsageRing(usage)
        Text("${usage.percent}%", color = labelColor, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun ContextUsageDialog(
    usage: ContextUsage,
    state: AppState,
    model: ZedLinkViewModel,
    onDismiss: () -> Unit,
) {
    val exactFormatter = remember { java.text.NumberFormat.getIntegerInstance() }
    val errorColor = MaterialTheme.colorScheme.error
    val barColor = when {
        usage.isExceeded -> errorColor
        usage.isWarning -> Warning
        else -> Blue
    }
    val hasCompactCommand = state.commands.any { it.name == "compact" }
    val snap = state.snapshot
    val canCompact = state.live && !state.snapshotFromCache &&
        snap != null && !snap.isBusy && !snap.waitingForUser(state.elicitations) &&
        !state.pendingReview && !state.sending && hasCompactCommand
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ContextUsageRing(usage, Modifier.size(18.dp))
                Text("Context usage")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "${usage.percent}%  •  ${formatTokenCount(usage.usedTokens)} / ${formatTokenCount(usage.maxTokens)}",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                LinearProgressIndicator(
                    progress = { usage.ratio.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = barColor,
                    trackColor = Line,
                )
                Text(
                    "${exactFormatter.format(usage.usedTokens)} / ${exactFormatter.format(usage.maxTokens)} tokens",
                    color = Muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (usage.inputTokens != null && usage.outputTokens != null && (usage.inputTokens > 0L || usage.outputTokens > 0L)) {
                    Text(
                        "Input: ${formatTokenCount(usage.inputTokens)}  ·  Output: ${formatTokenCount(usage.outputTokens)}",
                        color = Muted,
                        fontSize = 12.sp,
                    )
                }
                if (usage.isExceeded) {
                    Text("Context window limit reached. Compact the thread to continue smoothly.", color = errorColor, fontSize = 12.sp)
                } else if (usage.isWarning) {
                    Text("Approaching context window limit. Consider running /compact.", color = Warning, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (hasCompactCommand) {
                    TextButton(
                        enabled = canCompact,
                        onClick = {
                            if (model.draftText.isNotBlank() || state.attachments.isNotEmpty() || state.contextPaths.isNotEmpty()) {
                                model.reportIssue("Send or clear your draft and attachments before compacting this thread.")
                                onDismiss()
                            } else {
                                onDismiss()
                                model.sendCompact()
                            }
                        },
                    ) { Text("Compact") }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
        containerColor = Surface,
    )
}

@Composable
private fun Composer(
    state: AppState,
    model: ZedLinkViewModel,
    commands: () -> Unit,
    attachImage: () -> Unit,
    onReceiveImageUri: (android.net.Uri) -> Unit,
    imageLoading: Boolean,
    chosenSlashDraft: String = "",
    commandsOpenedBySlash: Boolean = false,
    onSlashTriggered: () -> Unit = {},
    onSlashDismissed: () -> Unit = {},
    onClearChosenSlash: () -> Unit = {},
    onSubmitted: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    contextUsage: ContextUsage? = null,
    onOpenContextUsage: () -> Unit = {},
) {
    val draft = model.draftText
    LaunchedEffect(draft, chosenSlashDraft) {
        when {
            draft.isEmpty() -> {
                if (chosenSlashDraft.isNotEmpty()) onClearChosenSlash()
                if (commandsOpenedBySlash) onSlashDismissed()
            }
            draft.startsWith("/") && draft != chosenSlashDraft && draft.none { it.isWhitespace() } -> {
                onSlashTriggered()
            }
            commandsOpenedBySlash -> {
                onSlashDismissed()
            }
        }
    }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = {
        if (state.live && (model.draftText.isNotBlank() || state.attachments.isNotEmpty() || state.contextPaths.isNotEmpty()) && !state.sending) {
            onSubmitted()
            focusManager.clearFocus(force = true)
            keyboard?.hide()
            model.send()
        }
    }
    val canCancel = state.live && state.snapshot?.currentTurnId != null && "thread.cancel" in state.capabilities
    val sendEnabled = !state.pendingReview && state.live && (draft.isNotBlank() || state.attachments.isNotEmpty() || state.contextPaths.isNotEmpty()) && !state.sending
    var confirmStop by remember(state.selectedThreadId, canCancel) { mutableStateOf(false) }
    LaunchedEffect(confirmStop) {
        if (confirmStop) {
            delay(4000)
            confirmStop = false
        }
    }
    val shape = RoundedCornerShape(22.dp)
    Column(Modifier.fillMaxWidth()) {
    val metaSettings = if (state.live) state.threadSettings else null
    if (metaSettings != null || contextUsage != null) {
        val metaText = metaSettings?.let { settings ->
            val agent = state.threads.firstOrNull { it.id == state.selectedThreadId }?.agentName ?: "Zed Agent"
            val modelName = settings.acpActiveModelLabel
                ?: settings.models.firstOrNull { it.modelId == settings.modelId && it.providerId == settings.providerId }?.name
                ?: settings.modelId
            val nativeEffortName = settings.thinkingEffort?.let { id ->
                settings.thinkingEfforts.firstOrNull { it.id == id }?.name ?: id
            }
            val effortLabel = settings.acpEffortLabel ?: when {
                settings.thinkingSupported && settings.thinkingEnabled == true && nativeEffortName != null -> "Thinking · $nativeEffortName"
                settings.thinkingSupported && settings.thinkingEnabled == true -> "Thinking"
                else -> null
            }
            val modelWithEffort = listOfNotNull(modelName, effortLabel).joinToString(" ").ifBlank { null }
            val routeLabel = if (state.isDirectLan) " · Direct LAN" else ""
            agent + (modelWithEffort?.let { " · $it" } ?: "") + routeLabel
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 22.dp, end = 16.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (metaText != null) {
                Text(
                    metaText,
                    color = Muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable(onClick = onOpenSettings).padding(vertical = 4.dp),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (contextUsage != null) {
                ContextUsageBadge(usage = contextUsage, onClick = onOpenContextUsage)
            }
        }
    }
    if (confirmStop && canCancel) {
        Text("Tap Stop again within 4s to cancel this turn", color = Warning, fontSize = 11.sp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 2.dp))
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        val narrow = maxWidth < 420.dp
        val imagesAllowed = !imageLoading && "thread.attachments" in state.capabilities && state.supportsImages != false
        val actions: @Composable () -> Unit = {
            IconButton(onClick = commands) { Icon(Icons.Default.Add, "Commands and context", tint = Ink) }
            IconButton(onClick = attachImage, enabled = imagesAllowed) {
                if (imageLoading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Default.AddPhotoAlternate, "Attach or annotate image", tint = Ink)
            }
        }
        val finish: @Composable () -> Unit = {
            VoiceDraftButton(draft, "${state.targetId}.${state.instanceId}.${state.epoch}.${state.selectedThreadId}", model::replaceDraft)
            if (canCancel && sendEnabled) {
                IconButton(
                    onClick = { confirmStop = false; submit() },
                    modifier = Modifier.padding(end = 6.dp).size(44.dp).background(Blue, CircleShape),
                ) {
                    Icon(Icons.Default.ArrowUpward, "Queue message", tint = Black)
                }
            }
            IconButton(
                onClick = {
                    if (canCancel) {
                        if (confirmStop) {
                            confirmStop = false
                            model.cancel()
                        } else {
                            confirmStop = true
                        }
                    } else {
                        submit()
                    }
                },
                enabled = if (canCancel) !state.sending else sendEnabled,
                modifier = Modifier.size(44.dp).background(
                    when {
                        canCancel && confirmStop -> Warning
                        canCancel || sendEnabled -> Ink
                        else -> Line
                    },
                    CircleShape,
                ),
            ) {
                Icon(
                    if (canCancel) Icons.Default.Stop else Icons.Default.ArrowUpward,
                    if (canCancel) (if (confirmStop) "Confirm stop turn" else "Stop current turn") else "Send",
                    tint = if (canCancel || sendEnabled) Black else Subtle,
                )
            }
        }
        if (narrow) Column(Modifier.fillMaxWidth().clip(shape).background(Surface).border(1.dp, Line, shape).padding(5.dp)) {
            ComposerDraftField(state, model, Modifier.fillMaxWidth().heightIn(min = 44.dp, max = 140.dp).padding(horizontal = 12.dp, vertical = 8.dp), onReceiveImageUri)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                actions()
                Spacer(Modifier.weight(1f))
                finish()
            }
        } else Row(Modifier.fillMaxWidth().clip(shape).background(Surface).border(1.dp, Line, shape).padding(5.dp),
            verticalAlignment = Alignment.Bottom) {
            actions()
            ComposerDraftField(state, model, Modifier.weight(1f).heightIn(min = 44.dp, max = 140.dp).padding(11.dp), onReceiveImageUri)
            finish()
        }
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerDraftField(
    state: AppState,
    model: ZedLinkViewModel,
    modifier: Modifier,
    onReceiveImageUri: (android.net.Uri) -> Unit,
) {
    val threadKey = "${state.profile?.gatewayId}.${state.targetId}.${state.selectedThreadId}"
    val modelDraft = model.draftText
    val textFieldState = remember(threadKey) {
        TextFieldState(initialText = modelDraft)
    }
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }.collect { current ->
            if (current != model.draftText) model.setDraft(current)
        }
    }
    // Sync from ViewModel only on external changes (remote draft sync, clear after send, voice/command insert).
    val externalRevision = model.externalDraftRevision
    LaunchedEffect(threadKey, externalRevision) {
        val target = model.draftText
        if (textFieldState.text.toString() != target) {
            textFieldState.setTextAndPlaceCursorAtEnd(target)
        }
    }
    val latestOnReceiveImageUri by rememberUpdatedState(onReceiveImageUri)
    val receiveContentListener = remember {
        ReceiveContentListener { transferableContent ->
            if (!transferableContent.hasMediaType(MediaType.Image)) {
                transferableContent
            } else {
                transferableContent.consume { item ->
                    val uri = item.uri
                    if (uri != null) {
                        latestOnReceiveImageUri(uri)
                        true
                    } else {
                        false
                    }
                }
            }
        }
    }
    val placeholderAgent = state.threads.firstOrNull { it.id == state.selectedThreadId }?.agentName ?: "Zed Agent"
    BasicTextField(
        state = textFieldState,
        modifier = modifier.contentReceiver(receiveContentListener).testTag("prompt-field"),
        textStyle = TextStyle(color = Ink, fontSize = 16.sp),
        cursorBrush = SolidColor(Ink),
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 6),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Sentences,
            autoCorrectEnabled = true,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Default,
        ),
        decorator = { inner -> Box { if (textFieldState.text.isEmpty()) Text("Message $placeholderAgent…", color = Subtle); inner() } },
    )
}

@Composable internal fun Header(title: String, subtitle: String, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 28.sp, fontWeight = FontWeight.SemiBold); if (subtitle.isNotBlank()) Text(subtitle, color = Muted, fontSize = 12.sp) }
        action()
    }
}
@Composable private fun SectionHeading(label: String, value: String) { Row(Modifier.fillMaxWidth().padding(16.dp, 14.dp, 16.dp, 7.dp)) { Text(label, style = monoLabel()); Spacer(Modifier.weight(1f)); Text(value, color = Subtle, style = monoLabel()) } }
@Composable internal fun Notice(
    text: String,
    modifier: Modifier = Modifier,
    floating: Boolean = false,
    dismissible: Boolean = true,
) {
    var expanded by remember(text) { mutableStateOf(false) }
    var dismissed by remember(text) { mutableStateOf(false) }
    var copied by remember(text) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(copied) {
        if (copied) {
            delay(2000)
            copied = false
        }
    }
    if (!dismissed) {
        val content: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text,
                    color = Warning,
                    fontSize = 12.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).heightIn(max = 120.dp)
                        .verticalScroll(rememberScrollState()).clickable { expanded = !expanded }
                        .padding(start = 12.dp, top = if (floating) 10.dp else 12.dp, bottom = if (floating) 10.dp else 12.dp, end = 4.dp),
                )
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(text))
                        copied = true
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                        if (copied) "Copied warning" else "Copy warning",
                        tint = if (copied) Green else Muted,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (dismissible) {
                    IconButton(onClick = { dismissed = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Close, "Dismiss notice", tint = Muted, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        if (floating) {
            val shape = RoundedCornerShape(12.dp)
            Surface(
                modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                shape = shape,
                color = Raised,
                shadowElevation = 6.dp,
                border = androidx.compose.foundation.BorderStroke(1.dp, Warning.copy(alpha = 0.6f)),
            ) {
                content()
            }
        } else {
            Box(modifier.fillMaxWidth().background(Surface)) {
                content()
            }
        }
    }
}
@Composable private fun Rule(start: androidx.compose.ui.unit.Dp = 0.dp) { HorizontalDivider(Modifier.padding(start = start), color = Line, thickness = 1.dp) }
@Composable private fun monoLabel() = TextStyle(color = Subtle, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 10.sp, letterSpacing = 1.sp)


@Composable
private fun TerminalScreen(state: AppState, model: ZedLinkViewModel) {
    var input by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    var clipboard by remember { mutableStateOf(false) }
    var browsingFiles by remember { mutableStateOf(false) }
    var inputFocused by remember { mutableStateOf(false) }
    val keyboardVisible = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
    if (browsingFiles) ProjectFileBrowser(state, model) { browsingFiles = false }
    val preferences = LocalContext.current.getSharedPreferences("zedlink-terminal", 0)
    var wrapOutput by remember { mutableStateOf(preferences.getBoolean("wrap", true)) }
    var terminalFontSize by remember { mutableStateOf(preferences.getInt("font-size", 14).coerceIn(12, 20)) }
    if (clipboard) RemoteClipboardDialog(state, model, { input = it }, { clipboard = false })
    val scrollScope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val terminalScroll = rememberScrollState()
    val horizontalScroll = rememberScrollState()
    val latestState by rememberUpdatedState(state)
    val canType = state.live && state.terminalSnapshot != null && "terminal.input" in state.capabilities
    val inputFocus = remember { FocusRequester() }
    fun showTerminalKeyboard() {
        if (canType) {
            inputFocus.requestFocus()
            keyboard?.show()
        }
    }
    var followOutput by remember(state.terminalSnapshot?.terminal?.id) { mutableStateOf(true) }
    val draftKey = terminalDraftKey(state)
    var loadedDraftKey by remember { mutableStateOf("") }
    var terminalSending by remember(draftKey) { mutableStateOf(false) }
    fun updateTerminalDraft(value: String) {
        input = value
        if (loadedDraftKey == draftKey && state.terminalSnapshot != null) preferences.edit().putString(draftKey, value).apply()
    }
    LaunchedEffect(draftKey) { input = preferences.getString(draftKey, "").orEmpty(); loadedDraftKey = draftKey }
    LaunchedEffect(input, loadedDraftKey) { if (loadedDraftKey == draftKey && state.terminalSnapshot != null) preferences.edit().putString(draftKey, input).apply() }
    LaunchedEffect(state.terminalAcceptedDraft, loadedDraftKey) {
        if (state.terminalAcceptedDraft != null && input == state.terminalAcceptedDraft && loadedDraftKey == draftKey) input = ""
    }
    LaunchedEffect(terminalScroll) {
        snapshotFlow { terminalScroll.isScrollInProgress to (terminalScroll.value >= terminalScroll.maxValue - 40) }
            .collect { (scrolling, nearBottom) -> if (scrolling) followOutput = nearBottom }
    }
    LaunchedEffect(state.terminalSnapshot?.content, input, inputFocused, followOutput) {
        if (followOutput) {
            withFrameNanos { }
            terminalScroll.scrollTo(terminalScroll.maxValue)
        }
    }
    LaunchedEffect(state.terminals, state.live) {
        if (state.live && state.terminalSnapshot == null) state.terminals.firstOrNull()?.let { model.loadTerminal(it) }
    }
    val lifecycle = LocalLifecycleOwner.current
    val activeTerminalId = state.terminalSnapshot?.terminal?.id
    LaunchedEffect(lifecycle, activeTerminalId, state.live, browsingFiles, clipboard) {
        if (!state.live || activeTerminalId == null || browsingFiles || clipboard) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var lastContent: String? = null
            var idleStreak = 0
            while (true) {
                if (latestState.live) {
                    latestState.terminalSnapshot?.terminal?.let { model.loadTerminal(it, refresh = true).join() }
                    val content = latestState.terminalSnapshot?.content
                    if (content != lastContent || latestState.terminalInputPending) {
                        lastContent = content
                        idleStreak = 0
                    } else {
                        idleStreak++
                    }
                }
                delay(
                    when {
                        !latestState.live -> 4_000L
                        idleStreak <= 1 -> 1_000L
                        idleStreak <= 4 -> 2_500L
                        else -> 4_000L
                    },
                )
            }
        }
    }
    fun sendTerminal(bytes: String) {
        if (!canType || loadedDraftKey != draftKey || terminalSending || state.terminalInputPending || state.terminalInputUncertain) return
        val draft = input
        val scopeKey = draftKey
        terminalSending = true
        scrollScope.launch {
            try {
                if (model.sendTerminalInput(draft + bytes, appendReturn = false, draft = draft).await() &&
                    loadedDraftKey == scopeKey && input == draft) input = ""
            } finally { terminalSending = false }
        }
    }
    val content: @Composable () -> Unit = {
        Surface(color = Black, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        TextButton(onClick = { menu = true }, enabled = state.live && !state.creatingTerminal && state.terminals.isNotEmpty()) { Text(state.terminalSnapshot?.terminal?.title ?: "Choose terminal", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            state.terminals.forEachIndexed { index, terminal ->
                                DropdownMenuItem(text = { Text("${index + 1}. ${terminal.title}", maxLines = 2) },
                                    leadingIcon = { Icon(if (state.terminalSnapshot?.terminal?.id == terminal.id) Icons.Default.Check else Icons.Default.Terminal, null) },
                                    onClick = { menu = false; keyboard?.hide(); focus.clearFocus(); model.loadTerminal(terminal) })
                            }
                        }
                    }
                    IconButton(onClick = { keyboard?.hide(); focus.clearFocus(); model.createTerminal() },
                        enabled = state.live && !state.creatingTerminal && "terminal.create" in state.capabilities) {
                        if (state.creatingTerminal) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Default.Add, "New terminal")
                    }
                    Text(if (!state.live) "Offline" else if ("terminal.input" in state.capabilities) "Interactive" else "Read only",
                        color = if (canType) Green else Muted, fontSize = 10.sp)
                    IconButton(onClick = { keyboard?.hide(); focus.clearFocus(); browsingFiles = true },
                        enabled = "project.directory" in state.capabilities || "project.files" in state.capabilities) {
                        Icon(Icons.Default.FolderOpen, "Browse project files")
                    }
                    IconButton(onClick = {
                        if (keyboardVisible) { keyboard?.hide(); focus.clearFocus() } else showTerminalKeyboard()
                    }, enabled = canType) {
                        Icon(if (keyboardVisible) Icons.Default.KeyboardHide else Icons.Default.Keyboard,
                            if (keyboardVisible) "Hide keyboard" else "Type in terminal")
                    }
                    if (state.terminalSnapshot?.terminal?.taskState == "running" && "task.stop" in state.capabilities) {
                        IconButton(onClick = model::stopTerminalTask, enabled = state.live) { Icon(Icons.Default.Stop, "Stop task", tint = MaterialTheme.colorScheme.error) }
                    }
                    Box {
                        IconButton(onClick = { tools = true }) { Icon(Icons.Default.MoreVert, "Terminal tools") }
                        DropdownMenu(expanded = tools, onDismissRequest = { tools = false }) {
                            DropdownMenuItem(text = { Text("Refresh terminals") }, onClick = { model.loadProjectContext(); tools = false }, enabled = state.live)
                            DropdownMenuItem(text = { Text("List files one per line") }, enabled = canType && input.isBlank() && loadedDraftKey == draftKey && !state.terminalInputPending && !state.terminalInputUncertain,
                                onClick = { updateTerminalDraft("ls -1F"); tools = false; showTerminalKeyboard() })
                            DropdownMenuItem(text = { Text(if (wrapOutput) "Keep original columns (scroll sideways)" else "Wrap long lines") }, onClick = { wrapOutput = !wrapOutput; preferences.edit().putBoolean("wrap", wrapOutput).apply(); tools = false })
                            DropdownMenuItem(text = { Text("Larger text") }, enabled = terminalFontSize < 20, onClick = {
                                terminalFontSize += 2; preferences.edit().putInt("font-size", terminalFontSize).apply()
                            })
                            DropdownMenuItem(text = { Text("Smaller text") }, enabled = terminalFontSize > 12, onClick = {
                                terminalFontSize -= 2; preferences.edit().putInt("font-size", terminalFontSize).apply()
                            })
                            DropdownMenuItem(text = { Text("Remote clipboard") }, onClick = { clipboard = true; tools = false })
                            DropdownMenuItem(text = { Text("Recover session") }, onClick = { model.refresh(); tools = false })
                            if (state.terminalInputUncertain) DropdownMenuItem(text = { Text("I checked previous input in Zed") },
                                onClick = { model.acknowledgeTerminalDelivery(); tools = false })
                        }
                    }
                    if (!followOutput) IconButton(onClick = { followOutput = true; scrollScope.launch { terminalScroll.scrollTo(terminalScroll.maxValue) } }) { Icon(Icons.Default.ArrowDownward, "Latest output") }
                }
                Rule()
                if (state.terminalDelivery.isNotBlank() && (state.terminalInputPending || state.terminalInputUncertain)) {
                    Text(state.terminalDelivery, color = Warning, fontSize = 12.sp, modifier = Modifier.padding(10.dp))
                }
                if (state.issue.isNotBlank() && !state.terminalInputPending && !state.terminalInputUncertain) Notice(state.issue)
                if ("terminal.input" in state.capabilities) {
                    if (keyboardVisible || inputFocused) Row(Modifier.fillMaxWidth().background(Surface), verticalAlignment = Alignment.CenterVertically) {
                        VoiceDraftButton(input, draftKey) { updateTerminalDraft(it) }
                        TerminalKeyStrip(canType && !terminalSending && !state.terminalInputPending && !state.terminalInputUncertain,
                            Modifier.weight(1f)) { bytes -> sendTerminal(bytes) }
                    }
                } else if (state.live) { Text("Enable Send Terminal Input in desktop ZedLink settings.", color = Muted, modifier = Modifier.padding(12.dp)) }
                Rule()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (state.terminals.isEmpty() && state.terminalSnapshot == null) Column(
                        Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No terminals open", fontWeight = FontWeight.SemiBold)
                        if ("terminal.create" in state.capabilities) TextButton(onClick = { model.createTerminal() }, enabled = state.live && !state.creatingTerminal) {
                            Text(if (state.creatingTerminal) "Starting terminal…" else "New terminal")
                        } else Text(
                            "Open a terminal in desktop Zed. Remote creation requires an updated bridge and terminal viewing/input permissions.",
                            color = Muted,
                            textAlign = TextAlign.Center,
                        )
                    } else BoxWithConstraints(Modifier.fillMaxSize()) {
                        val columns = (((maxWidth.value - 20f) / (terminalFontSize * 0.62f)).toInt()).coerceIn(24, 120)
                        val rows = (((maxHeight.value - 20f) / (terminalFontSize + 4f)).toInt()).coerceIn(8, 80)
                        LaunchedEffect(state.terminalSnapshot?.terminal?.id, columns, rows, state.live) {
                            if (state.live && state.terminalSnapshot != null) model.resizeTerminal(columns, rows)
                        }
                        TerminalOutput(if (state.terminalSnapshot != null) terminalText(state.terminalSnapshot, input,
                            inputFocused && canType && !state.terminalInputPending && !state.terminalInputUncertain) else AnnotatedString(
                        if ("terminal.list" !in state.capabilities) "Enable View Project Terminals in desktop ZedLink settings."
                        else if (!state.live) "Reconnect to view live terminal output."
                        else if (state.terminals.isEmpty()) "Open a terminal in this Zed workspace."
                        else "Loading terminal…"), terminalScroll, horizontalScroll, wrapOutput, canType, fontSize = terminalFontSize) { showTerminalKeyboard() }
                        if ("terminal.input" in state.capabilities) BasicTextField(value = input,
                            onValueChange = ::updateTerminalDraft, enabled = canType,
                            modifier = Modifier.align(Alignment.BottomStart).size(1.dp).focusRequester(inputFocus)
                                .onFocusChanged { inputFocused = it.isFocused }
                                .onPreviewKeyEvent { event ->
                                    if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                                        sendTerminal("\r"); true
                                    } else false
                                }
                                .semantics { contentDescription = "Type directly in terminal" },
                            singleLine = true,
                            textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                            cursorBrush = SolidColor(Color.Transparent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
                            keyboardActions = KeyboardActions(onSend = { sendTerminal("\r") }))
                    }
                }
            }
        }
    }
    content()
}

@Composable internal fun TerminalOutput(text: AnnotatedString, vertical: ScrollState, horizontal: ScrollState,
    wrap: Boolean, canType: Boolean, fontSize: Int = 14, onType: () -> Unit) {
    SelectionContainer(Modifier.fillMaxSize()) {
        Text(text, color = Ink, fontFamily = FontFamily.Monospace, fontSize = fontSize.sp, lineHeight = (fontSize + 4).sp, softWrap = wrap,
            modifier = Modifier.fillMaxSize().testTag("terminal-output").verticalScroll(vertical)
                .then(if (wrap) Modifier else Modifier.horizontalScroll(horizontal))
                .clickable(enabled = canType, onClickLabel = "Type in terminal", onClick = onType).padding(10.dp))
    }
}

@Composable internal fun TerminalKeyStrip(enabled: Boolean, modifier: Modifier = Modifier, onKey: (String) -> Unit) {
    Row(modifier.fillMaxWidth().background(Surface).horizontalScroll(rememberScrollState()).padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        listOf("Enter" to "\r", "Esc" to "\u001b", "Tab" to "\t", "Ctrl C" to "\u0003", "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C").forEach { (label, bytes) ->
            TextButton(onClick = { onKey(bytes) }, enabled = enabled, shape = RectangleShape,
                modifier = Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)) {
                Text(label, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
    }
}


private val terminalHexColorRegex = Regex("#[0-9a-fA-F]{6}")
private fun terminalColor(hex: String): Color? = if (terminalHexColorRegex.matches(hex)) Color(0xff000000L or hex.drop(1).toLong(16)) else null
@Composable private fun terminalText(snapshot: NativeTerminalSnapshot?, localDraft: String = "", showCursor: Boolean = false): AnnotatedString {
    val defaultInk = Ink
    val cursorColor = Green
    val base = remember(snapshot, defaultInk) {
        buildAnnotatedString {
            if (snapshot == null) return@buildAnnotatedString
            val runs = snapshot.styledRuns.ifEmpty { listOf(NativeTerminalRun(snapshot.content, "", "", false, false, false, false)) }
            runs.forEach { run ->
                val start = length
                append(run.text)
                val foreground = terminalColor(run.foreground) ?: defaultInk
                addStyle(SpanStyle(color = if (run.dim) foreground.copy(alpha = 0.7f) else foreground,
                    background = terminalColor(run.background) ?: Color.Unspecified,
                    fontWeight = if (run.bold) FontWeight.Bold else FontWeight.Normal,
                    fontStyle = if (run.italic) FontStyle.Italic else FontStyle.Normal,
                    textDecoration = if (run.underline) TextDecoration.Underline else TextDecoration.None), start, length)
                var index = 0
                while (index < run.text.length) {
                    val code = run.text.codePointAt(index)
                    val size = Character.charCount(code)
                    if (code in 0xe5fa..0xe6b7 || code in 0xe700..0xe8ef || code in 0xf000..0xf2e0 || code in 0xf400..0xf533 || code in 0xf0001..0xf1af0) {
                        addStyle(SpanStyle(fontFamily = terminalIconsFontFamily), start + index, start + index + size)
                    }
                    index += size
                }
            }
        }
    }
    if (localDraft.isEmpty() && !showCursor) return base
    return remember(base, localDraft, showCursor, defaultInk, cursorColor) {
        buildAnnotatedString {
            append(base)
            if (localDraft.isNotEmpty()) {
                val start = length
                append(localDraft)
                addStyle(SpanStyle(color = defaultInk), start, length)
            }
            if (showCursor) {
                val start = length
                append("▌")
                addStyle(SpanStyle(color = cursorColor), start, length)
            }
        }
    }
}

@Composable
private fun SubagentReader(childId: String, model: ZedLinkViewModel, dismiss: () -> Unit) {
    val child = model.state.snapshot?.subagents?.firstOrNull { it.id == childId }
    val list = rememberLazyListState()
    var following by remember(childId) { mutableStateOf(true) }
    LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, canScroll) -> if (scrolling) following = !canScroll } }
    LaunchedEffect(child?.entries, following) { if (following && list.layoutInfo.totalItemsCount > 0) list.scrollToItem(list.layoutInfo.totalItemsCount - 1) }
    FullscreenDialog(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = dismiss) { Text("← Back") }
                Text(child?.title ?: "Agent unavailable", modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(child?.status.orEmpty(), color = Muted, style = monoLabel())
            }
            HorizontalDivider(color = Line)
            if (child != null) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
                    if (child.entryStartIndex > 0 && "thread.history" in model.state.capabilities) item("history") {
                        TextButton(enabled = model.state.live && !model.state.snapshotFromCache && !model.loadingChildHistory, onClick = { following = false; model.loadEarlierSubagent(child.id) }) { Text(if (model.loadingChildHistory) "Loading…" else "Load earlier activity") }
                    } else if (child.entriesTruncated) item("truncated") { Text("Earlier activity requires an updated desktop bridge.", color = Muted, modifier = Modifier.padding(16.dp)) }
                    itemsIndexed(child.entries, key = { index, _ -> child.entryStartIndex + index }) { index, markdown ->
                        val childAgentLabel = model.state.threads.firstOrNull { it.id == model.state.selectedThreadId }?.agentName ?: "Zed Agent"
                        val parsed = remember(markdown, childAgentLabel) { NativeEntry.parse(markdown, childAgentLabel) }
                        Message(parsed, child.isActive && index == child.entries.lastIndex)
                    }
                    items(model.state.snapshot?.approvals?.filter { it.subagentId == childId }.orEmpty(), key = { "approval:${it.subagentId}:${it.turnId}:${it.id}" }) { ApprovalCard(it, model) }
                    if (child.entries.isEmpty()) item("waiting") { Text("Waiting for the first activity…", color = Muted, modifier = Modifier.padding(16.dp)) }
                }
                if (!following) TextButton(onClick = { following = true }, modifier = Modifier.fillMaxWidth()) { Text("Latest ↓") }
                HorizontalDivider(color = Line)
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { model.replaceDraft("Use the native spawn_agent tool with session_id \"${child.id}\" to continue this existing child agent. Return its result in this conversation:\n\nTask: "); dismiss() }) { Text("Continue agent") }
                    if (child.currentTurnId != null && "subagent.cancel" in model.state.capabilities) TextButton(enabled = model.state.live && !model.state.snapshotFromCache, onClick = { model.cancelSubagent(child) }) { Text("Stop agent", color = Warning) }
                }
            } else Spacer(Modifier.weight(1f))
        }
    }
}
