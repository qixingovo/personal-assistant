package ai.pa.android.local

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.UUID

internal data class DiaryEntry(
    val path: String,
    val date: LocalDate,
    val title: String,
    val body: String,
    val revision: String
) {
    val summary: String
        get() = body.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("```") && !it.startsWith("~~~") }
            .take(4).joinToString(" ").take(160)
}

/** Exact ISO calendar dates only; invalid days never become a different date. */
internal fun parseDiaryDate(value: String): LocalDate? {
    if (!Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(value)) return null
    return try { LocalDate.parse(value) } catch (_: DateTimeParseException) { null }
}

internal fun diaryDateFromPath(path: String): LocalDate? {
    val match = Regex("life/diary/([0-9]{4}-[0-9]{2}-[0-9]{2})/[^/]+\\.md").matchEntire(path)
        ?: return null
    return parseDiaryDate(match.groupValues[1])
}

private fun JsonObject.diaryText(key: String): String =
    (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun diaryEntry(path: String, document: JsonObject): DiaryEntry {
    val date = requireNotNull(diaryDateFromPath(path))
    val content = document.diaryText("content").replace("\r\n", "\n")
    // Consume only our first-line H1 convention. The remaining Markdown stays editable verbatim.
    val firstLine = content.substringBefore('\n')
    val hasTitle = firstLine.startsWith("# ") && firstLine.removePrefix("# ").isNotBlank()
    val title = if (hasTitle) firstLine.removePrefix("# ") else "未命名日记"
    val rest = if (hasTitle) content.substringAfter('\n', "").removePrefix("\n") else content
    return DiaryEntry(path, date, title, rest, document.diaryText("revision"))
}

/** Synchronous helper: call on Dispatchers.IO, like every LocalStore API. */
internal fun diaryEntries(store: LocalStore): List<DiaryEntry> = store.listFiles()
    .map { it.diaryText("path") }
    .filter { diaryDateFromPath(it) != null }
    .map { path -> diaryEntry(path, store.readFile(path)) }
    .sortedWith(compareByDescending<DiaryEntry> { it.date }.thenBy { it.path })

private fun diaryMarkdown(title: String, body: String): String = "# $title\n\n$body"

// Keep one saved copy of the draft in the instance-state bundle, not two full Markdown bodies.
private fun diaryFingerprint(date: String, title: String, body: String): String {
    val bytes = "$date\u0000$title\u0000$body".toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/** Translate error categories, never expose exception messages or device filesystem paths. */
private fun diaryError(error: Exception): String = when (error) {
    is LocalStore.StoreException -> when (error.code) {
        "REVISION_CONFLICT" -> "日记已在别处更新。你的输入仍保留，请先复制输入，再重新读取最新版本。"
        "NOT_FOUND" -> "这篇日记已被移走或归档。你的输入仍保留，可返回列表重新读取。"
        "STATE_CORRUPT", "STATE_MISSING" -> "本地资料状态需要恢复。请保留现有数据，并使用已核验的备份恢复。"
        "SIZE_LIMIT" -> "日记超过本地文件大小上限，请缩短正文后重试。"
        else -> "本地存储操作未完成。请保留输入，检查手机存储空间后重试。"
    }
    is IOException -> "读写手机存储时出现错误。请保留输入，检查存储空间后重试。"
    is IllegalArgumentException -> "日记内容或存储格式校验未通过。请检查日期和正文，单篇上限为 256 KiB（UTF-8）。"
    else -> "本地日记操作遇到异常。请保留输入后重试。"
}

/**
 * Standalone fifth-tab content. No chat, model, scheduler or avatar dependency.
 * The full-screen detail/editor dialog covers the parent's tabs: dirty state stays local.
 */
@Composable
fun DiaryPage(store: LocalStore, onError: (String) -> Unit) {
    var entries by remember(store) { mutableStateOf<List<DiaryEntry>>(emptyList()) }
    var loading by remember(store) { mutableStateOf(true) }
    var loaded by remember(store) { mutableStateOf(false) }
    var listError by remember(store) { mutableStateOf<String?>(null) }
    var refresh by remember(store) { mutableIntStateOf(0) }
    var selectedPath by rememberSaveable { mutableStateOf<String?>(null) }
    var draftId by rememberSaveable { mutableStateOf<String?>(null) }
    var showPeriodicReview by rememberSaveable { mutableStateOf(false) }
    val reportError by rememberUpdatedState(onError)

    LaunchedEffect(store, refresh) {
        loading = true
        listError = null
        try {
            entries = withContext(Dispatchers.IO) { diaryEntries(store) }
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = diaryError(e)
            listError = message
            reportError(message)
        } finally {
            loading = false
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 18.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("日记", fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                Text("手写记录 · 保存在手机", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
            }
            Button(
                onClick = { selectedPath = null; draftId = UUID.randomUUID().toString() },
                shape = RoundedCornerShape(100.dp),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            ) { Text("写日记") }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Surface(
                    onClick = { showPeriodicReview = true },
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                "📊 周期复盘与洞察",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TodayPalette.Ink,
                            )
                            Text(
                                "0 Token 汇总本周 / 近 7 天 / 本月待办、习惯、日记与作息，按需 AI 复盘并存为日记",
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.Muted,
                            )
                        }
                        Text(
                            "查看 ›",
                            style = MaterialTheme.typography.labelLarge,
                            color = TodayPalette.Primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            item {
                Surface(
                    color = TodayPalette.CardSoft,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "自动日记、定时生成和提醒尚未接入。这里仅保存你手动输入的内容，既不读取聊天，也不调用模型。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (loaded) "所有日记 · ${entries.size} 篇" else "所有日记",
                        style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                    TextButton(onClick = { refresh++ }, enabled = !loading) { Text("刷新") }
                }
            }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            listError?.let { message -> item {
                Surface(color = TodayPalette.Danger.container, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.Danger.border)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(message, color = TodayPalette.Danger.text)
                        if (loaded) Text("列表仍显示上次读取的结果。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                        TextButton(onClick = { refresh++ }, enabled = !loading) { Text("重新读取") }
                    }
                }
            } }
            if (loaded && !loading && listError == null && entries.isEmpty()) item {
                Surface(
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("还没有日记", style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink)
                        Text("从一个标题、一段文字开始。你可以选择记录日期，保存后再随时编辑。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.InkSecondary)
                        TextButton(onClick = { draftId = UUID.randomUUID().toString() }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("写第一篇日记") }
                    }
                }
            }
            items(entries, key = { it.path }) { entry ->
                Surface(
                    onClick = { draftId = null; selectedPath = entry.path },
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(entry.date.toString(), style = MaterialTheme.typography.labelMedium,
                            color = TodayPalette.Primary)
                        Text(entry.title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(entry.summary.ifBlank { "这篇日记只有标题。" }, style = MaterialTheme.typography.bodyMedium,
                            color = TodayPalette.InkSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    val dialogKey = selectedPath ?: draftId
    if (dialogKey != null) key(dialogKey) {
        DiaryDocumentDialog(store = store, initialPath = selectedPath, newId = draftId,
            onDismiss = { selectedPath = null; draftId = null }, onChanged = { refresh++ }, onError = reportError)
    }
    if (showPeriodicReview) {
        PeriodicReviewDialog(
            store = store,
            onSavedDiary = { refresh++ },
            onDismiss = { showPeriodicReview = false },
            onError = reportError,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiaryDocumentDialog(
    store: LocalStore,
    initialPath: String?,
    newId: String?,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    onError: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val deviceZone = remember { ZoneId.systemDefault() }
    val today = remember { LocalDate.now(deviceZone).toString() }
    var path by rememberSaveable { mutableStateOf(initialPath) }
    var revision by rememberSaveable { mutableStateOf<String?>(null) }
    var date by rememberSaveable { mutableStateOf(today) }
    var title by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var initialized by rememberSaveable { mutableStateOf(initialPath == null) }
    var editing by rememberSaveable { mutableStateOf(initialPath == null) }
    var baseline by rememberSaveable { mutableStateOf(diaryFingerprint(today, "", "")) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingLeave by remember { mutableStateOf<String?>(null) }
    var confirmArchive by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val fingerprint = remember(date, title, body) { diaryFingerprint(date, title, body) }
    val dirty = fingerprint != baseline
    val parsedDate = parseDiaryDate(date)
    val validTitle = title.isNotBlank() && '\n' !in title && '\r' !in title
    val reportError by rememberUpdatedState(onError)

    fun requestLeave(action: String) {
        if (!busy) {
            if (dirty) pendingLeave = action
            else if (action == "reload") { reload++ }
            else onDismiss()
        }
    }

    LaunchedEffect(store, reload) {
        val currentPath = path
        if (currentPath != null && (!initialized || reload > 0)) {
            busy = true
            try {
                val entry = withContext(Dispatchers.IO) { diaryEntry(currentPath, store.readFile(currentPath)) }
                date = entry.date.toString(); title = entry.title; body = entry.body; revision = entry.revision
                baseline = diaryFingerprint(date, title, body)
                initialized = true
                editing = false
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = diaryError(e)
                error = message
                reportError(message)
            } finally {
                busy = false
            }
        }
    }

    Dialog(onDismissRequest = { requestLeave("close") }, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnBackPress = true, dismissOnClickOutside = false,
        decorFitsSystemWindows = false
    )) {
        BackHandler { requestLeave("close") }
        Surface(Modifier.fillMaxSize().background(TodayPalette.pageBrush), color = Color.Transparent) {
            Scaffold(modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding(),
                containerColor = Color.Transparent,
                topBar = {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                        title = { Text(if (path == null) "新日记" else if (editing) "编辑日记" else "日记详情") },
                        navigationIcon = { TextButton(onClick = { requestLeave("close") }, enabled = !busy) { Text("返回") } },
                        actions = {
                            if (initialized && editing) TextButton(enabled = !busy && validTitle && parsedDate != null && (path == null || dirty),
                                onClick = {
                                    // Freeze all inputs and CAS evidence before dispatching the synchronous store API.
                                    val target = path ?: "life/diary/$date/${newId ?: UUID.randomUUID()}.md"
                                    val expected = revision
                                    val markdown = diaryMarkdown(title, body)
                                    busy = true
                                    error = null
                                    scope.launch {
                                        try {
                                            val saved = withContext(Dispatchers.IO) { store.saveFile(target, markdown, expected) }
                                            path = target
                                            revision = saved.diaryText("revision")
                                            baseline = diaryFingerprint(date, title, body)
                                            editing = false
                                            onChanged()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            val message = diaryError(e)
                                            error = message
                                            reportError(message)
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }) { Text(if (busy) "保存中" else "保存") }
                            else if (initialized) TextButton(onClick = { editing = true }, enabled = !busy) { Text("编辑") }
                        })
                }) { inset ->
                LazyColumn(Modifier.fillMaxSize().padding(inset), contentPadding = PaddingValues(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    error?.let { message -> item {
                        Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
                                if (path != null) TextButton(onClick = { requestLeave("reload") }, enabled = !busy) {
                                    Text("重新读取最新版本")
                                }
                            }
                        }
                    } }
                    if (initialized && editing) {
                        item {
                            OutlinedTextField(value = date, onValueChange = { date = it }, modifier = Modifier.fillMaxWidth(),
                                enabled = !busy && path == null, singleLine = true, label = { Text("记录日期（ISO：YYYY-MM-DD）") },
                                isError = parsedDate == null,
                                supportingText = { Text(when {
                                    parsedDate == null -> "请输入有效日期，例如 2026-11-17；格式为 YYYY-MM-DD。"
                                    path == null -> "默认取设备时区 ${deviceZone.id} 的今天，可直接输入其他日期。"
                                    else -> "日期来自原日记目录，编辑保留原日期。"
                                }) })
                        }
                        item {
                            OutlinedTextField(value = title, onValueChange = { title = it }, modifier = Modifier.fillMaxWidth(),
                                enabled = !busy, singleLine = true, label = { Text("标题") },
                                isError = title.isNotEmpty() && !validTitle,
                                supportingText = { Text("标题必填，使用单行文字。") })
                        }
                        item {
                            OutlinedTextField(value = body, onValueChange = { body = it }, modifier = Modifier.fillMaxWidth(),
                                enabled = !busy, minLines = 12, maxLines = 24, label = { Text("正文（Markdown）") },
                                placeholder = { Text("写下今天想留下的内容…") })
                        }
                        item {
                            Text(if (dirty) "有尚未保存的修改。离开前会请你确认。" else "内容与上次保存一致。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { requestLeave("close") }, enabled = !busy) { Text("取消并返回列表") }
                        }
                    } else if (initialized) {
                        item {
                            Text(date, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            SelectionContainer { Text(title, style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(top = 10.dp)) }
                        }
                        item {
                            Surface(
                                color = TodayPalette.CardPure,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Markdown 原文", style = MaterialTheme.typography.labelMedium,
                                        color = TodayPalette.Muted)
                                    SelectionContainer { Text(body.ifBlank { "（正文为空）" }, style = MaterialTheme.typography.bodyLarge, color = TodayPalette.Ink) }
                                }
                            }
                        }
                        item {
                            Text("本地来源：${path.orEmpty()}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { requestLeave("reload") }, enabled = !busy) { Text("重新读取") }
                            OutlinedButton(onClick = { confirmArchive = true }, enabled = !busy && revision != null) { Text("归档这篇日记") }
                        }
                    }
                }
            }
        }
        pendingLeave?.let { action ->
            AlertDialog(onDismissRequest = { pendingLeave = null }, title = { Text("保留当前编辑？") },
                text = { Text(if (action == "reload") "重新读取会丢弃尚未保存的输入。请先复制需要保留的文字。"
                    else "这篇日记尚有未保存的输入。离开会丢弃本次修改。") },
                confirmButton = { TextButton(onClick = {
                    pendingLeave = null
                    if (action == "reload") { reload++ } else onDismiss()
                }) { Text(if (action == "reload") "丢弃修改并读取" else "放弃修改并离开") } },
                dismissButton = { TextButton(onClick = { pendingLeave = null }) { Text("继续编辑") } })
        }
        if (confirmArchive) AlertDialog(onDismissRequest = { confirmArchive = false }, title = { Text("归档这篇日记？") },
            text = { Text("“$title”将移出所有日记列表。原文件会移入本地归档区，保留内容。当前页面暂未接入归档浏览和还原。") },
            confirmButton = { TextButton(onClick = {
                val target = path
                val expected = revision
                confirmArchive = false
                if (target != null && expected != null) {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { store.deleteFile(target, expected) }
                            onChanged()
                            onDismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val message = diaryError(e)
                            error = message
                            reportError(message)
                        } finally {
                            busy = false
                        }
                    }
                }
            }, enabled = !busy) { Text("确认归档") } },
            dismissButton = { TextButton(onClick = { confirmArchive = false }) { Text("保留日记") } })
    }
}
