package ai.pa.android.local

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.serialization.json.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private val active = setOf("running", "queued")
private fun label(status: String) = when(status) {
    "running" -> "执行中"; "queued" -> "排队中"; "idle" -> "就绪"; "draft" -> "草稿"; "active" -> "已启用"; "paused" -> "已暂停"; "completed" -> "完成"; "failed" -> "待重试"
    "interrupted" -> "已中断，等待确认重试"; "cancelled" -> "已停止"; "waiting_computer" -> "等待电脑执行端"; "pending" -> "待处理"; "done" -> "已完成"; else -> status
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalApp(
    m: LocalViewModel = viewModel(),
    navTarget: ReminderNavTarget? = null,
    onNavConsumed: () -> Unit = {},
    sharePayload: IncomingSharePayload? = null,
    onShareConsumed: () -> Unit = {},
    automationLaunch: PhoneAutomationLaunchRequest? = null,
    onAutomationConsumed: () -> Unit = {},
) {
    var settings by rememberSaveable { mutableStateOf(false) }
    var settingsHome by rememberSaveable { mutableStateOf(false) }
    var connectorsHub by rememberSaveable { mutableStateOf(false) }
    var skillsHub by rememberSaveable { mutableStateOf(false) }
    var mcpHub by rememberSaveable { mutableStateOf(false) }
    var healthHub by rememberSaveable { mutableStateOf(false) }
    var agentProfileHub by rememberSaveable { mutableStateOf(false) }
    var accessibilityHub by rememberSaveable { mutableStateOf(false) }
    var apiUsageHub by rememberSaveable { mutableStateOf(false) }
    var timetableHub by rememberSaveable { mutableStateOf(false) }
    var todayMenu by remember { mutableStateOf(false) }
    var widgetManager by rememberSaveable { mutableStateOf(false) }
    var routineTemplates by rememberSaveable { mutableStateOf(false) }
    var activeCard by remember { mutableStateOf<InteractiveCard?>(null) }
    var pendingShortcutVarPreset by remember { mutableStateOf<Pair<PhoneAgentPreset, String>?>(null) }
    var newItem by rememberSaveable { mutableStateOf("") }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var jumpMessage by remember { mutableStateOf<Int?>(null) }
    var briefingEditor by rememberSaveable { mutableStateOf(false) }
    var briefingVersion by remember { mutableIntStateOf(0) }
    var taskMenu by remember { mutableStateOf(false) }
    var workTab by rememberSaveable { mutableIntStateOf(0) }
    val anySubScreen = connectorsHub || skillsHub || mcpHub || healthHub || agentProfileHub || accessibilityHub || apiUsageHub || timetableHub
    fun clearSubScreens() {
        settingsHome = false
        connectorsHub = false
        skillsHub = false
        mcpHub = false
        healthHub = false
        agentProfileHub = false
        accessibilityHub = false
        apiUsageHub = false
        timetableHub = false
    }
    LaunchedEffect(navTarget) {
        if (navTarget != null) {
            clearSubScreens()
            searching = false
            m.tab = navTarget.tab
            if (navTarget.tab == 2) {
                workTab = navTarget.workTab
                m.selectedTask = navTarget.taskId
            }
            if (navTarget.subScreen == "timetable") {
                timetableHub = true
            }
            m.refresh()
            onNavConsumed()
        }
    }
    LaunchedEffect(sharePayload) {
        if (sharePayload != null && sharePayload.isNotEmpty) {
            clearSubScreens()
            searching = false
            m.handleIncomingShare(sharePayload)
            onShareConsumed()
        }
    }
    // Own the viewport outside the conditional page: switching tabs must not rebuild it.
    val chatEvents = m.data.rows("events")
    val chatTasks = m.data.rows("tasks")
    val chatItems = remember(chatEvents, chatTasks) { projectChatDisplayItems(chatEvents, chatTasks) }
    val chatList = rememberLazyListState(initialFirstVisibleItemIndex = chatItems.lastIndex.coerceAtLeast(0))
    val chatViewport = remember { ChatViewport() }
    var chatPositioned by remember { mutableStateOf(false) }
    var chatViewportHeight by remember { mutableIntStateOf(0) }
    var programmaticChatScroll by remember { mutableIntStateOf(0) }
    var revealBottomToken by remember { mutableIntStateOf(0) }
    val chatTail = chatEvents.lastOrNull()?.str("id")
    val currentChatItemCount by rememberUpdatedState(chatItems.size)
    suspend fun scrollChatToBottom(target: Int) {
        programmaticChatScroll++
        try {
            if(chatList.layoutInfo.visibleItemsInfo.none { it.index == target }) {
                chatList.scrollToItem(target)
            }
            repeat(2) {
                val info = chatList.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                val remaining = if(last != null && last.index == target) {
                    (last.offset + last.size + info.afterContentPadding - info.viewportEndOffset).coerceAtLeast(0)
                } else 100_000
                if(remaining > 0) chatList.scrollBy(remaining.toFloat())
            }
            withFrameNanos { }
        } finally {
            programmaticChatScroll--
        }
    }
    LaunchedEffect(chatItems.size, chatTail, jumpMessage) {
        val jump = jumpMessage?.let { displayIndexForRawEvent(chatItems, it) }
        val target = chatViewport.target(chatItems.size, chatTail, jump)
        if(target != null) {
            if(jump != null) {
                programmaticChatScroll++
                try {
                    chatList.scrollToItem(target)
                    withFrameNanos { }
                } finally { programmaticChatScroll-- }
            } else {
                scrollChatToBottom(target)
            }
        }
        // Complete positioning before exposing a newly loaded history.
        if(chatItems.isNotEmpty()) chatPositioned = true
        if(jumpMessage != null && chatItems.isNotEmpty()) jumpMessage = null
    }
    LaunchedEffect(chatList) {
        snapshotFlow { chatViewportHeight }.conflate().collect { height ->
            val target = chatViewport.onViewportHeightChanged(height, currentChatItemCount)
            if(target != null) scrollChatToBottom(target)
        }
    }
    LaunchedEffect(revealBottomToken) {
        if(revealBottomToken > 0 && currentChatItemCount > 0) {
            delay(100)
            scrollChatToBottom(currentChatItemCount - 1)
            delay(240)
            scrollChatToBottom(currentChatItemCount - 1)
        }
    }
    LaunchedEffect(chatList) {
        var userScrollActive = false
        snapshotFlow {
            Triple(chatList.isScrollInProgress, chatList.canScrollForward, programmaticChatScroll > 0)
        }.collect { (scrolling, canForward, programmatic) ->
            if(programmatic) {
                userScrollActive = false
            } else if(scrolling) {
                userScrollActive = true
                chatViewport.userPosition(!canForward)
            } else if(userScrollActive) {
                chatViewport.userPosition(!canForward)
                userScrollActive = false
            }
        }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activeReminderAlert by InAppReminderBus.current.collectAsState()
    LaunchedEffect(automationLaunch?.requestId) {
        val req = automationLaunch ?: return@LaunchedEffect
        clearSubScreens()
        searching = false
        if (req.openDraftEditor) {
            accessibilityHub = true
            onAutomationConsumed()
            return@LaunchedEffect
        }
        if (req.presetId.isNotBlank()) {
            PhoneAutomationScheduler.clearPendingUnlock(context, req.presetId)
            LocalReminderScheduler.cancelNotification(context, PhoneAutomationScheduler.notificationIdFor(req.presetId))
            PhoneAgentBus.update { cur ->
                if (cur.pendingUnlockPrompt?.presetId == req.presetId) cur.copy(pendingUnlockPrompt = null) else cur
            }
            val preset = PhoneAgentPresetStore(context).findByNameOrId(req.presetId)
            if (preset == null) {
                accessibilityHub = true
                m.error = "未找到对应的手机自动化脚本（可能已被删除）。"
            } else if (!AccessibilityAgentPrefs(context).isEnabled() || ScreenPerceptionBridge.currentService() == null) {
                accessibilityHub = true
                m.error = "请先开启「屏幕感知与 Agent 控制」及系统无障碍服务后再运行脚本「${preset.name}」。"
            } else if (PhoneScriptTemplateEngine.extractUserVariables(preset).isNotEmpty()) {
                pendingShortcutVarPreset = preset to req.triggerSource
            } else {
                if (AccessibilityAgentPrefs(context).isOverlayEnabled() && android.provider.Settings.canDrawOverlays(context)) {
                    ScreenPerceptionBridge.showOverlay(startExpanded = false)
                }
                PhoneAgentEngine.runPreset(
                    context = context,
                    preset = preset,
                    triggerSource = req.triggerSource,
                    promptVariablesIfNeeded = false,
                )
                (context as? android.app.Activity)?.moveTaskToBack(true)
            }
        }
        onAutomationConsumed()
    }
    LaunchedEffect(Unit) {
        InAppReminderBus.refreshEvents.collect { m.refresh() }
    }
    DisposableEffect(lifecycle) {
        var job: kotlinx.coroutines.Job? = null
        fun start() { if(job?.isActive != true) job = scope.launch { while(true) { m.refresh(); delay(1500) } } }
        val observer = LifecycleEventObserver { _, event -> if(event == Lifecycle.Event.ON_START) start() else if(event == Lifecycle.Event.ON_STOP) { job?.cancel(); job = null } }
        lifecycle.addObserver(observer); if(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        onDispose { lifecycle.removeObserver(observer); job?.cancel() }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        m.syncReminders()
        if (!granted) {
            m.error = "系统通知权限未授予；可前往「设置 → 通知、早晚报与安静时段」进入系统通知设置手动开启。"
        }
    }
    val requestNotificationPermission: () -> Unit = {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            if (!LocalReminderScheduler.openNotificationSettings(context)) {
                m.error = "打开系统通知设置失败，请从手机系统设置进入"
            }
        }
    }
    val restoreEnabled = restoreAcceptanceEnabled(context)
    var backupSelection by remember { mutableStateOf<Pair<android.net.Uri, BackupPreview>?>(null) }
    var confirmRestore by remember { mutableStateOf(false) }
    var backupMessage by remember { mutableStateOf<String?>(null) }
    var backupBusy by remember { mutableStateOf(false) }
    var previewJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val previewInput = remember { java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if(uri != null) scope.launch {
            backupBusy = true
            try {
                withContext(Dispatchers.IO) {
                    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
                    val files = m.store.exportFiles()
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out -> BackupArchive.write(out, files, version) }
                        ?: error("output")
                }
                backupMessage = "备份已导出，包含版本清单与校验值；不含凭据和归档原文。请保留在应用之外的位置。"
            } catch(e: kotlinx.coroutines.CancellationException) { throw e }
            catch(e: Exception) { backupMessage = "备份导出未完成。目标位置可能留下不完整文件，请勿作为备份使用；手机原资料保持不变。" }
            finally { backupBusy = false }
        }
    }
    val inspectBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri != null) previewJob = scope.launch {
            backupBusy = true
            try {
                backupSelection = uri to withContext(Dispatchers.IO) {
                    val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]!!
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        previewInput.set(input)
                        try { BackupArchive.previewForBlankRestore(input, m.store.backupTargetSnapshot()) { if(!job.isActive) throw kotlinx.coroutines.CancellationException() } }
                        finally { previewInput.compareAndSet(input, null) }
                    } ?: error("input")
                }
            } catch(e: kotlinx.coroutines.CancellationException) { throw e }
            catch(e: Exception) { backupMessage = backupErrorMessage(e) }
            finally { backupBusy = false }
        }
    }
    var viewingAttachment by remember { mutableStateOf<AttachmentAsset?>(null) }
    var attachmentPicker by remember { mutableStateOf(false) }
    var reviewingPersonalDraft by remember { mutableStateOf<String?>(null) }
    val exportAttachment = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val asset = viewingAttachment
        if(uri != null && asset != null) m.exportAttachment(asset, uri)
    }
    val calendarPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        m.refreshConnectors()
    }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        m.refreshConnectors()
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        m.refreshConnectors()
    }
    val smsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        m.refreshConnectors()
    }
    val openFolderTreeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) m.addGrantedFolder(uri)
    }
    val activityPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        m.refreshConnectors()
    }
    val healthPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        m.refreshConnectors()
    }
    val importXiaomiHealthLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) m.importXiaomiHealthUri(uri)
    }
    LaunchedEffect(m.tab) {
        if (m.tab == 1 || m.tab == 3) m.refreshConnectors()
    }
    MaterialTheme(typography = readingTypography, colorScheme = todayColorScheme) {
        Box(Modifier.fillMaxSize().background(TodayPalette.pageBrush)) {
        Scaffold(modifier = Modifier.fillMaxSize().imePadding(), containerColor = Color.Transparent,
            topBar = { Box(Modifier.statusBarsPadding()) {
                when {
                    anySubScreen -> Unit
                    !settingsHome && m.tab in setOf(3, 4) -> Unit // These pages own their titles; keep only the status-bar inset.
                    !settingsHome && m.tab == 1 -> PageTitleHeader("Today", "今日页面菜单", "adjust", { todayMenu = true }) {
                        DropdownMenu(expanded = todayMenu, onDismissRequest = { todayMenu = false }) {
                            DropdownMenuItem(text = { Text("管理今日小组件") }, onClick = { todayMenu = false; widgetManager = true })
                            DropdownMenuItem(text = { Text("编辑早晚报偏好") }, onClick = { todayMenu = false; briefingEditor = true })
                        }
                    }
                    !settingsHome && m.tab == 2 && m.selectedTask != null -> TaskReaderHeader { m.selectedTask = null }
                    !settingsHome && m.tab == 2 -> PageTitleHeader("任务", "新建任务菜单", "add", { taskMenu = true }) {
                        DropdownMenu(expanded = taskMenu, onDismissRequest = { taskMenu = false }) {
                            DropdownMenuItem(text = { Text("新建任务") }, onClick = { taskMenu = false; m.selectedTask = null; workTab = 0; newItem = "task" })
                            DropdownMenuItem(text = { Text("新建定时任务") }, onClick = { taskMenu = false; m.selectedTask = null; workTab = 1; newItem = "schedule" })
                            DropdownMenuItem(text = { Text("从定时模板库添加") }, onClick = { taskMenu = false; m.selectedTask = null; workTab = 1; routineTemplates = true })
                        }
                    }
                    else -> TodayHeader(
                        status = if(settingsHome) "设置" else if(m.tab == 0) label(m.data.str("chatStatus", "idle")) else "记忆在手机 · 电脑可选",
                        onSettings = { clearSubScreens(); settingsHome = !settingsHome },
                        onSearch = if(!settingsHome) ({ searching = true }) else null,
                        agentName = m.agentProfile.name,
                        avatarStyle = m.agentProfile.avatarStyle,
                        onOpenAgentProfile = if(!settingsHome) ({ clearSubScreens(); agentProfileHub = true }) else null,
                        onNewTopic = if(!settingsHome && m.tab == 0) ({ m.startNewTopic { revealBottomToken++ } }) else null,
                        newTopicEnabled = !m.busy && !m.diagnosing && m.data.str("chatStatus", "idle") !in active && chatEvents.isNotEmpty(),
                    )
                }
            } }, bottomBar = { TodayDock(
                tab = m.tab,
                onTab = { i -> val move = { clearSubScreens(); if(i == 3 && m.tab == 3) { m.openMemoryHub = false; m.openDocumentKbHub = false; m.openAssistantFilesHub = false }; m.tab = i }; if(m.dirty) discard = move else move() },
                input = m.input, onInput = { m.input = it }, onSend = m::send,
                composerMode = m.composerMode, onComposerModeChange = m::changeComposerMode,
                sendEnabled = !m.busy && !m.diagnosing && (m.input.isNotBlank() || m.pendingAttachments.isNotEmpty()) && m.data.str("chatStatus", "idle") !in active,
                showComposer = !settingsHome && !anySubScreen && m.tab == 0,
                attachments = m.pendingAttachments,
                onAddAttachments = { attachmentPicker = true },
                onOpenAttachment = { viewingAttachment = it },
                onRemoveAttachment = m::removePendingAttachment,
                actionsEnabled = !m.busy && !m.diagnosing && m.data.str("chatStatus", "idle") !in active,
                replyQuote = m.replyQuote,
                onClearReplyQuote = { m.replyQuote = "" },
                editingMessageActive = m.editingUserEventId != null,
                onCancelEditingMessage = m::cancelEditUserMessage,
                onNewTopic = if(!settingsHome && m.tab == 0 && chatEvents.isNotEmpty()) ({ m.startNewTopic { revealBottomToken++ } }) else null,
            ) }) { inset -> Column(Modifier.fillMaxSize().padding(inset)) {
                m.error?.let { error ->
                    Surface(
                        color = TodayPalette.Danger.container,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TodayPalette.Danger.border),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                            TextButton(onClick = { m.error = null }) { Text("收起") }
                        }
                    }
                }
                if(connectorsHub) ConnectorsHubScreen(
                    m = m,
                    back = { connectorsHub = false },
                    onRequestCalendarPermission = { write ->
                        val perms = if (write) arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR) else arrayOf(Manifest.permission.READ_CALENDAR)
                        calendarPermissionLauncher.launch(perms)
                    },
                    onRequestContactsPermission = {
                        contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                    },
                    onPickFolder = {
                        openFolderTreeLauncher.launch(PhoneFilesConnector.downloadsInitialUri())
                    },
                    onOpenAssistantFiles = {
                        connectorsHub = false
                        m.openMemoryHub = false
                        m.openAssistantFilesHub = true
                        m.tab = 3
                    },
                    onRequestLocationPermission = {
                        locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                    },
                    onRequestSmsPermission = {
                        smsPermissionLauncher.launch(Manifest.permission.READ_SMS)
                    },
                    onRequestActivityPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            activityPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        } else m.refreshConnectors()
                    },
                    onRequestHealthConnectPermission = {
                        if (Build.VERSION.SDK_INT >= 34) {
                            healthPermissionLauncher.launch(arrayOf(
                                "android.permission.health.READ_STEPS",
                                "android.permission.health.READ_SLEEP",
                                "android.permission.health.READ_HEART_RATE",
                                "android.permission.health.READ_EXERCISE",
                            ))
                        } else {
                            XiaomiHealthConnector.openHealthConnectSettings(context)
                        }
                    },
                    onImportXiaomiHealthFile = {
                        importXiaomiHealthLauncher.launch(arrayOf("text/csv", "text/comma-separated-values", "application/json", "text/plain", "*/*"))
                    },
                    onOpenHealthHub = {
                        connectorsHub = false
                        healthHub = true
                    },
                ) else if(skillsHub) SkillsHubScreen(
                    skills = m.skills,
                    busy = m.skillsBusy,
                    message = m.skillsMessage,
                    githubCandidates = m.githubSkillCandidates,
                    onScanGitHub = m::scanGitHubSkills,
                    onImportGitHubCandidates = m::importSelectedGitHubSkills,
                    onClearGitHubScan = m::clearGitHubSkillScan,
                    onSyncGitHubSkill = m::syncGitHubSkill,
                    onToggle = m::toggleSkill,
                    onAddCustom = m::addCustomSkill,
                    onDeleteCustom = m::deleteCustomSkill,
                    onUseInChat = { sk ->
                        if (!sk.enabled) m.toggleSkill(sk.id, true)
                        clearSubScreens()
                        m.tab = 0
                        m.input = "请使用「${sk.name}」技能帮我："
                    },
                    onBack = { skillsHub = false },
                ) else if(mcpHub) McpServersScreen(
                    servers = m.mcpServers,
                    busy = m.mcpBusy,
                    message = m.mcpMessage,
                    onAddAndTest = m::addAndTestMcpServer,
                    onRetest = m::retestMcpServer,
                    onToggle = m::toggleMcpServer,
                    onDelete = m::deleteMcpServer,
                    onBack = { mcpHub = false },
                ) else if(healthHub) HealthHubScreen(
                    snapshot = m.connectorsSnapshot.xiaomiHealth,
                    notes = m.healthNotes,
                    onAddNote = m::addHealthNote,
                    onDeleteNote = m::deleteHealthNote,
                    onImportFile = {
                        importXiaomiHealthLauncher.launch(arrayOf("text/csv", "text/comma-separated-values", "application/json", "text/plain", "*/*"))
                    },
                    onAskAiWeeklyReport = { prompt ->
                        clearSubScreens()
                        m.tab = 0
                        m.input = prompt
                        m.send()
                    },
                    onBack = { healthHub = false },
                ) else if(agentProfileHub) AgentProfileRapportScreen(
                    profile = m.agentProfile,
                    rapport = remember(m.data) { RapportCalculator.compute(m.data) },
                    onSave = m::saveAgentProfile,
                    onBack = { agentProfileHub = false },
                ) else if(accessibilityHub) AccessibilityAgentScreen(
                    onSendScreenToChat = { prompt ->
                        clearSubScreens()
                        m.tab = 0
                        m.input = prompt
                        m.send()
                    },
                    onBack = { accessibilityHub = false },
                ) else if(timetableHub) TimetableScreen(
                    onBack = { timetableHub = false },
                ) else if(apiUsageHub) ApiUsageScreen(
                    onOpenModelSettings = { apiUsageHub = false; settings = true },
                    onBack = { apiUsageHub = false },
                ) else if(settingsHome) SettingsHome(
                    m = m,
                    back = { settingsHome = false },
                    model = { settings = true },
                    export = { if(!backupBusy) export.launch("personal-assistant-backup.zip") },
                    previewBackup = { if(!backupBusy) inspectBackup.launch(arrayOf("application/zip", "application/octet-stream")) },
                    onRequestNotificationPermission = requestNotificationPermission,
                    openConnectors = { connectorsHub = true },
                    openAgentProfile = { agentProfileHub = true },
                    openSkills = { skillsHub = true },
                    openMcp = { mcpHub = true },
                    openHealthHub = { m.refreshConnectors(); healthHub = true },
                    openAccessibility = { accessibilityHub = true },
                    openApiUsage = { apiUsageHub = true },
                    openTimetable = { timetableHub = true },
                ) else when(m.tab) {
                    4 -> DiaryPage(m.store) { m.error = it }
                    0 -> Chat(m, { settings = true }, { m.selectedTask = null; workTab = 1; m.tab = 2 }, chatItems, chatList, chatPositioned || chatItems.isEmpty(),
                        onOpenAttachment = { viewingAttachment = it }, onViewportHeight = { chatViewportHeight = it },
                        onPreviewHtml = { raw -> m.cardBridgeNotice = ""; activeCard = InteractiveCardExtractor.extractPrimaryCard(raw) }, onQuoteReply = { m.replyQuote = it },
                        onReviewDraft = { reviewingPersonalDraft = it }) { revealBottomToken++ }
                    1 -> Today(m, { newItem = "todo" }, { briefingEditor = true }, briefingVersion, requestNotificationPermission, { connectorsHub = true }, { widgetManager = true }, { card -> m.cardBridgeNotice = ""; activeCard = card }, { timetableHub = true })
                    2 -> Work(m, workTab, { workTab = it }, requestNotificationPermission, { routineTemplates = true })
                    else -> Library(m, { newItem = "file" }, { export.launch("personal-assistant-backup.zip") }, { if(m.dirty) discard = { m.closeFile() } else m.closeFile() }, { move -> if(m.dirty) discard = move else move() }, { searching = true }, { reviewingPersonalDraft = it }, { m.tab = 0 }, { connectorsHub = true })
                }
            } }
            AnimatedVisibility(
                visible = activeReminderAlert != null,
                enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                activeReminderAlert?.let { alert ->
                    InAppReminderBubble(
                        alert = alert,
                        busy = m.busy,
                        onComplete = {
                            LocalReminderScheduler.cancelNotification(context, alert.notificationId)
                            m.todoDone(alert.itemId, true)
                            InAppReminderBus.dismiss(alert.id)
                        },
                        onSnooze = {
                            LocalReminderScheduler.cancelNotification(context, alert.notificationId)
                            m.snoozeTodo(alert.itemId, 15)
                            InAppReminderBus.dismiss(alert.id)
                        },
                        onOpen = {
                            LocalReminderScheduler.cancelNotification(context, alert.notificationId)
                            settingsHome = false
                            searching = false
                            m.tab = alert.navTarget.tab
                            if (alert.navTarget.tab == 2) {
                                workTab = alert.navTarget.workTab
                                m.selectedTask = alert.navTarget.taskId
                            }
                            m.refresh()
                            InAppReminderBus.dismiss(alert.id)
                        },
                        onDismiss = { InAppReminderBus.dismiss(alert.id) },
                    )
                }
            }
            AnimatedVisibility(
                visible = m.undoToast != null,
                enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 74.dp),
            ) {
                m.undoToast?.let { toast ->
                    Surface(
                        color = Color(0xFF1F2D3D),
                        contentColor = Color.White,
                        shape = RoundedCornerShape(14.dp),
                        shadowElevation = 6.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = toast.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = toast.onUndo,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                            ) {
                                Text(toast.actionLabel, color = Color(0xFF93C5FD), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
        if(searching) androidx.compose.ui.window.Dialog(
            onDismissRequest = { searching = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color(0xFFF6F7F9)).systemBarsPadding().imePadding()) {
                TodaySearchPage(
                    m = m,
                    onClose = { searching = false },
                    onFile = { name ->
                        val move = { searching = false; settingsHome = false; m.tab = 3; m.openFile(name) }
                        if(m.dirty) { searching = false; discard = move } else move()
                    },
                    onMessage = { index ->
                        val move = { searching = false; settingsHome = false; m.tab = 0; jumpMessage = index }
                        if(m.dirty) { searching = false; discard = move } else move()
                    },
                    onOpenAttachment = { asset -> viewingAttachment = asset },
                    onPreviewHtml = { raw -> m.cardBridgeNotice = ""; activeCard = InteractiveCardExtractor.extractPrimaryCard(raw) },
                )
            }
        }
        if(briefingEditor) BriefingPreferencesSheet(onDismiss = { briefingEditor = false }, onSaved = { briefingVersion++; m.syncReminders() })
        if(backupBusy) AlertDialog(onDismissRequest = {}, title = { Text("正在处理备份") }, text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = {
            if(previewJob?.isActive == true) TextButton(onClick = {
                previewJob?.cancel()
                scope.launch(Dispatchers.IO) { runCatching { previewInput.getAndSet(null)?.close() } }
            }) { Text("取消预览") }
        })
        backupSelection?.let { (uri, preview) ->
            val bound = preview.blankRestore as? BlankRestorePreflight.Bound
            val eligible = restoreEnabled && bound != null && (preview.planInspection?.blockedPending ?: 0) == 0
            if(confirmRestore && eligible) AlertDialog(
                onDismissRequest = { confirmRestore = false }, title = { Text("确认恢复到空白应用") },
                text = { Text("将恢复这份备份中的资料、待办和助理记录。已有个人数据时会停止；凭据、偏好及归档不导入，任务不会自动执行。") },
                dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text("取消恢复") } },
                confirmButton = { TextButton(onClick = {
                    if(!backupBusy) {
                        backupBusy = true
                        confirmRestore = false
                        backupSelection = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    context.contentResolver.openInputStream(uri)?.use { m.store.restoreAcceptedBackup(it, bound) }
                                        ?: error("input")
                                }
                                m.refresh()
                                backupMessage = "恢复完成。资料和助理记录已导入，任务不会自动执行。"
                            } catch(e: kotlinx.coroutines.CancellationException) { throw e }
                            catch(e: Exception) { backupMessage = restoreFailureMessage(e) }
                            finally { backupBusy = false }
                        }
                    }
                }) { Text("确认恢复") } }
            ) else BackupPreviewDialog(preview, onPrepareRestore = if(eligible) ({ confirmRestore = true }) else null) {
                confirmRestore = false
                backupSelection = null
            }
        }
        backupMessage?.let { message -> AlertDialog(onDismissRequest = { backupMessage = null }, title = { Text("备份") }, text = { Text(message) }, confirmButton = { TextButton(onClick = { backupMessage = null }) { Text("知道了") } }) }
        m.attachmentMessage?.let { message -> AlertDialog(onDismissRequest = m::clearAttachmentMessage, title = { Text("附件") }, text = { Text(message) }, confirmButton = { TextButton(onClick = m::clearAttachmentMessage) { Text("知道了") } }) }
        viewingAttachment?.let { asset ->
            AttachmentPreviewDialog(asset, store = m.runtime.attachmentStore, onDismiss = { viewingAttachment = null },
                onExport = { exportAttachment.launch(asset.name) },
                onExtract = { viewingAttachment = null; m.extractPersonal(asset) },
                onFill = {
                    viewingAttachment = null
                    if (asset.kind == AttachmentKind.SHEET) m.fillSpreadsheet(asset) else m.fillWord(asset)
                })
        }
        if(attachmentPicker) AttachmentPickerDialog(m.pendingAttachments.size, onDismiss = { attachmentPicker = false }, onImport = {
            attachmentPicker = false; m.importPickerItems(it)
        })
        val personalDraftTarget = m.allPersonalDrafts.firstOrNull { it.id == reviewingPersonalDraft }
        personalDraftTarget?.let { draft ->
            PersonalDraftDialog(draft, m.runtime.personalStore, m.busy,
                onConfirm = { facts, awards -> m.confirmPersonalDraft(draft.id, facts, awards); reviewingPersonalDraft = null },
                onDismissDraft = { m.dismissPersonalDraft(draft.id); reviewingPersonalDraft = null },
                onClose = { reviewingPersonalDraft = null },
                onConfirmWithEdits = { facts, awards, selFacts, selAwards ->
                    m.confirmPersonalDraftWithEdits(draft.id, facts, awards, selFacts, selAwards)
                    reviewingPersonalDraft = null
                })
        }
        if(settings) Settings(m, onOpenApiUsage = { settings = false; apiUsageHub = true }) { settings = false }
        if(newItem.isNotBlank()) NewItem(m, newItem) { newItem = "" }
        activeCard?.let { card ->
            val currentCard = m.interactiveCards.firstOrNull { it.id == card.id } ?: card
            InteractiveCardDialog(
                card = currentCard,
                bridgeNotice = m.cardBridgeNotice,
                canSyncCloud = m.computer.isReady,
                syncBusy = m.cardsSyncBusy,
                onEvent = { target, ev -> m.handleCardBridgeEvent(target, ev) },
                onPin = { c ->
                    m.pinInteractiveCard(c)
                    activeCard = c.copy(pinned = true)
                },
                onSyncCloud = m::syncInteractiveCards,
                onSaveHtml = if (currentCard.kind == "html") { html -> m.saveHtmlToAssistantFolder(html); activeCard = null } else null,
                onDismiss = { activeCard = null; m.cardBridgeNotice = "" },
            )
        }
        if(widgetManager) LiveWidgetManagerDialog(
            widgets = m.liveWidgets,
            onAdd = m::addLiveWidget,
            onMoveUp = m::moveLiveWidgetUp,
            onRemove = m::removeLiveWidget,
            onDismiss = { widgetManager = false },
        )
        if(routineTemplates) RoutineTemplatesDialog(
            onPick = { tpl ->
                m.createSchedule(tpl.title, tpl.schedule, tpl.prompt, tpl.domain, active = true, autoExecute = tpl.autoExecute)
                routineTemplates = false
            },
            onDismiss = { routineTemplates = false },
        )
        discard?.let { action -> AlertDialog(onDismissRequest = { discard = null }, title = { Text("保留当前编辑？") },
            text = { Text("当前文档尚未保存。选择离开会丢弃这次输入。") },
            confirmButton = { TextButton(onClick = { m.closeFile(); action(); discard = null }) { Text("放弃编辑并离开") } },
            dismissButton = { TextButton(onClick = { discard = null }) { Text("继续编辑") } }) }
        pendingShortcutVarPreset?.let { (targetPreset, triggerSource) ->
            PhonePresetVariableLaunchDialog(
                preset = targetPreset,
                triggerSource = triggerSource,
                onDismiss = { pendingShortcutVarPreset = null },
                onRun = { args ->
                    pendingShortcutVarPreset = null
                    if (AccessibilityAgentPrefs(context).isOverlayEnabled() && android.provider.Settings.canDrawOverlays(context)) {
                        ScreenPerceptionBridge.showOverlay(startExpanded = false)
                    }
                    PhoneAgentEngine.runPreset(
                        context = context,
                        preset = targetPreset,
                        providedArgs = args,
                        triggerSource = triggerSource,
                        promptVariablesIfNeeded = false,
                    )
                    (context as? android.app.Activity)?.moveTaskToBack(true)
                },
            )
        }
    }
}

