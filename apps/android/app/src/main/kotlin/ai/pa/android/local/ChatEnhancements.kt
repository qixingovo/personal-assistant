package ai.pa.android.local

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/** #1 System Share Target payload extracted from ACTION_SEND / ACTION_SEND_MULTIPLE. */
internal data class IncomingSharePayload(
    val text: String = "",
    val uris: List<Uri> = emptyList(),
) {
    val isNotEmpty: Boolean get() = text.isNotBlank() || uris.isNotEmpty()
}

internal object ShareIntentExtractor {
    fun extract(intent: Intent?): IncomingSharePayload? {
        if (intent == null) return null
        val action = intent.action ?: return null
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()
        val extraText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
        val text = listOf(subject, extraText).filter { it.isNotBlank() }.distinct().joinToString("\n")
        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (single != null) uris += single
        } else {
            @Suppress("DEPRECATION")
            val multi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (multi != null) uris.addAll(multi)
        }
        val payload = IncomingSharePayload(text = text, uris = uris.distinct())
        return payload.takeIf { it.isNotEmpty }
    }
}

/** #3 Native Android speech-to-text intent helper (zero external SDK / key required). */
internal object VoiceSpeechHelper {
    fun buildIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.CHINA.toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出你的需求…")
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }

    fun isAvailable(context: Context): Boolean =
        runCatching { buildIntent().resolveActivity(context.packageManager) != null }.getOrDefault(false)

    fun extractTranscript(data: Intent?): String =
        data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
}

/** #5 Interactive HTML block detector & sandboxed WebView previewer. */
internal object HtmlBlockExtractor {
    private val FENCE_RE = Regex("```html\\s*\\r?\\n([\\s\\S]*?)\\r?\\n```", RegexOption.IGNORE_CASE)

    fun extractHtml(text: String): String? {
        val fenced = FENCE_RE.find(text)?.groupValues?.getOrNull(1)?.trim()
        if (!fenced.isNullOrBlank() && fenced.length >= 24) return fenced
        val trimmed = text.trim()
        if (trimmed.startsWith("<!doctype html", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) {
            return trimmed
        }
        return null
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun HtmlPreviewDialog(
    html: String,
    onSaveToAssistantFolder: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            color = TodayPalette.CardPure,
            modifier = Modifier.fillMaxSize().systemBarsPadding(),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onDismiss) { Text("‹ 关闭") }
                    Text("交互页面预览", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    TextButton(onClick = { onSaveToAssistantFolder(html) }) { Text("保存 HTML") }
                }
                HorizontalDivider(color = TodayPalette.BorderSoft)
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            loadDataWithBaseURL("https://local.pa.preview/", html, "text/html", "UTF-8", null)
                        }
                    },
                    update = { web ->
                        web.loadDataWithBaseURL("https://local.pa.preview/", html, "text/html", "UTF-8", null)
                    },
                )
            }
        }
    }
}

/** #6 Contextual next-step follow-up suggestion chips (zero extra tokens/latency). */
internal object FollowUpSuggester {
    fun suggest(replyText: String): List<String> {
        val t = replyText.trim()
        if (t.length < 18) return emptyList()
        return when {
            Regex("取件码|快递|包裹|驿站").containsMatchIn(t) ->
                listOf("只看今天新到的快递", "帮我记一条取快递待办")
            Regex("邮件|发件人|收件箱|网易邮箱").containsMatchIn(t) ->
                listOf("帮我读一下最相关那封邮件的正文", "把需要跟进的事项记成待办")
            Regex("步数|睡眠|心率|健康").containsMatchIn(t) ->
                listOf("给我一份本周作息改善建议", "对比最近几天的运动趋势")
            Regex("代码|函数|报错|bug|python|kotlin|html", RegexOption.IGNORE_CASE).containsMatchIn(t) ->
                listOf("给我一个可直接运行的完整示例", "帮我梳理潜在边界问题")
            Regex("待办|日程|安排|计划|闹钟").containsMatchIn(t) ->
                listOf("帮我按优先级排个顺序", "检查一下和系统日历有没有冲突")
            Regex("论文|报告|总结|要点|大纲").containsMatchIn(t) ->
                listOf("提炼成 3 条核心结论", "转成结构化表格输出")
            else ->
                listOf("展开说说具体步骤", "精简成 3 条要点")
        }
    }
}

