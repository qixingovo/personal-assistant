package ai.pa.android.local

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val todaySearchLimit = 500
private val todaySearchTabs = listOf("消息", "文件", "链接", "图片")
private val todaySearchPlaceholders = listOf("搜索消息", "搜索文件", "搜索链接", "搜索图片")
// Plain HTTP(S) text only: neither Android intent URIs nor Markdown actions are interpreted.
private val todaySearchUrlPattern = Regex("https?://[^\\s<>\"'`\\[\\]{}（）【】]+", RegexOption.IGNORE_CASE)
private val markdownLinkPattern = Regex("\\[([^\\]\\n]{1,120})]\\((https?://[^\\s)\\n]+)\\)", RegexOption.IGNORE_CASE)

internal sealed interface TodaySearchHit {
    data class Message(val index: Int, val role: String, val excerpt: String) : TodaySearchHit
    data class Document(val document: LibraryDocument) : TodaySearchHit
    data class Link(val url: String, val source: String) : TodaySearchHit
}

internal enum class SearchSenderFilter { ALL, USER, ASSISTANT }

internal data class RichLinkEntry(
    val url: String,
    val title: String,
    val host: String,
    val senderLabel: String,
    val isFromUser: Boolean,
    val dateLabel: String,
)

internal data class RichFileEntry(
    val id: String,
    val name: String,
    val extBadge: String,
    val subtitle: String,
    val sizeLabel: String,
    val dateLabel: String,
    val isFromUser: Boolean,
    val asset: AttachmentAsset? = null,
    val assistantFile: AssistantFileRecord? = null,
    val libraryDoc: LibraryDocument? = null,
    val matchLocator: String = "",
    val matchSnippet: String = "",
)

internal data class RichPhotoEntry(
    val id: String,
    val name: String,
    val caption: String,
    val localPath: String,
    val mimeType: String,
    val isFromUser: Boolean,
    val asset: AttachmentAsset? = null,
    val assistantFile: AssistantFileRecord? = null,
)

internal fun todaySearchExcerpt(text: String, query: String): String {
    if (query.isBlank()) return text.replace('\n', ' ').trim().take(120)
    val match = text.indexOf(query, ignoreCase = true).coerceAtLeast(0)
    val start = (match - 64).coerceAtLeast(0)
    val end = (start + 260).coerceAtMost(text.length)
    return (if (start > 0) "…" else "") + text.substring(start, end) +
        (if (end < text.length) "…" else "")
}

internal fun todaySearchWebUri(url: String): Uri? {
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
    return uri.takeIf {
        (it.scheme.equals("http", ignoreCase = true) || it.scheme.equals("https", ignoreCase = true)) &&
            it.isHierarchical && !it.host.isNullOrBlank()
    }
}

private fun formatShortDate(raw: String): String {
    val clean = raw.trim()
    if (clean.isBlank()) return ""
    runCatching {
        val zdt = Instant.parse(clean).atZone(ZoneId.systemDefault())
        return zdt.format(DateTimeFormatter.ofPattern("MM/dd"))
    }
    Regex("(\\d{2})-(\\d{2})").find(clean)?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
    return ""
}

private fun formatMillisShortDate(millis: Long): String {
    if (millis <= 0L) return ""
    return runCatching {
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MM/dd"))
    }.getOrDefault("")
}

private fun fileExtensionBadge(name: String, mime: String = ""): String {
    val ext = name.substringAfterLast('.', "").uppercase()
    if (ext.isNotBlank() && ext.length <= 5 && ext != name.uppercase()) return ext
    return when {
        mime.contains("html", true) -> "HTML"
        mime.contains("pdf", true) -> "PDF"
        mime.contains("word", true) -> "DOCX"
        mime.contains("sheet", true) -> "XLSX"
        mime.contains("markdown", true) -> "MD"
        mime.contains("text", true) -> "TXT"
        else -> "FILE"
    }
}

