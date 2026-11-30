package ai.pa.android.local

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import android.webkit.MimeTypeMap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Shared in-memory thumbnail cache with EXIF-aware downsampling for smooth chat & gallery scrolling. */
internal object LocalBitmapCache {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun load(path: String, maxDim: Int): Bitmap? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.isFile) return null
        val key = "$path@${file.lastModified()}@$maxDim"
        cache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val decoded = decodeBitmapWithExif(path, maxDim) ?: return null
        cache.put(key, decoded)
        return decoded
    }

    private fun decodeBitmapWithExif(path: String, maximum: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maximum || bounds.outHeight / sample > maximum) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(path, options) ?: return null
        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            else -> return raw
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            rotated
        }.getOrDefault(raw)
    }
}

/** WeChat-style chat attachment bubble: renders photos directly as rounded image bubbles/grids on the sender side. */
@Composable
internal fun ChatAttachmentBubbles(
    assets: List<AttachmentAsset>,
    isUser: Boolean,
    onOpen: (AttachmentAsset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val images = remember(assets) { assets.filter { it.isImage } }
    val docs = remember(assets) { assets.filterNot { it.isImage } }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (images.size == 1) {
            SinglePhotoMessageBubble(asset = images.first(), onOpen = { onOpen(images.first()) })
        } else if (images.size > 1) {
            val cols = if (images.size == 2 || images.size == 4) 2 else 3
            val gridWidth = if (cols == 2) 224.dp else 248.dp
            Column(
                modifier = Modifier.width(gridWidth),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                images.chunked(cols).forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        rowItems.forEach { img ->
                            PhotoGridTile(
                                asset = img,
                                onOpen = { onOpen(img) },
                                modifier = Modifier.weight(1f).aspectRatio(1f),
                            )
                        }
                        repeat(cols - rowItems.size) {
                            Box(Modifier.weight(1f).aspectRatio(1f))
                        }
                    }
                }
            }
        }
        if (docs.isNotEmpty()) {
            Column(
                horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                docs.forEach { doc ->
                    AttachmentChip(doc, onOpen = { onOpen(doc) }, onRemove = null)
                }
            }
        }
    }
}

@Composable
private fun SinglePhotoMessageBubble(asset: AttachmentAsset, onOpen: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, asset.id) {
        value = withContext(Dispatchers.IO) {
            runCatching { LocalBitmapCache.load(AttachmentStore(context).originalFile(asset).absolutePath, 1280) }.getOrNull()
        }
    }
    val w = when {
        bitmap != null && bitmap!!.width > 0 -> bitmap!!.width.toFloat()
        asset.width > 0 -> asset.width.toFloat()
        else -> 4f
    }
    val h = when {
        bitmap != null && bitmap!!.height > 0 -> bitmap!!.height.toFloat()
        asset.height > 0 -> asset.height.toFloat()
        else -> 3f
    }
    val rawRatio = (w / h).coerceAtLeast(0.1f)
    val isUltraWide = rawRatio > 2.05f
    val isUltraTall = rawRatio < 0.48f
    val (boxW, boxH) = remember(w, h, rawRatio, isUltraWide, isUltraTall) {
        when {
            isUltraWide -> {
                val targetW = 268f
                targetW.dp to (targetW / rawRatio).coerceIn(76f, 136f).dp
            }
            isUltraTall -> 196.dp to 264.dp
            rawRatio < 0.92f -> {
                val ratio = rawRatio.coerceIn(0.48f, 0.92f)
                val targetH = 252f
                val targetW = (targetH * ratio).coerceIn(150f, 206f)
                targetW.dp to (targetW / ratio).coerceIn(180f, 272f).dp
            }
            rawRatio > 1.12f -> {
                val ratio = rawRatio.coerceIn(1.12f, 2.05f)
                val targetW = 252f
                targetW.dp to (targetW / ratio).coerceIn(126f, 210f).dp
            }
            else -> 212.dp to (212f / rawRatio).coerceIn(186f, 224f).dp
        }
    }
    Surface(
        modifier = Modifier
            .width(boxW)
            .height(boxH)
            .clickable(onClick = onOpen),
        shape = RoundedCornerShape(18.dp),
        color = if (isUltraWide) Color(0xFFF8FAFC) else Color(0xFFDCE6F2),
        border = if (isUltraWide) BorderStroke(1.dp, TodayPalette.BorderSubtle) else null,
        shadowElevation = 1.5.dp,
    ) {
        if (bitmap != null) {
            Box(Modifier.fillMaxSize()) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "图片 ${asset.name}",
                    modifier = Modifier.fillMaxSize(),
                    alignment = if (isUltraTall) Alignment.TopCenter else Alignment.Center,
                    contentScale = if (isUltraWide) ContentScale.Fit else ContentScale.Crop,
                )
                if (isUltraWide || isUltraTall) {
                    Surface(
                        color = Color(0xCC1B2430),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                    ) {
                        Text(
                            text = if (isUltraWide) "宽图 · 点击放大" else "长图 · 点击看全图",
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("图片加载中…", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
            }
        }
    }
}

@Composable
private fun PhotoGridTile(asset: AttachmentAsset, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, asset.id) {
        value = withContext(Dispatchers.IO) {
            runCatching { LocalBitmapCache.load(AttachmentStore(context).originalFile(asset).absolutePath, 480) }.getOrNull()
        }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFDCE6F2))
            .clickable(onClick = onOpen),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = "图片 ${asset.name}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text("图片", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        }
    }
}

