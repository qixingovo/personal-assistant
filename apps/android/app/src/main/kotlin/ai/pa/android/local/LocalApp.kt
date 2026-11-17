package ai.pa.android.local

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private val olive = Color(0xFF4F6E87)
private val paper = Color(0xFFF5F8FC)
private val soft = Color(0xFFF0F5FB)
private val ink = Color(0xFF293340)
private val active = setOf("running", "queued")
private fun label(status: String) = when(status) {
    "running" -> "执行中"; "queued" -> "排队中"; "idle" -> "就绪"; "draft" -> "草稿"; "completed" -> "完成"; "failed" -> "待重试"
    "interrupted" -> "已中断，等待确认重试"; "cancelled" -> "已停止"; "waiting_computer" -> "等待电脑执行端"; "pending" -> "待处理"; "done" -> "已完成"; else -> status
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalApp(m: LocalViewModel = viewModel()) {
    var settings by rememberSaveable { mutableStateOf(false) }
    var settingsHome by rememberSaveable { mutableStateOf(false) }
    var newItem by rememberSaveable { mutableStateOf("") }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var jumpMessage by remember { mutableStateOf<Int?>(null) }
    var briefingEditor by rememberSaveable { mutableStateOf(false) }
    var briefingVersion by remember { mutableIntStateOf(0) }
    var taskMenu by remember { mutableStateOf(false) }
    var scheduledInfo by rememberSaveable { mutableStateOf(false) }
    var workTab by rememberSaveable { mutableIntStateOf(0) }
    // Own the viewport outside the conditional page: switching tabs must not rebuild it.
    val chatEvents = m.data.rows("events")
    val chatList = rememberLazyListState(initialFirstVisibleItemIndex = chatEvents.lastIndex.coerceAtLeast(0))
    val chatViewport = remember { ChatViewport() }
    var chatPositioned by remember { mutableStateOf(false) }
    val chatTail = chatEvents.lastOrNull()?.str("id")
    LaunchedEffect(chatEvents.size, chatTail, jumpMessage) {
        val target = chatViewport.target(chatEvents.size, chatTail, jumpMessage)
        if(target != null) chatList.requestScrollToItem(target)
        // Complete positioning before exposing a newly loaded history.
        if(chatEvents.isNotEmpty()) chatPositioned = true
        if(jumpMessage != null && chatEvents.isNotEmpty()) jumpMessage = null
    }
    LaunchedEffect(chatList) {
        var wasScrolling = false
        snapshotFlow { chatList.isScrollInProgress to chatList.canScrollForward }.collect { (scrolling, canForward) ->
            if(scrolling || wasScrolling) chatViewport.userPosition(!canForward)
            wasScrolling = scrolling
        }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        var job: kotlinx.coroutines.Job? = null
        fun start() { if(job?.isActive != true) job = scope.launch { while(true) { m.refresh(); delay(1500) } } }
        val observer = LifecycleEventObserver { _, event -> if(event == Lifecycle.Event.ON_START) start() else if(event == Lifecycle.Event.ON_STOP) { job?.cancel(); job = null } }
        lifecycle.addObserver(observer); if(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        onDispose { lifecycle.removeObserver(observer); job?.cancel() }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if(uri != null) scope.launch {
            try { withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { out -> ZipOutputStream(out).use { zip ->
                m.store.exportFiles().forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
            } } ?: error("打开导出文件失败") } }
            catch(e: Exception) { m.error = e.message }
        }
    }
    MaterialTheme(typography = readingTypography, colorScheme = lightColorScheme(primary = olive, onPrimary = Color.White, primaryContainer = Color(0xFFDCEBFA),
        onPrimaryContainer = ink, secondaryContainer = Color(0xFFDCEBFA), onSecondaryContainer = ink,
        background = paper, surface = paper, surfaceVariant = soft, onSurface = ink, onSurfaceVariant = Color(0xFF696F61))) {
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFFB8D9EF), Color(0xFFE5EDF5), Color(0xFFFFDFC1))))) {
        Scaffold(modifier = Modifier.fillMaxSize().imePadding(), containerColor = Color.Transparent,
            topBar = { Box(Modifier.statusBarsPadding()) {
                when {
                    !settingsHome && m.tab in setOf(3, 4) -> Unit // These pages own their titles; keep only the status-bar inset.
                    !settingsHome && m.tab == 1 -> PageTitleHeader("Today", "编辑早晚报", "adjust", { briefingEditor = true })
                    !settingsHome && m.tab == 2 && m.selectedTask != null -> TaskReaderHeader { m.selectedTask = null }
                    !settingsHome && m.tab == 2 -> PageTitleHeader("任务", "新建任务菜单", "add", { taskMenu = true }) {
                        DropdownMenu(expanded = taskMenu, onDismissRequest = { taskMenu = false }) {
                            DropdownMenuItem(text = { Text("新建任务") }, onClick = { taskMenu = false; m.selectedTask = null; workTab = 0; newItem = "task" })
                            DropdownMenuItem(text = { Text("新建定时任务") }, onClick = { taskMenu = false; m.selectedTask = null; workTab = 1; scheduledInfo = true })
                        }
                    }
                    else -> TodayHeader(
                        status = if(settingsHome) "设置" else if(m.tab == 0) label(m.data.str("chatStatus", "idle")) else "记忆在手机 · 电脑可选",
                        onSettings = { settingsHome = !settingsHome },
                        onSearch = if(!settingsHome) ({ searching = true }) else null,
                    )
                }
            } }, bottomBar = { TodayDock(
                tab = m.tab,
                onTab = { i -> val move = { settingsHome = false; m.tab = i }; if(m.dirty) discard = move else move() },
                input = m.input, onInput = { m.input = it }, onSend = m::send,
                sendEnabled = !m.busy && !m.diagnosing && m.input.isNotBlank() && m.data.str("chatStatus", "idle") !in active,
                showComposer = !settingsHome && m.tab == 0,
            ) }) { inset -> Column(Modifier.fillMaxSize().padding(inset)) {
                m.error?.let { error -> Surface(color = MaterialTheme.colorScheme.errorContainer) { Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); TextButton(onClick = { m.error = null }) { Text("收起") }
                } } }
                if(settingsHome) SettingsHome(m, { settingsHome = false }, { settings = true }, { export.launch("personal-assistant-backup.zip") }) else when(m.tab) {
                    4 -> DiaryPage(m.store) { m.error = it }
                    0 -> Chat(m, { settings = true }, chatList, chatPositioned || chatEvents.isEmpty())
                    1 -> Today(m, { newItem = "todo" }, { briefingEditor = true }, briefingVersion)
                    2 -> Work(m, workTab, { workTab = it })
                    else -> Library(m, { newItem = "file" }, { export.launch("personal-assistant-backup.zip") }, { if(m.dirty) discard = { m.closeFile() } else m.closeFile() }, { move -> if(m.dirty) discard = move else move() }, { searching = true }, { m.tab = 0 })
                }
            } }
        }
        if(searching) androidx.compose.ui.window.Dialog(
            onDismissRequest = { searching = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFFF1F2F7)).systemBarsPadding().imePadding()) {
                TodaySearchPage(m, { searching = false }, onFile = { name ->
                    val move = { searching = false; settingsHome = false; m.tab = 3; m.openFile(name) }
                    if(m.dirty) { searching = false; discard = move } else move()
                }, onMessage = { index ->
                    val move = { searching = false; settingsHome = false; m.tab = 0; jumpMessage = index }
                    if(m.dirty) { searching = false; discard = move } else move()
                })
            }
        }
        if(briefingEditor) BriefingPreferencesSheet(onDismiss = { briefingEditor = false }, onSaved = { briefingVersion++ })
        if(scheduledInfo) AlertDialog(onDismissRequest = { scheduledInfo = false }, title = { Text("新建定时任务") }, text = { Text("菜单入口已就位。自动定时执行与重启恢复将在 R4 接通，当前尚未创建计划。普通任务可离线保存为草稿；待办提醒要求仍在今日页管理。") }, confirmButton = { TextButton(onClick = { scheduledInfo = false }) { Text("知道了") } })
        if(settings) Settings(m) { settings = false }
        if(newItem.isNotBlank()) NewItem(m, newItem) { newItem = "" }
        discard?.let { action -> AlertDialog(onDismissRequest = { discard = null }, title = { Text("保留当前编辑？") },
            text = { Text("当前文档尚未保存。选择离开会丢弃这次输入。") },
            confirmButton = { TextButton(onClick = { m.closeFile(); action(); discard = null }) { Text("放弃编辑并离开") } },
            dismissButton = { TextButton(onClick = { discard = null }) { Text("继续编辑") } }) }
    }
}