private fun fileBadgeColor(badge: String): Color = when (badge) {
    "DOC", "DOCX" -> Color(0xFF1D74F5)
    "HTML", "HTM" -> Color(0xFF148DFB)
    "PDF" -> Color(0xFFE0483E)
    "XLS", "XLSX", "CSV" -> Color(0xFF28965A)
    "PPT", "PPTX" -> Color(0xFFE86A2C)
    "MD", "TXT", "JSON" -> Color(0xFF5A6EE0)
    "ZIP", "RAR", "7Z" -> Color(0xFFD68910)
    else -> Color(0xFF5D6D82)
}

internal fun todaySearchLinks(
    events: List<JsonObject>,
    documents: List<LibraryDocument>,
    query: String,
): List<TodaySearchHit> {
    // Lazy extraction and deduplication stop after one extra result, used for the limit notice.
    val sources = sequence {
        events.forEachIndexed { index, event ->
            when (event.str("type")) {
                "user" -> yield("对话 · 你 · 第 ${index + 1} 条记录" to event.str("content"))
                "reply" -> yield("对话 · 助理 · 第 ${index + 1} 条记录" to event.str("content"))
            }
        }
        documents.forEach { yield("文件摘要 · ${it.path}" to it.summary) }
    }
    return sources.flatMap { (source, text) ->
        todaySearchUrlPattern.findAll(text).mapNotNull { match ->
            val url = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', '。', '，', '；', '！', '？', '、', '”', '’')
            if (todaySearchWebUri(url) != null &&
                (url.contains(query, ignoreCase = true) || source.contains(query, ignoreCase = true))
            ) {
                TodaySearchHit.Link(url, source)
            } else null
        }
    }.distinctBy { it.url }.take(todaySearchLimit + 1).toList()
}

internal fun todaySearchHits(events: List<JsonObject>, documents: List<LibraryDocument>, query: String, category: Int): List<TodaySearchHit> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return when (category) {
        0 -> events.asSequence().withIndex().filter { (_, event) ->
            event.str("type") in setOf("user", "reply") && event.str("content").contains(needle, ignoreCase = true)
        }.take(todaySearchLimit + 1).map { (index, event) ->
            TodaySearchHit.Message(index, if (event.str("type") == "user") "你" else "助理", todaySearchExcerpt(event.str("content"), needle))
        }.toList()
        1 -> documents.asSequence().filter {
            it.title.contains(needle, true) ||
                it.path.contains(needle, true) ||
                it.summary.contains(needle, true) ||
                it.searchableText.contains(needle, true)
        }.take(todaySearchLimit + 1).map { TodaySearchHit.Document(it) }.toList()
        2 -> todaySearchLinks(events, documents, needle)
        else -> emptyList()
    }
}

internal fun todaySearchRichLinks(
    events: List<JsonObject>,
    documents: List<LibraryDocument>,
    agentName: String,
    senderFilter: SearchSenderFilter,
    query: String,
): List<RichLinkEntry> {
    val needle = query.trim()
    val seen = linkedSetOf<String>()
    val out = mutableListOf<RichLinkEntry>()
    val cleanAgent = agentName.ifBlank { "个人助理" }

    fun push(urlRaw: String, titleHint: String, isUser: Boolean, sender: String, date: String) {
        val url = urlRaw.trim().trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '。', '，', '；', '！', '？', '、', '”', '’')
        val uri = todaySearchWebUri(url) ?: return
        val host = uri.host.orEmpty().removePrefix("www.")
        if (host.isBlank()) return
        if (!seen.add(url)) return
        val matchesSender = when (senderFilter) {
            SearchSenderFilter.ALL -> true
            SearchSenderFilter.USER -> isUser
            SearchSenderFilter.ASSISTANT -> !isUser
        }
        if (!matchesSender) return
        val finalTitle = titleHint.trim().ifBlank { host }
        if (needle.isNotBlank() &&
            !finalTitle.contains(needle, true) &&
            !url.contains(needle, true) &&
            !host.contains(needle, true)
        ) return
        out += RichLinkEntry(
            url = url,
            title = finalTitle,
            host = host,
            senderLabel = sender,
            isFromUser = isUser,
            dateLabel = date,
        )
    }

    // Walk newest-first so most recent links appear at the top.
    events.asReversed().forEach { ev ->
        val type = ev.str("type")
        if (type != "user" && type != "reply") return@forEach
        val isUser = type == "user"
        val sender = if (isUser) "我" else cleanAgent
        val date = formatShortDate(ev.str("created_at").ifBlank { ev.str("timestamp") })
        val content = ev.str("content")
        val parsedWeb = if (!isUser) DeepSeekWebTools.splitSourcesFooter(content) else null
        parsedWeb?.sources?.forEach { src ->
            push(src.url, src.title, isUser = false, sender = sender, date = date)
        }
        markdownLinkPattern.findAll(content).forEach { m ->
            push(m.groupValues[2], m.groupValues[1], isUser = isUser, sender = sender, date = date)
        }
        todaySearchUrlPattern.findAll(content).forEach { m ->
            push(m.value, "", isUser = isUser, sender = sender, date = date)
        }
    }
    if (senderFilter != SearchSenderFilter.USER) {
        documents.forEach { doc ->
            markdownLinkPattern.findAll(doc.summary).forEach { m ->
                push(m.groupValues[2], m.groupValues[1], isUser = false, sender = doc.title, date = "")
            }
            todaySearchUrlPattern.findAll(doc.summary).forEach { m ->
                push(m.value, doc.title, isUser = false, sender = doc.path, date = "")
            }
        }
    }
    return out.take(todaySearchLimit)
}

