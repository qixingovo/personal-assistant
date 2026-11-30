package ai.pa.android.local

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

internal enum class PhoneAgentMode(
    val code: String,
    val label: String,
    val desc: String,
) {
    READ_ONLY("read_only", "只读", "只观察与总结屏幕，严禁点击或输入"),
    STEP_BY_STEP("step", "稳妥", "每步观察屏幕后精准决策，适合复杂页面"),
    SCRIPT_AUTO("script", "脚本", "自动设计多步操作脚本高速执行，遇阻 AI 自愈"),
    QUIZ("quiz", "答题", "高精度自动答题：高清识题 + 深度思考 + 疑难题二次独立复核");

    companion object {
        fun fromCode(code: String?): PhoneAgentMode {
            val clean = code?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.code == clean } ?: SCRIPT_AUTO
        }
    }
}

internal data class PhoneScriptStep(
    val action: String,
    val nodeId: Int = -1,
    val text: String = "",
    val targetText: String = "",
    val viewId: String = "",
    val x: Int = -1,
    val y: Int = -1,
    val endX: Int = -1,
    val endY: Int = -1,
    val direction: String = "",
    val durationMs: Long = 0L,
    val timeoutMs: Long = 5000L,
    val repeatCount: Int = 1,
    val thenSteps: List<PhoneScriptStep> = emptyList(),
    val needsConfirm: Boolean = false,
    val note: String = "",
)

internal data class PhoneAgentPreset(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val mode: PhoneAgentMode,
    val prompt: String,
    val steps: List<PhoneScriptStep>,
    val builtIn: Boolean = false,
    val createdAt: Long = 0L,
    val handoffToAi: Boolean = false,
)

internal data class PhoneAgentPlannerResponse(
    val say: String = "",
    val responseMode: String = "done", // "done" | "script" | "step"
    val scriptName: String = "",
    val steps: List<PhoneScriptStep> = emptyList(),
    val singleAction: PhoneAgentActionPlan? = null,
    val handoffToAi: Boolean = false,
    val scriptParseError: String = "",
)

internal object PhoneAgentSafety {
    val SENSITIVE_BLOCK_RE = Regex(
        "密码|支付密码|锁屏密码|验证码|短信验证码|图形验证|滑块验证|人脸识别|指纹验证|captcha|otp",
        RegexOption.IGNORE_CASE,
    )
    val HIGH_RISK_RE = Regex(
        "支付|付款|转账|确认订单|提交订单|立即购买|立即支付|去结算|发红包|确认转账|确认发送|发送消息|发布评论|发表动态|删除|永久删除|卸载|注销|退出登录|清空全部|格式化",
        RegexOption.IGNORE_CASE,
    )
    private val ALLOWED_SCHEMES = setOf("https", "http", "amapuri", "baidumap", "tel", "mailto")

    fun canonicalAction(action: String): String = when (action.trim().lowercase()) {
        "click", "click_node" -> "click_node"
        "input", "input_text" -> "input_text"
        "scroll_down" -> "swipe"
        "scroll_up" -> "swipe"
        else -> action.trim().lowercase()
    }

    fun isMutatingAction(action: String): Boolean {
        val norm = canonicalAction(action)
        return norm !in setOf("read_screen", "wait", "wait_for_text", "done", "none")
    }

    fun containsMutatingSteps(steps: List<PhoneScriptStep>): Boolean = steps.any { step ->
        when (canonicalAction(step.action)) {
            "if_exists", "repeat" -> containsMutatingSteps(step.thenSteps)
            else -> isMutatingAction(step.action)
        }
    }

    fun isSensitiveBlocked(text: String): Boolean = text.isNotBlank() && SENSITIVE_BLOCK_RE.containsMatchIn(text)

    private val EXACT_SEND_RE = Regex("^(发送|确认发送|发送\\(\\d+\\))$")

