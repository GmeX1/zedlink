package dev.zedlink.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

val LocalMermaidRenderer = staticCompositionLocalOf<suspend (String) -> Bitmap?> { { null } }
val LocalMermaidCachePeek = staticCompositionLocalOf<(String) -> Bitmap?> { { null } }
val LocalMermaidScope = compositionLocalOf { "" }
val LocalMermaidLive = compositionLocalOf { false }

internal object CollapsibleTextPolicy {
    const val CODE_BLOCK_COLLAPSE_MIN_LINES = 12
    const val CODE_BLOCK_PREVIEW_LINES = 8
    const val CODE_BLOCK_COLLAPSE_MIN_CHARS = 900
    const val CODE_BLOCK_PREVIEW_CHARS = 500

    const val APPROVAL_INPUT_COLLAPSE_MIN_LINES = 6
    const val APPROVAL_INPUT_PREVIEW_LINES = 5
    const val APPROVAL_INPUT_COLLAPSE_MIN_CHARS = 420
    const val APPROVAL_INPUT_PREVIEW_CHARS = 320

    data class Preview(
        val text: String,
        val truncated: Boolean,
        val totalLines: Int,
        val hiddenLines: Int,
    )

    fun preview(
        text: String,
        maxLinesBeforeCollapse: Int,
        previewLines: Int,
        maxCharsBeforeCollapse: Int,
        previewChars: Int,
    ): Preview {
        val lines = text.lines()
        val totalLines = lines.size
        val exceedsLines = totalLines > maxLinesBeforeCollapse
        val exceedsChars = text.length > maxCharsBeforeCollapse
        if (!exceedsLines && !exceedsChars) {
            return Preview(text, truncated = false, totalLines = totalLines, hiddenLines = 0)
        }
        val byLines = lines.take(previewLines).joinToString("\n")
        val clipped = if (byLines.length > previewChars) {
            byLines.take(previewChars).trimEnd() + "…"
        } else {
            byLines
        }
        val shownLines = clipped.lines().size
        return Preview(
            text = clipped,
            truncated = true,
            totalLines = totalLines,
            hiddenLines = (totalLines - shownLines).coerceAtLeast(0),
        )
    }
}

// Priority order: inline code -> Markdown link (supporting balanced parens) -> bare http(s) URL -> bold -> italic -> strikethrough.
private val inlinePattern = Regex(
    "`([^`]+)`" +
        "|\\[([^]]+)]\\(([^\\s()]+(?:\\([^\\s()]*\\)[^\\s()]*)*)\\)" +
        "|(https?://[^\\s<>\\]]+)" +
        "|\\*\\*([\\s\\S]+?)\\*\\*" +
        "|(?<![\\w])__([^\\n]+?)__(?![\\w])" +
        "|\\*([^*\\n]+)\\*" +
        "|(?<![\\w])_([^_\\n]+)_(?![\\w])" +
        "|~~([\\s\\S]+?)~~"
)

private val defaultLinkColor = Color(0xFF4C9AFF)
private val defaultCodeBackground = Color(0xFF1F2227)

private fun isWebUrl(url: String): Boolean {
    if (!(url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true))) return false
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    return !uri.host.isNullOrBlank()
}

private fun trimTrailingPunctuation(url: String): Pair<String, String> {
    var end = url.length
    while (end > 0 && url[end - 1] in ".,;:!?)") {
        if (url[end - 1] == ')' && url.substring(0, end).count { it == '(' } >= url.substring(0, end).count { it == ')' }) {
            break
        }
        end--
    }
    return url.substring(0, end) to url.substring(end)
}