internal fun todaySearchCollectFiles(
    events: List<JsonObject>,
    assistantFiles: List<AssistantFileRecord>,
    documents: List<LibraryDocument>,
    agentName: String,
    senderFilter: SearchSenderFilter,
    query: String,
    kbAssets: List<AttachmentAsset> = emptyList(),
    fullTextSnippets: Map<String, KbSearchSnippet> = emptyMap(),
): List<RichFileEntry> {
    val needle = query.trim()
    val cleanAgent = agentName.ifBlank { "个人助理" }
    val out = mutableListOf<RichFileEntry>()
    val seenIds = linkedSetOf<String>()

    events.asReversed().forEach { ev ->
        val isUser = ev.str("type") == "user"
        val evDate = formatShortDate(ev.str("created_at").ifBlank { ev.str("timestamp") })
        AttachmentAsset.fromEvent(ev).filterNot { it.isImage }.forEach { asset ->
            if (!seenIds.add("att:${asset.id}")) return@forEach
            val sender = if (isUser) "我" else cleanAgent
            val badge = fileExtensionBadge(asset.name, asset.mime)
            val date = formatShortDate(asset.importedAt).ifBlank { evDate }
            val hit = fullTextSnippets["att:${asset.id}"]
            out += RichFileEntry(
                id = "att:${asset.id}",
                name = asset.name,
                extBadge = badge,
                subtitle = "$sender · ${asset.mime.ifBlank { asset.kind.label }}",
                sizeLabel = PhoneFilesConnector.formatSize(asset.size),
                dateLabel = date,
                isFromUser = isUser,
                asset = asset,
                matchLocator = hit?.locator.orEmpty(),
                matchSnippet = hit?.excerpt.orEmpty(),
            )
        }
    }

    kbAssets.filterNot { it.isImage }.forEach { asset ->
        if (!seenIds.add("att:${asset.id}")) return@forEach
        val hit = fullTextSnippets["att:${asset.id}"]
        out += RichFileEntry(
            id = "att:${asset.id}",
            name = asset.name,
            extBadge = fileExtensionBadge(asset.name, asset.mime),
            subtitle = "文档与题库库 · ${asset.kind.label}",
            sizeLabel = PhoneFilesConnector.formatSize(asset.size),
            dateLabel = formatShortDate(asset.importedAt),
            isFromUser = true,
            asset = asset,
            matchLocator = hit?.locator.orEmpty(),
            matchSnippet = hit?.excerpt.orEmpty(),
        )
    }

    assistantFiles.forEach { rec ->
        val isImg = rec.mimeType.startsWith("image/", true) || rec.name.lowercase().let {
            it.endsWith(".png") || it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".webp") || it.endsWith(".gif")
        }
        if (isImg) return@forEach
        if (!seenIds.add("af:${rec.name}")) return@forEach
        val isUserFile = rec.source.contains("电脑") || rec.source.contains("微信") || rec.source.contains("本机")
        val badge = fileExtensionBadge(rec.name, rec.mimeType)
        val sender = if (isUserFile) rec.source else cleanAgent
        val hit = fullTextSnippets["af:${rec.name}"]
        out += RichFileEntry(
            id = "af:${rec.name}",
            name = rec.name,
            extBadge = badge,
            subtitle = "$sender · ${rec.mimeType}",
            sizeLabel = PhoneFilesConnector.formatSize(rec.sizeBytes),
            dateLabel = formatMillisShortDate(rec.lastModified),
            isFromUser = isUserFile,
            assistantFile = rec,
            matchLocator = hit?.locator.orEmpty(),
            matchSnippet = hit?.excerpt.orEmpty(),
        )
    }

    documents.forEach { doc ->
        if (!seenIds.add("doc:${doc.path}")) return@forEach
        val hit = fullTextSnippets["doc:${doc.path}"]
        out += RichFileEntry(
            id = "doc:${doc.path}",
            name = doc.title.ifBlank { doc.path },
            extBadge = "MD",
            subtitle = "知识资料 · ${doc.path}",
            sizeLabel = PhoneFilesConnector.formatSize(doc.size),
            dateLabel = "",
            isFromUser = false,
            libraryDoc = doc,
            matchLocator = hit?.locator.orEmpty(),
            matchSnippet = hit?.excerpt.orEmpty(),
        )
    }

    val filtered = out.filter { entry ->
        val senderOk = when (senderFilter) {
            SearchSenderFilter.ALL -> true
            SearchSenderFilter.USER -> entry.isFromUser
            SearchSenderFilter.ASSISTANT -> !entry.isFromUser
        }
        val queryOk = needle.isBlank() ||
            entry.name.contains(needle, true) ||
            entry.subtitle.contains(needle, true) ||
            entry.extBadge.contains(needle, true) ||
            entry.matchSnippet.isNotBlank() ||
            (entry.libraryDoc?.summary?.contains(needle, true) == true)
        senderOk && queryOk
    }
    val ordered = if (needle.isBlank()) filtered
    else filtered.sortedByDescending { entry ->
        val nameBonus = if (entry.name.contains(needle, true)) 250 else 0
        val hitScore = fullTextSnippets[entry.id]?.score ?: 0
        nameBonus + hitScore
    }
    return ordered.take(todaySearchLimit)
}

