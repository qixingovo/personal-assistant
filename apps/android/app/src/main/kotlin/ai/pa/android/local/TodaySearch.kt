package ai.pa.android.local

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject

private const val todaySearchLimit = 500
private val todaySearchTabs = listOf("消息", "文件", "链接", "图片")
// Plain HTTP(S) text only: neither Android intent URIs nor Markdown actions are interpreted.
private val todaySearchUrlPattern = Regex("https?://[^\\s<>\"'`\\[\\]{}（）【】]+", RegexOption.IGNORE_CASE)

internal sealed interface TodaySearchHit {
    data class Message(val index: Int, val role: String, val excerpt: String) : TodaySearchHit
    data class Document(val document: LibraryDocument) : TodaySearchHit
    data class Link(val url: String, val source: String) : TodaySearchHit
}

internal fun todaySearchExcerpt(text: String, query: String): String {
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

internal fun todaySearchLinks(
    events: List<JsonObject>,
    documents: List<LibraryDocument>,
    query: String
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
                (url.contains(query, ignoreCase = true) || source.contains(query, ignoreCase = true))) {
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

/**
 * Frozen host API. onMessage receives the index in ALL events, not the filtered result index.
 * onFile receives the original library path; the host owns opening it and dirty-file handling.
 * The host also owns navigation-bar and IME insets. This page only reads existing VM snapshots;
 * external browsing is dispatched only after an explicit confirmation.
 */
@Composable
internal fun TodaySearchPage(
    m: LocalViewModel,
    onClose: () -> Unit,
    onFile: (String) -> Unit,
    onMessage: (Int) -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableIntStateOf(0) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    var openError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val events = remember(m.data) { m.data.rows("events") }
    val documents = m.libraryDocuments
    val needle = query.trim()
    val hits = remember(events, documents, needle, category) { todaySearchHits(events, documents, needle, category) }
    val visibleHits = remember(hits) { hits.take(todaySearchLimit) }
    val listState = rememberLazyListState()
    LaunchedEffect(needle, category) { listState.scrollToItem(0) }
    BackHandler(onBack = onClose)

    Column(Modifier.fillMaxSize().background(TodayPalette.pageBrush)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp)) {
            Text("搜索", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
            Text(
                when (category) {
                    0 -> "仅搜索本地对话中的用户消息和助理回复"
                    1 -> "搜索标题、路径和摘要，并非全文件内容"
                    2 -> "提取自本地对话和文件摘要，不会后台访问链接"
                    else -> "图片导入与理解尚未接入"
                },
                style = MaterialTheme.typography.bodySmall,
                color = TodayPalette.InkSecondary,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when {
                category == 3 -> item {
                    TodaySearchNotice("暂无图片记录，图片导入与理解尚未接入")
                }
                needle.isEmpty() -> item {
                    TodaySearchNotice("输入关键词搜索…")
                }
                hits.isEmpty() -> item {
                    TodaySearchNotice("没有找到匹配的${todaySearchTabs[category]}记录")
                }
                else -> {
                    item {
                        Text(
                            if (hits.size > todaySearchLimit) "超过 500 条匹配，仅显示前 500 条" else "${hits.size} 条匹配",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    items(visibleHits) { hit ->
                        when (hit) {
                            is TodaySearchHit.Message -> TodaySearchCard(onClick = { onMessage(hit.index) }) {
                                Text("${hit.role} · 对话第 ${hit.index + 1} 条记录", style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary)
                                SelectionContainer {
                                    Text(hit.excerpt, style = MaterialTheme.typography.bodyMedium)
                                }
                                TextButton(onClick = { onMessage(hit.index) }) { Text("回到这条消息") }
                            }
                            is TodaySearchHit.Document -> TodaySearchCard(onClick = { onFile(hit.document.path) }) {
                                Text(hit.document.title, style = MaterialTheme.typography.titleSmall)
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(hit.document.path, style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (hit.document.summary.isNotBlank()) {
                                            Text(todaySearchExcerpt(hit.document.summary, needle), style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                                TextButton(onClick = { onFile(hit.document.path) }) { Text("打开原文") }
                            }
                            is TodaySearchHit.Link -> TodaySearchCard(onClick = { pendingUrl = hit.url; openError = null }) {
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(hit.url, style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.primary)
                                        Text("来源：${hit.source}", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                TextButton(onClick = { pendingUrl = hit.url; openError = null }) { Text("打开链接…") }
                            }
                        }
                    }
                }
            }
        }
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp), shadowElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    todaySearchTabs.forEachIndexed { index, label ->
                        FilterChip(
                            selected = category == index,
                            onClick = { category = index },
                            label = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text(label, maxLines = 1) } },
                            shape = RoundedCornerShape(100.dp),
                            border = BorderStroke(1.dp, if (category == index) TodayPalette.PrimaryContainer else TodayPalette.BorderSoft),
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = TodayPalette.PrimaryContainer,
                                selectedLabelColor = TodayPalette.Primary,
                                containerColor = TodayPalette.CardSoft,
                                labelColor = TodayPalette.InkSecondary,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("输入关键词搜索…") },
                        shape = RoundedCornerShape(24.dp)
                    )
                    Button(onClick = onClose, shape = RoundedCornerShape(100.dp)) { Text("关闭") }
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
            }
        )
    }
}

@Composable
private fun TodaySearchNotice(text: String) {
    Surface(
        color = TodayPalette.CardPure.copy(alpha = 0.88f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = TodayPalette.InkSecondary,
        )
    }
}

@Composable
private fun TodaySearchCard(onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = TodayPalette.CardPure,
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}
