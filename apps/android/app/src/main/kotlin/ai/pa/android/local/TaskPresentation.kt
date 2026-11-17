package ai.pa.android.local

import kotlinx.serialization.json.JsonObject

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