@Composable
private fun Heading(title: String, subtitle: String, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 25.sp, fontWeight = FontWeight.SemiBold); Text(subtitle, style = MaterialTheme.typography.bodySmall, color = olive) }
        action?.invoke()
    }
}
@Composable
private fun Bubble(e: JsonObject) {
    TodayMessage(e.str("type"), e.str("content"))
}
@Composable
private fun Chat(m: LocalViewModel, settings: () -> Unit, list: androidx.compose.foundation.lazy.LazyListState, positioned: Boolean) {
    val events = m.data.rows("events"); val status = m.data.str("chatStatus", "idle")
    Column(Modifier.fillMaxSize()) {
        if(!m.configured) Surface(color = soft, modifier = Modifier.padding(horizontal = 16.dp)) { Column(Modifier.padding(12.dp)) {
            Text("可以先离线记录资料和待办。联网对话需配置你自己的模型服务。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = settings) { Text("配置模型，不需要电脑服务器") }
        } }
        if(events.isEmpty()) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(28.dp), verticalArrangement = Arrangement.Center) { Text("今天，从什么开始？", fontSize = 24.sp); Text("你的资料和待办保存在手机。明确要求记住的事实会保存并可撤销，推测先确认；复杂工作可分派独立任务。", Modifier.padding(top = 12.dp), color = olive) }
        else LazyColumn(Modifier.weight(1f).then(if(positioned) Modifier else Modifier.graphicsLayer { alpha = 0f }), state = list, contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) { items(events, key = { it.str("id") }) { e -> TodayMessage(e.str("type"), e.str("content"), chatNotice(e.str("content"), m.data.rows("tasks")), { id -> m.selectedTask = id; m.tab = 2 }) } }
        if(m.data.str("error").isNotBlank()) Text(m.data.str("error"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
        if(status in active || status in setOf("failed", "interrupted")) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            if(status in active) TextButton(onClick = m::cancelChat) { Text("停止") }
            if(status in setOf("failed", "interrupted")) TextButton(onClick = m::retry) { Text("确认重试上条消息") }
        }
    }
}

@Composable
private fun Today(m: LocalViewModel, add: () -> Unit, editBriefing: () -> Unit, briefingVersion: Int) {
    val todos = m.data.rows("todos"); val proposals = m.data.rows("proposals").filter { it.str("status") == "pending" }
    val applied = m.data.rows("proposals").filter { it.str("status") == "applied" }.takeLast(20).reversed()
    var reminderId by remember { mutableStateOf<String?>(null) }
    var reminderText by remember { mutableStateOf("") }
    if(reminderId != null) AlertDialog(onDismissRequest = { reminderId = null }, title = { Text("记录提醒要求") }, text = { Column {
        Text("请写明提前多久或具体提醒时间。这里只保存要求，系统通知尚未接通。")
        OutlinedTextField(reminderText, { reminderText = it }, label = { Text("例如：提前30分钟") })
    } }, confirmButton = { TextButton(onClick = { m.setReminder(reminderId!!, reminderText); reminderId = null }, enabled = reminderText.isNotBlank() && !m.busy) { Text("保存要求") } }, dismissButton = { TextButton(onClick = { reminderId = null }) { Text("返回") } })
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { BriefingPreferenceSummary(briefingVersion, editBriefing) }
            item { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text("今日待办", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f)); TextButton(onClick = add) { Text("＋待办") } } }
            if(todos.isEmpty()) item { Text("还没有待办，点击“＋待办”记录一件事。", color = olive) }
            items(todos) { todo -> Surface(color = soft, shape = RoundedCornerShape(16.dp)) { Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(todo.str("status") == "done", { m.todoDone(todo.str("id"), it) }); Column { Text(todo.str("title")); if(todo.str("due").isNotBlank()) Text(todo.str("due"), color = olive)
                    if(todo.str("reminder_status").isNotBlank()) {
                        Text(if(todo.str("reminder_status") == "pending_time") "提醒时间待补充 · 通知未生效" else "提醒要求：${todo.str("reminder_text")} · 通知未生效", style = MaterialTheme.typography.labelSmall)
                        TextButton(onClick = { reminderId = todo.str("id"); reminderText = todo.str("reminder_text") }) { Text("填写/修改提醒要求") }
                    }
                }
            } } }
            item { Text("待确认的记忆整理", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 15.dp)) }
            if(proposals.isEmpty()) item { Text("助理整理的长期记忆建议会出现在这里，不直接覆盖原文。", color = olive) }
            items(proposals) { p -> Surface(color = soft, shape = RoundedCornerShape(16.dp)) { Column(Modifier.fillMaxWidth().padding(14.dp)) {
                Text(p.str("path"), fontWeight = FontWeight.Bold); Text(p.str("content"), maxLines = 12); Text("来源：${p.str("source")}", style = MaterialTheme.typography.labelSmall)
                if(p.str("proposal_conflict") == "true") Text("原文已更新或归档，这份旧建议暂存为历史。请先查看当前原文，避免覆盖新修改。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Row {
                    TextButton(onClick = { m.proposal(p.str("id"), true) }, enabled = !m.busy && p.str("can_apply") == "true") { Text("确认保存") }
                    if(p.str("document_status") != "absent") TextButton(onClick = { m.openFile(p.str("path")); m.tab = 3 }, enabled = !m.busy) { Text("查看原文") }
                    TextButton(onClick = { m.proposal(p.str("id"), false) }, enabled = !m.busy) { Text("忽略") }
                }
            } } }
            item { Text("记忆保存记录（最近20项）", style = MaterialTheme.typography.titleMedium); Text("以下是历史保存快照，当前事实以资料中的原文为准。", style = MaterialTheme.typography.bodySmall, color = olive) }
            items(applied) { p -> Surface(color = soft, shape = RoundedCornerShape(16.dp)) { Column(Modifier.fillMaxWidth().padding(14.dp)) {
                Text(p.str("path"), fontWeight = FontWeight.Bold)
                Text(when(p.str("document_status")) { "absent" -> "原文已归档或移出 · 以下仅为历史快照"; "changed" -> "原文已有更新 · 以下不是当前版本"; else -> "保存时快照" }, style = MaterialTheme.typography.labelSmall, color = olive)
                Text(p.str("content"), maxLines = 8)
                Text("来源：${p.str("source")}", style = MaterialTheme.typography.labelSmall)
                Row {
                    TextButton(onClick = { m.openFile(p.str("path")); m.tab = 3 }, enabled = !m.busy && p.str("document_status") != "absent") { Text("查看/编辑当前原文") }
                    TextButton(onClick = { m.undoMemory(p.str("id")) }, enabled = !m.busy && p.str("can_undo") == "true") { Text("撤销本次保存") }
                }
                if(p.str("can_undo") != "true") Text("原文后续有变更，请在资料中编辑；撤销保留版本检查。", style = MaterialTheme.typography.labelSmall)
            } } }
            item { Text("日历、系统通知提醒、微信和应用使用统计尚未接入。", color = olive, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
internal fun Work(m: LocalViewModel, workTab: Int, onWorkTab: (Int) -> Unit) {
    val tasks = m.data.rows("tasks"); val task = tasks.find { it.str("id") == m.selectedTask }
    var follow by rememberSaveable(m.selectedTask) { mutableStateOf("") }
    var showTaskPrompt by rememberSaveable(m.selectedTask) { mutableStateOf(false) }
    var showTaskHistory by rememberSaveable(m.selectedTask) { mutableStateOf(false) }
    var showFollow by rememberSaveable(m.selectedTask) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        if(task == null) {
            TaskModeSelector(workTab, onWorkTab)
            if(workTab == 1) Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("定时任务尚未启用", style = MaterialTheme.typography.titleLarge)
                Text("定时任务用于在指定时间执行一次，或按周期自动执行。此能力将在 R4 接入。", color = olive)
                Text("当前页面不会创建或执行计划。带截止时间的待办仍在「今日」和「资料 → 待办」中管理，不属于自动执行任务。", style = MaterialTheme.typography.bodyMedium)
            } else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if(tasks.isEmpty()) item { Text("在主对话里说出需求，助理可自动分工。也可离线创建任务草稿。", color = olive) }
                items(tasks) { t -> Surface(color = soft, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().clickable { m.selectedTask = t.str("id") }) {
                    Column(Modifier.padding(18.dp)) { Text(t.str("title"), fontWeight = FontWeight.Bold); Text("${t.str("domain")} · ${label(t.str("status"))}", color = olive) }
                } }
            }
        } else {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text(label(task.str("status")), style = MaterialTheme.typography.labelLarge, color = olive) }
                item { Text(task.str("title"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
                val answer = if(task.str("kind") in setOf("general", "research")) taskContinuationResult(task) else task.str("result")
                if(answer.isNotBlank()) item {
                    Surface(color = Color.White, shape = RoundedCornerShape(20.dp)) { Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(if(task.str("status") == "completed") "完整结果" else "上次成功结果 · 本轮${label(task.str("status"))}", fontWeight = FontWeight.SemiBold, color = olive)
                        ReadableMarkdown(answer)
                        Text("— 结果结束 —", style = MaterialTheme.typography.labelMedium, color = olive, modifier = Modifier.align(Alignment.CenterHorizontally))
                    } }
                } else item { Text(if(task.str("status") in active) "任务正在处理，完成后在这里显示结果。" else "尚无成功结果，可在下方开始或重试。", color = olive) }
                if(task.str("error").isNotBlank()) item { Text(task.str("error"), color = MaterialTheme.colorScheme.error) }
                item {
                    TextButton(onClick = { showTaskPrompt = !showTaskPrompt }) { Text(if(showTaskPrompt) "收起原始需求" else "查看原始需求") }
                    if(showTaskPrompt) SelectionContainer { Text(task.str("prompt")) }
                }
                item { TextButton(onClick = { showTaskHistory = !showTaskHistory }) { Text(if(showTaskHistory) "收起执行记录" else "查看执行记录（${task.rows("events").size}条）") } }
                if(showTaskHistory) items(taskDisplayEvents(task)) { Bubble(it) }
                if(task.str("kind") == "coding") item { Column {
                    Text("此任务默认留在手机等待。可选连接电脑后，由你确认发送；日常对话不依赖此连接。", color = olive)
                    if(m.computerAddress.isBlank()) Text("需要时在模型设置底部填写可选电脑连接。", style = MaterialTheme.typography.bodySmall)
                    else {
                        TextButton(onClick = { m.dispatchComputer(task.str("id")) }, enabled = !m.busy) { Text("确认发送到电脑执行") }
                        if(m.computer.mapped(task.str("id"))) Row { TextButton(onClick = { m.fetchComputer(task.str("id")) }, enabled = !m.busy) { Text("读取电脑结果") }; TextButton(onClick = { m.cancelComputer(task.str("id")) }, enabled = !m.busy) { Text("请求电脑停止") } }
                    }
                } }
            }
            if(task.str("status") in active) TextButton(onClick = { m.cancelTask(task.str("id")) }) { Text("停止任务") }
            else Surface(color = paper, tonalElevation = 1.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("阅读结果", style = MaterialTheme.typography.labelMedium, color = olive, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showFollow = true }) { Text(when(task.str("status")) { "draft" -> "开始执行"; "failed", "interrupted", "cancelled" -> "补充 / 重试"; else -> "补充要求" }) }
                }
            }
            if(showFollow) androidx.compose.ui.window.Dialog(onDismissRequest = { showFollow = false }) {
                Surface(shape = RoundedCornerShape(20.dp), color = paper) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("补充任务要求", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(follow, { follow = it }, label = { Text("补充要求（可留空）") }, modifier = Modifier.fillMaxWidth(), maxLines = 5)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { showFollow = false }) { Text("继续阅读") }
                            Button(onClick = {
                                val submitted = follow
                                m.runTask(task.str("id"), submitted) { if(follow == submitted) follow = ""; showFollow = false }
                            }, enabled = !m.busy && !m.diagnosing) { Text(when(task.str("status")) { "draft" -> "开始执行"; "failed", "interrupted", "cancelled" -> "确认重试"; else -> "确认继续" }) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Library(m: LocalViewModel, add: () -> Unit, export: () -> Unit, back: () -> Unit, navigate: (() -> Unit) -> Unit, search: () -> Unit, chat: () -> Unit) {
    var deleting by remember { mutableStateOf(false) }
    var duplicatePreview by remember(m.path) { mutableStateOf<Triple<String, String, String>?>(null) }
    duplicatePreview?.let { preview -> AlertDialog(
        onDismissRequest = { duplicatePreview = null },
        title = { Text("整理重复行预览") },
        text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            Text("仅合并可识别的重复短事实行；原文其他部分保留。确认后可在今日的记忆保存记录撤销。")
            Text(preview.third, modifier = Modifier.padding(top = 12.dp))
        } },
        confirmButton = { TextButton(onClick = { m.cleanDuplicateMemory(preview.third, preview.first, preview.second); duplicatePreview = null }, enabled = !m.busy) { Text("确认整理") } },
        dismissButton = { TextButton(onClick = { duplicatePreview = null }) { Text("保留原文") } }
    ) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var allFiles by rememberSaveable { mutableStateOf(false) }
    if(m.path != null) Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        val document = libraryDocument(LibrarySource(m.path.orEmpty(), 0, m.content,
            m.data.rows("todos").firstOrNull { it.str("path") == m.path }?.str("title").orEmpty()))
        val index = m.path == "todo/index.md"
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back) { Text("‹ 资料") }; Spacer(Modifier.weight(1f))
            TextButton(onClick = { deleting = true }, enabled = !m.busy && m.revision != null) { Text("归档") }
            if(m.editingFile || index) TextButton(onClick = m::saveFile, enabled = !m.busy && (m.dirty || m.revision == null)) { Text("保存") }
            else TextButton(onClick = { m.editingFile = true }, enabled = !m.busy) { Text("编辑") }
        }
        Text(document.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(m.path.orEmpty(), style = MaterialTheme.typography.labelSmall, color = olive)
        Text(if(m.dirty) "未保存 · 本地版本冲突会保留输入" else m.lastSaved.ifBlank { "手机本地 Markdown · 原文阅读" }, style = MaterialTheme.typography.labelSmall, color = olive)
        if(!m.editingFile && !m.dirty && m.revision != null && (m.path == "profile.md" || m.path?.matches(Regex("(?:life|learning|projects)/.+\\.md")) == true) && m.path?.startsWith("life/diary/") != true) {
            val candidate = remember(m.content) { deduplicateMemoryPreview(m.content) }
            if(candidate != null) TextButton(onClick = { duplicatePreview = Triple(m.path!!, m.revision!!, candidate) }, enabled = !m.busy) { Text("发现重复短句 · 预览整理") }
        }
        if(m.path == "todo/index.md") {
            val todos = m.data.rows("todos")
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                Text("待办目录", style = MaterialTheme.typography.titleLarge)
                Text("active/ 保存当前管理的事项原文，包括未完成与已完成。完成只改变状态；归档后移出此目录。", color = olive, modifier = Modifier.padding(vertical = 8.dp))
                Row {
                    TextButton(onClick = m::rebuildTodoIndex, enabled = !m.busy && !m.dirty) { Text("重建索引") }
                    TextButton(onClick = { navigate { m.closeFile(); m.tab = 1 } }) { Text("今日待办") }
                }
                Text("点事项标题打开原文。列表自动刷新；修改手写区后请先保存。", style = MaterialTheme.typography.labelSmall)
                listOf("pending" to "未完成", "done" to "已完成").forEach { (status, title) ->
                    val rows = todos.filter { it.str("status") == status }
                    Text("$title（${rows.size}）", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                    if(rows.isEmpty()) Text("暂无事项", color = olive)
                    rows.forEach { todo ->
                        TextButton(onClick = { navigate { m.openFile(todo.str("path")) } }, enabled = !m.busy, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(todo.str("title"), fontWeight = FontWeight.SemiBold)
                                Text(todo.str("due").ifBlank { "事项时间未填写" } + " · " + if(todo.str("reminder_status") == "pending_time") "提醒时间待补充" else "系统通知未生效", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                Text("索引 Markdown 与手写区", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                Text("标记之间的说明与链接由应用维护；个人笔记写在标记外。", style = MaterialTheme.typography.labelSmall)
                OutlinedTextField(m.content, { m.content = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp).padding(vertical = 12.dp), label = { Text("Markdown 内容") })
            }
        } else if(m.editingFile) OutlinedTextField(m.content, { m.content = it }, modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp), label = { Text("Markdown 内容") })
        else SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
            Text(m.content.ifBlank { "这篇文档还是空的，点击「编辑」补充内容。" }, style = MaterialTheme.typography.bodyLarge)
        }
        if(deleting) AlertDialog(onDismissRequest = { deleting = false }, title = { Text("归档文档？") }, text = { Text("原文会移动到手机归档区。当前导出仅含活动资料和状态，归档原文另留在手机应用存储中。") }, confirmButton = { TextButton(onClick = { m.deleteFile(); deleting = false }) { Text("归档") } }, dismissButton = { TextButton(onClick = { deleting = false }) { Text("返回") } })
    } else Column(Modifier.fillMaxSize()) {
        val category = libraryCategories.firstOrNull { it.id == folder?.substringBefore('/') }
        val heading = when { allFiles -> "全部文件"; folder != null -> if(folder == category?.id) category?.title.orEmpty() else folder.orEmpty().substringAfterLast('/'); else -> "资料" }
        LibraryHeader(heading, add, search, { navigate(chat) }, export)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            if(allFiles || folder != null) TextButton(onClick = {
                if(allFiles) allFiles = false
                else folder = folder?.substringBeforeLast('/', "")?.ifBlank { null }
            }) { Text(if(allFiles || folder == category?.id) "‹ 资料分类" else "‹ 上一级") }
            else TextButton(onClick = { allFiles = true }) { Text("全部文件（${m.libraryDocuments.size}）") }
        }
        if(folder != null && !allFiles) Text(folder.orEmpty(), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.labelSmall, color = olive)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if(allFiles) {
                items(m.libraryDocuments, key = { it.path }) { document -> LibraryDocumentCard(document, m.busy) { m.openFile(document.path) } }
                if(m.libraryDocuments.isEmpty()) item { Text("还没有文档，可以先记录一篇。", color = olive) }
            } else if(folder == null) {
                items(libraryCategoryCards(m.libraryDocuments), key = { it.category.id }) { card ->
                    Surface(color = soft, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().clickable { folder = card.category.id }) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(card.category.title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                            Text(card.category.description, color = olive, style = MaterialTheme.typography.bodySmall)
                            Text("${card.count} 篇内容", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                item { Text("数量仅统计内容文档，目录说明与索引单独展示。其他路径可从「全部文件」查看。", color = olive, style = MaterialTheme.typography.bodySmall) }
            } else {
                val children = libraryFolderContents(m.libraryDocuments, folder.orEmpty())
                if(children.descriptions.isNotEmpty()) item {
                    Text("目录说明", style = MaterialTheme.typography.titleSmall)
                    children.descriptions.forEach { document ->
                        TextButton(onClick = { m.openFile(document.path) }, enabled = !m.busy) {
                            Text(if(document.path == "todo/index.md") "待办目录与事项导航" else "查看目录说明：${document.title}")
                        }
                    }
                }
                items(children.folders, key = { it.path }) { child ->
                    Surface(color = soft, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().clickable { folder = child.path }) {
                        Column(Modifier.padding(16.dp)) {
                            Text("▧ ${child.title}", fontWeight = FontWeight.SemiBold)
                            Text("${child.count} 篇内容 · 文件夹", color = olive, style = MaterialTheme.typography.bodySmall)
                            Text(child.path, color = olive, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                items(children.documents, key = { it.path }) { document -> LibraryDocumentCard(document, m.busy) { m.openFile(document.path) } }
                if(children.folders.isEmpty() && children.documents.isEmpty()) item { Text("这里还没有内容文档。可以新建文档，或查看目录说明。", color = olive) }
            }
        }
    }
}

@Composable
private fun LibraryDocumentCard(document: LibraryDocument, busy: Boolean, open: () -> Unit) {
    Surface(color = soft, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = open)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(document.title, fontWeight = FontWeight.SemiBold)
            if(document.summary.isNotBlank()) Text(document.summary, maxLines = 3, style = MaterialTheme.typography.bodySmall)
            Text(document.path + " · ${document.size} B" + if(document.isIndex) " · 目录说明" else "", color = olive, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun NewItem(m: LocalViewModel, kind: String, dismiss: () -> Unit) {
    var title by rememberSaveable { mutableStateOf("") }; var body by rememberSaveable { mutableStateOf("") }; var domain by rememberSaveable { mutableStateOf("life") }; var type by rememberSaveable { mutableStateOf("general") }; var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(when(kind) { "todo" -> "记录待办"; "file" -> "新建本地文档"; else -> "独立任务草稿" }) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(title, { title = it }, label = { Text(if(kind == "file") "例如 learning/notes.md" else "标题") })
            if(kind == "todo") OutlinedTextField(body, { body = it }, label = { Text("截止时间原文（可留空）") })
            if(kind == "task") { OutlinedTextField(body, { body = it }, label = { Text("需求") }, minLines = 3); Row { listOf("general", "research", "coding").forEach { k -> FilterChip(type == k, { type = k }, label = { Text(k) }) } }; Row { listOf("life", "learning", "projects").forEach { d -> FilterChip(domain == d, { domain = d }, label = { Text(d) }) } } }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(onClick = { try {
        require(title.isNotBlank()) { "请填写内容" }
        when(kind) { "todo" -> m.addTodo(title, body); "file" -> m.newFile(title); else -> { require(body.isNotBlank()) { "请填写需求" }; m.createTask(title, body, type, domain) } }; dismiss()
    } catch(e: Exception) { error = e.message } }, enabled = !m.busy) { Text("保存") } }, dismissButton = { TextButton(onClick = dismiss) { Text("返回") } })
}

@Composable
private fun Settings(m: LocalViewModel, dismiss: () -> Unit) {
    var endpoint by rememberSaveable { mutableStateOf(m.modelEndpoint.ifBlank { "https://api.deepseek.com/v1" }) }
    var name by rememberSaveable { mutableStateOf(m.modelName.ifBlank { "deepseek-chat" }) }
    var key by remember { mutableStateOf("") }; var clear by remember { mutableStateOf(false) }
    var pc by rememberSaveable { mutableStateOf(m.computerAddress) }; var pcToken by remember { mutableStateOf("") }; var pcClear by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { key = ""; dismiss() }, title = { Text("云端模型设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("不用填写电脑服务器。资料、待办和记忆在手机；模型服务负责联网推理。")
            Text("主助理要求接口支持 response_format 的 JSON 对象模式，并返回 reply、tasks、memory、todos 四个字段。格式不符会保留消息并停止操作；请使用兼容的聊天模型。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(endpoint, { endpoint = it }, label = { Text("OpenAI 兼容 API 地址") }, singleLine = true)
            OutlinedTextField(name, { name = it }, label = { Text("模型名称") }, singleLine = true)
            Text("DeepSeek 官方 HTTPS 接口的 deepseek-flash / deepseek-v4-pro 会显式关闭默认思考模式，以获取最终答案。其他服务不附加此厂商参数。JSON 空白响应仍会保留消息并提示重试。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(key, { key = it }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), placeholder = { Text(if(m.configured) "留空保留已加密保存的凭据" else "填写你自己的模型凭据") })
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(clear, { clear = it }); Text("清除已保存凭据") }
            Text("Key 使用 Android KeyStore 加密。对话时会把最近对话与相关资料摘要发送到这里配置的服务；明确要求记住的原文事实自动追加，推测先确认。", style = MaterialTheme.typography.bodySmall)
            Text("后台执行受 Android 进程生命周期影响；中断后需确认重试，不盲目重发。编程电脑端仍为可选待接入。", style = MaterialTheme.typography.bodySmall)
            if(endpoint.startsWith("http://")) Text("高级测试模式：HTTP 仅限调试版的本机或私有网络合成测试。", color = MaterialTheme.colorScheme.error)
            HorizontalDivider()
            Text("模型连通诊断", fontWeight = FontWeight.SemiBold)
            Text("测试使用已保存配置，仅发送固定测试问题，不带聊天、记忆或资料。每次手动点击只发起1次请求，可能产生费用；无自动测试或重发。编辑字段后，请先保存设置，再打开此处测试。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { m.diagnoseModel(false) }, enabled = m.configured && !m.busy && !m.diagnosing) { Text("测试纯文本（1次请求）") }
            TextButton(onClick = { m.diagnoseModel(true) }, enabled = m.configured && !m.busy && !m.diagnosing) { Text("测试JSON（1次请求）") }
            if(m.diagnosing) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在测试，请等待；关闭窗口不会再次发送请求。", style = MaterialTheme.typography.bodySmall)
            }
            if(m.modelDiagnostic.isNotBlank()) SelectionContainer { Text(m.modelDiagnostic, style = MaterialTheme.typography.bodySmall) }
            Text("诊断结果仅保留在本次应用内存中，不写入聊天、任务或日志。", style = MaterialTheme.typography.labelSmall, color = olive)
            HorizontalDivider()
            Text("可选：电脑执行端", fontWeight = FontWeight.SemiBold)
            Text("只用于编程和电脑文件任务。留空不影响本地资料、待办、对话及云端分工。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(pc, { pc = it }, label = { Text("电脑地址（可留空）") }, singleLine = true)
            OutlinedTextField(pcToken, { pcToken = it }, label = { Text("电脑连接令牌，非模型 Key") }, visualTransformation = PasswordVisualTransformation())
            Row { Checkbox(pcClear, { pcClear = it }); Text("清除旧电脑令牌", Modifier.padding(top = 12.dp)) }
            TextButton(onClick = { m.saveComputer(pc, pcToken, pcClear); pcToken = "" }, enabled = pc.isNotBlank() && !m.busy) { Text("单独保存电脑连接") }
        }
    }, confirmButton = { TextButton(onClick = { m.saveModel(endpoint, name, key, clear) { key = ""; dismiss() } }, enabled = !m.busy && !m.diagnosing) { Text("保存设置") } }, dismissButton = { TextButton(onClick = { key = ""; dismiss() }) { Text("返回") } })
}
