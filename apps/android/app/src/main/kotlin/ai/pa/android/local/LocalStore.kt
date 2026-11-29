package ai.pa.android.local

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Phone-only, synchronous store. Call every API on Dispatchers.IO.
 * Personal Markdown is the source of truth; runtime state never contains credentials.
 * A process-wide lock covers all instances for the same filesDir. Scheduling (including
 * the two-worker limit) belongs to the runtime, not to this persistence layer.
 */
class LocalStore private constructor(private val root: File, private val isolatedRestore: Boolean = false,
    observeRestoreRecovery: (BlankRestoreTransaction.RecoveryPoint) -> Unit = {}) {
    constructor(context: Context) : this(context.filesDir.canonicalFile, restoreAcceptanceEnabled(context))

    private val lock = locks.getOrPut(root.canonicalPath) { Any() }
    private val personal = File(root, "personal")
    private val stateDir = File(root, "assistant-state")
    private val archive = File(root, "assistant-archive")
    private val stateFile = File(stateDir, "state.json")
    private val recoveryFile = File(stateDir, "state.recovery.json")

    internal var startupRestoreOutcome = BlankRestoreTransaction.Outcome.NONE
        private set

    init {
        synchronized(lock) {
            ensureDirectory(root)
            startupRestoreOutcome = BlankRestoreTransaction(root).recover(observeRestoreRecovery)
            ensureDirectory(personal)
            ensureDirectory(stateDir)
            ensureDirectory(archive)
            // Explanations only: no sample biography, appointments or personal facts.
            for (domain in personalDomains) {
                ensureDirectory(File(personal, domain))
                val index = "$domain/index.md"
                if (domain != "todo" && !committedExists(resolvePath(index))) {
                    writeMarkdown(index, starterIndex(domain), null)
                }
            }
            ensureDirectory(File(personal, "todo/active"))
            if (!committedExists(stateFile)) {
                if (committedExists(recoveryFile)) {
                    throw StoreException("STATE_MISSING", "State is missing; state.recovery.json is preserved for recovery")
                }
                atomicWrite(stateFile, emptyState().toString().toByteArray(Charsets.UTF_8))
            }
            recoverFileTransaction(readState())
            rebuildTodoIndexLocked()
        }
    }

    fun snapshot(): JsonObject = synchronized(lock) {
        val state = recoverFileTransaction(readState())
        val todos = readTodos()
        rebuildTodoIndexLocked(todos)
        val proposalSnapshots = state.array("proposals").map { memorySnapshot(it.jsonObject) }
        JsonObject(state.filterKeys { it != "fileTransaction" } + mapOf(
            "todos" to JsonArray(todos),
            "proposals" to JsonArray(proposalSnapshots),
            "active_memories" to JsonArray(buildActiveMemoriesLocked(proposalSnapshots)),
            "schedules" to (state["schedules"] as? JsonArray ?: JsonArray(emptyList())),
        ))
    }

    fun appendChat(type: String, content: String, operationId: String = "", attachments: JsonArray = JsonArray(emptyList())): Unit = synchronized(lock) {
        requireEventType(type)
        changeState { state -> state.with("events", appendEvent(state.array("events"), type, content, operationId, attachments)) }
    }

    private fun turnHasPersistedSideEffectsLocked(
        state: JsonObject,
        userEventId: String,
        extraDraftOpIds: Set<String> = emptySet(),
    ): Boolean {
        if (userEventId.isBlank()) return false
        if (userEventId in extraDraftOpIds) return true
        val prefix = "$userEventId:"
        return state.array("proposals").any { it.jsonObject.text("operation_id").startsWith(prefix) } ||
            readTodos().any { it.text("operation_id").startsWith(prefix) } ||
            state.array("tasks").any { it.jsonObject.text("operation_id").startsWith(prefix) } ||
            (state["schedules"] as? JsonArray)?.any { it.jsonObject.text("operation_id").startsWith(prefix) } == true
    }

    /** If [userEventId] is the latest user turn and has no persisted side effects, resets its trailing output for in-place regeneration. */
    fun resetLatestTurnForRegenerate(
        userEventId: String,
        extraDraftOpIds: Set<String> = emptySet(),
    ): JsonObject? = synchronized(lock) {
        if (userEventId.isBlank()) return@synchronized null
        var preservedUser: JsonObject? = null
        changeState { state ->
            val events = state.array("events")
            val userIdx = events.indexOfLast { it.jsonObject.text("type") == "user" }
            if (userIdx < 0 || events[userIdx].jsonObject.text("id") != userEventId) return@changeState state
            if (turnHasPersistedSideEffectsLocked(state, userEventId, extraDraftOpIds)) return@changeState state
            val userObj = events[userIdx].jsonObject
            preservedUser = userObj
            val remainingEvents = JsonArray(events.take(userIdx + 1))
            val remainingPlans = JsonArray(state.array("chatPlans").filterNot { it.jsonObject.text("operation_id") == userEventId })
            state.with("events", remainingEvents)
                .with("chatPlans", remainingPlans)
                .with("chatStatus", JsonPrimitive("idle"))
                .with("error", JsonPrimitive(""))
        }
        preservedUser
    }

    /** If [userEventId] is the latest user turn and has no persisted side effects, removes that turn cleanly before resending an edited message. */
    fun removeLatestTurnIfClean(
        userEventId: String,
        extraDraftOpIds: Set<String> = emptySet(),
    ): Boolean = synchronized(lock) {
        if (userEventId.isBlank()) return@synchronized false
        var removed = false
        changeState { state ->
            val events = state.array("events")
            val userIdx = events.indexOfLast { it.jsonObject.text("type") == "user" }
            if (userIdx < 0 || events[userIdx].jsonObject.text("id") != userEventId) return@changeState state
            if (turnHasPersistedSideEffectsLocked(state, userEventId, extraDraftOpIds)) return@changeState state
            removed = true
            val remainingEvents = JsonArray(events.take(userIdx))
            val remainingPlans = JsonArray(state.array("chatPlans").filterNot { it.jsonObject.text("operation_id") == userEventId })
            state.with("events", remainingEvents)
                .with("chatPlans", remainingPlans)
                .with("chatStatus", JsonPrimitive("idle"))
                .with("error", JsonPrimitive(""))
        }
        removed
    }

    /** Deletes a display item's raw event slice from chat history without altering already saved documents/todos. */
    fun deleteChatEventsInRange(
        rawIndices: IntRange,
        extraDraftOpIds: Set<String> = emptySet(),
    ): Unit = synchronized(lock) {
        changeState { state ->
            val events = state.array("events")
            val removedUserIds = mutableSetOf<String>()
            val kept = events.mapIndexedNotNull { idx, elem ->
                if (idx in rawIndices) {
                    val obj = elem.jsonObject
                    if (obj.text("type") == "user") removedUserIds += obj.text("id")
                    null
                } else elem
            }
            val cleanRemoved = removedUserIds.filter { uid ->
                !turnHasPersistedSideEffectsLocked(state, uid, extraDraftOpIds) &&
                    kept.none { it.jsonObject.text("operation_id").startsWith("$uid:") }
            }.toSet()
            val nextPlans = if (cleanRemoved.isEmpty()) {
                state.array("chatPlans")
            } else {
                JsonArray(state.array("chatPlans").filterNot { it.jsonObject.text("operation_id") in cleanRemoved })
            }
            state.with("events", JsonArray(kept)).with("chatPlans", nextPlans)
        }
    }

    /** Payload is an opaque immutable runtime plan; it may contain personal data, never credentials. */
    fun saveChatPlan(operationId: String, payload: JsonObject): JsonObject = synchronized(lock) {
        require(operationId.isNotEmpty()) { "Chat plan operation id is required" }
        val state = settleTransaction()
        state.array("chatPlans").map { it.jsonObject }.singleOrNull { it.text("operation_id") == operationId }?.let {
            if (it["payload"] != payload) throw StoreException("OPERATION_CONFLICT", "Chat plan operation id already has different payload")
            return@synchronized it
        }
        val plan = buildJsonObject {
            put("operation_id", operationId); put("payload", payload); put("status", "pending"); put("created_at", now())
        }
        writeState(state.with("chatPlans", JsonArray(state.array("chatPlans") + plan)))
        plan
    }

    fun getChatPlan(operationId: String): JsonObject? = synchronized(lock) {
        settleTransaction().array("chatPlans").map { it.jsonObject }.singleOrNull { it.text("operation_id") == operationId }
    }

    /** Plan completion and chat completion share one atomic state commit. No plan is replayed here. */
    fun completeChatPlan(operationId: String): Unit = synchronized(lock) {
        changeState { state ->
            val plans = state.array("chatPlans")
            if (plans.none { it.jsonObject.text("operation_id") == operationId }) {
                throw StoreException("NOT_FOUND", "Chat plan not found: $operationId")
            }
            state.with("chatPlans", JsonArray(plans.map {
                if (it.jsonObject.text("operation_id") == operationId) it.jsonObject.with("status", JsonPrimitive("completed")) else it
            })).with("chatStatus", JsonPrimitive("idle")).with("error", JsonPrimitive(""))
        }
    }

    fun setChatStatus(status: String, error: String = ""): Unit = synchronized(lock) {
        require(status in chatStatuses) { "Invalid chat status: $status" }
        changeState { it.with("chatStatus", JsonPrimitive(status)).with("error", JsonPrimitive(error)) }
    }

    fun createTask(
        title: String, prompt: String, kind: String, domain: String,
        status: String = "draft", source: String = "user", operationId: String = "",
        role: String = "implement", pipeline: Boolean = false, scopePaths: List<String> = emptyList(),
    ): String = synchronized(lock) {
        require(title.isNotBlank() && prompt.isNotBlank()) { "Task title and prompt are required" }
        require(kind in taskKinds && domain in contextDomains && status in taskStatuses) { "Invalid task attributes" }
        val cleanRole = role.takeIf { it in setOf("explore", "plan", "verification", "implement") } ?: "implement"
        val cleanScopes = scopePaths.map { it.trim() }.filter { it.isNotEmpty() }.take(20)
        val state = settleTransaction()
        if (source.isNotEmpty() && operationId.isNotEmpty()) {
            state.array("tasks").map { it.jsonObject }.singleOrNull {
                it.text("source") == source && it.text("operation_id") == operationId
            }?.let { existing ->
                checkOperationInput(existing, mapOf("input_title" to title, "input_prompt" to prompt, "input_kind" to kind, "input_domain" to domain))
                return@synchronized existing.text("id")
            }
        }
        val id = newId()
        val task = buildJsonObject {
            put("id", id); put("title", title); put("prompt", prompt); put("kind", kind)
            put("domain", domain); put("status", status); put("source", source); put("operation_id", operationId)
            put("input_title", title); put("input_prompt", prompt); put("input_kind", kind); put("input_domain", domain)
            put("role", cleanRole)
            put("pipeline", pipeline)
            put("scope_paths", JsonArray(cleanScopes.map(::JsonPrimitive)))
            put("events", JsonArray(emptyList())); put("result", ""); put("error", "")
            put("created_at", now())
        }
        writeState(state.with("tasks", JsonArray(state.array("tasks") + task)))
        id
    }

    fun updateTask(id: String, status: String, result: String? = null, error: String? = null): Unit = synchronized(lock) {
        require(status in taskStatuses) { "Invalid task status: $status" }
        changeState { state -> updateEntry(state, "tasks", id) { task ->
            var updated = task.with("status", JsonPrimitive(status))
            if (result != null) updated = updated.with("result", JsonPrimitive(result))
            if (error != null) updated = updated.with("error", JsonPrimitive(error))
            updated
        } }
    }

    fun setTaskArchived(id: String, archived: Boolean): Unit = synchronized(lock) {
        changeState { state -> updateEntry(state, "tasks", id) { task ->
            if (archived && task.text("status") in setOf("running", "queued")) {
                throw IllegalArgumentException("执行中的任务暂不能归档，请等待完成或先停止")
            }
            task.with("archived", JsonPrimitive(archived))
                .with("archived_at", JsonPrimitive(if (archived) now() else ""))
        } }
    }

    fun appendTaskEvent(id: String, type: String, content: String, operationId: String = ""): Unit = synchronized(lock) {
        requireEventType(type)
        changeState { state -> updateEntry(state, "tasks", id) { task ->
            task.with("events", appendEvent(task.array("events"), type, content, operationId))
        } }
    }

    /** Persists a scheduled task locally; chat-created schedules start as draft until enabled. */
    fun createSchedule(
        title: String, schedule: String, prompt: String, domain: String,
        source: String = "user", operationId: String = "",
        status: String = "draft", autoExecute: Boolean = false,
    ): String = synchronized(lock) {
        require(title.isNotBlank() && schedule.isNotBlank() && prompt.isNotBlank()) { "Schedule title, cadence, and prompt are required" }
        require(!title.contains('\n') && !title.contains('\r') && !schedule.contains('\n') && !schedule.contains('\r')) { "Schedule title and cadence must be single line" }
        require(domain in contextDomains) { "Invalid schedule domain: $domain" }
        require(status in setOf("draft", "active", "paused")) { "Invalid schedule status: $status" }
        val state = settleTransaction()
        val existingList = state["schedules"] as? JsonArray ?: JsonArray(emptyList())
        if (source.isNotEmpty() && operationId.isNotEmpty()) {
            existingList.map { it.jsonObject }.singleOrNull {
                it.text("source") == source && it.text("operation_id") == operationId
            }?.let { existing ->
                checkOperationInput(existing, mapOf("input_title" to title, "input_schedule" to schedule, "input_prompt" to prompt, "input_domain" to domain))
                return@synchronized existing.text("id")
            }
        }
        val id = newId()
        val entry = buildJsonObject {
            put("id", id); put("title", title); put("schedule", schedule); put("prompt", prompt)
            put("domain", domain); put("status", status); put("source", source); put("operation_id", operationId)
            put("auto_execute", if (autoExecute) "true" else "false")
            put("input_title", title); put("input_schedule", schedule); put("input_prompt", prompt); put("input_domain", domain)
            put("created_at", now())
        }
        writeState(state.with("schedules", JsonArray(existingList + entry)))
        id
    }

    fun updateSchedule(
        id: String,
        status: String? = null,
        autoExecute: Boolean? = null,
        schedule: String? = null,
        prompt: String? = null,
    ): Unit = synchronized(lock) {
        if (status != null) require(status in setOf("draft", "active", "paused")) { "Invalid schedule status: $status" }
        if (schedule != null) require(schedule.isNotBlank() && !schedule.contains('\n') && !schedule.contains('\r')) { "Schedule cadence must be single line" }
        if (prompt != null) require(prompt.isNotBlank()) { "Schedule prompt is required" }
        changeState { state ->
            val current = state["schedules"] as? JsonArray ?: throw StoreException("NOT_FOUND", "Schedule not found: $id")
            var found = false
            val updated = current.map { item ->
                val obj = item.jsonObject
                if (obj.text("id") != id) item else {
                    found = true
                    var next = obj
                    if (status != null) next = next.with("status", JsonPrimitive(status))
                    if (autoExecute != null) next = next.with("auto_execute", JsonPrimitive(if (autoExecute) "true" else "false"))
                    if (schedule != null) next = next.with("schedule", JsonPrimitive(schedule.trim()))
                    if (prompt != null) next = next.with("prompt", JsonPrimitive(prompt.trim()))
                    next
                }
            }
            if (!found) throw StoreException("NOT_FOUND", "Schedule not found: $id")
            state.with("schedules", JsonArray(updated))
        }
    }

    fun recordScheduleTrigger(
        id: String,
        triggeredAt: String,
        outcome: String,
        resultPreview: String = "",
    ): Unit = synchronized(lock) {
        changeState { state ->
            val current = state["schedules"] as? JsonArray ?: return@changeState state
            var found = false
            val updated = current.map { item ->
                val obj = item.jsonObject
                if (obj.text("id") != id) item else {
                    found = true
                    var next = obj
                        .with("last_triggered_at", JsonPrimitive(triggeredAt.take(64)))
                        .with("last_outcome", JsonPrimitive(outcome.take(200)))
                    if (resultPreview.isNotBlank()) {
                        next = next.with("last_result_preview", JsonPrimitive(resultPreview.take(400)))
                    }
                    next
                }
            }
            if (!found) state else state.with("schedules", JsonArray(updated))
        }
    }

    fun deleteSchedule(id: String): Unit = synchronized(lock) {
        changeState { state ->
            val current = state["schedules"] as? JsonArray ?: return@changeState state
            val filtered = current.filter { it.jsonObject.text("id") != id }
            if (filtered.size == current.size) throw StoreException("NOT_FOUND", "Schedule not found: $id")
            if (filtered.isEmpty()) JsonObject(state - "schedules")
            else state.with("schedules", JsonArray(filtered))
        }
    }

    fun listFiles(): List<JsonObject> = synchronized(lock) {
        settleTransaction()
        rebuildTodoIndexLocked()
        markdownPaths().map { path ->
            val bytes = readMarkdownBytes(path)
            buildJsonObject { put("path", path); put("size", bytes.size) }
        }
    }

    fun readFile(path: String): JsonObject = synchronized(lock) {
        settleTransaction()
        if (path == TODO_INDEX_PATH) rebuildTodoIndexLocked()
        readDocument(path)
    }

    /** Rebuildable view, not a source of facts. Returns the document plus a changed flag. */
    fun rebuildTodoIndex(): JsonObject = synchronized(lock) {
        settleTransaction()
        rebuildTodoIndexLocked()
    }

    /**
     * null revision means create-only. Existing documents always require an exact revision.
     * Active todo writes/archives commit independently of this derived index. The next init,
     * index read, snapshot, listing or export refreshes it; an index error never fails a todo write.
     */
    fun saveFile(path: String, content: String, revision: String?): JsonObject = synchronized(lock) {
        settleTransaction()
        if (path == TODO_INDEX_PATH) {
            // Check the user's revision before regenerating. Never persist edited generated facts.
            verifyCurrentRevision(path, revision)
            val merged = mergeTodoIndex(content, todoIndexBlock(readTodos()))
            val current = if (committedExists(resolvePath(path))) readDocument(path) else null
            if (current != null && current.text("content") == merged) current else writeMarkdown(path, merged, revision)
        } else writeMarkdown(path, content, revision)
    }

    /** Atomic rename into a unique archive tree on the same filesystem; never permanent delete. */
    fun deleteFile(path: String, revision: String): Unit = synchronized(lock) {
        settleTransaction()
        val document = readDocument(path)
        checkRevision(path, revision, document.text("revision"))
        val file = resolvePath(path)
        val destination = File(archive, "${System.currentTimeMillis()}-${newId()}/$path")
        ensureDirectory(destination.parentFile!!)
        checkNoLinks(destination)
        Files.move(file.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Unit
    }

    /** An operation id is scoped to its source; empty ids preserve the original create-each-time API. */
    fun addTodo(
        title: String, due: String = "", source: String = "user", operationId: String = "",
        reminderStatus: String = "", reminderText: String = "", dueAt: String = TodoTimeResolver.resolve(due)
    ): String = synchronized(lock) {
        require(title.isNotBlank()) { "Todo title is required" }
        require(source.isNotBlank()) { "Todo source is required" }
        require(!due.contains('\n') && !due.contains('\r')) { "Due must be one line" }
        require(!dueAt.contains('\n') && !dueAt.contains('\r')) { "Resolved due_at must be one line" }
        require(reminderStatus in setOf("", "pending_time", "not_scheduled")) { "Invalid reminder status" }
        settleTransaction()
        if (operationId.isNotEmpty()) {
            readTodos().singleOrNull { it.text("source") == source && it.text("operation_id") == operationId }?.let {
                // Legacy records lack immutable input: preserve them without guessing from edited fields.
                checkOperationInput(it, mapOf("input_title" to title, "input_due" to due,
                    "input_reminder_status" to reminderStatus, "input_reminder_text" to reminderText))
                return@synchronized it.text("id")
            }
        }
        val id = newId()
        val effectiveStatus = if (reminderText.isNotBlank()) "not_scheduled" else reminderStatus
        val createdAt = now()
        val content = "---\nid: ${JsonPrimitive(id)}\ntitle: ${JsonPrimitive(title)}\nstatus: pending\ndue: ${JsonPrimitive(due)}\ndue_at: ${JsonPrimitive(dueAt)}\ncreated_at: ${JsonPrimitive(createdAt)}\ncompleted_at: \"\"\n" +
            "source: ${JsonPrimitive(source)}\noperation_id: ${JsonPrimitive(operationId)}\n" +
            "reminder_status: ${JsonPrimitive(effectiveStatus)}\nreminder_text: ${JsonPrimitive(reminderText)}\n" +
            "input_title: ${JsonPrimitive(title)}\ninput_due: ${JsonPrimitive(due)}\n" +
            "input_reminder_status: ${JsonPrimitive(reminderStatus)}\ninput_reminder_text: ${JsonPrimitive(reminderText)}\n" +
            "---\n\n# ${title.replace('\n', ' ').replace('\r', ' ')}\n"
        writeMarkdown("todo/active/$id.md", content, null)
        id
    }

    /** Updates original due text and optional resolved absolute date/time; never schedules notifications. */
    fun updateTodoDue(id: String, due: String, dueAt: String = TodoTimeResolver.resolve(due)): Unit = synchronized(lock) {
        require(!due.contains('\n') && !due.contains('\r')) { "Due must be one line" }
        require(!dueAt.contains('\n') && !dueAt.contains('\r')) { "Resolved due_at must be one line" }
        settleTransaction()
        val (todo, document) = findTodoDocument(id)
        val lines = document.text("content").replace("\r\n", "\n").split('\n').toMutableList()
        val end = lines.drop(1).indexOf("---") + 1
        check(end > 0) { "Todo front matter is missing" }
        val updates = mapOf("due" to due, "due_at" to dueAt)
        for ((key, value) in updates) {
            val index = (1 until end).firstOrNull { lines[it].substringBefore(':').trim() == key }
            if (index != null) lines[index] = "$key: ${JsonPrimitive(value)}"
        }
        val missing = updates.filterKeys { key -> (1 until end).none { lines[it].substringBefore(':').trim() == key } }
        lines.addAll(end, missing.map { (key, value) -> "$key: ${JsonPrimitive(value)}" })
        writeMarkdown(todo.text("path"), lines.joinToString("\n"), document.text("revision"))
        Unit
    }

    /** Records the user's answer only. No Android alarm or notification is scheduled here. */
    fun updateTodoReminder(id: String, text: String): Unit = synchronized(lock) {
        require(text.isNotBlank()) { "Reminder text is required" }
        settleTransaction()
        val (todo, document) = findTodoDocument(id)
        val lines = document.text("content").replace("\r\n", "\n").split('\n').toMutableList()
        val end = lines.drop(1).indexOf("---") + 1
        check(end > 0) { "Todo front matter is missing" }
        val updates = mapOf("reminder_status" to "not_scheduled", "reminder_text" to text)
        for ((key, value) in updates) {
            val index = (1 until end).firstOrNull { lines[it].substringBefore(':').trim() == key }
            if (index != null) lines[index] = "$key: ${JsonPrimitive(value)}"
        }
        val missing = updates.filterKeys { key -> (1 until end).none { lines[it].substringBefore(':').trim() == key } }
        lines.addAll(end, missing.map { (key, value) -> "$key: ${JsonPrimitive(value)}" })
        writeMarkdown(todo.text("path"), lines.joinToString("\n"), document.text("revision"))
        Unit
    }

    fun updateTodoTitle(id: String, title: String): Unit = synchronized(lock) {
        val clean = title.trim().replace('\n', ' ').replace('\r', ' ').take(300)
        require(clean.isNotEmpty()) { "待办标题不能为空" }
        settleTransaction()
        val (todo, document) = findTodoDocument(id)
        val lines = document.text("content").replace("\r\n", "\n").split('\n').toMutableList()
        val end = lines.drop(1).indexOf("---") + 1
        check(end > 0) { "Todo front matter is missing" }
        val titleIdx = (1 until end).firstOrNull { lines[it].substringBefore(':').trim() == "title" }
        if (titleIdx != null) lines[titleIdx] = "title: ${JsonPrimitive(clean)}"
        else lines.add(end, "title: ${JsonPrimitive(clean)}")
        val headingIdx = (end + 1 until lines.size).firstOrNull { lines[it].startsWith("# ") }
        if (headingIdx != null) lines[headingIdx] = "# $clean"
        else lines.add("# $clean")
        writeMarkdown(todo.text("path"), lines.joinToString("\n"), document.text("revision"))
        Unit
    }

    data class DeletedTodoBackup(
        val id: String,
        val path: String,
        val title: String,
        val rawContent: String,
    )

    /** Soft-deletes a todo by moving its markdown file into the immutable archive tree. */
    fun deleteTodo(id: String): DeletedTodoBackup = synchronized(lock) {
        settleTransaction()
        val (todo, document) = findTodoDocument(id)
        val path = todo.text("path")
        val backup = DeletedTodoBackup(
            id = todo.text("id"),
            path = path,
            title = todo.text("title"),
            rawContent = document.text("content"),
        )
        deleteFile(path, document.text("revision"))
        rebuildTodoIndexLocked()
        backup
    }

    /** Restores a previously soft-deleted todo back to its original path so undo is lossless. */
    fun restoreTodo(backup: DeletedTodoBackup): String = synchronized(lock) {
        settleTransaction()
        writeMarkdown(backup.path, backup.rawContent, null)
        rebuildTodoIndexLocked()
        backup.id
    }

    /** Archives every todo created under a specific chat user turn operation id. */
    fun undoTodosByOperation(operationId: String): List<DeletedTodoBackup> = synchronized(lock) {
        settleTransaction()
        if (operationId.isBlank()) return@synchronized emptyList()
        val matching = readTodos().filter { it.text("operation_id").startsWith("$operationId:todo:") }
        val backups = matching.mapNotNull { row ->
            runCatching { deleteTodo(row.text("id")) }.getOrNull()
        }
        backups
    }

    fun setTodoDone(id: String, done: Boolean): Unit = synchronized(lock) {
        settleTransaction()
        val (todo, document) = findTodoDocument(id)
        val content = document.text("content")
        val lines = content.replace("\r\n", "\n").split('\n').toMutableList()
        val end = lines.drop(1).indexOf("---") + 1
        check(end > 0) { "Todo front matter is missing" }
        val index = (1 until end).first { lines[it].substringBefore(':').trim() == "status" }
        lines[index] = "status: ${if (done) "done" else "pending"}"
        val completedIndex = (1 until end).firstOrNull { lines[it].substringBefore(':').trim() == "completed_at" }
        if (completedIndex != null) lines[completedIndex] = "completed_at: ${JsonPrimitive(if (done) now() else "")}"
        else if (done) lines.add(end, "completed_at: ${JsonPrimitive(now())}")
        writeMarkdown(todo.text("path"), lines.joinToString("\n"), document.text("revision"))
        Unit
    }

    /** Proposal revision compares the original nullable input exactly, even after apply/reject/undo. */
    fun addProposal(
        path: String,
        content: String,
        revision: String?,
        source: String,
        operationId: String = "",
        category: String = "",
    ): String = synchronized(lock) {
        requireProposalPath(path)
        require(source.isNotBlank()) { "Proposal source is required" }
        requireContentSize(content)
        val state = settleTransaction()
        val inputRevision = revision?.let { JsonPrimitive(it) } ?: JsonNull
        if (operationId.isNotEmpty()) {
            state.array("proposals").map { it.jsonObject }.singleOrNull {
                it.text("source") == source && it.text("operation_id") == operationId
            }?.let { existing ->
                if (existing.text("memory_mode") != "proposal" || existing.text("path") != path ||
                    existing.text("input_content") != content || existing["input_revision"] != inputRevision) {
                    throw StoreException("OPERATION_CONFLICT", "Proposal operation id already has different input or memory mode")
                }
                return@synchronized existing.text("id")
            }
        }
        val id = newId()
        val resolvedCategory = MemoryTaxonomy.classify(content, path, category)
        val proposal = buildJsonObject {
            put("id", id); put("path", path); put("content", content); put("revision", inputRevision)
            put("source", source); put("status", "pending"); put("operation_id", operationId)
            put("input_content", content); put("input_revision", inputRevision); put("memory_mode", "proposal"); put("created_at", now())
            put("memory_category", resolvedCategory.code)
            put("scope_label", MemoryTaxonomy.scopeLabel(path))
            put("confidence_note", MemoryTaxonomy.confidenceNote("proposal", "pending", source))
        }
        writeState(state.with("proposals", JsonArray(state.array("proposals") + proposal)))
        id
    }

    /**
     * Append explicit facts without replacing the document. baseRevision follows saveFile CAS:
     * null is create-only, otherwise it must match the current document. Exact blocks and
     * conservative independent short fact lines are deduplicated; unambiguous contradictions
     * move superseded active lines into "## 已更新 / 历史记录" (CR-017 2A).
     * A nonempty operation id is immutable and scoped to source, including after undo.
     */
    fun applyExplicitMemory(
        path: String,
        content: String,
        baseRevision: String?,
        source: String,
        operationId: String,
        category: String = "",
    ): String = synchronized(lock) {
        requireProposalPath(path)
        require(source.isNotBlank() && content.isNotBlank()) { "Memory source and content are required" }
        requireContentSize(content)
        val state = settleTransaction()
        if (operationId.isNotEmpty()) {
            state.array("proposals").map { it.jsonObject }.singleOrNull {
                it.text("source") == source && it.text("operation_id") == operationId
            }?.let { existing ->
                if (existing.text("memory_mode") != "append" || existing.text("path") != path || existing.text("input_content") != content) {
                    throw StoreException("OPERATION_CONFLICT", "Memory operation id already has different input or memory mode")
                }
                if (existing.text("status") == "pending") resolveProposal(existing.text("id"), true)
                return@synchronized existing.text("id")
            }
        }
        verifyCurrentRevision(path, baseRevision)
        val beforeExists = committedExists(resolvePath(path))
        val before = if (beforeExists) readDocument(path).text("content") else ""
        val stamp = now()
        val outcome = supersedeConflictingMemory(before, content, date = stamp.take(10))
        val merged = outcome.mergedContent
        requireContentSize(merged)
        val id = newId()
        val resolvedCategory = MemoryTaxonomy.classify(content, path, category)
        val snippet = shortMemorySnippet(content)
        val superseded = outcome.supersededLines
        val actionKind = if (superseded.isNotEmpty()) "update" else "save"
        val actionSummary = if (superseded.isNotEmpty()) {
            "更新写入「$snippet」（替换 ${superseded.size} 条旧记录）"
        } else {
            "写入记忆「$snippet」"
        }
        val proposal = buildJsonObject {
            put("id", id); put("path", path); put("content", merged)
            put("revision", baseRevision?.let { JsonPrimitive(it) } ?: JsonNull)
            put("source", source); put("status", "pending"); put("operation_id", operationId)
            put("input_content", content); put("input_revision", baseRevision?.let { JsonPrimitive(it) } ?: JsonNull)
            put("memory_mode", "append"); put("created_at", stamp)
            put("memory_category", resolvedCategory.code)
            put("scope_label", MemoryTaxonomy.scopeLabel(path))
            put("confidence_note", MemoryTaxonomy.confidenceNote("append", "applied", source))
            put("action_kind", actionKind)
            put("action_summary", actionSummary)
            if (superseded.isNotEmpty()) {
                put("superseded_count", superseded.size.toString())
                put("superseded_summary", superseded.joinToString("；").take(400))
            }
        }
        writeState(state.with("proposals", JsonArray(state.array("proposals") + proposal)))
        resolveProposal(id, true)
        id
    }

    /** R3.6 / CR-017 (2A): Correct an applied memory by moving old active line(s) into history and writing [newFact]. */
    fun correctMemory(proposalId: String, newFact: String, reason: String = "用户手工修改"): String = synchronized(lock) {
        val state = settleTransaction()
        val original = findEntry(state, "proposals", proposalId)
        val path = original.text("path")
        val oldTarget = original.text("input_content").ifBlank { original.text("content") }
        correctMemoryLine(path, oldTarget, newFact, reason, original.text("memory_category"))
    }

    /** R3.6 / Plan A: Directly modify a specific active fact line in [path], archiving the old line to history. */
    fun correctMemoryLine(
        path: String,
        oldText: String,
        newFact: String,
        reason: String = "用户手工修改",
        category: String = "",
    ): String = synchronized(lock) {
        val clean = newFact.trim()
        require(clean.isNotEmpty()) { "修改后的内容不能为空" }
        requireProposalPath(path)
        val state = settleTransaction()
        val current = readDocument(path)
        val stamp = now()
        val updated = correctMemoryFact(current.text("content"), oldText, clean, date = stamp.take(10), reason = reason)
        requireContentSize(updated)
        val oldSnippet = shortMemorySnippet(oldText)
        val newSnippet = shortMemorySnippet(clean)
        val id = newId()
        val opId = "correct-$id"
        val resolvedCategory = MemoryTaxonomy.classify(clean, path, category)
        val rev = JsonPrimitive(current.text("revision"))
        val source = "user: 手工修改记忆"
        val proposal = buildJsonObject {
            put("id", id); put("path", path); put("content", updated)
            put("revision", rev); put("source", source); put("status", "pending"); put("operation_id", opId)
            put("input_content", clean); put("input_revision", rev); put("memory_mode", "proposal"); put("created_at", stamp)
            put("memory_category", resolvedCategory.code)
            put("scope_label", MemoryTaxonomy.scopeLabel(path))
            put("confidence_note", "用户手工修改的当前记忆")
            put("action_kind", "correct")
            put("action_summary", "将「$oldSnippet」改为「$newSnippet」")
            if (oldSnippet.isNotBlank()) {
                put("superseded_count", "1")
                put("superseded_summary", oldSnippet)
            }
        }
        writeState(state.with("proposals", JsonArray(state.array("proposals") + proposal)))
        resolveProposal(id, true)
        id
    }

    /** R3.6 / CR-017 (2A): Mark an applied memory as expired by moving its active line(s) into history. */
    fun expireMemory(proposalId: String, reason: String = "用户停用"): String = synchronized(lock) {
        val state = settleTransaction()
        val original = findEntry(state, "proposals", proposalId)
        val path = original.text("path")
        val oldTarget = original.text("input_content").ifBlank { original.text("content") }
        expireMemoryLine(path, oldTarget, reason, original.text("memory_category"))
    }

    /** R3.6 / Plan A: Directly deactivate a specific active fact line in [path], moving it to history. */
    fun expireMemoryLine(
        path: String,
        oldText: String,
        reason: String = "用户停用",
        category: String = "",
    ): String = synchronized(lock) {
        requireProposalPath(path)
        val state = settleTransaction()
        val current = readDocument(path)
        val stamp = now()
        val updated = archiveMemoryFact(current.text("content"), oldText, date = stamp.take(10), reason = reason)
        requireContentSize(updated)
        val oldSnippet = shortMemorySnippet(oldText)
        val id = newId()
        val opId = "expire-$id"
        val resolvedCategory = MemoryTaxonomy.classify(oldText, path, category)
        val rev = JsonPrimitive(current.text("revision"))
        val source = "user: 手工停用记忆"
        val proposal = buildJsonObject {
            put("id", id); put("path", path); put("content", updated)
            put("revision", rev); put("source", source); put("status", "pending"); put("operation_id", opId)
            put("input_content", oldSnippet); put("input_revision", rev); put("memory_mode", "proposal"); put("created_at", stamp)
            put("memory_category", resolvedCategory.code)
            put("scope_label", MemoryTaxonomy.scopeLabel(path))
            put("confidence_note", "已停用并移入文档历史区")
            put("action_kind", "expire")
            put("action_summary", "停用「$oldSnippet」（已移入历史区）")
            if (oldSnippet.isNotBlank()) {
                put("superseded_count", "1")
                put("superseded_summary", oldSnippet)
            }
        }
        writeState(state.with("proposals", JsonArray(state.array("proposals") + proposal)))
        resolveProposal(id, true)
        id
    }

    /** Undo is CAS against the applied bytes, preserving any subsequent user edit. */
    fun undoMemory(id: String): Unit = synchronized(lock) {
        val state = settleTransaction()
        val proposal = findEntry(state, "proposals", id)
        if (proposal.text("status") == "undone") return@synchronized
        if (proposal.text("status") != "applied" || proposal["before_exists"] == null) {
            throw StoreException("UNDO_UNAVAILABLE", "This proposal has no applied before-image")
        }
        val path = proposal.text("path")
        verifyCurrentRevision(path, proposal.text("applied_revision"))
        val intent = buildJsonObject {
            put("action", "undo"); put("proposalId", id); put("path", path)
            put("revision", proposal.text("applied_revision"))
            put("content", proposal.text("before_content"))
            put("target_exists", proposal.getValue("before_exists"))
            // A newly created document is archived on undo rather than permanently deleted.
            if (!proposal.getValue("before_exists").jsonPrimitive.boolean) {
                put("archive_path", undoArchivePath(id, path))
            }
        }
        val prepared = state.with("fileTransaction", intent)
        writeState(prepared)
        recoverFileTransaction(prepared)
        Unit
    }

    private fun undoArchivePath(id: String, path: String): String =
        "memory-undo-${hash(id.toByteArray(Charsets.UTF_8)).removePrefix("sha256-")}/$path"

    private fun memorySnapshot(proposal: JsonObject): JsonObject {
        val applied = proposal.text("status") == "applied"
        val hasBefore = proposal["before_exists"] != null
        val path = proposal.text("path")
        val exists = committedExists(resolvePath(path))
        val current = if (exists) hash(readMarkdownBytes(path)) else null
        val stale = proposal.text("status") == "pending" && current != proposal.optionalText("revision")
        val undoStatus = when {
            proposal.text("status") == "undone" -> "undone"
            !applied -> "not_applied"
            !hasBefore -> "unavailable"
            current != proposal.text("applied_revision") -> "conflict"
            else -> "available"
        }
        val category = MemoryTaxonomy.classify(
            proposal.text("input_content").ifBlank { proposal.text("content") },
            path,
            proposal.text("memory_category"),
        )
        val scope = proposal.text("scope_label").ifBlank { MemoryTaxonomy.scopeLabel(path) }
        val confidence = proposal.text("confidence_note").ifBlank {
            MemoryTaxonomy.confidenceNote(proposal.text("memory_mode"), proposal.text("status"), proposal.text("source"))
        }
        val actionKind = proposal.text("action_kind").ifBlank {
            val src = proposal.text("source")
            when {
                src.contains("标记过期") || src.contains("停用") -> "expire"
                src.contains("手工纠正") || src.contains("手工修改") -> "correct"
                src.contains("整理重复行") -> "clean"
                (proposal.text("superseded_count").toIntOrNull() ?: 0) > 0 -> "update"
                else -> "save"
            }
        }
        val supersededSummary = proposal.text("superseded_summary")
        val actionSummary = proposal.text("action_summary").ifBlank {
            val rawInput = proposal.text("input_content").ifBlank { proposal.text("content") }
            val preview = shortMemorySnippet(stripMemoryHistory(rawInput))
            when (actionKind) {
                "expire" -> if (supersededSummary.isNotBlank()) "停用「$supersededSummary」（已移入历史区）" else "停用一条记忆并移入历史区"
                "correct" -> if (supersededSummary.isNotBlank()) "将「$supersededSummary」改为「$preview」" else "手工修改了「$path」中的记忆"
                "clean" -> "整理合并了「$path」中的重复短句"
                "update" -> "更新写入「$preview」"
                else -> if (preview.isNotBlank()) "写入「$preview」" else "更新「$path」"
            }
        }
        val beforeExists = (proposal["before_exists"] as? JsonPrimitive)?.booleanOrNull
        val undoScopeSummary = when {
            beforeExists == false -> "本次为新建文档，确认撤销后会将整份「$path」移入归档区（不再作为当前资料）。"
            supersededSummary.isNotBlank() -> "确认撤销后，会将整份「$path」恢复到本次改动前的内容：撤销本次改动，并还原已移入历史区的「$supersededSummary」。"
            else -> "确认撤销后，会将整份「$path」恢复到本次改动前的内容。"
        }
        return proposal.with("can_undo", JsonPrimitive(undoStatus == "available"))
            .with("undo_status", JsonPrimitive(undoStatus))
            .with("document_status", JsonPrimitive(when {
                !exists -> "absent"
                applied && hasBefore && current == proposal.text("applied_revision") -> "applied_version"
                applied -> "changed"
                else -> "present"
            }))
            .with("can_apply", JsonPrimitive(proposal.text("status") == "pending" && !stale))
            .with("proposal_conflict", JsonPrimitive(stale))
            .with("memory_category", JsonPrimitive(category.code))
            .with("memory_category_label", JsonPrimitive(category.label))
            .with("scope_label", JsonPrimitive(scope))
            .with("confidence_note", JsonPrimitive(confidence))
            .with("action_kind", JsonPrimitive(actionKind))
            .with("action_summary", JsonPrimitive(actionSummary))
            .with("undo_scope_summary", JsonPrimitive(undoScopeSummary))
    }

    private fun buildActiveMemoriesLocked(proposalSnapshots: List<JsonObject>): List<JsonObject> {
        val candidatePaths = LinkedHashSet<String>()
        if (committedExists(resolvePath("profile.md"))) candidatePaths += "profile.md"
        proposalSnapshots.forEach { p ->
            val path = p.text("path")
            if (p.text("status") == "applied" && !path.startsWith("life/diary/") && !path.endsWith("/index.md") && committedExists(resolvePath(path))) {
                candidatePaths += path
            }
        }
        val appliedDescending = proposalSnapshots.filter { it.text("status") == "applied" }.asReversed()
        val items = mutableListOf<JsonObject>()
        for (path in candidatePaths) {
            val activeBody = stripMemoryHistory(readDocument(path).text("content"))
            val lines = extractActiveMemoryLines(activeBody)
            val pathProposals = appliedDescending.filter { it.text("path") == path }
            lines.forEachIndexed { idx, line ->
                val norm = normalizeActiveLineKey(line)
                val matched = pathProposals.firstOrNull { p ->
                    val input = p.text("input_content")
                    input.isNotBlank() && input.lines().any { normalizeActiveLineKey(it) == norm }
                } ?: pathProposals.firstOrNull { p ->
                    p.text("action_kind") != "expire" && stripMemoryHistory(p.text("content")).lines().any { normalizeActiveLineKey(it) == norm }
                }
                val category = MemoryTaxonomy.classify(line, path, matched?.text("memory_category").orEmpty())
                val scope = MemoryTaxonomy.scopeLabel(path)
                val createdAt = matched?.text("created_at").orEmpty()
                val source = matched?.text("source").orEmpty().ifBlank { "文档原文（$path）" }
                items += buildJsonObject {
                    put("id", "$path::$idx::$norm")
                    put("path", path)
                    put("text", line)
                    put("memory_category", category.code)
                    put("memory_category_label", category.label)
                    put("scope_label", scope)
                    put("created_at", createdAt)
                    put("source", source)
                    put("proposal_id", matched?.text("id").orEmpty())
                }
            }
        }
        return items
    }

    private fun extractActiveMemoryLines(activeMarkdown: String): List<String> {
        val result = mutableListOf<String>()
        val rawLines = activeMarkdown.replace("\r\n", "\n").lines()
        var inFrontMatter = false
        var inFence = false
        for ((index, raw) in rawLines.withIndex()) {
            val trimmed = raw.trim()
            if (index == 0 && trimmed == "---") {
                inFrontMatter = true
                continue
            }
            if (inFrontMatter) {
                if (trimmed == "---" || trimmed == "...") inFrontMatter = false
                continue
            }
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence
                continue
            }
            if (inFence || trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (LibraryPresentation.isAuxiliaryMetadataLine(raw)) continue
            val clean = trimmed.removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
            if (clean.length >= 2) result += clean
        }
        return result
    }

    private fun normalizeActiveLineKey(raw: String): String =
        raw.trim()
            .removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim()
            .replace(Regex("^(用户|本人|我)[ \\t]*"), "")
            .trimEnd('.', '。', '!', '！')

    private fun shortMemorySnippet(raw: String): String =
        raw.replace("\r\n", "\n").lines()
            .map { it.trim().removePrefix("- ").removePrefix("* ").removePrefix("+ ").trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            .orEmpty()
            .take(80)

    /**
     * A write-ahead intent makes Markdown + proposal status recoverable across process death.
     * Stale CAS fails before writing the intent, leaving the proposal pending. Source is retained
     * in state after application, together with applied_revision (the proposed content is exact).
     */
    fun resolveProposal(id: String, accept: Boolean): Unit = synchronized(lock) {
        val state = settleTransaction()
        val proposal = findEntry(state, "proposals", id)
        if (proposal.text("status") != "pending") {
            val expected = if (accept) "applied" else "rejected"
            check(proposal.text("status") == expected) { "Proposal is already resolved" }
            return@synchronized
        }
        if (!accept) {
            writeState(updateEntry(state, "proposals", id) { it.with("status", JsonPrimitive("rejected")) })
        } else {
            val path = proposal.text("path")
            requireProposalPath(path)
            val revision = proposal.optionalText("revision")
            verifyCurrentRevision(path, revision)
            val intent = buildJsonObject {
                put("proposalId", id); put("path", path); put("content", proposal.text("content"))
                put("revision", revision?.let { JsonPrimitive(it) } ?: JsonNull)
            }
            val exists = committedExists(resolvePath(path))
            val before = if (exists) readDocument(path).text("content") else ""
            val withHistory = updateEntry(state, "proposals", id) {
                it.with("before_exists", JsonPrimitive(exists)).with("before_content", JsonPrimitive(before))
            }
            val prepared = withHistory.with("fileTransaction", intent)
            writeState(prepared)
            recoverFileTransaction(prepared)
        }
        Unit
    }

    /** Domain documents only (active sections without history): never chat, task events, state, credentials or another domain. */
    fun contextFor(domain: String): String = synchronized(lock) {
        settleTransaction()
        require(domain in contextDomains) { "Invalid context domain: $domain" }
        var remaining = 6000
        val selected = markdownPaths().filter { it.startsWith("$domain/") && !it.endsWith("/index.md") && !it.startsWith("life/diary/") }
            .sorted().take(3)
        buildString {
            for (path in selected) {
                if (remaining == 0) break
                val active = stripMemoryHistory(readDocument(path).text("content"))
                if (active.isBlank()) continue
                val text = "## $path\n$active\n"
                val part = text.take(remaining)
                append(part)
                remaining -= part.length
            }
        }
    }

    /**
     * R3.4 / R3.5 / CR-017 (3A): Explainable local retrieval over active Markdown documents.
     * Excludes archived/deleted documents, "## 已更新 / 历史记录" blocks, diary, indexes, chat,
     * task private histories and credentials.
     */
    internal fun retrieveContext(
        query: String,
        primaryDomain: String,
        allowCrossDomain: Boolean,
        maxChars: Int = 6000,
    ): LocalRetriever.Result = synchronized(lock) {
        settleTransaction()
        require(primaryDomain in contextDomains) { "Invalid context domain: $primaryDomain" }
        val docs = markdownPaths().mapNotNull { path ->
            val domain = path.substringBefore('/', "")
            if (domain !in contextDomains || path.endsWith("/index.md") || path.startsWith("life/diary/")) null
            else if (!allowCrossDomain && domain != primaryDomain) null
            else LocalRetriever.Document(path, readDocument(path).text("content"))
        }
        LocalRetriever.retrieve(docs, query, primaryDomain, allowCrossDomain, maxChars)
    }

    fun recoverInterrupted(): Unit = synchronized(lock) {
        changeState { state ->
            var next = state.with("tasks", JsonArray(state.array("tasks").map { element ->
                val task = element.jsonObject
                if (task.text("status") in setOf("queued", "running")) task.with("status", JsonPrimitive("interrupted")) else task
            }))
            if (state.text("chatStatus") == "running") next = next.with("chatStatus", JsonPrimitive("interrupted"))
            next
        }
    }

    /** No preferences, tokens, archive or legacy computer paths are ever inspected/exported. */
    fun exportFiles(): List<Pair<String, ByteArray>> = synchronized(lock) {
        val state = settleTransaction()
        rebuildTodoIndexLocked()
        markdownPaths().map { "personal/$it" to readMarkdownBytes(it) } +
            listOf("assistant-state/state.json" to state.toString().toByteArray(Charsets.UTF_8))
    }

    /** Read-only comparison snapshot: no transaction recovery, index regeneration or writes. */
    internal fun backupFingerprints(): Map<String, String> = backupTargetSnapshot().fingerprints

    private fun starterIndex(domain: String) = "# $domain\n\nThis directory stores your own Markdown documents.\n"

    internal fun backupTargetSnapshot(): BackupTargetSnapshot = synchronized(lock) {
        val exactState = backupPeek(stateFile, MAX_STATE_BYTES)
        val original = Json.parseToJsonElement(decodeUtf8(exactState)).jsonObject
        val state = if(original["chatPlans"] == null) original.with("chatPlans", JsonArray(emptyList())) else original
        validateState(state)
        if(state["fileTransaction"] != null) throw StoreException("PREVIEW_BUSY", "Pending transaction; refresh before comparing")
        val fingerprints = markdownPaths().associate { "personal/$it" to hash(backupPeek(resolvePath(it), MAX_DOCUMENT_BYTES)).removePrefix("sha256-") } +
            (BackupArchive.STATE to hash(state.toString().toByteArray(Charsets.UTF_8)).removePrefix("sha256-"))
        val starterDocuments = personalDomains.associate { domain -> "personal/$domain/index.md" to
            hash((if(domain == "todo") "${todoIndexBlock(emptyList())}\n" else starterIndex(domain)).toByteArray(Charsets.UTF_8)).removePrefix("sha256-") }
        // Exact allowlist: archives, recovery sidecars and unrecognized entries block admission.
        // Ignore no files in these three managed trees merely because export omits them.
        val directories = personalDomains.map { "personal/$it" }.toSet() + "personal/todo/active"
        fun onlyLayout(directory: File, allowedDirs: Set<String>, allowedFiles: Set<String>): Boolean {
            checkNoLinks(directory)
            return directory.listFiles()?.all { entry ->
                checkNoLinks(entry)
                val path = entry.relativeTo(root).invariantSeparatorsPath
                if(entry.isDirectory) path in allowedDirs && onlyLayout(entry, allowedDirs, allowedFiles)
                else entry.isFile && path in allowedFiles
            } == true
        }
        val blank = state == emptyState() &&
            fingerprints.filterKeys { it != BackupArchive.STATE } == starterDocuments &&
            File(personal, "todo/active").isDirectory && onlyLayout(personal, directories, starterDocuments.keys) &&
            onlyLayout(stateDir, emptySet(), setOf(BackupArchive.STATE)) &&
            onlyLayout(archive, emptySet(), emptySet())
        BackupTargetSnapshot(fingerprints, hash(exactState), blank, root.canonicalPath)
    }

    /** Enabled only for rehearsal roots or the separate restore acceptance package. */
    internal fun restoreAcceptedBackup(input: java.io.InputStream, expected: BlankRestorePreflight.Bound) =
        rehearseBlankRestore(input, expected)

    /**
     * Production-safe R2 restore (CR-028 4A): supports both blank-device restore and
     * explicitly confirmed overwrite restore. On overwrite, automatically writes and
     * verifies a local safety backup ZIP before running the fsync'd journaled swap.
     * Returns the safety backup file name if one was created, or null for blank restore.
     */
    internal fun restoreFromValidatedBackup(
        zipBytes: ByteArray,
        expectedTarget: BackupTargetSnapshot,
        allowOverwrite: Boolean,
        appVersion: String = "",
        checkpoint: () -> Unit = {},
    ): String? {
        val checked = BackupArchive.checkedForRestore(java.io.ByteArrayInputStream(zipBytes), checkpoint)
        if ((checked.preview.planInspection?.blockedPending ?: 0) > 0) {
            throw StoreException("RESTORE_PENDING_PLAN", "备份中包含待处理计划，已阻止恢复")
        }
        return synchronized(lock) {
            fun recheck(): BackupTargetSnapshot {
                val live = backupTargetSnapshot()
                if (live != expectedTarget) {
                    throw StoreException("RESTORE_TARGET_CHANGED", "本机数据在预览后发生变化，恢复已停止，请重新预览")
                }
                if (!live.blank && !allowOverwrite) {
                    throw StoreException("RESTORE_TARGET_NOT_BLANK", "本机已有个人数据，需要明确确认覆盖恢复")
                }
                return live
            }
            val liveBefore = recheck()
            val safetyName = if (!liveBefore.blank) {
                createPreRestoreSafetyBackupLocked(appVersion)
            } else null

            BlankRestoreTransaction(root).execute(prepare = { incoming ->
                val entries = checked.copyEntries()
                val staged = LocalStore(incoming)
                for ((path, bytes) in entries) {
                    checkpoint()
                    if (path == BackupArchive.STATE) continue
                    val dest = staged.resolvePath(path.removePrefix("personal/"))
                    staged.atomicWrite(dest, bytes)
                    check(staged.backupPeek(dest, MAX_DOCUMENT_BYTES).contentEquals(bytes)) { "Staged document verification failed" }
                }
                val original = Json.parseToJsonElement(decodeUtf8(entries.getValue(BackupArchive.STATE))).jsonObject
                var state = if (original["chatPlans"] == null) original.with("chatPlans", JsonArray(emptyList())) else original
                state = state.with("tasks", JsonArray(state.array("tasks").map { item ->
                    val task = item.jsonObject
                    if (task.text("status") in setOf("queued", "running", "waiting_computer")) task.with("status", JsonPrimitive("interrupted")) else task
                }))
                if (state.text("chatStatus") in setOf("running", "queued")) state = state.with("chatStatus", JsonPrimitive("interrupted"))
                staged.validateState(state)
                val stateBytes = state.toString().toByteArray(Charsets.UTF_8)
                staged.atomicWrite(staged.stateFile, stateBytes)
                check(staged.backupPeek(staged.stateFile, MAX_STATE_BYTES).contentEquals(stateBytes)) { "Staged state verification failed" }
                staged.snapshot()
                Files.delete(staged.archive.toPath())
            }, recheck = { checkpoint(); recheck() }, fault = {})
            safetyName
        }
    }

    private fun createPreRestoreSafetyBackupLocked(appVersion: String): String {
        val safetyDir = File(root, "assistant-safety-backups")
        ensureDirectory(safetyDir)
        val files = exportFiles()
        val out = ByteArrayOutputStream()
        BackupArchive.write(out, files, appVersion.ifBlank { "pre-restore" })
        val bytes = out.toByteArray()
        // Independently verify safety snapshot integrity before allowing overwrite.
        BackupArchive.preview(java.io.ByteArrayInputStream(bytes))
        val stamp = now().replace(Regex("[^0-9]"), "").take(14)
        val name = "pre-restore-$stamp-${UUID.randomUUID().toString().take(6)}.zip"
        val dest = File(safetyDir, name)
        atomicWrite(dest, bytes)
        val existing = safetyDir.listFiles { f -> f.isFile && f.name.startsWith("pre-restore-") && f.name.endsWith(".zip") }
            ?.sortedByDescending { it.name }.orEmpty()
        existing.drop(3).forEach { runCatching { it.delete() } }
        return name
    }

    internal fun rehearseBlankRestore(input: java.io.InputStream, expected: BlankRestorePreflight.Bound,
        checkpoint: () -> Unit = {}, fault: (BlankRestoreTransaction.Point) -> Unit = {}) {
        check(isolatedRestore) { "Restore write is not enabled" }
        val checked = BackupArchive.checkedForRestore(input, checkpoint)
        if((checked.preview.planInspection?.blockedPending ?: 0) > 0) throw StoreException("RESTORE_PENDING_PLAN", "Pending plan requires review")
        synchronized(lock) {
            fun recheck() {
                val target = backupTargetSnapshot()
                val fresh = if(target.blank) BlankRestorePreflight.Bound(checked.archiveSha256, target) else BlankRestorePreflight.ExistingData
                val result = expected.recheck(fresh)
                if(result != BlankRestorePreflight.Recheck.MATCH) throw StoreException("RESTORE_$result", "Restore preflight changed")
            }
            recheck()
            BlankRestoreTransaction(root).execute(prepare = { incoming ->
                val entries = checked.copyEntries()
                val staged = LocalStore(incoming)
                for((path, bytes) in entries) {
                    checkpoint()
                    if(path == BackupArchive.STATE) continue
                    val dest = staged.resolvePath(path.removePrefix("personal/"))
                    staged.atomicWrite(dest, bytes)
                    check(staged.backupPeek(dest, MAX_DOCUMENT_BYTES).contentEquals(bytes)) { "Staged document verification failed" }
                }
                val original = Json.parseToJsonElement(decodeUtf8(entries.getValue(BackupArchive.STATE))).jsonObject
                var state = if(original["chatPlans"] == null) original.with("chatPlans", JsonArray(emptyList())) else original
                state = state.with("tasks", JsonArray(state.array("tasks").map { item ->
                    val task = item.jsonObject
                    if(task.text("status") in setOf("queued", "running", "waiting_computer")) task.with("status", JsonPrimitive("interrupted")) else task
                }))
                if(state.text("chatStatus") in setOf("running", "queued")) state = state.with("chatStatus", JsonPrimitive("interrupted"))
                staged.validateState(state)
                val stateBytes = state.toString().toByteArray(Charsets.UTF_8)
                staged.atomicWrite(staged.stateFile, stateBytes)
                check(staged.backupPeek(staged.stateFile, MAX_STATE_BYTES).contentEquals(stateBytes)) { "Staged state verification failed" }
                // Dry-run the actual store rules, including generated todo index markers.
                staged.snapshot()
                // The staging path is temporary; do not publish its empty archive directory.
                Files.delete(staged.archive.toPath())
            }, recheck = { checkpoint(); recheck() }, fault = fault)
        }
    }

    /** AtomicFile.openRead may restore .bak; preview instead peeks at the committed image. */
    private fun backupPeek(file: File, limit: Int): ByteArray {
        val backup = File(file.path + ".bak")
        checkNoLinks(file); checkNoLinks(backup)
        val committed = if(backup.isFile) backup else file
        return committed.inputStream().use { input ->
            val out = ByteArrayOutputStream(); val buffer = ByteArray(8192)
            while(true) {
                val count = input.read(buffer); if(count < 0) break
                if(out.size().toLong() + count > limit) throw StoreException("SIZE_LIMIT", "Preview input exceeds limit")
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
    }

    private fun readDocument(path: String): JsonObject {
        val bytes = readMarkdownBytes(path)
        return buildJsonObject { put("path", path); put("content", decodeUtf8(bytes)); put("revision", hash(bytes)) }
    }

    private fun readMarkdownBytes(path: String): ByteArray {
        val file = resolvePath(path)
        if (!committedExists(file)) throw StoreException("NOT_FOUND", "Document not found: $path")
        return atomicRead(file, MAX_DOCUMENT_BYTES)
    }

    private fun writeMarkdown(path: String, content: String, revision: String?): JsonObject {
        val bytes = requireContentSize(content)
        verifyCurrentRevision(path, revision)
        val file = resolvePath(path)
        ensureDirectory(file.parentFile!!)
        atomicWrite(file, bytes)
        return buildJsonObject { put("path", path); put("content", content); put("revision", hash(bytes)) }
    }

    private fun verifyCurrentRevision(path: String, revision: String?) {
        val file = resolvePath(path)
        val current = if (committedExists(file)) hash(readMarkdownBytes(path)) else null
        checkRevision(path, revision, current)
    }

    private fun checkRevision(path: String, expected: String?, actual: String?) {
        if (expected != actual) throw StoreException("REVISION_CONFLICT", "Revision conflict: $path (reload before editing)")
    }

    private fun requireContentSize(content: String): ByteArray = content.toByteArray(Charsets.UTF_8).also {
        require(it.size <= MAX_DOCUMENT_BYTES) { "Markdown exceeds 256 KiB UTF-8" }
        // Reject unpaired surrogates instead of silently persisting replacement characters.
        require(decodeUtf8(it) == content) { "Invalid Unicode content" }
    }

    private fun resolvePath(path: String): File {
        require(path.isNotBlank() && path.length <= 1024 && !File(path).isAbsolute) { "Relative personal Markdown path required" }
        require(!path.contains('\\') && !path.contains(':') && !path.contains('%') && !path.any { it.code < 32 || it.code == 127 }) { "Invalid path characters" }
        val segments = path.split('/')
        require(segments.all { it.isNotEmpty() && it == it.trim() && !it.startsWith('.') && !it.endsWith('.') && it.lowercase().removeSuffix(".md") !in reservedSegments }) { "Reserved or traversal path segment" }
        require(path.endsWith(".md") && (segments.first() in personalDomains && segments.size >= 2 || path == "profile.md")) { "Only personal Markdown paths are supported" }
        val file = File(personal, path)
        checkNoLinks(file)
        require(file.canonicalPath.startsWith(personal.canonicalPath + File.separator)) { "Path escapes personal directory" }
        require(!file.exists() || file.isFile) { "Expected a Markdown file" }
        return file
    }

    private fun requireProposalPath(path: String) {
        resolvePath(path)
        require(path == "profile.md" || path.substringBefore('/') in contextDomains) { "Proposal target must be learning, life, projects or profile.md" }
    }

    private fun checkNoLinks(file: File) {
        var current: File? = file.absoluteFile
        while (current != null && current.absolutePath != root.absoluteFile.parentFile?.absolutePath) {
            require(!Files.isSymbolicLink(current.toPath())) { "Symbolic links are excluded" }
            if (current.absolutePath == root.absolutePath) break
            current = current.parentFile
        }
    }

    private fun ensureDirectory(directory: File) {
        checkNoLinks(directory)
        check(directory.isDirectory || directory.mkdirs()) { "Directory unavailable: ${directory.name}" }
    }

    private fun markdownPaths(): List<String> {
        checkNoLinks(personal)
        val paths = sortedSetOf<String>()
        fun visit(directory: File) {
            checkNoLinks(directory)
            val entries = directory.listFiles() ?: throw StoreException("IO_ERROR", "Failed to list personal documents")
            for (entry in entries.sortedBy { it.name }) {
                checkNoLinks(entry)
                if (entry.isDirectory) {
                    val relative = entry.relativeTo(personal).invariantSeparatorsPath
                    // Ignore reserved/unrecognized user-created directories rather than reading them.
                    val segments = relative.split('/')
                    if (segments.first() in personalDomains && segments.none { it.startsWith('.') || it.lowercase() in reservedSegments }) visit(entry)
                } else {
                    val relative = entry.relativeTo(personal).invariantSeparatorsPath
                    val path = if (relative.endsWith(".md.bak")) relative.removeSuffix(".bak") else relative
                    if (path.endsWith(".md") && (path.substringBefore('/') in personalDomains || path == "profile.md")) {
                        resolvePath(path)
                        paths.add(path)
                    }
                }
            }
        }
        visit(personal)
        return paths.toList()
    }

    private fun todoPaths(): List<String> {
        val activeDir = File(personal, "todo/active")
        checkNoLinks(activeDir)
        if (!activeDir.isDirectory) return emptyList()
        val paths = sortedSetOf<String>()
        fun visit(directory: File) {
            checkNoLinks(directory)
            val entries = directory.listFiles() ?: throw StoreException("IO_ERROR", "Failed to list todo documents")
            for (entry in entries.sortedBy { it.name }) {
                checkNoLinks(entry)
                if (entry.isDirectory) {
                    val relative = entry.relativeTo(personal).invariantSeparatorsPath
                    val segments = relative.split('/')
                    if (segments.none { it.startsWith('.') || it.lowercase() in reservedSegments }) visit(entry)
                } else {
                    val relative = entry.relativeTo(personal).invariantSeparatorsPath
                    val path = if (relative.endsWith(".md.bak")) relative.removeSuffix(".bak") else relative
                    if (path.endsWith(".md") && path.startsWith("todo/active/")) {
                        resolvePath(path)
                        paths.add(path)
                    }
                }
            }
        }
        visit(activeDir)
        return paths.toList()
    }

    private fun readTodos(): List<JsonObject> = TodoDocumentParser.parse(
        todoPaths().map { it to readDocument(it).text("content") }
    )

    private fun findTodoDocument(id: String): Pair<JsonObject, JsonObject> {
        val directPath = "todo/active/$id.md"
        val directFile = runCatching { resolvePath(directPath) }.getOrNull()
        if (directFile != null && committedExists(directFile)) {
            val document = readDocument(directPath)
            val parsed = TodoDocumentParser.parse(listOf(directPath to document.text("content"))).singleOrNull()
            if (parsed != null && parsed.text("id") == id) return parsed to document
        }
        var match: Pair<JsonObject, JsonObject>? = null
        for (path in todoPaths()) {
            val document = readDocument(path)
            val parsed = TodoDocumentParser.parse(listOf(path to document.text("content"))).singleOrNull() ?: continue
            if (parsed.text("id") == id) {
                if (match != null) throw StoreException("NOT_FOUND", "Todo not found: $id")
                match = parsed to document
            }
        }
        return match ?: throw StoreException("NOT_FOUND", "Todo not found: $id")
    }

    /** Call only while holding the same-root lock; never enter a public read surface here. */
    private fun rebuildTodoIndexLocked(todos: List<JsonObject> = readTodos()): JsonObject {
        val existing = if (committedExists(resolvePath(TODO_INDEX_PATH))) readDocument(TODO_INDEX_PATH) else null
        val content = mergeTodoIndex(existing?.text("content").orEmpty(), todoIndexBlock(todos))
        val changed = existing == null || existing.text("content") != content
        val document = if (changed) writeMarkdown(TODO_INDEX_PATH, content, existing?.text("revision")) else existing!!
        return document.with("changed", JsonPrimitive(changed))
    }

    /** Replace only a complete, unique, line-delimited managed block; preserve every outside byte. */
    private fun mergeTodoIndex(existing: String, block: String): String {
        if (existing == LEGACY_TODO_INDEX || existing.isEmpty()) return "$block\n"
        val starts = Regex(Regex.escape(TODO_INDEX_START)).findAll(existing).map { it.range.first }.toList()
        val ends = Regex(Regex.escape(TODO_INDEX_END)).findAll(existing).map { it.range.first }.toList()
        if (starts.isEmpty() && ends.isEmpty() && !existing.contains("pa:todo-index")) {
            // No normalization: even CRLF, trailing spaces and missing final newlines are notes.
            return existing + (if (existing.endsWith('\n')) "\n" else "\n\n") + block + "\n"
        }
        fun wholeLine(offset: Int, marker: String): Boolean {
            val after = offset + marker.length
            return (offset == 0 || existing[offset - 1] == '\n') &&
                (after == existing.length || existing[after] == '\n' ||
                    existing[after] == '\r' && after + 1 < existing.length && existing[after + 1] == '\n')
        }
        if (starts.size != 1 || ends.size != 1 || starts.single() >= ends.single() ||
            !wholeLine(starts.single(), TODO_INDEX_START) || !wholeLine(ends.single(), TODO_INDEX_END)) {
            throw StoreException("TODO_INDEX_MARKERS_INVALID", "Todo index markers must form one complete pair on separate lines; original notes are preserved")
        }
        return existing.substring(0, starts.single()) + block + existing.substring(ends.single() + TODO_INDEX_END.length)
    }

    private fun todoIndexBlock(todos: List<JsonObject>): String = buildString {
        append(TODO_INDEX_START).append('\n')
        append("# 待办 Wiki 索引\n\n")
        append("本索引从待办原文自动重建；管理块外的个人笔记保持不变。Wiki 链接只指向原文，不复制事项正文。\n\n")
        append("## 当前待办\n\n")
        append("仅显示全部未完成与今日完成；昨日及更早的完成事项仍可在「按完成日期」中检索。\n\n")
        val current = TodoDates.currentTodos(todos)
        if(current.isEmpty()) append("暂无当前事项。\n")
        current.forEach { appendWikiTodo(it, detailed = true) }
        for ((kind, heading) in listOf(
            TodoDates.Kind.CREATED to "按添加日期",
            TodoDates.Kind.DUE to "按截止日期",
            TodoDates.Kind.COMPLETED to "按完成日期",
        )) {
            append("\n## ").append(heading).append("\n\n")
            val groups = TodoDates.grouped(todos, kind)
            if(groups.isEmpty()) append("暂无事项。\n")
            val dates = groups.keys.sortedWith(
                compareByDescending<String> { Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(it) }.thenByDescending { it }
            )
            for (date in dates) {
                append("### ").append(date).append("\n\n")
                groups.getValue(date).forEach { appendWikiTodo(it, detailed = false) }
                append('\n')
            }
        }
        append(TODO_INDEX_END)
    }

    private fun StringBuilder.appendWikiTodo(todo: JsonObject, detailed: Boolean) {
        val path = todo.text("path")
        require(path.startsWith("todo/active/") && committedExists(resolvePath(path))) { "Invalid todo index target" }
        val relative = path.removePrefix("todo/")
        append("- [[").append(indexLink(relative)).append('|').append(indexText(todo.text("title"))).append("]]")
        val done = todo.text("status") == "done"
        append("；状态：").append(if(done && TodoDates.isCurrent(todo)) "今日完成" else if(done) "已完成" else "未完成")
        if(detailed) {
            append("；截止：").append(indexText(todo.text("due").ifBlank { todo.text("due_at") }.ifBlank { "未指定" }))
            val reminder = todo.text("reminder_text")
            if(reminder.isNotBlank()) append("；提醒：").append(indexText(reminder))
            else if(todo.text("reminder_status") == "pending_time") append("；提醒：待补充提前量或时间")
        }
        append('\n')
    }

    /** Entities neutralize Markdown/HTML punctuation; all line/control separators stay on one line. */
    private fun indexText(text: String): String = buildString {
        for (char in text) when {
            char.isWhitespace() || Character.isISOControl(char) || char == '\u2028' || char == '\u2029' -> append(' ')
            char.code in 33..126 && !char.isLetterOrDigit() -> append("&#").append(char.code).append(';')
            else -> append(char)
        }
    }

    /** Encode only after resolvePath validation, keeping separators and RFC 3986 unreserved bytes. */
    private fun indexLink(relative: String): String = buildString {
        for (byte in relative.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 255
            if (value in 65..90 || value in 97..122 || value in 48..57 || value.toChar() in "-._~/") append(value.toChar())
            else append('%').append("%02X".format(value))
        }
    }

    private fun emptyState() = buildJsonObject {
        put("schemaVersion", 1); put("events", JsonArray(emptyList())); put("tasks", JsonArray(emptyList()))
        put("proposals", JsonArray(emptyList())); put("chatPlans", JsonArray(emptyList())); put("chatStatus", "idle"); put("error", "")
    }

    private fun readState(): JsonObject = try {
        val original = Json.parseToJsonElement(decodeUtf8(atomicRead(stateFile, MAX_STATE_BYTES))).jsonObject
        // Schema 1 predates plans. Supply only a missing array; malformed values remain explicit errors.
        val state = if (original["chatPlans"] == null) original.with("chatPlans", JsonArray(emptyList())) else original
        validateState(state)
        state
    } catch (e: Exception) {
        if (e is StoreException && e.code == "STATE_CORRUPT") throw e
        throw StoreException("STATE_CORRUPT", "State is unreadable; original and state.recovery.json are preserved. Restore a verified backup before retrying", e)
    }

    private fun validateState(state: JsonObject) {
        StateValidator.validate(state, ::requireProposalPath) { requireContentSize(it); Unit }
    }

    private fun requireString(value: JsonObject, key: String) {
        require((value[key] as? JsonPrimitive)?.isString == true) { "Expected string field: $key" }
    }

    private fun writeState(state: JsonObject) {
        validateState(state)
        val bytes = state.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_STATE_BYTES) { "State exceeds local storage limit" }
        // A separately atomic, last-known-good copy survives JSON corruption. Never auto-reset.
        if (committedExists(stateFile)) {
            val previous = readState()
            atomicWrite(recoveryFile, previous.toString().toByteArray(Charsets.UTF_8))
        }
        atomicWrite(stateFile, bytes)
    }

    private fun settleTransaction(): JsonObject = recoverFileTransaction(readState())

    private fun changeState(transform: (JsonObject) -> JsonObject) {
        val before = settleTransaction()
        val after = transform(before)
        if (after != before) writeState(after)
    }

    private fun recoverFileTransaction(state: JsonObject): JsonObject {
        val intent = state["fileTransaction"] as? JsonObject ?: return state
        val path = intent.text("path")
        val content = intent.text("content")
        val expected = intent.optionalText("revision")
        val undo = intent.text("action") == "undo"
        val targetExists = !undo || intent.getValue("target_exists").jsonPrimitive.boolean
        val intendedRevision = if (targetExists) hash(requireContentSize(content)) else null
        val file = resolvePath(path)
        val actual = if (committedExists(file)) hash(readMarkdownBytes(path)) else null
        val archiveFile = if (undo && !targetExists) File(archive, intent.text("archive_path")) else null
        archiveFile?.let { checkNoLinks(it) }
        // A missing new document proves completed undo only if its exact bytes are archived.
        val archivedUndo = archiveFile != null && committedExists(archiveFile) && hash(atomicRead(archiveFile, MAX_DOCUMENT_BYTES)) == expected
        if ((actual != intendedRevision && actual != expected) || (undo && !targetExists && actual == null && !archivedUndo)) {
            val pending = JsonObject(state - "fileTransaction")
            writeState(pending)
            throw StoreException("REVISION_CONFLICT", "Document changed during interrupted ${if (undo) "undo" else "apply"}: $path")
        }
        if (actual != intendedRevision) {
            if (targetExists) {
                writeMarkdown(path, content, expected)
            } else {
                // openRead restores any AtomicFile backup before the same-filesystem rename.
                readMarkdownBytes(path)
                ensureDirectory(archiveFile!!.parentFile!!)
                check(!committedExists(archiveFile)) { "Undo archive destination already exists" }
                Files.move(file.toPath(), archiveFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        }
        val completed = updateEntry(JsonObject(state - "fileTransaction"), "proposals", intent.text("proposalId")) {
            if (undo) it.with("status", JsonPrimitive("undone")).with("undone_at", JsonPrimitive(now()))
                .with("undo_revision", intendedRevision?.let { revision -> JsonPrimitive(revision) } ?: JsonNull)
            else it.with("status", JsonPrimitive("applied")).with("applied_revision", JsonPrimitive(intendedRevision!!))
                .with("applied_at", JsonPrimitive(now()))
        }
        writeState(completed)
        return completed
    }

    private fun atomicRead(file: File, limit: Int): ByteArray {
        checkNoLinks(file)
        checkNoLinks(File(file.path + ".bak"))
        checkNoLinks(File(file.path + ".new"))
        return AtomicFile(file).openRead().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > limit) throw StoreException("SIZE_LIMIT", "Local file exceeds its size limit: ${file.name}")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        checkNoLinks(file)
        checkNoLinks(File(file.path + ".bak"))
        checkNoLinks(File(file.path + ".new"))
        ensureDirectory(file.parentFile!!)
        val atomic = AtomicFile(file)
        var output: FileOutputStream? = null
        try {
            output = atomic.startWrite()
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (e: Exception) {
            if (output != null) atomic.failWrite(output)
            throw StoreException("IO_ERROR", "Atomic write failed: ${file.name}", e)
        }
    }

    private fun committedExists(file: File): Boolean {
        checkNoLinks(file)
        val backup = File(file.path + ".bak")
        checkNoLinks(backup)
        return file.isFile || backup.isFile
    }

    private fun updateEntry(state: JsonObject, key: String, id: String, transform: (JsonObject) -> JsonObject): JsonObject {
        findEntry(state, key, id)
        return state.with(key, JsonArray(state.array(key).map { if (it.jsonObject.text("id") == id) transform(it.jsonObject) else it }))
    }

    private fun findEntry(state: JsonObject, key: String, id: String): JsonObject =
        state.array(key).map { it.jsonObject }.singleOrNull { it.text("id") == id }
            ?: throw StoreException("NOT_FOUND", "$key entry not found: $id")

    /** Compare only recorded immutable fields. Legacy records never infer input from current values. */
    private fun checkOperationInput(existing: JsonObject, input: Map<String, String>) {
        if (input.any { (key, value) -> existing[key] != null && existing[key] != JsonPrimitive(value) }) {
            throw StoreException("OPERATION_CONFLICT", "Operation id already has different input")
        }
    }

    private fun appendEvent(events: JsonArray, type: String, content: String, operationId: String, attachments: JsonArray = JsonArray(emptyList())): JsonArray {
        if (operationId.isNotEmpty()) {
            events.map { it.jsonObject }.singleOrNull { it.text("operation_id") == operationId }?.let {
                if (it.text("type") != type || it.text("content") != content ||
                    (it["attachments"] as? JsonArray ?: JsonArray(emptyList())) != attachments) {
                    throw StoreException("OPERATION_CONFLICT", "Event operation id already has different input")
                }
                return events
            }
        }
        val event = buildJsonObject {
            put("id", newId()); put("type", type); put("content", content); put("created_at", now()); put("operation_id", operationId)
            if(attachments.isNotEmpty()) put("attachments", attachments)
        }
        return JsonArray(events + event)
    }

    private fun requireEventType(type: String) { require(type in eventTypes) { "Invalid event type: $type" } }
    private fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
    private fun hash(bytes: ByteArray): String = "sha256-" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun newId(): String = UUID.randomUUID().toString()
    private fun now(): String = Instant.now().toString()

    class StoreException(val code: String, message: String, cause: Throwable? = null) : IllegalStateException("$code: $message", cause)

    companion object {
        private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
        private fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
        private fun JsonObject.optionalText(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: error("Expected array: $key")
        private const val TODO_INDEX_PATH = "todo/index.md"
        private const val TODO_INDEX_START = "<!-- pa:todo-index:start -->"
        private const val TODO_INDEX_END = "<!-- pa:todo-index:end -->"
        private const val LEGACY_TODO_INDEX = "# todo\n\nThis directory stores your own Markdown documents.\n"
        private const val MAX_DOCUMENT_BYTES = 256 * 1024
        private const val MAX_STATE_BYTES = 32 * 1024 * 1024
        private val locks = ConcurrentHashMap<String, Any>()
        private val personalDomains = setOf("learning", "life", "projects", "todo", "journal", "inbox", "awards")
        private val contextDomains = setOf("learning", "life", "projects")
        private val taskKinds = setOf("general", "coding", "research")
        private val taskStatuses = setOf("draft", "queued", "running", "completed", "failed", "interrupted", "waiting_computer", "cancelled")
        private val chatStatuses = setOf("idle", "running", "queued", "failed", "interrupted")
        private val eventTypes = setOf("user", "reply", "state", "tool_start", "tool_end", "error")
        private val reservedSegments = setOf("assistant-state", "assistant-archive", "credentials", "credential", "secrets", "secret", "tokens", "token", "tasks", "state.json", "con", "prn", "aux", "nul")

        internal fun openRestoreRehearsal(context: Context, root: File,
            observe: (BlankRestoreTransaction.RecoveryPoint) -> Unit = {}): LocalStore {
            val canonical = root.canonicalFile
            require(canonical == root.absoluteFile && canonical.parentFile == context.cacheDir.canonicalFile &&
                canonical.name.matches(Regex("restore-rehearsal-[a-zA-Z0-9-]+"))) { "Restore rehearsals require a dedicated cache child" }
            return LocalStore(canonical, isolatedRestore = true, observeRestoreRecovery = observe)
        }

        /** Runs in a unique cache directory, never in the production filesDir. No Gradle required. */
        fun selfTest(context: Context): JsonObject {
            val testRoot = File(context.cacheDir, "local-store-self-test-${UUID.randomUUID()}")
            val checks = mutableListOf<String>()
            return try {
                val store = LocalStore(testRoot)
                fun verify(name: String, test: () -> Boolean) { check(test()) { name }; checks.add(name) }
                fun conflict(block: () -> Unit): Boolean = try { block(); false } catch (e: StoreException) { e.code == "REVISION_CONFLICT" }
                verify("initial facts empty") { store.snapshot().array("events").isEmpty() && store.snapshot().array("todos").isEmpty() }
                val first = store.saveFile("learning/test.md", "hello", null)
                verify("create-only CAS") { conflict { store.saveFile("learning/test.md", "overwrite", null) } }
                val second = store.saveFile("learning/test.md", "updated", first.text("revision"))
                verify("stale CAS") { conflict { store.saveFile("learning/test.md", "stale", first.text("revision")) } }
                verify("path validation") { listOf("../escape.md", "/absolute.md", "learning/../x.md", "learning/secrets/x.md", "learning\\x.md").all { path ->
                    try { store.readFile(path); false } catch (_: IllegalArgumentException) { true }
                } }
                verify("UTF-8 byte limit") { try { store.saveFile("life/large.md", "界".repeat(90000), null); false } catch (_: IllegalArgumentException) { true } }
                val todo = store.addTodo("Read a book", "2030-01-01")
                store.setTodoDone(todo, true)
                verify("todo Markdown status") { store.snapshot().array("todos").single().jsonObject.text("status") == "done" }
                val todoPath = store.snapshot().array("todos").single().jsonObject.text("path")
                val todoDoc = store.readFile(todoPath)
                store.saveFile(todoPath, todoDoc.text("content").replace("Read a book", "User edited"), todoDoc.text("revision"))
                verify("todo user edits") { store.snapshot().array("todos").single().jsonObject.text("title") == "User edited" }
                val proposal = store.addProposal("learning/test.md", "proposed", first.text("revision"), "test-source")
                verify("proposal conflict pending") { conflict { store.resolveProposal(proposal, true) } && store.snapshot().array("proposals").single().jsonObject.text("status") == "pending" }
                store.resolveProposal(proposal, false)
                val validProposal = store.addProposal("learning/test.md", "accepted", second.text("revision"), "test-source")
                store.resolveProposal(validProposal, true)
                verify("proposal apply and source") { store.readFile("learning/test.md").text("content") == "accepted" && store.snapshot().array("proposals").last().jsonObject.text("source") == "test-source" }
                val memoryBefore = store.saveFile("life/memory-test.md", "# Facts\r\n\r\nExisting fact.\r\n", null)
                val memory = store.applyExplicitMemory("life/memory-test.md", "New fact.", memoryBefore.text("revision"), "chat-1", "memory-1")
                val memoryApplied = store.readFile("life/memory-test.md")
                verify("explicit memory append preserves existing bytes") {
                    memoryApplied.text("content").startsWith(memoryBefore.text("content")) && memoryApplied.text("content").contains("New fact.")
                }
                verify("explicit memory operation idempotent across instances") {
                    LocalStore(testRoot).applyExplicitMemory("life/memory-test.md", "New fact.", memoryBefore.text("revision"), "chat-1", "memory-1") == memory &&
                        store.readFile("life/memory-test.md") == memoryApplied
                }
                verify("explicit memory operation rejects changed input") {
                    try { store.applyExplicitMemory("life/memory-test.md", "Different fact.", null, "chat-1", "memory-1"); false }
                    catch (e: StoreException) { e.code == "OPERATION_CONFLICT" }
                }
                verify("explicit memory stale CAS does not add proposal") {
                    val count = store.snapshot().array("proposals").size
                    conflict { store.applyExplicitMemory("life/memory-test.md", "Stale fact.", memoryBefore.text("revision"), "chat-1", "memory-stale") } &&
                        store.snapshot().array("proposals").size == count
                }
                val duplicate = store.applyExplicitMemory("life/memory-test.md", "New fact.\n\nNew fact.", memoryApplied.text("revision"), "chat-2", "memory-1")
                verify("explicit memory exact blocks deduplicated and source scoped") {
                    duplicate != memory && store.readFile("life/memory-test.md") == memoryApplied &&
                        store.findEntry(store.snapshot(), "proposals", memory).text("undo_status") == "available"
                }
                store.undoMemory(duplicate)
                store.undoMemory(memory)
                store.undoMemory(memory)
                verify("memory undo restores before image and history") {
                    val historical = store.findEntry(store.snapshot(), "proposals", memory)
                    store.readFile("life/memory-test.md") == memoryBefore && historical.text("status") == "undone" &&
                        historical.text("before_content") == memoryBefore.text("content") && !historical.getValue("can_undo").jsonPrimitive.boolean
                }
                verify("undone operation retry does not reapply") {
                    store.applyExplicitMemory("life/memory-test.md", "New fact.", null, "chat-1", "memory-1") == memory &&
                        store.readFile("life/memory-test.md") == memoryBefore
                }
                val editedMemory = store.applyExplicitMemory("life/memory-test.md", "Another fact.", memoryBefore.text("revision"), "chat-3", "memory-2")
                val editBase = store.readFile("life/memory-test.md")
                val userEdit = store.saveFile("life/memory-test.md", "User corrected facts.", editBase.text("revision"))
                verify("memory undo conflict protects subsequent edit") {
                    conflict { store.undoMemory(editedMemory) } && store.readFile("life/memory-test.md") == userEdit &&
                        store.findEntry(store.snapshot(), "proposals", editedMemory).text("undo_status") == "conflict"
                }
                val newMemory = store.applyExplicitMemory("life/new-memory-test.md", "Created fact.", null, "chat-4", "memory-3")
                store.undoMemory(newMemory)
                verify("new memory undo restores absence and archives") {
                    store.listFiles().none { it.text("path") == "life/new-memory-test.md" } &&
                        File(store.archive, store.undoArchivePath(newMemory, "life/new-memory-test.md")).isFile
                }
                val reminderTodo = store.addTodo("Class", "2030-01-02T09:00", "chat-5", "todo-1", "pending_time")
                store.updateTodoReminder(reminderTodo, "10 minutes before")
                verify("todo source operation and reminder persisted") {
                    val saved = LocalStore(testRoot).snapshot().array("todos").map { it.jsonObject }.single { it.text("id") == reminderTodo }
                    saved.text("source") == "chat-5" && saved.text("operation_id") == "todo-1" && saved.text("due") == "2030-01-02T09:00" &&
                        saved.text("reminder_status") == "not_scheduled" && saved.text("reminder_text") == "10 minutes before" &&
                        store.addTodo("Class", "2030-01-02T09:00", "chat-5", "todo-1", "pending_time") == reminderTodo
                }
                verify("legacy proposal applies with undo history") {
                    val legacyHistory = store.findEntry(store.snapshot(), "proposals", validProposal)
                    legacyHistory.text("before_content") == "updated" && legacyHistory.text("undo_status") == "available"
                }
                val applyRecoverId = store.addProposal("life/apply-recovery.md", "Recovered apply.", null, "recovery-test")
                val applyRecoverIntent = buildJsonObject {
                    put("proposalId", applyRecoverId); put("path", "life/apply-recovery.md")
                    put("content", "Recovered apply."); put("revision", JsonNull)
                }
                var applyPrepared = store.updateEntry(store.readState(), "proposals", applyRecoverId) {
                    it.with("before_exists", JsonPrimitive(false)).with("before_content", JsonPrimitive(""))
                }.with("fileTransaction", applyRecoverIntent)
                store.writeState(applyPrepared)
                verify("apply transaction resumes before Markdown write") {
                    store.findEntry(LocalStore(testRoot).snapshot(), "proposals", applyRecoverId).text("status") == "applied" &&
                        store.readFile("life/apply-recovery.md").text("content") == "Recovered apply."
                }
                applyPrepared = store.updateEntry(store.readState(), "proposals", applyRecoverId) { it.with("status", JsonPrimitive("pending")) }
                    .with("fileTransaction", applyRecoverIntent)
                store.writeState(applyPrepared)
                verify("apply transaction resumes after Markdown write") {
                    store.findEntry(LocalStore(testRoot).snapshot(), "proposals", applyRecoverId).text("status") == "applied"
                }
                // Exercise the undo write-ahead boundary before/after both restore and archive.
                val restoreId = store.applyExplicitMemory("life/memory-test.md", "Restore recovery.", userEdit.text("revision"), "chat-restore", "restore-1")
                val restoreProposal = store.findEntry(store.readState(), "proposals", restoreId)
                val restoreIntent = buildJsonObject {
                    put("action", "undo"); put("proposalId", restoreId); put("path", "life/memory-test.md")
                    put("revision", restoreProposal.text("applied_revision")); put("content", userEdit.text("content")); put("target_exists", true)
                }
                store.writeState(store.readState().with("fileTransaction", restoreIntent))
                verify("undo transaction resumes before restoring existing content") {
                    store.findEntry(LocalStore(testRoot).snapshot(), "proposals", restoreId).text("status") == "undone" &&
                        store.readFile("life/memory-test.md") == userEdit
                }
                val restorePrepared = store.updateEntry(store.readState(), "proposals", restoreId) { it.with("status", JsonPrimitive("applied")) }
                    .with("fileTransaction", restoreIntent)
                store.writeState(restorePrepared)
                verify("undo transaction resumes after restoring existing content") {
                    store.findEntry(LocalStore(testRoot).snapshot(), "proposals", restoreId).text("status") == "undone"
                }
                val recoverId = store.applyExplicitMemory("life/recovery-memory.md", "Recovery fact.", null, "chat-6", "memory-4")
                val recoverProposal = store.findEntry(store.readState(), "proposals", recoverId)
                val undoIntent = buildJsonObject {
                    put("action", "undo"); put("proposalId", recoverId); put("path", "life/recovery-memory.md")
                    put("revision", recoverProposal.text("applied_revision")); put("content", ""); put("target_exists", false)
                    put("archive_path", store.undoArchivePath(recoverId, "life/recovery-memory.md"))
                }
                val undoPrepared = store.readState().with("fileTransaction", undoIntent)
                store.writeState(undoPrepared)
                val undoArchive = File(store.archive, undoIntent.text("archive_path"))
                store.ensureDirectory(undoArchive.parentFile!!)
                Files.move(store.resolvePath("life/recovery-memory.md").toPath(), undoArchive.toPath(), StandardCopyOption.ATOMIC_MOVE)
                verify("undo transaction resumes after archive rename") {
                    store.findEntry(LocalStore(testRoot).snapshot(), "proposals", recoverId).text("status") == "undone"
                }
                val interruptedId = store.applyExplicitMemory("life/memory-test.md", "Interrupted fact.", userEdit.text("revision"), "chat-interrupt", "interrupt-1")
                val interruptedProposal = store.findEntry(store.readState(), "proposals", interruptedId)
                val interruptedIntent = buildJsonObject {
                    put("action", "undo"); put("proposalId", interruptedId); put("path", "life/memory-test.md")
                    put("revision", interruptedProposal.text("applied_revision")); put("content", userEdit.text("content")); put("target_exists", true)
                }
                store.writeState(store.readState().with("fileTransaction", interruptedIntent))
                // Simulate a separate editor changing Markdown after the intent was persisted.
                store.writeMarkdown("life/memory-test.md", "External edit during undo.", interruptedProposal.text("applied_revision"))
                verify("interrupted undo conflict preserves external edit") {
                    conflict { store.snapshot() } && store.readFile("life/memory-test.md").text("content") == "External edit during undo." &&
                        store.findEntry(store.snapshot(), "proposals", interruptedId).text("undo_status") == "conflict"
                }
                val task = store.createTask("Task", "Private task prompt", "general", "life", "running")
                val queued = store.createTask("Queued", "Keep queued", "coding", "projects", "queued")
                store.appendTaskEvent(task, "reply", "task-only")
                store.appendChat("user", "chat-only")
                store.setChatStatus("running")
                store.recoverInterrupted()
                val snap = store.snapshot()
                verify("history isolation") { snap.array("events").size == 1 && snap.array("tasks").first().jsonObject.array("events").size == 1 }
                verify("interruption recovery") { snap.text("chatStatus") == "interrupted" && store.findEntry(snap, "tasks", task).text("status") == "interrupted" && store.findEntry(snap, "tasks", queued).text("status") == "interrupted" }
                verify("domain context isolated") { !store.contextFor("learning").contains("task-only") && store.contextFor("learning").length <= 6000 }
                val other = LocalStore(testRoot)
                val threadErrors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
                val threads = (1..4).map { worker -> Thread {
                    try { repeat(5) { other.appendChat("state", "worker-$worker-$it") } }
                    catch (e: Throwable) { threadErrors.add(e) }
                }.also { it.start() } }
                threads.forEach { it.join() }
                verify("same-root concurrent transactions") { threadErrors.isEmpty() && store.snapshot().array("events").size == 21 }
                val deletion = store.readFile("learning/test.md")
                store.deleteFile("learning/test.md", deletion.text("revision"))
                verify("soft archive") { store.listFiles().none { it.text("path") == "learning/test.md" } && File(testRoot, "assistant-archive").walkTopDown().any { it.isFile && it.name == "test.md" } }
                verify("export whitelist") { store.exportFiles().all { it.first.startsWith("personal/") || it.first == "assistant-state/state.json" } }
                // Retry fixtures use their own root so event/task counts above remain independent.
                val retryRoot = File(testRoot, "retry-fixture")
                val retryStore = LocalStore(retryRoot)
                var retryOther = LocalStore(retryRoot)
                fun operationConflict(block: () -> Unit): Boolean = try { block(); false }
                    catch (e: StoreException) { e.code == "OPERATION_CONFLICT" }
                val retryTask = retryStore.createTask("Original", "Original prompt", "general", "life", "queued", "retry-source", "task-op")
                verify("task retry across instances retains one id") {
                    retryOther.createTask("Original", "Original prompt", "general", "life", "draft", "retry-source", "task-op") == retryTask &&
                        retryOther.snapshot().array("tasks").size == 1
                }
                verify("task immutable input conflicts on each field") {
                    operationConflict { retryOther.createTask("Changed", "Original prompt", "general", "life", source = "retry-source", operationId = "task-op") } &&
                        operationConflict { retryOther.createTask("Original", "Changed", "general", "life", source = "retry-source", operationId = "task-op") } &&
                        operationConflict { retryOther.createTask("Original", "Original prompt", "coding", "life", source = "retry-source", operationId = "task-op") } &&
                        operationConflict { retryOther.createTask("Original", "Original prompt", "general", "projects", source = "retry-source", operationId = "task-op") }
                }
                retryStore.updateTask(retryTask, "completed", "Final result", "Preserved diagnostic")
                retryStore.changeState { state -> retryStore.updateEntry(state, "tasks", retryTask) {
                    it.with("title", JsonPrimitive("User title")).with("prompt", JsonPrimitive("User prompt"))
                } }
                val completedTask = retryStore.findEntry(retryStore.snapshot(), "tasks", retryTask)
                verify("completed task retry preserves result status and user edits") {
                    retryOther.createTask("Original", "Original prompt", "general", "life", "queued", "retry-source", "task-op") == retryTask &&
                        retryStore.findEntry(retryStore.snapshot(), "tasks", retryTask) == completedTask
                }
                verify("task operation is source scoped and empty id creates each time") {
                    retryStore.createTask("Original", "Original prompt", "general", "life", source = "other-source", operationId = "task-op") != retryTask &&
                        retryStore.createTask("No id", "Prompt", "general", "life") != retryStore.createTask("No id", "Prompt", "general", "life")
                }
                val retryProposal = retryStore.addProposal("life/retry.md", "Original proposal", null, "retry-source", "proposal-op")
                verify("proposal retry across instances retains pending entry") {
                    retryOther.addProposal("life/retry.md", "Original proposal", null, "retry-source", "proposal-op") == retryProposal &&
                        retryOther.snapshot().array("proposals").size == 1
                }
                verify("proposal path content and nullable revision are immutable") {
                    operationConflict { retryOther.addProposal("life/other.md", "Original proposal", null, "retry-source", "proposal-op") } &&
                        operationConflict { retryOther.addProposal("life/retry.md", "Changed", null, "retry-source", "proposal-op") } &&
                        operationConflict { retryOther.addProposal("life/retry.md", "Original proposal", "", "retry-source", "proposal-op") }
                }
                retryStore.resolveProposal(retryProposal, true)
                val appliedProposal = retryStore.findEntry(retryStore.snapshot(), "proposals", retryProposal)
                verify("accepted proposal retry preserves state and before image") {
                    retryOther.addProposal("life/retry.md", "Original proposal", null, "retry-source", "proposal-op") == retryProposal &&
                        retryStore.findEntry(retryStore.snapshot(), "proposals", retryProposal) == appliedProposal
                }
                retryStore.undoMemory(retryProposal)
                verify("undone proposal retry does not reapply") {
                    retryOther.addProposal("life/retry.md", "Original proposal", null, "retry-source", "proposal-op") == retryProposal &&
                        retryStore.findEntry(retryStore.snapshot(), "proposals", retryProposal).text("status") == "undone" &&
                        retryStore.listFiles().none { it.text("path") == "life/retry.md" }
                }
                val rejectedProposal = retryStore.addProposal("life/rejected.md", "Rejected input", null, "retry-source", "rejected-op")
                retryStore.resolveProposal(rejectedProposal, false)
                verify("rejected proposal retry does not reopen") {
                    retryOther.addProposal("life/rejected.md", "Rejected input", null, "retry-source", "rejected-op") == rejectedProposal &&
                        retryStore.findEntry(retryStore.snapshot(), "proposals", rejectedProposal).text("status") == "rejected"
                }
                val appendProposal = retryStore.applyExplicitMemory("life/append.md", "Append input", null, "retry-source", "append-op")
                verify("proposal and explicit append modes never cross reuse ids") {
                    operationConflict { retryOther.applyExplicitMemory("life/rejected.md", "Rejected input", null, "retry-source", "rejected-op") } &&
                        operationConflict { retryOther.addProposal("life/append.md", "Append input", null, "retry-source", "append-op") } &&
                        retryStore.findEntry(retryStore.snapshot(), "proposals", appendProposal).text("memory_mode") == "append"
                }
                retryStore.appendChat("reply", "Chat output", "event-op")
                retryStore.appendTaskEvent(retryTask, "state", "Task output", "event-op")
                val eventSnapshot = retryStore.snapshot()
                retryOther.appendChat("reply", "Chat output", "event-op")
                retryOther.appendTaskEvent(retryTask, "state", "Task output", "event-op")
                verify("event retries are scoped to chat or target task stream") {
                    retryStore.snapshot() == eventSnapshot &&
                        retryStore.findEntry(eventSnapshot, "tasks", retryTask).array("events").size == 1 && eventSnapshot.array("events").size == 1
                }
                verify("chat and task event type or content changes conflict") {
                    operationConflict { retryOther.appendChat("state", "Chat output", "event-op") } &&
                        operationConflict { retryOther.appendChat("reply", "Changed", "event-op") } &&
                        operationConflict { retryOther.appendTaskEvent(retryTask, "reply", "Task output", "event-op") } &&
                        operationConflict { retryOther.appendTaskEvent(retryTask, "state", "Changed", "event-op") }
                }
                val retryTodo = retryStore.addTodo("Todo input", "Tomorrow", "retry-source", "todo-op", "pending_time")
                retryStore.setTodoDone(retryTodo, true)
                retryStore.updateTodoReminder(retryTodo, "10 minutes before")
                val retryTodoPath = "todo/active/$retryTodo.md"
                val retryTodoDoc = retryStore.readFile(retryTodoPath)
                retryStore.saveFile(retryTodoPath, retryTodoDoc.text("content").replace("\ntitle: \"Todo input\"", "\ntitle: \"User title\"")
                    .replace("\ndue: \"Tomorrow\"", "\ndue: \"User due\""), retryTodoDoc.text("revision"))
                val editedTodo = retryStore.readFile(retryTodoPath)
                verify("todo retry compares original input and preserves later edits") {
                    retryOther.addTodo("Todo input", "Tomorrow", "retry-source", "todo-op", "pending_time") == retryTodo &&
                        retryStore.readFile(retryTodoPath) == editedTodo
                }
                verify("todo title due and raw reminder inputs conflict") {
                    operationConflict { retryOther.addTodo("Changed", "Tomorrow", "retry-source", "todo-op", "pending_time") } &&
                        operationConflict { retryOther.addTodo("Todo input", "Changed", "retry-source", "todo-op", "pending_time") } &&
                        operationConflict { retryOther.addTodo("Todo input", "Tomorrow", "retry-source", "todo-op", "not_scheduled") } &&
                        operationConflict { retryOther.addTodo("Todo input", "Tomorrow", "retry-source", "todo-op", "pending_time", "Changed") }
                }
                val legacyTodo = retryStore.addTodo("Legacy input", "Original due", "legacy-source", "legacy-op")
                val legacyPath = "todo/active/$legacyTodo.md"
                val legacyDoc = retryStore.readFile(legacyPath)
                retryStore.saveFile(legacyPath, legacyDoc.text("content").split('\n').filterNot { it.startsWith("input_") }.joinToString("\n"), legacyDoc.text("revision"))
                verify("legacy todo retry never infers immutable input from edited fields") {
                    retryOther.addTodo("Unknown original", "Unknown due", "legacy-source", "legacy-op", "pending_time") == legacyTodo
                }
                val planPayload = buildJsonObject {
                    put("response", buildJsonObject { put("reply", "Raw response"); put("tasks", JsonArray(emptyList())) })
                    put("memoryDocuments", buildJsonObject { put("profile.md", "Personal fixture snapshot") })
                }
                val pendingPlan = retryStore.saveChatPlan("plan-op", planPayload)
                retryOther = LocalStore(retryRoot)
                verify("chat plan save retry and restart retain opaque payload") {
                    retryOther.getChatPlan("plan-op") == pendingPlan && retryOther.saveChatPlan("plan-op", planPayload) == pendingPlan &&
                        retryOther.snapshot().array("chatPlans").size == 1 && retryOther.getChatPlan("missing") == null
                }
                verify("chat plan changed payload conflicts") {
                    operationConflict { retryOther.saveChatPlan("plan-op", buildJsonObject { put("response", "Changed") }) }
                }
                retryStore.setChatStatus("failed", "Old failure")
                retryOther.completeChatPlan("plan-op")
                val completedPlan = retryStore.getChatPlan("plan-op")
                retryOther = LocalStore(retryRoot)
                retryOther.completeChatPlan("plan-op")
                verify("chat plan completion is atomic idempotent and retained after restart") {
                    val state = retryOther.snapshot()
                    completedPlan?.text("status") == "completed" && retryOther.getChatPlan("plan-op") == completedPlan &&
                        retryOther.saveChatPlan("plan-op", planPayload) == completedPlan && state.text("chatStatus") == "idle" && state.text("error").isEmpty()
                }
                verify("completing absent chat plan explicitly errors without changing state") {
                    val before = retryStore.snapshot()
                    val missing = try { retryStore.completeChatPlan("missing"); false } catch (e: StoreException) { e.code == "NOT_FOUND" }
                    missing && retryStore.snapshot() == before
                }
                val pendingRecovery = retryStore.saveChatPlan("pending-recovery", planPayload)
                val queuedRecovery = retryStore.createTask("Queued", "Queued prompt", "general", "life", "queued")
                val runningRecovery = retryStore.createTask("Running", "Running prompt", "general", "life", "running")
                retryStore.setChatStatus("running")
                retryOther = LocalStore(retryRoot)
                retryOther.recoverInterrupted()
                verify("restart interrupts queued running and chat without replaying plans") {
                    val state = retryOther.snapshot()
                    state.text("chatStatus") == "interrupted" && retryOther.findEntry(state, "tasks", queuedRecovery).text("status") == "interrupted" &&
                        retryOther.findEntry(state, "tasks", runningRecovery).text("status") == "interrupted" &&
                        retryOther.getChatPlan("pending-recovery") == pendingRecovery && retryOther.getChatPlan("plan-op") == completedPlan
                }
                val raceIds = java.util.Collections.synchronizedList(mutableListOf<String>())
                val raceErrors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
                val retryThreads = (1..4).map { Thread {
                    try {
                        val instance = LocalStore(retryRoot)
                        raceIds.add(instance.createTask("Race", "Race prompt", "general", "life", source = "race", operationId = "race-op"))
                        instance.appendChat("state", "Race event", "race-op")
                        instance.saveChatPlan("race-op", planPayload)
                    } catch (e: Throwable) { raceErrors.add(e) }
                }.also { it.start() } }
                retryThreads.forEach { it.join() }
                verify("cross instance concurrent retries commit each operation once") {
                    val state = retryStore.snapshot()
                    raceErrors.isEmpty() && raceIds.size == 4 && raceIds.toSet().size == 1 &&
                        state.array("events").count { it.jsonObject.text("operation_id") == "race-op" } == 1 &&
                        state.array("chatPlans").count { it.jsonObject.text("operation_id") == "race-op" } == 1
                }
                val exportedRetry = Json.parseToJsonElement(retryStore.decodeUtf8(retryStore.exportFiles().single { it.first == "assistant-state/state.json" }.second)).jsonObject
                verify("chat plans travel with existing state backup including personal snapshots") {
                    exportedRetry.array("chatPlans") == retryStore.snapshot().array("chatPlans") && exportedRetry.toString().contains("Personal fixture snapshot")
                }
                // Old schema 1 has no plans. Loading supplies an empty view, not a destructive reset.
                val legacyState = JsonObject(retryStore.readState() - "chatPlans")
                retryStore.atomicWrite(retryStore.stateFile, legacyState.toString().toByteArray(Charsets.UTF_8))
                verify("legacy state without chat plans retains other data") {
                    val loaded = LocalStore(retryRoot).snapshot()
                    loaded.array("chatPlans").isEmpty() && loaded.array("tasks") == legacyState.array("tasks") && loaded.array("events") == legacyState.array("events")
                }
                locks.remove(retryRoot.canonicalPath)
                // A separate root keeps todo-index fixtures independent of legacy test counts.
                val indexRoot = File(testRoot, "todo-index-fixture")
                var indexStore = LocalStore(indexRoot)
                fun indexContent() = indexStore.readFile(TODO_INDEX_PATH).text("content")
                fun rawIndex(content: String) {
                    val current = indexStore.readDocument(TODO_INDEX_PATH)
                    indexStore.writeMarkdown(TODO_INDEX_PATH, content, current.text("revision"))
                }
                fun markerError(block: () -> Unit): Boolean = try { block(); false }
                    catch (e: StoreException) { e.code == "TODO_INDEX_MARKERS_INVALID" }
                rawIndex(LEGACY_TODO_INDEX)
                indexStore = LocalStore(indexRoot)
                verify("todo index exact legacy template migrates on init") {
                    indexContent().startsWith(TODO_INDEX_START) && indexContent().contains("# 待办 Wiki 索引") &&
                        !indexContent().contains("This directory") && indexContent().contains("## 按添加日期") &&
                        indexContent().contains("## 按截止日期") && indexContent().contains("## 按完成日期")
                }
                val customNotes = "# 我的目录\r\n\r\n保留笔记  \r\nThis directory stores your own Markdown documents."
                rawIndex(customNotes)
                verify("todo index custom legacy bytes preserved and block appended") {
                    indexContent().startsWith(customNotes + "\n\n" + TODO_INDEX_START)
                }
                val prefixNotes = "目录前笔记\r\n  \r\n"
                val suffixNotes = "\r\n\r\n末尾笔记  \r\n"
                rawIndex(prefixNotes + indexStore.todoIndexBlock(emptyList()) + suffixNotes)
                val indexTodo = indexStore.addTodo("索引事项", "明天9点", "test-index", "index-op", "pending_time")
                verify("todo index add refreshes on index read and preserves outside bytes") {
                    val content = indexContent()
                    content.startsWith(prefixNotes + TODO_INDEX_START) && content.endsWith(TODO_INDEX_END + suffixNotes) &&
                        content.contains("[[active/$indexTodo.md|索引事项]]") && content.contains("截止：明天9点") &&
                        content.contains("待补充提前量或时间")
                }
                val indexFile = indexStore.resolvePath(TODO_INDEX_PATH)
                val stableBytes = indexStore.readMarkdownBytes(TODO_INDEX_PATH)
                check(indexFile.setLastModified(1234567890000L))
                val stableTime = indexFile.lastModified()
                verify("todo index repeated rebuild keeps bytes revision and modification time") {
                    val before = indexStore.readDocument(TODO_INDEX_PATH)
                    val rebuilt = indexStore.rebuildTodoIndex()
                    !rebuilt.getValue("changed").jsonPrimitive.boolean && rebuilt.text("revision") == before.text("revision") &&
                        indexStore.readMarkdownBytes(TODO_INDEX_PATH).contentEquals(stableBytes) && indexFile.lastModified() == stableTime
                }
                val indexTodoPath = "todo/active/$indexTodo.md"
                val indexTodoDoc = indexStore.readFile(indexTodoPath)
                indexStore.saveFile(indexTodoPath, indexTodoDoc.text("content").replace("索引事项", "修改事项").replace("明天9点", "后天10点"), indexTodoDoc.text("revision"))
                verify("todo index edit refreshes on snapshot") {
                    indexStore.snapshot()
                    val content = indexStore.readDocument(TODO_INDEX_PATH).text("content")
                    content.contains("修改事项") && content.contains("后天10点") && !content.contains("索引事项")
                }
                indexStore.setTodoDone(indexTodo, true)
                verify("todo index completion groups without moving original") {
                    indexStore.listFiles()
                    val content = indexStore.readDocument(TODO_INDEX_PATH).text("content")
                    content.substringAfter("## 按完成日期").contains("修改事项") &&
                        content.substringAfter("## 当前待办").substringBefore("## 按添加日期").contains("今日完成") &&
                        indexStore.resolvePath(indexTodoPath).isFile
                }
                indexStore.setTodoDone(indexTodo, false)
                verify("todo index undo completion refreshes on export") {
                    val exported = indexStore.decodeUtf8(indexStore.exportFiles().single { it.first == "personal/$TODO_INDEX_PATH" }.second)
                    exported.substringAfter("## 当前待办").substringBefore("## 按添加日期").contains("修改事项") &&
                        !exported.substringAfter("## 按完成日期").contains("修改事项")
                }
                indexStore.updateTodoReminder(indexTodo, "提前10分钟")
                indexStore = LocalStore(indexRoot)
                verify("todo index reminder and restart reflect original requirements") {
                    indexContent().contains("提醒：提前10分钟")
                }
                val safePath = "todo/active/my task(笔记)#1.md"
                val escapedTitle = "[标题](javascript:alert(1))\n# 假分组\r\n<script>& `代码`"
                val externalTodo = "---\nid: \"../untrusted-id\"\ntitle: ${JsonPrimitive(escapedTitle)}\nstatus: pending\n" +
                    "due: ${JsonPrimitive("时间\n[伪链接]")}\nreminder_status: not_scheduled\nreminder_text: ${JsonPrimitive("提醒\n<script>")}\n---\n"
                // Simulate a safe external editor, bypassing all public store write surfaces.
                indexStore.atomicWrite(indexStore.resolvePath(safePath), externalTodo.toByteArray(Charsets.UTF_8))
                verify("todo index external edit uses actual safe filename and escapes Markdown HTML newlines") {
                    val content = indexContent()
                    content.contains("active/my%20task%28%E7%AC%94%E8%AE%B0%29%231.md") &&
                        !content.contains("active/../untrusted-id") && !content.contains("<script>") &&
                        !content.contains("[标题]") && !content.contains("\n# 假分组") &&
                        content.contains("&#91;标题&#93;") && content.contains("提醒 &#60;script&#62;")
                }
                indexStore.atomicWrite(indexStore.resolvePath(safePath), externalTodo.replace("时间\\n[伪链接]", "外部修订时间").toByteArray(Charsets.UTF_8))
                verify("todo index existing external edit refreshes on listing") {
                    indexStore.listFiles()
                    indexStore.readDocument(TODO_INDEX_PATH).text("content").contains("外部修订时间")
                }
                rawIndex(indexContent().replace("# 待办 Wiki 索引", "# 外部修改生成块"))
                verify("todo index rebuild discards externally edited generated content") {
                    indexStore.rebuildTodoIndex().text("content").contains("# 待办 Wiki 索引") && !indexContent().contains("外部修改生成块")
                }
                val savedIndex = indexStore.readFile(TODO_INDEX_PATH)
                val editedIndex = savedIndex.text("content").replace("# 待办 Wiki 索引", "# 用户篡改生成内容") + "用户新增笔记\r\n"
                val indexSaved = indexStore.saveFile(TODO_INDEX_PATH, editedIndex, savedIndex.text("revision"))
                verify("todo index save CAS preserves notes but restores generated facts") {
                    indexSaved.text("content").contains("# 待办 Wiki 索引") && !indexSaved.text("content").contains("用户篡改生成内容") &&
                        indexSaved.text("content").endsWith(suffixNotes + "用户新增笔记\r\n") &&
                        conflict { indexStore.saveFile(TODO_INDEX_PATH, "覆盖旧版本", savedIndex.text("revision")) } &&
                        conflict { indexStore.saveFile(TODO_INDEX_PATH, "create-only", null) }
                }
                val beforeExternalNotes = indexStore.readDocument(TODO_INDEX_PATH)
                rawIndex(beforeExternalNotes.text("content") + "外部新增笔记")
                verify("todo index stale CAS protects external notes") {
                    conflict { indexStore.saveFile(TODO_INDEX_PATH, "stale notes", beforeExternalNotes.text("revision")) } &&
                        indexContent().endsWith("外部新增笔记")
                }
                val goodIndex = indexContent()
                val badMarkers = listOf(
                    "用户文字\n$TODO_INDEX_START\n未结束",
                    "用户文字\n$TODO_INDEX_END\n孤立结束",
                    "$TODO_INDEX_END\n用户文字\n$TODO_INDEX_START",
                    "$TODO_INDEX_START\n$TODO_INDEX_START\n用户文字\n$TODO_INDEX_END",
                    "用户文字 $TODO_INDEX_START\n用户文字\n$TODO_INDEX_END",
                    "用户文字\n<!-- pa:todo-index:star -->\n坏标记"
                )
                verify("todo index broken markers explicitly fail without deleting notes") {
                    badMarkers.all { broken ->
                        rawIndex(broken)
                        markerError { indexStore.rebuildTodoIndex() } && markerError { indexStore.readFile(TODO_INDEX_PATH) } &&
                            markerError { LocalStore(indexRoot) } && indexStore.readDocument(TODO_INDEX_PATH).text("content") == broken
                    }
                }
                verify("todo index lazy refresh failure never misreports primary todo writes") {
                    val primaryTodo = indexStore.addTodo("主写独立成功")
                    indexStore.setTodoDone(primaryTodo, true)
                    indexStore.updateTodoReminder(primaryTodo, "五分钟前")
                    val primaryDoc = indexStore.readDocument("todo/active/$primaryTodo.md")
                    val written = primaryDoc.text("content").contains("status: done") && primaryDoc.text("content").contains("五分钟前")
                    indexStore.deleteFile("todo/active/$primaryTodo.md", primaryDoc.text("revision"))
                    written && indexStore.readDocument(TODO_INDEX_PATH).text("content") == badMarkers.last()
                }
                rawIndex(goodIndex)
                verify("todo index malformed user save keeps committed content") {
                    val current = indexStore.readDocument(TODO_INDEX_PATH)
                    markerError { indexStore.saveFile(TODO_INDEX_PATH, badMarkers.first(), current.text("revision")) } &&
                        indexStore.readDocument(TODO_INDEX_PATH) == current
                }
                val archiveTodo = indexStore.readFile(indexTodoPath)
                indexStore.deleteFile(indexTodoPath, archiveTodo.text("revision"))
                verify("todo index archive removes link and preserves notes") {
                    val content = indexContent()
                    !content.contains("active/$indexTodo.md") && content.startsWith(prefixNotes) && content.endsWith("外部新增笔记")
                }
                val deletedIndex = indexStore.readFile(TODO_INDEX_PATH)
                indexStore.deleteFile(TODO_INDEX_PATH, deletedIndex.text("revision"))
                verify("todo index deleted view rebuilds on read") {
                    indexContent().contains("active/my%20task%28%E7%AC%94%E8%AE%B0%29%231.md")
                }
                val contextIndex = indexStore.readFile("learning/index.md")
                indexStore.saveFile("learning/index.md", "INDEX_NOT_A_MODEL_FACT", contextIndex.text("revision"))
                verify("todo index and domain navigation excluded from model facts") {
                    !indexStore.contextFor("learning").contains("INDEX_NOT_A_MODEL_FACT") &&
                        listOf("learning", "life", "projects").none { indexStore.contextFor(it).contains("待办 Wiki 索引") || indexStore.contextFor(it).contains("按完成日期") }
                }
                locks.remove(indexRoot.canonicalPath)
                // Corrupt only the isolated fixture; ensure errors never silently reset state.
                store.atomicWrite(store.stateFile, "{broken".toByteArray())
                verify("corruption explicit and recovery retained") { try { store.snapshot(); false } catch (e: StoreException) { e.code == "STATE_CORRUPT" && store.recoveryFile.isFile && store.stateFile.readText() == "{broken" } }
                buildJsonObject { put("ok", true); put("checks", JsonArray(checks.map { JsonPrimitive(it) })) }
            } catch (e: Exception) {
                buildJsonObject { put("ok", false); put("checks", JsonArray(checks.map { JsonPrimitive(it) })); put("error", e.message.orEmpty()) }
            } finally {
                // This root was created above, is unique and lives strictly under cacheDir.
                if (testRoot.canonicalFile.parentFile == context.cacheDir.canonicalFile && testRoot.name.startsWith("local-store-self-test-")) testRoot.deleteRecursively()
                locks.remove(testRoot.canonicalPath)
                locks.remove(File(testRoot, "todo-index-fixture").canonicalPath)
                locks.remove(File(testRoot, "retry-fixture").canonicalPath)
            }
        }
    }
}

/** Convenience entry point for an instrumentation/debug caller, on Dispatchers.IO. */
fun selfTest(context: Context): JsonObject = LocalStore.selfTest(context)
