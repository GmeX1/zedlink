package dev.zedlink.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class ImageSource(
    val scope: List<String?>,
    val entryIndex: Int? = null,
    val id: String? = null,
    val path: String? = null,
) {
    val method get() = if (path == null) "thread.image" else "project.image"
    val label get() = path?.substringAfterLast('/') ?: "Image from message " + ((entryIndex ?: 0) + 1)
}

internal fun supportsImagePath(path: String) =
    path.substringAfterLast('.', "").lowercase() in setOf("png", "jpeg", "jpg", "webp")

internal data class ImagePayload(val bytes: ByteArray, val mime: String, val bitmap: Bitmap)

internal fun decodeImagePayload(response: JSONObject): ImagePayload {
    val mime = response.getString("mime_type")
    require(mime in setOf("image/png", "image/jpeg", "image/webp"))
    val data = response.getString("data")
    require(data.length in 1..2796204)
    val bytes = Base64.decode(data, Base64.DEFAULT)
    require(bytes.size in 1..2097152)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(
        bounds.outWidth in 1..8192 &&
            bounds.outHeight in 1..8192 &&
            bounds.outWidth.toLong() * bounds.outHeight.toLong() <= 16_000_000L,
    )
    return ImagePayload(bytes, mime, checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)))
}

@Composable
internal fun FullscreenDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                window.setDimAmount(0f)
                window.setGravity(Gravity.FILL)
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    window.attributes = window.attributes.apply {
                        fitInsetsTypes = 0
                        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    }
                }
                WindowCompat.setDecorFitsSystemWindows(window, false)
            }
        }
        Surface(Modifier.fillMaxSize(), color = Black) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                content()
            }
        }
    }
}

@Composable
internal fun ConversationImages(snapshot: ThreadSnapshot, model: ZedLinkViewModel, close: () -> Unit) {
    val scope = listOf(model.state.profile?.gatewayId, model.state.targetId, model.state.selectedThreadId)
    var viewing by remember(scope) { mutableStateOf<ImageSource?>(null) }
    val images = remember(scope, snapshot.entryStartIndex, snapshot.entryMeta) {
        snapshot.entryMeta.flatMapIndexed { offset, meta ->
            meta?.imageIds.orEmpty().map { ImageSource(projectAccessScope(model.state), snapshot.entryStartIndex + offset, it) }
        }.reversed()
    }
    FullscreenDialog(onDismissRequest = close) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Conversation images", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text("Done") }
            }
            if (snapshot.hasOlderEntries && model.state.live && !model.state.snapshotFromCache) {
                TextButton(
                    onClick = { model.loadEarlierHistory() },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
                ) {
                    Text("Load earlier messages")
                }
            }
            if (images.isEmpty()) {
                Text("No images in loaded messages", color = Muted, modifier = Modifier.padding(vertical = 12.dp))
            }
            LazyVerticalGrid(columns = GridCells.Adaptive(144.dp)) {
                items(images, key = { it.entryIndex.toString() + "-" + it.id }) { source ->
                    ImageThumbnail(source, model, onOpen = { viewing = source })
                }
            }
        }
    }
    viewing?.let { source -> ImageViewer(source, model) { viewing = null } }
}

@Composable
private fun LoadedImage(
    source: ImageSource,
    model: ZedLinkViewModel,
    thumbnail: Boolean,
    content: @Composable (ImagePayload) -> Unit,
) {
    val stableKey = listOf(
        source.scope.getOrNull(0),
        source.scope.getOrNull(1),
        source.scope.getOrNull(4),
        source.method,
        source.entryIndex,
        source.id,
        source.path,
        thumbnail,
    )
    val isLive = model.state.live
    var payload by remember(stableKey) { mutableStateOf(model.peekCachedImage(source, thumbnail)) }
    var failed by remember(stableKey) { mutableStateOf(false) }
    var attempt by remember(stableKey) { mutableIntStateOf(0) }
    LaunchedEffect(stableKey, attempt, isLive) {
        if (payload != null && attempt == 0) return@LaunchedEffect
        if (failed && attempt == 0 && !isLive) return@LaunchedEffect
        failed = false
        try {
            payload = model.fetchImage(source, thumbnail)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val loaded = payload
    when {
        loaded != null -> content(loaded)
        !failed -> CircularProgressIndicator()
        thumbnail -> Text("Open image", color = Muted)
        else -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "Image unavailable. Check your connection and exposure. PNG, JPEG and WebP up to 2 MiB and 16 megapixels are supported.",
                color = Muted,
            )
            TextButton(onClick = { attempt++ }) { Text("Retry") }
        }
    }
}

