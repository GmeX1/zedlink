package dev.zedlink.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ExifTransform(val degrees: Float, val scaleX: Float = 1f, val scaleY: Float = 1f) {
    val isIdentity: Boolean get() = degrees == 0f && scaleX == 1f && scaleY == 1f
}

internal fun exifTransformFor(orientation: Int): ExifTransform = when (orientation) {
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransform(90f)
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransform(180f)
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransform(270f)
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransform(0f, scaleX = -1f, scaleY = 1f)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransform(0f, scaleX = 1f, scaleY = -1f)
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransform(270f, scaleX = -1f, scaleY = 1f)
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransform(90f, scaleX = -1f, scaleY = 1f)
    else -> ExifTransform(0f)
}

internal fun scaledDimensions(width: Int, height: Int, maxEdge: Int = 1600): Pair<Int, Int> {
    val longest = max(width, height).coerceAtLeast(1)
    if (longest <= maxEdge) return width.coerceAtLeast(1) to height.coerceAtLeast(1)
    val scale = maxEdge.toFloat() / longest
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

private fun decodeWithExifFallback(context: Context, uri: Uri, maxEdge: Int = 1600): Bitmap? {
    val orientation = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sampleSize = 1
    val rawMax = max(bounds.outWidth, bounds.outHeight)
    while (rawMax > 0 && rawMax / (sampleSize * 2) >= maxEdge) {
        sampleSize *= 2
    }

    val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = sampleSize })
    } ?: return null

    val transform = exifTransformFor(orientation)
    val oriented = if (transform.isIdentity) {
        decoded
    } else {
        val matrix = Matrix().apply {
            if (transform.scaleX != 1f || transform.scaleY != 1f) postScale(transform.scaleX, transform.scaleY)
            if (transform.degrees != 0f) postRotate(transform.degrees)
        }
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
            if (it !== decoded) decoded.recycle()
        }
    }

    val (targetW, targetH) = scaledDimensions(oriented.width, oriented.height, maxEdge)
    return if (targetW == oriented.width && targetH == oriented.height) {
        oriented
    } else {
        Bitmap.createScaledBitmap(oriented, targetW, targetH, true).also {
            if (it !== oriented) oriented.recycle()
        }
    }
}

internal suspend fun loadPromptBitmap(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val decoded = runCatching {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (targetW, targetH) = scaledDimensions(info.size.width, info.size.height, 1600)
                if (targetW != info.size.width || targetH != info.size.height) {
                    decoder.setTargetSize(targetW, targetH)
                }
            }
        }.getOrNull()
        if (decoded != null) return@withContext decoded
    }
    decodeWithExifFallback(context, uri, 1600)
}

internal fun promptJpeg(bitmap: Bitmap, strokes: List<List<Offset>> = emptyList()): ByteArray? {
    val result = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return null
    try {
        if (strokes.isNotEmpty()) {
            val canvas = AndroidCanvas(result)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = AndroidColor.rgb(255, 93, 104)
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                strokeWidth = max(4f, result.width / 120f)
            }
            strokes.forEach { points ->
                points.zipWithNext().forEach { (from, to) ->
                    canvas.drawLine(from.x * result.width, from.y * result.height, to.x * result.width, to.y * result.height, paint)
                }
            }
        }
        for (quality in listOf(88, 78, 68, 58, 48, 36)) {
            val output = ByteArrayOutputStream()
            result.compress(Bitmap.CompressFormat.JPEG, quality, output)
            if (output.size() <= 1024 * 1024) return output.toByteArray()
        }
        return null
    } finally {
        result.recycle()
    }
}

@Composable
internal fun ImageAnnotationDialog(bitmap: Bitmap, close: () -> Unit, attach: (ByteArray) -> Unit) {
    val strokes = remember(bitmap) { mutableStateListOf<List<Offset>>() }
    var active by remember(bitmap) { mutableStateOf<List<Offset>>(emptyList()) }
    var encoding by remember(bitmap) { mutableStateOf(false) }
    var encodeError by remember(bitmap) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Review image") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Draw to mark an area, or attach the image as it is.", color = Muted, style = MaterialTheme.typography.bodySmall)
                Box(Modifier.fillMaxWidth().heightIn(max = 360.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)).background(Color.Black)) {
                        Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                        Canvas(Modifier.fillMaxSize().pointerInput(bitmap, strokes.size) {
                            detectDragGestures(
                                onDragStart = { point -> active = listOf(Offset(point.x / size.width, point.y / size.height)) },
                                onDrag = { change, _ ->
                                    change.consume()
                                    active = active + Offset(change.position.x / size.width, change.position.y / size.height)
                                },
                                onDragEnd = { if (active.size > 1) strokes += active; active = emptyList() },
                                onDragCancel = { active = emptyList() },
                            )
                        }) {
                            (strokes.toList() + listOf(active)).filter { it.size > 1 }.forEach { points ->
                                points.zipWithNext().forEach { (from, to) ->
                                    drawLine(Color(0xffff5d68), Offset(from.x * size.width, from.y * size.height),
                                        Offset(to.x * size.width, to.y * size.height), strokeWidth = 4.dp.toPx())
                                }
                            }
                        }
                    }
                }
                if (encodeError.isNotBlank()) {
                    Text(encodeError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex) }, enabled = !encoding && strokes.isNotEmpty()) { Text("Undo") }
                    TextButton(onClick = { strokes.clear(); active = emptyList() }, enabled = !encoding && (strokes.isNotEmpty() || active.isNotEmpty())) { Text("Clear") }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !encoding,
                onClick = {
                    if (encoding) return@Button
                    encoding = true
                    encodeError = ""
                    val strokeSnapshot = strokes.map { it.toList() }
                    scope.launch {
                        val jpeg = withContext(Dispatchers.Default) { promptJpeg(bitmap, strokeSnapshot) }
                        encoding = false
                        if (jpeg != null) attach(jpeg)
                        else encodeError = "Image is still larger than 1 MiB after compression. Crop or choose a smaller image."
                    }
                },
                shape = androidx.compose.ui.graphics.RectangleShape,
            ) { Text(if (encoding) "ENCODING…" else "ATTACH") }
        },
        dismissButton = { TextButton(onClick = close, enabled = !encoding) { Text("CANCEL") } },
        containerColor = Surface,
    )
}
