package ai.pa.android.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Last successful task answer, never a main-chat summary or another task's output. */
internal fun taskContinuationResult(task: JsonObject): String {
    if (task.str("kind") !in setOf("general", "research")) return ""
    return task.str("result").ifBlank {
        task.rows("events").lastOrNull { it.str("type") == "tool_end" }?.str("content").orEmpty()
    }
}

/** Current answer is shown above the log. Older answers stay in the expandable history. */
internal fun taskDisplayEvents(task: JsonObject): List<JsonObject> {
    val events = task.rows("events")
    val answer = taskContinuationResult(task)
    val latest = events.indexOfLast { it.str("type") == "tool_end" && it.str("content") == answer }
    return events.filterIndexed { index, _ -> index != latest }
}

internal fun JsonObject.isTaskArchived(): Boolean =
    (this["archived"] as? JsonPrimitive)?.booleanOrNull == true || str("archived") == "true"

/** Single-line, noise-free summary for the Work tab task list card. */
internal fun compactTaskListSubtitle(task: JsonObject): String {
    val status = task.str("status")
    val rawResult = if (task.str("kind") in setOf("general", "research")) taskContinuationResult(task) else task.str("result")
    val cleaned = rawResult
        .substringBefore("\n— 可在电脑")
        .substringBefore("— 可在电脑")
        .substringBefore("完整结果与代码差异可在工作页查看")
        .lineSequence()
        .map { it.trim() }
        .filter { line ->
            line.isNotBlank() &&
                !line.startsWith("```") &&
                !line.startsWith("at file:///") &&
                !line.startsWith("—")
        }
        .map { it.trimStart('#', '>', '-', '*', ' ') }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()

    val candidate = when {
        status == "failed" && task.str("error").isNotBlank() ->
            task.str("error").lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().substringBefore(" : ").trim()
        cleaned.startsWith("已绑定电脑工作台") -> "待发送到电脑执行"
        cleaned.startsWith("正在自动发送到电脑") -> "正在发送到电脑…"
        cleaned.startsWith("电脑正在执行") || cleaned.startsWith("电脑端执行中") -> "电脑执行中…"
        cleaned.startsWith("已发送到电脑") -> "已发送到电脑，执行中…"
        cleaned.isNotBlank() -> cleaned
        status == "cancelled" -> "已停止"
        else -> task.str("prompt").lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
    }.replace(Regex("\\s+"), " ").trim()

    if (candidate.isBlank() || candidate == task.str("title").trim()) return ""
    return if (candidate.length > 46) candidate.take(45).trimEnd() + "…" else candidate
}