internal object ImageMediaActions {
    fun saveImageToGallery(context: Context, sourceFile: File, displayName: String, mimeType: String = "image/jpeg"): Result<String> = runCatching {
        require(sourceFile.isFile) { "原图文件不存在" }
        val safeBase = displayName.substringAfterLast('/').ifBlank { "PA_${System.currentTimeMillis()}.jpg" }
        val resolvedMime = when {
            mimeType.startsWith("image/") -> mimeType
            safeBase.lowercase().endsWith(".png") -> "image/png"
            safeBase.lowercase().endsWith(".webp") -> "image/webp"
            else -> "image/jpeg"
        }
        val finalName = if (safeBase.contains('.')) safeBase else "$safeBase.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, finalName)
                put(MediaStore.Images.Media.MIME_TYPE, resolvedMime)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/PersonalAssistant")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建相册图片")
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { it.copyTo(out) }
            } ?: error("无法写入系统相册")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "已保存到系统相册（Pictures/PersonalAssistant）"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PersonalAssistant").apply { mkdirs() }
            val dst = File(dir, finalName)
            sourceFile.copyTo(dst, overwrite = true)
            "已保存到相册：${dst.name}"
        }
    }

    fun shareImageFile(context: Context, sourceFile: File, mimeType: String = "image/*"): Boolean = runCatching {
        if (!sourceFile.isFile) return false
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, sourceFile)
        val resolvedMime = if (mimeType.startsWith("image/")) mimeType else "image/*"
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = resolvedMime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "分享图片").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
        true
    }.getOrDefault(false)
}

/** Stages documents under assistant_files/.share_stage with their real display filename for FileProvider sharing/opening. */
internal object DocumentFileActions {
    private fun stageForProvider(context: Context, sourceFile: File, displayName: String): File {
        val dir = File(AssistantFilesManager.dir(context), ".share_stage").apply { mkdirs() }
        val safeName = AssistantFilesManager.sanitizeName(displayName)
        val staged = File(dir, safeName)
        if (!staged.isFile || staged.length() != sourceFile.length() || staged.lastModified() < sourceFile.lastModified()) {
            sourceFile.copyTo(staged, overwrite = true)
        }
        return staged
    }

    private fun resolveMime(displayName: String, reportedMime: String): String {
        val clean = reportedMime.trim().lowercase()
        if (clean.isNotBlank() && clean != "application/octet-stream") return clean
        val ext = displayName.substringAfterLast('.', "").lowercase()
        return DocumentFormatSupport.kindForExtension(ext)?.let { DocumentFormatSupport.canonicalMime(it, ext, clean) }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "*/*"
    }