@Composable
internal fun FollowUpChipsBar(
    suggestions: List<String>,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    if (suggestions.isEmpty()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        suggestions.forEach { text ->
            Surface(
                color = TodayPalette.CardPure.copy(alpha = 0.92f),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, TodayPalette.Primary.copy(alpha = 0.25f)),
                modifier = Modifier.clickable(enabled = enabled) { onPick(text) },
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.labelMedium,
                    color = TodayPalette.Primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** #4 Chat Media & Files Gallery with WeChat-style 3-column photo grid + document cards. */
internal data class GalleryEntry(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val source: String,
    val sizeLabel: String,
    val localPath: String = "",
    val asset: AttachmentAsset? = null,
    val assistantFile: AssistantFileRecord? = null,
)

@Composable
internal fun ChatGalleryScreen(
    events: List<JsonObject>,
    assistantFiles: List<AssistantFileRecord>,
    onOpenAttachment: (AttachmentAsset) -> Unit,
    onOpenAssistantFile: (AssistantFileRecord) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val attachmentStore = remember(context) { AttachmentStore(context) }
    var filter by remember { mutableIntStateOf(0) } // 0=全部 1=图片 2=文档
    var fullImageEntry by remember { mutableStateOf<GalleryEntry?>(null) }

    val allEntries = remember(events, assistantFiles) {
        val fromChat = events.asReversed().flatMap { ev ->
            AttachmentAsset.fromEvent(ev).map { a ->
                GalleryEntry(
                    id = "att:${a.id}",
                    name = a.name,
                    isImage = a.isImage,
                    source = "对话",
                    sizeLabel = PhoneFilesConnector.formatSize(a.size),
                    localPath = runCatching { attachmentStore.originalFile(a).absolutePath }.getOrDefault(""),
                    asset = a,
                )
            }
        }.distinctBy { it.id }
        val fromFolder = assistantFiles.map { f ->
            val img = f.mimeType.startsWith("image/") || f.name.lowercase().let {
                it.endsWith(".png") || it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".webp")
            }
            GalleryEntry(
                id = "af:${f.name}",
                name = f.name,
                isImage = img,
                source = f.source,
                sizeLabel = PhoneFilesConnector.formatSize(f.sizeBytes),
                localPath = f.file.absolutePath,
                assistantFile = f,
            )
        }
        fromChat + fromFolder
    }
    val imageEntries = remember(allEntries) { allEntries.filter { it.isImage } }
    val docEntries = remember(allEntries) { allEntries.filterNot { it.isImage } }

    fullImageEntry?.let { entry ->
        val fullBmp by produceState<Bitmap?>(initialValue = null, entry.localPath) {
            value = withContext(Dispatchers.IO) { LocalBitmapCache.load(entry.localPath, 1800) }
        }
        Dialog(
            onDismissRequest = { fullImageEntry = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .systemBarsPadding(),
            ) {
                if (fullBmp != null) {
                    Image(
                        bitmap = fullBmp!!.asImageBitmap(),
                        contentDescription = entry.name,
                        modifier = Modifier.fillMaxSize().clickable { fullImageEntry = null },
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text("无法加载图片", color = Color.White, modifier = Modifier.align(Alignment.Center))
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(entry.name, color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (entry.asset != null) {
                        TextButton(onClick = { val a = entry.asset; fullImageEntry = null; onOpenAttachment(a) }) {
                            Text("详情/操作", color = Color(0xFF9ED0FF))
                        }
                    } else if (entry.assistantFile != null) {
                        TextButton(onClick = { val f = entry.assistantFile; fullImageEntry = null; onOpenAssistantFile(f) }) {
                            Text("外部打开", color = Color(0xFF9ED0FF))
                        }
                    }
                    TextButton(onClick = { fullImageEntry = null }) { Text("关闭", color = Color.White) }
                }
            }
        }
    }

    BackHandler(onBack = onBack)
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
            Text("媒体与文件画廊", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
            listOf("全部 (${allEntries.size})", "图片 (${imageEntries.size})", "文档 (${docEntries.size})").forEachIndexed { idx, label ->
                FilterChip(
                    selected = filter == idx,
                    onClick = { filter = idx },
                    label = { Text(label) },
                )
            }
        }

        val showImages = (filter == 0 || filter == 1) && imageEntries.isNotEmpty()
        val showDocs = (filter == 0 || filter == 2) && docEntries.isNotEmpty()

        if (!showImages && !showDocs) {
            Surface(
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            ) {
                Text("暂无相关图片或文件记录。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted, modifier = Modifier.padding(16.dp))
            }
        } else {
            if (showImages) {
                if (filter == 0) {
                    Text("照片（${imageEntries.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted, modifier = Modifier.padding(horizontal = 4.dp))
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    imageEntries.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            row.forEach { entry ->
                                GalleryPhotoGridCell(
                                    entry = entry,
                                    onClick = { fullImageEntry = entry },
                                    modifier = Modifier.weight(1f).aspectRatio(1f),
                                )
                            }
                            repeat(3 - row.size) {
                                Box(Modifier.weight(1f).aspectRatio(1f))
                            }
                        }
                    }
                }
            }
            if (showDocs) {
                if (filter == 0) {
                    Text("文档与文件（${docEntries.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
                }
                docEntries.forEach { entry ->
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).clickable {
                            entry.asset?.let(onOpenAttachment) ?: entry.assistantFile?.let(onOpenAssistantFile)
                        },
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("📄", fontSize = 18.sp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(entry.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${entry.source} · ${entry.sizeLabel}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                            }
                            Text("查看 ›", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun GalleryPhotoGridCell(entry: GalleryEntry, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val bmp by produceState<Bitmap?>(initialValue = null, entry.localPath) {
        value = withContext(Dispatchers.IO) { LocalBitmapCache.load(entry.localPath, 380) }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xFFE4ECF4))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp!!.asImageBitmap(),
                contentDescription = entry.name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text("🖼", fontSize = 20.sp)
        }
        Surface(
            color = Color.Black.copy(alpha = 0.42f),
            shape = RoundedCornerShape(4.dp),
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
        ) {
            Text(
                entry.source.take(4),
                color = Color.White,
                fontSize = 9.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}