    fun isStepHighRisk(step: PhoneScriptStep, targetNode: CapturedUiNode? = null): Boolean {
        if (step.needsConfirm) return true
        val norm = canonicalAction(step.action)
        if (norm == "open_uri" && step.text.trim().lowercase().startsWith("tel:")) return true
        if (norm in setOf("if_exists", "repeat")) {
            return step.thenSteps.any { isStepHighRisk(it, null) }
        }
        if (!isMutatingAction(norm)) return false
        val targetLabel = targetNode?.text?.trim().orEmpty().ifBlank { targetNode?.desc?.trim().orEmpty() }
        val stepLabel = step.targetText.trim().ifBlank { step.text.trim() }
        if (canonIsClick(norm) && (EXACT_SEND_RE.matches(targetLabel) || EXACT_SEND_RE.matches(stepLabel))) {
            return true
        }
        val hay = listOf(
            targetNode?.displayLabel().orEmpty(),
            step.text,
            step.targetText,
            step.note,
            step.viewId,
        ).filter { it.isNotBlank() }.joinToString(" ")
        return HIGH_RISK_RE.containsMatchIn(hay)
    }

    private fun canonIsClick(canon: String): Boolean = canon in setOf("click_node", "click_text", "click_id")

    fun isAllowedUri(uri: String): Boolean {
        val trimmed = uri.trim()
        if (trimmed.isEmpty() || trimmed.length > 1024 || trimmed.any { it.isISOControl() }) return false
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return false
        val scheme = trimmed.substring(0, colonIdx).lowercase()
        if (scheme !in ALLOWED_SCHEMES) return false
        val rest = trimmed.substring(colonIdx + 1)
        if (scheme in setOf("tel", "mailto")) {
            return rest.isNotBlank() && !rest.startsWith("//")
        }
        return rest.startsWith("//") && rest.length > 2 && !rest.substring(2).startsWith("/")
    }
}

internal object PhoneAgentScriptCodec {
    private val compactJson = Json { ignoreUnknownKeys = true }
    private val prettyJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val VALID_ACTIONS = setOf(
        "open_app", "open_uri",
        "click_node", "click", "click_text", "click_id",
        "tap_xy", "long_press", "long_click",
        "input_text", "input", "submit_ime",
        "swipe", "scroll", "scroll_down", "scroll_up",
        "wait", "sleep", "wait_for_text",
        "back", "press_back", "home", "press_home", "recents", "notifications",
        "read_screen", "if_exists", "repeat", "done",
    )

    fun parseSteps(rawJson: String): Result<List<PhoneScriptStep>> = runCatching {
        val cleaned = stripCodeFence(rawJson)
        require(cleaned.isNotBlank()) { "脚本 JSON 不能为空" }
        val el = compactJson.parseToJsonElement(cleaned)
        val arr = when (el) {
            is JsonArray -> el
            is JsonObject -> (el["steps"] as? JsonArray)
                ?: error("JSON 对象缺少 steps 数组")
            else -> error("脚本必须为 JSON 数组或包含 steps 数组的对象")
        }
        require(arr.size <= 20) { "单次脚本最多支持 20 步，当前为 ${arr.size} 步" }
        arr.mapIndexed { idx, item ->
            val obj = item as? JsonObject ?: error("第 ${idx + 1} 步不是 JSON 对象")
            parseStepObject(obj, depth = 0, indexLabel = "第 ${idx + 1} 步")
        }
    }

