package ai.pa.android.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AttachmentPickerDialog(
    existingCount: Int,
    onDismiss: () -> Unit,
    onImport: (List<AttachmentPickerItem>) -> Unit,
) {
    val context = LocalContext.current
    val repository = remember { AttachmentPickerRepository(context) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<AttachmentPickerItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    var trees by remember { mutableStateOf(repository.trees()) }
    var currentTree by remember { mutableStateOf<Uri?>(null) }
    val parentStack = remember { mutableStateListOf<String>() }
    val selected = remember { mutableStateMapOf<String, AttachmentPickerItem>() }
    var preview by remember { mutableStateOf<AttachmentPickerItem?>(null) }

    val photoPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if(grants.values.none { it }) message = "未授予照片读取权限；仍可使用最近附件、授权文件夹或系统选择。"
        reload++
    }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if(uri != null) {
            runCatching {
                repository.addTree(uri)
                trees = repository.trees()
                currentTree = uri
                parentStack.clear()
                tab = 2
                reload++
            }.onFailure { message = "文件夹授权失败：${it.message ?: "无法保留读取权限"}" }
        }
    }
    val systemLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if(uris.isNotEmpty()) onImport(uris.map { AttachmentPickerItem(it, "", "", 0, 0, false) })
    }

    LaunchedEffect(tab, reload, currentTree, parentStack.size) {
        loading = true
        value@ try {
            items = withContext(Dispatchers.IO) {
                when(tab) {
                    0 -> repository.recent()
                    1 -> repository.photos()
                    else -> currentTree?.let { repository.children(it, parentStack.lastOrNull() ?: android.provider.DocumentsContract.getTreeDocumentId(it)) }.orEmpty()
                }.filter { it.isDirectory || supportedPickerItem(it) }
            }
        } catch(e: Exception) {
            items = emptyList(); message = "内容读取失败：${e.message ?: "请检查授权后重试"}"
        } finally { loading = false }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = TodayPalette.Paper) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("选择照片或文件", style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink, fontWeight = FontWeight.Bold)
                        Text("最近内容、设备照片和授权文件夹统一查找", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text("最近") })
                    FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text("照片") })
                    FilterChip(selected = tab == 2, onClick = { tab = 2 }, label = { Text("文件") })
                }
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    singleLine = true, label = { Text("搜索名称") }, placeholder = { Text("在当前分类中筛选") },
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if(tab == 2) TextButton(onClick = { treeLauncher.launch(null) }) { Text("添加文件夹") }
                    TextButton(onClick = { systemLauncher.launch(ATTACHMENT_MIMES) }) { Text("从系统选择") }
                    if(currentTree != null && parentStack.isNotEmpty()) TextButton(onClick = { parentStack.removeLastOrNull(); reload++ }) { Text("上一级") }
                }
                message?.let {
                    Surface(color = TodayPalette.Danger.container, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                            TextButton(onClick = { message = null }) { Text("收起") }
                        }
                    }
                }
                val filtered = items.filter { query.isBlank() || it.name.contains(query, true) || it.source.contains(query, true) }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        loading -> Text("正在读取…", Modifier.align(Alignment.Center), color = TodayPalette.Muted)
                        tab == 1 && !repository.hasPhotoPermission() -> PickerEmpty("授权后可在此显示设备照片；不授权也能使用其他入口。", "授权照片") {
                            photoPermissions.launch(repository.photoPermissions())
                        }
                        tab == 2 && currentTree == null -> FolderHome(trees, repository, onOpen = {
                            currentTree = it; parentStack.clear(); query = ""; reload++
                        }, onAdd = { treeLauncher.launch(null) })
                        filtered.isEmpty() -> PickerEmpty(if(query.isBlank()) "此分类暂无可选内容" else "没有匹配“$query”的内容", "清除搜索") { query = "" }
                        tab == 1 -> LazyVerticalGrid(
                            columns = GridCells.Fixed(3), modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(filtered, key = { it.uri.toString() }) { item ->
                                val chosen = selected.containsKey(item.uri.toString())
                                Box(Modifier.aspectRatio(1f).combinedClickable(
                                    onClick = { togglePickerSelection(item, selected, existingCount) { message = it } },
                                    onLongClick = { preview = item },
                                )) {
                                    PickerUriImage(item.uri, item.name, Modifier.fillMaxSize(), crop = true)
                                    if(chosen) {
                                        Surface(color = TodayPalette.Primary, shape = RoundedCornerShape(50), modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                                            Text("✓", color = Color.White, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                                        }
                                    }
                                    Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                                        color = Color.White, modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
                                            .background(Color.Black.copy(alpha = 0.48f)).padding(5.dp))
                                }
                            }
                        }
                        else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(filtered, key = { it.uri.toString() }) { item ->
                                PickerFileRow(item, selected.containsKey(item.uri.toString()), onClick = {
                                    if(item.isDirectory) {
                                        parentStack += item.documentId; query = ""; reload++
                                    } else togglePickerSelection(item, selected, existingCount) { message = it }
                                }, onPreview = if(item.isImage) ({ preview = item }) else null)
                            }
                        }
                    }
                }
                Surface(color = TodayPalette.CardPure, shadowElevation = 8.dp) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        if(selected.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(selected.values.toList(), key = { it.uri.toString() }) { item ->
                                FilterChip(selected = true, onClick = { selected.remove(item.uri.toString()) }, label = { Text(item.name.take(18)) })
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("已选 ${selected.size} 项 · 每次最多 ${AttachmentLimits.TOTAL_PER_TURN} 项（含图片）", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                            Button(enabled = selected.isNotEmpty(), onClick = { onImport(selected.values.toList()) }) { Text("添加 ${selected.size} 项") }
                        }
                    }
                }
            }
        }
    }
    preview?.let { item -> PickerImagePreview(item) { preview = null } }
}

