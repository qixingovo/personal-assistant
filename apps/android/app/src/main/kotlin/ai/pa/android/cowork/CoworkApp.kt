package ai.pa.android.cowork

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

private val Olive = Color(0xFF596645)
private val Paper = Color(0xFFFAF9F3)
private val Soft = Color(0xFFF0F1E6)
private val Ink = Color(0xFF292E24)

@Composable
fun CoworkApp() {
    val model: CoworkModel = viewModel()
    MaterialTheme(colorScheme = lightColorScheme(primary = Olive, onPrimary = Color.White,
        primaryContainer = Color(0xFFE1E7CE), onPrimaryContainer = Ink,
        secondary = Color(0xFF7A795B), secondaryContainer = Color(0xFFE1E7CE), onSecondaryContainer = Ink,
        tertiaryContainer = Soft, background = Paper, surface = Paper,
        surfaceVariant = Soft, onSurface = Ink, onSurfaceVariant = Color(0xFF6C7166))) {
        CoworkRoot(model)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CoworkRoot(model: CoworkModel) {
    var settings by rememberSaveable { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    BackHandler(enabled = model.tab != 0 || model.taskId != null || model.libraryPath != null) {
        when {
            model.tab == 3 && model.libraryPath != null -> if (model.libraryDirty) discard = true else model.closeLibrary()
            model.tab == 2 && model.taskId != null -> model.closeTask()
            else -> model.tab = 0
        }
    }
    DisposableEffect(lifecycle, model, model.tab, model.taskId) {
        var polling: Job? = null
        fun start() {
            if (polling?.isActive == true) return
            polling = scope.launch {
                while (true) { model.refresh(); delay(3000) }
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> start()
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> { polling?.cancel(); polling = null }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        onDispose { lifecycle.removeObserver(observer); polling?.cancel() }
    }
    Scaffold(modifier = Modifier.fillMaxSize().imePadding(), containerColor = Paper,
        topBar = { TopAppBar(title = {
            Column {
                Text("个人助理", fontWeight = FontWeight.SemiBold, fontSize = 21.sp)
                Text("把事情交给同一个助理", style = MaterialTheme.typography.labelSmall, color = Olive)
            }
        }, actions = { TextButton(onClick = { settings = true }) { Text("连接设置") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Paper)) },
        bottomBar = {
            NavigationBar(containerColor = Paper, tonalElevation = 0.dp) {
                listOf("对话", "今日", "工作", "资料").forEachIndexed { index, title ->
                    NavigationBarItem(selected = model.tab == index, onClick = { model.tab = index },
                        icon = { Text(listOf("◌", "☀", "▤", "▧")[index], fontSize = 23.sp) },
                        label = { Text(title) })
                }
            }
        }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (model.error != null) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(model.error.orEmpty(), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { model.dismissError(); model.refreshNow() }) { Text("重试读取") }
                        TextButton(onClick = model::dismissError) { Text("收起") }
                    }
                }
            }
            if (model.loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            when (model.tab) {
                0 -> ChatPage(model, { confirmStop = true })
                1 -> TodayPage(model)
                2 -> WorkPage(model, { confirmStop = true })
                3 -> LibraryPage(model, { discard = true })
            }
        }
    }
    if (settings) ConnectionDialog(model) { settings = false }
    if (model.creating) DraftDialog(model)
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text("保留这次编辑？") },
        text = { Text("当前资料还有未保存输入。返回列表会放弃这次编辑。") },
        confirmButton = { TextButton(onClick = { model.closeLibrary(); discard = false }) { Text("放弃并返回") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } })
    if (confirmStop) AlertDialog(onDismissRequest = { confirmStop = false }, title = { Text("核查执行状态") },
        text = { Text("先让服务器核查进程状态。只有已亲自确认后台进程停止时，才选择“已确认停止”。页面切换或关闭 App 不会取消服务器任务。") },
        confirmButton = { TextButton(onClick = { model.reconcile(model.tab == 0); confirmStop = false }) { Text("自动核查") } },
        dismissButton = {
            Row {
                TextButton(onClick = { model.reconcile(model.tab == 0, true); confirmStop = false }) { Text("已确认停止") }
                TextButton(onClick = { confirmStop = false }) { Text("返回") }
            }
        })
    model.output?.let { output ->
        AlertDialog(onDismissRequest = model::dismissOutput, title = { Text(output.text("path", "输出文本")) },
            text = { SelectionContainer { Text(output.text("content"), Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) } },
            confirmButton = { TextButton(onClick = model::dismissOutput) { Text("关闭") } })
    }
}

@Composable
private fun SectionHeading(title: String, subtitle: String? = null, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        action?.invoke()
    }
}