    fun shareDocument(context: Context, sourceFile: File, displayName: String, mimeType: String = "*/*"): Boolean = runCatching {
        if (!sourceFile.isFile) return false
        val staged = stageForProvider(context, sourceFile, displayName)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
        val resolved = resolveMime(displayName, mimeType)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = resolved
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, staged.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享 ${staged.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    fun openDocument(context: Context, sourceFile: File, displayName: String, mimeType: String = "*/*"): Boolean = runCatching {
        if (!sourceFile.isFile) return false
        val staged = stageForProvider(context, sourceFile, displayName)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
        val resolved = resolveMime(displayName, mimeType)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, resolved)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "打开 ${staged.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}

/**
 * Full-screen dark immersive image viewer matching modern chat apps:
 * - Pure dark canvas (#141517), pinch-to-zoom + double-tap zoom + pan.
 * - Top-left circular frosted close (×) button & top-right circular frosted more (⋮) button.
 * - Floating dark rounded menu with 「保存图片」 (directly to system gallery) & 「分享」 (native Android share sheet).
 */
@Composable
internal fun ImmersiveImageViewerDialog(
    imagePath: String,
    displayName: String,
    mimeType: String = "image/jpeg",
    onDismiss: () -> Unit,
    onExtract: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bitmap by produceState<Bitmap?>(initialValue = null, imagePath) {
        value = withContext(Dispatchers.IO) {
            runCatching { LocalBitmapCache.load(imagePath, 2048) }.getOrNull()
        }
    }
    var menuExpanded by remember { mutableStateOf(false) }
    var toastText by remember { mutableStateOf<String?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(toastText) {
        if (toastText != null) {
            delay(2200L)
            toastText = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF141517))
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (menuExpanded) menuExpanded = false
                        },
                        onDoubleTap = {
                            if (menuExpanded) {
                                menuExpanded = false
                            } else if (scale > 1.15f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.4f
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 4.5f)
                        scale = nextScale
                        offset = if (nextScale <= 1.01f) {
                            Offset.Zero
                        } else {
                            val maxX = (size.width * (nextScale - 1f)) / 2f
                            val maxY = (size.height * (nextScale - 1f)) / 2f
                            Offset(
                                x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                y = (offset.y + pan.y).coerceIn(-maxY, maxY),
                            )
                        }
                    }
                },
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = displayName,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(
                    "正在加载图片…",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            // Top floating frosted circular buttons: left ×, right ⋮
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color(0xFF2D2F34).copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                    modifier = Modifier.size(44.dp).clickable(onClick = onDismiss),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Close, contentDescription = "关闭图片", tint = Color.White, modifier = Modifier.size(21.dp))
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = Color(0xFF2D2F34).copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                    modifier = Modifier.size(44.dp).clickable { menuExpanded = !menuExpanded },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "更多图片操作", tint = Color.White, modifier = Modifier.size(21.dp))
                    }
                }
            }

            // Floating dark rounded menu card (top-right, matching Screenshot 3)
            AnimatedVisibility(
                visible = menuExpanded,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 68.dp, end = 16.dp),
            ) {
                Surface(
                    color = Color(0xFF2B2C30),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
                    shadowElevation = 12.dp,
                    modifier = Modifier.width(220.dp),
                ) {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    menuExpanded = false
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            ImageMediaActions.saveImageToGallery(context, File(imagePath), displayName, mimeType)
                                        }
                                        toastText = res.getOrElse { "保存失败：${it.message ?: "请检查存储权限"}" }
                                    }
                                }
                                .padding(horizontal = 24.dp, vertical = 14.dp),
                        ) {
                            Text("保存图片", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Normal)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    menuExpanded = false
                                    val ok = ImageMediaActions.shareImageFile(context, File(imagePath), mimeType)
                                    if (!ok) toastText = "无法调用系统分享"
                                }
                                .padding(horizontal = 24.dp, vertical = 14.dp),
                        ) {
                            Text("分享", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Normal)
                        }
                        if (onExtract != null) {
                            HorizontalDivider(color = Color.White.copy(alpha = 0.08f), modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                    ) {
                                        menuExpanded = false
                                        onExtract()
                                    }
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                            ) {
                                Text("提取到个人资料", color = Color(0xFFB5C7E0), fontSize = 14.sp)
                            }
                        }
                    }
                }
            }

            // Floating toast pill at bottom
            AnimatedVisibility(
                visible = toastText != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 36.dp),
            ) {
                toastText?.let { msg ->
                    Surface(
                        color = Color(0xFF2B2C30).copy(alpha = 0.94f),
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.1f)),
                    ) {
                        Text(
                            msg,
                            color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AttachmentStrip(
    assets: List<AttachmentAsset>,
    onOpen: (AttachmentAsset) -> Unit,
    modifier: Modifier = Modifier,
    onRemove: ((String) -> Unit)? = null,
) {
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(assets, key = { it.id }) { asset ->
            AttachmentChip(asset, onOpen = { onOpen(asset) }, onRemove = onRemove?.let { { it(asset.id) } })
        }
    }
}

@Composable
private fun AttachmentChip(asset: AttachmentAsset, onOpen: () -> Unit, onRemove: (() -> Unit)?) {
    Surface(
        modifier = Modifier.width(if(onRemove == null) 218.dp else 238.dp).clickable(onClick = onOpen),
        shape = RoundedCornerShape(12.dp),
        color = TodayPalette.CardPure,
        border = androidx.compose.foundation.BorderStroke(1.dp, if(asset.usable) TodayPalette.BorderSubtle else TodayPalette.Danger.border),
    ) {
        Row(
            modifier = Modifier.padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AttachmentThumbnail(asset)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(asset.name, style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        !asset.usable -> asset.detail.ifBlank { "不可用" }
                        asset.isScannedPdf -> "${asset.pageCount} 页 · 扫描件，发送时转图识读"
                        asset.kind == AttachmentKind.PDF -> "${asset.pageCount} 页 · 点击查看提取原文"
                        asset.kind == AttachmentKind.SLIDES -> "${asset.pageCount} 页幻灯片 · ${asset.charCount} 字符 · 点击查看原文"
                        asset.kind != AttachmentKind.IMAGE -> "${asset.charCount} 字符 · 点击查看原文"
                        else -> "图片 · 点击预览"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if(asset.usable) TodayPalette.Muted else TodayPalette.Danger.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if(onRemove != null) {
                IconButton(onClick = onRemove, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Filled.Close, contentDescription = "移除附件 ${asset.name}", modifier = Modifier.size(17.dp))
                }
            }
        }
    }
}

@Composable
private fun AttachmentThumbnail(asset: AttachmentAsset) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, asset.id) {
        if(asset.isImage) value = withContext(Dispatchers.IO) {
            runCatching { decodeAttachmentBitmap(AttachmentStore(context).originalFile(asset).absolutePath, 256) }.getOrNull()
        }
    }
    Surface(
        modifier = Modifier.size(46.dp),
        shape = RoundedCornerShape(9.dp),
        color = TodayPalette.PrimaryContainer,
    ) {
        if(bitmap != null) {
            Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = "预览 ${asset.name}",
                modifier = Modifier.size(46.dp), contentScale = ContentScale.Crop)
        } else {
            Row(Modifier.size(46.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text(if(asset.isImage) "图片" else asset.kind.label, style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Primary, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun AttachmentPreviewDialog(
    asset: AttachmentAsset,
    store: AttachmentStore? = null,
    onDismiss: () -> Unit,
    onExport: (() -> Unit)? = null,
    onExtract: (() -> Unit)? = null,
    onFill: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val attachmentStore = remember(store, context) { store ?: AttachmentStore(context) }
    if (asset.isImage) {
        val imagePath = remember(asset.id) {
            runCatching { attachmentStore.originalFile(asset).absolutePath }.getOrDefault("")
        }
        ImmersiveImageViewerDialog(
            imagePath = imagePath,
            displayName = asset.name,
            mimeType = asset.mime,
            onDismiss = onDismiss,
            onExtract = onExtract,
        )
        return
    }
    val preview by produceState(initialValue = "", asset.id) {
        value = withContext(Dispatchers.IO) {
            runCatching { attachmentStore.previewText(asset) }.getOrElse { "原文读取失败：${it.message ?: "未知错误"}" }
        }
    }
    var actionNotice by remember(asset.id) { mutableStateOf<String?>(null) }
    val fillableSheet = asset.kind == AttachmentKind.SHEET && asset.name.endsWith(".xlsx", ignoreCase = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(asset.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("${asset.kind.label} · ${asset.size} 字节", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            val ok = runCatching {
                                DocumentFileActions.shareDocument(context, attachmentStore.originalFile(asset), asset.name, asset.mime)
                            }.getOrDefault(false)
                            if (!ok) actionNotice = "无法唤起系统分享，请检查原文件是否存在"
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("分享发微信", style = MaterialTheme.typography.labelLarge) }
                    OutlinedButton(
                        onClick = {
                            val ok = runCatching {
                                DocumentFileActions.openDocument(context, attachmentStore.originalFile(asset), asset.name, asset.mime)
                            }.getOrDefault(false)
                            if (!ok) actionNotice = "未找到可打开该格式的应用，可点左侧「分享发微信」传出查看"
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("用其他应用打开", style = MaterialTheme.typography.labelLarge) }
                }
                actionNotice?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
                }
                Text("以下为保存在手机上的提取文本，页码、行号或段落用于核对模型回答；不代表已上传全文。",
                    style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                SelectionContainer {
                    Text(preview.ifBlank { "正在读取提取文本…" }, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Row {
                if(onExport != null) TextButton(onClick = onExport) { Text("导出副本") }
                TextButton(onClick = onDismiss) { Text("关闭原文") }
            }
        },
        dismissButton = {
            Row {
                if(onExtract != null) TextButton(onClick = onExtract) { Text("提取到个人资料") }
                if(onFill != null && (asset.kind == AttachmentKind.WORD || fillableSheet)) {
                    TextButton(onClick = onFill) { Text(if (asset.kind == AttachmentKind.WORD) "填写此申请表" else "填写此表格") }
                }
            }
        },
    )
}

private fun decodeAttachmentBitmap(path: String, maximum: Int): Bitmap? =
    LocalBitmapCache.load(path, maximum)