    private fun parseStepObject(obj: JsonObject, depth: Int, indexLabel: String): PhoneScriptStep {
        val rawAction = obj.str("action").trim().lowercase()
        require(rawAction in VALID_ACTIONS) { "$indexLabel 操作类型无效：$rawAction" }
        val nodeId = obj.int("node_id") ?: obj.int("nodeId") ?: -1
        val text = obj.str("text").trim().take(500)
        val targetText = (obj.str("target_text").ifBlank { obj.str("targetText") }).trim().take(200)
        val viewId = (obj.str("view_id").ifBlank { obj.str("viewId") }).trim().take(120)
        val x = obj.int("x") ?: -1
        val y = obj.int("y") ?: -1
        val endX = obj.int("end_x") ?: obj.int("endX") ?: -1
        val endY = obj.int("end_y") ?: obj.int("endY") ?: -1
        val action = when (rawAction) {
            "click" -> when {
                nodeId >= 1 -> "click_node"
                targetText.isNotBlank() || text.isNotBlank() -> "click_text"
                viewId.isNotBlank() -> "click_id"
                x in 0..1000 && y in 0..1000 -> "tap_xy"
                else -> "click_node"
            }
            "input" -> "input_text"
            "scroll" -> "swipe"
            "sleep" -> "wait"
            "press_back" -> "back"
            "press_home" -> "home"
            "long_click" -> "long_press"
            else -> rawAction
        }
        val direction = when (rawAction) {
            "scroll_down" -> "down"
            "scroll_up" -> "up"
            else -> obj.str("direction").trim().lowercase()
        }
        val durationMs = (obj.long("duration_ms") ?: obj.long("durationMs") ?: 0L).coerceIn(0L, 10_000L)
        val timeoutMs = (obj.long("timeout_ms") ?: obj.long("timeoutMs") ?: 5000L).coerceIn(500L, 20_000L)
        val rawRepeat = obj.int("repeat_count") ?: obj.int("repeatCount") ?: obj.int("count")
        val repeatCount = rawRepeat ?: 1
        val needsConfirm = obj.bool("needs_confirm") ?: obj.bool("needsConfirm") ?: false
        val note = obj.str("note").trim().take(200)

        val rawThen = (obj["then_steps"] as? JsonArray)
            ?: (obj["thenSteps"] as? JsonArray)
            ?: (obj["steps"] as? JsonArray)
        val thenSteps = if (rawThen != null) {
            require(depth < 2) { "$indexLabel 嵌套层级过深（最多 2 层）" }
            require(rawThen.size <= 10) { "$indexLabel 子步骤最多 10 步" }
            rawThen.mapIndexed { subIdx, sub ->
                val subObj = sub as? JsonObject ?: error("$indexLabel 子步骤 ${subIdx + 1} 不是 JSON 对象")
                parseStepObject(subObj, depth = depth + 1, indexLabel = "$indexLabel.${subIdx + 1}")
            }
        } else emptyList()

        when (action) {
            "open_app" -> require(text.isNotBlank()) { "$indexLabel open_app 需要填写应用名 text" }
            "open_uri" -> require(PhoneAgentSafety.isAllowedUri(text)) { "$indexLabel open_uri 链接协议或格式不被允许：$text" }
            "click_node" -> require(nodeId >= 1) { "$indexLabel click_node 需要有效的 node_id (>= 1)" }
            "click_text" -> require(targetText.ifBlank { text }.isNotBlank()) { "$indexLabel click_text 需要 target_text 或 text" }
            "click_id" -> require(viewId.isNotBlank()) { "$indexLabel click_id 需要 view_id" }
            "tap_xy" -> require(x in 0..1000 && y in 0..1000) { "$indexLabel tap_xy 坐标必须在 0..1000 之间" }
            "long_press" -> {
                if (x != -1 || y != -1) {
                    require(x in 0..1000 && y in 0..1000) { "$indexLabel long_press 坐标必须在 0..1000 之间" }
                } else {
                    require(nodeId >= 1 || targetText.isNotBlank() || text.isNotBlank() || viewId.isNotBlank()) {
                        "$indexLabel long_press 需要坐标或目标控件"
                    }
                }
            }
            "swipe" -> {
                val hasDir = direction in setOf("up", "down", "left", "right")
                val hasCustom = x in 0..1000 && y in 0..1000 && endX in 0..1000 && endY in 0..1000
                require(hasDir || hasCustom) { "$indexLabel swipe 需要 direction(up/down/left/right) 或有效起止坐标 0..1000" }
            }
            "wait_for_text" -> require(targetText.ifBlank { text }.isNotBlank()) { "$indexLabel wait_for_text 需要 target_text 或 text" }
            "if_exists" -> {
                require(targetText.isNotBlank() || text.isNotBlank() || viewId.isNotBlank()) { "$indexLabel if_exists 需要匹配条件" }
                require(thenSteps.isNotEmpty()) { "$indexLabel if_exists 需要非空的 then_steps" }
            }
            "repeat" -> {
                require(repeatCount in 1..5) { "$indexLabel repeat 次数必须在 1..5 之间" }
                require(thenSteps.isNotEmpty()) { "$indexLabel repeat 需要非空的 then_steps" }
            }
        }

        return PhoneScriptStep(
            action = action,
            nodeId = nodeId,
            text = text,
            targetText = targetText,
            viewId = viewId,
            x = x,
            y = y,
            endX = endX,
            endY = endY,
            direction = direction,
            durationMs = durationMs,
            timeoutMs = timeoutMs,
            repeatCount = repeatCount.coerceIn(1, 5),
            thenSteps = thenSteps,
            needsConfirm = needsConfirm,
            note = note,
        )
    }

