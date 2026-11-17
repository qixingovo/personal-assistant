package ai.pa.android.local

import kotlinx.serialization.json.JsonObject

internal data class ChatNotice(val title: String, val detail: String, val taskId: String? = null)

/** Presentation-only projection: old stored events and result bytes stay intact. */
internal fun chatNotice(content: String, tasks: List<JsonObject>): ChatNotice {
    val completion = Regex("^任务「([^」]+)」已完成[：:]").find(content)
    if(completion != null) {
        val title = completion.groupValues[1]
        // Only navigate when identity is unambiguous. A title is not a durable ID.
        val matches = tasks.filter { it.str("title") == title }
        return ChatNotice("任务完成 · $title", if(matches.size == 1) "完整结果在任务页阅读" else content, matches.singleOrNull()?.str("id"))
    }
    return when {
        content.startsWith("本地执行回执：") -> ChatNotice("处理记录", content.removePrefix("本地执行回执：").trim())
        content.startsWith("已在手机创建") -> ChatNotice("任务已创建", content)
        else -> ChatNotice(content.lineSequence().firstOrNull().orEmpty().take(70), content)
    }
}