@Composable
private fun EmptyState(title: String, description: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Text(title, fontSize = 24.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(12.dp))
        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 24.sp)
    }
}

@Composable
private fun ChatPage(model: CoworkModel, reconcile: () -> Unit) {
    val task = model.chat.obj("task")
    val events = model.chat.objects("events").filter { it.text("type") in setOf("user", "reply", "state", "tool_start", "tool_end", "error") }
    val list = rememberLazyListState()
    LaunchedEffect(events.size, events.lastOrNull()?.text("content")) {
        if (events.isNotEmpty()) list.animateScrollToItem(events.lastIndex)
    }
    Column(Modifier.fillMaxSize()) {
        SectionHeading("和助理聊聊", "唯一主对话 · ${statusLabel(task.text("status"))}")
        if (events.isEmpty()) EmptyState("今天，从什么开始？", "告诉我你在想什么，或希望推进哪件事。\n这里会保留你与主助理的对话。", Modifier.weight(1f))
        else LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(events) { EventBubble(it) }
        }
        task.text("error").takeIf { it.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 20.dp)) }
        StatusActions(task.text("status"), model.busy, { model.cancel(true) }, reconcile)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(value = model.chatInput, onValueChange = { model.chatInput = it }, modifier = Modifier.weight(1f),
                placeholder = { Text("给主助理发消息…") }, maxLines = 5, shape = RoundedCornerShape(20.dp))
            Spacer(Modifier.width(8.dp))
            Button(onClick = model::sendChat, enabled = !model.busy && model.chatInput.isNotBlank() && task.text("status") !in busyStatuses,
                modifier = Modifier.height(54.dp)) { Text(if (model.busy) "提交中" else "发送") }
        }
    }
}

@Composable
private fun EventBubble(event: JsonObject) {
    val type = event.text("type")
    val user = type == "user"
    val isTool = type == "tool_start" || type == "tool_end"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (user) Arrangement.End else Arrangement.Start) {
        Surface(color = when { user -> MaterialTheme.colorScheme.primaryContainer; type == "error" -> MaterialTheme.colorScheme.errorContainer; else -> Soft },
            shape = RoundedCornerShape(18.dp), modifier = Modifier.widthIn(max = 340.dp)) {
            Column(Modifier.padding(14.dp)) {
                Text(when (type) { "user" -> "你"; "reply" -> "助理"; "tool_start" -> "工具执行中 · ${event.text("tool")}"; "tool_end" -> "工具已结束 · ${event.text("tool")}"; "error" -> "执行提示"; else -> "状态" },
                    style = MaterialTheme.typography.labelSmall, color = Olive)
                val text = event.text("content")
                if (text.isNotBlank()) {
                    Spacer(Modifier.height(5.dp))
                    SelectionContainer { Text(text, style = if (isTool) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge) }
                }
            }
        }
    }
}

@Composable
private fun StatusActions(status: String, busy: Boolean, cancel: () -> Unit, reconcile: () -> Unit) {
    if (status in busyStatuses || status == "needs_review") Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) {
        if (status in busyStatuses) TextButton(onClick = cancel, enabled = !busy && status != "cancelling") { Text("停止执行") }
        TextButton(onClick = reconcile, enabled = !busy) { Text("核查状态") }
    }
}

