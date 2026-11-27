package ai.pa.android.local

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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

    data class ConnectorRoute(
        val invoked: Boolean = false,
        val connectors: Set<String> = emptySet(),
        val searchHint: String = "",
        val multiDayUsage: Boolean = false,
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

    internal fun parseConnectorRoute(raw: String, enabledConnectors: Set<String>): ConnectorRoute {
        val trimmed = raw.trim()
        val wholeFence = Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```\\z", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        val candidate = wholeFence?.groupValues?.get(1) ?: trimmed
        val root = runCatching { Json.parseToJsonElement(candidate) as? JsonObject }.getOrNull()
            ?: return ConnectorRoute(invoked = false, reason = "路由输出解析失败，回退本地策略")
        val rawIds = (root["connectors"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            .orEmpty()
        // Hard privacy boundary: NEVER allow any connector that is not currently enabled by the user.
        val allowed = rawIds.filter { it in enabledConnectors }.toSet()
        val searchHint = (root["search_hint"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim().take(80)
        val multiDay = (root["multi_day_usage"] as? JsonPrimitive)?.booleanOrNull == true
        val reason = (root["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim().take(120)
        return ConnectorRoute(
            invoked = true,
            connectors = allowed,
            searchHint = searchHint,
            multiDayUsage = multiDay,
            reason = reason.ifBlank { if (allowed.isEmpty()) "无需读取手机连接数据" else "按需读取 ${allowed.joinToString(",")}" },
        )
    }

    /**
     * Semantic Connector Routing & Privacy Audit Agent:
     * Decides which currently-enabled phone connectors (if any) are needed to answer a natural-language request,
     * eliminating brittle keyword trigger lists while enforcing least-privilege access.
     */
    suspend fun routeConnectors(
        cloud: CloudModel,
        config: ModelConfig,
        userMessage: String,
        priorReply: String?,
        enabledConnectors: Set<String>,
        toolSettings: ToolSettings? = null,
    ): ConnectorRoute {
        if (!config.configured || enabledConnectors.isEmpty() || userMessage.isBlank()) {
            return ConnectorRoute(invoked = false)
        }
        val catalogLines = enabledConnectors.mapNotNull { id -> CONNECTOR_DESCRIPTIONS[id]?.let { "- $id：$it" } }
            .joinToString("\n")
        if (catalogLines.isBlank()) return ConnectorRoute(invoked = false)

        val userPrompt = buildString {
            if (!priorReply.isNullOrBlank()) append("上一条助手回复：").append(priorReply.take(180)).append("\n")
            append("用户本条消息：").append(userMessage.take(500)).append("\n")
            append("当前用户已开启的手机连接（仅可从以下编号中选择，未列出的严禁选择）：\n").append(catalogLines)
        }
        val startedAt = System.currentTimeMillis()
        val raw = withTimeoutOrNull(3_800L) {
            runCatching {
                cloud.complete(
                    config = config,
                    messages = listOf(
                        CloudModel.Message("system", CONNECTOR_ROUTER_SYSTEM),
                        CloudModel.Message("user", userPrompt),
                    ),
                    jsonObject = true,
                )
            }.getOrNull()
        }
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        val route = if (raw.isNullOrBlank()) {
            ConnectorRoute(invoked = false, reason = "路由审计超时，回退本地策略")
        } else {
            parseConnectorRoute(raw, enabledConnectors)
        }
        if (route.connectors.isNotEmpty() || raw.isNullOrBlank()) {
            toolSettings?.appendRecord(
                ToolAuditRecord(
                    id = java.util.UUID.randomUUID().toString(),
                    toolId = "connector_route_audit",
                    toolTitle = "连接器路由审计 Agent",
                    inputSummary = if (route.invoked) "读取=[${route.connectors.joinToString(",")}] · ${route.reason}" else route.reason,
                    status = if (route.invoked) ToolExecutionStatus.SUCCESS else ToolExecutionStatus.FAILED,
                    fetchedAt = java.time.Instant.now().toString(),
                    durationMs = durationMs,
                    sourcesCount = route.connectors.size,
                    sampleUrls = emptyList(),
                    error = if (route.invoked) "" else "超时回退",
                ),
            )
        }
        return route
    }

    private val CONNECTOR_DESCRIPTIONS = mapOf(
        "alarm" to "闹钟和计时器状态（用户询问连接状态或已设闹钟）",
        "calendar" to "安卓日历（行程安排、会议、课表、空闲时间、日程冲突）",
        "usage" to "安卓使用时间（今日或近几天屏幕时长、各 App 使用情况、是否沉迷/熬夜玩手机）",
        "contacts" to "通讯录（查找某人的电话、手机号、邮箱、联系方式）",
        "files" to "安卓文件系统与助理文件夹（手机最近文件、下载目录、电脑传来的文件、PDF/文档内容）",
        "location" to "安卓位置（当前所在城市/区县，用于回答当地天气、周边、我在哪、出行建议）",
        "notifications" to "手机通知（近期各 App 推送通知、未读提醒、消息摘要）",
        "sms" to "手机短信（快递取件码、12306/航班票务、验证码、银行账单通知）",
        "taobao" to "淘宝、拼多多、京东与快递物流（聚合电商发货/派件通知与快递取件码短信，自动过滤营销广告）",
        "netease_mail" to "网易邮箱（163/126/yeah.net 收件箱只读检索，查找邮件、梳理近期重要邮件与正文摘要）",
        "weixin" to "微信（腾讯官方 OpenClaw ClawBot 24×7 双向对话、在线状态及近期微信交互消息）",
        "health" to "小米运动健康（步数、睡眠、心率、运动热量）",
    )

    private const val CONNECTOR_ROUTER_SYSTEM = """你是个人助理的「本机连接器最小权限路由 Agent」。
根据用户本条消息与紧邻上下文，精准判断回答该问题需要按需读取哪些【用户已开启】的手机连接器只读数据。
严格只返回一个合法 JSON 对象：
{"connectors":[],"search_hint":"","multi_day_usage":false,"reason":"不超过25字的中文理由"}

路由准则：
1. 最小权限原则：日常闲聊、通用知识问答、纯写作润色、纯代码问答一律返回 connectors=[]，零隐私读取。
2. 白名单硬约束：connectors 数组中的元素必须严格来自输入提供的「已开启连接编号列表」，列表外编号严禁出现。
3. 自然语义与多源联动：
   - 行程/空暇/课表/会议冲突 → calendar（若同时问当地天气/穿衣带伞，组合 ["calendar","location"]）
   - “今天的/今晚的/明天的 + 闹钟/提醒/提前” 或 “没设闹钟/补设闹钟” → 组合 ["calendar","alarm"]（仅选已开启项）
   - 找某人电话/手机号/邮箱 → contacts，并在 search_hint 填入人名关键词（如 "王老师"）
   - 电脑刚传来的文档/微信刚存的文件/下载目录资料 → files，search_hint 填文件名或主题词
   - 包裹/驿站/取件码/淘宝拼多多京东发货物流 → 优先 taobao（未开则按已开启项选 sms / notifications）
   - 导师来信/账单发票/Offer/近期邮件 → netease_mail，search_hint 填发件人或主题词
   - 微信机器人状态/刚才在微信聊了什么或发了什么 → weixin（涉及微信传来的文件可组合 ["weixin","files"]）
   - 步数/睡眠/心率/作息运动复盘 → health；屏幕时长/熬夜刷手机 → usage（涉及近几天对比时 multi_day_usage=true；作息综合复盘可组合 ["health","usage"]）
   - 若用户问“目前连了哪些应用 / 检查所有连接状态”，将已开启清单全部选入。"""

    private const val AUDITOR_SYSTEM = """你是个人助理的「写操作意图边界审计 Agent」。当主助理拟执行本地写操作而本地快速正则未命中时，由你精准判定用户的真实口语意图。
严格只返回一个合法 JSON 对象：
{"allow_memory":false,"allow_todo":false,"todo_default_on_time":false,"allow_schedule":false,"reason":"不超过30字的中文理由"}

判定准则：
1. allow_todo：用户以自然口语明确委托记事、提醒、定闹钟、倒计时、叫醒或跟进待办（如“明早7点半喊我起床”“把刚才那场记上”“周五前记得交材料”）时为 true；单纯感叹、提问或闲聊陈述（如“明天好像有个会？”）为 false。
2. todo_default_on_time：当请求属于定闹钟、叫醒、准点响铃、倒计时等天然“到点即触发”场景且未另说提前量时为 true；常规截止日待办为 false。
3. allow_memory：仅当用户明确要求记住/存入资料/更新档案，或对上一轮助手“是否记入记忆”给出肯定答复（如“好，记下吧”“存进去”）时为 true；日常随口自述事实或模型单方面推测一律为 false。
4. allow_schedule：仅当用户明确提出按固定周期重复执行（如“每天/每周/每月/工作日定时…”）时为 true；单次提醒一律为 false。
5. 安全一票否决：凡含否定（“别记/不用提醒”）、假设举例、开玩笑、转述他人或指代不明，全部置 false。"""
}
