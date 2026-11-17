package ai.pa.android.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 全局 Json 配置：忽略未知字段，与 web 的 zod 宽松读法一致。 */
val PaJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
    encodeDefaults = true
}

/** 统一信封（对齐 packages/contract/src/envelope.ts）。 */
@Serializable
data class Envelope<T>(
    val success: Boolean,
    val code: String,
    val message: String,
    val data: T? = null,
)

// ---------------- 今日卡片流（brief.ts） ----------------

@Serializable
data class Card(
    val id: String,
    val kind: String,
    val title: String = "",
    val dataRevision: Long = 0,
    val schemaVersion: Int = 1,
    @SerialName("widgetId") val widgetId: String? = null,
    val data: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
)

@Serializable
data class BriefBatch(
    val batchId: String,
    val naturalDay: String,
    val cards: List<Card> = emptyList(),
    val reachedAgeLimit: Boolean = false,
    val createdAt: String = "",
)

/** 首页分页响应（server 的 today-batches 接口）。 */
@Serializable
data class TodayBatchPage(
    val batches: List<BriefBatch> = emptyList(),
    val nextBatchId: String? = null,
    val reachedAgeLimit: Boolean = false,
)

// ---------------- 聊天（chat.ts） ----------------

@Serializable
data class SendMessageRequest(
    val conversationId: String? = null,
    val text: String,
    val targetType: String? = null,
    val targetId: String? = null,
)

@Serializable
data class SendMessageResponse(
    val conversationId: String,
    val message: ChatMessage,
    val taskId: String? = null,
)

@Serializable
data class ChatMessage(
    val id: String,
    val role: String,
    val parts: List<MessagePart> = emptyList(),
    val toolCalls: List<ToolCall>? = null,
    val createdAt: String = "",
)

@Serializable
data class ToolCall(
    val callId: String,
    val capabilityId: String,
    val status: String = "in_progress",
    val errorCode: String? = null,
)

/** 消息片段：用 type 字段做判别，未知类型降级成 Unknown 不崩。 */
@Serializable
sealed interface MessagePart {
    val type: String

    @Serializable
    @SerialName("text")
    data class Text(val text: String) : MessagePart {
        override val type: String get() = "text"
    }

    @Serializable
    @SerialName("attachment")
    data class Attachment(
        val fileId: String,
        val mimeType: String,
        val name: String? = null,
        val sizeBytes: Long? = null,
    ) : MessagePart {
        override val type: String get() = "attachment"
    }

    @Serializable
    @SerialName("qa_single_select")
    data class QaSingle(
        val interactionId: String,
        val revision: Long,
        val question: String,
        val options: List<QaOption> = emptyList(),
        val selectedId: String? = null,
        val status: String = "init",
    ) : MessagePart {
        override val type: String get() = "qa_single_select"
    }

    @Serializable
    @SerialName("qa_multi_select")
    data class QaMulti(
        val interactionId: String,
        val revision: Long,
        val question: String,
        val options: List<QaOption> = emptyList(),
        val selectedIds: List<String>? = null,
        val status: String = "init",
    ) : MessagePart {
        override val type: String get() = "qa_multi_select"
    }

    @Serializable
    @SerialName("connector_auth_card")
    data class ConnectorAuth(
        val connectorId: String,
        val connectorName: String,
        val authUrl: String? = null,
        val status: String = "init",
    ) : MessagePart {
        override val type: String get() = "connector_auth_card"
    }

    /** 兜底：契约新增了类型而客户端还没跟上时，不丢消息、不崩。 */
    @Serializable
    data object Unknown : MessagePart {
        override val type: String get() = "unknown"
    }
}

@Serializable
data class QaOption(val id: String, val label: String)

// ---------------- SSE 流式事件（server/events.ts） ----------------

sealed interface ChatStreamEvent {
    data class TextDelta(val delta: String) : ChatStreamEvent
    data class ToolCallEvent(
        val callId: String,
        val capabilityId: String,
        val status: String,
        val errorCode: String? = null,
    ) : ChatStreamEvent
    data class TaskStateEvent(val taskId: String, val state: String) : ChatStreamEvent
    data object Done : ChatStreamEvent
    data class StreamError(val code: String, val message: String) : ChatStreamEvent
}

// ---------------- 记忆（memory.ts） ----------------

@Serializable
data class MemoryTarget(
    val kind: String,
    val path: String? = null,
)

/**
 * 记忆目标列表项。
 * 注意：server 目前只实现 listTargets / createTarget / search，
 * 没有「读快照 / 提交编辑」路由，所以客户端只做展示 + 检索，不做编辑。
 */
@Serializable
data class MemoryTargetSummary(
    val kind: String = "memoryFile",
    val path: String? = null,
) {
    /** 展示用标题：aboutUser 显示固定文案，文件取末段路径。 */
    val displayTitle: String
        get() = if (kind == "aboutUser") "关于你" else (path ?: "").trimEnd('/').substringAfterLast('/')
}

@Serializable
data class MemorySearchHit(
    val target: MemoryTarget,
    val snippet: String = "",
    val score: Double = 0.0,
    val updatedAt: String = "",
)
