package ai.pa.android.local

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

internal data class PhoneRecorderState(
    val recording: Boolean = false,
    val paused: Boolean = false,
    val steps: List<PhoneScriptStep> = emptyList(),
    val currentAppLabel: String = "",
    val statusHint: String = "",
    val finishedDraft: PhoneAgentPreset? = null,
)

internal class RecorderSessionBuffer {
    private val _steps = mutableListOf<PhoneScriptStep>()
    private var lastAppPkg: String = ""
    private var lastScrollPkg: String = ""
    private var lastScrollDir: String = ""
    private var lastScrollAtMs: Long = 0L
    private var lastClickSig: String = ""
    private var lastClickAtMs: Long = 0L
    private var lastInputPkg: String = ""
    private var lastInputAtMs: Long = 0L

    var firstAppLabel: String = ""
        private set
    var lastStatusHint: String = ""
        private set

    fun snapshotSteps(): List<PhoneScriptStep> = _steps.map { s ->
        if (s.note == EDITABLE_FOCUS_TAG) s.copy(note = "") else s
    }

    fun stepCount(): Int = _steps.size

    fun recordAppWindow(pkg: String, appLabel: String, isLaunchable: Boolean, nowMs: Long): Boolean {
        if (!isLaunchable || pkg.isBlank() || pkg == lastAppPkg) return false
        lastAppPkg = pkg
        val cleanApp = sanitizeUtf16(appLabel.trim(), 28).ifBlank { pkg }
        if (firstAppLabel.isBlank()) firstAppLabel = cleanApp

        val lastNonWait = _steps.lastOrNull { it.action != "wait" }
        if (lastNonWait?.action == "open_app" && lastNonWait.text.equals(cleanApp, ignoreCase = true)) {
            return false
        }
        if (_steps.size >= PhoneAgentScriptCodec.MAX_SCRIPT_STEPS - 1) return false
        _steps += PhoneScriptStep(action = "open_app", text = cleanApp, note = "打开 $cleanApp")
        _steps += PhoneScriptStep(action = "wait", durationMs = 1500L, note = "等待应用加载")
        lastStatusHint = "已记录打开「$cleanApp」"
        return true
    }

    fun recordClick(
        pkg: String,
        label: String,
        viewId: String,
        normX: Int,
        normY: Int,
        isLongClick: Boolean,
        isEditable: Boolean,
        isPassword: Boolean,
        nowMs: Long,
    ): Boolean {
        val cleanLabel = sanitizeUtf16(label.trim(), 40)
        if (isPassword || PhoneAgentSafety.isSensitiveBlocked(cleanLabel)) {
            lastStatusHint = "已跳过密码/敏感控件"
            return false
        }
        val semId = if (isSemanticViewId(viewId)) viewId else ""
        if (cleanLabel.isBlank() && semId.isBlank() && (normX !in 0..1000 || normY !in 0..1000)) {
            return false
        }
        val sig = "$pkg|$isLongClick|$cleanLabel|$semId|${normX / 20},${normY / 20}"
        if (sig == lastClickSig && (nowMs - lastClickAtMs) < 420L) {
            return false
        }
        lastClickSig = sig
        lastClickAtMs = nowMs

        if (_steps.size >= PhoneAgentScriptCodec.MAX_SCRIPT_STEPS) return false
        val rawNote = if (isEditable && !isLongClick && cleanLabel.isBlank()) EDITABLE_FOCUS_TAG else ""
        val step = when {
            isLongClick -> PhoneScriptStep(
                action = "long_press",
                targetText = cleanLabel,
                viewId = semId,
                x = if (normX in 0..1000) normX else -1,
                y = if (normY in 0..1000) normY else -1,
                durationMs = 650L,
            )
            cleanLabel.isNotBlank() -> PhoneScriptStep(
                action = "click_text",
                targetText = cleanLabel,
                viewId = semId,
                x = if (normX in 0..1000) normX else -1,
                y = if (normY in 0..1000) normY else -1,
                note = rawNote,
            )
            semId.isNotBlank() -> PhoneScriptStep(
                action = "click_id",
                viewId = semId,
                x = if (normX in 0..1000) normX else -1,
                y = if (normY in 0..1000) normY else -1,
                note = rawNote,
            )
            else -> PhoneScriptStep(
                action = "tap_xy",
                x = normX,
                y = normY,
                note = rawNote,
            )
        }
        val finalStep = step.copy(needsConfirm = PhoneAgentSafety.isStepHighRisk(step, null))
        _steps += finalStep
        lastStatusHint = finalStep.humanSummary()
        return true
    }

