package ai.pa.android.cowork

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import java.util.UUID

internal class CoworkModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("cowork_connection", 0)
    var server by mutableStateOf(preferences.getString("server", DEFAULT_SERVER) ?: DEFAULT_SERVER)
        private set
    private var token = preferences.getString("token", "").orEmpty()
    var hasToken by mutableStateOf(token.isNotEmpty()); private set
    private var api = CoworkApi(runCatching { normalizedServer(server) }.getOrDefault(DEFAULT_SERVER), token)
    var tab by mutableIntStateOf(0)
    var chat by mutableStateOf(EMPTY_JSON); private set
    var state by mutableStateOf(EMPTY_JSON); private set
    var stateLoaded by mutableStateOf(false); private set
    var libraryLoaded by mutableStateOf(false); private set
    var detail by mutableStateOf(EMPTY_JSON); private set
    var library by mutableStateOf<List<JsonObject>>(emptyList()); private set
    var taskId by mutableStateOf<String?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    var loading by mutableStateOf(false); private set
    var chatInput by mutableStateOf("")
    var continuation by mutableStateOf("")
    var draftTitle by mutableStateOf("")
    var draftPrompt by mutableStateOf("")
    var draftKind by mutableStateOf("general")
    var draftDomain by mutableStateOf("life")
    var creating by mutableStateOf(false)
    var libraryPath by mutableStateOf<String?>(null); private set
    var libraryContent by mutableStateOf("")
    var libraryOriginal by mutableStateOf(""); private set
    var libraryRevision by mutableStateOf<JsonElement?>(null); private set
    var fileLoading by mutableStateOf(false); private set
    var output by mutableStateOf<JsonObject?>(null); private set
    val libraryDirty get() = libraryContent != libraryOriginal
    private val refreshMutex = Mutex()
    private val requestIds = mutableMapOf<String, String>()
    private fun idFor(key: String) = requestIds.getOrPut(key) { UUID.randomUUID().toString() }
    fun dismissError() { error = null }
    fun dismissOutput() { output = null }
    fun closeLibrary() { libraryPath = null; libraryContent = ""; libraryOriginal = ""; libraryRevision = null }
    fun openTask(id: String) { taskId = id; detail = EMPTY_JSON; continuation = ""; refreshNow() }
    fun closeTask() { taskId = null; detail = EMPTY_JSON; continuation = "" }
    private fun validId(id: String): String {
        require(id.isNotBlank() && id != "." && id != ".." && !id.contains('/') && !id.contains('\\')) { "任务编号格式错误" }
        return id
    }
    fun saveConnection(address: String, newToken: String, clearToken: Boolean): String? {
        if (busy || fileLoading) return "请等待当前操作结束后再保存连接"
        if (libraryDirty) return "资料有未保存输入，请先保存或返回资料列表处理编辑"
        return try {
            val validated = normalizedServer(address)
            require(!newToken.contains('\n') && !newToken.contains('\r')) { "令牌含无效换行" }
            require(validated == server || !hasToken || clearToken || newToken.isNotBlank()) {
                "更换服务器时请填写新令牌，或勾选清除旧令牌"
            }
            server = validated
            token = if (clearToken) "" else newToken.ifBlank { token }
            hasToken = token.isNotEmpty()
            preferences.edit().putString("server", server).putString("token", token).apply()
            api = CoworkApi(server, token)
            chat = EMPTY_JSON; state = EMPTY_JSON; stateLoaded = false; detail = EMPTY_JSON
            library = emptyList(); libraryLoaded = false
            taskId = null; closeLibrary(); output = null; error = null; requestIds.clear()
            refreshNow(); null
        } catch (e: Exception) { api.clean(e.message ?: "地址格式错误") }
    }
    fun refreshNow() { viewModelScope.launch { refresh() } }
    suspend fun refresh() {
        if (!refreshMutex.tryLock()) return
        loading = true
        val current = api
        val selected = taskId
        val page = tab
        try {
            when (page) {
                0 -> { val data = current.get("api", "chat"); if (current === api) chat = data }
                1, 2 -> {
                    val data = current.get("api", "state")
                    if (current === api) { state = data; stateLoaded = true }
                    if (page == 2 && selected != null) {
                        val dataDetail = current.get("api", "tasks", validId(selected))
                        if (current === api && taskId == selected) detail = dataDetail
                    }
                }
                3 -> {
                    val data = current.get("api", "library")
                    if (current === api) { library = data.objects("files"); libraryLoaded = true }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (current === api) error = current.clean(e.message ?: "连接失败") }
        finally { loading = false; refreshMutex.unlock() }
    }
    private fun act(block: suspend (CoworkApi) -> Unit) {
        if (busy) return
        busy = true; error = null
        val current = api
        viewModelScope.launch {
            try { block(current) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = current.clean(e.message ?: "操作失败") }
            finally { busy = false }
            refresh()
        }
    }
    fun sendChat() {
        val message = chatInput.trim(); if (message.isBlank()) return
        val key = "chat:$message"
        act { client ->
            client.post("api", "chat", body = payload("message" to message, "request_id" to idFor(key)))
            requestIds.remove(key)
            if (chatInput.trim() == message) chatInput = ""
        }
    }
    fun createTask() {
        val title = draftTitle.trim(); val prompt = draftPrompt.trim()
        if (title.isBlank() || prompt.isBlank()) { error = "请填写标题与任务说明"; return }
        val kind = draftKind; val domain = draftDomain
        val key = "create:" + payload("title" to title, "prompt" to prompt, "kind" to kind, "domain" to domain)
        act { client ->
            val result = client.post("api", "tasks", body = payload("title" to title, "prompt" to prompt,
                "kind" to kind, "domain" to domain, "request_id" to idFor(key)))
            val task = (result["task"] as? JsonObject) ?: result
            requestIds.remove(key)
            creating = false; draftTitle = ""; draftPrompt = ""
            taskId = task.text("id").takeIf { it.isNotBlank() }; detail = EMPTY_JSON
        }
    }
    fun runTask() {
        val id = taskId ?: return
        val message = continuation.trim()
        val key = "run:$id:$message"
        act { client ->
            client.post("api", "tasks", validId(id), "run", body = buildJsonObject {
                put("request_id", idFor(key)); if (message.isNotEmpty()) put("message", message)
            })
            requestIds.remove(key)
            if (continuation.trim() == message) continuation = ""
        }
    }
    fun cancel(chatTarget: Boolean) = act { client ->
        if (chatTarget) client.post("api", "chat", "cancel")
        else taskId?.let { client.post("api", "tasks", validId(it), "cancel") }
    }
    fun reconcile(chatTarget: Boolean, confirmedStopped: Boolean = false) = act { client ->
        val body = buildJsonObject { put("confirmed_stopped", confirmedStopped) }
        if (chatTarget) client.post("api", "chat", "reconcile", body = body)
        else taskId?.let { client.post("api", "tasks", validId(it), "reconcile", body = body) }
    }
    fun openLibrary(path: String) {
        if (fileLoading || libraryDirty) return
        fileLoading = true; error = null
        val current = api
        viewModelScope.launch {
            try {
                val data = current.get("api", "library", "file", query = "path" to path)
                if (current === api) {
                    libraryPath = path; libraryContent = data.text("content"); libraryOriginal = libraryContent
                    libraryRevision = data["revision"]
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = current.clean(e.message ?: "读取资料失败") }
            finally { fileLoading = false }
        }
    }
    fun saveLibrary() {
        val path = libraryPath ?: return
        val content = libraryContent
        val revision = libraryRevision ?: run { error = "服务端缺少 revision，暂未保存；输入已保留"; return }
        act { client ->
            val saved = client.post("api", "library", "file", body = buildJsonObject {
                put("path", path); put("content", content); put("revision", revision)
            })
            if (libraryPath == path) {
                libraryOriginal = content
                // If a server omits revision, require reopening before another write, rather than overwriting blindly.
                libraryRevision = saved["revision"]
            }
        }
    }
    fun readOutput(path: String) {
        val id = taskId ?: return
        act { client -> output = client.get("api", "tasks", validId(id), "file", query = "path" to path) }
    }
}