    fun encodeSteps(steps: List<PhoneScriptStep>, pretty: Boolean = true): String {
        val arr = JsonArray(steps.map(::stepToJson))
        return if (pretty) prettyJson.encodeToString(arr) else compactJson.encodeToString(arr)
    }

    private fun stepToJson(step: PhoneScriptStep): JsonObject = buildJsonObject {
        put("action", step.action)
        if (step.nodeId >= 0) put("node_id", step.nodeId)
        if (step.text.isNotBlank()) put("text", step.text)
        if (step.targetText.isNotBlank()) put("target_text", step.targetText)
        if (step.viewId.isNotBlank()) put("view_id", step.viewId)
        if (step.x >= 0) put("x", step.x)
        if (step.y >= 0) put("y", step.y)
        if (step.endX >= 0) put("end_x", step.endX)
        if (step.endY >= 0) put("end_y", step.endY)
        if (step.direction.isNotBlank()) put("direction", step.direction)
        if (step.durationMs > 0L) put("duration_ms", step.durationMs)
        if (step.timeoutMs != 5000L) put("timeout_ms", step.timeoutMs)
        if (step.action == "repeat") put("repeat_count", step.repeatCount)
        if (step.thenSteps.isNotEmpty()) put("then_steps", JsonArray(step.thenSteps.map(::stepToJson)))
        if (step.needsConfirm) put("needs_confirm", true)
        if (step.note.isNotBlank()) put("note", step.note)
    }

    fun parsePlannerResponse(rawText: String): PhoneAgentPlannerResponse {
        val cleaned = stripCodeFence(rawText)
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val slice = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned
        val obj = runCatching { compactJson.parseToJsonElement(slice) as? JsonObject }.getOrNull()
            ?: return PhoneAgentPlannerResponse(
                say = rawText.trim().take(400),
                responseMode = "done",
                singleAction = PhoneAgentActionPlan(say = rawText.trim().take(400), action = "done"),
            )

        val say = obj.str("say").trim()
        val handoffToAi = obj.bool("handoff_to_ai") ?: obj.bool("handoffToAi") ?: false
        val rawSteps = obj["steps"] as? JsonArray
        var stepParseErr = ""
        if (rawSteps != null && rawSteps.isNotEmpty()) {
            val parsed = parseSteps(rawSteps.toString())
            if (parsed.isSuccess) {
                val steps = parsed.getOrThrow()
                val scriptName = (obj.str("script_name").ifBlank { obj.str("scriptName") }).trim().take(32)
                return PhoneAgentPlannerResponse(
                    say = say,
                    responseMode = "script",
                    scriptName = scriptName,
                    steps = steps,
                    singleAction = null,
                    handoffToAi = handoffToAi,
                )
            } else {
                stepParseErr = parsed.exceptionOrNull()?.message.orEmpty()
            }
        }

        val rawAction = obj.str("action").trim().lowercase().ifBlank { "done" }
        val action = when (rawAction) {
            "click" -> "click_node"
            "input" -> "input_text"
            else -> rawAction
        }
        val single = PhoneAgentActionPlan(
            say = say,
            action = action,
            nodeId = obj.int("node_id") ?: obj.int("nodeId") ?: -1,
            text = obj.str("text").trim(),
            needsConfirm = obj.bool("needs_confirm") ?: obj.bool("needsConfirm") ?: false,
            x = obj.int("x") ?: -1,
            y = obj.int("y") ?: -1,
            endX = obj.int("end_x") ?: obj.int("endX") ?: -1,
            endY = obj.int("end_y") ?: obj.int("endY") ?: -1,
            viewId = (obj.str("view_id").ifBlank { obj.str("viewId") }).trim(),
            direction = when (rawAction) {
                "scroll_down" -> "down"
                "scroll_up" -> "up"
                else -> obj.str("direction").trim().lowercase()
            },
            targetText = (obj.str("target_text").ifBlank { obj.str("targetText") }).trim(),
            durationMs = (obj.long("duration_ms") ?: obj.long("durationMs") ?: 0L).coerceIn(0L, 10_000L),
            timeoutMs = (obj.long("timeout_ms") ?: obj.long("timeoutMs") ?: 5000L).coerceIn(500L, 20_000L),
        )
        return PhoneAgentPlannerResponse(
            say = say,
            responseMode = if (action in setOf("done", "none")) "done" else "step",
            singleAction = single,
            scriptParseError = stepParseErr,
        )
    }

