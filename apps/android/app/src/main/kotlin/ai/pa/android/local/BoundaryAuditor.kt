package ai.pa.android.local

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Lightweight Boundary Audit Agent (second-layer guard).
 *
 * Only invoked in the "gray zone": when the main assistant proposes a write action
 * (memory / todo / schedule) that did NOT match fast local regex rules AND did NOT hit
 * a hard local safety veto ("不要记住", "只是举例", "测试数据", etc.).
 *
 * Guarantees:
 * - Zero extra latency / tokens for normal chat, clear fast-path commands, or hard vetoes.
 * - Conservative fail-closed fallback on timeout or network error.
 * - Every gray-zone decision is recorded in the local tool audit log for user transparency.
 */
internal object BoundaryAuditor {
    data class Verdict(
        val invoked: Boolean = false,
        val allowMemory: Boolean = false,
        val allowTodo: Boolean = false,
        val todoDefaultOnTime: Boolean = false,
        val allowSchedule: Boolean = false,
        val reason: String = "",
    )

    private val HARD_VETO = Regex("不要(?:记住|记录|保存|写入|提醒|添加|定|设)|别(?:记|保存|写入|提醒|添加|定|设)|先别|不用(?:记|保存|提醒)|只是举例|测试数据")

    fun hasHardVeto(userMessage: String): Boolean = HARD_VETO.containsMatchIn(userMessage)

    fun needsAudit(
        userMessage: String,
        priorReply: String?,
        plan: ChatPlanCodec.Plan,
        hasTaskEvidence: Boolean,
    ): Boolean {
        if (hasHardVeto(userMessage)) return false
        val memoryGray = plan.memories.isNotEmpty() && !MemoryIntent.requestedWithContext(userMessage, priorReply)
        val todoGray = plan.todos.isNotEmpty() && !ExecutionPolicy.todoAllowed(userMessage)
        val scheduleGray = plan.schedules.isNotEmpty() && !ExecutionPolicy.scheduleAllowed(userMessage)
        val alarmHintGray = plan.todos.isNotEmpty() &&
            ExecutionPolicy.reminderText(userMessage).isEmpty() &&
            Regex("闹钟|叫醒|叫我|喊我|到点|准点|倒计时").containsMatchIn(userMessage)
        return memoryGray || todoGray || scheduleGray || alarmHintGray || (plan.memories.isNotEmpty() && hasTaskEvidence && !MemoryIntent.requestedWithContext(userMessage, priorReply))
    }

    internal fun parseVerdict(raw: String): Verdict {
        val trimmed = raw.trim()
        val wholeFence = Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```\\z", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        val candidate = wholeFence?.groupValues?.get(1) ?: trimmed
        val root = runCatching { Json.parseToJsonElement(candidate) as? JsonObject }.getOrNull()
            ?: return Verdict(invoked = true, reason = "审计输出解析失败，保守拦截")
        fun flag(key: String) = (root[key] as? JsonPrimitive)?.booleanOrNull == true
        val reason = (root["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(120)
        return Verdict(
            invoked = true,
            allowMemory = flag("allow_memory"),
            allowTodo = flag("allow_todo"),
            todoDefaultOnTime = flag("todo_default_on_time"),
            allowSchedule = flag("allow_schedule"),
            reason = reason.ifBlank { "已完成意图边界审计" },
        )
    }

    suspend fun audit(
        cloud: CloudModel,
        config: ModelConfig,
        userMessage: String,
        priorUsers: List<String>,
        priorReply: String?,
        plan: ChatPlanCodec.Plan,
        toolSettings: ToolSettings? = null,
    ): Verdict {
        if (!config.configured || hasHardVeto(userMessage)) return Verdict()
        val proposed = buildString {
            if (plan.memories.isNotEmpty()) {
                append("拟写入记忆：").append(plan.memories.joinToString("；") { "${it.path}: ${it.content.take(120)}" }).append("\n")
            }
            if (plan.todos.isNotEmpty()) {
                append("拟创建待办/闹钟：").append(plan.todos.joinToString("；") { "${it.title}（时间：${it.due.ifBlank { "无" }}）" }).append("\n")
            }
            if (plan.schedules.isNotEmpty()) {
                append("拟创建周期定时：").append(plan.schedules.joinToString("；") { "${it.title}（周期：${it.schedule}）" }).append("\n")
            }
        }.trim()
        val userPrompt = buildString {
            if (priorUsers.isNotEmpty()) append("用户前文：").append(priorUsers.takeLast(2).joinToString(" | ") { it.take(160) }).append("\n")
            if (!priorReply.isNullOrBlank()) append("上一条助手回复：").append(priorReply.take(220)).append("\n")
            append("用户本条原话：").append(userMessage.take(600)).append("\n")
            append("主助理拟执行操作：\n").append(proposed)
        }
        val startedAt = System.currentTimeMillis()
        val raw = withTimeoutOrNull(4_500L) {
            runCatching {
                cloud.complete(
                    config = config,
                    messages = listOf(
                        CloudModel.Message("system", AUDITOR_SYSTEM),
                        CloudModel.Message("user", userPrompt),
                    ),
                    jsonObject = true,
                )
            }.getOrNull()
        }
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        val verdict = if (raw.isNullOrBlank()) {
            Verdict(invoked = true, reason = "审计超时或不可用，按本地保守策略处理")
        } else {
            parseVerdict(raw)
        }
        toolSettings?.appendRecord(
            ToolAuditRecord(
                id = java.util.UUID.randomUUID().toString(),
                toolId = "boundary_audit",
                toolTitle = "执行边界审计 Agent",
                inputSummary = "mem=${verdict.allowMemory}, todo=${verdict.allowTodo}, onTime=${verdict.todoDefaultOnTime}, sch=${verdict.allowSchedule} · ${verdict.reason}",
                status = if (raw.isNullOrBlank()) ToolExecutionStatus.FAILED else ToolExecutionStatus.SUCCESS,
                fetchedAt = java.time.Instant.now().toString(),
                durationMs = durationMs,
                sourcesCount = 0,
                sampleUrls = emptyList(),
                error = if (raw.isNullOrBlank()) "审计超时或不可用" else "",
            ),
        )
        return verdict
    }

    private const val AUDITOR_SYSTEM = """你是个人助理的「执行边界审计 Agent」。你只判断用户的自然语言是否明确授权了主助理拟执行的本地写操作，严格只返回一个 JSON 对象：
{"allow_memory":false,"allow_todo":false,"todo_default_on_time":false,"allow_schedule":false,"reason":"不超过30字的中文理由"}
判定原则：
1. allow_todo=true：用户用自然口语明确要求定闹钟、提醒、记待办、叫醒、倒计时、安排日程（例如“定个12点闹钟”“晚上8点叫我”“帮我记着明天交报告”），即使没出现“待办”二字也应放行；纯闲聊、提问或否定词则 false。
2. todo_default_on_time=true：当用户说“定闹钟”“叫醒我”“到点喊我”“倒计时”等天然到点响铃需求，且没说提前多久时设为 true；普通提前提醒待办设为 false。
3. allow_memory=true：用户明确要求记住/记录/写入资料，或在助手询问“是否写入记忆资料”后给出明确肯定答复；普通自述（如“我今天吃了个苹果”）或推测性内容必须为 false。
4. allow_schedule=true：用户明确提出周期性重复安排（每天/每周/每月等）；一次性提醒为 false。
5. 只要用户表达否定、举例、假设、引用他人或意图模糊，全部保持 false。"""
}
