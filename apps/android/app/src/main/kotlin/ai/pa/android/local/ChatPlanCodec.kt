package ai.pa.android.local

import kotlinx.serialization.json.*

/** Same decoder used for model replies, explicit retry and read-only backup inspection. */
internal object ChatPlanCodec {
    data class TaskSpec(val title: String, val prompt: String, val kind: String, val domain: String)
    data class MemorySpec(val path: String, val content: String, val category: String = "")
    data class TodoSpec(val title: String, val due: String)
    data class TodoActionSpec(val action: String, val target: String, val due: String = "", val newTitle: String = "")
    data class ScheduleSpec(val title: String, val schedule: String, val prompt: String, val domain: String)
    data class AlarmSpec(val hour: Int, val minute: Int, val label: String, val dayOffset: Int = 0)
    data class TimerSpec(val seconds: Int, val label: String)
    data class PcActionSpec(val action: String, val args: JsonObject = JsonObject(emptyMap()), val reason: String = "")
    data class PhoneActionSpec(
        val goal: String,
        val preset: String = "",
        val mode: String = "",
        val args: Map<String, String> = emptyMap(),
    )
    data class Plan(
        val reply: String,
        val tasks: List<TaskSpec> = emptyList(),
        val memories: List<MemorySpec> = emptyList(),
        val todos: List<TodoSpec> = emptyList(),
        val issues: List<String> = emptyList(),
        val schedules: List<ScheduleSpec> = emptyList(),
        val webSearch: String = "",
        val webFetch: String = "",
        val alarms: List<AlarmSpec> = emptyList(),
        val timers: List<TimerSpec> = emptyList(),
        val pcAction: PcActionSpec? = null,
        val todoActions: List<TodoActionSpec> = emptyList(),
        val phoneAction: PhoneActionSpec? = null,
    )

