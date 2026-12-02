package ai.pa.android.local

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.time.Instant

internal fun JsonObject.str(key: String, fallback: String = ""): String = (get(key) as? JsonPrimitive)?.contentOrNull ?: fallback
internal fun JsonObject.rows(key: String): List<JsonObject> = (get(key) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
internal val emptyObject = JsonObject(emptyMap())

internal enum class ComposerMode(val label: String, val hint: String) {
    CHAT("普通聊天", ""),
    TODO("待办", "发送时按待办处理"),
    WEB_SEARCH("联网搜索", "发送时使用 DeepSeek 网页检索"),
    PROFILE("个人资料", "发送后生成待确认候选"),
    AWARDS("获奖信息", "发送后生成待确认候选"),
    WORD("填写 Word", "发送时生成 DOCX 副本"),
}

internal fun composerRequest(mode: ComposerMode, message: String): String {
    val clean = message.trim()
    return when(mode) {
        ComposerMode.CHAT -> clean
        ComposerMode.TODO -> if(clean.isEmpty()) "记为待办" else "记为待办：$clean"
        ComposerMode.WEB_SEARCH -> if(clean.isEmpty()) "" else "联网搜索：$clean"
        ComposerMode.PROFILE -> if(clean.isEmpty()) "提取个人信息" else "提取个人信息：$clean"
        ComposerMode.AWARDS -> if(clean.isEmpty()) "提取获奖信息" else "提取获奖信息：$clean"
        ComposerMode.WORD -> buildString {
            append("请按我的已确认个人资料和获奖信息填写这份 Word 申请表；缺失项留空并列出，不覆盖原件。")
            if(clean.isNotEmpty()) append("\n补充要求：").append(clean)
        }
    }
}

internal class LocalViewModel @JvmOverloads constructor(app: Application, val runtime: LocalRuntime = LocalRuntime.get(app)) : AndroidViewModel(app) {
    val store get() = runtime.store
    val settings get() = runtime.settings
    val computer = ComputerBridge(app)
    var computerAddress by mutableStateOf(computer.address); private set
    var computerStatus by mutableStateOf(""); private set
    var codingArtifacts by mutableStateOf<Map<String, CodingArtifacts>>(emptyMap()); private set
    var codingProgress by mutableStateOf<Map<String, RemoteTaskProgress>>(emptyMap()); private set
    var desktopConnectorBusy by mutableStateOf(false); private set
    var desktopConnectorResult by mutableStateOf<DesktopConnectorResult?>(null); private set
    var pcRagBusy by mutableStateOf(false); private set
    var pcRagQuery by mutableStateOf("")
    var pcRagSourceFilter by mutableStateOf("")
    var pcRagHits by mutableStateOf<List<RagSearchHit>>(emptyList()); private set
    var pcRagSummary by mutableStateOf(""); private set
    var pcRagError by mutableStateOf(""); private set
    var remoteDebugBusy by mutableStateOf(false); private set
    var remoteDebugSnapshot by mutableStateOf<ComputerDebugSnapshot?>(null); private set

    fun runDesktopConnector(action: String, args: JsonObject = buildJsonObject {}) {
        if (desktopConnectorBusy) return
        viewModelScope.launch {
            desktopConnectorBusy = true
            try {
                val res = withContext(Dispatchers.IO) {
                    computer.invokeConnector(action, args)
                }
                desktopConnectorResult = res
                if (res.ok && res.relayFileId.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        val bytes = computer.downloadRelayFile(res.relayFileId)
                        val name = res.data?.str("name").orEmpty().ifBlank { "pc_capture.jpg" }
                        val mime = if (name.endsWith(".jpg", true) || name.endsWith(".jpeg", true)) "image/jpeg" else "application/octet-stream"
                        AssistantFilesManager.saveFile(
                            context = getApplication(),
                            rawName = name,
                            bytes = bytes,
                            mimeType = mime,
                            source = "电脑连接器",
                            remoteId = res.relayFileId,
                            note = res.summary,
                        )
                    }
                }
            } catch (e: Exception) {
                desktopConnectorResult = DesktopConnectorResult(
                    ok = false,
                    status = "failed",
                    action = action,
                    error = e.message ?: "连接器调用失败",
                )
            } finally {
                desktopConnectorBusy = false
            }
        }
    }

    fun approveDesktopConnector(approve: Boolean) {
        val cur = desktopConnectorResult ?: return
        if (cur.tokenId.isBlank() || desktopConnectorBusy) return
        viewModelScope.launch {
            desktopConnectorBusy = true
            try {
                val res = withContext(Dispatchers.IO) {
                    computer.resolveConnectorApproval(cur.callId, cur.tokenId, approve)
                }
                desktopConnectorResult = res
            } catch (e: Exception) {
                desktopConnectorResult = cur.copy(ok = false, status = "failed", error = e.message ?: "审批操作失败")
            } finally {
                desktopConnectorBusy = false
            }
        }
    }

    fun copyTextToPhoneClipboard(text: String) {
        if (text.isBlank()) return
        val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("PersonalAssistant", text))
        computerStatus = "已复制到手机剪贴板"
    }

    fun dismissDesktopConnectorResult() {
        desktopConnectorResult = null
    }

    fun searchPcKnowledge(query: String = pcRagQuery, sourceType: String = pcRagSourceFilter) {
        val clean = query.trim()
        pcRagQuery = query
        pcRagSourceFilter = sourceType
        if (clean.isEmpty() || pcRagBusy) return
        viewModelScope.launch {
            pcRagBusy = true
            pcRagError = ""
            try {
                val res = withContext(Dispatchers.IO) {
                    computer.searchPcKnowledge(clean, topK = 8, sourceType = sourceType)
                }
                if (res.ok) {
                    pcRagHits = res.hits
                    pcRagSummary = "已检索 ${res.docCount} 篇 / ${res.chunkCount} 切片 · 命中 ${res.hits.size} 条（${res.mode}）"
                } else {
                    pcRagHits = emptyList()
                    pcRagError = res.error.ifBlank { "检索未成功" }
                }
            } catch (e: Exception) {
                pcRagHits = emptyList()
                pcRagError = e.message ?: "连接电脑知识库失败"
            } finally {
                pcRagBusy = false
            }
        }
    }

    fun askChatAboutRagHit(hit: RagSearchHit) {
        input = "请结合我电脑知识库「${hit.title}」（${hit.sourcePath}）的这段内容回答我：\n${hit.snippet.take(400)}"
        tab = 0
    }

    fun refreshRemoteDebugSnapshot() {
        if (remoteDebugBusy || !computer.isReady) return
        viewModelScope.launch {
            remoteDebugBusy = true
            try {
                val snap = withContext(Dispatchers.IO) { computer.fetchOngoingAndTraces() }
                remoteDebugSnapshot = snap
            } catch (_: Exception) {
            } finally {
                remoteDebugBusy = false
            }
        }
    }

    fun resolveRemoteTraceApproval(taskId: String, tokenId: String, approve: Boolean, callId: String = "") {
        if (tokenId.isBlank()) return
        action {
            if (callId.isNotBlank() || taskId == "__connectors__") {
                computer.resolveConnectorApproval(callId, tokenId, approve)
            } else {
                computer.resolveApproval(taskId, tokenId, approve)
            }
            val snap = runCatching { computer.fetchOngoingAndTraces() }.getOrNull()
            if (snap != null) {
                withContext(Dispatchers.Main) { remoteDebugSnapshot = snap }
            }
        }
    }

    fun saveComputer(address: String, token: String, clear: Boolean) = action {
        computer.save(address, token, clear)
        withContext(Dispatchers.Main) {
            computerAddress = computer.address
            computerStatus = "已保存电脑连接配置，可点击「测试连接」核验。"
        }
    }
    fun pairComputer(address: String, code: String, onPaired: () -> Unit = {}) = action {
        val info = computer.pairWithCode(address, code)
        withContext(Dispatchers.Main) {
            computerAddress = computer.address
            computerStatus = "配对成功：${info.host}（执行器：${info.codingRunner}）"
            onPaired()
        }
    }
    fun checkComputerHealth() = action {
        val info = computer.healthCheck()
        withContext(Dispatchers.Main) {
            computerStatus = when {
                info.viaCloudAccount && info.online ->
                    "同账号已自动连接：${info.host}（在线 · ${info.codingRunner} · 知识库 ${info.ragDocCount} 篇 · 支持 5G）"
                info.viaCloudAccount && !info.online ->
                    "已绑定同账号（${info.accountUsername}），但电脑端当前离线；在电脑登录同一账号后自动上线。"
                else ->
                    "局域网连接正常：${info.host} · ${info.codingRunner} · 知识库 ${info.ragDocCount} 篇"
            }
        }
    }
    private val computerWatchJobs = mutableMapOf<String, Job>()

    private suspend fun applyComputerDetail(id: String, detail: JsonObject): Boolean {
        val remote = detail["task"] as? JsonObject ?: error("电脑任务响应格式错误")
        val artifacts = ComputerBridge.parseArtifacts(detail)
        val progress = ComputerBridge.parseProgress(detail)
        withContext(Dispatchers.Main) {
            codingProgress = codingProgress + (id to progress)
            if (artifacts != null) {
                codingArtifacts = codingArtifacts + (id to artifacts)
            }
        }
        val localTask = store.snapshot().rows("tasks").firstOrNull { it.str("id") == id }
        val title = localTask?.str("title").orEmpty().ifBlank { "电脑任务" }
        val prevStatus = localTask?.str("status").orEmpty()
        val status = remote.str("status")
        val finalText = remote.str("final")
        val errText = remote.str("error")
        return when (status) {
            "completed" -> {
                store.updateTask(id, "completed", result = finalText, error = "")
                if (prevStatus != "completed") {
                    store.appendChat("state", "任务「$title」已完成：\n${finalText.take(1200)}")
                }
                true
            }
            "failed", "cancelled" -> {
                store.updateTask(id, status, result = finalText, error = errText)
                if (prevStatus != status) {
                    val label = if (status == "cancelled") "已停止" else "失败"
                    store.appendChat("state", "任务「$title」$label：${errText.ifBlank { "请在工作页查看详情" }}")
                }
                true
            }
            else -> {
                store.updateTask(id, "waiting_computer", result = "电脑端执行中（$status）…完成后会自动在对话里通知你。")
                false
            }
        }
    }

    private fun startWatchingComputerTask(id: String) {
        computerWatchJobs.remove(id)?.cancel()
        computerWatchJobs[id] = viewModelScope.launch(Dispatchers.IO) {
            try {
                repeat(90) {
                    kotlinx.coroutines.delay(4_000L)
                    val detail = runCatching { computer.read(id) }.getOrNull() ?: return@repeat
                    val done = runCatching { applyComputerDetail(id, detail) }.getOrDefault(false)
                    refresh()
                    if (done) return@launch
                }
            } finally {
                withContext(Dispatchers.Main.immediate) { computerWatchJobs.remove(id) }
            }
        }
    }

    fun dispatchComputer(id: String) = action {
        val task = store.snapshot().rows("tasks").first { it.str("id") == id }
        val remote = computer.dispatch(task)
        store.updateTask(id, "waiting_computer", result = "已发送到电脑：$remote。电脑执行中，完成后会自动在对话里通知你。")
        store.appendTaskEvent(id, "state", "电脑任务已提交：$remote")
        withContext(Dispatchers.Main) { startWatchingComputerTask(id) }
    }
    fun fetchComputer(id: String) = action {
        val detail = computer.read(id)
        val done = applyComputerDetail(id, detail)
        if (!done) {
            withContext(Dispatchers.Main) { startWatchingComputerTask(id) }
        }
    }
    fun cancelComputer(id: String) = action {
        computer.cancel(id); store.appendTaskEvent(id, "state", "停止请求已发送到电脑；请读取电脑状态核对。")
    }
    fun steerComputerTask(id: String, message: String, mode: String = "queue") = action {
        val clean = message.trim()
        require(clean.isNotEmpty()) { "请输入纠偏指令" }
        computer.steer(id, clean, mode)
        store.appendTaskEvent(id, "state", if (mode == "interrupt") "已发送打断纠偏：$clean" else "已发送排队纠偏：$clean")
        val detail = runCatching { computer.read(id) }.getOrNull()
        if (detail != null) applyComputerDetail(id, detail)
    }
    fun resolveComputerApproval(id: String, tokenId: String, approve: Boolean) = action {
        computer.resolveApproval(id, tokenId, approve)
        store.appendTaskEvent(id, "state", if (approve) "已在手机批准一次高风险操作（$tokenId）" else "已在手机拒绝高风险操作（$tokenId）")
        val detail = runCatching { computer.read(id) }.getOrNull()
        if (detail != null) applyComputerDetail(id, detail)
    }
    var data by mutableStateOf(emptyObject); private set
    var files by mutableStateOf<List<JsonObject>>(emptyList()); private set
    var libraryDocuments by mutableStateOf<List<LibraryDocument>>(emptyList()); private set
    var editingFile by mutableStateOf(false)
    private var refreshing = false
    private val pendingTodoToggles = linkedMapOf<String, Pair<Boolean, String>>()
    private val queuedTodoOps = ArrayDeque<Pair<String, Boolean>>()
    private var todoDrainJob: Job? = null
    data class UndoToastState(
        val id: String,
        val message: String,
        val actionLabel: String = "撤销",
        val onUndo: () -> Unit,
    )
    var undoToast by mutableStateOf<UndoToastState?>(null); private set
    private var undoDismissJob: Job? = null
    var error by mutableStateOf<String?>(null)
    var tab by mutableIntStateOf(0)
    var openMemoryHub by mutableStateOf(false)
    var input by mutableStateOf("")
    var composerMode by mutableStateOf(ComposerMode.CHAT); private set
    fun changeComposerMode(mode: ComposerMode) { composerMode = mode }
    var selectedTask by mutableStateOf<String?>(null)
    var path by mutableStateOf<String?>(null)
    var content by mutableStateOf("")
    var original by mutableStateOf(""); private set
    var revision by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    var lastSaved by mutableStateOf(""); private set
    val dirty get() = path != null && content != original
    var modelEndpoint by mutableStateOf(""); private set
    var modelName by mutableStateOf(""); private set
    var visionModelName by mutableStateOf(""); private set
    var pendingAttachments by mutableStateOf<List<AttachmentAsset>>(emptyList()); private set
    private val pendingOwnedIds = mutableSetOf<String>()
    var attachmentMessage by mutableStateOf<String?>(null)
    var personalDrafts by mutableStateOf<List<PersonalDraft>>(emptyList()); private set
    var allPersonalDrafts by mutableStateOf<List<PersonalDraft>>(emptyList()); private set
    var configured by mutableStateOf(false); private set
    var diagnosing by mutableStateOf(false); private set
    var modelDiagnostic by mutableStateOf(""); private set
    var reminderSummary by mutableStateOf(ReminderSyncSummary()); private set
    var reminderLogs by mutableStateOf<List<ReminderLogEntry>>(emptyList()); private set
    var reminderMessage by mutableStateOf<String?>(null)
    var appUpdateBusy by mutableStateOf(false); private set
    var appUpdateStatus by mutableStateOf(""); private set
    var appUpdateRelease by mutableStateOf<AppRelease?>(null); private set
    var appUpdateProgress by mutableIntStateOf(-1); private set
    var appUpdateReady by mutableStateOf(false); private set
    var appUpdatePermissionNeeded by mutableStateOf(false); private set

    var cloudBackupView by mutableStateOf(CloudBackupSettingsView()); private set
    var cloudBackupBusy by mutableStateOf(false); private set
    var cloudBackupMessage by mutableStateOf(""); private set
    var cloudSnapshots by mutableStateOf<List<CloudBackupSnapshot>>(emptyList()); private set
    var cloudRetention by mutableIntStateOf(10); private set
    var cloudRestoreCandidate by mutableStateOf<CloudRestoreCandidate?>(null); private set

    var toolPermissions by mutableStateOf(ToolPermissionsView()); private set
    var toolAuditRecords by mutableStateOf<List<ToolAuditRecord>>(emptyList()); private set
    var firecrawlTestStatus by mutableStateOf(""); private set
    var firecrawlTesting by mutableStateOf(false); private set
    var connectorsSnapshot by mutableStateOf(PhoneConnectorsSnapshot()); private set
    var connectorMessage by mutableStateOf<String?>(null)
    var assistantFiles by mutableStateOf<List<AssistantFileRecord>>(emptyList()); private set
    var syncingAssistantFiles by mutableStateOf(false); private set
    var openAssistantFilesHub by mutableStateOf(false)
    var openDocumentKbHub by mutableStateOf(false)
    var neteaseMailBusy by mutableStateOf(false); private set
    var weixinQrSession by mutableStateOf<WeixinQrStartInfo?>(null); private set
    var weixinQrHint by mutableStateOf(""); private set
    var weixinNeedVerifyCode by mutableStateOf(false); private set
    var weixinBusy by mutableStateOf(false); private set
    private var weixinPollJob: Job? = null

    // 0.13.0 Today feature pack & 0.17.0 Interactive Card Sandbox states
    private val liveWidgetStore = LiveWidgetStore(app)
    private val interactiveCardStore = InteractiveCardStore(app)
    private val healthNotesStore = HealthNotesStore(app)
    var replyQuote by mutableStateOf("")
    var editingUserEventId by mutableStateOf<String?>(null)
    var liveWidgets by mutableStateOf<List<LiveWidgetItem>>(emptyList()); private set
    var interactiveCards by mutableStateOf<List<InteractiveCard>>(emptyList()); private set
    var cardBridgeNotice by mutableStateOf("")
    var cardsSyncBusy by mutableStateOf(false); private set
    var skills by mutableStateOf<List<AssistantSkill>>(emptyList()); private set
    var skillsBusy by mutableStateOf(false); private set
    var skillsMessage by mutableStateOf<String?>(null)
    var githubSkillCandidates by mutableStateOf<List<GitHubSkillCandidate>>(emptyList()); private set
    private var githubScanToken: String = ""
    var mcpServers by mutableStateOf<List<McpServerConfig>>(emptyList()); private set
    var mcpBusy by mutableStateOf(false); private set
    var mcpMessage by mutableStateOf<String?>(null)
    var healthNotes by mutableStateOf<List<HealthManualNote>>(emptyList()); private set
    var agentProfile by mutableStateOf(AgentProfileConfig()); private set

    fun handleIncomingShare(payload: IncomingSharePayload) {
        if (!payload.isNotEmpty) return
        tab = 0
        if (payload.text.isNotBlank()) {
            input = if (input.isBlank()) payload.text else "$input\n${payload.text}"
        }
        if (payload.uris.isNotEmpty()) {
            importAttachments(payload.uris)
        }
    }

    fun saveHtmlToAssistantFolder(html: String) {
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MMdd_HHmmss"))
                AssistantFilesManager.saveFile(
                    context = getApplication(),
                    rawName = "interactive_$stamp.html",
                    bytes = html.toByteArray(Charsets.UTF_8),
                    mimeType = "text/html",
                    source = "助理生成",
                    note = "交互页面快照",
                )
            }
            assistantFiles = withContext(Dispatchers.IO) { AssistantFilesManager.listFiles(getApplication()) }
            attachmentMessage = "已保存交互页面到「助理文件夹」：${saved.name}"
        }
    }

    fun addLiveWidget(item: LiveWidgetItem) {
        viewModelScope.launch {
            liveWidgets = withContext(Dispatchers.IO) { liveWidgetStore.add(item) }
        }
    }

    fun moveLiveWidgetUp(id: String) {
        viewModelScope.launch {
            liveWidgets = withContext(Dispatchers.IO) { liveWidgetStore.moveUp(id) }
        }
    }

    fun removeLiveWidget(id: String) {
        viewModelScope.launch {
            liveWidgets = withContext(Dispatchers.IO) { liveWidgetStore.remove(id) }
        }
    }

    fun toggleHabitWidget(id: String) {
        viewModelScope.launch {
            liveWidgets = withContext(Dispatchers.IO) { liveWidgetStore.toggleHabitToday(id) }
        }
    }

    fun recordPomodoroWidget(id: String) {
        viewModelScope.launch {
            liveWidgets = withContext(Dispatchers.IO) { liveWidgetStore.recordPomodoroDone(id) }
        }
    }

    fun addInteractiveCardFromTemplate(templateId: String) {
        viewModelScope.launch {
            val card = InteractiveCardStore.createFromTemplate(templateId)
            interactiveCards = withContext(Dispatchers.IO) { interactiveCardStore.upsert(card) }
            cardBridgeNotice = "已添加卡片：${card.title}"
            if (computer.isReady) {
                runCatching { withContext(Dispatchers.IO) { computer.upsertCloudCard(card) } }
            }
        }
    }

    fun pinInteractiveCard(card: InteractiveCard) {
        viewModelScope.launch {
            interactiveCards = withContext(Dispatchers.IO) { interactiveCardStore.upsert(card.copy(pinned = true)) }
            cardBridgeNotice = "已固定「${card.title}」到今日"
            if (computer.isReady) {
                runCatching { withContext(Dispatchers.IO) { computer.upsertCloudCard(card.copy(pinned = true)) } }
            }
        }
    }

    fun removeInteractiveCard(cardId: String) {
        viewModelScope.launch {
            interactiveCards = withContext(Dispatchers.IO) { interactiveCardStore.remove(cardId) }
            if (computer.isReady) {
                withContext(Dispatchers.IO) { computer.deleteCloudCard(cardId) }
            }
        }
    }

    fun syncInteractiveCards() {
        if (cardsSyncBusy || !computer.isReady) return
        viewModelScope.launch {
            cardsSyncBusy = true
            try {
                val merged = withContext(Dispatchers.IO) {
                    val remote = computer.listCloudCards()
                    val localMap = interactiveCardStore.load().associateBy { it.id }.toMutableMap()
                    remote.forEach { rc ->
                        val loc = localMap[rc.id]
                        if (loc == null || rc.updatedAt > loc.updatedAt) {
                            localMap[rc.id] = rc.copy(pinned = true)
                        }
                    }
                    val remoteMap = remote.associateBy { it.id }
                    localMap.values.forEach { lc ->
                        val rc = remoteMap[lc.id]
                        if (rc == null || lc.updatedAt > rc.updatedAt) {
                            runCatching { computer.upsertCloudCard(lc) }
                        }
                    }
                    interactiveCardStore.save(localMap.values.toList())
                    interactiveCardStore.load()
                }
                interactiveCards = merged
                cardBridgeNotice = "已同步 ${merged.size} 张交互卡片"
            } catch (e: Exception) {
                cardBridgeNotice = e.message ?: "同步交互卡片失败"
            } finally {
                cardsSyncBusy = false
            }
        }
    }

    fun handleCardBridgeEvent(card: InteractiveCard, ev: CardBridgeEvent) {
        viewModelScope.launch {
            when (ev.type) {
                "save_state" -> {
                    val nextList = withContext(Dispatchers.IO) {
                        if (interactiveCardStore.load().none { it.id == card.id }) {
                            interactiveCardStore.upsert(card)
                        }
                        interactiveCardStore.updateState(card.id, ev.stateJson, "已更新状态")
                    }
                    interactiveCards = nextList
                    if (computer.isReady && ev.stateJson.isNotBlank()) {
                        runCatching { withContext(Dispatchers.IO) { computer.pushCardEvent(card.id, ev.stateJson, "save_state", ev.payloadJson) } }
                    }
                }
                "add_todo" -> {
                    val title = ev.todoTitle.trim().take(200)
                    if (title.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            val due = ev.todoDue.trim()
                            val dueAt = TodoTimeResolver.resolve(due)
                            store.addTodo(title, due, "card: ${card.title}", "card-${java.util.UUID.randomUUID()}", if (due.isBlank()) "pending_time" else "not_scheduled", "", dueAt)
                            LocalReminderScheduler.syncAll(getApplication(), store)
                        }
                        cardBridgeNotice = "已从卡片添加待办：$title"
                        refresh()
                    }
                }
                "send_to_assistant" -> {
                    val prompt = ev.prompt.trim()
                    if (prompt.isNotEmpty()) {
                        val latestCard = interactiveCards.firstOrNull { it.id == card.id } ?: card
                        val combined = "$prompt\n\n[来自交互卡片「${latestCard.title}」当前状态]\n${latestCard.stateJson.take(1500)}"
                        input = combined
                        tab = 0
                        cardBridgeNotice = "已将卡片状态发到对话"
                        send()
                    }
                }
                "copy_text" -> {
                    copyTextToPhoneClipboard(ev.text)
                    cardBridgeNotice = "已复制到手机剪贴板"
                }
                "toast" -> {
                    cardBridgeNotice = ev.message.ifBlank { "收到卡片消息" }
                }
                else -> {
                    cardBridgeNotice = "卡片事件：${ev.eventName.ifBlank { ev.type }}"
                    if (computer.isReady) {
                        runCatching { withContext(Dispatchers.IO) { computer.pushCardEvent(card.id, card.stateJson, ev.eventName, ev.payloadJson) } }
                    }
                }
            }
        }
    }

    fun toggleSkill(id: String, enabled: Boolean) {
        viewModelScope.launch {
            skills = withContext(Dispatchers.IO) { runtime.skillsStore.setEnabled(id, enabled) }
        }
    }

    fun addCustomSkill(name: String, description: String, instruction: String) {
        viewModelScope.launch {
            skills = withContext(Dispatchers.IO) { runtime.skillsStore.addCustom(name, description, instruction) }
        }
    }

    fun deleteCustomSkill(id: String) {
        viewModelScope.launch {
            skills = withContext(Dispatchers.IO) { runtime.skillsStore.deleteCustom(id) }
        }
    }

    fun clearGitHubSkillScan() {
        githubSkillCandidates = emptyList()
        githubScanToken = ""
    }

    fun scanGitHubSkills(repoInput: String, token: String = "") {
        if (skillsBusy) return
        skillsBusy = true
        skillsMessage = "正在扫描 GitHub 仓库中的 SKILL.md…"
        githubScanToken = token
        viewModelScope.launch {
            try {
                val found = GitHubSkillImporter.discover(repoInput, token)
                if (found.size == 1) {
                    val downloaded = GitHubSkillImporter.downloadSkill(found.single(), token)
                    skills = withContext(Dispatchers.IO) { runtime.skillsStore.upsertFromGitHub(listOf(downloaded)) }
                    githubSkillCandidates = emptyList()
                    skillsMessage = "已从 GitHub 导入并启用技能「${downloaded.name}」。"
                } else {
                    githubSkillCandidates = found
                    skillsMessage = "发现 ${found.size} 个技能，请勾选要下载导入的项目。"
                }
            } catch (e: Exception) {
                githubSkillCandidates = emptyList()
                skillsMessage = "扫描 GitHub 失败：${e.message ?: "请检查网络或仓库地址"}"
            } finally {
                skillsBusy = false
            }
        }
    }

    fun importSelectedGitHubSkills(selected: List<GitHubSkillCandidate>) {
        if (skillsBusy || selected.isEmpty()) return
        skillsBusy = true
        val token = githubScanToken
        skillsMessage = "正在下载 ${selected.size} 个技能…"
        viewModelScope.launch {
            try {
                val downloaded = mutableListOf<AssistantSkill>()
                val failed = mutableListOf<String>()
                for (c in selected.take(15)) {
                    runCatching { GitHubSkillImporter.downloadSkill(c, token) }
                        .onSuccess { downloaded += it }
                        .onFailure { failed += c.nameHint }
                }
                if (downloaded.isNotEmpty()) {
                    skills = withContext(Dispatchers.IO) { runtime.skillsStore.upsertFromGitHub(downloaded) }
                }
                githubSkillCandidates = emptyList()
                skillsMessage = buildString {
                    append("已成功导入 ${downloaded.size} 个 GitHub 技能")
                    if (downloaded.isNotEmpty()) append("（${downloaded.joinToString("、") { it.name }}）")
                    if (failed.isNotEmpty()) append("；${failed.size} 个下载失败：${failed.joinToString("、")}")
                    append("。")
                }
            } catch (e: Exception) {
                skillsMessage = "导入 GitHub 技能失败：${e.message}"
            } finally {
                skillsBusy = false
            }
        }
    }

    fun syncGitHubSkill(skill: AssistantSkill) {
        if (skillsBusy || skill.sourceUrl.isBlank()) return
        skillsBusy = true
        skillsMessage = "正在同步更新「${skill.name}」…"
        viewModelScope.launch {
            try {
                val candidate = GitHubSkillCandidate(
                    path = skill.name,
                    nameHint = skill.name,
                    rawUrl = skill.sourceUrl,
                    repoLabel = skill.sourceRepo,
                )
                val updated = GitHubSkillImporter.downloadSkill(candidate)
                skills = withContext(Dispatchers.IO) { runtime.skillsStore.upsertFromGitHub(listOf(updated)) }
                skillsMessage = "已同步最新内容：「${updated.name}」。"
            } catch (e: Exception) {
                skillsMessage = "同步「${skill.name}」失败：${e.message}"
            } finally {
                skillsBusy = false
            }
        }
    }

    fun addAndTestMcpServer(name: String, url: String, token: String) {
        if (mcpBusy) return
        mcpBusy = true
        mcpMessage = "正在连接并预检 $name…"
        viewModelScope.launch {
            try {
                val tools = RemoteMcpClient.preflightAndListTools(url, token)
                val nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                val cfg = McpServerConfig(
                    id = "mcp_${java.util.UUID.randomUUID().toString().take(8)}",
                    name = name,
                    url = url,
                    bearerToken = token,
                    enabled = true,
                    tools = tools,
                    lastCheckedAt = nowStr,
                    lastError = "",
                )
                mcpServers = withContext(Dispatchers.IO) { runtime.mcpStore.upsert(cfg) }
                mcpMessage = "预检通过：已接入「$name」，发现 ${tools.size} 个工具。"
            } catch (e: Exception) {
                val nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                val cfg = McpServerConfig(
                    id = "mcp_${java.util.UUID.randomUUID().toString().take(8)}",
                    name = name,
                    url = url,
                    bearerToken = token,
                    enabled = false,
                    tools = emptyList(),
                    lastCheckedAt = nowStr,
                    lastError = e.message ?: "连接失败",
                )
                mcpServers = withContext(Dispatchers.IO) { runtime.mcpStore.upsert(cfg) }
                mcpMessage = "预检失败（已暂存为停用）：${e.message ?: "请检查端点地址与 Token"}"
            } finally {
                mcpBusy = false
            }
        }
    }

    fun retestMcpServer(srv: McpServerConfig) {
        if (mcpBusy) return
        mcpBusy = true
        mcpMessage = "正在重新预检「${srv.name}」…"
        viewModelScope.launch {
            val nowStr = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            try {
                val tools = RemoteMcpClient.preflightAndListTools(srv.url, srv.bearerToken)
                val updated = srv.copy(tools = tools, lastCheckedAt = nowStr, lastError = "", enabled = true)
                mcpServers = withContext(Dispatchers.IO) { runtime.mcpStore.upsert(updated) }
                mcpMessage = "「${srv.name}」预检成功，发现 ${tools.size} 个工具。"
            } catch (e: Exception) {
                val updated = srv.copy(lastCheckedAt = nowStr, lastError = e.message ?: "连接失败")
                mcpServers = withContext(Dispatchers.IO) { runtime.mcpStore.upsert(updated) }
                mcpMessage = "「${srv.name}」预检失败：${e.message}"
            } finally {
                mcpBusy = false
            }
        }
    }

    fun toggleMcpServer(id: String, enabled: Boolean) {
        viewModelScope.launch {
            mcpServers = withContext(Dispatchers.IO) { runtime.mcpStore.setEnabled(id, enabled) }
        }
    }

    fun deleteMcpServer(id: String) {
        viewModelScope.launch {
            mcpServers = withContext(Dispatchers.IO) { runtime.mcpStore.remove(id) }
        }
    }

    fun addHealthNote(weightKg: String, mood: String, note: String) {
        viewModelScope.launch {
            healthNotes = withContext(Dispatchers.IO) { healthNotesStore.add(weightKg, mood, note) }
        }
    }

    fun deleteHealthNote(id: String) {
        viewModelScope.launch {
            healthNotes = withContext(Dispatchers.IO) { healthNotesStore.remove(id) }
        }
    }

    fun saveAgentProfile(cfg: AgentProfileConfig) {
        viewModelScope.launch {
            agentProfile = withContext(Dispatchers.IO) { runtime.agentProfileStore.save(cfg) }
        }
    }

    fun refreshConnectors() {
        viewModelScope.launch {
            val (snap, files) = withContext(Dispatchers.IO) {
                runtime.connectors.refresh(store.snapshot().rows("todos")) to AssistantFilesManager.listFiles(getApplication())
            }
            connectorsSnapshot = snap
            assistantFiles = files
        }
    }

    fun refreshAssistantFiles() {
        viewModelScope.launch {
            assistantFiles = withContext(Dispatchers.IO) { AssistantFilesManager.listFiles(getApplication()) }
        }
    }

    fun syncAssistantFilesFromComputer(silentIfEmpty: Boolean = false) {
        if (syncingAssistantFiles) return
        viewModelScope.launch {
            syncingAssistantFiles = true
            try {
                val (synced, files, snap) = withContext(Dispatchers.IO) {
                    val count = AssistantFilesManager.syncFromComputer(getApplication(), runtime.computer)
                    val list = AssistantFilesManager.listFiles(getApplication())
                    val s = runtime.connectors.refresh(store.snapshot().rows("todos"))
                    Triple(count, list, s)
                }
                assistantFiles = files
                connectorsSnapshot = snap
                if (synced > 0) {
                    connectorMessage = "已从电脑同步 $synced 个文件到「助理文件夹」（同时已存至 Download/PersonalAssistant）。"
                } else if (!silentIfEmpty) {
                    connectorMessage = if (runtime.computer.isCloudRelayMode) "电脑端暂无新文件需要同步。" else "请先在「设置 → 账号云备份」登录云账号，即可接收电脑传来的文件。"
                }
            } catch (e: Exception) {
                if (!silentIfEmpty) connectorMessage = "同步电脑文件失败：${e.message ?: "请检查网络"}"
            } finally {
                syncingAssistantFiles = false
            }
        }
    }

    fun deleteAssistantFile(name: String) {
        viewModelScope.launch {
            val (files, snap) = withContext(Dispatchers.IO) {
                AssistantFilesManager.deleteFile(getApplication(), name)
                AssistantFilesManager.listFiles(getApplication()) to runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            assistantFiles = files
            connectorsSnapshot = snap
            connectorMessage = "已删除「$name」。"
        }
    }

    fun removeSavedAlarm(id: String) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.removeSavedAlarm(id)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
        }
    }

    fun retriggerSavedAlarm(rec: SavedAlarmRecord) {
        val ok = if (rec.kind == "timer") {
            SystemAlarmConnector.launchTimer(getApplication(), rec.durationSeconds.coerceAtLeast(1), rec.label, skipUi = false)
        } else {
            SystemAlarmConnector.launchAlarm(getApplication(), rec.hour, rec.minute, rec.label, skipUi = false)
        }
        connectorMessage = if (ok) "已在系统时钟打开「${rec.timeLabel} ${rec.label}」。" else "未检测到系统时钟应用。"
    }

    fun executeChatAlarmAction(action: ChatAlarmAction) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                if (action.needsEnable) {
                    runtime.connectors.settings.setAlarmClock(true)
                }
                val launched = if (action.isTimer) {
                    SystemAlarmConnector.launchTimer(getApplication(), action.seconds.coerceAtLeast(1), action.label, skipUi = false)
                } else {
                    SystemAlarmConnector.launchAlarm(getApplication(), action.hour, action.minute, action.label, skipUi = false)
                }
                if (launched) {
                    val createdAt = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    if (action.isTimer) {
                        val dur = SystemAlarmConnector.formatDuration(action.seconds.coerceAtLeast(1))
                        runtime.connectors.settings.setLastAlarmAction("最近执行：开始 $dur 倒计时（${action.label}）")
                        runtime.connectors.settings.addSavedAlarm(
                            SavedAlarmRecord(
                                id = "tmr_${java.util.UUID.randomUUID().toString().take(8)}",
                                kind = "timer",
                                timeLabel = dur,
                                durationSeconds = action.seconds.coerceAtLeast(1),
                                label = action.label,
                                createdAt = createdAt,
                            ),
                        )
                    } else {
                        val timeStr = "%02d:%02d".format(action.hour, action.minute)
                        runtime.connectors.settings.setLastAlarmAction("最近执行：设置系统闹钟 $timeStr（${action.label}）")
                        runtime.connectors.settings.addSavedAlarm(
                            SavedAlarmRecord(
                                id = "alm_${java.util.UUID.randomUUID().toString().take(8)}",
                                kind = "alarm",
                                timeLabel = timeStr,
                                hour = action.hour,
                                minute = action.minute,
                                label = action.label,
                                createdAt = createdAt,
                            ),
                        )
                    }
                }
                launched
            }
            refreshConnectors()
            if (!ok) {
                error = "未能唤起系统时钟（请确认手机已安装系统时钟 App 并允许跳转）。"
            }
        }
    }

    fun setAlarmClockConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setAlarmClock(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开闹钟和计时器连接。" else "已连接闹钟和计时器，可在对话中直接设置系统闹钟或倒计时。"
        }
    }

    fun setCalendarConnector(enabled: Boolean, writeEnabled: Boolean? = null) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setCalendar(enabled, writeEnabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开安卓日历连接，停止读取日程。" else null
        }
    }

    fun setUsageStatsConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setUsageStats(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开安卓使用时间，停止本地汇总。" else null
        }
    }

    fun setContactsConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setContacts(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开通讯录连接，停止读取联系人。" else null
        }
    }

    fun setFilesConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setFiles(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开安卓文件系统连接，并已释放已授权目录权限。" else null
        }
    }

    fun addGrantedFolder(uri: Uri) = action {
        val app = getApplication<Application>()
        runCatching {
            app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runtime.connectors.settings.addGrantedFolder(uri)
        val snap = runtime.connectors.refresh(store.snapshot().rows("todos"))
        withContext(Dispatchers.Main) {
            connectorsSnapshot = snap
            connectorMessage = "已授权目录「${PhoneFilesConnector.labelFromTreeUri(uri)}」，可在对话中检索其中的文件。"
        }
    }

    fun removeGrantedFolder(uriStr: String) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.removeGrantedFolder(uriStr)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = "已移除该授权目录。"
        }
    }

    fun setLocationConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setLocation(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开安卓位置连接，停止读取位置参考。" else null
        }
    }

    fun setNotificationsConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setNotifications(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开通知连接，并已清空通知缓存。" else null
        }
    }

    fun clearCapturedNotifications() {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.clearCapturedNotifications()
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = "已清空本地通知缓存。"
        }
    }

    fun setSmsConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setSms(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开短信连接，停止读取收件箱。" else null
        }
    }

    fun setTaobaoConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setTaobao(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开淘宝 / 拼多多 / 快递连接。" else null
        }
    }

    fun toggleExpressPicked(key: String, picked: Boolean) {
        val currentTb = connectorsSnapshot.taobao
        connectorsSnapshot = connectorsSnapshot.copy(
            taobao = currentTb.copy(
                items = currentTb.items.map { if (it.key == key) it.copy(pickedUp = picked) else it },
            ),
        )
        viewModelScope.launch(Dispatchers.IO) {
            runtime.connectors.settings.setExpressPicked(key, picked)
        }
    }

    fun connectNeteaseMail(email: String, authCode: String, onDone: (Boolean) -> Unit = {}) {
        if (neteaseMailBusy) return
        viewModelScope.launch {
            neteaseMailBusy = true
            try {
                val (sync, snap) = withContext(Dispatchers.IO) {
                    val cleanEmail = email.trim().lowercase()
                    val cleanCode = authCode.trim()
                    val res = NeteaseMailConnector.syncInbox(cleanEmail, cleanCode, limit = 20)
                    NeteaseMailSecretStore(getApplication()).saveAuthCode(cleanEmail, cleanCode)
                    runtime.connectors.settings.saveNeteaseMailSync(cleanEmail, res)
                    res to runtime.connectors.refresh(store.snapshot().rows("todos"))
                }
                connectorsSnapshot = snap
                connectorMessage = "网易邮箱已连接（共 ${sync.totalInboxCount} 封收件箱邮件，已拉取最近 ${sync.recentMails.size} 封，只读不改未读状态）。"
                onDone(true)
            } catch (e: Exception) {
                connectorMessage = "连接网易邮箱失败：${e.message ?: "请检查邮箱地址、IMAP 开关与授权码"}"
                onDone(false)
            } finally {
                neteaseMailBusy = false
            }
        }
    }

    fun syncNeteaseMail() {
        if (neteaseMailBusy) return
        viewModelScope.launch {
            neteaseMailBusy = true
            try {
                val (sync, snap) = withContext(Dispatchers.IO) {
                    val email = runtime.connectors.settings.loadNeteaseMailEmail()
                    val code = NeteaseMailSecretStore(getApplication()).loadAuthCode(email)
                        ?: throw IllegalStateException("请重新填写网易邮箱授权码")
                    val res = NeteaseMailConnector.syncInbox(email, code, limit = 20)
                    runtime.connectors.settings.saveNeteaseMailSync(email, res)
                    res to runtime.connectors.refresh(store.snapshot().rows("todos"))
                }
                connectorsSnapshot = snap
                connectorMessage = "已同步网易邮箱最新 ${sync.recentMails.size} 封收件箱邮件（未读 ${sync.recentMails.count { it.unseen }} 封）。"
            } catch (e: Exception) {
                connectorMessage = "同步网易邮箱失败：${e.message ?: "请检查网络或授权码"}"
            } finally {
                neteaseMailBusy = false
            }
        }
    }

    fun disconnectNeteaseMail() {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setNeteaseMail(false)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = "已断开网易邮箱连接，并彻底清除本机加密授权码与邮件缓存。"
        }
    }

    fun startWeixinQrLogin() {
        if (weixinBusy) return
        weixinPollJob?.cancel()
        viewModelScope.launch {
            weixinBusy = true
            weixinNeedVerifyCode = false
            try {
                val qr = withContext(Dispatchers.IO) { computer.weixinLoginStart() }
                weixinQrSession = qr
                weixinQrHint = qr.message
                startWeixinPollLoop(qr.sessionId)
            } catch (e: Exception) {
                connectorMessage = "生成微信绑定二维码失败：${e.message ?: "请检查云账号登录与网络"}"
            } finally {
                weixinBusy = false
            }
        }
    }

    private fun startWeixinPollLoop(sessionId: String) {
        weixinPollJob?.cancel()
        weixinPollJob = viewModelScope.launch {
            repeat(120) {
                kotlinx.coroutines.delay(2_000L)
                if (weixinQrSession?.sessionId != sessionId) return@launch
                val res = runCatching { withContext(Dispatchers.IO) { computer.weixinLoginPoll(sessionId) } }.getOrNull()
                    ?: return@repeat
                weixinQrHint = res.message
                when (res.status) {
                    "need_verifycode" -> {
                        weixinNeedVerifyCode = true
                        return@launch
                    }
                    "confirmed" -> {
                        handleWeixinConfirmed(res.botId)
                        return@launch
                    }
                    "expired", "verify_code_blocked" -> {
                        return@launch
                    }
                }
            }
        }
    }

    fun submitWeixinVerifyCode(code: String) {
        val sess = weixinQrSession ?: return
        val clean = code.trim()
        if (clean.isBlank() || weixinBusy) return
        viewModelScope.launch {
            weixinBusy = true
            try {
                val res = withContext(Dispatchers.IO) { computer.weixinLoginPoll(sess.sessionId, clean) }
                weixinQrHint = res.message
                when (res.status) {
                    "confirmed" -> handleWeixinConfirmed(res.botId)
                    "need_verifycode" -> weixinNeedVerifyCode = true
                    "expired", "verify_code_blocked" -> weixinNeedVerifyCode = false
                    else -> {
                        weixinNeedVerifyCode = false
                        startWeixinPollLoop(sess.sessionId)
                    }
                }
            } catch (e: Exception) {
                weixinQrHint = "提交验证码失败：${e.message ?: "请重试"}"
            } finally {
                weixinBusy = false
            }
        }
    }

    private suspend fun handleWeixinConfirmed(botId: String) {
        weixinPollJob?.cancel()
        weixinQrSession = null
        weixinNeedVerifyCode = false
        val (llmSynced, snap) = withContext(Dispatchers.IO) {
            var syncedModel = ""
            val modelCfg = runCatching { settings.load() }.getOrNull()
            if (modelCfg != null && modelCfg.configured) {
                runCatching {
                    computer.weixinSyncLlm(modelCfg.endpoint, modelCfg.model, modelCfg.apiKey)
                    syncedModel = modelCfg.model
                }
            }
            runtime.connectors.settings.setWeixin(true, botId, syncedModel)
            syncedModel to runtime.connectors.refresh(store.snapshot().rows("todos"))
        }
        connectorsSnapshot = snap
        connectorMessage = if (llmSynced.isNotBlank()) {
            "微信 ClawBot 绑定成功！已自动同步本机模型（$llmSynced），现在可在微信直接 24×7 对话或发 /电脑 派发任务。"
        } else {
            "微信 ClawBot 绑定成功！配置本机 AI 模型后点击「同步本机 AI 模型」即可开启微信 24×7 对话。"
        }
    }

    fun cancelWeixinQrDialog() {
        weixinPollJob?.cancel()
        weixinQrSession = null
        weixinNeedVerifyCode = false
        weixinQrHint = ""
    }

    fun syncWeixinLlmFromLocalModel() {
        if (weixinBusy) return
        viewModelScope.launch {
            weixinBusy = true
            try {
                val (modelNameSynced, snap) = withContext(Dispatchers.IO) {
                    val cfg = settings.load()
                    require(cfg.configured) { "请先在「设置 → 模型」配置 API Key 与模型" }
                    computer.weixinSyncLlm(cfg.endpoint, cfg.model, cfg.apiKey)
                    runtime.connectors.settings.setWeixin(true, runtime.connectors.settings.loadWeixinBotId(), cfg.model)
                    cfg.model to runtime.connectors.refresh(store.snapshot().rows("todos"))
                }
                connectorsSnapshot = snap
                connectorMessage = "已同步本机 AI 模型（$modelNameSynced）到云端微信网关，微信 24×7 AI 对话已就绪。"
            } catch (e: Exception) {
                connectorMessage = "同步模型失败：${e.message ?: "请检查网络或模型配置"}"
            } finally {
                weixinBusy = false
            }
        }
    }

    fun disconnectWeixin() {
        if (weixinBusy) return
        weixinPollJob?.cancel()
        viewModelScope.launch {
            weixinBusy = true
            try {
                val snap = withContext(Dispatchers.IO) {
                    runCatching { computer.weixinDisconnect() }
                    runtime.connectors.settings.setWeixin(false)
                    runtime.connectors.refresh(store.snapshot().rows("todos"))
                }
                connectorsSnapshot = snap
                weixinQrSession = null
                weixinNeedVerifyCode = false
                connectorMessage = "已解绑微信 ClawBot，云端长轮询已停止并清除机器人凭据。"
            } finally {
                weixinBusy = false
            }
        }
    }

    fun setXiaomiHealthConnector(enabled: Boolean) {
        viewModelScope.launch {
            val snap = withContext(Dispatchers.IO) {
                runtime.connectors.settings.setXiaomiHealth(enabled)
                runtime.connectors.refresh(store.snapshot().rows("todos"))
            }
            connectorsSnapshot = snap
            connectorMessage = if (!enabled) "已断开小米运动健康连接，并已清空导入缓存。" else null
        }
    }

    fun writeCalendarEvent(title: String, startMillis: Long, endMillis: Long) = action {
        val id = SystemCalendarConnector.writeEvent(getApplication(), title, startMillis, endMillis, "由个人助理经用户确认写入")
        val snap = runtime.connectors.refresh(store.snapshot().rows("todos"))
        withContext(Dispatchers.Main) {
            connectorsSnapshot = snap
            connectorMessage = "已写入系统日历：「$title」（事件 #$id）。"
        }
    }

    fun importXiaomiHealthUri(uri: Uri) = action {
        val app = getApplication<Application>()
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "xiaomi-health.csv"
        val raw = app.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: throw IllegalStateException("无法读取所选健康数据文件")
        val days = XiaomiHealthConnector.parseXiaomiHealthExportMultiDay(name, raw)
        runtime.connectors.settings.setXiaomiHealth(true)
        runtime.connectors.settings.saveHealthHistory(days)
        val latest = days.last()
        val snap = runtime.connectors.refresh(store.snapshot().rows("todos"))
        withContext(Dispatchers.Main) {
            connectorsSnapshot = snap
            connectorMessage = "已导入小米健康 ${days.size} 天数据（最新 ${latest.date}：步数 ${latest.steps}、睡眠 ${AppUsageConnector.formatMinutes(latest.sleepMinutes)}）。"
        }
    }

    fun setToolPermission(permission: ToolPermission, enabled: Boolean) {
        viewModelScope.launch {
            val (perms, logs) = withContext(Dispatchers.IO) {
                runtime.toolSettings.setPermission(permission, enabled)
                runtime.toolSettings.view() to runtime.toolSettings.recentRecords(20)
            }
            toolPermissions = perms
            toolAuditRecords = logs
        }
    }

    fun saveFirecrawlSettings(baseUrl: String, apiKey: String, clearKey: Boolean, fallbackDeepSeek: Boolean = true) = action {
        runtime.toolSettings.saveFirecrawl(baseUrl, apiKey, clearKey, fallbackDeepSeek)
        val perms = runtime.toolSettings.view()
        withContext(Dispatchers.Main) {
            toolPermissions = perms
            firecrawlTestStatus = "已保存 Firecrawl 配置"
        }
    }

    fun testFirecrawlSettings(baseUrl: String, apiKey: String, clearKey: Boolean, fallbackDeepSeek: Boolean = true) {
        if (busy || firecrawlTesting) return
        firecrawlTesting = true
        firecrawlTestStatus = "正在测试 Firecrawl 连接…"
        viewModelScope.launch {
            try {
                val needSave = apiKey.isNotBlank() || clearKey ||
                    baseUrl.trim() != toolPermissions.firecrawl.baseUrl ||
                    fallbackDeepSeek != toolPermissions.firecrawl.fallbackDeepSeek
                if (needSave) {
                    val perms = withContext(Dispatchers.IO) {
                        runtime.toolSettings.saveFirecrawl(baseUrl, apiKey, clearKey, fallbackDeepSeek)
                        runtime.toolSettings.view()
                    }
                    toolPermissions = perms
                }
                val result = withContext(Dispatchers.IO) { runtime.testFirecrawlConnection() }
                firecrawlTestStatus = "✅ $result"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                firecrawlTestStatus = "❌ ${e.message ?: "Firecrawl 连接测试失败"}"
            } finally {
                firecrawlTesting = false
            }
        }
    }

    fun clearToolAuditRecords() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runtime.toolSettings.clearRecords() }
            toolAuditRecords = emptyList()
        }
    }

    internal data class CloudRestoreCandidate(
        val snapshot: CloudBackupSnapshot,
        val zipBytes: ByteArray,
        val preview: BackupPreview,
        val target: BackupTargetSnapshot,
    )

    fun clearCloudBackupMessage() { cloudBackupMessage = "" }
    fun dismissCloudRestore() { cloudRestoreCandidate = null }

    fun authenticateCloudAccount(
        register: Boolean,
        endpoint: String,
        username: String,
        password: String,
        onSuccess: () -> Unit = {},
    ) {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        cloudBackupMessage = if (register) "正在注册账号并生成专属加密密钥…" else "正在登录账号并同步专属访问凭据…"
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                val (nextView, auth) = withContext(Dispatchers.IO) {
                    val cfgStore = CloudBackupSettings(appCtx)
                    val normalizedEndpoint = cfgStore.normalize(endpoint)
                    val result = if (register) {
                        CloudBackupClient.registerAccount(normalizedEndpoint, username, password)
                    } else {
                        CloudBackupClient.loginAccount(normalizedEndpoint, username, password)
                    }
                    cfgStore.saveAccountSession(
                        rawEndpoint = normalizedEndpoint,
                        username = result.username,
                        token = result.token,
                        derivedPassphrase = result.derivedPassphrase,
                    )
                    CloudBackupScheduler.syncSchedule(appCtx)
                    cfgStore.view() to result
                }
                cloudBackupView = nextView
                cloudBackupMessage = if (register) {
                    "账号「${auth.username}」注册并登录成功：已自动绑定专属访问 Token 与本机 AES-256 加密密钥。"
                } else {
                    "账号「${auth.username}」登录成功：已自动绑定访问 Token 与本机加密密钥，可直接备份或恢复云端快照。"
                }
                onSuccess()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                cloudBackupMessage = e.message ?: if (register) "账号注册失败" else "账号登录失败"
            } finally {
                cloudBackupBusy = false
            }
        }
    }

    fun logoutCloudAccount() {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                val nextView = withContext(Dispatchers.IO) {
                    val cfgStore = CloudBackupSettings(appCtx)
                    runCatching { CloudBackupClient.logoutAccount(cfgStore.load()) }
                    cfgStore.clearAccountSession()
                    CloudBackupScheduler.syncSchedule(appCtx)
                    cfgStore.view()
                }
                cloudBackupView = nextView
                cloudSnapshots = emptyList()
                cloudRestoreCandidate = null
                cloudBackupMessage = "已退出云备份账号并清除本机备份凭据（手机上的资料、待办与聊天保持不变）。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudBackupMessage = e.message ?: "退出登录失败" }
            finally { cloudBackupBusy = false }
        }
    }

    fun saveCloudBackupConfig(
        endpoint: String,
        newToken: String,
        clearToken: Boolean,
        newPassphrase: String,
        clearPassphrase: Boolean,
        onSuccess: () -> Unit = {},
    ) {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        cloudBackupMessage = ""
        viewModelScope.launch {
            try {
                val appCtx = getApplication<Application>()
                val nextView = withContext(Dispatchers.IO) {
                    val cfgStore = CloudBackupSettings(appCtx)
                    cfgStore.save(endpoint, newToken, clearToken, newPassphrase, clearPassphrase)
                    CloudBackupScheduler.syncSchedule(appCtx)
                    cfgStore.view()
                }
                cloudBackupView = nextView
                cloudBackupMessage = "云备份配置已加密保存（仅存于本机 KeyStore，不会上传服务器）。"
                onSuccess()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudBackupMessage = e.message ?: "保存云备份配置失败" }
            finally { cloudBackupBusy = false }
        }
    }

    fun setCloudAutoWifi(enabled: Boolean) {
        if (cloudBackupBusy) return
        val appCtx = getApplication<Application>()
        viewModelScope.launch {
            try {
                val nextView = withContext(Dispatchers.IO) {
                    val cfgStore = CloudBackupSettings(appCtx)
                    if (enabled && !cfgStore.view().configured) {
                        throw CloudBackupException("请先配置访问 Token 和加密口令，再开启 Wi-Fi 每日自动备份")
                    }
                    cfgStore.setAutoWifiEnabled(enabled)
                    CloudBackupScheduler.syncSchedule(appCtx)
                    cfgStore.view()
                }
                cloudBackupView = nextView
                cloudBackupMessage = if (enabled) "已开启 Wi-Fi 每日自动加密备份。" else "已关闭自动云备份，仍可随时手动备份。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudBackupMessage = e.message ?: "切换自动备份开关失败" }
        }
    }

    fun runCloudBackupNow(passphraseOverride: String = "") {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        cloudBackupMessage = "正在本地打包并 AES-256-GCM 加密上传…"
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                val result = withContext(Dispatchers.IO) {
                    val cfgStore = CloudBackupSettings(appCtx)
                    val config = cfgStore.load()
                    val version = runCatching {
                        appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
                    }.getOrNull().orEmpty()
                    val uploaded = CloudBackupClient.uploadBackup(
                        store = store,
                        config = config,
                        appVersion = version,
                        trigger = "manual",
                        passphraseOverride = passphraseOverride,
                    )
                    cfgStore.recordBackupResult(
                        success = true,
                        status = "手动加密备份成功（云端保留 ${uploaded.keptCount}/${uploaded.retention} 份）",
                        backupId = uploaded.snapshot.id,
                        trigger = "manual",
                        atIso = uploaded.snapshot.createdAt,
                    )
                    val (retention, list) = runCatching { CloudBackupClient.listSnapshots(config) }
                        .getOrDefault(uploaded.retention to listOf(uploaded.snapshot))
                    Triple(cfgStore.view(), retention to list, uploaded)
                }
                cloudBackupView = result.first
                cloudRetention = result.second.first
                cloudSnapshots = result.second.second
                val kb = "%.1f".format(result.third.snapshot.cipherBytes / 1024.0)
                cloudBackupMessage = "云端加密备份完成（密文 $kb KB，云端已保留 ${result.third.keptCount}/${result.third.retention} 份）。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val msg = e.message ?: "云端备份失败"
                withContext(Dispatchers.IO) {
                    CloudBackupSettings(appCtx).recordBackupResult(false, "备份失败：$msg", trigger = "manual")
                }
                cloudBackupView = withContext(Dispatchers.IO) { CloudBackupSettings(appCtx).view() }
                cloudBackupMessage = msg
            } finally {
                cloudBackupBusy = false
            }
        }
    }

    fun loadCloudSnapshots(onLoaded: () -> Unit = {}) {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        cloudBackupMessage = ""
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                val (retention, list) = withContext(Dispatchers.IO) {
                    val config = CloudBackupSettings(appCtx).load()
                    CloudBackupClient.listSnapshots(config)
                }
                cloudRetention = retention
                cloudSnapshots = list
                onLoaded()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudBackupMessage = e.message ?: "读取云端备份列表失败" }
            finally { cloudBackupBusy = false }
        }
    }

    fun prepareCloudRestore(snapshot: CloudBackupSnapshot, passphraseOverride: String = "") {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        cloudBackupMessage = "正在下载并本地解密校验云端快照…"
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                val candidate = withContext(Dispatchers.IO) {
                    val config = CloudBackupSettings(appCtx).load()
                    val zipBytes = CloudBackupClient.downloadAndDecrypt(config, snapshot, passphraseOverride)
                    val target = store.backupTargetSnapshot()
                    val preview = BackupArchive.previewForBlankRestore(java.io.ByteArrayInputStream(zipBytes), target)
                    CloudRestoreCandidate(snapshot, zipBytes, preview, target)
                }
                cloudRestoreCandidate = candidate
                cloudBackupMessage = ""
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudBackupMessage = e.message ?: "解密或校验云端备份失败" }
            finally { cloudBackupBusy = false }
        }
    }

    fun confirmCloudRestore(allowOverwrite: Boolean, onRestored: () -> Unit = {}) {
        val candidate = cloudRestoreCandidate ?: return
        if (cloudBackupBusy || busy) return
        if (runtime.isChatBusy() || data.rows("tasks").any { it.str("status") in setOf("running", "queued") }) {
            cloudBackupMessage = "请等待当前对话或任务结束后再执行恢复。"
            return
        }
        cloudBackupBusy = true
        cloudBackupMessage = if (candidate.target.blank) "正在执行空白整包恢复…" else "正在先留本机保护快照并执行原子恢复…"
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                val safetyName = withContext(Dispatchers.IO) {
                    val version = runCatching {
                        appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
                    }.getOrNull().orEmpty()
                    val safety = store.restoreFromValidatedBackup(
                        zipBytes = candidate.zipBytes,
                        expectedTarget = candidate.target,
                        allowOverwrite = allowOverwrite,
                        appVersion = version,
                    )
                    LocalReminderScheduler.syncAll(appCtx, store)
                    safety
                }
                cloudRestoreCandidate = null
                closeFile()
                cloudBackupMessage = if (safetyName != null) {
                    "已从云端快照恢复完成（覆盖前已自动留存本机保护快照：$safetyName）。"
                } else {
                    "已从云端快照完成空白整包恢复。"
                }
                refresh()
                onRestored()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                cloudBackupMessage = restoreFailureMessage(e)
            } finally {
                cloudBackupBusy = false
            }
        }
    }

    fun deleteCloudSnapshot(id: String) {
        if (cloudBackupBusy) return
        cloudBackupBusy = true
        viewModelScope.launch {
            val appCtx = getApplication<Application>()
            try {
                withContext(Dispatchers.IO) {
                    val config = CloudBackupSettings(appCtx).load()
                    CloudBackupClient.deleteSnapshot(config, id)
                }
                cloudSnapshots = cloudSnapshots.filterNot { it.id == id }
                cloudBackupMessage = "已删除该云端快照。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudBackupMessage = e.message ?: "删除云端快照失败" }
            finally { cloudBackupBusy = false }
        }
    }

    fun clearAppUpdatePermissionRequest() { appUpdatePermissionNeeded = false }

    fun checkAppUpdate() {
        if(appUpdateBusy) return
        appUpdateBusy = true
        appUpdateStatus = "正在通过 HTTPS 检查更新…"
        appUpdateRelease = null
        appUpdateReady = false
        appUpdateProgress = -1
        viewModelScope.launch {
            try {
                val release = withContext(Dispatchers.IO) { AppUpdateRepository(getApplication()).fetchLatest() }
                if(release.packageName != getApplication<Application>().packageName) {
                    throw AppUpdateException("更新清单包名与当前应用不一致")
                }
                val info = getApplication<Application>().packageManager.getPackageInfo(getApplication<Application>().packageName, 0)
                val currentCode = if(android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
                if(release.versionCode > currentCode) {
                    appUpdateRelease = release
                    appUpdateStatus = "发现新版本 ${release.versionName}，下载后可调起系统安装。"
                } else {
                    appUpdateStatus = "当前已是最新版本。"
                }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { appUpdateStatus = e.message ?: "检查更新失败，请稍后重试" }
            finally { appUpdateBusy = false }
        }
    }

    fun downloadAppUpdate() {
        val release = appUpdateRelease ?: return
        if(appUpdateBusy) return
        val app = getApplication<Application>()
        if(android.os.Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            appUpdatePermissionNeeded = true
            return
        }
        appUpdateBusy = true
        appUpdateProgress = 0
        appUpdateStatus = "正在下载并校验更新包…"
        viewModelScope.launch {
            try {
                val repository = AppUpdateRepository(app)
                val file = withContext(Dispatchers.IO) {
                    repository.download(release) { progress ->
                        viewModelScope.launch(Dispatchers.Main) { appUpdateProgress = progress }
                    }
                }
                val intent = withContext(Dispatchers.IO) { repository.installIntent(file, release) }
                appUpdateReady = true
                appUpdateStatus = "更新包校验通过，已打开系统安装页；若取消，可再次点击安装。"
                app.startActivity(intent)
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                appUpdateReady = false
                appUpdateStatus = e.message ?: "下载或安装更新失败"
            } finally { appUpdateBusy = false }
        }
    }

    fun diagnoseModel(jsonObject: Boolean) {
        if (busy || diagnosing) return
        if (runtime.isChatBusy() || data.rows("tasks").any { it.str("status") in setOf("running", "queued") }) {
            modelDiagnostic = "请等待对话和任务运行结束后再测试模型。"
            return
        }
        // Set before launching so rapid clicks and other actions cannot start a second request.
        diagnosing = true
        modelDiagnostic = ""
        viewModelScope.launch {
            try {
                modelDiagnostic = withContext(Dispatchers.IO) {
                    if (runtime.isChatBusy() || store.snapshot().rows("tasks").any { it.str("status") in setOf("running", "queued") }) {
                        return@withContext "请等待对话和任务运行结束后再测试模型。"
                    }
                    val config = settings.load()
                    CloudModel(settings).diagnose(config, jsonObject)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                modelDiagnostic = "模型诊断失败，请检查已保存配置和网络状态后手动重试。"
            } finally {
                diagnosing = false
            }
        }
    }

    init { refresh() }
    fun refresh() {
        if(refreshing) return
        refreshing = true
        viewModelScope.launch {
            try {
                val state = withContext(Dispatchers.IO) {
                    val snapshot = store.snapshot()
                    val listing = store.listFiles()
                    val todoTitles = snapshot.rows("todos").associate { it.str("path") to it.str("title") }
                    val documents = listing.map { file ->
                        val name = file.str("path")
                        // Store reads are capped at 256 KiB; only a short prefix feeds display metadata.
                        val prefix = runCatching { store.readFile(name).str("content").take(8192) }.getOrDefault("")
                        libraryDocument(LibrarySource(name, file.str("size").toLongOrNull() ?: 0L, prefix, todoTitles[name].orEmpty()))
                    }
                    Triple(snapshot, listing, documents)
                }
                data = applyTodoOverlay(state.first); files = state.second; libraryDocuments = state.third
                val loadedDrafts = withContext(Dispatchers.IO) { runtime.personalStore.allDrafts() }
                allPersonalDrafts = loadedDrafts
                personalDrafts = loadedDrafts.filter { it.status == "pending" && (it.facts.isNotEmpty() || it.awards.isNotEmpty()) }
                if(path == "todo/index.md" && !dirty && !busy) {
                    val fresh = withContext(Dispatchers.IO) { store.readFile("todo/index.md") }
                    if(path == "todo/index.md" && !dirty && !busy) { content = fresh.str("content"); original = content; revision = fresh.str("revision") }
                }
                val cfg = withContext(Dispatchers.IO) { settings.view() }
                configured = cfg.configured; modelEndpoint = cfg.endpoint; modelName = cfg.model; visionModelName = cfg.visionModel
                val appCtx = getApplication<Application>()
                cloudBackupView = withContext(Dispatchers.IO) { CloudBackupSettings(appCtx).view() }
                val toolState = withContext(Dispatchers.IO) { runtime.toolSettings.view() to runtime.toolSettings.recentRecords(20) }
                toolPermissions = toolState.first
                toolAuditRecords = toolState.second
                val synced = withContext(Dispatchers.IO) {
                    val summary = LocalReminderScheduler.syncAll(appCtx, store, preloadedSnapshot = state.first)
                    val logs = ReminderSettings(appCtx).recentLogs(12)
                    summary to logs
                }
                reminderSummary = synced.first
                reminderLogs = synced.second
                val extras = withContext(Dispatchers.IO) {
                    listOf(
                        liveWidgetStore.load(),
                        runtime.skillsStore.load(),
                        runtime.mcpStore.load(),
                        healthNotesStore.load(),
                        runtime.agentProfileStore.load(),
                    )
                }
                @Suppress("UNCHECKED_CAST")
                liveWidgets = extras[0] as List<LiveWidgetItem>
                @Suppress("UNCHECKED_CAST")
                skills = extras[1] as List<AssistantSkill>
                @Suppress("UNCHECKED_CAST")
                mcpServers = extras[2] as List<McpServerConfig>
                @Suppress("UNCHECKED_CAST")
                healthNotes = extras[3] as List<HealthManualNote>
                agentProfile = extras[4] as AgentProfileConfig
                interactiveCards = withContext(Dispatchers.IO) { interactiveCardStore.load() }
            } catch(e: Exception) { error = e.message ?: "读取本地数据失败" }
            finally { refreshing = false }
        }
    }
    private fun action(block: suspend () -> Unit) {
        if (busy || diagnosing) return
        busy = true
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { block() }; refresh() }
            catch(e: Exception) { error = when {
                e is LocalStore.StoreException && e.code == "REVISION_CONFLICT" -> "原文已更新或归档，本次操作未覆盖新版本。请重新打开当前原文再编辑；旧建议可忽略。"
                e is LocalStore.StoreException && e.code == "NOT_FOUND" -> "当前原文已归档或移出，历史保存记录仍保留。"
                else -> e.message ?: "操作失败，输入已保留"
            } }
            finally { busy = false }
        }
    }
    fun send() {
        val message = input.trim()
        val attachments = pendingAttachments
        val mode = composerMode
        if(message.isEmpty() && attachments.isEmpty()) return
        if(mode == ComposerMode.TODO && attachments.isNotEmpty()) {
            error = "待办状态目前只根据文字创建；请移除附件，或切回普通聊天后询问附件。"
            return
        }
        if(mode == ComposerMode.WEB_SEARCH && (message.isEmpty() || attachments.isNotEmpty())) {
            error = if(attachments.isNotEmpty()) "联网搜索状态暂不支持同时附带文件，请移除附件后发送问题。" else "请输入要联网搜索的问题。"
            return
        }
        if(mode == ComposerMode.WORD && (
                attachments.size != 1 ||
                !(attachments.single().kind == AttachmentKind.WORD ||
                    (attachments.single().kind == AttachmentKind.SHEET && attachments.single().name.endsWith(".xlsx", ignoreCase = true)))
            )
        ) {
            error = "填写表格状态需要单独选择一份 DOCX 或 XLSX，再点击发送。"
            return
        }
        error = null
        val quoted = replyQuote.trim()
        val combinedMessage = if (quoted.isNotBlank() && message.isNotBlank()) {
            "> 引用：${quoted.replace('\n', ' ').take(120)}\n\n$message"
        } else message
        val request = composerRequest(mode, combinedMessage)
        val editTargetId = editingUserEventId
        action {
            if (!editTargetId.isNullOrBlank()) {
                val draftOpIds = runtime.personalStore.allDrafts().mapNotNull { it.operationId.takeIf(String::isNotBlank) }.toSet()
                store.removeLatestTurnIfClean(editTargetId, draftOpIds)
            }
            runtime.send(request, attachments, forceWebSearch = (mode == ComposerMode.WEB_SEARCH))
            withContext(Dispatchers.Main) {
                if(input.trim() == message) input = ""
                replyQuote = ""
                editingUserEventId = null
                composerMode = ComposerMode.CHAT
                pendingAttachments = emptyList()
                pendingOwnedIds.clear()
                attachmentMessage = null
            }
        }
    }

    fun beginEditUserMessage(event: JsonObject) {
        if (busy || diagnosing || runtime.isChatBusy()) return
        editingUserEventId = event.str("id")
        replyQuote = ""
        composerMode = ComposerMode.CHAT
        input = event.str("content")
        // Do not register existing history assets in pendingOwnedIds so removing one from composer never deletes the archive copy.
        pendingOwnedIds.clear()
        pendingAttachments = AttachmentAsset.fromEvent(event)
        tab = 0
    }

    fun cancelEditUserMessage() {
        editingUserEventId = null
        input = ""
        pendingAttachments = emptyList()
        pendingOwnedIds.clear()
    }

    fun regenerateMessage(eventId: String) = action {
        require(!runtime.isChatBusy()) { "请等待当前回复完成后再重新生成" }
        runtime.regenerateFromReply(eventId)
    }

    fun deleteChatItem(rawRange: IntRange) = action {
        require(!runtime.isChatBusy()) { "请等待当前回复完成后再删除消息" }
        val draftOpIds = runtime.personalStore.allDrafts().mapNotNull { it.operationId.takeIf(String::isNotBlank) }.toSet()
        store.deleteChatEventsInRange(rawRange, draftOpIds)
    }

    fun startNewTopic(onStarted: () -> Unit = {}) {
        if (busy || diagnosing || runtime.isChatBusy()) return
        viewModelScope.launch {
            val (started, tailId) = withContext(Dispatchers.IO) {
                val ok = runtime.startNewTopicSegment()
                val tail = store.snapshot().rows("events").lastOrNull()?.str("id").orEmpty()
                ok to tail
            }
            if (started) {
                replyQuote = ""
                if (editingUserEventId != null) {
                    editingUserEventId = null
                    input = ""
                    pendingAttachments = emptyList()
                    pendingOwnedIds.clear()
                }
                refresh()
                onStarted()
                if (tailId.isNotBlank()) {
                    showUndoToast("已开启新话题，上文已隔离并归档", "续接上文") {
                        dismissUndoToast()
                        toggleSegmentBridge(tailId, true)
                    }
                }
            } else {
                showUndoToast("当前已是新话题起点", "知道了") { dismissUndoToast() }
            }
        }
    }

    fun toggleSegmentBridge(afterEventId: String, bridged: Boolean, fallbackBoundary: SegmentBoundaryRecord? = null) {
        if (afterEventId.isBlank() || busy) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runtime.segmentStore.setBridged(afterEventId, bridged, fallbackBoundary)
            }
        }
    }

    fun confirmSegmentMemoryCandidates(afterEventId: String, selectedIds: Set<String>) {
        if (afterEventId.isBlank() || selectedIds.isEmpty() || busy) return
        action {
            val boundary = runtime.segmentStore.boundariesMap()[afterEventId] ?: return@action
            val selected = boundary.candidates.filter { it.id in selectedIds }
            var applied = 0
            selected.forEach { cand ->
                val doc = runCatching { store.readFile(cand.path) }.getOrNull()
                val before = doc?.str("content").orEmpty()
                val activeBefore = stripMemoryHistory(before)
                val delta = MemoryIntent.delta(activeBefore, cand.content)
                if (delta.isNotBlank()) {
                    val rev = doc?.str("revision")?.takeIf { it.isNotBlank() }
                    store.applyExplicitMemory(
                        cand.path,
                        delta,
                        rev,
                        "user: 对话分段沉淀确认",
                        "seg-mem:$afterEventId:${cand.id}",
                        cand.category,
                    )
                    applied++
                }
            }
            runtime.segmentStore.upsertBoundary(boundary.copy(distillStatus = "confirmed"))
            withContext(Dispatchers.Main) {
                val msg = if (applied > 0) "已留存 $applied 条重点记忆到个人资料" else "对应记忆已存在，已标记为已留存"
                showUndoToast(msg, "知道了") { dismissUndoToast() }
            }
        }
    }

    fun dismissSegmentMemoryCandidates(afterEventId: String) {
        if (afterEventId.isBlank() || busy) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val existing = runtime.segmentStore.boundariesMap()[afterEventId] ?: return@withContext
                runtime.segmentStore.upsertBoundary(existing.copy(distillStatus = "dismissed"))
            }
        }
    }
    fun importAttachments(uris: List<Uri>) = importPickerItems(uris.map {
        AttachmentPickerItem(it, name = "", mime = "", size = 0, modified = 0, isImage = false)
    })

    fun importPickerItems(items: List<AttachmentPickerItem>) {
        if(items.isEmpty()) return
        val existing = pendingAttachments
        action {
            require(existing.size + items.size <= AttachmentLimits.TOTAL_PER_TURN) { "每次最多选择 ${AttachmentLimits.TOTAL_PER_TURN} 个附件" }
            val imported = mutableListOf<AttachmentAsset>()
            val newlyOwned = mutableListOf<String>()
            val failures = mutableListOf<String>()
            var duplicates = 0
            items.forEach { item ->
                try {
                    val reused = item.attachmentId?.let { id -> runCatching {
                        runtime.attachmentStore.get(id).also { runtime.attachmentStore.verifyOriginal(it) }
                    }.getOrNull() }
                    val asset = reused ?: runtime.attachmentStore.importUri(item.uri, item.name, item.mime)
                    if((existing + imported).any { it.sha256 == asset.sha256 }) {
                        if(reused == null) runtime.attachmentStore.delete(asset)
                        duplicates++
                    } else {
                        imported += asset
                        if(reused == null) newlyOwned += asset.id
                    }
                } catch(e: AttachmentException) {
                    failures += e.message ?: "附件导入失败"
                }
            }
            withContext(Dispatchers.Main) {
                pendingAttachments = existing + imported
                pendingOwnedIds.addAll(newlyOwned)
                DocumentKbBus.notifyChanged()
                attachmentMessage = buildString {
                    if(imported.isNotEmpty()) append("已添加 ${imported.size} 个附件；发送时才会上传当前图片和文档节选。")
                    if(duplicates > 0) append(" 已跳过 $duplicates 个重复附件。")
                    if(failures.isNotEmpty()) append(" ${failures.size} 个附件未添加：").append(failures.distinct().joinToString("；"))
                }.ifBlank { null }
            }
        }
    }
    fun removePendingAttachment(id: String) {
        val target = pendingAttachments.singleOrNull { it.id == id } ?: return
        val owned = id in pendingOwnedIds
        action {
            if(owned) runtime.attachmentStore.delete(target)
            withContext(Dispatchers.Main) {
                pendingAttachments = pendingAttachments.filterNot { it.id == id }
                pendingOwnedIds.remove(id)
            }
        }
    }
    suspend fun attachmentPreview(asset: AttachmentAsset): String = withContext(Dispatchers.IO) {
        runtime.attachmentStore.previewText(asset)
    }
    fun removeKbDoc(asset: AttachmentAsset) = action {
        runtime.attachmentStore.delete(asset)
        DocumentKnowledgeBase(getApplication()).deleteMetaAndEvictCache(asset.id)
        withContext(Dispatchers.Main) { attachmentMessage = "已移除「${asset.name}」。" }
    }
    fun setKbDocEnabled(id: String, enabled: Boolean) = action {
        DocumentKnowledgeBase(getApplication()).setDocEnabled(id, enabled)
    }
    fun setKbDocSubject(id: String, subject: String) = action {
        DocumentKnowledgeBase(getApplication()).setDocSubject(id, subject)
    }
    fun importFilesToKnowledgeBase(uris: List<Uri>, defaultSubject: String = "") {
        if (uris.isEmpty()) return
        action {
            val kb = DocumentKnowledgeBase(getApplication())
            val existingHashes = runtime.attachmentStore.list().map { it.sha256 }.toSet()
            var added = 0
            var duplicates = 0
            val failures = mutableListOf<String>()
            uris.forEach { uri ->
                try {
                    val asset = runtime.attachmentStore.importUri(uri)
                    if (asset.sha256 in existingHashes) {
                        runtime.attachmentStore.delete(asset)
                        duplicates++
                    } else {
                        if (defaultSubject.isNotBlank()) kb.setDocSubject(asset.id, defaultSubject)
                        added++
                    }
                } catch (e: AttachmentException) {
                    failures += e.message ?: "导入失败"
                }
            }
            DocumentKbBus.notifyChanged()
            withContext(Dispatchers.Main) {
                attachmentMessage = buildString {
                    if (added > 0) append("已导入 $added 份文档至「文档与题库库」。")
                    if (duplicates > 0) append(" 已跳过 $duplicates 份重复文件。")
                    if (failures.isNotEmpty()) append(" 未导入：").append(failures.distinct().joinToString("；"))
                }.ifBlank { null }
            }
        }
    }
    fun clearAttachmentMessage() { attachmentMessage = null }
    fun extractPersonal(asset: AttachmentAsset) = action {
        runtime.send("请提取这份材料中属于用户本人的个人信息和获奖信息，生成待确认资料草稿。", listOf(asset))
    }
    fun fillWord(asset: AttachmentAsset) = action {
        require(asset.kind == AttachmentKind.WORD) { "仅 DOCX 支持自动填表" }
        runtime.send("请按我的已确认个人资料和获奖信息填写这份 Word 申请表；缺失项留空并列出，不覆盖原件。", listOf(asset))
    }
    fun fillSpreadsheet(asset: AttachmentAsset) = action {
        require(asset.kind == AttachmentKind.SHEET && asset.name.endsWith(".xlsx", ignoreCase = true)) { "仅 XLSX 支持自动填表" }
        runtime.send("请按我的已确认个人资料和获奖信息填写这份 Excel 表格；缺失项留空并列出，不覆盖原件。", listOf(asset))
    }
    fun exportChatReply(content: String, format: ExportDocFormat, onReady: (AttachmentAsset) -> Unit) = action {
        val published = DocumentExportSupport.exportReplyBubbleToFile(
            context = getApplication(),
            attachmentStore = runtime.attachmentStore,
            replyContent = content,
            format = format,
        )
        withContext(Dispatchers.Main) {
            attachmentMessage = "已导出「${published.asset.name}」至助理文件夹与系统 Download/PersonalAssistant 目录。"
            onReady(published.asset)
        }
    }
    fun exportConfirmedAwardsXlsx(onReady: (AttachmentAsset) -> Unit) = action {
        val published = DocumentExportSupport.exportAwardsWorkbook(
            context = getApplication(),
            attachmentStore = runtime.attachmentStore,
            personalStore = runtime.personalStore,
        )
        withContext(Dispatchers.Main) {
            attachmentMessage = "已导出「${published.asset.name}」至助理文件夹与系统 Download/PersonalAssistant 目录。"
            onReady(published.asset)
        }
    }
    fun exportAttachment(asset: AttachmentAsset, target: Uri) = action {
        val source = runtime.attachmentStore.verifyOriginal(asset)
        getApplication<Application>().contentResolver.openOutputStream(target, "wt")?.use { output ->
            source.inputStream().use { it.copyTo(output) }
        } ?: throw AttachmentException("无法写入导出位置")
        withContext(Dispatchers.Main) { attachmentMessage = "已导出副本：${asset.name}。原附件仍保留在手机。" }
    }
    fun confirmPersonalDraft(id: String, facts: Set<Int>, awards: Set<Int>) = action {
        val result = runtime.personalStore.confirm(id, facts, awards)
        withContext(Dispatchers.Main) {
            attachmentMessage = if(result.status == "confirmed") "所选资料已确认入库，获奖与佐证 Wiki 索引已更新。"
            else "所选资料已入库；未勾选候选仍保留在待确认列表。"
        }
    }
    fun confirmPersonalDraftWithEdits(
        id: String,
        facts: List<ProfileFactCandidate>,
        awards: List<AwardCandidate>,
        selectedFacts: Set<Int>,
        selectedAwards: Set<Int>,
    ) = action {
        runtime.personalStore.updateCandidates(id, facts, awards)
        val result = runtime.personalStore.confirm(id, selectedFacts, selectedAwards)
        withContext(Dispatchers.Main) {
            attachmentMessage = if (result.status == "confirmed") "所选资料已确认入库，获奖与佐证 Wiki 索引已更新。"
            else "所选资料已入库；未勾选候选仍保留在待确认列表。"
        }
    }
    fun dismissPersonalDraft(id: String) = action { runtime.personalStore.dismiss(id) }
    fun retry() = action { runtime.retryChat() }
    fun cancelChat() = action { runtime.cancelChat() }
    fun runTask(id: String, message: String = "", onSubmitted: () -> Unit = {}) = action {
        runtime.runTask(id, message)
        withContext(Dispatchers.Main) { onSubmitted() }
    }
    fun cancelTask(id: String) = action { runtime.cancelTask(id) }
    fun setTaskArchived(id: String, archived: Boolean) = action {
        store.setTaskArchived(id, archived)
        if (archived) {
            withContext(Dispatchers.Main) { if (selectedTask == id) selectedTask = null }
        }
    }
    fun createTask(
        title: String,
        prompt: String,
        kind: String,
        domain: String,
        role: String = "implement",
        pipeline: Boolean = false,
        scopePaths: List<String> = emptyList(),
    ) = action {
        require(title.isNotBlank() && prompt.isNotBlank()) { "请填写标题和需求" }
        store.createTask(title.trim(), prompt.trim(), kind, domain, role = role, pipeline = pipeline, scopePaths = scopePaths)
    }
    fun createSchedule(
        title: String,
        schedule: String,
        prompt: String,
        domain: String,
        active: Boolean = true,
        autoExecute: Boolean = false,
    ) = action {
        require(title.isNotBlank() && schedule.isNotBlank()) { "请填写标题和执行周期" }
        store.createSchedule(
            title = title.trim(),
            schedule = schedule.trim(),
            prompt = prompt.trim().ifBlank { title.trim() },
            domain = domain,
            status = if (active) "active" else "draft",
            autoExecute = autoExecute,
        )
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun setScheduleActive(id: String, active: Boolean) = action {
        store.updateSchedule(id, status = if (active) "active" else "paused")
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun setScheduleAutoExecute(id: String, autoExecute: Boolean) = action {
        store.updateSchedule(id, autoExecute = autoExecute)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun deleteSchedule(id: String) = action {
        store.deleteSchedule(id)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun addTodo(title: String, due: String, dueAt: String = TodoTimeResolver.resolve(due.trim())) = action {
        require(title.isNotBlank()) { "请填写待办内容" }
        store.addTodo(title.trim(), due.trim(), dueAt = dueAt.trim())
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun updateTodoDue(id: String, due: String, dueAt: String) = action {
        store.updateTodoDue(id, due.trim(), dueAt.trim())
        ReminderSettings(getApplication()).clearTodoSnooze(id)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }

    fun showUndoToast(message: String, actionLabel: String = "撤销", onUndo: () -> Unit) {
        val toastId = java.util.UUID.randomUUID().toString()
        undoDismissJob?.cancel()
        undoToast = UndoToastState(toastId, message, actionLabel, onUndo)
        undoDismissJob = viewModelScope.launch {
            delay(5_500L)
            if (undoToast?.id == toastId) undoToast = null
        }
    }

    fun dismissUndoToast() {
        undoDismissJob?.cancel()
        undoToast = null
    }

    fun updateTodoTitle(id: String, title: String) = action {
        val clean = title.trim()
        require(clean.isNotEmpty()) { "请填写待办标题" }
        store.updateTodoTitle(id, clean)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }

    fun deleteTodoWithUndo(id: String) {
        if (busy || diagnosing) return
        busy = true
        viewModelScope.launch {
            try {
                val backup = withContext(Dispatchers.IO) {
                    val b = store.deleteTodo(id)
                    ReminderSettings(getApplication()).clearTodoSnooze(id)
                    InAppReminderBus.dismissForItem(ReminderKind.TODO, id)
                    SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, id)
                    LocalReminderScheduler.syncAll(getApplication(), store)
                    b
                }
                refresh()
                showUndoToast("已删除「${backup.title.take(18)}」") {
                    restoreDeletedTodo(backup)
                }
            } catch (e: Exception) {
                error = e.message ?: "删除待办失败"
            } finally {
                busy = false
            }
        }
    }

    fun restoreDeletedTodo(backup: LocalStore.DeletedTodoBackup) {
        dismissUndoToast()
        action {
            store.restoreTodo(backup)
            LocalReminderScheduler.syncAll(getApplication(), store)
        }
    }

    fun undoChatOperation(replyOperationId: String, kind: ChatNoticeKind) {
        val opId = replyOperationId.removeSuffix(":reply").trim()
        if (opId.isBlank() || busy || diagnosing) return
        busy = true
        viewModelScope.launch {
            try {
                when (kind) {
                    ChatNoticeKind.TODO -> {
                        val backups = withContext(Dispatchers.IO) {
                            val list = store.undoTodosByOperation(opId)
                            list.forEach { ReminderSettings(getApplication()).clearTodoSnooze(it.id) }
                            LocalReminderScheduler.syncAll(getApplication(), store)
                            list
                        }
                        refresh()
                        if (backups.isNotEmpty()) {
                            val msg = if (backups.size == 1) "已撤销待办「${backups.single().title.take(16)}」" else "已撤销 ${backups.size} 项待办"
                            showUndoToast(msg, "恢复") {
                                dismissUndoToast()
                                action {
                                    backups.forEach { store.restoreTodo(it) }
                                    LocalReminderScheduler.syncAll(getApplication(), store)
                                }
                            }
                        } else {
                            error = "对应待办已不存在或此前已处理"
                        }
                    }
                    ChatNoticeKind.MEMORY -> {
                        val undoneCount = withContext(Dispatchers.IO) {
                            val matched = store.snapshot().rows("proposals").filter {
                                it.str("operation_id").startsWith("$opId:memory:") && it.str("status") == "applied"
                            }
                            matched.forEach { store.undoMemory(it.str("id")) }
                            matched.size
                        }
                        refresh()
                        if (undoneCount > 0) {
                            showUndoToast("已撤销本轮保存的 $undoneCount 条资料记录", "知道了") { dismissUndoToast() }
                        } else {
                            error = "该条资料此前已撤销或已更新"
                        }
                    }
                    else -> {}
                }
            } catch (e: Exception) {
                error = e.message ?: "撤销失败"
            } finally {
                busy = false
            }
        }
    }
    private fun applyTodoOverlay(snapshot: JsonObject): JsonObject {
        if (pendingTodoToggles.isEmpty()) return snapshot
        val todos = snapshot["todos"] as? JsonArray ?: return snapshot
        val patched = JsonArray(todos.map { element ->
            val obj = element as? JsonObject ?: return@map element
            val override = pendingTodoToggles[obj.str("id")] ?: return@map element
            JsonObject(obj + mapOf(
                "status" to JsonPrimitive(if (override.first) "done" else "pending"),
                "completed_at" to JsonPrimitive(override.second),
            ))
        })
        return JsonObject(snapshot + ("todos" to patched))
    }

    fun todoDone(id: String, done: Boolean) {
        if (diagnosing) return
        val completedAt = if (done) Instant.now().toString() else ""
        pendingTodoToggles[id] = done to completedAt
        data = applyTodoOverlay(data)
        if (done) {
            InAppReminderBus.dismissForItem(ReminderKind.TODO, id)
            SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, id)
        }
        queuedTodoOps.removeAll { it.first == id }
        queuedTodoOps.addLast(id to done)
        if (todoDrainJob?.isActive != true) {
            todoDrainJob = viewModelScope.launch { drainTodoQueue() }
        }
    }

    private suspend fun drainTodoQueue() {
        val appCtx = getApplication<Application>()
        while (queuedTodoOps.isNotEmpty()) {
            var hadError = false
            while (queuedTodoOps.isNotEmpty()) {
                val (targetId, targetDone) = queuedTodoOps.removeFirst()
                try {
                    withContext(Dispatchers.IO) {
                        store.setTodoDone(targetId, targetDone)
                        if (targetDone) {
                            ReminderSettings(appCtx).clearTodoSnooze(targetId)
                        }
                    }
                    val stillQueued = queuedTodoOps.any { it.first == targetId }
                    if (!stillQueued && pendingTodoToggles[targetId]?.first == targetDone) {
                        pendingTodoToggles.remove(targetId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    hadError = true
                    if (queuedTodoOps.none { it.first == targetId }) {
                        pendingTodoToggles.remove(targetId)
                    }
                    error = when {
                        e is LocalStore.StoreException && e.code == "REVISION_CONFLICT" -> "原文已更新或归档，本次操作未覆盖新版本。请重新打开当前原文再编辑；旧建议可忽略。"
                        e is LocalStore.StoreException && e.code == "NOT_FOUND" -> "当前原文已归档或移出，历史保存记录仍保留。"
                        else -> e.message ?: "操作失败，输入已保留"
                    }
                }
            }
            if (hadError) {
                refresh()
                continue
            }
            try {
                val synced = withContext(Dispatchers.IO) {
                    val snapshot = store.snapshot()
                    val summary = LocalReminderScheduler.syncAll(appCtx, store, preloadedSnapshot = snapshot)
                    val logs = ReminderSettings(appCtx).recentLogs(12)
                    Triple(snapshot, summary, logs)
                }
                data = applyTodoOverlay(synced.first)
                reminderSummary = synced.second
                reminderLogs = synced.third
                if (path == "todo/index.md" && !dirty && !busy) {
                    val fresh = withContext(Dispatchers.IO) { store.readFile("todo/index.md") }
                    if (path == "todo/index.md" && !dirty && !busy) {
                        content = fresh.str("content"); original = content; revision = fresh.str("revision")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "读取本地数据失败"
            }
        }
    }
    fun snoozeTodo(id: String, minutes: Int = 15) = action {
        val until = System.currentTimeMillis() + minutes * 60_000L
        ReminderSettings(getApplication()).setTodoSnoozeMillis(id, until)
        ReminderSettings(getApplication()).appendLog("待办", id, "已延后 $minutes 分钟")
        InAppReminderBus.dismissForItem(ReminderKind.TODO, id)
        SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, id)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun saveReminderConfig(config: ReminderConfig) = action {
        ReminderSettings(getApplication()).save(config)
        LocalReminderScheduler.syncAll(getApplication(), store)
        withContext(Dispatchers.Main) { reminderMessage = "提醒与安静时段设置已保存" }
    }
    fun setBriefingEnabled(enabled: Boolean) = action {
        ReminderSettings(getApplication()).setBriefingEnabled(enabled)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun setBriefingAutoExecute(autoExecute: Boolean) = action {
        ReminderSettings(getApplication()).setBriefingAutoExecute(autoExecute)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun syncReminders() = action {
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun sendTestNotification() = action {
        val result = LocalReminderScheduler.sendTestNotification(getApplication())
        withContext(Dispatchers.Main) {
            result.onSuccess { reminderMessage = it }
                .onFailure { error = it.message ?: "测试通知发送失败" }
        }
    }
    fun scheduleDelayedTestNotification() = action {
        val result = LocalReminderScheduler.scheduleDelayedTestNotification(getApplication(), 5)
        withContext(Dispatchers.Main) {
            result.onSuccess { reminderMessage = it }
                .onFailure { error = it.message ?: "安排后台测试失败" }
        }
    }
    fun proposal(id: String, accept: Boolean) = action { store.resolveProposal(id, accept) }
    fun undoMemory(id: String) = action { store.undoMemory(id); store.appendChat("state", "已撤销最近一次记忆改动；目标文档已恢复到改动前版本。") }
    fun correctMemory(id: String, newFact: String) = action {
        require(newFact.isNotBlank()) { "请填写修改后的内容" }
        store.correctMemory(id, newFact.trim())
        store.appendChat("state", "记忆已修改；旧记录已移入「已更新 / 历史记录」，不再作为当前事实。")
    }
    fun correctMemoryLine(path: String, oldText: String, newFact: String) = action {
        require(newFact.isNotBlank()) { "请填写修改后的内容" }
        store.correctMemoryLine(path, oldText, newFact.trim())
        store.appendChat("state", "记忆已修改；旧记录已移入「已更新 / 历史记录」，不再作为当前事实。")
    }
    fun expireMemory(id: String) = action {
        store.expireMemory(id)
        store.appendChat("state", "记忆已停用；旧记录已移入「已更新 / 历史记录」，不再作为当前事实。")
    }
    fun expireMemoryLine(path: String, oldText: String) = action {
        store.expireMemoryLine(path, oldText)
        store.appendChat("state", "记忆已停用；旧记录已移入「已更新 / 历史记录」，不再作为当前事实。")
    }
    fun expireMemoryLinesBatch(items: List<Pair<String, String>>) = action {
        var count = 0
        for ((p, oldText) in items.distinct()) {
            if (runCatching { store.expireMemoryLine(p, oldText) }.isSuccess) {
                count++
            }
        }
        if (count > 0) {
            store.appendChat("state", "已将 $count 条超期/重复记忆移入「已更新 / 历史记录」，不再作为当前事实。")
        }
    }
    fun setReminder(id: String, text: String) = action {
        require(text.isNotBlank()) { "请填写提醒时间" }
        store.updateTodoReminder(id, text.trim())
        ReminderSettings(getApplication()).clearTodoSnooze(id)
        LocalReminderScheduler.syncAll(getApplication(), store)
    }
    fun openFile(name: String) = action {
        val file = store.readFile(name)
        withContext(Dispatchers.Main) { path = name; content = file.str("content"); original = content; revision = file.str("revision"); lastSaved = ""; editingFile = false }
    }
    fun rebuildTodoIndex() = action {
        val saved = store.rebuildTodoIndex()
        withContext(Dispatchers.Main) { if(path == "todo/index.md") { content = saved.str("content"); original = content; revision = saved.str("revision"); lastSaved = "索引已按当前待办重建，手写区域保留" } }
    }
    fun newFile(name: String) {
        require(name.endsWith(".md") && name.isNotBlank()) { "请填写 .md 相对路径" }
        path = name; content = ""; original = ""; revision = null; lastSaved = "新文档，尚未保存"; editingFile = true
    }
    fun closeFile() { path = null; content = ""; original = ""; revision = null; editingFile = false }
    fun saveFile() {
        val p = path ?: return; val text = content; val rev = revision
        action {
            val saved = store.saveFile(p, text, rev)
            withContext(Dispatchers.Main) { if(path == p) { content = saved.str("content"); original = content; revision = saved.str("revision"); lastSaved = "已保存在手机" } }
        }
    }
    fun cleanDuplicateMemory(candidate: String, expectedPath: String, expectedRevision: String) = action {
        require(path == expectedPath && revision == expectedRevision && !dirty) { "原文或编辑状态已变更，请重新预览" }
        val current = store.readFile(expectedPath)
        require(current.str("revision") == expectedRevision && deduplicateMemoryPreview(current.str("content")) == candidate) { "原文已更新，请重新预览" }
        val id = store.addProposal(expectedPath, candidate, expectedRevision, "user: 在资料中确认整理重复行", "clean-${java.util.UUID.randomUUID()}")
        store.resolveProposal(id, true)
        val saved = store.readFile(expectedPath)
        withContext(Dispatchers.Main) {
            if(path == expectedPath) { content = saved.str("content"); original = content; revision = saved.str("revision"); lastSaved = "重复行已整理；可在今日的记忆保存记录撤销" }
        }
    }

    fun deleteFile() {
        val p = path ?: return; val rev = revision ?: return
        action { store.deleteFile(p, rev); withContext(Dispatchers.Main) { closeFile() } }
    }
    fun saveModel(endpoint: String, name: String, key: String, clear: Boolean, visionModel: String, onSuccess: () -> Unit) = action {
        require(!runtime.isChatBusy() && data.rows("tasks").none { it.str("status") == "running" }) { "请等待运行结束后更换模型" }
        settings.save(endpoint, name, key, clear, visionModel)
        withContext(Dispatchers.Main) { onSuccess() }
    }
}