    fun recordTextChanged(
        pkg: String,
        text: String,
        viewId: String,
        isPassword: Boolean,
        nowMs: Long,
    ): Boolean {
        val cleanText = sanitizeUtf16(text.trim(), 300)
        if (isPassword || PhoneAgentSafety.isSensitiveBlocked(cleanText)) {
            lastStatusHint = "已跳过密码/验证码输入"
            return false
        }
        if (cleanText.isBlank()) return false
        val semId = if (isSemanticViewId(viewId)) viewId else ""

        // Remove preceding plain editable-focus tap so playback runs a single clean input_text.
        val last = _steps.lastOrNull()
        if (last != null && last.note == EDITABLE_FOCUS_TAG) {
            _steps.removeAt(_steps.lastIndex)
        }

        val currentLast = _steps.lastOrNull()
        if (currentLast != null &&
            currentLast.action == "input_text" &&
            pkg == lastInputPkg &&
            (nowMs - lastInputAtMs) <= 6_000L &&
            (semId.isBlank() || currentLast.viewId.isBlank() || currentLast.viewId == semId)
        ) {
            val updated = currentLast.copy(
                text = cleanText,
                viewId = currentLast.viewId.ifBlank { semId },
                needsConfirm = PhoneAgentSafety.isStepHighRisk(currentLast.copy(text = cleanText), null),
            )
            _steps[_steps.lastIndex] = updated
            lastInputAtMs = nowMs
            lastStatusHint = updated.humanSummary()
            return true
        }

        if (_steps.size >= PhoneAgentScriptCodec.MAX_SCRIPT_STEPS) return false
        val step = PhoneScriptStep(
            action = "input_text",
            text = cleanText,
            viewId = semId,
            note = "输入文本",
        )
        val finalStep = step.copy(needsConfirm = PhoneAgentSafety.isStepHighRisk(step, null))
        _steps += finalStep
        lastInputPkg = pkg
        lastInputAtMs = nowMs
        lastStatusHint = finalStep.humanSummary()
        return true
    }

    fun recordScroll(pkg: String, direction: String, nowMs: Long): Boolean {
        val dir = direction.trim().lowercase().takeIf { it in setOf("up", "down", "left", "right") } ?: "down"
        if (pkg == lastScrollPkg && dir == lastScrollDir && (nowMs - lastScrollAtMs) < 850L) {
            return false
        }
        val last = _steps.lastOrNull()
        if (last != null && last.action == "swipe" && last.direction == dir && pkg == lastScrollPkg && (nowMs - lastScrollAtMs) < 850L) {
            return false
        }
        if (_steps.size >= PhoneAgentScriptCodec.MAX_SCRIPT_STEPS) return false
        val step = PhoneScriptStep(action = "swipe", direction = dir, note = "滑动页面")
        _steps += step
        lastScrollPkg = pkg
        lastScrollDir = dir
        lastScrollAtMs = nowMs
        lastStatusHint = step.humanSummary()
        return true
    }

    companion object {
        private const val EDITABLE_FOCUS_TAG = "__editable_focus__"

        private val IGNORED_SUBSTRINGS = listOf(
            "inputmethod",
            "latinime",
            "sohu.inputmethod",
            "baidu.input",
            "iflytek.inputmethod",
            "wetype",
            "gboard",
            "nexuslauncher",
            "miui.home",
            "huawei.android.launcher",
            "oppo.launcher",
            "vivo.launcher",
            "sec.android.app.launcher",
            "com.android.launcher",
        )

        fun isIgnoredPackage(pkg: String, selfPkg: String, imePackages: Set<String> = emptySet()): Boolean {
            if (pkg.isBlank() || pkg == selfPkg || pkg == "com.android.systemui") return true
            if (pkg in imePackages) return true
            val low = pkg.lowercase()
            return IGNORED_SUBSTRINGS.any { low.contains(it) }
        }
    }
}