    fun encodePreset(preset: PhoneAgentPreset): JsonObject = buildJsonObject {
        put("id", preset.id)
        put("name", preset.name)
        put("description", preset.description)
        put("category", preset.category)
        put("mode", preset.mode.code)
        put("prompt", preset.prompt)
        put("steps", JsonArray(preset.steps.map(::stepToJson)))
        put("builtIn", preset.builtIn)
        put("createdAt", preset.createdAt)
        if (preset.handoffToAi) put("handoffToAi", true)
    }

    fun decodePreset(obj: JsonObject): PhoneAgentPreset? {
        val id = obj.str("id").trim()
        val name = obj.str("name").trim()
        if (id.isBlank() || name.isBlank()) return null
        val stepsArr = obj["steps"] as? JsonArray
        val steps = if (stepsArr != null && stepsArr.isNotEmpty()) {
            parseSteps(stepsArr.toString()).getOrElse { return null }
        } else emptyList()
        return PhoneAgentPreset(
            id = id,
            name = name.take(40),
            description = obj.str("description").trim().take(120),
            category = obj.str("category").trim().ifBlank { "自定义" }.take(24),
            mode = PhoneAgentMode.fromCode(obj.str("mode")),
            prompt = obj.str("prompt").trim().take(1000),
            steps = steps,
            builtIn = obj.bool("builtIn") ?: false,
            createdAt = obj.long("createdAt") ?: 0L,
            handoffToAi = obj.bool("handoffToAi") ?: obj.bool("handoff_to_ai") ?: false,
        )
    }