@Composable
private fun Bubble(e: JsonObject) {
    TodayMessage(e.str("type"), e.str("content"))
}

@Composable
private fun Chat(
    m: LocalViewModel,
    settings: () -> Unit,
    onOpenSchedules: () -> Unit,
    items: List<ChatDisplayItem>,
    list: androidx.compose.foundation.lazy.LazyListState,
    positioned: Boolean,
    onOpenAttachment: (AttachmentAsset) -> Unit,
    onViewportHeight: (Int) -> Unit = {},
    onPreviewHtml: (String) -> Unit = {},
    onQuoteReply: (String) -> Unit = {},
    onReviewDraft: (String) -> Unit = {},
    onRevealBottom: () -> Unit = {},
) {
    val status = m.data.str("chatStatus", "idle")
    val imeOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
    val liveProgress by ChatLiveProgressBus.state.collectAsState()
    val segmentVersion by ConversationSegmentBus.version.collectAsState()
    val chatEvents = remember(m.data) { m.data.rows("events") }
    val boundariesByAfterId = remember(chatEvents, segmentVersion) {
        ConversationSegmentEngine.computeBoundaries(chatEvents, m.runtime.segmentStore.boundariesMap())
    }
    val pendingProposalsByOp = remember(m.data) {
        m.data.rows("proposals")
            .filter { it.str("status") == "pending" && it.str("operation_id").contains(":memory:") }
            .groupBy { it.str("operation_id").substringBefore(":memory:") }
    }
    LaunchedEffect(status, liveProgress.active, liveProgress.streamingReply.length / 48) {
        if (status in active || liveProgress.active) {
            onRevealBottom()
        }
    }
    Column(Modifier.fillMaxSize()) {
        if(!m.configured && !(imeOpen && items.isNotEmpty())) {
            Surface(
                color = TodayPalette.CardPure.copy(alpha = 0.94f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        "可以先离线记录资料和待办。联网对话需配置你自己的模型服务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    TextButton(
                        onClick = settings,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        modifier = Modifier.align(Alignment.End).defaultMinSize(minHeight = 36.dp),
                    ) {
                        Text("配置模型，不需要电脑服务器")
                    }
                }
            }
        }
        if(items.isEmpty()) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Surface(
                    color = TodayPalette.CardPure.copy(alpha = 0.9f),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("今天，从什么开始？", style = MaterialTheme.typography.headlineSmall, color = TodayPalette.Ink)
                        Text(
                            "你的资料、待办和附件保存在手机。可点击输入框旁的 + 添加图片、PDF、Word、TXT 或 Markdown；发送时才上传当前图片和文档节选。明确要求记住的事实会保存并可撤销，附件问答只读。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TodayPalette.InkSecondary,
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f)
                    .onSizeChanged { onViewportHeight(it.height) }
                    .then(if(positioned) Modifier else Modifier.graphicsLayer { alpha = 0f }),
                state = list,
                contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(items, key = { _, item -> item.key }) { itemIndex, item ->
                    val eventAttachments = AttachmentAsset.fromEvent(item.event)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = if(item.event.str("type") == "user") Alignment.End else Alignment.Start,
                    ) {
                        if(eventAttachments.isNotEmpty()) {
                            ChatAttachmentBubbles(
                                assets = eventAttachments,
                                isUser = item.event.str("type") == "user",
                                onOpen = onOpenAttachment,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                            )
                        }
                        if(!(item.event.str("type") == "user" && item.event.str("content").isBlank() && eventAttachments.isNotEmpty())) {
                            val eventType = item.event.str("type")
                            val eventId = item.event.str("id")
                            val turnOpId = item.event.str("operation_id").removeSuffix(":reply")
                            val itemPendingProposals = if (eventType == "reply" && turnOpId.isNotBlank()) {
                                pendingProposalsByOp[turnOpId].orEmpty()
                            } else emptyList()
                            val matchedDraft = if (eventType == "reply" && turnOpId.isNotBlank()) {
                                m.allPersonalDrafts.firstOrNull { it.operationId == turnOpId }
                            } else null
                            val chatActionsReady = !m.busy && !m.diagnosing && status !in active
                            TodayMessage(
                                type = eventType,
                                content = item.event.str("content"),
                                notice = item.notice,
                                onOpenTask = { id -> m.selectedTask = id; m.tab = 2 },
                                onOpenSchedules = onOpenSchedules,
                                attachedGroups = item.attachedGroups,
                                isGroupExpanded = { expandedGroups[it] == true },
                                onToggleGroup = { groupId, expanded ->
                                    expandedGroups[groupId] = expanded
                                    if (expanded && itemIndex == items.lastIndex) onRevealBottom()
                                },
                                onPreviewHtml = onPreviewHtml,
                                onQuoteReply = onQuoteReply,
                                onTriggerAlarmAction = m::executeChatAlarmAction,
                                replyOperationId = item.event.str("operation_id"),
                                onUndoOperation = m::undoChatOperation,
                                onOpenToday = { m.tab = 1 },
                                pendingProposals = itemPendingProposals,
                                onResolveProposal = m::proposal,
                                actionsEnabled = chatActionsReady,
                                onRegenerate = if ((eventType == "reply" || eventType == "error") && eventId.isNotBlank()) {
                                    { m.regenerateMessage(eventId) }
                                } else null,
                                onEditResend = if (eventType == "user" && eventId.isNotBlank()) {
                                    { m.beginEditUserMessage(item.event) }
                                } else null,
                                onDeleteMessage = if (eventType in setOf("user", "reply", "error")) {
                                    { m.deleteChatItem(item.rawIndices) }
                                } else null,
                                onExportBubble = if (eventType == "reply") {
                                    { format ->
                                        m.exportChatReply(item.event.str("content"), format) { generatedAsset ->
                                            onOpenAttachment(generatedAsset)
                                        }
                                    }
                                } else null,
                            )
                            if (matchedDraft != null) {
                                ChatPersonalDraftCard(
                                    draft = matchedDraft,
                                    attachmentStore = m.runtime.attachmentStore,
                                    busy = m.busy || status in active,
                                    onQuickConfirm = { facts, awards -> m.confirmPersonalDraft(matchedDraft.id, facts, awards) },
                                    onOpenEditor = { onReviewDraft(matchedDraft.id) },
                                    onDismissDraft = { m.dismissPersonalDraft(matchedDraft.id) },
                                    onOpenAwards = { m.tab = 3; m.openFile("awards/index.md") },
                                )
                            }
                            if (itemIndex == items.lastIndex && item.event.str("type") == "reply" && status !in active && matchedDraft == null) {
                                val followUps = remember(item.event.str("content")) { FollowUpSuggester.suggest(item.event.str("content")) }
                                FollowUpChipsBar(
                                    suggestions = followUps,
                                    enabled = !m.busy && !m.diagnosing,
                                    onPick = { suggestion ->
                                        m.input = suggestion
                                        m.send()
                                    },
                                )
                            }
                        }
                        val tailEventId = chatEvents.getOrNull(item.rawIndices.last)?.str("id").orEmpty()
                        val boundary = boundariesByAfterId[tailEventId]
                        if (boundary != null) {
                            ChatSegmentDividerAndCard(
                                boundary = boundary,
                                busy = m.busy || status in active,
                                onToggleBridge = { bridged -> m.toggleSegmentBridge(tailEventId, bridged, boundary) },
                                onConfirmCandidates = { ids -> m.confirmSegmentMemoryCandidates(tailEventId, ids) },
                                onDismissCandidates = { m.dismissSegmentMemoryCandidates(tailEventId) },
                            )
                        }
                    }
                }
                if (status in active) {
                    item(key = "live_thinking_bubble") {
                        LiveThinkingOrStreamingBubble(
                            live = liveProgress,
                            onCancel = m::cancelChat,
                        )
                    }
                }
            }
        }
        if(m.data.str("error").isNotBlank()) {
            Surface(
                color = TodayPalette.Warning.container,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, TodayPalette.Warning.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        m.data.str("error"),
                        color = TodayPalette.Warning.text,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = { m.error = null },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.defaultMinSize(minWidth = 28.dp, minHeight = 28.dp),
                    ) { Text("✕", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Warning.text) }
                }
            }
        }
        if(status in active || status in setOf("failed", "interrupted")) {
            val isActive = status in active
            val barTone = if(isActive) TodayPalette.Running else TodayPalette.Warning
            Surface(
                color = barTone.container,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, barTone.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if(isActive) "主助理正在处理…" else "上条请求未完成",
                        style = MaterialTheme.typography.labelLarge,
                        color = barTone.text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if(isActive) TextButton(onClick = m::cancelChat) { Text("停止") }
                    if(status in setOf("failed", "interrupted")) TextButton(onClick = m::retry) { Text("确认重试上条消息") }
                }
            }
        }
    }
}