internal object PhoneAutomationRecorder {
    private val _state = MutableStateFlow(PhoneRecorderState())
    val state: StateFlow<PhoneRecorderState> = _state.asStateFlow()

    private val lock = Any()
    private var buffer = RecorderSessionBuffer()
    private var imePackages: Set<String> = emptySet()
    private var launchablePackages: Set<String> = emptySet()

    fun start(service: PaAccessibilityService) {
        PhoneAgentEngine.stop()
        val imes = runCatching {
            val imm = service.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.mapNotNull { it.packageName }?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val launchables = runCatching {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            service.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .mapNotNull { it.activityInfo?.packageName }
                .toSet()
        }.getOrDefault(emptySet())

        synchronized(lock) {
            imePackages = imes
            launchablePackages = launchables
            buffer = RecorderSessionBuffer()
        }
        applyRecorderServiceFlags(service, recording = true)
        _state.value = PhoneRecorderState(
            recording = true,
            paused = false,
            steps = emptyList(),
            currentAppLabel = "",
            statusHint = "录制中：直接切换到目标 App 操作即可",
            finishedDraft = null,
        )
    }

    fun togglePause() {
        val cur = _state.value
        if (!cur.recording) return
        val nextPaused = !cur.paused
        _state.value = cur.copy(
            paused = nextPaused,
            statusHint = if (nextPaused) "录制已暂停" else "录制继续中…",
        )
    }

    fun stop(service: PaAccessibilityService?): PhoneAgentPreset? {
        if (service != null) {
            applyRecorderServiceFlags(service, recording = false)
        }
        val snapshot: List<PhoneScriptStep>
        val firstApp: String
        synchronized(lock) {
            snapshot = buffer.snapshotSteps()
            firstApp = buffer.firstAppLabel
        }
        val wasRecording = _state.value.recording
        if (!wasRecording && snapshot.isEmpty()) {
            _state.value = PhoneRecorderState()
            return null
        }
        val draft = if (snapshot.isNotEmpty()) {
            PhoneAgentPreset(
                id = "custom_" + UUID.randomUUID().toString().take(8),
                name = sanitizeUtf16("录制·${firstApp.ifBlank { "自动化" }}", 24),
                description = "交互录制生成（共 ${snapshot.size} 步）",
                category = "自定义",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = "",
                steps = snapshot.take(PhoneAgentScriptCodec.MAX_SCRIPT_STEPS),
                builtIn = false,
                createdAt = System.currentTimeMillis(),
                handoffToAi = false,
                allowAiSelfHeal = true,
            )
        } else null
        _state.value = PhoneRecorderState(
            recording = false,
            paused = false,
            steps = emptyList(),
            currentAppLabel = "",
            statusHint = if (draft != null) "已录制 ${draft.steps.size} 步" else "未录制到有效操作",
            finishedDraft = draft,
        )
        if (draft != null) {
            PhoneAgentBus.update { it.copy(lastGeneratedScript = draft) }
        }
        return draft
    }

    fun consumeFinishedDraft(): PhoneAgentPreset? {
        val draft = _state.value.finishedDraft ?: return null
        _state.value = _state.value.copy(finishedDraft = null)
        return draft
    }

    fun onAccessibilityEvent(service: PaAccessibilityService, event: AccessibilityEvent) {
        val cur = _state.value
        if (!cur.recording || cur.paused) return
        val pkg = event.packageName?.toString().orEmpty()
        if (RecorderSessionBuffer.isIgnoredPackage(pkg, service.packageName, imePackages)) return

        val nowMs = System.currentTimeMillis()
        var changed = false
        var appLabelForUi = cur.currentAppLabel
        synchronized(lock) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    val cls = event.className?.toString().orEmpty()
                    val isToastOrDialog = cls.contains("Toast", ignoreCase = true) ||
                        cls.contains("InputMethod", ignoreCase = true)
                    if (!isToastOrDialog) {
                        val isLaunchable = pkg in launchablePackages
                        val appLabel = AppUsageConnector.resolveAppLabel(service.packageManager, pkg)
                        if (isLaunchable) appLabelForUi = appLabel
                        changed = buffer.recordAppWindow(pkg, appLabel, isLaunchable, nowMs)
                    }
                }

                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                    val src = event.source
                    val isPass = event.isPassword || (src?.isPassword == true)
                    val label = extractEventLabel(event, src)
                    val viewId = src?.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty().take(48)
                    val isEditable = src?.isEditable == true
                    val (nx, ny) = normalizedCenter(service, src)
                    changed = buffer.recordClick(
                        pkg = pkg,
                        label = label,
                        viewId = viewId,
                        normX = nx,
                        normY = ny,
                        isLongClick = event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                        isEditable = isEditable,
                        isPassword = isPass,
                        nowMs = nowMs,
                    )
                }

                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    val src = event.source
                    val isPass = event.isPassword || (src?.isPassword == true)
                    val isUserEdit = (src == null || src.isFocused || src.isEditable) &&
                        (event.addedCount > 0 || event.removedCount > 0 || event.beforeText != null)
                    if (isUserEdit) {
                        val liveText = event.text?.joinToString("")?.trim().orEmpty()
                            .ifBlank { src?.text?.toString()?.trim().orEmpty() }
                        val viewId = src?.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty().take(48)
                        changed = buffer.recordTextChanged(
                            pkg = pkg,
                            text = liveText,
                            viewId = viewId,
                            isPassword = isPass,
                            nowMs = nowMs,
                        )
                    }
                }

                AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                    val dy = event.scrollDeltaY
                    val dx = event.scrollDeltaX
                    val dir = when {
                        kotlin.math.abs(dy) >= kotlin.math.abs(dx) -> if (dy < 0) "up" else "down"
                        dx < 0 -> "left"
                        else -> "right"
                    }
                    changed = buffer.recordScroll(pkg, dir, nowMs)
                }
            }
            if (changed || appLabelForUi != cur.currentAppLabel) {
                _state.value = cur.copy(
                    steps = buffer.snapshotSteps(),
                    currentAppLabel = appLabelForUi,
                    statusHint = buffer.lastStatusHint,
                )
            }
        }
    }

    private fun extractEventLabel(event: AccessibilityEvent, src: AccessibilityNodeInfo?): String {
        val eventTexts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val cd = event.contentDescription?.toString()?.trim().orEmpty()
        val srcText = src?.text?.toString()?.trim().orEmpty()
        val srcDesc = src?.contentDescription?.toString()?.trim().orEmpty()
        val direct = listOf(srcText, eventTexts.firstOrNull().orEmpty(), srcDesc, cd)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        if (direct.isNotBlank() || src == null) return direct
        // Descend up to 2 levels for TextView inside clickable ViewGroup
        for (i in 0 until minOf(src.childCount, 4)) {
            val child = src.getChild(i) ?: continue
            val ct = child.text?.toString()?.trim().orEmpty().ifBlank { child.contentDescription?.toString()?.trim().orEmpty() }
            if (ct.isNotBlank()) return ct
            for (j in 0 until minOf(child.childCount, 3)) {
                val gc = child.getChild(j) ?: continue
                val gct = gc.text?.toString()?.trim().orEmpty().ifBlank { gc.contentDescription?.toString()?.trim().orEmpty() }
                if (gct.isNotBlank()) return gct
            }
        }
        return ""
    }

    private fun normalizedCenter(service: PaAccessibilityService, src: AccessibilityNodeInfo?): Pair<Int, Int> {
        if (src == null) return -1 to -1
        val rect = Rect()
        src.getBoundsInScreen(rect)
        if (rect.width() <= 2 || rect.height() <= 2) return -1 to -1
        val dm = service.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1)
        val sh = dm.heightPixels.coerceAtLeast(1)
        val nx = ((rect.centerX() * 1000f) / sw).toInt().coerceIn(0, 1000)
        val ny = ((rect.centerY() * 1000f) / sh).toInt().coerceIn(0, 1000)
        return nx to ny
    }

    private fun applyRecorderServiceFlags(service: PaAccessibilityService, recording: Boolean) {
        runCatching {
            val info = service.serviceInfo ?: AccessibilityServiceInfo()
            if (recording) {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED
                info.notificationTimeout = 80L
            } else {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                info.notificationTimeout = 350L
            }
            service.serviceInfo = info
        }
    }

    suspend fun generalizeWithAi(
        context: Context,
        steps: List<PhoneScriptStep>,
        currentName: String,
        userHint: String = "",
    ): Result<PhoneAgentPreset> = runCatching {
        require(steps.isNotEmpty()) { "当前没有可优化的步骤，请先录制或添加步骤" }
        val appCtx = context.applicationContext ?: context
        val settings = ModelSettings(appCtx)
        val config = runCatching { settings.load() }.getOrNull()
        require(config != null && config.configured) { "尚未配置云端模型 API Key，请先在「设置 → 模型服务」完成配置" }

        val rawStepsJson = PhoneAgentScriptCodec.encodeSteps(steps, pretty = true)
        val userPrompt = buildString {
            append("现有脚本名称：").append(currentName.ifBlank { "未命名自动化" }).append("\n")
            if (userHint.isNotBlank()) append("用户补充说明：").append(userHint).append("\n")
            append("原始录制步骤 JSON：\n").append(rawStepsJson)
        }
        val raw = withContext(Dispatchers.IO) {
            CloudModel(settings).complete(
                config = config,
                messages = listOf(
                    CloudModel.Message("system", GENERALIZE_SYSTEM_PROMPT),
                    CloudModel.Message("user", userPrompt),
                ),
                jsonObject = true,
                scene = "phone_agent_generalize",
            )
        }
        val cleaned = raw.trim()
            .let { Regex("^```(?:json)?\\s*\\n?([\\s\\S]*?)\\n?```$", RegexOption.IGNORE_CASE).matchEntire(it)?.groupValues?.get(1) ?: it }
            .let { s ->
                val start = s.indexOf('{')
                val end = s.lastIndexOf('}')
                if (start >= 0 && end > start) s.substring(start, end + 1) else s
            }
        val obj = Json { ignoreUnknownKeys = true }.parseToJsonElement(cleaned) as? JsonObject
            ?: error("AI 未返回有效的 JSON 对象")
        val stepsArr = obj["steps"] as? JsonArray ?: error("AI 返回中缺少 steps 数组")
        val parsedSteps = PhoneAgentScriptCodec.parseSteps(stepsArr.toString()).getOrThrow()
        val vars = PhoneAgentScriptCodec.decodeVariables(obj["variables"] as? JsonArray)
        val name = ((obj["script_name"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["scriptName"] as? JsonPrimitive)?.contentOrNull).orEmpty().trim()
        val desc = (obj["description"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val handoff = (obj["handoff_to_ai"] as? JsonPrimitive)?.booleanOrNull
            ?: (obj["handoffToAi"] as? JsonPrimitive)?.booleanOrNull ?: false

        PhoneAgentPreset(
            id = "",
            name = name.ifBlank { currentName.ifBlank { "智能自动化脚本" } }.take(32),
            description = desc.ifBlank { "AI 泛化优化（${parsedSteps.size} 步）" }.take(120),
            category = "自定义",
            mode = PhoneAgentMode.SCRIPT_AUTO,
            prompt = userHint,
            steps = parsedSteps,
            builtIn = false,
            handoffToAi = handoff,
            variables = vars,
            allowAiSelfHeal = true,
        )
    }

    private const val GENERALIZE_SYSTEM_PROMPT = """你是 Android 手机自动化脚本优化专家。你会收到用户手工录制的一系列操作步骤，请将其整理为稳定、可复用的自动化脚本。
必须且只能返回一个合法 JSON 对象：
{
  "script_name": "4~12字清晰脚本名",
  "description": "一句简要说明",
  "handoff_to_ai": false,
  "variables": [{"name":"变量名","label":"中文提示","defaultValue":"原输入值"}],
  "steps": [...]
}
优化规则：
1. 清理明显误触或连续冗余的重复步骤。
2. 保留 open_app 后的合理 wait（或替换为 wait_for_text 等待关键界面出现）。
3. 优先保留 click_text / click_id / input_text / long_press / swipe / wait_for_text 等抗分辨率偏移的语义动作；仅无文本无语义ID时保留 tap_xy。
4. 把具体搜索词、发送文本、联系人名称等可复用字段抽成 {{变量名}}（最多3个，不要强行抽固定按钮名），并在 variables 中填入原值为 defaultValue。
5. 涉及点击「发送 / 确认支付 / 删除 / 提交订单」的步骤必须保留或补全 "needs_confirm": true。
6. steps 总数不超过 40 步。"""
}