fun inlineMarkdown(
    text: String,
    linkColor: Color = defaultLinkColor,
    linkListener: LinkInteractionListener? = null,
    insideLink: Boolean = false,
    codeBackground: Color = defaultCodeBackground,
): AnnotatedString = buildAnnotatedString {
    val linkSpanStyle = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
    val linkTextStyles = TextLinkStyles(style = linkSpanStyle)
    var offset = 0
    inlinePattern.findAll(text).forEach { match ->
        append(text.substring(offset, match.range.first))
        when {
            match.groups[1] != null -> {
                pushStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground))
                append(match.groups[1]!!.value)
                pop()
            }
            match.groups[2] != null && match.groups[3] != null -> {
                val label = match.groups[2]!!.value
                val url = match.groups[3]!!.value.trim()
                if (!insideLink && isWebUrl(url)) {
                    pushLink(LinkAnnotation.Url(url = url, styles = linkTextStyles, linkInteractionListener = linkListener))
                    append(inlineMarkdown(label, linkColor, linkListener, insideLink = true, codeBackground = codeBackground))
                    pop()
                } else {
                    pushStyle(linkSpanStyle)
                    append(inlineMarkdown(label, linkColor, linkListener, insideLink = true, codeBackground = codeBackground))
                    pop()
                }
            }
            match.groups[4] != null -> {
                val (cleanUrl, suffix) = trimTrailingPunctuation(match.groups[4]!!.value)
                if (!insideLink && cleanUrl.isNotEmpty() && isWebUrl(cleanUrl)) {
                    pushLink(LinkAnnotation.Url(url = cleanUrl, styles = linkTextStyles, linkInteractionListener = linkListener))
                    append(cleanUrl)
                    pop()
                } else {
                    append(cleanUrl)
                }
                if (suffix.isNotEmpty()) append(suffix)
            }
            match.groups[5] != null || match.groups[6] != null -> {
                val content = (match.groups[5] ?: match.groups[6])!!.value
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                append(inlineMarkdown(content, linkColor, linkListener, insideLink, codeBackground))
                pop()
            }
            match.groups[7] != null || match.groups[8] != null -> {
                val content = (match.groups[7] ?: match.groups[8])!!.value
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                append(inlineMarkdown(content, linkColor, linkListener, insideLink, codeBackground))
                pop()
            }
            match.groups[9] != null -> {
                pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                append(inlineMarkdown(match.groups[9]!!.value, linkColor, linkListener, insideLink, codeBackground))
                pop()
            }
        }
        offset = match.range.last + 1
    }
    append(text.substring(offset))
}