@Composable
internal fun ImageThumbnail(source: ImageSource, model: ZedLinkViewModel, onOpen: (() -> Unit)? = null) {
    var viewing by remember(source) { mutableStateOf(false) }
    Surface(
        modifier = Modifier
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .fillMaxWidth()
            .height(156.dp)
            .clickable(onClickLabel = "Open image") {
                if (onOpen != null) onOpen() else viewing = true
            },
        shape = MaterialTheme.shapes.medium,
        color = Surface,
    ) {
        Box(contentAlignment = Alignment.Center) {
            LoadedImage(source, model, true) { image ->
                Image(image.bitmap.asImageBitmap(), source.label, Modifier.fillMaxSize())
            }
        }
    }
    if (onOpen == null && viewing) ImageViewer(source, model) { viewing = false }
}

@Composable
internal fun ImageViewer(source: ImageSource, model: ZedLinkViewModel, close: () -> Unit) {
    FullscreenDialog(onDismissRequest = close) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(source.label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = close) { Text("Done") }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                LoadedImage(source, model, false) { image ->
                    Column(Modifier.fillMaxSize()) {
                        var scale by remember(source) { mutableFloatStateOf(1f) }
                        var offset by remember(source) { mutableStateOf(Offset.Zero) }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .clipToBounds()
                                .pointerInput(source) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        scale = (scale * zoom).coerceIn(1f, 8f)
                                        val x = size.width * (scale - 1) / 2
                                        val y = size.height * (scale - 1) / 2
                                        offset = Offset(
                                            (offset.x + pan.x).coerceIn(-x, x),
                                            (offset.y + pan.y).coerceIn(-y, y),
                                        )
                                    }
                                },
                        ) {
                            Image(
                                image.bitmap.asImageBitmap(),
                                source.label,
                                Modifier.fillMaxSize().graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y
                                },
                            )
                        }
                        HorizontalDivider(color = Line)
                        Surface(color = Surface, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = { offset = Offset.Zero; scale = if (scale > 1) 1f else 2f },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        if (scale > 1) Icons.Default.ZoomOut else Icons.Default.ZoomIn,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (scale > 1) "Fit" else "Zoom", maxLines = 1)
                                }
                                ImageActions(image)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.ImageActions(image: ImagePayload) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val extension = image.mime.substringAfter('/')
    fun perform(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "Could not export image", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(image.mime)) { uri ->
        if (uri != null) perform {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(image.bytes) }
            }
            Toast.makeText(context, "Image saved", Toast.LENGTH_SHORT).show()
        }
    }
    TextButton(
        onClick = {
            runCatching { save.launch("zedlink-image." + extension) }
                .onFailure { Toast.makeText(context, "Could not export image", Toast.LENGTH_SHORT).show() }
        },
        modifier = Modifier.weight(1f),
    ) {
        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Save", maxLines = 1)
    }
    TextButton(
        onClick = {
            perform {
                val uri = withContext(Dispatchers.IO) {
                    val folder = File(context.cacheDir, "shared-images")
                    check(folder.isDirectory || folder.mkdirs())
                    folder.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 3_600_000L }
                        ?.forEach { it.delete() }
                    val file = File.createTempFile("image-", "." + extension, folder)
                    file.writeBytes(image.bytes)
                    FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                }
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = image.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Share image"))
            }
        },
        modifier = Modifier.weight(1f),
    ) {
        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Share", maxLines = 1)
    }
}