    fun decode(raw: String): Plan {
        val trimmed = raw.trim()
        // Only the complete response, or one complete fenced JSON block. No substring/brace hunting.
        val wholeFence = Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```\\z", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        val candidate = wholeFence?.groupValues?.get(1) ?: trimmed
        val root = runCatching { Json.parseToJsonElement(candidate) as? JsonObject }.getOrNull() ?: throw IllegalArgumentException("MODEL_FORMAT")
        val webSearch = root.text("web_search").trim().replace('\n', ' ').replace('\r', ' ').take(128)
        val webFetch = root.text("web_fetch").trim().replace('\n', ' ').replace('\r', ' ').take(2048)
        val pcActionObj = root["pc_action"] as? JsonObject
        val pcAction = pcActionObj?.let { obj ->
            val act = obj.text("action").trim().take(64)
            if (act.isNotEmpty()) {
                PcActionSpec(
                    action = act,
                    args = (obj["args"] as? JsonObject) ?: JsonObject(emptyMap()),
                    reason = obj.text("reason").trim().take(160),
                )
            } else null
        }
        val phoneActionObj = root["phone_action"] as? JsonObject
        val phoneAction = phoneActionObj?.let { obj ->
            val goal = obj.text("goal").trim().take(400)
            val preset = obj.text("preset").trim().take(60)
            val mode = obj.text("mode").trim().lowercase().take(20)
            val args = (obj["args"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
                val cleanK = k.trim().take(32)
                val cleanV = (v as? JsonPrimitive)?.contentOrNull?.trim()?.take(200)
                if (cleanK.isNotEmpty() && cleanV != null) cleanK to cleanV else null
            }?.toMap().orEmpty()
            if (goal.isNotEmpty() || preset.isNotEmpty()) {
                PhoneActionSpec(goal = goal, preset = preset, mode = mode, args = args)
            } else null
        }
        val emptyOrAbsent = { key: String ->
            val v = root[key]
            v == null || (v is JsonArray && v.isEmpty())
        }
        if ((webSearch.isNotEmpty() || webFetch.isNotEmpty() || pcAction != null || phoneAction != null) &&
            listOf("tasks", "memory", "todos", "schedules", "alarms", "timers", "todo_actions").all(emptyOrAbsent)
        ) {
            return Plan(reply = root.text("reply"), webSearch = webSearch, webFetch = webFetch, pcAction = pcAction, phoneAction = phoneAction)
        }
        val reply = root.textOrNull("reply") ?: throw IllegalArgumentException("MODEL_FORMAT")
        if (root["tasks"] !is JsonArray || root["memory"] !is JsonArray || root["todos"] !is JsonArray) throw IllegalArgumentException("MODEL_FORMAT")
        if (listOf("tasks", "memory", "todos").any { key -> (root[key] as JsonArray).any { it !is JsonObject } }) throw IllegalArgumentException("MODEL_FORMAT")
        val rawSchedules = root["schedules"]
        if (rawSchedules != null && (rawSchedules !is JsonArray || rawSchedules.any { it !is JsonObject })) throw IllegalArgumentException("MODEL_FORMAT")
        val rawAlarms = root["alarms"]
        if (rawAlarms != null && (rawAlarms !is JsonArray || rawAlarms.any { it !is JsonObject })) throw IllegalArgumentException("MODEL_FORMAT")
        val rawTimers = root["timers"]
        if (rawTimers != null && (rawTimers !is JsonArray || rawTimers.any { it !is JsonObject })) throw IllegalArgumentException("MODEL_FORMAT")
        val rawTodoActions = root["todo_actions"]
        if (rawTodoActions != null && (rawTodoActions !is JsonArray || rawTodoActions.any { it !is JsonObject })) throw IllegalArgumentException("MODEL_FORMAT")
        val issues = mutableListOf<String>()
        if(root.objects("tasks").size > 3 || root.objects("memory").size > 3 || root.objects("todos").size > 5 || root.objects("schedules").size > 3) {
            issues += "超出本轮数量上限的操作未执行。"
        }
        val tasks = root.objects("tasks").take(3).mapNotNull { task ->
            val kind = task.text("kind")
            val domain = task.text("domain")
            val title = task.text("title").trim().take(200)
            val prompt = task.text("prompt").trim().take(16000)
            if (kind !in setOf("general", "research", "coding") || domain !in DOMAINS || title.isEmpty() || prompt.isEmpty()) { issues += "任务未创建：字段或领域不合法。"; null }
            else TaskSpec(title, prompt, kind, domain)
        }
        val memories = root.objects("memory").take(3).mapNotNull { memory ->
            val path = ExecutionPolicy.normalizePath(memory.text("path"))
            val content = memory.textOrNull("content")
            val category = MemoryCategory.fromCode(memory.text("category"))?.code.orEmpty()
            if (!validMemoryPath(path) || content.isNullOrBlank() || content.length > 24000) { issues += "记忆未保存：路径或内容不合法（${path.take(120)}）。"; null } else MemorySpec(path, content, category)
        }
        val todos = root.objects("todos").take(5).mapNotNull { todo ->
            val title = todo.text("title").trim().take(300)
            if (title.isEmpty()) { issues += "待办未保存：标题为空。"; null } else TodoSpec(title, todo.text("due").take(100))
        }
        val schedules = root.objects("schedules").take(3).mapNotNull { item ->
            val title = item.text("title").trim().replace('\n', ' ').replace('\r', ' ').take(200)
            val schedule = item.text("schedule").trim().replace('\n', ' ').replace('\r', ' ').take(160)
            val prompt = item.text("prompt").trim().ifEmpty { title }.take(8000)
            val domain = item.text("domain").trim().ifEmpty { "life" }
            if (title.isEmpty() || schedule.isEmpty() || domain !in DOMAINS) { issues += "定时任务未创建：字段或领域不合法。"; null }
            else ScheduleSpec(title, schedule, prompt, domain)
        }
        val alarms = root.objects("alarms").take(3).mapNotNull { item ->
            val hour = item.intValue("hour")
            val minute = item.intValue("minute") ?: 0
            val label = item.text("label").trim().replace('\n', ' ').replace('\r', ' ').take(60).ifBlank { "个人助理闹钟" }
            val dayOffset = (item.intValue("day_offset") ?: 0).coerceIn(0, 7)
            if (hour == null || hour !in 0..23 || minute !in 0..59) {
                issues += "系统闹钟参数不合法，未设置。"
                null
            } else {
                AlarmSpec(hour = hour, minute = minute, label = label, dayOffset = dayOffset)
            }
        }
        val timers = root.objects("timers").take(3).mapNotNull { item ->
            val seconds = item.intValue("seconds")
            val label = item.text("label").trim().replace('\n', ' ').replace('\r', ' ').take(60).ifBlank { "个人助理倒计时" }
            if (seconds == null || seconds !in 1..86400) {
                issues += "系统倒计时参数不合法，未启动。"
                null
            } else {
                TimerSpec(seconds = seconds, label = label)
            }
        }
        val todoActions = root.objects("todo_actions").take(5).mapNotNull { item ->
            val act = item.text("action").trim().lowercase()
            val target = item.text("target").trim().take(200)
            val due = item.text("due").trim().take(100)
            val newTitle = item.text("new_title").trim().take(300)
            if (act in setOf("delete", "complete", "reopen", "reschedule", "rename") && target.isNotEmpty()) {
                TodoActionSpec(action = act, target = target, due = due, newTitle = newTitle)
            } else null
        }
        return Plan(reply, tasks, memories, todos, issues, schedules, webSearch, webFetch, alarms, timers, pcAction, todoActions, phoneAction)
    }

    fun validMemoryPath(path: String): Boolean = path == "profile.md" ||
        (!path.startsWith("life/diary/") && path.matches(Regex("(?:learning|life|projects)/(?:[\\p{L}\\p{N}_-]+/)*[\\p{L}\\p{N}_-]+\\.md")) && path.length <= 200)

    private val DOMAINS = setOf("learning", "life", "projects")
    private fun JsonObject.textOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.text(key: String): String = textOrNull(key) ?: ""
    private fun JsonObject.intValue(key: String): Int? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
    private fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
}