@Composable
fun NativeMarkdown(text: String, modifier: Modifier, ink: Color, muted: Color, line: Color, surface: Color) {
    val blocks = remember(text) { MarkdownDocument.parse(text) }
    val linkColor = Blue
    val codeBackground = remember(line) { line.copy(alpha = 0.6f) }
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val safeLinkListener = remember(uriHandler) {
        LinkInteractionListener { link ->
            val url = (link as? LinkAnnotation.Url)?.url ?: return@LinkInteractionListener
            runCatching { uriHandler.openUri(url) }
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEachIndexed { blockIndex, block ->
            when (block) {
                is MarkdownBlock.Paragraph -> {
                    val styled = remember(block.text, linkColor, codeBackground, safeLinkListener) {
                        inlineMarkdown(block.text, linkColor, safeLinkListener, codeBackground = codeBackground)
                    }
                    Text(styled, color = ink, fontSize = 15.sp, lineHeight = 23.sp)
                }
                is MarkdownBlock.Heading -> {
                    val styled = remember(block.text, linkColor, codeBackground, safeLinkListener) {
                        inlineMarkdown(block.text, linkColor, safeLinkListener, codeBackground = codeBackground)
                    }
                    Text(styled, color = ink, fontWeight = FontWeight.Bold, fontSize = if (block.level <= 2) 20.sp else 17.sp)
                }
                is MarkdownBlock.Item -> Row(Modifier.padding(start = (block.indent.coerceAtMost(16) * 6).dp), verticalAlignment = Alignment.Top) {
                    val styled = remember(block.text, linkColor, codeBackground, safeLinkListener) {
                        inlineMarkdown(block.text, linkColor, safeLinkListener, codeBackground = codeBackground)
                    }
                    Text(block.marker, color = ink, modifier = Modifier.widthIn(min = 18.dp).padding(end = 8.dp))
                    Text(styled, color = ink, fontSize = 15.sp, lineHeight = 23.sp, modifier = Modifier.weight(1f))
                }
                is MarkdownBlock.Quote -> {
                    val styled = remember(block.text, linkColor, codeBackground, safeLinkListener) {
                        inlineMarkdown(block.text, linkColor, safeLinkListener, codeBackground = codeBackground)
                    }
                    Text(styled, color = muted, modifier = Modifier.border(1.dp, line).padding(10.dp))
                }
                is MarkdownBlock.Code -> if (block.language.split(' ').firstOrNull().equals("mermaid", ignoreCase = true)) {
                    MermaidDiagram(block.text, ink, muted, line, surface)
                } else Column(Modifier.fillMaxWidth().background(surface).border(1.dp, line).padding(10.dp)) {
                    val preview = remember(block.text) {
                        CollapsibleTextPolicy.preview(
                            text = block.text,
                            maxLinesBeforeCollapse = CollapsibleTextPolicy.CODE_BLOCK_COLLAPSE_MIN_LINES,
                            previewLines = CollapsibleTextPolicy.CODE_BLOCK_PREVIEW_LINES,
                            maxCharsBeforeCollapse = CollapsibleTextPolicy.CODE_BLOCK_COLLAPSE_MIN_CHARS,
                            previewChars = CollapsibleTextPolicy.CODE_BLOCK_PREVIEW_CHARS,
                        )
                    }
                    var expanded by remember(blockIndex) { mutableStateOf(false) }
                    var copied by remember(block.text) { mutableStateOf(false) }
                    LaunchedEffect(copied) { if (copied) { delay(1800); copied = false } }
                    val sizeHint = if (preview.totalLines == 1) "${block.text.length} chars" else "${preview.totalLines} lines"
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val headerText = if (preview.truncated) {
                            "${block.language.ifEmpty { "code" }} · $sizeHint"
                        } else {
                            block.language.ifEmpty { "code" }
                        }
                        Text(headerText, color = muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { clipboard.setText(AnnotatedString(block.text)); copied = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                            Text(if (copied) "Copied" else "Copy", fontSize = 11.sp)
                        }
                    }
                    val displayedText = if (preview.truncated && !expanded) preview.text else block.text
                    Text(
                        displayedText,
                        color = ink,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        softWrap = true,
                        modifier = if (preview.truncated && !expanded) {
                            Modifier.fillMaxWidth().clickable { expanded = true }
                        } else {
                            Modifier.fillMaxWidth()
                        },
                    )
                    if (preview.truncated) {
                        TextButton(
                            onClick = { expanded = !expanded },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            Text(
                                if (expanded) "Show less" else "Show full ($sizeHint)",
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
                MarkdownBlock.Rule -> Box(Modifier.fillMaxWidth().height(1.dp).background(line))
                is MarkdownBlock.Table -> Column(Modifier.horizontalScroll(rememberScrollState()).border(1.dp, line)) {
                    MarkdownTableRow(block.headers, block.alignments, true, ink, line, surface, codeBackground, safeLinkListener)
                    block.rows.forEach { MarkdownTableRow(it, block.alignments, false, ink, line, surface, codeBackground, safeLinkListener) }
                }
            }
        }
    }
}

@Composable
private fun MermaidDiagram(source: String, ink: Color, muted: Color, line: Color, surface: Color) {
    val render = LocalMermaidRenderer.current
    val peek = LocalMermaidCachePeek.current
    val live = LocalMermaidLive.current
    val clipboard = LocalClipboardManager.current
    var bitmap by remember(source) { mutableStateOf(peek(source)) }
    var loading by remember(source) { mutableStateOf(bitmap == null) }
    var failed by remember(source) { mutableStateOf(false) }
    var showSource by remember(source) { mutableStateOf(false) }
    LaunchedEffect(source, live) {
        if (bitmap != null) {
            loading = false
            return@LaunchedEffect
        }
        if (failed && !live) return@LaunchedEffect
        loading = true
        failed = false
        val rendered = render(source)
        bitmap = rendered
        failed = rendered == null
        loading = false
    }
    Column(Modifier.fillMaxWidth().background(surface).border(1.dp, line).padding(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Diagram", color = muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(AnnotatedString(source)) }) { Text("Copy source") }
        }
        val image = bitmap
        if (image != null) BoxWithConstraints(Modifier.fillMaxWidth()) {
            val height = (maxWidth.value * image.height / image.width).coerceIn(150f, 500f).dp
            Image(image.asImageBitmap(), contentDescription = "Mermaid diagram",
                modifier = Modifier.fillMaxWidth().height(height))
        } else Text(if (loading) "Rendering diagram…" else "Diagram unavailable", color = muted, fontSize = 12.sp)
        TextButton(onClick = { showSource = !showSource }) { Text(if (showSource) "Hide Mermaid source" else "View Mermaid source") }
        if (showSource) Text(source, color = ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}

@Composable
private fun MarkdownTableRow(
    cells: List<String>,
    alignments: List<ColumnAlignment>,
    header: Boolean,
    ink: Color,
    line: Color,
    surface: Color,
    codeBackground: Color,
    linkListener: LinkInteractionListener,
) {
    val linkColor = Blue
    Column {
        Row(Modifier.background(if (header) surface else Color.Transparent), verticalAlignment = Alignment.Top) {
            cells.forEachIndexed { index, text ->
                val styled = remember(text, linkColor, codeBackground, linkListener) {
                    inlineMarkdown(text, linkColor, linkListener, codeBackground = codeBackground)
                }
                Text(styled, color = ink, fontSize = 14.sp,
                    fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
                    textAlign = when (alignments[index]) { ColumnAlignment.LEADING -> TextAlign.Start; ColumnAlignment.CENTER -> TextAlign.Center; ColumnAlignment.TRAILING -> TextAlign.End },
                    modifier = Modifier.width(156.dp).padding(10.dp))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(line))
    }
}