internal fun togglePickerSelection(
    item: AttachmentPickerItem,
    selected: MutableMap<String, AttachmentPickerItem>,
    existingCount: Int,
    onError: (String) -> Unit,
) {
    val key = item.uri.toString()
    if(selected.containsKey(key)) selected.remove(key)
    else if(existingCount + selected.size >= AttachmentLimits.TOTAL_PER_TURN) onError("每次最多选择 ${AttachmentLimits.TOTAL_PER_TURN} 个附件，请先移除已选内容")
    else selected[key] = item
}

@Composable
private fun FolderHome(
    trees: List<Uri>, repository: AttachmentPickerRepository,
    onOpen: (Uri) -> Unit, onAdd: () -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("选择已授权文件夹，或添加常用目录。授权后可一直在应用内逐层浏览。", color = TodayPalette.Muted, style = MaterialTheme.typography.bodyMedium) }
        items(trees, key = { it.toString() }) { tree ->
            Card(onClick = { onOpen(tree) }, colors = CardDefaults.cardColors(containerColor = TodayPalette.CardPure)) {
                Text(repository.treeLabel(tree), Modifier.padding(16.dp), color = TodayPalette.Ink)
            }
        }
        item { TextButton(onClick = onAdd) { Text("添加常用文件夹") } }
    }
}

@Composable
private fun PickerFileRow(item: AttachmentPickerItem, chosen: Boolean, onClick: () -> Unit, onPreview: (() -> Unit)?) {
    Card(
        onClick = onClick, colors = CardDefaults.cardColors(containerColor = if(chosen) TodayPalette.PrimaryContainer else TodayPalette.CardPure),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if(item.isImage) PickerUriImage(item.uri, item.name, Modifier.size(58.dp), crop = true)
            else Surface(shape = RoundedCornerShape(12.dp), color = TodayPalette.PrimaryContainer, modifier = Modifier.size(58.dp)) {
                Box(contentAlignment = Alignment.Center) { Text(if(item.isDirectory) "文件夹" else pickerType(item), color = TodayPalette.Primary, style = MaterialTheme.typography.labelMedium) }
            }
            Column(Modifier.weight(1f)) {
                Text(item.name, color = TodayPalette.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${item.source} · ${formatPickerSize(item.size)}${formatPickerDate(item.modified).let { if(it.isBlank()) "" else " · $it" }}",
                    style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
            }
            if(onPreview != null) TextButton(onClick = onPreview) { Text("预览") }
            else Text(if(chosen) "✓" else "", color = TodayPalette.Primary, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PickerEmpty(text: String, action: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(text, color = TodayPalette.Muted, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp)); TextButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun PickerUriImage(uri: Uri, name: String, modifier: Modifier, crop: Boolean) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, uri) { value = withContext(Dispatchers.IO) { decodePickerBitmap(context, uri.toString(), 420) } }
    Surface(modifier = modifier, color = TodayPalette.PrimaryContainer) {
        if(bitmap != null) Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = "预览 $name",
            modifier = Modifier.fillMaxSize(), contentScale = if(crop) ContentScale.Crop else ContentScale.Fit)
        else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("图片", color = TodayPalette.Primary) }
    }
}

@Composable
private fun PickerImagePreview(item: AttachmentPickerItem, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, item.uri) { value = withContext(Dispatchers.IO) { decodePickerBitmap(context, item.uri.toString(), 1800) } }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().clickable(onClick = onDismiss), color = Color.Black.copy(alpha = 0.94f)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if(bitmap != null) Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = "原始图片 ${item.name}", modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
                else Text("正在读取图片…", color = Color.White)
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.TopEnd).padding(20.dp)) { Text("关闭预览", color = Color.White) }
            }
        }
    }
}

private fun decodePickerBitmap(context: android.content.Context, uriValue: String, maximum: Int): Bitmap? = runCatching {
    val resolver = context.applicationContext.contentResolver
    val uri = Uri.parse(uriValue)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if(bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = 1
        while(bounds.outWidth / inSampleSize > maximum || bounds.outHeight / inSampleSize > maximum) inSampleSize *= 2
    }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
}.getOrNull()

private fun supportedPickerItem(item: AttachmentPickerItem): Boolean = DocumentFormatSupport.isSupportedName(item.name, item.mime)

private fun pickerType(item: AttachmentPickerItem) = DocumentFormatSupport.badge(item.name)

private fun formatPickerSize(bytes: Long): String = when {
    bytes <= 0 -> "大小未知"; bytes < 1024 -> "$bytes B"; bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024.0)
}

private fun formatPickerDate(value: Long): String = if(value <= 0) "" else SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(value))

private const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
private const val XLSX_PICKER_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
private const val PPTX_PICKER_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
private val ATTACHMENT_MIMES = arrayOf(
    "image/*", "application/pdf", "text/*", DOCX_MIME, XLSX_PICKER_MIME, PPTX_PICKER_MIME,
    "application/vnd.ms-excel", "application/zip", "application/x-zip-compressed", "application/epub+zip",
    "application/json", "application/xml", "application/rtf", "application/x-yaml", "application/octet-stream",
)
