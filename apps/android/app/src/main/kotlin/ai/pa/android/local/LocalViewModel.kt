package ai.pa.android.local

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal fun JsonObject.str(key: String, fallback: String = ""): String = (get(key) as? JsonPrimitive)?.contentOrNull ?: fallback
internal fun JsonObject.rows(key: String): List<JsonObject> = (get(key) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
internal val emptyObject = JsonObject(emptyMap())

internal class LocalViewModel @JvmOverloads constructor(app: Application, val runtime: LocalRuntime = LocalRuntime.get(app)) : AndroidViewModel(app) {
    val store get() = runtime.store
    val settings get() = runtime.settings
    val computer = ComputerBridge(app)
    var computerAddress by mutableStateOf(computer.address); private set
    fun saveComputer(address: String, token: String, clear: Boolean) = action {
        computer.save(address, token, clear)
        withContext(Dispatchers.Main) { computerAddress = computer.address }
    }
    fun dispatchComputer(id: String) = action {
        val task = store.snapshot().rows("tasks").first { it.str("id") == id }
        val remote = computer.dispatch(task)
        store.updateTask(id, "waiting_computer", result = "已发送到电脑：$remote。可点击读取电脑结果。")
        store.appendTaskEvent(id, "state", "电脑任务已提交：$remote")
    }
    fun fetchComputer(id: String) = action {
        val remote = computer.read(id)["task"] as? JsonObject ?: error("电脑任务响应格式错误")
        val status = remote.str("status")
        when(status) {
            "completed" -> store.updateTask(id, "completed", result = remote.str("final"), error = "")
            "failed", "cancelled" -> store.updateTask(id, status, result = remote.str("final"), error = remote.str("error"))
            else -> store.updateTask(id, "waiting_computer", result = "电脑端状态：$status。结果就绪后再读取。")
        }
    }
    fun cancelComputer(id: String) = action {
        computer.cancel(id); store.appendTaskEvent(id, "state", "停止请求已发送到电脑；请读取电脑状态核对。")
    }
    var data by mutableStateOf(emptyObject); private set
    var files by mutableStateOf<List<JsonObject>>(emptyList()); private set
    var libraryDocuments by mutableStateOf<List<LibraryDocument>>(emptyList()); private set
    var editingFile by mutableStateOf(false)
    private var refreshing = false
    var error by mutableStateOf<String?>(null)
    var tab by mutableIntStateOf(0)
    var openMemoryHub by mutableStateOf(false)
    var input by mutableStateOf("")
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
    var configured by mutableStateOf(false); private set
    var diagnosing by mutableStateOf(false); private set
    var modelDiagnostic by mutableStateOf(""); private set
    var reminderSummary by mutableStateOf(ReminderSyncSummary()); private set
    var reminderLogs by mutableStateOf<List<ReminderLogEntry>>(emptyList()); private set
    var reminderMessage by mutableStateOf<String?>(null)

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
                data = state.first; files = state.second; libraryDocuments = state.third
                if(path == "todo/index.md" && !dirty && !busy) {
                    val fresh = withContext(Dispatchers.IO) { store.readFile("todo/index.md") }
                    if(path == "todo/index.md" && !dirty && !busy) { content = fresh.str("content"); original = content; revision = fresh.str("revision") }
                }
                val cfg = withContext(Dispatchers.IO) { settings.view() }
                configured = cfg.configured; modelEndpoint = cfg.endpoint; modelName = cfg.model
                val appCtx = getApplication<Application>()
                val synced = withContext(Dispatchers.IO) {
                    val summary = LocalReminderScheduler.syncAll(appCtx, store)
                    val logs = ReminderSettings(appCtx).recentLogs(12)
                    summary to logs
                }
                reminderSummary = synced.first
                reminderLogs = synced.second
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
        val message = input.trim(); if (message.isEmpty()) return
        action { runtime.send(message); withContext(Dispatchers.Main) { if(input.trim() == message) input = "" } }
    }
    fun retry() = action { runtime.retryChat() }
    fun cancelChat() = action { runtime.cancelChat() }
    fun runTask(id: String, message: String = "", onSubmitted: () -> Unit = {}) = action {
        runtime.runTask(id, message)
        withContext(Dispatchers.Main) { onSubmitted() }
    }
    fun cancelTask(id: String) = action { runtime.cancelTask(id) }
    fun createTask(title: String, prompt: String, kind: String, domain: String) = action {
        require(title.isNotBlank() && prompt.isNotBlank()) { "请填写标题和需求" }
        store.createTask(title.trim(), prompt.trim(), kind, domain)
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
    fun todoDone(id: String, done: Boolean) = action {
        store.setTodoDone(id, done)
        if (done) {
            ReminderSettings(getApplication()).clearTodoSnooze(id)
            InAppReminderBus.dismissForItem(ReminderKind.TODO, id)
            SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, id)
        }
        LocalReminderScheduler.syncAll(getApplication(), store)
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
    fun saveModel(endpoint: String, name: String, key: String, clear: Boolean, onSuccess: () -> Unit) = action {
        require(!runtime.isChatBusy() && data.rows("tasks").none { it.str("status") == "running" }) { "请等待运行结束后更换模型" }
        settings.save(endpoint, name, key, clear)
        withContext(Dispatchers.Main) { onSuccess() }
    }
}