@Composable
private fun TodayPage(model: CoworkModel) {
    val tasks = model.state.objects("tasks")
    val active = tasks.filter { it.text("status") in busyStatuses }
    val review = tasks.filter { it.text("status") == "needs_review" }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SectionHeading("今日", "留一点空间，专注重要的事")
        if (!model.stateLoaded) {
            EmptyState("等待任务概览", "连接成功后展示真实任务状态。日历尚未接入。")
            return@Column
        }
        Surface(shape = RoundedCornerShape(24.dp), color = Soft, modifier = Modifier.padding(horizontal = 20.dp).fillMaxWidth()) {
            Column(Modifier.padding(22.dp)) {
                Text("任务概览", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                Text("${active.size} 件进行中", style = MaterialTheme.typography.headlineMedium, color = Olive)
                Text("${tasks.size} 件任务 · ${review.size} 件待核查", Modifier.padding(top = 8.dp))
                Text("服务器运行数：${model.state["running"] ?: "—"}  /  并行上限：${model.state["max_parallel"] ?: "—"}",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 12.dp))
            }
        }
        Text("日历尚未接入；此处仅展示服务器任务，不代表今日行程。", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (active.isEmpty() && review.isEmpty()) EmptyState("没有正在推进的任务", "到对话页直接告诉助理你的想法，或在工作页创建任务草稿。")
        (active + review).forEach { task -> TaskCard(task) { model.tab = 2; model.openTask(task.text("id")) } }
    }
}

@Composable
private fun TaskCard(task: JsonObject, onClick: () -> Unit) {
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).clickable(onClick = onClick),
        color = Soft, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(task.text("title", "未命名任务"), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(statusLabel(task.text("status")), style = MaterialTheme.typography.labelMedium, color = Olive)
            }
            Spacer(Modifier.height(8.dp))
            Text("${kindLabel(task.text("kind"))} · ${domainLabel(task.text("domain"))}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun kindLabel(kind: String) = when (kind) { "coding" -> "编程 Beta"; "research" -> "研究"; else -> "通用" }
private fun domainLabel(domain: String) = when (domain) { "learning" -> "学习"; "projects" -> "项目"; else -> "生活" }

@Composable
private fun WorkPage(model: CoworkModel, reconcile: () -> Unit) {
    if (model.taskId != null) {
        TaskDetail(model, reconcile); return
    }
    val tasks = model.state.objects("tasks")
    Column(Modifier.fillMaxSize()) {
        SectionHeading("工作", "任务是助理的辅助工作空间", action = { FilledTonalButton(onClick = { model.creating = true }) { Text("新建草稿") } })
        Text("编程 Beta：当前未接入 runner / worktree / OS 隔离。", Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = Olive)
        if (!model.stateLoaded) EmptyState("等待任务列表", "连接成功后展示服务器任务；也可以先填写草稿。", Modifier.weight(1f))
        else if (tasks.isEmpty()) EmptyState("还没有任务", "创建一份草稿，写清目标与上下文，再由你决定何时运行。", Modifier.weight(1f))
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp)) {
            items(tasks) { task -> TaskCard(task) { model.openTask(task.text("id")) } }
        }
    }
}

@Composable
private fun TaskDetail(model: CoworkModel, reconcile: () -> Unit) {
    val task = model.detail.obj("task")
    val status = task.text("status")
    val events = model.detail.objects("events").filter { it.text("type") in setOf("user", "reply", "state", "tool_start", "tool_end", "error") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = model::closeTask) { Text("‹ 工作") }
            Text(statusLabel(status), color = Olive)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Text(task.text("title", "正在读取任务…"), style = MaterialTheme.typography.headlineSmall)
                Text("${kindLabel(task.text("kind"))} · ${domainLabel(task.text("domain"))}", color = Olive)
                task.text("prompt").takeIf { it.isNotBlank() }?.let { Text(it, Modifier.padding(top = 14.dp)) }
                task.text("error").takeIf { it.isNotBlank() }?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            items(events) { EventBubble(it) }
            if (model.detail.objects("files").isNotEmpty()) item { Text("输出文件", fontWeight = FontWeight.SemiBold) }
            items(model.detail.objects("files")) { file ->
                OutlinedButton(onClick = { model.readOutput(file.text("path")) }, enabled = !model.busy) {
                    Text("${file.text("path")}  ·  ${file.text("size", "?")} B")
                }
            }
        }
        StatusActions(status, model.busy, { model.cancel(false) }, reconcile)
        if (status.isNotBlank() && status !in busyStatuses && status != "needs_review") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                OutlinedTextField(model.continuation, { model.continuation = it }, label = { Text("补充说明（可选）") }, modifier = Modifier.fillMaxWidth(), maxLines = 4)
                Button(onClick = model::runTask, enabled = !model.busy, modifier = Modifier.align(Alignment.End).padding(top = 8.dp)) {
                    Text(if (status == "draft") "运行任务" else "补充并继续")
                }
            }
        }
    }
}