internal fun todaySearchCollectPhotos(
    events: List<JsonObject>,
    assistantFiles: List<AssistantFileRecord>,
    resolveAssetPath: (AttachmentAsset) -> String,
    senderFilter: SearchSenderFilter,
    query: String,
): List<RichPhotoEntry> {
    val needle = query.trim()
    val out = mutableListOf<RichPhotoEntry>()
    val seen = linkedSetOf<String>()

    events.asReversed().forEach { ev ->
        val isUser = ev.str("type") == "user"
        val caption = ev.str("content")
        AttachmentAsset.fromEvent(ev).filter { it.isImage }.forEach { asset ->
            if (!seen.add("att:${asset.id}")) return@forEach
            out += RichPhotoEntry(
                id = "att:${asset.id}",
                name = asset.name,
                caption = caption,
                localPath = runCatching { resolveAssetPath(asset) }.getOrDefault(""),
                mimeType = asset.mime.ifBlank { "image/jpeg" },
                isFromUser = isUser,
                asset = asset,
            )
        }
    }

    assistantFiles.forEach { rec ->
        val isImg = rec.mimeType.startsWith("image/", true) || rec.name.lowercase().let {
            it.endsWith(".png") || it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".webp") || it.endsWith(".gif")
        }
        if (!isImg) return@forEach
        if (!seen.add("af:${rec.name}")) return@forEach
        val isUserFile = rec.source.contains("电脑") || rec.source.contains("微信") || rec.source.contains("本机")
        out += RichPhotoEntry(
            id = "af:${rec.name}",
            name = rec.name,
            caption = "${rec.source} ${rec.note}",
            localPath = rec.file.absolutePath,
            mimeType = rec.mimeType.ifBlank { "image/jpeg" },
            isFromUser = isUserFile,
            assistantFile = rec,
        )
    }

    return out.filter { entry ->
        val senderOk = when (senderFilter) {
            SearchSenderFilter.ALL -> true
            SearchSenderFilter.USER -> entry.isFromUser
            SearchSenderFilter.ASSISTANT -> !entry.isFromUser
        }
        val queryOk = needle.isBlank() ||
            entry.name.contains(needle, true) ||
            entry.caption.contains(needle, true)
        senderOk && queryOk
    }.take(todaySearchLimit)
}