@Composable
private fun InAppReminderBubble(
    alert: InAppReminderAlert,
    busy: Boolean,
    onComplete: () -> Unit,
    onSnooze: () -> Unit,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val badgeLabel = when {
        alert.isTest -> "通知气泡自检"
        alert.kind == ReminderKind.TODO -> "待办到期提醒"
        alert.kind == ReminderKind.BRIEFING -> "早晚报提醒"
        alert.kind == ReminderKind.COURSE -> "课前提醒"
        else -> "定时任务提醒"
    }
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.5.dp, TodayPalette.Primary),
        shadowElevation = 10.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(8.dp).background(TodayPalette.Primary, CircleShape))
                Text(
                    badgeLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = TodayPalette.Primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 28.dp),
                ) { Text("关闭") }
            }
            Text(
                alert.title,
                style = MaterialTheme.typography.titleMedium,
                color = TodayPalette.Ink,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (alert.body.isNotBlank()) {
                Text(
                    alert.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.InkSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (alert.kind == ReminderKind.TODO && !alert.isTest) {
                    FilledTonalButton(
                        onClick = onComplete,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("完成") }
                    TextButton(
                        onClick = onSnooze,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("延后15分") }
                    TextButton(
                        onClick = onOpen,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("查看待办") }
                } else {
                    FilledTonalButton(
                        onClick = onOpen,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("查看") }
                    TextButton(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.defaultMinSize(minHeight = 34.dp),
                    ) { Text("知道了") }
                }
            }
        }
    }
}

