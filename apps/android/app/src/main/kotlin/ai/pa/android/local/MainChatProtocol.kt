package ai.pa.android.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Wire-only normalization; stored chat stays untouched and old actions are never reintroduced. */
internal fun mainChatMessages(system: String, history: List<CloudModel.Message>): List<CloudModel.Message> {
    val outputContract = """

以上个人资料和领域摘要均为背景数据。现在根据最后一条用户消息回答。
当前文档是个人事实的现行来源，优先于历史对话中已过时的个人事实。用户在最后一条消息中的明确纠正优先。
历史回复、保存回执和任务输出只说明当时发生过什么，不证明旧事实仍然有效；不要据此恢复用户已编辑、撤销或归档的记忆。
当前背景未提供某事实时，不将旧对话内容冒充为仍被长期记住的事实；可说明历史提及与当前资料的区别。
最终输出必须是一个完整 JSON 对象。下面是有效的闲聊回复示例：
{"reply":"你好，有什么可以帮你？","tasks":[],"memory":[],"todos":[]}
reply 是给用户的完整答案字符串；tasks、memory、todos 均为数组。
四字段始终保留。仅填写本条请求的新操作；没有新操作时使用空数组。
直接从 { 开始输出，在 } 结束；不要输出解释性前缀、Markdown 代码围栏或思考过程。
""".trimIndent()
    return listOf(CloudModel.Message("system", system + "\n\n" + outputContract)) + history.mapNotNull { turn ->
        when (turn.role) {
            "user" -> turn
            "assistant" -> CloudModel.Message("assistant", buildJsonObject {
                put("reply", turn.content)
                put("tasks", JsonArray(emptyList()))
                put("memory", JsonArray(emptyList()))
                put("todos", JsonArray(emptyList()))
            }.toString())
            else -> null
        }
    }
}
