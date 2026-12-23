package dev.zedlink.app

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ProjectFileBrowser(state: AppState, model: ZedLinkViewModel, close: () -> Unit) {
    val outerScopeKey = listOf(state.profile?.gatewayId, state.targetId, state.selectedThreadId)
    var directory by rememberSaveable(outerScopeKey) { mutableStateOf("") }
    var query by rememberSaveable(outerScopeKey) { mutableStateOf("") }
    var imagePath by remember(outerScopeKey) { mutableStateOf<String?>(null) }
    var selectedPath by rememberSaveable(outerScopeKey) { mutableStateOf<String?>(null) }
    var finding by remember(selectedPath) { mutableStateOf(false) }
    var findQuery by remember(selectedPath) { mutableStateOf("") }
    var matchIndex by remember(findQuery, selectedPath) { mutableStateOf(0) }
    val preferences = LocalContext.current.getSharedPreferences("zedlink-file-reader", 0)
    var wrap by remember { mutableStateOf(preferences.getBoolean("wrap", true)) }
    val coroutineScope = rememberCoroutineScope()

    fun handleBack() {
        when {
            finding -> { finding = false; findQuery = "" }
            selectedPath != null -> {
                selectedPath = null
                model.clearPreview()
            }
            directory.isNotEmpty() -> {
                directory = directory.substringBeforeLast('/', "")
            }
            else -> close()
        }
    }

    FullscreenDialog(onDismissRequest = ::handleBack) {
        val currentState = model.state
        val scopeKey = projectAccessScope(currentState)
        val focus = LocalFocusManager.current
        val listState = rememberLazyListState()
        val catalogOnly = "project.directory" !in currentState.capabilities && "project.files" in currentState.capabilities
        LaunchedEffect(selectedPath, currentState.live) {
            val path = selectedPath
            if (path != null && currentState.previewTitle != path && !currentState.previewLoading && currentState.previewError.isBlank()) {
                model.previewFile(path)
            }
        }
        LaunchedEffect(
            directory,
            currentState.live,
            currentState.capabilities,
            if (catalogOnly) currentState.projectFiles else emptyList<NativeProjectFile>(),
        ) {
            model.loadDirectory(directory).join()
        }
        LaunchedEffect(directory, query) {
            listState.scrollToItem(0)
        }
        val prefix = if (directory.isEmpty()) "" else "$directory/"
        val entries = remember(query, directory, currentState.projectFolderEntries, currentState.projectFiles) {
            (if (query.isBlank()) currentState.projectFolderEntries.orEmpty() else currentState.projectFiles).filter { entry ->
                if (query.isNotBlank()) entry.id.contains(query, ignoreCase = true)
                else entry.id.startsWith(prefix) && !entry.id.removePrefix(prefix).contains('/')
            }.sortedWith(compareBy<NativeProjectFile> { it.kind != "directory" }.thenBy { it.id.lowercase() })
        }
        val matches = remember(currentState.previewContent, findQuery) {
            fileMatchRanges(currentState.previewContent, findQuery)
        }
        LaunchedEffect(matches) { matchIndex = 0 }

        fun backWithFocusClear() {
            focus.clearFocus()
            handleBack()
        }
        fun refreshFolder() {
            coroutineScope.launch {
                model.loadProjectContext().join()
                model.loadDirectory(directory, forceRefresh = true).join()
            }
        }

        Column(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::backWithFocusClear) { Icon(Icons.Default.ArrowBack, "Back to files or workspace") }
                Text(selectedPath?.substringAfterLast('/') ?: "Project files", modifier = Modifier.weight(1f).padding(12.dp), maxLines = 2)
                if (selectedPath != null) {
                    IconButton(
                        onClick = { finding = !finding; if (!finding) { findQuery = ""; focus.clearFocus() } },
                        enabled = currentState.previewReadable,
                    ) { Icon(Icons.Default.Search, "Find in file") }
                    TextButton(onClick = { wrap = !wrap; preferences.edit().putBoolean("wrap", wrap).apply() }) {
                        Text(if (wrap) "Wrap on" else "Wrap off")
                    }
                } else {
                    IconButton(
                        onClick = { refreshFolder() },
                        enabled = currentState.live && !currentState.projectFolderLoading,
                    ) { Icon(Icons.Default.Refresh, "Refresh files") }
                }
            }
            val path = selectedPath
            if (path != null) {
                val vertical = remember(path) { ScrollState(0) }
                val horizontal = remember(path) { ScrollState(0) }
                var textLayout by remember(path, wrap) { mutableStateOf<TextLayoutResult?>(null) }
                fun findNext(direction: Int) {
                    if (matches.isEmpty()) return
                    matchIndex = (matchIndex + direction + matches.size) % matches.size
                    textLayout?.takeIf { it.layoutInput.text.text == currentState.previewContent }?.let { layout ->
                        val line = layout.getLineForOffset(matches[matchIndex].first.coerceAtMost(currentState.previewContent.length))
                        coroutineScope.launch { vertical.animateScrollTo(layout.getLineTop(line).toInt()) }
                    }
                }
                SelectionContainer {
                    Text(path, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                when {
                    currentState.previewLoading || currentState.previewTitle != path -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Spacer(Modifier.weight(1f))
                    }
                    currentState.previewError.isNotBlank() -> {
                        Text(currentState.previewError, color = Warning, modifier = Modifier.padding(16.dp))
                        TextButton(
                            onClick = { model.previewFile(path, forceRefresh = true) },
                            enabled = currentState.live && "project.file" in currentState.capabilities,
                        ) { Text("Retry file") }
                        Spacer(Modifier.weight(1f))
                    }
                    else -> {
                        if (finding) Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                findQuery,
                                { findQuery = it },
                                label = { Text(if (currentState.previewTruncated) "Find in loaded preview" else "Find in file") },
                                singleLine = true,
                                modifier = Modifier.weight(1f).padding(8.dp),
                            )
                            Text(if (matches.isEmpty()) "0" else "${matchIndex + 1}/${matches.size}${if (matches.size == 2000) "+" else ""}", fontSize = 11.sp)
                            IconButton(onClick = { findNext(-1) }, enabled = matches.isNotEmpty()) { Icon(Icons.Default.KeyboardArrowUp, "Previous match") }
                            IconButton(onClick = { findNext(1) }, enabled = matches.isNotEmpty()) { Icon(Icons.Default.KeyboardArrowDown, "Next match") }
                        }
                        val stringColor = Green; val keywordColor = Blue; val commentColor = Muted
                        val baseHighlighted by produceState(
                            initialValue = AnnotatedString(currentState.previewContent),
                            currentState.previewContent,
                            stringColor,
                            keywordColor,
                            commentColor,
                        ) {
                            value = withContext(Dispatchers.Default) {
                                highlightedSource(currentState.previewContent, stringColor, keywordColor, commentColor)
                            }
                        }
                        val content = remember(baseHighlighted, matches, matchIndex, keywordColor) {
                            if (matches.isEmpty()) baseHighlighted
                            else buildAnnotatedString {
                                append(baseHighlighted)
                                matches.forEachIndexed { index, range ->
                                    addStyle(SpanStyle(background = keywordColor.copy(alpha = if (index == matchIndex) 0.35f else 0.16f)), range.first, range.last + 1)
                                }
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            SelectionContainer(Modifier.fillMaxSize()) {
                                Text(
                                    content,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    softWrap = wrap,
                                    onTextLayout = { textLayout = it },
                                    modifier = Modifier.fillMaxSize()
                                        .verticalScroll(vertical)
                                        .then(if (wrap) Modifier else Modifier.horizontalScroll(horizontal))
                                        .padding(16.dp),
                                )
                            }
                        }
                        Text(
                            if (currentState.previewTruncated) "Partial text preview · 256 KiB limit · Cannot attach"
                            else if (currentState.previewContent.isEmpty()) "Empty text file"
                            else "Read-only project file",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            fontSize = 12.sp,
                        )
                        TextButton(
                            onClick = { model.toggleContextPath(path) },
                            enabled = path in currentState.contextPaths || (
                                currentState.live && "project.file" in currentState.capabilities &&
                                    "thread.attachments" in currentState.capabilities &&
                                    currentState.previewReadable && !currentState.previewTruncated
                                ),
                        ) {
                            Text(
                                if (path in currentState.contextPaths) "Remove from prompt"
                                else if ("thread.attachments" !in currentState.capabilities) "Prompt attachments unavailable"
                                else "Attach to prompt",
                            )
                        }
                    }
                }
            } else {
                if (!currentState.live) {
                    Text("Offline · Reconnect to refresh paths and read files.", color = Warning, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
                LazyRow {
                    item { TextButton(onClick = { directory = ""; query = "" }) { Text("Project") } }
                    val parts = directory.split('/').filter { it.isNotEmpty() }
                    parts.forEachIndexed { index, part ->
                        item(key = "crumb:$index:$part") {
                            TextButton(onClick = { directory = parts.take(index + 1).joinToString("/"); query = "" }) { Text("› $part") }
                        }
                    }
                }
                OutlinedTextField(
                    query,
                    { query = it },
                    label = { Text("Filter loaded project paths") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                )
                if (query.isNotBlank()) {
                    Text(
                        "Filtering ${currentState.projectFiles.size} loaded paths${if (currentState.projectFilesTruncated) " · Catalog incomplete; browse folders to find more files" else ""}.",
                        color = Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(12.dp),
                    )
                } else if (catalogOnly) {
                    Text("Browsing the loaded catalog. Folder refresh requires an updated Zed bridge.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
                if (currentState.live && "project.file" !in currentState.capabilities) {
                    Text("File reading is unavailable. Enable project file access in desktop ZedLink settings.", color = Warning, fontSize = 12.sp, modifier = Modifier.padding(12.dp))
                }
                val awaitingFolder = currentState.projectFolderEntries == null && currentState.projectFolderError.isBlank() && currentState.live &&
                    ("project.directory" in currentState.capabilities || "project.files" in currentState.capabilities)
                val loading = if (query.isBlank()) {
                    awaitingFolder || currentState.projectFolderLoading || currentState.projectFolderPath != directory || catalogOnly && currentState.projectFilesLoading
                } else currentState.projectFilesLoading
                val listingError = if (query.isBlank()) {
                    currentState.projectFolderError.ifBlank { if (catalogOnly) currentState.projectFilesError else "" }
                } else currentState.projectFilesError
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                val modePrefix = if (query.isNotBlank()) "q" else "d"
                LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
                    if (listingError.isNotBlank()) item("listing-error") {
                        Text(listingError, color = Warning, modifier = Modifier.padding(16.dp))
                        TextButton(
                            onClick = { if (query.isBlank() && !catalogOnly) model.loadDirectory(directory, forceRefresh = true) else model.loadProjectContext() },
                            enabled = currentState.live,
                        ) { Text(if (query.isBlank()) "Retry folder" else "Retry catalog") }
                    }
                    items(entries, key = { "$modePrefix:${it.id}" }) { entry ->
                        val isImage = entry.kind != "directory" && supportsImagePath(entry.id)
                        TextButton(
                            onClick = {
                                focus.clearFocus()
                                if (entry.kind == "directory") { directory = entry.id; query = "" }
                                else if ("project.image" in currentState.capabilities && isImage) imagePath = entry.id
                                else { selectedPath = entry.id; model.previewFile(entry.id) }
                            },
                            enabled = currentState.live && !currentState.projectFolderLoading &&
                                (entry.kind == "directory" || "project.file" in currentState.capabilities ||
                                    ("project.image" in currentState.capabilities && isImage)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                when {
                                    entry.kind == "directory" -> Icons.Default.Folder
                                    isImage -> Icons.Default.Image
                                    else -> Icons.Default.Description
                                },
                                null,
                            )
                            Text(
                                if (query.isNotBlank()) entry.id else entry.id.substringAfterLast('/'),
                                modifier = Modifier.weight(1f).padding(10.dp),
                                maxLines = 2,
                            )
                            if (entry.kind == "directory") Icon(Icons.Default.ChevronRight, null)
                        }
                    }
                    if (entries.isEmpty() && !loading && listingError.isBlank()) item("empty") {
                        Text(
                            if (query.isBlank()) "This folder has no remotely readable entries."
                            else "No matching loaded paths. Browse folders or refresh the catalog.",
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    if (if (query.isBlank()) currentState.projectFolderTruncated else currentState.projectFilesTruncated) item("truncated") {
                        Text("Listing limited to 1,000 entries. Hidden, ignored and private files are excluded.", modifier = Modifier.padding(16.dp), fontSize = 12.sp)
                    }
                }
            }
        }
        imagePath?.let { path ->
            ImageViewer(ImageSource(scopeKey, path = path), model) { imagePath = null }
        }
    }
}

private val sourceHighlightRegex = Regex("""(?m)(//[^\n]*|#[^\n]*|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\b(?:fn|func|let|var|const|class|struct|enum|import|from|def|return|if|else|for|while|public|private|fun|val|true|false|null|nil|async|await)\b|\b\d+(?:\.\d+)?\b)""")

private fun highlightedSource(
    source: String,
    stringColor: Color,
    keywordColor: Color,
    commentColor: Color,
) = buildAnnotatedString {
    append(source)
    sourceHighlightRegex.findAll(source).take(10000).forEach { match ->
        val token = match.value
        val color = if (token.startsWith("//") || token.startsWith("#")) commentColor
        else if (token.startsWith('"') || token.startsWith('\'')) stringColor else keywordColor
        addStyle(SpanStyle(color = color), match.range.first, match.range.last + 1)
    }
}
