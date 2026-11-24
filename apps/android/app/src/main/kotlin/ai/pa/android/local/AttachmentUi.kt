package ai.pa.android.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

private fun decodeAttachmentBitmap(path: String, maximum: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if(bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = 1
        while(bounds.outWidth / inSampleSize > maximum || bounds.outHeight / inSampleSize > maximum) inSampleSize *= 2
    }
    return BitmapFactory.decodeFile(path, options)
}