@Composable
private fun DraftDialog(model: CoworkModel) {
    AlertDialog(onDismissRequest = { if (!model.busy) model.creating = false }, title = { Text("创建任务草稿") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(model.draftTitle, { model.draftTitle = it }, label = { Text("标题") }, singleLine = true)
                OutlinedTextField(model.draftPrompt, { model.draftPrompt = it }, label = { Text("任务说明") }, minLines = 3, maxLines = 6)
                Text("类型", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf("general", "coding", "research").forEach { kind ->
                        FilterChip(selected = model.draftKind == kind, onClick = { model.draftKind = kind }, label = { Text(kindLabel(kind)) })
                    }
                }
                Text("领域", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("learning", "life", "projects").forEach { domain ->
                        FilterChip(selected = model.draftDomain == domain, onClick = { model.draftDomain = domain }, label = { Text(domainLabel(domain)) })
                    }
                }
                if (model.draftKind == "coding") Text("Beta：尚无 runner、worktree 与 OS 隔离。", style = MaterialTheme.typography.bodySmall)
                model.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }, confirmButton = { TextButton(onClick = model::createTask, enabled = !model.busy) { Text("保存草稿") } },
        dismissButton = { TextButton(onClick = { model.creating = false }, enabled = !model.busy) { Text("暂存输入") } })
}

@Composable
private fun LibraryPage(model: CoworkModel, discard: () -> Unit) {
    if (model.libraryPath != null) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { if (model.libraryDirty) discard() else model.closeLibrary() }) { Text("‹ 资料") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = model::saveLibrary, enabled = model.libraryDirty && !model.busy && model.libraryRevision != null) { Text(if (model.busy) "保存中" else "保存") }
            }
            Text(model.libraryPath.orEmpty(), style = MaterialTheme.typography.titleMedium)
            Text(if (model.libraryDirty) "未保存 · 冲突时保留你的输入" else "Markdown 原文 · 已载入", color = Olive, style = MaterialTheme.typography.labelSmall)
            OutlinedTextField(model.libraryContent, { model.libraryContent = it }, modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 12.dp),
                label = { Text("Markdown 内容") }, textStyle = MaterialTheme.typography.bodyMedium)
        }
    } else Column(Modifier.fillMaxSize()) {
        SectionHeading("资料", "你的 Markdown 知识与长期上下文")
        if (model.fileLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!model.libraryLoaded) EmptyState("等待资料列表", "连接服务器后，这里会展示真实 Markdown 文件。", Modifier.weight(1f))
        else if (model.library.isEmpty()) EmptyState("资料库还是空的", "当前支持阅读、编辑与 revision 校验保存，后续可增加新建资料。", Modifier.weight(1f))
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(model.library) { file ->
                Surface(color = Soft, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().clickable(enabled = !model.fileLoading) { model.openLibrary(file.text("path")) }) {
                    Column(Modifier.padding(18.dp)) {
                        Text(file.text("path"), fontWeight = FontWeight.Medium)
                        Text("${file.text("size", "?")} B · Markdown", style = MaterialTheme.typography.bodySmall, color = Olive)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionDialog(model: CoworkModel, dismiss: () -> Unit) {
    var address by remember { mutableStateOf(model.server) }
    var token by remember { mutableStateOf("") }
    var clear by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("连接你的服务器") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(address, { address = it }, label = { Text("服务器地址") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(token, { token = it }, label = { Text("连接令牌（可选）") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    placeholder = { Text(if (model.hasToken) "留空保留已有令牌" else "未设置") })
                if (model.hasToken) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = clear, onCheckedChange = { clear = it }); Text("清除已保存令牌")
                }
                Text("模拟器默认 $DEFAULT_SERVER。真机的 127.0.0.1 指手机自身；局域网连接请填写电脑 IP 地址及连接令牌。", style = MaterialTheme.typography.bodySmall)
                Text("仅支持 HTTP/HTTPS 根地址，不含用户名、密码、查询参数或片段。令牌仅用于请求头。HTTP 为明文传输，推荐 HTTPS。", style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = { TextButton(onClick = {
            error = model.saveConnection(address, token, clear)
            if (error == null) { token = ""; dismiss() }
        }, enabled = !model.busy) { Text("保存连接") } },
        dismissButton = { TextButton(onClick = { token = ""; dismiss() }) { Text("返回") } })
}