/**
 * Unified Search & Media/Files/Links/Photos Hub:
 * - Bottom thumb-zone 4-tab bar (消息 / 文件 / 链接 / 图片) + pill search box + circular × close button.
 * - Top section label + source filter dropdown (全部 / 来自 我 / 来自 <助理名>).
 * - Files, Links, and 3-column Photos grid browse immediately even when query is empty, and filter live as you type.
 */
@Composable
internal fun TodaySearchPage(
    m: LocalViewModel,
    onClose: () -> Unit,
    onFile: (String) -> Unit,
    onMessage: (Int) -> Unit,
    onOpenAttachment: ((AttachmentAsset) -> Unit)? = null,
    onPreviewHtml: ((String) -> Unit)? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableIntStateOf(0) }
    var senderFilterIdx by rememberSaveable { mutableIntStateOf(0) }
    var filterMenuOpen by remember { mutableStateOf(false) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    var openError by remember { mutableStateOf<String?>(null) }
    var fullPhoto by remember { mutableStateOf<RichPhotoEntry?>(null) }

    val context = LocalContext.current
    val attachmentStore = remember(context) { AttachmentStore(context) }
    val kb = remember(context) { DocumentKnowledgeBase(context) }
    val kbVersion by DocumentKbBus.version.collectAsState()
    val agentName = m.agentProfile.name.ifBlank { "个人助理" }
    val senderFilter = SearchSenderFilter.entries[senderFilterIdx.coerceIn(0, 2)]

    LaunchedEffect(Unit) { m.refreshAssistantFiles() }

    val events = remember(m.data) { m.data.rows("events") }
    val documents = m.libraryDocuments
    val assistantFiles = m.assistantFiles
    val needle = query.trim()

    val kbAssets by produceState<List<AttachmentAsset>>(emptyList(), kbVersion) {
        value = withContext(Dispatchers.IO) { kb.listIndexedDocs().map { it.asset } }
    }
    val fullTextSnippets by produceState<Map<String, KbSearchSnippet>>(emptyMap(), needle, kbVersion, assistantFiles.size, documents.size) {
        value = if (needle.isEmpty()) emptyMap()
        else withContext(Dispatchers.IO) { kb.searchFilesFullText(needle, assistantFiles, documents) }
    }

    val messageHits = remember(events, needle, senderFilter) {
        val raw = events.asSequence().withIndex().filter { (_, ev) ->
            val t = ev.str("type")
            val roleOk = when (senderFilter) {
                SearchSenderFilter.ALL -> t == "user" || t == "reply"
                SearchSenderFilter.USER -> t == "user"
                SearchSenderFilter.ASSISTANT -> t == "reply"
            }
            roleOk && ev.str("content").isNotBlank() && (needle.isBlank() || ev.str("content").contains(needle, true))
        }.toList().asReversed()
        raw.take(if (needle.isBlank()) 40 else todaySearchLimit).map { (idx, ev) ->
            Triple(
                idx,
                if (ev.str("type") == "user") "我" else agentName,
                todaySearchExcerpt(ev.str("content"), needle) to formatShortDate(ev.str("created_at").ifBlank { ev.str("timestamp") }),
            )
        }
    }

    val fileEntries = remember(events, assistantFiles, documents, agentName, senderFilter, needle, kbAssets, fullTextSnippets) {
        todaySearchCollectFiles(events, assistantFiles, documents, agentName, senderFilter, needle, kbAssets, fullTextSnippets)
    }

    val linkEntries = remember(events, documents, agentName, senderFilter, needle) {
        todaySearchRichLinks(events, documents, agentName, senderFilter, needle)
    }

    val photoEntries = remember(events, assistantFiles, senderFilter, needle) {
        todaySearchCollectPhotos(
            events = events,
            assistantFiles = assistantFiles,
            resolveAssetPath = { attachmentStore.originalFile(it).absolutePath },
            senderFilter = senderFilter,
            query = needle,
        )
    }

    val listState = rememberLazyListState()
    LaunchedEffect(needle, category, senderFilterIdx) { listState.scrollToItem(0) }
    BackHandler(onBack = onClose)

    fullPhoto?.let { photo ->
        ImmersiveImageViewerDialog(
            imagePath = photo.localPath,
            displayName = photo.name,
            mimeType = photo.mimeType,
            onDismiss = { fullPhoto = null },
            onExtract = photo.asset?.let { a -> { fullPhoto = null; m.extractPersonal(a); onClose() } },
        )
    }

    Column(Modifier.fillMaxSize().background(Color(0xFFF6F7F9))) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                todaySearchTabs[category],
                fontSize = 14.sp,
                color = TodayPalette.Muted,
                fontWeight = FontWeight.Medium,
            )
            Box {
                val filterLabel = when (senderFilter) {
                    SearchSenderFilter.ALL -> "全部"
                    SearchSenderFilter.USER -> "来自 我"
                    SearchSenderFilter.ASSISTANT -> "来自 $agentName"
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { filterMenuOpen = true }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        Icons.Filled.KeyboardArrowDown,
                        contentDescription = "切换来源筛选",
                        tint = TodayPalette.InkSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(filterLabel, fontSize = 14.sp, color = TodayPalette.Ink, fontWeight = FontWeight.Medium)
                }
                DropdownMenu(expanded = filterMenuOpen, onDismissRequest = { filterMenuOpen = false }) {
                    DropdownMenuItem(text = { Text("全部") }, onClick = { senderFilterIdx = 0; filterMenuOpen = false })
                    DropdownMenuItem(text = { Text("来自 我") }, onClick = { senderFilterIdx = 1; filterMenuOpen = false })
                    DropdownMenuItem(text = { Text("来自 $agentName") }, onClick = { senderFilterIdx = 2; filterMenuOpen = false })
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(
                start = if (category == 3) 0.dp else 16.dp,
                end = if (category == 3) 0.dp else 16.dp,
                bottom = 14.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(if (category == 3) 3.dp else 4.dp),
        ) {
            when (category) {
                0 -> {
                    if (messageHits.isEmpty()) {
                        item { TodaySearchEmpty(if (needle.isBlank()) "暂无对话消息" else "没有找到匹配「$needle」的消息") }
                    } else {
                        items(messageHits, key = { "msg:${it.first}" }) { (idx, role, pair) ->
                            val (excerpt, dateLabel) = pair
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onMessage(idx) }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(role, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Primary)
                                    if (dateLabel.isNotBlank()) Text(dateLabel, fontSize = 12.sp, color = TodayPalette.Muted)
                                }
                                Text(excerpt, fontSize = 14.5.sp, color = TodayPalette.Ink, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            HorizontalDivider(color = TodayPalette.BorderSoft.copy(alpha = 0.65f))
                        }
                    }
                }
                1 -> {
                    if (fileEntries.isEmpty()) {
                        item { TodaySearchEmpty(if (needle.isBlank()) "暂无文件记录" else "没有找到匹配「$needle」的文件") }
                    } else {
                        items(fileEntries, key = { it.id }) { entry ->
                            SearchFileRow(
                                entry = entry,
                                onClick = {
                                    when {
                                        entry.asset != null -> onOpenAttachment?.invoke(entry.asset)
                                        entry.assistantFile != null -> {
                                            val rec = entry.assistantFile
                                            if (entry.extBadge in setOf("HTML", "HTM") && onPreviewHtml != null) {
                                                val html = runCatching { rec.file.readText(Charsets.UTF_8) }.getOrNull()
                                                if (!html.isNullOrBlank()) {
                                                    onPreviewHtml(html)
                                                } else {
                                                    AssistantFilesManager.openWithSystemApp(context, rec)
                                                }
                                            } else if (!AssistantFilesManager.openWithSystemApp(context, rec)) {
                                                m.error = "手机上没有可打开「${rec.name}」的应用"
                                            }
                                        }
                                        entry.libraryDoc != null -> onFile(entry.libraryDoc.path)
                                    }
                                },
                            )
                        }
                    }
                }
                2 -> {
                    if (linkEntries.isEmpty()) {
                        item { TodaySearchEmpty(if (needle.isBlank()) "暂无对话链接记录" else "没有找到匹配「$needle」的链接") }
                    } else {
                        items(linkEntries, key = { "link:${it.url}" }) { entry ->
                            SearchLinkRow(
                                entry = entry,
                                onClick = { pendingUrl = entry.url; openError = null },
                            )
                        }
                    }
                }
                else -> {
                    if (photoEntries.isEmpty()) {
                        item {
                            Box(Modifier.padding(horizontal = 16.dp)) {
                                TodaySearchEmpty(if (needle.isBlank()) "暂无图片记录" else "没有找到匹配「$needle」的图片")
                            }
                        }
                    } else {
                        val rows = photoEntries.chunked(3)
                        items(rows, key = { r -> r.joinToString("|") { it.id } }) { rowItems ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                rowItems.forEach { photo ->
                                    SearchPhotoGridTile(
                                        photo = photo,
                                        onClick = { fullPhoto = photo },
                                        modifier = Modifier.weight(1f).aspectRatio(1f),
                                    )
                                }
                                repeat(3 - rowItems.size) {
                                    Box(Modifier.weight(1f).aspectRatio(1f))
                                }
                            }
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFFF6F7F9))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                todaySearchTabs.forEachIndexed { idx, label ->
                    val selected = category == idx
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { category = idx },
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
                        border = BorderStroke(
                            width = if (selected) 1.25.dp else 0.5.dp,
                            color = if (selected) TodayPalette.Primary.copy(alpha = 0.45f) else Color(0xFFE4E8EE),
                        ),
                        shadowElevation = if (selected) 2.dp else 0.dp,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                label,
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) TodayPalette.Ink else TodayPalette.InkSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(999.dp),
                    color = Color.White,
                    border = BorderStroke(1.dp, Color(0xFFE6EAF0)),
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = "搜索",
                            tint = TodayPalette.Muted,
                            modifier = Modifier.size(20.dp),
                        )
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = TodayPalette.Ink, fontSize = 15.sp),
                            cursorBrush = SolidColor(TodayPalette.Primary),
                            modifier = Modifier.weight(1f),
                            decorationBox = { inner ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (query.isEmpty()) {
                                        Text(todaySearchPlaceholders[category], color = TodayPalette.Muted, fontSize = 15.sp)
                                    }
                                    inner()
                                }
                            },
                        )
                        if (query.isNotEmpty()) {
                            Text(
                                "清空",
                                color = TodayPalette.Primary,
                                fontSize = 12.sp,
                                modifier = Modifier.clickable { query = "" }.padding(horizontal = 4.dp),
                            )
                        }
                    }
                }
                Surface(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onClose),
                    shape = CircleShape,
                    color = Color(0xFFE2E5EA),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "关闭搜索",
                            tint = TodayPalette.Ink,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }

    pendingUrl?.let { url ->
        AlertDialog(
            onDismissRequest = { pendingUrl = null; openError = null },
            title = { Text("打开外部链接？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("确认后将交给外部应用打开，此页面不会预先访问链接。")
                    SelectionContainer { Text(url) }
                    openError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val uri = todaySearchWebUri(url)
                    if (uri == null) {
                        openError = "链接格式无效，仅支持 http 和 https。"
                    } else {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                                addCategory(Intent.CATEGORY_BROWSABLE)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                            pendingUrl = null
                            openError = null
                        } catch (_: ActivityNotFoundException) {
                            openError = "没有找到可打开此链接的应用。"
                        } catch (_: SecurityException) {
                            openError = "外部应用未能打开链接，请复制链接后手动打开。"
                        } catch (_: IllegalArgumentException) {
                            openError = "链接格式无效，请检查链接。"
                        }
                    }
                }) { Text("确认打开") }
            },
            dismissButton = {
                TextButton(onClick = { pendingUrl = null; openError = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SearchFileRow(entry: RichFileEntry, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FileTypeBadgeIcon(entry.extBadge)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.name,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = TodayPalette.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (entry.dateLabel.isNotBlank()) {
                    Text(
                        entry.dateLabel,
                        fontSize = 12.sp,
                        color = TodayPalette.Muted,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.subtitle,
                    fontSize = 12.5.sp,
                    color = TodayPalette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (entry.sizeLabel.isNotBlank()) {
                    Text(
                        "· ${entry.sizeLabel}",
                        fontSize = 12.sp,
                        color = TodayPalette.Muted,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
            if (entry.matchSnippet.isNotBlank()) {
                Surface(
                    color = TodayPalette.CardSoft,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
                ) {
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (entry.matchLocator.isNotBlank()) {
                            Text(
                                "正文命中 · ${entry.matchLocator}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TodayPalette.Primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            entry.matchSnippet,
                            fontSize = 12.sp,
                            color = TodayPalette.InkSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FileTypeBadgeIcon(badge: String) {
    val pillColor = fileBadgeColor(badge)
    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(36.dp, 42.dp)) {
            val w = size.width
            val h = size.height
            val fold = w * 0.28f
            val docPath = Path().apply {
                moveTo(0f, 4f)
                lineTo(w - fold, 0f)
                lineTo(w, fold)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(docPath, Color(0xFFECEFF4))
            val corner = Path().apply {
                moveTo(w - fold, 0f)
                lineTo(w, fold)
                lineTo(w - fold, fold)
                close()
            }
            drawPath(corner, Color(0xFFD5DCE6))
            drawRoundRect(
                color = Color(0xFFDCE2EB),
                topLeft = Offset(0f, 0f),
                size = Size(w, h),
                cornerRadius = CornerRadius(4f, 4f),
                alpha = 0.25f,
            )
        }
        Surface(
            color = pillColor,
            shape = RoundedCornerShape(4.dp),
            modifier = Modifier.align(Alignment.CenterStart).padding(top = 4.dp),
        ) {
            Text(
                badge.take(4),
                color = Color.White,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun SearchLinkRow(entry: RichLinkEntry, onClick: () -> Unit) {
    val palette = listOf(
        Color(0xFF6B5CE7),
        Color(0xFF4CA5F5),
        Color(0xFF3E9E70),
        Color(0xFFE0524B),
        Color(0xFFE0872F),
        Color(0xFF4F6CC8),
    )
    val tint = palette[(entry.host.hashCode().and(0x7fffffff)) % palette.size]
    val initial = entry.host.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "🔗"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            modifier = Modifier.size(44.dp),
            shape = RoundedCornerShape(12.dp),
            color = tint.copy(alpha = 0.16f),
            border = BorderStroke(1.dp, tint.copy(alpha = 0.22f)),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(initial, color = tint, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.title,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = TodayPalette.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (entry.dateLabel.isNotBlank()) {
                    Text(
                        entry.dateLabel,
                        fontSize = 12.sp,
                        color = TodayPalette.Muted,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            Text(
                entry.host,
                fontSize = 13.sp,
                color = TodayPalette.Primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                entry.senderLabel,
                fontSize = 12.sp,
                color = TodayPalette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SearchPhotoGridTile(photo: RichPhotoEntry, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val bmp by produceState<Bitmap?>(initialValue = null, photo.localPath) {
        value = withContext(Dispatchers.IO) { LocalBitmapCache.load(photo.localPath, 420) }
    }
    Box(
        modifier = modifier
            .background(Color(0xFFE4E9F0))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp!!.asImageBitmap(),
                contentDescription = photo.name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text("🖼", fontSize = 20.sp)
        }
    }
}

@Composable
private fun TodaySearchEmpty(text: String) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Muted)
    }
}
