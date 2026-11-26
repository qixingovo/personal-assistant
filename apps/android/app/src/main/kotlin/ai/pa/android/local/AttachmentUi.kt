package ai.pa.android.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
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
            runCatching { LocalBitmapCache.load(AttachmentStore(context).originalFile(asset).absolutePath, 768) }.getOrNull()
        }
    }
    val ratio = remember(asset.width, asset.height, bitmap) {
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
        (w / h).coerceIn(0.62f, 1.75f)
    }
    Surface(
        modifier = Modifier
            .widthIn(min = 136.dp, max = 216.dp)
            .heightIn(min = 104.dp, max = 260.dp)
            .aspectRatio(ratio)
            .clickable(onClick = onOpen),
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFFE7EEF5),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        shadowElevation = 1.dp,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = "图片 ${asset.name}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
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
            runCatching { LocalBitmapCache.load(AttachmentStore(context).originalFile(asset).absolutePath, 420) }.getOrNull()
        }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFE7EEF5))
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
                        asset.kind == AttachmentKind.PDF -> "${asset.pageCount} 页 · 点击查看提取原文"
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
    val bitmap by produceState<Bitmap?>(initialValue = null, asset.id) {
        if(asset.isImage) value = withContext(Dispatchers.IO) {
            runCatching { decodeAttachmentBitmap(attachmentStore.originalFile(asset).absolutePath, 1800) }.getOrNull()
        }
    }
    val preview by produceState(initialValue = "", asset.id) {
        if(!asset.isImage) value = withContext(Dispatchers.IO) {
            runCatching { attachmentStore.previewText(asset) }.getOrElse { "原文读取失败：${it.message ?: "未知错误"}" }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(asset.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("${asset.kind.label} · ${asset.size} 字节", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                if(asset.isImage) {
                    bitmap?.let {
                        Image(bitmap = it.asImageBitmap(), contentDescription = "原始图片 ${asset.name}",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 430.dp), contentScale = ContentScale.Fit)
                        Text(asset.detail, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    } ?: Text("正在读取图片；若持续无法显示，请重新选择该图片。", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("以下为保存在手机上的提取文本，页码、行号或段落用于核对模型回答；不代表已上传全文。",
                        style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    SelectionContainer {
                        Text(preview.ifBlank { "正在读取提取文本…" }, style = MaterialTheme.typography.bodySmall)
                    }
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
                if(onFill != null && asset.kind == AttachmentKind.WORD) TextButton(onClick = onFill) { Text("填写此申请表") }
            }
        },
    )
}

private fun decodeAttachmentBitmap(path: String, maximum: Int): Bitmap? =
    LocalBitmapCache.load(path, maximum)