@Composable
private fun Today(
    m: LocalViewModel,
    add: () -> Unit,
    editBriefing: () -> Unit,
    briefingVersion: Int,
    onRequestNotificationPermission: () -> Unit = {},
    onOpenConnectors: () -> Unit = {},
    onOpenWidgetManager: () -> Unit = {},
    onOpenInteractiveCard: (InteractiveCard) -> Unit = {},
    onOpenTimetable: () -> Unit = {},
) {
    val allTodos = m.data.rows("todos")
    val orderedTodos = TodoDates.currentTodos(allTodos)
    val pendingTodos = orderedTodos.filter { it.str("status") != "done" }
    val doneTodos = orderedTodos.filter { it.str("status") == "done" }
    val proposals = m.data.rows("proposals").filter { it.str("status") == "pending" }
    val activeMemoriesCount = m.data.rows("active_memories").size
    val reminderSummary = m.reminderSummary
    val todayCtx = LocalContext.current
    val foldPrefs = remember(todayCtx) { TodayFoldPrefs(todayCtx) }
    val todayListState = rememberLazyListState()
    var openedSwipeTodoId by remember { mutableStateOf<String?>(null) }
    var activeLongPressTodo by remember { mutableStateOf<LongPressTodoTarget?>(null) }
    LaunchedEffect(todayListState.isScrollInProgress) {
        if (todayListState.isScrollInProgress && openedSwipeTodoId != null) {
            openedSwipeTodoId = null
        }
    }
    var expressExpanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_EXPRESS, defaultExpanded = false)) }
    var alarmsExpanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_ALARMS, defaultExpanded = false)) }
    var widgetsExpanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_WIDGETS, defaultExpanded = false)) }
    var cardsExpanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_INTERACTIVE_CARDS, defaultExpanded = false)) }
    var todosExpanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_TODOS, defaultExpanded = true)) }
    var doneTodosExpanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_DONE_TODOS, defaultExpanded = false)) }
    var editTitleId by remember { mutableStateOf<String?>(null) }
    var editTitleText by remember { mutableStateOf("") }
    var reminderId by remember { mutableStateOf<String?>(null) }
    var reminderText by remember { mutableStateOf("") }
    var editDueId by remember { mutableStateOf<String?>(null) }
    var editDueRaw by remember { mutableStateOf("") }
    var editDueAt by remember { mutableStateOf("") }
    if(editTitleId != null) AlertDialog(
        onDismissRequest = { editTitleId = null },
        title = { Text("编辑待办标题") },
        text = {
            OutlinedTextField(
                value = editTitleText,
                onValueChange = { editTitleText = it },
                label = { Text("待办内容") },
                singleLine = false,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { m.updateTodoTitle(editTitleId!!, editTitleText); editTitleId = null },
                enabled = editTitleText.isNotBlank() && !m.busy,
            ) { Text("保存标题") }
        },
        dismissButton = { TextButton(onClick = { editTitleId = null }) { Text("返回") } },
    )
    if(reminderId != null) AlertDialog(onDismissRequest = { reminderId = null }, title = { Text("设置提醒提前量或时间") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("可填写提前量（如「提前15分钟」「提前1小时」「准时」）或当天具体时间（如「08:30」）。开启通知权限后将按此安排本地提醒。", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(reminderText, { reminderText = it }, label = { Text("例如：提前30分钟") }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp))
    } }, confirmButton = { TextButton(onClick = { m.setReminder(reminderId!!, reminderText); reminderId = null }, enabled = reminderText.isNotBlank() && !m.busy) { Text("保存提醒") } }, dismissButton = { TextButton(onClick = { reminderId = null }) { Text("返回") } })
    if(editDueId != null) AlertDialog(
        onDismissRequest = { editDueId = null },
        title = { Text("修改待办时间") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("可同时保留时间原文与推算后的绝对日期时间；保存后会自动更新本地到期提醒（留空表示不设提醒）。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                OutlinedTextField(
                    value = editDueRaw,
                    onValueChange = { next ->
                        val prevAuto = TodoTimeResolver.resolve(editDueRaw)
                        editDueRaw = next
                        if (editDueAt.isBlank() || editDueAt == prevAuto) editDueAt = TodoTimeResolver.resolve(next)
                    },
                    label = { Text("时间原文（例如：明天上午 9 点）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
                OutlinedTextField(
                    value = editDueAt,
                    onValueChange = { editDueAt = it },
                    label = { Text("绝对时间（例如：2026-11-22 09:00，可手动改）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
                val autoResolved = TodoTimeResolver.resolve(editDueRaw)
                if (autoResolved.isNotBlank() && autoResolved != editDueAt) {
                    TextButton(
                        onClick = { editDueAt = autoResolved },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) { Text("按原文重新推算：$autoResolved") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { m.updateTodoDue(editDueId!!, editDueRaw, editDueAt); editDueId = null }, enabled = !m.busy) { Text("保存时间") }
        },
        dismissButton = { TextButton(onClick = { editDueId = null }) { Text("返回") } },
    )
    activeLongPressTodo?.let { target ->
        TodoFloatingContextOverlay(
            target = target,
            onDismiss = { activeLongPressTodo = null },
            onEditTitle = {
                activeLongPressTodo = null
                editTitleId = target.id
                editTitleText = target.title
            },
            onEditDue = {
                activeLongPressTodo = null
                editDueId = target.id
                editDueRaw = target.due
                editDueAt = target.dueAt
            },
            onSetReminder = {
                activeLongPressTodo = null
                reminderId = target.id
                reminderText = target.reminderText
            },
            onSnooze = {
                activeLongPressTodo = null
                m.snoozeTodo(target.id, 15)
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = todayListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "today_timetable") {
                TodayTimetableCard(onOpenTimetable = onOpenTimetable)
            }
            if (m.connectorsSnapshot.alarmClock.savedAlarms.isNotEmpty()) {
                item(key = "today_alarms") {
                    TodayAlarmsCard(
                        alarms = m.connectorsSnapshot.alarmClock.savedAlarms,
                        expanded = alarmsExpanded,
                        onToggleExpanded = {
                            alarmsExpanded = !alarmsExpanded
                            foldPrefs.setExpanded(TodayFoldPrefs.KEY_ALARMS, alarmsExpanded)
                        },
                        onRetrigger = m::retriggerSavedAlarm,
                        onRemove = m::removeSavedAlarm,
                        onOpenConnectors = onOpenConnectors,
                    )
                }
            }
            if (m.connectorsSnapshot.taobao.enabled && m.connectorsSnapshot.taobao.items.isNotEmpty()) {
                item(key = "today_express") {
                    TodayExpressCard(
                        items = m.connectorsSnapshot.taobao.items,
                        expanded = expressExpanded,
                        onToggleExpanded = {
                            expressExpanded = !expressExpanded
                            foldPrefs.setExpanded(TodayFoldPrefs.KEY_EXPRESS, expressExpanded)
                        },
                        onTogglePicked = m::toggleExpressPicked,
                        onOpenConnectors = onOpenConnectors,
                    )
                }
            }
            if (!reminderSummary.systemStatus.notificationsEnabled && reminderSummary.blockedCount > 0) {
                item(key = "notif_warning") {
                    Surface(
                        color = TodayPalette.Warning.container,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.Warning.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "有 ${reminderSummary.blockedCount} 条待生效提醒，但系统通知权限未开启。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Warning.text,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onRequestNotificationPermission,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text("开启通知权限") }
                        }
                    }
                }
            } else if (reminderSummary.systemStatus.notificationsEnabled && !reminderSummary.systemStatus.overlayAllowed && reminderSummary.scheduledCount > 0) {
                item(key = "overlay_tip") {
                    Surface(
                        color = TodayPalette.CardSoft,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "如需离开应用后在桌面或其他 App 顶部也弹出悬浮提醒卡片，可开启「悬浮窗」或系统「横幅通知」。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        if (!LocalReminderScheduler.openOverlaySettings(todayCtx)) m.error = "打开悬浮窗设置失败"
                                    },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                ) { Text("开启应用外悬浮弹窗 ›") }
                                TextButton(
                                    onClick = {
                                        if (!LocalReminderScheduler.openTodoChannelSettings(todayCtx)) m.error = "打开通知渠道设置失败"
                                    },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                    modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                                ) { Text("横幅设置 ›") }
                            }
                        }
                    }
                }
            }
            item(key = "todos_header") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp)
                        .clickable {
                            todosExpanded = !todosExpanded
                            foldPrefs.setExpanded(TodayFoldPrefs.KEY_TODOS, todosExpanded)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("今日待办", style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink)
                    val todoCountTag = when {
                        doneTodos.isNotEmpty() -> "${pendingTodos.size}/${orderedTodos.size}"
                        pendingTodos.isNotEmpty() -> "${pendingTodos.size}"
                        else -> ""
                    }
                    if (todoCountTag.isNotEmpty()) {
                        Text(todoCountTag, style = MaterialTheme.typography.labelMedium, color = TodayPalette.Muted)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (todosExpanded) "收起 ▴" else "展开 ▾",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                    TextButton(
                        onClick = add,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("＋待办", fontWeight = FontWeight.Medium) }
                }
            }
            if (todosExpanded && pendingTodos.isEmpty() && doneTodos.isEmpty()) item(key = "todos_empty") {
                Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                    Text("还没有待办，点击“＋待办”记录，或长按待办编辑、左滑删除。", color = TodayPalette.Muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
                }
            }
            if (todosExpanded) items(pendingTodos, key = { "todo:${it.str("id")}" }) { todo ->
                val todoId = todo.str("id")
                val key = "${ReminderKind.TODO.name}:$todoId"
                val scheduledPlan = reminderSummary.scheduledPlans[key]
                val candidatePlan = reminderSummary.candidatePlans[key]
                val dueClean = todo.str("due_at").ifBlank { todo.str("due") }.ifBlank { "未设时间" }
                val remindTag = when {
                    scheduledPlan != null -> " · 提醒 ${scheduledPlan.triggerLabel}"
                    candidatePlan != null && !reminderSummary.systemStatus.notificationsEnabled -> " · 通知未开"
                    else -> ""
                }
                TactileTodoCard(
                    modifier = Modifier.animateItem(
                        placementSpec = spring(
                            stiffness = Spring.StiffnessMediumLow,
                            dampingRatio = Spring.DampingRatioNoBouncy,
                        ),
                    ),
                    title = todo.str("title"),
                    subtitle = dueClean + remindTag,
                    subtitleColor = when {
                        scheduledPlan != null -> TodayPalette.Success.text
                        dueClean != "未设时间" -> TodayPalette.Primary
                        else -> TodayPalette.Muted
                    },
                    checked = false,
                    isSwipeOpen = openedSwipeTodoId == todoId,
                    onSwipeOpenChange = { open ->
                        openedSwipeTodoId = if (open) todoId else if (openedSwipeTodoId == todoId) null else openedSwipeTodoId
                    },
                    onToggleDone = {
                        openedSwipeTodoId = null
                        m.todoDone(todoId, it)
                    },
                    onLongPressOpen = {
                        openedSwipeTodoId = null
                        activeLongPressTodo = LongPressTodoTarget(
                            id = todoId,
                            title = todo.str("title"),
                            subtitle = dueClean + remindTag,
                            subtitleColor = when {
                                scheduledPlan != null -> TodayPalette.Success.text
                                dueClean != "未设时间" -> TodayPalette.Primary
                                else -> TodayPalette.Muted
                            },
                            checked = false,
                            canSnooze = scheduledPlan != null || candidatePlan != null,
                            due = todo.str("due"),
                            dueAt = todo.str("due_at"),
                            reminderText = todo.str("reminder_text"),
                        )
                    },
                    onDelete = {
                        openedSwipeTodoId = null
                        m.deleteTodoWithUndo(todoId)
                    },
                )
            }
            if (todosExpanded && doneTodos.isNotEmpty()) {
                item(key = "done_todos_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                doneTodosExpanded = !doneTodosExpanded
                                foldPrefs.setExpanded(TodayFoldPrefs.KEY_DONE_TODOS, doneTodosExpanded)
                            }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "已完成 (${doneTodos.size})",
                            style = MaterialTheme.typography.labelLarge,
                            color = TodayPalette.Muted,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            if (doneTodosExpanded) "收起 ▴" else "展开 ▾",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Muted,
                        )
                    }
                }
                if (doneTodosExpanded) {
                    items(doneTodos, key = { "todo:${it.str("id")}" }) { todo ->
                        val todoId = todo.str("id")
                        TactileTodoCard(
                            modifier = Modifier.animateItem(
                                placementSpec = spring(
                                    stiffness = Spring.StiffnessMediumLow,
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                ),
                            ),
                            title = todo.str("title"),
                            subtitle = "已完成",
                            subtitleColor = TodayPalette.Muted,
                            checked = true,
                            isSwipeOpen = openedSwipeTodoId == todoId,
                            onSwipeOpenChange = { open ->
                                openedSwipeTodoId = if (open) todoId else if (openedSwipeTodoId == todoId) null else openedSwipeTodoId
                            },
                            onToggleDone = {
                                openedSwipeTodoId = null
                                m.todoDone(todoId, it)
                            },
                            onLongPressOpen = {
                                openedSwipeTodoId = null
                                activeLongPressTodo = LongPressTodoTarget(
                                    id = todoId,
                                    title = todo.str("title"),
                                    subtitle = "已完成",
                                    subtitleColor = TodayPalette.Muted,
                                    checked = true,
                                    canSnooze = false,
                                    due = todo.str("due"),
                                    dueAt = todo.str("due_at"),
                                    reminderText = todo.str("reminder_text"),
                                )
                            },
                            onDelete = {
                                openedSwipeTodoId = null
                                m.deleteTodoWithUndo(todoId)
                            },
                        )
                    }
                }
            }
            if(proposals.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("待确认的记忆建议（${proposals.size}）", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                        TextButton(
                            onClick = { m.closeFile(); m.openMemoryHub = true; m.tab = 3 },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("记忆管理 ›") }
                    }
                }
                items(proposals) { p ->
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TodayPalette.Warning.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                StatusBadge(p.str("memory_category_label").ifBlank { "个人事实" }, TodayPalette.Running)
                                StatusBadge(p.str("scope_label").ifBlank { MemoryTaxonomy.scopeLabel(p.str("path")) }, TodayPalette.Neutral)
                            }
                            Text(p.str("path"), style = MaterialTheme.typography.labelLarge, color = TodayPalette.Primary, fontWeight = FontWeight.SemiBold)
                            Text(p.str("action_summary").ifBlank { p.str("content") }, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink, maxLines = 6)
                            Text("来源：${p.str("source")}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                            if(p.str("proposal_conflict") == "true") {
                                Surface(color = TodayPalette.Danger.container, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, TodayPalette.Danger.border)) {
                                    Text("原文已更新或归档，这份旧建议不可直接覆盖。请先查看当前原文或忽略。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text, modifier = Modifier.padding(10.dp))
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { m.proposal(p.str("id"), true) }, enabled = !m.busy && p.str("can_apply") == "true") { Text("确认保存") }
                                if(p.str("document_status") != "absent") TextButton(onClick = { m.openFile(p.str("path")); m.tab = 3 }, enabled = !m.busy) { Text("查看原文") }
                                TextButton(onClick = { m.proposal(p.str("id"), false) }, enabled = !m.busy) { Text("忽略") }
                            }
                        }
                    }
                }
            }
            if (m.liveWidgets.isNotEmpty()) {
                item(key = "today_live_widgets") {
                    TodayLiveWidgetsSection(
                        widgets = m.liveWidgets,
                        expanded = widgetsExpanded,
                        onToggleExpanded = {
                            widgetsExpanded = !widgetsExpanded
                            foldPrefs.setExpanded(TodayFoldPrefs.KEY_WIDGETS, widgetsExpanded)
                        },
                        onToggleHabit = m::toggleHabitWidget,
                        onPomodoroComplete = m::recordPomodoroWidget,
                        onRunQuickPrompt = { q ->
                            m.tab = 0
                            m.input = q
                            m.send()
                        },
                        onManage = onOpenWidgetManager,
                    )
                }
            }
            item(key = "today_interactive_cards") {
                TodayInteractiveCardsSection(
                    cards = m.interactiveCards,
                    expanded = cardsExpanded,
                    canSyncCloud = m.computer.isReady,
                    syncBusy = m.cardsSyncBusy,
                    onToggleExpanded = {
                        cardsExpanded = !cardsExpanded
                        foldPrefs.setExpanded(TodayFoldPrefs.KEY_INTERACTIVE_CARDS, cardsExpanded)
                    },
                    onOpenCard = onOpenInteractiveCard,
                    onAddTemplate = { tplId -> m.addInteractiveCardFromTemplate(tplId) },
                    onSyncCloud = m::syncInteractiveCards,
                    onRemoveCard = { cid -> m.removeInteractiveCard(cid) },
                )
            }
            item(key = "briefing_summary") {
                BriefingPreferenceSummary(
                    version = briefingVersion,
                    edit = editBriefing,
                    summary = reminderSummary,
                    onToggleEnabled = m::setBriefingEnabled,
                    onToggleAutoExecute = m::setBriefingAutoExecute,
                )
            }
            item {
                Surface(
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp).clickable {
                        m.closeFile(); m.openMemoryHub = true; m.tab = 3
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("长期记忆", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                            Text(
                                "当前生效 $activeMemoriesCount 条" + if (proposals.isNotEmpty()) " · 待确认 ${proposals.size} 条" else " · 可按条修改、停用或查看变更记录",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                            )
                        }
                        Text("记忆管理 ›", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

private data class LongPressTodoTarget(
    val id: String,
    val title: String,
    val subtitle: String,
    val subtitleColor: Color,
    val checked: Boolean,
    val canSnooze: Boolean,
    val due: String,
    val dueAt: String,
    val reminderText: String,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TactileTodoCard(
    title: String,
    subtitle: String,
    subtitleColor: Color,
    checked: Boolean,
    isSwipeOpen: Boolean,
    onSwipeOpenChange: (Boolean) -> Unit,
    onToggleDone: (Boolean) -> Unit,
    onLongPressOpen: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val revealWidthPx = with(density) { 84.dp.toPx() }
    val fullSwipePx = with(density) { 172.dp.toPx() }
    val offsetX = remember { Animatable(0f) }
    var isDragging by remember { mutableStateOf(false) }

    LaunchedEffect(isSwipeOpen, isDragging) {
        if (!isDragging) {
            val target = if (isSwipeOpen) -revealWidthPx else 0f
            if (kotlin.math.abs(offsetX.value - target) > 0.5f) {
                offsetX.animateTo(target, spring(dampingRatio = 0.82f, stiffness = 520f))
            }
        }
    }

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 520f),
        label = "todoTouchScale",
    )
    val swipeProgress = (-offsetX.value / revealWidthPx).coerceIn(0f, 1f)

    Box(modifier = modifier.fillMaxWidth()) {
        if (offsetX.value < -1f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFFDC2626).copy(alpha = 0.25f + 0.75f * swipeProgress))
                    .clickable {
                        onSwipeOpenChange(false)
                        onDelete()
                    }
                    .padding(end = 22.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text(
                    text = if (offsetX.value <= -fullSwipePx) "松手删除" else "删除",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.graphicsLayer {
                        val s = 0.82f + 0.18f * swipeProgress
                        scaleX = s
                        scaleY = s
                        alpha = swipeProgress
                    },
                )
            }
        }
        Surface(
            color = if (checked) TodayPalette.CardSoft else TodayPalette.CardPure,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, if (checked) TodayPalette.BorderSoft else TodayPalette.BorderSubtle),
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                .draggable(
                    orientation = Orientation.Horizontal,
                    onDragStarted = {
                        isDragging = true
                        if (!isSwipeOpen) onSwipeOpenChange(true)
                    },
                    state = rememberDraggableState { delta ->
                        scope.launch {
                            offsetX.snapTo((offsetX.value + delta).coerceIn(-fullSwipePx * 1.12f, 0f))
                        }
                    },
                    onDragStopped = {
                        isDragging = false
                        when {
                            offsetX.value <= -fullSwipePx -> {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                scope.launch {
                                    offsetX.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 560f))
                                }
                                onSwipeOpenChange(false)
                                onDelete()
                            }
                            offsetX.value <= -revealWidthPx * 0.42f -> {
                                onSwipeOpenChange(true)
                                scope.launch {
                                    offsetX.animateTo(-revealWidthPx, spring(dampingRatio = 0.82f, stiffness = 520f))
                                }
                            }
                            else -> {
                                onSwipeOpenChange(false)
                                scope.launch {
                                    offsetX.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = 520f))
                                }
                            }
                        }
                    },
                )
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = {
                        if (isSwipeOpen || offsetX.value < -2f) onSwipeOpenChange(false)
                    },
                    onLongClick = {
                        onSwipeOpenChange(false)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPressOpen()
                    },
                ),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = if (checked) 8.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked, {
                    onSwipeOpenChange(false)
                    onToggleDone(it)
                })
                Column(
                    Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (checked) TodayPalette.Muted else TodayPalette.Ink,
                        textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = subtitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun TodoFloatingContextOverlay(
    target: LongPressTodoTarget,
    onDismiss: () -> Unit,
    onEditTitle: () -> Unit,
    onEditDue: () -> Unit,
    onSetReminder: () -> Unit,
    onSnooze: () -> Unit,
) {
    var entered by remember(target.id) { mutableStateOf(false) }
    LaunchedEffect(target.id) { entered = true }
    val cardScale by animateFloatAsState(
        targetValue = if (entered) 1.035f else 0.96f,
        animationSpec = spring(dampingRatio = 0.56f, stiffness = 420f),
        label = "floatingTodoScale",
    )
    val backdropAlpha by animateFloatAsState(
        targetValue = if (entered) 0.34f else 0f,
        label = "floatingTodoDim",
    )
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = backdropAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(18.dp),
                    shadowElevation = 16.dp,
                    border = BorderStroke(1.5.dp, TodayPalette.Primary.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { scaleX = cardScale; scaleY = cardScale },
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = target.checked, onCheckedChange = null)
                        Column(
                            Modifier
                                .weight(1f)
                                .padding(start = 8.dp, end = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = target.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = TodayPalette.Ink,
                                textDecoration = if (target.checked) TextDecoration.LineThrough else TextDecoration.None,
                            )
                            Text(
                                text = target.subtitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = target.subtitleColor,
                            )
                        }
                    }
                }
                Surface(
                    color = Color(0xFF1F242D),
                    contentColor = Color.White,
                    shape = RoundedCornerShape(14.dp),
                    shadowElevation = 10.dp,
                ) {
                    Row(
                        modifier = Modifier.height(IntrinsicSize.Min).padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CapsuleMenuAction("编辑标题", onEditTitle)
                        CapsuleDivider()
                        CapsuleMenuAction("改时间", onEditDue)
                        CapsuleDivider()
                        CapsuleMenuAction("设提醒", onSetReminder)
                        if (target.canSnooze && !target.checked) {
                            CapsuleDivider()
                            CapsuleMenuAction("延后15分", onSnooze)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CapsuleMenuAction(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        modifier = Modifier.defaultMinSize(minHeight = 38.dp),
    ) {
        Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun CapsuleDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(16.dp)
            .background(Color.White.copy(alpha = 0.16f)),
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun Work(
    m: LocalViewModel,
    workTab: Int,
    onWorkTab: (Int) -> Unit,
    onRequestNotificationPermission: () -> Unit = {},
    onOpenRoutineTemplates: () -> Unit = {},
) {
    val tasks = m.data.rows("tasks"); val task = tasks.find { it.str("id") == m.selectedTask }
    val schedules = m.data.rows("schedules")
    val reminderSummary = m.reminderSummary
    var follow by rememberSaveable(m.selectedTask) { mutableStateOf("") }
    var showTaskPrompt by rememberSaveable(m.selectedTask) { mutableStateOf(false) }
    var showTaskHistory by rememberSaveable(m.selectedTask) { mutableStateOf(false) }
    var showFollow by rememberSaveable(m.selectedTask) { mutableStateOf(false) }
    var showArchivedTasks by rememberSaveable { mutableStateOf(false) }
    var onlyOngoingTasks by rememberSaveable { mutableStateOf(false) }
    var detailTab by rememberSaveable(m.selectedTask) { mutableIntStateOf(0) }
    var dbgFilter by rememberSaveable(m.selectedTask) { mutableStateOf("all") }
    var steerText by rememberSaveable(m.selectedTask) { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        if(task == null) {
            TaskModeSelector(workTab, onWorkTab)
            if (workTab == 2) {
                PcKnowledgePanel(m)
            } else if (workTab == 3) {
                RealtimeDebugPanel(m)
            } else if(workTab == 1) {
                var expandedScheduleId by rememberSaveable { mutableStateOf<String?>(null) }
                val hasActiveSchedule = schedules.any { it.str("status") == "active" }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "schedule_templates_bar") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("定时任务（${schedules.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted)
                            TextButton(
                                onClick = onOpenRoutineTemplates,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp),
                            ) { Text("模板库 ›", style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                    if (!reminderSummary.systemStatus.notificationsEnabled && hasActiveSchedule) {
                        item(key = "schedule_notif_warn") {
                            Surface(
                                color = TodayPalette.Warning.container,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, TodayPalette.Warning.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text("系统通知权限未开启，定时提醒暂不会弹出。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Warning.text, modifier = Modifier.weight(1f))
                                    TextButton(onClick = onRequestNotificationPermission, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("开启") }
                                }
                            }
                        }
                    }
                    if (schedules.isEmpty()) item(key = "schedule_empty") {
                        Surface(
                            color = TodayPalette.CardPure.copy(alpha = 0.9f),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "暂无定时任务，点右上角「＋」新建，或在对话里说周期性安排。",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Muted,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                    items(schedules, key = { it.str("id") }) { s ->
                        val scheduleId = s.str("id")
                        val isActive = s.str("status") == "active"
                        val autoExec = s.str("auto_execute") == "true"
                        val expanded = expandedScheduleId == scheduleId
                        val key = "${ReminderKind.SCHEDULE.name}:$scheduleId"
                        val plan = reminderSummary.scheduledPlans[key]
                        val candidate = reminderSummary.candidatePlans[key]
                        val reason = reminderSummary.unscheduledReasons[key]
                        val triggerShort = when {
                            !isActive -> "已暂停"
                            plan != null -> "下次 ${plan.triggerLabel}"
                            candidate != null && !reminderSummary.systemStatus.notificationsEnabled -> "通知未开"
                            else -> reason ?: "未排程"
                        }
                        val metaLine = buildString {
                            append(s.str("schedule"))
                            append(" · ")
                            append(triggerShort)
                            if (autoExec) append(" · AI执行")
                        }
                        Surface(
                            color = TodayPalette.CardPure,
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, if (isActive) ScheduleTone.border else TodayPalette.BorderSubtle),
                            modifier = Modifier.fillMaxWidth().clickable {
                                expandedScheduleId = if (expanded) null else scheduleId
                            },
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            s.str("title"),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isActive) TodayPalette.Ink else TodayPalette.Muted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            metaLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = when {
                                                !isActive -> TodayPalette.Muted
                                                plan != null -> ScheduleTone.text
                                                else -> TodayPalette.Warning.text
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Switch(
                                        checked = isActive,
                                        onCheckedChange = { m.setScheduleActive(scheduleId, it) },
                                        enabled = !m.busy,
                                    )
                                }
                                AnimatedVisibility(visible = expanded) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        HorizontalDivider(color = TodayPalette.BorderSoft)
                                        if (s.str("prompt").isNotBlank() && s.str("prompt") != s.str("title")) {
                                            Text(
                                                s.str("prompt"),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TodayPalette.InkSecondary,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (s.str("last_triggered_at").isNotBlank()) {
                                            Text(
                                                "上次：${s.str("last_triggered_at")} · ${s.str("last_outcome")}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TodayPalette.Muted,
                                            )
                                        }
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text("到点自动调用模型执行", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                                            Switch(
                                                checked = autoExec,
                                                onCheckedChange = { m.setScheduleAutoExecute(scheduleId, it) },
                                                enabled = !m.busy,
                                            )
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                            TextButton(
                                                onClick = { m.deleteSchedule(scheduleId); expandedScheduleId = null },
                                                enabled = !m.busy,
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(30.dp),
                                            ) { Text("移除", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Danger.text) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val ongoingStatuses = setOf("running", "queued", "cancelling", "waiting_computer")
                val rawActive = tasks.filterNot { it.isTaskArchived() }.asReversed()
                val ongoingCount = rawActive.count { it.str("status") in ongoingStatuses }
                val activeTasks = (if (onlyOngoingTasks) rawActive.filter { it.str("status") in ongoingStatuses } else rawActive)
                    .sortedBy { if (it.str("status") in ongoingStatuses) 0 else 1 }
                val archivedTasks = tasks.filter { it.isTaskArchived() }.asReversed()
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (rawActive.isNotEmpty()) item(key = "ongoing-filter-bar") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(
                                selected = !onlyOngoingTasks,
                                onClick = { onlyOngoingTasks = false },
                                label = { Text("全部 (${rawActive.size})") },
                            )
                            FilterChip(
                                selected = onlyOngoingTasks,
                                onClick = { onlyOngoingTasks = true },
                                label = { Text("进行中 ($ongoingCount)") },
                            )
                        }
                    }
                    if(activeTasks.isEmpty() && archivedTasks.isEmpty()) item {
                        Surface(
                            color = TodayPalette.CardPure.copy(alpha = 0.9f),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "在对话里说出需求即可自动分工，也可点右上角「＋」新建任务。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TodayPalette.InkSecondary,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    } else if (activeTasks.isEmpty()) item {
                        Text(
                            "暂无进行中或未归档任务",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.Muted,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                        )
                    }
                    items(activeTasks, key = { it.str("id") }) { t ->
                        val status = t.str("status")
                        val domainLabel = when(t.str("domain")) { "life" -> "生活"; "learning" -> "学习"; "projects" -> "项目"; else -> t.str("domain") }
                        val kindShort = when(t.str("kind")) { "coding" -> "电脑"; "research" -> "资料"; else -> "云端" }
                        val isPipe = (t["pipeline"] as? JsonPrimitive)?.booleanOrNull == true
                        val roleVal = t.str("role").ifBlank { "implement" }
                        val roleTag = when {
                            t.str("kind") != "coding" -> ""
                            isPipe -> " · 流水线"
                            roleVal == "explore" -> " · 只读探索"
                            roleVal == "plan" -> " · 规划"
                            roleVal == "verification" -> " · 只读验收"
                            else -> ""
                        }
                        val subtitle = compactTaskListSubtitle(t)
                        val canArchive = status !in setOf("running", "queued")
                        Surface(
                            color = TodayPalette.CardPure,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                            modifier = Modifier.fillMaxWidth().clickable { m.selectedTask = t.str("id") },
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        "$domainLabel · $kindShort$roleTag",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TodayPalette.Muted,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    )
                                    StatusBadge(label(status), TodayPalette.statusTone(status))
                                }
                                Text(
                                    t.str("title"),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = TodayPalette.Ink,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.InkSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f).padding(end = 6.dp),
                                    )
                                    if (canArchive) {
                                        TextButton(
                                            onClick = { m.setTaskArchived(t.str("id"), true) },
                                            enabled = !m.busy,
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(28.dp),
                                        ) {
                                            Text("归档", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (archivedTasks.isNotEmpty()) {
                        item(key = "archived-header") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp)
                                    .clickable { showArchivedTasks = !showArchivedTasks },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "已归档（${archivedTasks.size}）",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TodayPalette.Muted,
                                )
                                Text(
                                    if (showArchivedTasks) "收起" else "展开",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TodayPalette.Primary,
                                )
                            }
                        }
                        if (showArchivedTasks) {
                            items(archivedTasks, key = { "arch-" + it.str("id") }) { t ->
                                val status = t.str("status")
                                val subtitle = compactTaskListSubtitle(t)
                                Surface(
                                    color = TodayPalette.CardSoft,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                    modifier = Modifier.fillMaxWidth().clickable { m.selectedTask = t.str("id") },
                                ) {
                                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(
                                                t.str("title"),
                                                style = MaterialTheme.typography.titleSmall,
                                                color = TodayPalette.InkSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                                            )
                                            StatusBadge(label(status), TodayPalette.Neutral)
                                        }
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(
                                                text = subtitle,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TodayPalette.Muted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f).padding(end = 6.dp),
                                            )
                                            TextButton(
                                                onClick = { m.setTaskArchived(t.str("id"), false) },
                                                enabled = !m.busy,
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(26.dp),
                                            ) {
                                                Text("取消归档", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val taskId = task.str("id")
            val taskStatus = task.str("status")
            val isRemoteOngoing = taskStatus in active || taskStatus == "waiting_computer"
            val tone = TodayPalette.statusTone(taskStatus)
            val answer = if(task.str("kind") in setOf("general", "research")) taskContinuationResult(task) else task.str("result")
            val domainLabel = when(task.str("domain")) { "life" -> "生活领域"; "learning" -> "学习领域"; "projects" -> "项目领域"; else -> task.str("domain") }
            val kindLabel = when(task.str("kind")) { "general" -> "云端文本"; "research" -> "资料整理"; "coding" -> "电脑编程"; else -> task.str("kind") }
            val isPipe = (task["pipeline"] as? JsonPrimitive)?.booleanOrNull == true
            val roleVal = task.str("role").ifBlank { "implement" }
            val roleLabel = when {
                isPipe -> "三阶段流水线"
                roleVal == "explore" -> "只读探索"
                roleVal == "plan" -> "方案规划"
                roleVal == "verification" -> "只读验收"
                else -> "开发"
            }
            val remoteProgress = m.codingProgress[taskId]
            val art = m.codingArtifacts[taskId] ?: m.runtime.computerArtifacts[taskId]
            val debugEventsCount = (remoteProgress?.events?.size ?: 0).coerceAtLeast(task.rows("events").size)

            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            StatusBadge(label(taskStatus), tone)
                            if (task.str("kind") == "coding") {
                                StatusBadge(roleLabel, TodayPalette.Neutral)
                            }
                            Text(
                                "$domainLabel · $kindLabel",
                                style = MaterialTheme.typography.labelMedium,
                                color = TodayPalette.Muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (task.isTaskArchived()) {
                                StatusBadge("已归档", TodayPalette.Neutral)
                            }
                        }
                        Text(task.str("title"), style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = detailTab == 0, onClick = { detailTab = 0 }, label = { Text("结果") })
                            if (task.str("kind") == "coding") {
                                FilterChip(
                                    selected = detailTab == 1,
                                    onClick = { detailTab = 1 },
                                    label = { Text("Diff (${art?.changedFiles?.size ?: 0})") },
                                )
                            }
                            FilterChip(
                                selected = detailTab == 2,
                                onClick = { detailTab = 2 },
                                label = { Text("过程调试 ($debugEventsCount)") },
                            )
                        }
                    }
                }
                if (detailTab == 1) {
                    if (art == null) {
                        item {
                            Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                                Text("暂无代码差异或测试日志（任务结束后自动汇总，也可在「结果」页点刷新产物）。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.InkSecondary, modifier = Modifier.padding(14.dp))
                            }
                        }
                    } else {
                        item {
                            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "工作区：${art.workspace.ifBlank { "独立工作区" }} · 变更 ${art.changedFiles.size} 个文件",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = TodayPalette.Primary,
                                    )
                                    art.changedFiles.take(20).forEach { f ->
                                        Text("${f.status}  ${f.path} (${f.size} B)", style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                                    }
                                    if (art.diff.isNotBlank()) {
                                        HorizontalDivider(color = TodayPalette.BorderSoft)
                                        SelectionContainer {
                                            Text(art.diff.take(10000), style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                                        }
                                    }
                                    if (art.testLog.isNotBlank()) {
                                        HorizontalDivider(color = TodayPalette.BorderSoft)
                                        Text("测试输出日志", style = MaterialTheme.typography.labelMedium, color = TodayPalette.InkSecondary)
                                        SelectionContainer {
                                            Text(art.testLog.take(8000), style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (detailTab == 2) {
                    item {
                        Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("执行角色：$roleLabel", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink)
                                    TextButton(
                                        onClick = {
                                            if (m.computer.mapped(taskId)) m.fetchComputer(taskId) else m.refresh()
                                        },
                                        enabled = !m.busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(26.dp),
                                    ) { Text("刷新进度", style = MaterialTheme.typography.labelSmall) }
                                }
                                val scopes = remoteProgress?.scopePaths?.takeIf { it.isNotEmpty() }
                                    ?: (task["scope_paths"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                                if (scopes.isNotEmpty()) {
                                    Text("限定目录：${scopes.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    listOf("all" to "全部", "tool" to "工具", "approval" to "审批", "state" to "状态").forEach { (k, lbl) ->
                                        FilterChip(selected = dbgFilter == k, onClick = { dbgFilter = k }, label = { Text(lbl) })
                                    }
                                }
                            }
                        }
                    }
                    val timeline = remoteProgress?.events?.takeIf { it.isNotEmpty() }
                    if (timeline != null) {
                        val filteredTimeline = timeline.filter { ev ->
                            when (dbgFilter) {
                                "tool" -> ev.tool.isNotBlank() || ev.type in setOf("tool_start", "tool_end")
                                "approval" -> ev.type.contains("approval") || ev.status in setOf("denied", "blocked", "waiting_approval")
                                "state" -> ev.type in setOf("steer", "state", "error")
                                else -> true
                            }
                        }
                        items(filteredTimeline.takeLast(60)) { ev ->
                            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(if (ev.tool.isNotBlank()) "${ev.type} · ${ev.tool}" else ev.type, style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary)
                                        if (ev.status.isNotBlank()) Text(ev.status, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                                    }
                                    if (ev.arguments.isNotBlank()) Text("args: ${ev.arguments}", style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = TodayPalette.InkSecondary)
                                    if (ev.content.isNotBlank()) Text(ev.content.take(800), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                                }
                            }
                        }
                    } else {
                        val localEvs = task.rows("events").filter { ev ->
                            val tp = ev.str("type")
                            when (dbgFilter) {
                                "tool" -> tp in setOf("tool_start", "tool_end")
                                "approval" -> tp.contains("approval")
                                "state" -> tp in setOf("state", "error", "steer")
                                else -> true
                            }
                        }
                        items(localEvs) { Bubble(it) }
                    }
                } else {
                if (isRemoteOngoing) {
                    val lastContent = remoteProgress?.events?.lastOrNull { it.content.isNotBlank() }?.content.orEmpty()
                    item {
                        Surface(color = TodayPalette.Running.container, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.Running.border), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = if (lastContent.isNotBlank()) "进行中 · $lastContent" else "任务进行中，实时状态同步中…",
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.Running.text,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
                val pendingApprovals = remoteProgress?.pendingApprovals?.filter { it.status == "pending" }.orEmpty()
                if (pendingApprovals.isNotEmpty()) {
                    items(pendingApprovals, key = { "apr-${it.tokenId}" }) { ap ->
                        Surface(color = TodayPalette.Warning.container, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.Warning.border), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("需要一次确认：${ap.tool}", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Warning.text, fontWeight = FontWeight.SemiBold)
                                if (ap.reason.isNotBlank()) Text(ap.reason, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                                if (ap.argsSummary.isNotBlank()) Text(ap.argsSummary, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = TodayPalette.InkSecondary)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { m.resolveComputerApproval(taskId, ap.tokenId, true) }, enabled = !m.busy, shape = RoundedCornerShape(100.dp)) { Text("仅批准这一次") }
                                    OutlinedButton(onClick = { m.resolveComputerApproval(taskId, ap.tokenId, false) }, enabled = !m.busy, shape = RoundedCornerShape(100.dp)) { Text("拒绝") }
                                }
                            }
                        }
                    }
                }
                if(task.str("error").isNotBlank()) item {
                    Surface(
                        color = TodayPalette.Danger.container,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.Danger.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("执行提示", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Danger.text, fontWeight = FontWeight.SemiBold)
                            SelectionContainer {
                                Text(task.str("error"), style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Danger.text)
                            }
                        }
                    }
                }
                if(answer.isNotBlank()) item {
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = if(taskStatus == "completed") "完整结果" else "上次成功结果 · 本轮${label(taskStatus)}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = if(taskStatus == "completed") TodayPalette.Primary else tone.text,
                            )
                            HorizontalDivider(color = TodayPalette.BorderSoft)
                            ReadableMarkdown(answer)
                        }
                    }
                } else item {
                    Surface(
                        color = TodayPalette.CardSoft,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if(taskStatus in active) "处理中…" else "尚无结果，可在下方开始或重试。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TodayPalette.InkSecondary,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
                item {
                    Surface(
                        color = TodayPalette.CardSoft,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("原始需求", style = MaterialTheme.typography.labelLarge, color = TodayPalette.InkSecondary)
                                TextButton(onClick = { showTaskPrompt = !showTaskPrompt }) { Text(if(showTaskPrompt) "收起" else "展开") }
                            }
                            if(showTaskPrompt) {
                                HorizontalDivider(color = TodayPalette.BorderSoft)
                                SelectionContainer {
                                    Text(task.str("prompt"), style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink, modifier = Modifier.padding(vertical = 10.dp))
                                }
                            }
                            HorizontalDivider(color = TodayPalette.BorderSoft)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("执行记录（${task.rows("events").size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.InkSecondary)
                                TextButton(onClick = { showTaskHistory = !showTaskHistory }) { Text(if(showTaskHistory) "收起" else "展开") }
                            }
                        }
                    }
                }
                if(showTaskHistory) items(taskDisplayEvents(task)) { Bubble(it) }
                if(task.str("kind") == "coding") item {
                    val taskId = task.str("id")
                    val art = m.codingArtifacts[taskId] ?: m.runtime.computerArtifacts[taskId]
                    var showDiff by remember(taskId) { mutableStateOf(false) }
                    var showTestLog by remember(taskId) { mutableStateOf(false) }
                    Surface(
                        color = TodayPalette.Warning.container,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.Warning.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val workbenchLine = when {
                                m.computer.isCloudRelayMode -> "电脑工作台 · 同账号已连（${m.computer.cloudUsername}）"
                                m.computer.isReady -> "电脑工作台 · 局域网已连"
                                else -> "电脑工作台 · 未连接（请在设置登录同账号）"
                            }
                            Text(workbenchLine, style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink)
                            if (m.computer.isReady || m.computerAddress.isNotBlank()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { m.dispatchComputer(taskId) }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("发到电脑") }
                                    if (m.computer.mapped(taskId)) {
                                        TextButton(onClick = { m.fetchComputer(taskId) }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("刷新产物") }
                                        TextButton(onClick = { m.cancelComputer(taskId) }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("停止") }
                                    } else {
                                        TextButton(onClick = { m.checkComputerHealth() }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("查在线") }
                                    }
                                }
                                if (m.computerStatus.isNotBlank()) {
                                    Text(m.computerStatus, style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                                }
                            }
                            if (art != null) {
                                HorizontalDivider()
                                val testBadge = when (art.testsPassed) {
                                    true -> "测试通过"
                                    false -> "测试未通过"
                                    null -> "未运行测试"
                                }
                                Text(
                                    "$testBadge · 变更文件 ${art.changedFiles.size} 个" + (if (art.workspace.isNotBlank()) " · ${art.workspace}" else ""),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (art.testsPassed == true) TodayPalette.Primary else TodayPalette.Ink,
                                )
                                if (art.changedFiles.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        art.changedFiles.take(12).forEach { f ->
                                            Text(
                                                "${f.status}  ${f.path} (${f.size} B)",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                                color = TodayPalette.InkSecondary,
                                            )
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (art.diff.isNotBlank()) {
                                        OutlinedButton(onClick = { showDiff = !showDiff }) {
                                            Text(if (showDiff) "收起代码差异" else "查看代码差异 (Diff)")
                                        }
                                    }
                                    if (art.testLog.isNotBlank()) {
                                        OutlinedButton(onClick = { showTestLog = !showTestLog }) {
                                            Text(if (showTestLog) "收起测试日志" else "查看测试日志")
                                        }
                                    }
                                }
                                if (showDiff && art.diff.isNotBlank()) {
                                    Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle)) {
                                        SelectionContainer {
                                            Text(
                                                art.diff.take(8000),
                                                modifier = Modifier.padding(10.dp),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                                color = TodayPalette.Ink,
                                            )
                                        }
                                    }
                                }
                                if (showTestLog && art.testLog.isNotBlank()) {
                                    Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle)) {
                                        SelectionContainer {
                                            Text(
                                                art.testLog.take(8000),
                                                modifier = Modifier.padding(10.dp),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                                color = TodayPalette.Ink,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                }
            }
            if(isRemoteOngoing) {
                Surface(color = TodayPalette.CardPure, border = BorderStroke(1.dp, TodayPalette.BorderSoft)) {
                    if (task.str("kind") == "coding" && m.computer.mapped(taskId)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = steerText,
                                onValueChange = { steerText = it },
                                label = { Text("运行中实时纠偏指令（Steer）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { val txt = steerText; steerText = ""; m.steerComputerTask(taskId, txt, "queue") },
                                    enabled = steerText.isNotBlank() && !m.busy,
                                    shape = RoundedCornerShape(100.dp),
                                ) { Text("排队纠偏") }
                                Button(
                                    onClick = { val txt = steerText; steerText = ""; m.steerComputerTask(taskId, txt, "interrupt") },
                                    enabled = steerText.isNotBlank() && !m.busy,
                                    shape = RoundedCornerShape(100.dp),
                                ) { Text("打断续跑") }
                                Spacer(Modifier.weight(1f))
                                OutlinedButton(onClick = { m.cancelComputer(taskId) }, shape = RoundedCornerShape(100.dp)) { Text("停止") }
                            }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("任务执行中…", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Running.text, modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = { m.cancelTask(taskId) }, shape = RoundedCornerShape(100.dp)) { Text("停止任务") }
                        }
                    }
                }
            } else {
                Surface(color = TodayPalette.CardPure, border = BorderStroke(1.dp, TodayPalette.BorderSoft)) {
                    val archived = task.isTaskArchived()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        OutlinedButton(
                            onClick = { m.setTaskArchived(task.str("id"), !archived) },
                            enabled = !m.busy,
                            shape = RoundedCornerShape(100.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(if (archived) "取消归档" else "归档", maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = { showFollow = true },
                            shape = RoundedCornerShape(100.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = when(taskStatus) { "draft" -> "开始执行"; "failed", "interrupted", "cancelled" -> "补充 / 重试"; else -> "补充要求" },
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
            if(showFollow) androidx.compose.ui.window.Dialog(onDismissRequest = { showFollow = false }) {
                Surface(shape = RoundedCornerShape(22.dp), color = TodayPalette.CardPure, border = BorderStroke(1.dp, TodayPalette.BorderSubtle)) {
                    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("补充任务要求", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                        OutlinedTextField(follow, { follow = it }, label = { Text("补充要求（可留空）") }, modifier = Modifier.fillMaxWidth(), maxLines = 5, shape = RoundedCornerShape(14.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { showFollow = false }) { Text("继续阅读") }
                            Spacer(Modifier.width(6.dp))
                            Button(onClick = {
                                val submitted = follow
                                m.runTask(task.str("id"), submitted) { if(follow == submitted) follow = ""; showFollow = false }
                            }, enabled = !m.busy && !m.diagnosing, shape = RoundedCornerShape(100.dp)) {
                                Text(when(taskStatus) { "draft" -> "开始执行"; "failed", "interrupted", "cancelled" -> "确认重试"; else -> "确认继续" })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Library(m: LocalViewModel, add: () -> Unit, export: () -> Unit, back: () -> Unit, navigate: (() -> Unit) -> Unit, search: () -> Unit, reviewDraft: (String) -> Unit, chat: () -> Unit, openConnectors: () -> Unit = {}) {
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
        val index = m.path in setOf("todo/index.md", "awards/index.md")
        var showRawMarkdown by remember(m.path) { mutableStateOf(false) }
        val condensedContent = remember(m.content) { LibraryPresentation.condenseMarkdownForUser(m.content) }
        val hasHiddenMetadata = condensedContent.trim() != m.content.replace("\r\n", "\n").trim()
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back) { Text("‹ 资料") }; Spacer(Modifier.weight(1f))
            if (!m.editingFile && !index && hasHiddenMetadata) {
                TextButton(onClick = { showRawMarkdown = !showRawMarkdown }) {
                    Text(if (showRawMarkdown) "精简" else "原文")
                }
            }
            TextButton(onClick = { deleting = true }, enabled = !m.busy && m.revision != null) { Text("归档") }
            if(m.editingFile) TextButton(onClick = m::saveFile, enabled = !m.busy && (m.dirty || m.revision == null)) { Text("保存") }
            else if(!index) TextButton(onClick = { m.editingFile = true }, enabled = !m.busy) { Text("编辑") }
        }
        Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(document.title, style = MaterialTheme.typography.titleLarge, color = TodayPalette.Ink)
            val subtitle = when {
                m.dirty -> "未保存 · 本地版本冲突会保留输入"
                m.lastSaved.isNotBlank() -> m.lastSaved
                showRawMarkdown -> "${m.path.orEmpty()} · 完整 Markdown 原文（供 AI 与编辑使用）"
                hasHiddenMetadata -> "精简阅读 · 已隐藏溯源编号，AI 仍保留完整原始信息"
                else -> m.path.orEmpty()
            }
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        }
        if(!m.editingFile && !m.dirty && m.revision != null && (m.path == "profile.md" || m.path?.matches(Regex("(?:life|learning|projects)/.+\\.md")) == true) && m.path?.startsWith("life/diary/") != true) {
            val candidate = remember(m.content) { deduplicateMemoryPreview(m.content) }
            if(candidate != null) TextButton(onClick = { duplicatePreview = Triple(m.path!!, m.revision!!, candidate) }, enabled = !m.busy) { Text("发现重复短句 · 预览整理") }
        }
        if(m.path == "todo/index.md") {
            TodoIndexView(m, navigate, Modifier.weight(1f))
        } else if(m.path == "awards/index.md") {
            AwardIndexView(m, reviewDraft, Modifier.weight(1f))
        } else if(m.editingFile) {
            OutlinedTextField(m.content, { m.content = it }, modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp), label = { Text("Markdown 内容") }, shape = RoundedCornerShape(14.dp))
        } else {
            if(m.path?.startsWith("awards/") == true) AwardEvidencePanel(m, m.content)
            Surface(
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                modifier = Modifier.weight(1f).fillMaxWidth().padding(bottom = 12.dp),
            ) {
                if (showRawMarkdown) {
                    SelectionContainer(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        Text(m.content.ifBlank { "这篇文档还是空的，点击「编辑」补充内容。" }, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                    }
                } else {
                    val displayMarkdown = condensedContent.ifBlank { m.content }
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        if (displayMarkdown.isBlank()) {
                            Text("这篇文档还是空的，点击「编辑」补充内容。", style = MaterialTheme.typography.bodyLarge, color = TodayPalette.Muted)
                        } else {
                            ReadableMarkdown(displayMarkdown, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        if(deleting) AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("归档这篇文档？") },
            text = { Text("归档后立即移出当前资料并停止作为长期记忆召回；原文保留在手机应用归档区。\n\n历史聊天记录与已导出的旧备份快照不受影响，重新导出才会反映最新资料。") },
            confirmButton = { TextButton(onClick = { m.deleteFile(); deleting = false }) { Text("确认归档") } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("返回") } },
        )
    } else if(m.openMemoryHub) {
        MemoryManagementView(
            m = m,
            onBack = { m.openMemoryHub = false },
            onOpenFile = { target -> m.openMemoryHub = false; m.openFile(target) },
        )
    } else if(m.openDocumentKbHub) {
        DocumentKnowledgeBaseScreen(
            m = m,
            onBack = { m.openDocumentKbHub = false },
        )
    } else if(m.openAssistantFilesHub) {
        AssistantFilesScreen(
            m = m,
            onBack = { m.openAssistantFilesHub = false },
        )
    } else Column(Modifier.fillMaxSize()) {
        val category = libraryCategories.firstOrNull { it.id == folder?.substringBefore('/') }
        val heading = when { allFiles -> "全部文件"; folder != null -> if(folder == category?.id) category?.title.orEmpty() else folder.orEmpty().substringAfterLast('/'); else -> "资料" }
        val currentTodoPaths = TodoDates.currentTodos(m.data.rows("todos")).map { it.str("path") }.toSet()
        val currentLibraryDocuments = m.libraryDocuments.filter { !it.path.startsWith("todo/active/") || it.path in currentTodoPaths }
        LibraryHeader(heading, add, search, { navigate(chat) }, export, openConnectors)
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if(allFiles || folder != null) TextButton(onClick = {
                if(allFiles) allFiles = false
                else folder = folder?.substringBeforeLast('/', "")?.ifBlank { null }
            }) { Text(if(allFiles || folder == category?.id) "‹ 资料分类" else "‹ 上一级") }
            else TextButton(onClick = { allFiles = true }) { Text("全部文件（${m.libraryDocuments.size}）") }
        }
        if(folder != null && !allFiles) Text(folder.orEmpty(), Modifier.padding(horizontal = 20.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if(allFiles) {
                items(m.libraryDocuments, key = { it.path }) { document -> LibraryDocumentCard(document, m.busy) { m.openFile(document.path) } }
                if(m.libraryDocuments.isEmpty()) item { Text("还没有文档，可以先记录一篇。", color = TodayPalette.Muted) }
            } else if(folder == null) {
                items(m.personalDrafts, key = { "personal-draft-${it.id}" }) { draft ->
                    PersonalDraftEntryCard(draft) { reviewDraft(draft.id) }
                }
                item(key = "memory_hub_entry") {
                    val allMemoryRows = m.data.rows("proposals")
                    val pendingMem = allMemoryRows.count { it.str("status") == "pending" }
                    val activeMem = m.data.rows("active_memories").size
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, if (pendingMem > 0) TodayPalette.Warning.border else TodayPalette.Primary.copy(alpha = 0.28f)),
                        modifier = Modifier.fillMaxWidth().clickable { m.openMemoryHub = true },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("记忆管理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                Text("按条查看、修改或停用当前记忆，并在变更记录中按范围撤销", color = TodayPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
                            }
                            StatusBadge(
                                if (pendingMem > 0) "待确认 $pendingMem" else "生效 $activeMem 条",
                                if (pendingMem > 0) TodayPalette.Warning else TodayPalette.Success,
                            )
                        }
                    }
                }
                item(key = "document_kb_entry") {
                    val kbVer by DocumentKbBus.version.collectAsState()
                    val kbCtx = LocalContext.current
                    val enabledKbCount by produceState(0, kbVer, m.data) {
                        value = withContext(Dispatchers.IO) {
                            runCatching { DocumentKnowledgeBase(kbCtx).listIndexedDocs().count { it.enabled } }.getOrDefault(0)
                        }
                    }
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth().clickable { m.openDocumentKbHub = true },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("文档与题库库", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                Text("跨 PDF/Word/Excel/PPT 全文检索、多文档问答与屏幕答题题库挂载", color = TodayPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
                            }
                            StatusBadge("已启用 $enabledKbCount 篇", if (enabledKbCount > 0) TodayPalette.Success else TodayPalette.Neutral)
                        }
                    }
                }
                item(key = "assistant_files_entry") {
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth().clickable { m.openAssistantFilesHub = true },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("助理文件夹", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                Text("存放助理生成与电脑端传送的文件（同步至 Download/PersonalAssistant）", color = TodayPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
                            }
                            StatusBadge("${m.assistantFiles.size} 个文件", TodayPalette.Running)
                        }
                    }
                }
                items(libraryCategoryCards(currentLibraryDocuments), key = { it.category.id }) { card ->
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth().clickable {
                            if(card.category.id == "awards") m.openFile("awards/index.md") else folder = card.category.id
                        },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(card.category.title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                                Text(card.category.description, color = TodayPalette.InkSecondary, style = MaterialTheme.typography.bodySmall)
                            }
                            StatusBadge("${card.count} 篇内容", TodayPalette.Neutral)
                        }
                    }
                }
                item { Text("数量仅统计内容文档，目录说明与索引单独展示。其他路径可从「全部文件」查看。", color = TodayPalette.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 2.dp)) }
            } else {
                val children = libraryFolderContents(if(folder == "todo/active") currentLibraryDocuments else m.libraryDocuments, folder.orEmpty())
                if(children.descriptions.isNotEmpty()) item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("目录说明", style = MaterialTheme.typography.titleSmall, color = TodayPalette.InkSecondary)
                        children.descriptions.forEach { document ->
                            TextButton(onClick = { m.openFile(document.path) }, enabled = !m.busy) {
                                Text(if(document.path == "todo/index.md") "待办目录与事项导航" else "查看目录说明：${document.title}")
                            }
                        }
                    }
                }
                items(children.folders, key = { it.path }) { child ->
                    Surface(
                        color = TodayPalette.CardPure,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                        modifier = Modifier.fillMaxWidth().clickable { folder = child.path },
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(child.title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                                Text(child.path, color = TodayPalette.Muted, style = MaterialTheme.typography.labelSmall)
                            }
                            StatusBadge("${child.count} 篇内容", TodayPalette.Running)
                        }
                    }
                }
                items(children.documents, key = { it.path }) { document -> LibraryDocumentCard(document, m.busy, showPath = false) { m.openFile(document.path) } }
                if(children.folders.isEmpty() && children.documents.isEmpty()) item { Text("这里还没有内容文档。可以新建文档，或查看目录说明。", color = TodayPalette.Muted) }
            }
        }
    }
}

private val localDisplayTimestampFormatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun formatLocalDisplayTimestamp(raw: String): String {
    val clean = raw.trim()
    if (clean.isEmpty()) return ""
    return runCatching {
        java.time.Instant.parse(clean)
            .atZone(java.time.ZoneId.systemDefault())
            .format(localDisplayTimestampFormatter)
    }.getOrElse { clean }
}

@Composable
internal fun TodoTimeSummary(todo: kotlinx.serialization.json.JsonObject) {
    val done = todo.str("status") == "done"
    val due = todo.str("due")
    val dueAt = todo.str("due_at")
    val dueLabel = when {
        dueAt.isNotBlank() && due.isNotBlank() && dueAt != due -> "$dueAt（原文：$due）"
        due.isNotBlank() -> due
        dueAt.isNotBlank() -> dueAt
        else -> "未设置"
    }
    val created = formatLocalDisplayTimestamp(todo.str("created_at")).ifBlank { "未记录" }
    val completed = formatLocalDisplayTimestamp(todo.str("completed_at"))
    Text(if (done && completed.isNotBlank()) "完成  $completed" else "截止  $dueLabel", style = MaterialTheme.typography.bodySmall, color = if (done) TodayPalette.Success.text else TodayPalette.Primary)
    Text("建立  $created" + if (done && completed.isNotBlank()) "  ·  截止  $dueLabel" else "", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
}

@Composable
private fun LibraryDocumentCard(document: LibraryDocument, busy: Boolean, showPath: Boolean = true, open: () -> Unit) {
    val meta = listOfNotNull(
        document.path.takeIf { showPath },
        "目录说明".takeIf { document.isIndex },
    ).joinToString(" · ")
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = open),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(document.title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if(document.summary.isNotBlank()) Text(document.summary, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            if(meta.isNotBlank()) Text(meta, color = TodayPalette.Muted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun NewItem(m: LocalViewModel, kind: String, dismiss: () -> Unit) {
    var title by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var extra by rememberSaveable { mutableStateOf("") }
    var domain by rememberSaveable { mutableStateOf("life") }
    var type by rememberSaveable { mutableStateOf("general") }
    var roleMode by rememberSaveable { mutableStateOf("implement") }
    var scopePathsInput by rememberSaveable { mutableStateOf("") }
    var autoExecute by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(when(kind) { "todo" -> "记录待办"; "file" -> "新建本地文档"; "schedule" -> "新建定时任务"; else -> "独立任务草稿" }) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(title, { title = it }, label = { Text(if(kind == "file") "例如 learning/notes.md" else "标题") })
            if(kind == "todo") {
                OutlinedTextField(
                    value = body,
                    onValueChange = { next ->
                        val prevAuto = TodoTimeResolver.resolve(body)
                        body = next
                        if (extra.isBlank() || extra == prevAuto) extra = TodoTimeResolver.resolve(next)
                    },
                    label = { Text("截止时间原文（如 明天上午9点，可留空）") },
                )
                OutlinedTextField(
                    value = extra,
                    onValueChange = { extra = it },
                    label = { Text("推算绝对时间（可手动修改）") },
                    singleLine = true,
                )
            }
            if(kind == "schedule") {
                OutlinedTextField(body, { body = it }, label = { Text("执行周期/时间（如 每天 09:00 / 每周一 09:00）") }, singleLine = true)
                OutlinedTextField(extra, { extra = it }, label = { Text("到期执行要求（可留空，默认同标题）") }, minLines = 2)
                Row { listOf("life", "learning", "projects").forEach { d -> FilterChip(domain == d, { domain = d }, label = { Text(d) }) } }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = autoExecute, onCheckedChange = { autoExecute = it })
                    Text("到点自动调用模型执行（默认关闭，仅本地提醒）", style = MaterialTheme.typography.bodySmall)
                }
                Text("创建后默认立即启用本地提醒；若开启自动调用模型，会在到点时消耗云端模型额度并将结果保存到「任务」页。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
            }
            if(kind == "task") {
                OutlinedTextField(body, { body = it }, label = { Text("需求") }, minLines = 3)
                Row { listOf("general", "research", "coding").forEach { k -> FilterChip(type == k, { type = k }, label = { Text(k) }) } }
                Row { listOf("life", "learning", "projects").forEach { d -> FilterChip(domain == d, { domain = d }, label = { Text(d) }) } }
                if (type == "coding") {
                    Text("执行角色 / 流水线", style = MaterialTheme.typography.labelMedium, color = TodayPalette.InkSecondary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(
                            "implement" to "开发",
                            "pipeline" to "三阶段流水线",
                            "explore" to "只读探索",
                            "plan" to "方案规划",
                            "verification" to "只读验收",
                        ).forEach { (id, lbl) ->
                            FilterChip(roleMode == id, { roleMode = id }, label = { Text(lbl) })
                        }
                    }
                    OutlinedTextField(
                        value = scopePathsInput,
                        onValueChange = { scopePathsInput = it },
                        label = { Text("限定目录范围（可选，逗号分隔）") },
                        placeholder = { Text("如 apps/cowork, packages/tools") },
                        singleLine = true,
                    )
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(onClick = { try {
        require(title.isNotBlank()) { "请填写内容" }
        when(kind) {
            "todo" -> m.addTodo(title, body, extra)
            "file" -> m.newFile(title)
            "schedule" -> { require(body.isNotBlank()) { "请填写执行周期或时间" }; m.createSchedule(title, body, extra, domain, active = true, autoExecute = autoExecute) }
            else -> {
                require(body.isNotBlank()) { "请填写需求" }
                val parsedScopes = scopePathsInput.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                val isPipe = type == "coding" && roleMode == "pipeline"
                val roleArg = if (type == "coding" && !isPipe) roleMode else "implement"
                m.createTask(title, body, type, domain, role = roleArg, pipeline = isPipe, scopePaths = parsedScopes)
            }
        }; dismiss()
    } catch(e: Exception) { error = e.message } }, enabled = !m.busy) { Text("保存") } }, dismissButton = { TextButton(onClick = dismiss) { Text("返回") } })
}

@Composable
private fun Settings(m: LocalViewModel, onOpenApiUsage: () -> Unit = {}, dismiss: () -> Unit) {
    val dlgContext = LocalContext.current
    val apiUsageVersion by ApiUsageBus.version.collectAsState()
    val apiUsageSummary = remember(apiUsageVersion) { ApiUsageStore(dlgContext).compactSettingsSubtitle() }
    var endpoint by rememberSaveable { mutableStateOf(m.modelEndpoint.ifBlank { "https://api.deepseek.com/v1" }) }
    var name by rememberSaveable { mutableStateOf(m.modelName.ifBlank { "deepseek-chat" }) }
    var visionName by rememberSaveable { mutableStateOf(m.visionModelName) }
    var key by remember { mutableStateOf("") }; var clear by remember { mutableStateOf(false) }
    var pc by rememberSaveable { mutableStateOf(m.computerAddress) }; var pcPairCode by remember { mutableStateOf("") }; var pcToken by remember { mutableStateOf("") }; var pcClear by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { key = ""; dismiss() }, title = { Text("云端模型设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("不用填写电脑服务器。资料、待办和记忆在手机；模型服务负责联网推理。")
            Text("主助理要求接口支持 response_format 的 JSON 对象模式，并返回 reply、tasks、memory、todos 四个字段。格式不符会保留消息并停止操作；请使用兼容的聊天模型。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(endpoint, { endpoint = it }, label = { Text("OpenAI 兼容 API 地址") }, singleLine = true)
            OutlinedTextField(name, { name = it }, label = { Text("模型名称") }, singleLine = true)
            OutlinedTextField(visionName, { visionName = it }, label = { Text("视觉模型名称（图片问答，可选）") }, singleLine = true,
                placeholder = { Text("例如你的 OpenAI 兼容视觉模型") })
            Text("只有发送图片时才使用视觉模型，并与上方服务地址和 Key 共用同一来源。留空不会把普通文本模型当作视觉模型；文档-only 问答仍使用主模型。", style = MaterialTheme.typography.bodySmall)
            Text("DeepSeek 官方 HTTPS 接口的 deepseek-flash / deepseek-v4-pro 会显式关闭默认思考模式，以获取最终答案。其他服务不附加此厂商参数。JSON 空白响应仍会保留消息并提示重试。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(key, { key = it }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), placeholder = { Text(if(m.configured) "留空保留已加密保存的凭据" else "填写你自己的模型凭据") })
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(clear, { clear = it }); Text("清除已保存凭据") }
            Text("Key 使用 Android KeyStore 加密。对话时会把最近对话与相关资料摘要发送到这里配置的服务；明确要求记住的原文事实自动追加，推测先确认。", style = MaterialTheme.typography.bodySmall)
            Text("后台执行受 Android 进程生命周期影响；中断后需确认重试，不盲目重发。编程电脑端仍为可选待接入。", style = MaterialTheme.typography.bodySmall)
            if(endpoint.startsWith("http://")) Text("高级测试模式：HTTP 仅限调试版的本机或私有网络合成测试。", color = MaterialTheme.colorScheme.error)
            Surface(
                color = TodayPalette.CardSoft,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("API 用量与余额", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text(apiUsageSummary, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    TextButton(onClick = { key = ""; onOpenApiUsage() }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                        Text("查看详情 ›")
                    }
                }
            }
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
            Text("诊断结果仅保留在本次应用内存中，不写入聊天、任务或日志。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
            HorizontalDivider()
            Text("可选：Windows 电脑工作台（R6 · 本机 DSH）", fontWeight = FontWeight.SemiBold)
            if (m.computer.isCloudRelayMode) {
                Text("已通过账号「${m.computer.cloudUsername}」自动连接电脑工作台（免填 IP 与配对码，5G 也可直连）。在电脑运行 login-account.cmd 登录同一账号即可自动上线。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Primary)
                TextButton(onClick = { m.checkComputerHealth() }, enabled = !m.busy) { Text("检查电脑在线状态") }
            } else {
                Text("推荐直接在「设置 → 云端加密备份」登录账号，电脑登录同一账号即自动直连；也可在下方手动填写局域网地址。", style = MaterialTheme.typography.bodySmall)
            }
            if (m.computerStatus.isNotBlank()) {
                Text(m.computerStatus, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Primary)
            }
            if (m.computer.isReady || m.computerAddress.isNotBlank()) {
                RemoteDesktopConnectorsBox(m)
            }
            OutlinedTextField(pc, { pc = it }, label = { Text("备用局域网地址（同账号已连时可留空）") }, singleLine = true)
            OutlinedTextField(pcPairCode, { pcPairCode = it.filter(Char::isDigit).take(6) }, label = { Text("6 位一次性配对码（仅局域网直连需要）") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { m.pairComputer(pc, pcPairCode) { pcPairCode = "" } },
                    enabled = pc.isNotBlank() && pcPairCode.length == 6 && !m.busy,
                ) { Text("一键配对") }
                TextButton(
                    onClick = { m.checkComputerHealth() },
                    enabled = (m.computer.isReady || m.computerAddress.isNotBlank()) && !m.busy,
                ) { Text("测试连接") }
            }
            OutlinedTextField(pcToken, { pcToken = it }, label = { Text("或手动填写电脑连接令牌（可选）") }, visualTransformation = PasswordVisualTransformation())
            Row { Checkbox(pcClear, { pcClear = it }); Text("清除旧电脑令牌", Modifier.padding(top = 12.dp)) }
            TextButton(onClick = { m.saveComputer(pc, pcToken, pcClear); pcToken = "" }, enabled = pc.isNotBlank() && !m.busy) { Text("手动保存电脑连接") }
        }
    }, confirmButton = { TextButton(onClick = { m.saveModel(endpoint, name, key, clear, visionName) { key = ""; dismiss() } }, enabled = !m.busy && !m.diagnosing) { Text("保存设置") } }, dismissButton = { TextButton(onClick = { key = ""; dismiss() }) { Text("返回") } })
}

@Composable
private fun RemoteDesktopConnectorsBox(m: LocalViewModel) {
    var fileQuery by remember { mutableStateOf("") }
    var clipDraft by remember { mutableStateOf("") }
    Surface(
        color = Color(0xFFF3F7FB),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("🔌 远程电脑连接器（5G / 局域网）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink)
                if (m.desktopConnectorBusy) {
                    Text("请求中…", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { m.runDesktopConnector("system.info") }, enabled = !m.desktopConnectorBusy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("💻 状态") }
                TextButton(onClick = { m.runDesktopConnector("clipboard.read") }, enabled = !m.desktopConnectorBusy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("📋 剪贴板") }
                TextButton(onClick = { m.runDesktopConnector("screen.active_window") }, enabled = !m.desktopConnectorBusy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("🪟 窗口") }
                TextButton(onClick = { m.runDesktopConnector("screen.capture") }, enabled = !m.desktopConnectorBusy, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("📸 截屏") }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = fileQuery,
                    onValueChange = { fileQuery = it },
                    label = { Text("找电脑白名单文件") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        val q = fileQuery.trim()
                        if (q.isNotEmpty()) m.runDesktopConnector("files.find", buildJsonObject { put("query", q) })
                    },
                    enabled = fileQuery.isNotBlank() && !m.desktopConnectorBusy,
                ) { Text("查找") }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = clipDraft,
                    onValueChange = { clipDraft = it },
                    label = { Text("发送到电脑剪贴板") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        val txt = clipDraft
                        if (txt.isNotBlank()) {
                            m.runDesktopConnector("clipboard.write", buildJsonObject { put("text", txt) })
                            clipDraft = ""
                        }
                    },
                    enabled = clipDraft.isNotBlank() && !m.desktopConnectorBusy,
                ) { Text("发送") }
            }
            m.desktopConnectorResult?.let { res ->
                Surface(
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (res.ok) TodayPalette.BorderSoft else TodayPalette.Warning.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${res.action} · ${res.status}",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (res.ok) TodayPalette.Primary else TodayPalette.Warning.text,
                            )
                            TextButton(onClick = m::dismissDesktopConnectorResult, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp), modifier = Modifier.defaultMinSize(minHeight = 24.dp)) {
                                Text("收起", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        val msg = res.summary.ifBlank { res.error }
                        if (msg.isNotBlank()) {
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                        }
                        val clipText = res.data?.str("text").orEmpty()
                        if (clipText.isNotBlank()) {
                            Text(clipText.take(260), style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                            TextButton(onClick = { m.copyTextToPhoneClipboard(clipText) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                                Text("复制到手机剪贴板")
                            }
                        }
                        val fileItems = (res.data?.get("items") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
                        if (fileItems.isNotEmpty()) {
                            fileItems.take(6).forEach { f ->
                                val fpath = f.str("path")
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(f.str("name").ifBlank { fpath }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    TextButton(
                                        onClick = { m.runDesktopConnector("files.send_to_phone", buildJsonObject { put("path", fpath) }) },
                                        enabled = !m.desktopConnectorBusy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    ) { Text("传手机") }
                                }
                            }
                        }
                        if (res.status == "waiting_approval" && res.tokenId.isNotBlank()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(onClick = { m.approveDesktopConnector(true) }, enabled = !m.desktopConnectorBusy) { Text("✓ 允许一次") }
                                TextButton(onClick = { m.approveDesktopConnector(false) }, enabled = !m.desktopConnectorBusy) { Text("✕ 拒绝") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PcKnowledgePanel(m: LocalViewModel) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Surface(
                color = TodayPalette.CardSoft,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("🧠 电脑本地混合知识库 (RAG)", style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink)
                        StatusBadge(
                            if (m.computer.isReady) (if (m.computer.isCloudRelayMode) "5G/云已配" else "局域网") else "未连电脑",
                            if (m.computer.isReady) TodayPalette.Success else TodayPalette.Neutral,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = m.pcRagQuery,
                            onValueChange = { m.pcRagQuery = it },
                            label = { Text("检索桌面文档、PDF、笔记或任务成果") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        Button(
                            onClick = { m.searchPcKnowledge() },
                            enabled = m.computer.isReady && m.pcRagQuery.isNotBlank() && !m.pcRagBusy,
                            shape = RoundedCornerShape(12.dp),
                        ) { Text(if (m.pcRagBusy) "…" else "检索") }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("" to "全部", "whitelist" to "白名单目录", "library" to "个人资料", "task" to "任务历史").forEach { (code, lbl) ->
                            FilterChip(
                                selected = m.pcRagSourceFilter == code,
                                onClick = {
                                    m.pcRagSourceFilter = code
                                    if (m.pcRagQuery.isNotBlank() && m.computer.isReady) m.searchPcKnowledge(m.pcRagQuery, code)
                                },
                                label = { Text(lbl) },
                            )
                        }
                    }
                    if (m.pcRagSummary.isNotBlank()) {
                        Text(m.pcRagSummary, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                    }
                }
            }
        }
        if (m.pcRagError.isNotBlank()) {
            item {
                Surface(color = TodayPalette.Danger.container, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.Danger.border), modifier = Modifier.fillMaxWidth()) {
                    Text(m.pcRagError, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text, modifier = Modifier.padding(12.dp))
                }
            }
        }
        m.desktopConnectorResult?.takeIf { it.action in setOf("files.read", "files.send_to_phone") }?.let { res ->
            item(key = "rag_conn_receipt") {
                Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.Primary.copy(alpha = 0.35f)), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${res.action} · ${res.status}", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Primary)
                            TextButton(onClick = m::dismissDesktopConnectorResult, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("关闭") }
                        }
                        val content = res.data?.str("content").orEmpty()
                        if (content.isNotBlank()) {
                            SelectionContainer {
                                Text(content.take(2000), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                            }
                        } else {
                            Text(res.summary.ifBlank { res.error }, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                        }
                    }
                }
            }
        }
        if (m.pcRagHits.isEmpty() && !m.pcRagBusy && m.pcRagError.isBlank()) {
            item {
                Surface(color = TodayPalette.CardPure.copy(alpha = 0.9f), shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (m.computer.isReady) "输入问题并点击「检索」，可通过 5G/局域网检索电脑桌面文档、PDF 与过往任务；也可直接在对话里向助理提问。" else "请先在「设置 → 账号云备份」登录账号或配置电脑连接，即可远程检索电脑知识库。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
        }
        items(m.pcRagHits) { hit ->
            val srcLabel = when (hit.sourceType) {
                "whitelist" -> "白名单"
                "library" -> "资料库"
                "task" -> "任务"
                else -> hit.sourceType
            }
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(hit.title, style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        StatusBadge("$srcLabel · ${hit.matchMode}", TodayPalette.Running)
                    }
                    Text(
                        listOfNotNull(hit.heading.takeIf { it.isNotBlank() }, hit.sourcePath.takeIf { it.isNotBlank() }).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SelectionContainer {
                        Text(hit.snippet, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (hit.sourceType == "whitelist" && hit.sourcePath.isNotBlank()) {
                            TextButton(
                                onClick = { m.runDesktopConnector("files.read", buildJsonObject { put("path", hit.sourcePath); put("max_chars", 4000) }) },
                                enabled = !m.desktopConnectorBusy,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("读原文") }
                            TextButton(
                                onClick = { m.runDesktopConnector("files.send_to_phone", buildJsonObject { put("path", hit.sourcePath) }) },
                                enabled = !m.desktopConnectorBusy,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("传手机") }
                        }
                        TextButton(
                            onClick = { m.askChatAboutRagHit(hit) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) { Text("去对话问") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RealtimeDebugPanel(m: LocalViewModel) {
    LaunchedEffect(m.computer.isReady) {
        if (m.computer.isReady && m.remoteDebugSnapshot == null) {
            m.refreshRemoteDebugSnapshot()
        }
    }
    var catFilter by rememberSaveable { mutableStateOf("all") }
    val snap = m.remoteDebugSnapshot
    val localOngoing = m.data.rows("tasks").filter { it.str("status") in setOf("running", "queued", "waiting_computer", "cancelling") }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("🛰 跨端持续任务与工具调试", style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink)
                        TextButton(
                            onClick = { m.refreshRemoteDebugSnapshot() },
                            enabled = m.computer.isReady && !m.remoteDebugBusy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp),
                        ) { Text(if (m.remoteDebugBusy) "刷新中…" else "刷新实时流") }
                    }
                    val statusLine = when {
                        !m.computer.isReady -> "当前仅展示手机端记录（未连接电脑端）"
                        snap == null -> "点击上方「刷新实时流」拉取电脑端实时任务与追踪"
                        else -> "${if (snap.online) "电脑在线" else "电脑离线"} · ${snap.host} · 知识库 ${snap.ragDocCount} 篇 / ${snap.ragChunkCount} 切片"
                    }
                    Text(statusLine, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                }
            }
        }
        if (localOngoing.isNotEmpty()) {
            item { Text("手机当前进行中（${localOngoing.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted) }
            items(localOngoing, key = { "loc-${it.str("id")}" }) { t ->
                Surface(color = TodayPalette.Running.container, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.Running.border), modifier = Modifier.fillMaxWidth().clickable { m.selectedTask = t.str("id") }) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(t.str("title"), style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        StatusBadge(t.str("status"), TodayPalette.Running)
                    }
                }
            }
        }
        val remoteTasks = snap?.ongoingTasks.orEmpty()
        if (remoteTasks.isNotEmpty()) {
            item { Text("电脑端与 5G 持续任务（${remoteTasks.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted) }
            items(remoteTasks, key = { "rem-${it.id}" }) { t ->
                Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(t.title, style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            StatusBadge(t.status, TodayPalette.statusTone(t.status))
                        }
                        val meta = listOfNotNull(t.role.takeIf { it.isNotBlank() }, if (t.eventsCount > 0) "${t.eventsCount} 步" else null, t.latestTool.takeIf { it.isNotBlank() }).joinToString(" · ")
                        if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                        if (t.latestContent.isNotBlank()) Text(t.latestContent.take(180), style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                        t.pendingApprovals.forEach { ap ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("待批：${ap.tool}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Warning.text, modifier = Modifier.weight(1f))
                                FilledTonalButton(onClick = { m.resolveRemoteTraceApproval(t.id, ap.tokenId, true) }, enabled = !m.busy) { Text("批准") }
                                TextButton(onClick = { m.resolveRemoteTraceApproval(t.id, ap.tokenId, false) }, enabled = !m.busy) { Text("拒绝") }
                            }
                        }
                    }
                }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("all" to "全部追踪", "agent_tool" to "电脑工具", "connector" to "连接器", "rag" to "知识库", "approval" to "审批", "phone" to "手机工具").forEach { (k, lbl) ->
                    FilterChip(selected = catFilter == k, onClick = { catFilter = k }, label = { Text(lbl) })
                }
            }
        }
        val filteredRemoteTraces = snap?.traces.orEmpty().filter { tr ->
            when (catFilter) {
                "all" -> true
                "phone" -> false
                "approval" -> tr.category == "approval" || tr.status == "waiting_approval"
                else -> tr.category == catFilter
            }
        }
        items(filteredRemoteTraces.take(40), key = { "tr-${it.id}-${it.at}" }) { tr ->
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, if (tr.status == "waiting_approval") TodayPalette.Warning.border else TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${tr.tool.ifBlank { tr.type }} · ${tr.taskTitle.ifBlank { tr.source }}", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tr.status.ifBlank { tr.category }, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    if (tr.summary.isNotBlank()) Text(tr.summary, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    if (tr.status == "waiting_approval" && tr.tokenId.isNotBlank()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { m.resolveRemoteTraceApproval(tr.taskId, tr.tokenId, true, tr.callId) }, enabled = !m.busy) { Text("✓ 允许一次") }
                            TextButton(onClick = { m.resolveRemoteTraceApproval(tr.taskId, tr.tokenId, false, tr.callId) }, enabled = !m.busy) { Text("✕ 拒绝") }
                        }
                    }
                }
            }
        }
        if (catFilter == "all" || catFilter == "phone") {
            items(m.toolAuditRecords.take(10), key = { "ph-${it.id}" }) { rec ->
                Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            val recOk = rec.status == ToolExecutionStatus.SUCCESS
                            Text("手机工具 · ${rec.toolId}", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink)
                            Text(rec.status.code, style = MaterialTheme.typography.labelSmall, color = if (recOk) TodayPalette.Success.text else TodayPalette.Danger.text)
                        }
                        if (rec.inputSummary.isNotBlank()) Text(rec.inputSummary, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