    private fun stripCodeFence(raw: String): String {
        val trimmed = raw.trim()
        val match = Regex("^```(?:json)?\\s*\\n?([\\s\\S]*?)\\n?```$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        return (match?.groupValues?.get(1) ?: trimmed).trim()
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}

internal class PhoneAgentPresetStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getMode(): PhoneAgentMode = PhoneAgentMode.fromCode(prefs.getString(KEY_MODE, null))

    fun setMode(mode: PhoneAgentMode) {
        prefs.edit().putString(KEY_MODE, mode.code).apply()
    }

    fun isQuizContinuous(): Boolean = prefs.getBoolean(KEY_QUIZ_CONTINUOUS, true)

    fun setQuizContinuous(continuous: Boolean) {
        prefs.edit().putBoolean(KEY_QUIZ_CONTINUOUS, continuous).apply()
    }

    fun getQuizKbScope(): String = prefs.getString(KEY_QUIZ_KB_SCOPE, "").orEmpty()

    fun setQuizKbScope(scope: String) {
        prefs.edit().putString(KEY_QUIZ_KB_SCOPE, scope.trim()).apply()
    }

    fun listCustom(): List<PhoneAgentPreset> {
        val raw = prefs.getString(KEY_CUSTOM_PRESETS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.let(PhoneAgentScriptCodec::decodePreset) }
            .filter { !it.builtIn }
    }

    fun listAll(): List<PhoneAgentPreset> = BUILT_IN_PRESETS + listCustom()

    fun saveCustomPreset(preset: PhoneAgentPreset): PhoneAgentPreset {
        val current = listCustom().toMutableList()
        val cleanId = preset.id.takeIf { it.isNotBlank() && !it.startsWith("builtin_") }
            ?: ("custom_" + UUID.randomUUID().toString().take(8))
        val saved = preset.copy(
            id = cleanId,
            name = preset.name.trim().ifBlank { "自定义脚本" }.take(32),
            description = preset.description.trim().take(120),
            category = preset.category.trim().ifBlank { "自定义" }.take(24),
            builtIn = false,
            createdAt = if (preset.createdAt > 0L) preset.createdAt else System.currentTimeMillis(),
        )
        val idx = current.indexOfFirst { it.id == cleanId }
        if (idx >= 0) current[idx] = saved else current.add(0, saved)
        persistCustom(current)
        PhoneAgentBus.notifyPresetsChanged()
        return saved
    }

    fun deleteCustomPreset(id: String) {
        if (id.startsWith("builtin_")) return
        val next = listCustom().filterNot { it.id == id }
        persistCustom(next)
        PhoneAgentBus.notifyPresetsChanged()
    }

    fun findByNameOrId(query: String): PhoneAgentPreset? {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        val all = listAll()
        return all.firstOrNull { it.id.equals(q, ignoreCase = true) || it.name.trim().lowercase() == q }
            ?: all.firstOrNull { it.name.trim().lowercase().contains(q) || q.contains(it.name.trim().lowercase()) }
    }

    private fun persistCustom(list: List<PhoneAgentPreset>) {
        val encoded = buildJsonArray { list.forEach { add(PhoneAgentScriptCodec.encodePreset(it)) } }.toString()
        prefs.edit().putString(KEY_CUSTOM_PRESETS, encoded).apply()
    }

    companion object {
        private const val PREFS_NAME = "phone_agent_presets_v1"
        private const val KEY_MODE = "agent_mode"
        private const val KEY_QUIZ_CONTINUOUS = "quiz_continuous"
        private const val KEY_QUIZ_KB_SCOPE = "quiz_kb_scope"
        private const val KEY_CUSTOM_PRESETS = "custom_presets"

        val BUILT_IN_PRESETS: List<PhoneAgentPreset> = listOf(
            PhoneAgentPreset(
                id = "builtin_auto_quiz",
                name = "高精度答题",
                description = "双通道高清识题 + 深度思考 + 疑难题二次独立复核，支持单选/多选/判断/填空。",
                category = "学习",
                mode = PhoneAgentMode.QUIZ,
                prompt = "按高精度答题模式识别并作答当前屏幕题目；多选/计算/反向题自动二次复核，遇分歧或交卷暂停确认。",
                steps = emptyList(),
                builtIn = true,
            ),
            PhoneAgentPreset(
                id = "builtin_read_summary",
                name = "读屏摘要",
                description = "只读识别当前画面并提炼重点，不执行任何点击。",
                category = "观察",
                mode = PhoneAgentMode.READ_ONLY,
                prompt = "请读取并条理清晰地总结当前屏幕显示的核心信息，提炼关键要点，不要执行任何点击操作。",
                steps = listOf(PhoneScriptStep(action = "read_screen", note = "读取当前屏幕要点")),
                builtIn = true,
            ),
            PhoneAgentPreset(
                id = "builtin_douyin_spark",
                name = "抖音续火花",
                description = "一键打开抖音进消息页，给首位火花好友发🔥并长按转发给全部带火花标识的好友（自动跳过无火花行）。",
                category = "社交",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = "打开抖音进入消息页后，依次完成续火花流程：1) 在消息页找到第一位带火花标识的好友进入聊天，在输入框输入「🔥」并点击发送（发送前请确认）；2) 长按刚发出的🔥消息气泡并点击「转发」打开转发面板；3) 严格依据【转发列表自动核验】与 [同行: ...] 标注，依次点击所有带火花标识（有火花天数）且右侧仍为「分享」的好友完成转发，严禁点击标注「无火花标识」的行或已变为「捎句话/已分享」的行；4) 每屏转完必须向下慢滑翻页排查下方，直到连续多屏无新带火花好友或到达底部再结束汇报。",
                steps = listOf(
                    PhoneScriptStep(action = "open_app", text = "抖音", note = "打开抖音"),
                    PhoneScriptStep(action = "wait", durationMs = 2500L, note = "等待抖音加载"),
                    PhoneScriptStep(action = "wait_for_text", targetText = "消息", timeoutMs = 6000L, note = "等待底部消息入口"),
                    PhoneScriptStep(action = "click_text", targetText = "消息", note = "进入消息页"),
                ),
                builtIn = true,
                handoffToAi = true,
            ),
            PhoneAgentPreset(
                id = "builtin_cross_app_search",
                name = "跨 App 搜",
                description = "按需求打开目标应用并在搜索框检索，展示结果摘要。",
                category = "效率",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = "根据用户需求打开目标应用并在搜索框检索关键词，展示搜索结果摘要；不要下单或发送消息。",
                steps = emptyList(),
                builtIn = true,
            ),
            PhoneAgentPreset(
                id = "builtin_cainiao",
                name = "查菜鸟快递",
                description = "打开菜鸟等待取件码界面加载后读取全部待取包裹。",
                category = "生活",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = "根据读取到的菜鸟屏幕内容，整理所有待取快递的取件码、驿站地址与包裹状态。",
                steps = listOf(
                    PhoneScriptStep(action = "open_app", text = "菜鸟", note = "打开菜鸟"),
                    PhoneScriptStep(action = "wait_for_text", targetText = "取件", timeoutMs = 5000L, note = "等待取件信息"),
                    PhoneScriptStep(action = "read_screen", note = "提取待取包裹取件码、驿站与快递信息"),
                ),
                builtIn = true,
            ),
            PhoneAgentPreset(
                id = "builtin_wechat_draft",
                name = "微信消息草稿",
                description = "打开微信填写消息草稿，点发送前必经高风险确认。",
                category = "沟通",
                mode = PhoneAgentMode.STEP_BY_STEP,
                prompt = "帮用户在微信中找到目标联系人并输入消息草稿，但在点击「发送」前必须暂停并请求高风险确认。",
                steps = listOf(
                    PhoneScriptStep(action = "open_app", text = "微信", note = "打开微信"),
                    PhoneScriptStep(action = "wait", durationMs = 1000L, note = "等待页面稳定"),
                ),
                builtIn = true,
            ),
            PhoneAgentPreset(
                id = "builtin_scroll_collect",
                name = "翻页收集",
                description = "连续向下翻两屏并采集多屏文字，去重汇总给用户。",
                category = "效率",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = "综合已收集的多屏内容，去重后给出清晰的结构化摘要。",
                steps = listOf(
                    PhoneScriptStep(action = "read_screen", note = "第1屏内容"),
                    PhoneScriptStep(
                        action = "repeat",
                        repeatCount = 2,
                        thenSteps = listOf(
                            PhoneScriptStep(action = "swipe", direction = "down", note = "向下翻页"),
                            PhoneScriptStep(action = "wait", durationMs = 650L),
                            PhoneScriptStep(action = "read_screen", note = "翻页后屏幕内容"),
                        ),
                    ),
                ),
                builtIn = true,
            ),
        )
    }
}

internal fun sanitizeUtf16(raw: String, maxChars: Int = Int.MAX_VALUE): String {
    if (raw.isEmpty() || maxChars <= 0) return ""
    val sb = StringBuilder(minOf(raw.length, maxChars))
    var i = 0
    while (i < raw.length && sb.length < maxChars) {
        val c = raw[i]
        if (Character.isHighSurrogate(c)) {
            if (i + 1 < raw.length && Character.isLowSurrogate(raw[i + 1])) {
                if (sb.length + 2 <= maxChars) {
                    sb.append(c)
                    sb.append(raw[i + 1])
                } else {
                    break
                }
                i += 2
                continue
            }
            i++
            continue
        }
        if (Character.isLowSurrogate(c)) {
            i++
            continue
        }
        if (c.code < 0x20 && c != '\n' && c != '\r' && c != '\t') {
            i++
            continue
        }
        sb.append(c)
        i++
    }
    return sb.toString()
}
