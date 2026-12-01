package ai.pa.android.local

import ai.pa.android.BuildConfig
import ai.pa.android.MainActivity
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.math.abs

internal data class CapturedUiNode(
    val id: Int,
    val role: String,
    val text: String,
    val desc: String,
    val clickable: Boolean,
    val editable: Boolean,
    val bounds: Rect,
    val viewId: String = "",
    val checked: Boolean = false,
    val selected: Boolean = false,
    val scrollable: Boolean = false,
    val normX: Int = -1,
    val normY: Int = -1,
) {
    fun displayLabel(): String = listOf(text, desc).filter { it.isNotBlank() }.distinct().joinToString(" / ")

    fun toPromptLine(): String {
        val label = sanitizeUtf16(displayLabel(), 60)
        val flags = buildList {
            if (clickable) add("可点")
            if (editable) add("可输入")
            if (checked) add("已勾选")
            if (selected) add("已选中")
            if (scrollable) add("可滚动")
        }.joinToString(",")
        val idPart = if (viewId.isNotBlank()) " id=$viewId" else ""
        val coordPart = if (normX in 0..1000 && normY in 0..1000) " ($normX,$normY)" else ""
        val flagPart = if (flags.isNotBlank()) " ($flags)" else ""
        return "[$id] $role \"$label\"$idPart$coordPart$flagPart"
    }
}

private val SPARK_DAY_NUMBER_RE = Regex("^\\d{1,5}$")
private val SPARK_ONLY_GOAL_RE = Regex("(?:有火花|带火花|火花标识|续火花|没有火花.{0,8}(?:不用|不续|不要|跳过)|无火花.{0,8}(?:不用|不续|不要|跳过))")
private val ALL_FRIENDS_OVERRIDE_RE = Regex("所有好友|全部好友|每个人|不管有没有火花|没火花也发|全部转发")
private val SHARE_ROW_ACTION_WORDS = setOf("分享", "捎句话", "已分享", "已发送", "去聊天")

internal fun rowHasSparkIndicator(siblings: List<CapturedUiNode>): Boolean {
    if (siblings.any { it.displayLabel().contains("🔥") || it.displayLabel().contains("火花") }) {
        return true
    }
    return siblings.drop(1).any { SPARK_DAY_NUMBER_RE.matches(it.text.trim()) }
}

internal fun isSparkOnlyGoal(goal: String): Boolean =
    SPARK_ONLY_GOAL_RE.containsMatchIn(goal) && !ALL_FRIENDS_OVERRIDE_RE.containsMatchIn(goal)

internal data class SparkShareListAnalysis(
    val isShareList: Boolean,
    val pendingSparkItems: List<String>,
    val alreadySharedCount: Int,
    val nonSparkShareCount: Int,
    val sparkRowsOnScreen: Int,
)

internal fun analyzeSparkShareList(dump: StructuredScreenDump): SparkShareListAnalysis {
    val shareListRows = dump.nodes.filter { it.text.trim() in SHARE_ROW_ACTION_WORDS }
    if (shareListRows.size < 2) {
        return SparkShareListAnalysis(false, emptyList(), 0, 0, 0)
    }
    val pendingSparkItems = mutableListOf<String>()
    var alreadySharedCount = 0
    var nonSparkShareCount = 0
    var sparkRowsOnScreen = 0
    for (rowNode in shareListRows) {
        val siblings = dump.sameRowLeftSiblings(rowNode)
        if (siblings.isEmpty() || siblings.any { it.text.trim() == "取消" }) continue
        val hasSpark = rowHasSparkIndicator(siblings)
        val isPending = rowNode.text.trim() == "分享"
        if (hasSpark) sparkRowsOnScreen++
        when {
            isPending && hasSpark -> {
                val friendName = sanitizeUtf16(siblings.first().displayLabel(), 16)
                pendingSparkItems += "#${rowNode.id} $friendName"
            }
            isPending && !hasSpark -> nonSparkShareCount++
            else -> alreadySharedCount++
        }
    }
    return SparkShareListAnalysis(
        isShareList = true,
        pendingSparkItems = pendingSparkItems,
        alreadySharedCount = alreadySharedCount,
        nonSparkShareCount = nonSparkShareCount,
        sparkRowsOnScreen = sparkRowsOnScreen,
    )
}

internal fun shouldBlockNonSparkShareClick(
    goal: String,
    action: String,
    targetNode: CapturedUiNode?,
    dump: StructuredScreenDump,
): Boolean {
    if (PhoneAgentSafety.canonicalAction(action) != "click_node" || targetNode == null) return false
    if (targetNode.text.trim() != "分享") return false
    if (!isSparkOnlyGoal(goal)) return false
    val shareListCount = dump.nodes.count { it.text.trim() in SHARE_ROW_ACTION_WORDS }
    if (shareListCount < 2) return false
    val siblings = dump.sameRowLeftSiblings(targetNode)
    if (siblings.isEmpty() || siblings.any { it.text.trim() == "取消" }) return false
    return !rowHasSparkIndicator(siblings)
}

internal fun buildSparkShareGuidance(
    goal: String,
    dump: StructuredScreenDump,
    swipeDownCount: Int,
    consecutiveNoNewSparkSwipes: Int,
    unchangedStreak: Int,
): String {
    if (!isSparkOnlyGoal(goal)) return ""
    val a = analyzeSparkShareList(dump)
    if (!a.isShareList) return ""
    return when {
        a.pendingSparkItems.isNotEmpty() ->
            "【转发列表自动核验】当前屏有 ${a.pendingSparkItems.size} 位带火花标识且待转发好友：${a.pendingSparkItems.joinToString("、")}。请优先按顺序点击其中首位精确 node_id；严禁点击标注「无火花标识」的行（共 ${a.nonSparkShareCount} 行）！"
        swipeDownCount == 0 ->
            "【转发列表自动核验】当前屏带火花好友均已转发完成，但尚未向下翻页核查！好友列表下方常有更多带火花好友（中间会夹杂普通好友或群聊），必须先执行 swipe(direction=\"down\") 查看下方，严禁直接返回 done！"
        unchangedStreak >= 1 || consecutiveNoNewSparkSwipes >= 2 ->
            "【转发列表自动核验】已向下翻页核查，连续多屏未发现新的带火花标识待转发好友（或已到达底部），其余均为无火花标识好友无需转发，请立即返回 action=\"done\" 汇报全部带火花好友均已续完！"
        else ->
            "【转发列表自动核验】当前屏已无待转发的带火花好友（剩余 ${a.nonSparkShareCount} 行均无火花标识，严禁点击）。请再执行一次 swipe(direction=\"down\") 确认下方是否还有带火花好友；若下一屏仍无带火花好友即可直接 done。"
    }
}

internal data class StructuredScreenDump(
    val packageName: String,
    val appName: String,
    val nodes: List<CapturedUiNode>,
) {
    fun sameRowLeftSiblings(node: CapturedUiNode): List<CapturedUiNode> {
        if (node.normY !in 0..1000 || node.normX !in 1..1000) return emptyList()
        return nodes
            .filter { other ->
                other.id != node.id &&
                    other.normY in 0..1000 &&
                    kotlin.math.abs(other.normY - node.normY) <= 32 &&
                    other.normX in 0 until node.normX &&
                    other.displayLabel().isNotBlank()
            }
            .sortedBy { it.normX }
    }

    fun fingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val raw = buildString {
            append(packageName).append('|').append(nodes.size)
            nodes.take(40).forEach { n ->
                append('\n')
                    .append(n.role).append('|')
                    .append(n.text).append('|')
                    .append(n.desc).append('|')
                    .append(n.viewId).append('|')
                    .append(n.normX).append(',').append(n.normY).append('|')
                    .append(n.checked).append('|').append(n.selected).append('|')
                    .append(n.bounds.left).append(',').append(n.bounds.top).append(',')
                    .append(n.bounds.right).append(',').append(n.bounds.bottom)
            }
        }
        return digest.digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun formatPromptLines(): List<String> {
        val rowActionWords = setOf(
            "分享", "捎句话", "已分享", "已发送", "发送", "去聊天",
            "关注", "已关注", "回关", "删除", "移除", "选择", "添加", "领取", "打开", "进入",
        )
        val repeatedLabels = nodes
            .map { it.text.trim() }
            .filter { it.isNotBlank() && it.length <= 10 }
            .groupingBy { it }
            .eachCount()
            .filterValues { it >= 2 }
            .keys
        return nodes.map { node ->
            val base = node.toPromptLine()
            val trimmed = node.text.trim()
            val siblings = sameRowLeftSiblings(node)
            when {
                trimmed in SHARE_ROW_ACTION_WORDS && siblings.isNotEmpty() -> {
                    val labels = siblings.mapIndexed { idx, other ->
                        val rawText = other.text.trim()
                        if (idx > 0 && SPARK_DAY_NUMBER_RE.matches(rawText)) {
                            "火花天数=$rawText"
                        } else {
                            sanitizeUtf16(other.displayLabel(), 32)
                        }
                    }.distinct().take(3).toMutableList()
                    if (!rowHasSparkIndicator(siblings) && siblings.none { it.text.trim() == "取消" }) {
                        labels += "无火花标识"
                    }
                    "$base [同行: ${labels.joinToString(" | ")}]"
                }
                trimmed in repeatedLabels && (node.normX >= 550 || trimmed in rowActionWords) && siblings.isNotEmpty() -> {
                    val labels = siblings
                        .map { sanitizeUtf16(it.displayLabel(), 32) }
                        .distinct()
                        .take(3)
                    "$base [同行: ${labels.joinToString(" | ")}]"
                }
                else -> base
            }
        }
    }

    fun toPromptText(): String {
        if (nodes.isEmpty()) return "当前应用：$appName ($packageName)\n（当前界面未检测到可读控件）"
        val rowActionWords = setOf(
            "分享", "捎句话", "已分享", "已发送", "发送", "去聊天",
            "关注", "已关注", "回关", "删除", "移除", "选择", "添加", "领取", "打开", "进入",
        )
        val repeatedLabels = nodes
            .map { it.text.trim() }
            .filter { it.isNotBlank() && it.length <= 10 }
            .groupingBy { it }
            .eachCount()
            .filterValues { it >= 2 }
            .keys
        val body = formatPromptLines().joinToString("\n")
        val hasDupButtons = nodes.filter { it.clickable && it.text.isNotBlank() }
            .groupingBy { it.text }
            .eachCount()
            .any { it.value >= 2 } || repeatedLabels.any { it in rowActionWords }
        val dupHint = if (hasDupButtons) {
            "\n（提示：多个同名按钮如「分享」请务必核对末尾 [同行: ...] 中的好友名称与 y 坐标，用该行精确 node_id 执行 click_node，切勿跨行误点或重复点击「捎句话/已分享」行）"
        } else ""
        return "当前应用：$appName ($packageName)\n界面元素（共 ${nodes.size} 项，坐标为 0..1000 归一化位置）：\n$body$dupHint"
    }
}

internal data class PhoneAgentActionPlan(
    val say: String = "",
    val action: String = "done",
    val nodeId: Int = -1,
    val text: String = "",
    val needsConfirm: Boolean = false,
    val x: Int = -1,
    val y: Int = -1,
    val endX: Int = -1,
    val endY: Int = -1,
    val viewId: String = "",
    val direction: String = "",
    val targetText: String = "",
    val durationMs: Long = 0L,
    val timeoutMs: Long = 5000L,
) {
    fun toScriptStep(): PhoneScriptStep = PhoneScriptStep(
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
        needsConfirm = needsConfirm,
        note = say.take(120),
    )
}

internal data class PhoneAgentLogItem(
    val id: String = UUID.randomUUID().toString().take(8),
    val role: String, // "user" | "agent" | "step" | "error"
    val text: String,
    val time: String = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
)

internal data class PendingHighRiskConfirm(
    val summary: String,
    val plan: PhoneAgentActionPlan,
)

internal data class PhoneAgentDebugEvent(
    val time: String = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")),
    val phase: String,
    val summary: String,
    val detail: String = "",
)

internal data class PendingVariablePrompt(
    val preset: PhoneAgentPreset,
    val variables: List<PhoneScriptVariable>,
    val triggerSource: String,
)

internal data class PendingScheduleCountdown(
    val presetId: String,
    val presetName: String,
    val secondsLeft: Int,
)

internal data class PendingManualTakeover(
    val reason: String,
    val detail: String,
)

internal data class PendingAppFenceConfirm(
    val packageName: String,
    val appLabel: String,
    val reason: String,
)

internal data class PhoneAgentUiState(
    val running: Boolean = false,
    val overlayVisible: Boolean = false,
    val expanded: Boolean = false,
    val statusText: String = "就绪",
    val messages: List<PhoneAgentLogItem> = emptyList(),
    val debugEvents: List<PhoneAgentDebugEvent> = emptyList(),
    val pendingConfirm: PendingHighRiskConfirm? = null,
    val pendingTakeover: PendingManualTakeover? = null,
    val pendingAppFence: PendingAppFenceConfirm? = null,
    val pendingVarPrompt: PendingVariablePrompt? = null,
    val pendingCountdown: PendingScheduleCountdown? = null,
    val pendingUnlockPrompt: PendingUnlockAutomation? = null,
    val mode: PhoneAgentMode = PhoneAgentMode.SCRIPT_AUTO,
    val quizContinuous: Boolean = true,
    val quizKbScope: String = "",
    val stepProgress: String = "",
    val lastGeneratedScript: PhoneAgentPreset? = null,
    val presetsVersion: Int = 0,
)

internal data class PhoneAgentRunResult(
    val ok: Boolean,
    val summary: String,
    val trace: List<String>,
    val needsSetup: Boolean = false,
)

internal object PhoneAgentBus {
    private val _state = MutableStateFlow(PhoneAgentUiState())
    val state: StateFlow<PhoneAgentUiState> = _state.asStateFlow()

    @Volatile
    private var confirmDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    private var takeoverDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    private var appFenceDeferred: CompletableDeferred<Boolean>? = null

    fun update(transform: (PhoneAgentUiState) -> PhoneAgentUiState) {
        _state.value = transform(_state.value)
    }

    fun syncMode(mode: PhoneAgentMode) {
        update { it.copy(mode = mode) }
    }

    fun notifyPresetsChanged() {
        update { it.copy(presetsVersion = it.presetsVersion + 1) }
    }

    fun appendMessage(role: String, text: String) {
        val clean = sanitizeUtf16(text.trim())
        if (clean.isBlank()) return
        update { cur -> cur.copy(messages = (cur.messages + PhoneAgentLogItem(role = role, text = clean)).takeLast(45)) }
    }

    fun appendDebug(phase: String, summary: String, detail: String = "") {
        val cleanSum = sanitizeUtf16(summary.trim(), 240)
        if (cleanSum.isBlank()) return
        val cleanDet = sanitizeUtf16(detail.trim(), 1600)
        val item = PhoneAgentDebugEvent(phase = phase.take(24), summary = cleanSum, detail = cleanDet)
        update { cur -> cur.copy(debugEvents = (cur.debugEvents + item).takeLast(40)) }
    }

    fun clearMessages() {
        PhoneAgentEngine.clearGoalMemory()
        update {
            it.copy(
                messages = emptyList(),
                debugEvents = emptyList(),
                pendingConfirm = null,
                stepProgress = "",
                lastGeneratedScript = null,
                statusText = if (it.running) it.statusText else "就绪",
            )
        }
    }

    fun exportMessagesText(): String {
        val msgs = _state.value.messages
        if (msgs.isEmpty()) return ""
        return msgs.joinToString("\n") { m ->
            val roleTag = when (m.role) {
                "user" -> "你"
                "step" -> "执行"
                "error" -> "错误"
                else -> "助理"
            }
            "[${m.time}] $roleTag: ${m.text}"
        }
    }

    fun exportDebugReport(context: Context): String {
        val st = _state.value
        val modelView = runCatching { ModelSettings(context).view() }.getOrNull()
        val accEnabled = runCatching { AccessibilityAgentPrefs(context).isEnabled() }.getOrDefault(false)
        val svcConnected = ScreenPerceptionBridge.currentService() != null
        return buildString {
            append("=== 个人助理 · 手机操控 Agent 诊断包 ===\n")
            append("App: v").append(BuildConfig.VERSION_NAME).append(" (code=").append(BuildConfig.VERSION_CODE).append(")\n")
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" | SDK=").append(Build.VERSION.SDK_INT).append('\n')
            append("Mode: ").append(st.mode.label).append(" (").append(st.mode.code).append(") | AccessibilityPref=").append(accEnabled).append(" | ServiceConnected=").append(svcConnected).append('\n')
            if (modelView != null) {
                append("Model: ").append(modelView.model).append(" | VisionModel: ").append(modelView.visionModel.ifBlank { "<未配置>" }).append('\n')
            }
            st.lastGeneratedScript?.let { preset ->
                append("\n--- 待保存/最近脚本 (${preset.name}) ---\n")
                append(PhoneAgentScriptCodec.encodeSteps(preset.steps, pretty = true)).append('\n')
            }
            append("\n--- 悬浮窗对话记录 (${st.messages.size} 条) ---\n")
            append(exportMessagesText().ifBlank { "<空>" }).append('\n')
            append("\n--- 底层飞行记录 (${st.debugEvents.size} 条) ---\n")
            if (st.debugEvents.isEmpty()) {
                append("<无>\n")
            } else {
                st.debugEvents.forEachIndexed { idx, ev ->
                    append("#").append(idx + 1).append(" [").append(ev.time).append("][").append(ev.phase).append("] ").append(ev.summary).append('\n')
                    if (ev.detail.isNotBlank()) {
                        append(ev.detail).append("\n---\n")
                    }
                }
            }
        }
    }

    private fun safeClipText(raw: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (raw.length <= maxChars) return raw
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(raw[end - 1])) {
            end--
        }
        return raw.substring(0, end.coerceAtLeast(0))
    }

    fun exportMessagesForClipboard(maxChars: Int = 3600): String {
        val msgs = _state.value.messages
        if (msgs.isEmpty() || maxChars <= 0) return ""
        val lines = msgs.map { m ->
            val roleTag = when (m.role) {
                "user" -> "你"
                "step" -> "执行"
                "error" -> "错误"
                else -> "助理"
            }
            "[${m.time}] $roleTag: ${m.text}"
        }
        val full = lines.joinToString("\n")
        if (full.length <= maxChars) return full

        // Keep newest lines so clipboard paste stays fast and never crashes WeChat.
        val kept = ArrayDeque<String>()
        var used = 0
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            val addLen = if (kept.isEmpty()) line.length else line.length + 1
            if (used + addLen <= maxChars) {
                kept.addFirst(line)
                used += addLen
            } else {
                break
            }
        }
        if (kept.isEmpty()) {
            val latest = lines.last()
            val tailNote = "\n…(已截断，完整记录请用「发 .txt 文件」)"
            return if (maxChars > tailNote.length + 32) {
                safeClipText(latest, maxChars - tailNote.length) + tailNote
            } else {
                safeClipText(latest, maxChars)
            }
        }
        val omitted = lines.size - kept.size
        val header = "[已省略早期 ${omitted} 条，完整日志请用「发 .txt 文件」]\n"
        while (kept.size > 1 && header.length + used > maxChars) {
            val removed = kept.removeFirst()
            used -= (removed.length + 1)
        }
        val body = kept.joinToString("\n")
        return if (header.length + body.length <= maxChars) {
            header + body
        } else {
            safeClipText(body, maxChars)
        }
    }

    fun exportCompactDebugForClipboard(context: Context, maxChars: Int = 3600): String {
        if (maxChars <= 0) return ""
        val st = _state.value
        val modelView = runCatching { ModelSettings(context).view() }.getOrNull()
        val accEnabled = runCatching { AccessibilityAgentPrefs(context).isEnabled() }.getOrDefault(false)
        val svcConnected = ScreenPerceptionBridge.currentService() != null

        val header = buildString {
            append("=== 个人助理 · 手机操控精简诊断 ===\n")
            append("App: v").append(BuildConfig.VERSION_NAME).append(" (code=").append(BuildConfig.VERSION_CODE).append(")\n")
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" | SDK=").append(Build.VERSION.SDK_INT).append('\n')
            append("Mode: ").append(st.mode.label).append(" (").append(st.mode.code)
            append(") | AccPref=").append(accEnabled).append(" | Svc=").append(svcConnected).append('\n')
            if (modelView != null) {
                append("Model: ").append(modelView.model).append(" | Vision=").append(modelView.visionModel.ifBlank { "<未配置>" }).append('\n')
            }
            st.lastGeneratedScript?.let { preset ->
                append("Script: ").append(preset.name).append(" (").append(preset.steps.size).append(" steps)\n")
            }
            append("Counts: msgs=").append(st.messages.size).append(", events=").append(st.debugEvents.size).append('\n')
            append("提示: 已省略控件树与原始JSON以防微信卡死，完整排查请点「发 .txt 文件」。\n")
        }

        if (header.length >= maxChars) {
            return safeClipText(header, maxChars)
        }

        val remaining = maxChars - header.length
        val eventsSection = buildString {
            append("\n--- 最近轨迹摘要 ---\n")
            val recent = st.debugEvents.takeLast(12)
            if (recent.isEmpty()) {
                append("<无>\n")
            } else {
                val startIdx = st.debugEvents.size - recent.size
                recent.forEachIndexed { offset, ev ->
                    val cleanSummary = ev.summary.replace('\n', ' ').take(120)
                    append("#").append(startIdx + offset + 1).append(" [").append(ev.time).append("][").append(ev.phase).append("] ")
                        .append(cleanSummary).append('\n')
                }
            }
        }

        val dialogBudget = (remaining - eventsSection.length - 32).coerceAtLeast(0)
        val dialogSection = if (dialogBudget >= 120) {
            "\n--- 最近对话 ---\n" + exportMessagesForClipboard(dialogBudget).ifBlank { "<空>" }
        } else {
            ""
        }

        val combined = header + eventsSection + dialogSection
        return safeClipText(combined, maxChars)
    }

    fun shareDebugReportAsTxtFile(context: Context): Result<File> = runCatching {
        val dir = File(context.cacheDir, "agent_logs").apply { mkdirs() }
        val stale = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        stale.drop(3).forEach { runCatching { it.delete() } }

        val outFile = File(dir, "pa-agent-debug-${System.currentTimeMillis()}.txt")
        outFile.writeText(exportDebugReport(context), Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "个人助理手机操控完整诊断日志 (.txt)")
            putExtra(Intent.EXTRA_TEXT, "见附件 .txt 完整诊断日志（含控件树与原始 JSON）。")
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("pa_agent_debug_txt", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "分享手机操控诊断日志 (.txt)").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(chooser)
        outFile
    }

    suspend fun awaitUserConfirmation(confirm: PendingHighRiskConfirm): Boolean {
        val d = CompletableDeferred<Boolean>()
        confirmDeferred?.cancel()
        confirmDeferred = d
        update { it.copy(pendingConfirm = confirm, statusText = "等待高风险确认", stepProgress = "") }
        return try {
            d.await()
        } finally {
            confirmDeferred = null
            update { it.copy(pendingConfirm = null) }
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        confirmDeferred?.complete(approved)
    }

    suspend fun awaitManualTakeover(takeover: PendingManualTakeover): Boolean {
        val d = CompletableDeferred<Boolean>()
        takeoverDeferred?.cancel()
        takeoverDeferred = d
        update { it.copy(pendingTakeover = takeover, statusText = "等待人工接管", stepProgress = "") }
        return try {
            d.await()
        } finally {
            takeoverDeferred = null
            update { it.copy(pendingTakeover = null) }
        }
    }

    fun resolveTakeover(resume: Boolean) {
        takeoverDeferred?.complete(resume)
    }

    suspend fun awaitAppFenceOverride(confirm: PendingAppFenceConfirm): Boolean {
        val d = CompletableDeferred<Boolean>()
        appFenceDeferred?.cancel()
        appFenceDeferred = d
        update { it.copy(pendingAppFence = confirm, statusText = "安全围栏拦截", stepProgress = "") }
        return try {
            d.await()
        } finally {
            appFenceDeferred = null
            update { it.copy(pendingAppFence = null) }
        }
    }

    fun resolveAppFenceOverride(allowOnce: Boolean) {
        appFenceDeferred?.complete(allowOnce)
    }
}

private val CONTINUATION_CMD_RE = Regex("^(继续|接着|下一步|下一个|继续执行|继续转发|继续吧|再试|重试|再试一次|好的|好)[。！!~～]*$")
private val MID_FLIGHT_CORRECTION_RE = Regex(
    "(?:不要|别再|别点|别续|不能|不用|无需|不该|错了|点错了|全乱了|乱了|跳过|换个|停止|停下|怎么不|为什么不|为啥不|你怎么还|怎么还|万一有人|下面还有|下面有人|往下滑|继续滑|向上滑|往上滑|没有火花|无火花|只给|只要|只续|只转|漏了|划过头|滑过头)"
)
private val NEW_TASK_INTENT_RE = Regex("^(?:打开|启动|帮我打开|进入|去|按以下流程|设计脚本|写个脚本|新建脚本|帮我查|搜索|查一下|总结)")
private val SHARE_TASK_GOAL_RE = Regex("转发|分享|续火花|火花")
private val EXPLICIT_NOTE_INTENT_RE = Regex("(?:点击|发个|填|用)捎句话|带句话|留言")
private val ALREADY_SHARED_LABEL_RE = Regex("^(捎句话|已分享|已发送|去聊天|已转发)$")

internal fun isContinuationCommand(text: String): Boolean {
    val clean = text.trim()
    return clean.isNotEmpty() && clean.length <= 14 && CONTINUATION_CMD_RE.matches(clean)
}

internal fun isMidFlightCorrection(text: String): Boolean {
    val clean = text.trim()
    return clean.isNotEmpty() && clean.length <= 100 &&
        !NEW_TASK_INTENT_RE.containsMatchIn(clean) &&
        MID_FLIGHT_CORRECTION_RE.containsMatchIn(clean)
}

internal fun shouldBlockAlreadySharedClick(goal: String, action: String, targetLabel: String): Boolean {
    val canon = PhoneAgentSafety.canonicalAction(action)
    if (canon !in setOf("click_node", "click_text", "click_id")) return false
    if (!SHARE_TASK_GOAL_RE.containsMatchIn(goal)) return false
    if (EXPLICIT_NOTE_INTENT_RE.containsMatchIn(goal)) return false
    return ALREADY_SHARED_LABEL_RE.matches(targetLabel.trim())
}

internal object PhoneAgentEngine {
    private const val MAX_STEP_BY_STEP = 30
    private const val MAX_HEAL_STEPS = 14
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var countdownJob: Job? = null
    @Volatile
    private var lastSubstantiveGoal: String = ""
    private val sessionConstraints = mutableListOf<String>()

    fun clearGoalMemory() {
        lastSubstantiveGoal = ""
        synchronized(sessionConstraints) {
            sessionConstraints.clear()
        }
    }

    internal const val READ_ONLY_SYSTEM_PROMPT = """你是运行在用户 Android 手机上的「只读观察 Agent」。
当前处于【只读模式】：严禁执行任何点击、输入、滑动或应用切换！
必须且只能返回一个合法 JSON 对象：
{"say":"结合当前屏幕控件（如有视觉截图则结合画面文字）给用户的清晰、准确的中文总结或回答","action":"done"}"""

    internal const val STEP_SYSTEM_PROMPT = """你是运行在用户 Android 手机上的「稳妥单步 GUI 操控 Agent」（观察屏幕 → 精准决策 → 单步执行）。
每轮你会收到：1) 用户目标指令与近期悬浮窗对话上下文；2) 已执行步骤与结果轨迹；3) 当前活动窗口编号控件列表（含 id=资源ID 与 0..1000 归一化中心坐标 (x,y)；无控件页面或卡顿时可能附带屏幕视觉截图）。

必须且只能返回一个合法 JSON 对象：
{
  "say": "给用户看的一句简短自然的中文汇报（正在做什么，或最终结论）",
  "action": "click_node | click_text | click_id | tap_xy | long_press | input_text | submit_ime | swipe | open_app | open_uri | wait | wait_for_text | back | home | recents | notifications | read_screen | done",
  "node_id": -1,
  "text": "",
  "target_text": "",
  "view_id": "",
  "x": -1,
  "y": -1,
  "direction": "down|up|left|right",
  "timeout_ms": 5000,
  "needs_confirm": false
}

【核心操控策略】
1. 积极执行、绝不无故拒答：打开应用、点「消息」、识别列表、长按消息、点「转发」、选好友、向输入框填草稿均属安全前置动作，应立即执行，严禁因后续可能发送消息而拒绝任务或让用户自己手动点！
2. 必须完整达成全部目标才准 done：在返回 action="done" 前，务必逐项对照【原定完整任务目标】（例如若还要求“长按刚发出的火花消息 → 选择转发 → 依此转发给其余有火花标识的好友”，给第1位发完绝不能提前 done，必须继续 long_press 刚才发出的🔥消息气泡并推进转发！）。
3. 批量转发/分享状态识别（极其重要）：在抖音等转发面板中，某位好友右侧按钮只要从「分享」变成「捎句话 / 已分享 / 已发送 / 去聊天」，就代表该好友已经转发成功！绝对禁止再点「捎句话」或重复点同一行（点「捎句话」会直接关闭转发面板跳回聊天页！）。列表出现多个「分享」按钮时，严禁用模糊 click_text("分享")，必须严格遵守【转发列表自动核验】并核对控件末尾 [同行: ...] 标注与 y 坐标：凡是标注了「无火花标识」的行（包括像 猎奇(15) 这类群聊或普通无火花好友）在续火花任务中严禁点击！仅点击带火花标识/火花天数的目标好友行精确 node_id；刚发过🔥的第1位好友无需重复转发；当前屏带火花行全部转发完成后，必须按【转发列表自动核验】提示先 swipe(direction="down") 翻页排查下方，严禁第1屏就提前 done；当翻页后连续多屏均无新的待转发带火花好友时再返回 action="done"。
4. 仅高风险终末动作需确认：只有在真正点击「发送」「确认转账」「支付」「提交订单」「删除」等终末高风险按钮这一步才设 needs_confirm=true，引擎会自动弹出确认条。
4. 直接输入文字/表情，勿空点输入框：要向聊天或搜索输入框（如 msg_et、「发消息或按住说话...」）发送消息或火花（如 🔥），必须直接用 action="input_text"（填入 node_id 与 text="🔥"），不要先单独 click_id 或 click_node 空点输入框！输入完成后，下一步点击界面上的发送图标/按钮（click_node / tap_xy，若无“发送”文字可点对应 node_id 图标并设 needs_confirm=true）。
5. 严禁盲点混淆 ID 与避坑：绝不点击无明确文字或描述的陌生短 ID；若【避坑黑名单】列出了刚导致误入弹窗/活动面板并被退回的控件或坐标，严禁再次点击该控件！
6. 滑动方向约定：swipe(direction="down") 表示手指从下往上滑（页面向下翻、桌面底部上拉）；swipe(direction="up") 表示手指从上往下滑（顶部下拉）。
7. 上下文指代解析：当用户说“继续”“下一步”“转发给下一个”等简短指令时，必须结合【原定完整任务目标】与【近期悬浮窗对话上下文】推进原任务，绝不可反问“继续指什么”。
8. 精准定位优先级：优先 click_node / click_text / click_id；若控件缺失或自绘按钮，结合视觉截图用 tap_xy (x,y in 0..1000)。若收到【界面未变化提示】，必须换其他控件、swipe 或 back。
9. 隐私与验证止步：遇到密码、验证码、人脸/指纹或 CAPTCHA 图形滑块，严禁代填或绕过，立即 action="done" 并请用户本人处理。"""

    internal const val SCRIPT_PLANNER_SYSTEM_PROMPT = """你是运行在用户 Android 手机上的「极速脚本规划 Agent」。
当前处于【极速脚本模式】：必须且只能返回一个合法 JSON 对象（严禁输出 JSON 之外的任何解释文字），根据用户指令、近期对话上下文与当前屏幕（含控件或视觉截图），从以下三种 JSON 方案中任选其一：

1) 方式 A — 固定步骤直达脚本（或「前置脚本 + AI 接管动态操作」）：
{
  "say": "简短说明即将执行的方案",
  "mode": "script",
  "script_name": "4~12字简短脚本名",
  "handoff_to_ai": false,
  "steps": [
    {"action":"open_app","text":"抖音"},
    {"action":"wait","duration_ms":2500},
    {"action":"wait_for_text","target_text":"消息","timeout_ms":5000},
    {"action":"click_text","target_text":"消息"}
  ]
}
提示：
- **强制简化应用启动**：哪怕用户口头写了“回到主页→拉抽屉→搜应用→打开抖音”，也一律直接折叠为 {"action":"open_app","text":"抖音"} + {"action":"wait","duration_ms":2500}，禁止规划上滑桌面上抽屉搜应用！
- **动态任务配额移交**：若后续需要结合实时屏幕识别并操作（如识别带火花标记的好友、发🔥、长按转发给其余火花好友），请把固定导航编成 steps 并设 "handoff_to_ai": true，引擎跑完前置脚本后会自动切 AI 看屏推进。

2) 方式 B — 当前已在目标页面，需要边看屏幕边交互（或用户说“继续”/追问“怎么不往下滑？”/“下面有人没续火花怎么办？”/提出纠正要求如“没有火花标识的就不用续”）：
只要任务尚未彻底结束（例如尚未下滑排查下方、或画面上仍有待操作项），严禁返回 action="done" 与用户争辩！必须直接返回首步单步动作（如 swipe / click_node / click_text / input_text / long_press / tap_xy），引擎会立即进入多步观察循环推进任务！例如需要下滑核查下方时直接输出：
{"say":"好的，立即向下滑动排查下方好友","action":"swipe","direction":"down"}

3) 方式 C — 纯读屏问答 / 原定所有任务步骤均已彻底结束（且已充分滑动核查或画面确认无任何遗漏）：
{"say":"最终总结或回答","action":"done"}

可用步骤 action（swipe 中 direction="down" 为页面下翻/底部上拉，"up" 为页面上翻）：
- open_app (text) / open_uri (text: https/http/amapuri/baidumap/tel/mailto)
- click_node (node_id) / click_text (target_text) / click_id (view_id) / tap_xy (x, y in 0..1000) / long_press (node_id 或 target_text 或 x,y)
- input_text (node_id 可选, text) / submit_ime
- swipe (direction: down|up|left|right 或 x,y,end_x,end_y in 0..1000)
- wait (duration_ms) / wait_for_text (target_text, timeout_ms)
- back / home / recents / notifications / read_screen (note)
- if_exists (target_text 或 view_id, then_steps:[...]) / repeat (repeat_count<=5, then_steps:[...])

安全红线：打开 App、进聊天、长按消息、点转发、填草稿均为安全操作，严禁因此拒答；只在真正点击“发送 / 支付 / 转账 / 下单 / 删除 / 卸载”那一步标记 needs_confirm=true。遇到密码/验证码/人脸/图形验证不得规划绕过，直接 done 提示用户。"""

    private const val DRAFT_GENERATOR_SYSTEM_PROMPT = """你是 Android 手机操控预设脚本生成器。
请根据用户用自然语言描述的操作流程，严格生成一条可保存、可重复执行的 JSON 预设脚本：
{
  "say": "简短说明脚本用途",
  "mode": "script",
  "script_name": "4~12字预设名称",
  "handoff_to_ai": true,
  "steps": [
    {"action":"open_app","text":"抖音"},
    {"action":"wait_for_text","target_text":"消息","timeout_ms":5000},
    {"action":"click_text","target_text":"消息"}
  ]
}
规则：
1. 必须且只能输出单个合法 JSON 对象。
2. 优先使用可移植动作（open_app / wait_for_text / wait / click_text / input_text / long_press / swipe / read_screen / if_exists / repeat / back / home），不要写易失效的临时 node_id。
3. 打开应用一律优先用 open_app("应用名")，比回桌面翻找更快更稳。
4. 涉及发送/支付/删除等终末步骤必须标记 "needs_confirm": true。"""

    fun isHighRisk(plan: PhoneAgentActionPlan, targetNode: CapturedUiNode?): Boolean =
        PhoneAgentSafety.isStepHighRisk(plan.toScriptStep(), targetNode)

    fun parsePlan(rawText: String): PhoneAgentActionPlan =
        PhoneAgentScriptCodec.parsePlannerResponse(rawText).singleAction
            ?: PhoneAgentActionPlan(say = rawText.trim().take(300), action = "done")

    fun setMode(context: Context, mode: PhoneAgentMode) {
        PhoneAgentPresetStore(context).setMode(mode)
        PhoneAgentBus.syncMode(mode)
    }

    fun setQuizContinuous(context: Context, continuous: Boolean) {
        PhoneAgentPresetStore(context).setQuizContinuous(continuous)
        PhoneAgentBus.update { it.copy(quizContinuous = continuous) }
    }

    fun cycleQuizKbScope(context: Context): String {
        val store = PhoneAgentPresetStore(context)
        val subjects = runCatching { DocumentKnowledgeBase(context).availableSubjects() }.getOrDefault(emptyList())
        val scopes = listOf(DocumentKnowledgeBase.QUIZ_SCOPE_ALL) + subjects + listOf(DocumentKnowledgeBase.QUIZ_SCOPE_OFF)
        val current = store.getQuizKbScope()
        val idx = scopes.indexOf(current)
        val next = scopes[(idx + 1) % scopes.size]
        store.setQuizKbScope(next)
        PhoneAgentBus.update { it.copy(quizKbScope = next) }
        return when (next) {
            DocumentKnowledgeBase.QUIZ_SCOPE_ALL -> "📚 全部题库"
            DocumentKnowledgeBase.QUIZ_SCOPE_OFF -> "📚 题库关"
            else -> "📚 $next"
        }
    }

    fun stop() {
        PhoneAgentBus.resolveConfirmation(false)
        PhoneAgentBus.resolveTakeover(false)
        PhoneAgentBus.resolveAppFenceOverride(false)
        ScreenPerceptionBridge.currentService()?.setEmergencyKeyFilterActive(false)
        countdownJob?.cancel()
        countdownJob = null
        activeJob?.cancel()
        activeJob = null
        PhoneAgentBus.update {
            it.copy(
                running = false,
                statusText = "已停止",
                stepProgress = "",
                pendingConfirm = null,
                pendingTakeover = null,
                pendingAppFence = null,
                pendingCountdown = null,
                pendingVarPrompt = null,
            )
        }
    }

    internal suspend fun pauseForManualTakeover(
        reason: String,
        detail: String,
        trace: MutableList<String>,
    ): Boolean {
        val msg = "🔐 $reason：$detail"
        trace += msg
        PhoneAgentBus.appendMessage("agent", msg)
        val resumed = PhoneAgentBus.awaitManualTakeover(PendingManualTakeover(reason, detail))
        if (resumed) {
            trace += "▶ 用户已完成人工处理，从断点继续执行"
            PhoneAgentBus.appendMessage("step", "▶ 用户已完成处理，从断点无缝继续执行…")
            delay(450L)
        } else {
            trace += "⏹ 用户在人工接管界面终止了任务"
            PhoneAgentBus.appendMessage("step", "⏹ 已终止当前任务。")
        }
        return resumed
    }

    internal suspend fun ensureAppFenceAllows(
        context: Context,
        packageName: String,
        appLabel: String,
        sessionAllowed: MutableSet<String>,
        trace: MutableList<String>,
    ): Boolean {
        val verdict = PhoneAppSafetyFence.evaluate(context, packageName, appLabel, sessionAllowed)
        if (!verdict.blocked) return true
        trace += "🛡️ 安全围栏拦截「${verdict.appLabel}」：${verdict.reason}"
        PhoneAgentBus.appendMessage("agent", "🛡️ 安全围栏已拦截「${verdict.appLabel}」（${verdict.reason}），请确认是否仅对本次任务临时放行。")
        if (AccessibilityAgentPrefs(context).isOverlayEnabled() && Settings.canDrawOverlays(context)) {
            ScreenPerceptionBridge.showOverlay(startExpanded = true)
        }
        val allowOnce = PhoneAgentBus.awaitAppFenceOverride(
            PendingAppFenceConfirm(
                packageName = verdict.packageName,
                appLabel = verdict.appLabel,
                reason = verdict.reason,
            ),
        )
        if (allowOnce) {
            sessionAllowed.add(verdict.packageName)
            trace += "🔓 已临时放行「${verdict.appLabel}」（仅本次任务）"
            PhoneAgentBus.appendMessage("step", "🔓 已临时放行「${verdict.appLabel}」（仅本次任务有效，支付/密码仍严格把关）")
            return true
        }
        trace += "🛡️ 已按安全围栏终止操作「${verdict.appLabel}」"
        PhoneAgentBus.appendMessage("step", "🛡️ 已按安全围栏终止任务。")
        return false
    }

    private suspend fun tryDismissHarmlessPopup(
        context: Context,
        svc: PaAccessibilityService,
        dump: StructuredScreenDump,
        trace: MutableList<String>,
    ): Boolean {
        if (!PhoneGuardrailPrefs(context).isPopupSkipEnabled()) return false
        val candidate = PhonePopupGuard.findHarmlessDismissTarget(dump) ?: return false
        val label = candidate.node.displayLabel().take(16)
        val ok = svc.performNodeClickOrTap(candidate.node, visualLabel = "跳过弹窗")
        if (ok) {
            val msg = "⚡ 自动跳过${candidate.reason}：「$label」"
            trace += msg
            PhoneAgentBus.appendMessage("step", msg)
            delay(650L)
        }
        return ok
    }

    fun dismissVarPrompt() {
        PhoneAgentBus.update {
            it.copy(
                pendingVarPrompt = null,
                statusText = if (it.running) it.statusText else "就绪",
            )
        }
    }

    fun submitVarPrompt(context: Context, values: Map<String, String>) {
        val pending = PhoneAgentBus.state.value.pendingVarPrompt ?: return
        PhoneAgentBus.update { it.copy(pendingVarPrompt = null) }
        runPreset(
            context = context,
            preset = pending.preset,
            providedArgs = values,
            triggerSource = pending.triggerSource,
            promptVariablesIfNeeded = false,
        )
    }

    fun startScheduledCountdown(context: Context, preset: PhoneAgentPreset) {
        val appCtx = context.applicationContext ?: context
        countdownJob?.cancel()
        if (AccessibilityAgentPrefs(appCtx).isOverlayEnabled() && Settings.canDrawOverlays(appCtx)) {
            ScreenPerceptionBridge.showOverlay(startExpanded = true)
        }
        ScreenPerceptionBridge.currentService()?.setEmergencyKeyFilterActive(PhoneGuardrailPrefs(appCtx).isVolumeStopEnabled())
        countdownJob = scope.launch {
            for (sec in 3 downTo 1) {
                PhoneAgentBus.update {
                    it.copy(
                        pendingCountdown = PendingScheduleCountdown(preset.id, preset.name, sec),
                        statusText = "定时即将执行",
                    )
                }
                delay(1000L)
            }
            PhoneAgentBus.update { it.copy(pendingCountdown = null) }
            runPreset(
                context = appCtx,
                preset = preset,
                triggerSource = "定时",
                promptVariablesIfNeeded = false,
            )
        }
    }

    fun cancelScheduledCountdown(context: Context, runNow: Boolean = false) {
        val appCtx = context.applicationContext ?: context
        val pending = PhoneAgentBus.state.value.pendingCountdown ?: return
        countdownJob?.cancel()
        countdownJob = null
        PhoneAgentBus.update { it.copy(pendingCountdown = null, statusText = if (it.running) it.statusText else "就绪") }
        val preset = PhoneAgentPresetStore(appCtx).findByNameOrId(pending.presetId)
        if (runNow && preset != null) {
            runPreset(appCtx, preset, triggerSource = "定时", promptVariablesIfNeeded = false)
        } else {
            ScreenPerceptionBridge.currentService()?.setEmergencyKeyFilterActive(false)
            PhoneAgentBus.appendMessage("step", "⏹ 已取消「${pending.presetName}」本次定时执行")
            PhoneAgentPresetStore(appCtx).recordPresetRun(
                pending.presetId,
                PhoneAutomationRunRecord(
                    timestampMs = System.currentTimeMillis(),
                    ok = false,
                    summary = "已手动取消定时倒计时",
                    durationMs = 0L,
                    triggerSource = "定时",
                ),
            )
        }
    }

    fun resolveUnlockPrompt(context: Context, runNow: Boolean) {
        val appCtx = context.applicationContext ?: context
        val pending = PhoneAgentBus.state.value.pendingUnlockPrompt ?: return
        PhoneAutomationScheduler.clearPendingUnlock(appCtx, pending.presetId)
        LocalReminderScheduler.cancelNotification(appCtx, PhoneAutomationScheduler.notificationIdFor(pending.presetId))
        PhoneAgentBus.update { it.copy(pendingUnlockPrompt = null, statusText = if (it.running) it.statusText else "就绪") }
        val store = PhoneAgentPresetStore(appCtx)
        val preset = store.findByNameOrId(pending.presetId)
        if (runNow && preset != null) {
            runPreset(appCtx, preset, triggerSource = "解锁补跑", promptVariablesIfNeeded = true)
        } else {
            store.recordPresetRun(
                pending.presetId,
                PhoneAutomationRunRecord(
                    timestampMs = System.currentTimeMillis(),
                    ok = false,
                    summary = "解锁后已跳过本次补跑",
                    durationMs = 0L,
                    triggerSource = "解锁跳过",
                ),
            )
        }
    }

    fun runPreset(
        context: Context,
        preset: PhoneAgentPreset,
        extraGoal: String = "",
        providedArgs: Map<String, String> = emptyMap(),
        triggerSource: String = "手动",
        promptVariablesIfNeeded: Boolean = true,
    ) {
        val vars = PhoneScriptTemplateEngine.extractUserVariables(preset)
        if (promptVariablesIfNeeded && vars.isNotEmpty() && providedArgs.isEmpty()) {
            if (AccessibilityAgentPrefs(context).isOverlayEnabled() && Settings.canDrawOverlays(context)) {
                ScreenPerceptionBridge.showOverlay(startExpanded = true)
            }
            PhoneAgentBus.update {
                it.copy(
                    pendingVarPrompt = PendingVariablePrompt(preset, vars, triggerSource),
                    statusText = "请填写脚本参数",
                )
            }
            return
        }
        val resolvedPreset = PhoneScriptTemplateEngine.applyVariables(preset, providedArgs, context)
        val goal = buildString {
            append("【预设：").append(resolvedPreset.name).append("】")
            val promptPart = resolvedPreset.prompt.ifBlank { resolvedPreset.description }
            if (promptPart.isNotBlank()) append(' ').append(promptPart)
            if (extraGoal.isNotBlank()) append("\n补充要求：").append(extraGoal.trim())
        }
        lastSubstantiveGoal = goal
        synchronized(sessionConstraints) {
            sessionConstraints.clear()
        }
        startExecution(
            context = context,
            displayUserPrompt = goal,
            goalForModel = goal,
            modeOverride = resolvedPreset.mode,
            initialScript = resolvedPreset.steps,
            initialScriptName = resolvedPreset.name,
            initialHandoffToAi = resolvedPreset.handoffToAi,
            presetId = resolvedPreset.id,
            allowAiSelfHeal = resolvedPreset.allowAiSelfHeal,
            triggerSource = triggerSource,
        )
    }

    fun runUserPrompt(context: Context, userPrompt: String, modeOverride: PhoneAgentMode? = null) {
        val clean = userPrompt.trim()
        if (clean.isBlank()) return
        val presetStore = PhoneAgentPresetStore(context)
        val effectiveMode = modeOverride ?: when {
            Regex("答题模式|开启自动答题|打开答题|开始连续.*答题|解答当前.*题").containsMatchIn(clean) -> PhoneAgentMode.QUIZ
            else -> presetStore.getMode()
        }
        val effectiveGoal = when {
            isMidFlightCorrection(clean) && lastSubstantiveGoal.isNotBlank() -> {
                val activeConstraints = synchronized(sessionConstraints) {
                    if (!sessionConstraints.contains(clean)) {
                        sessionConstraints.add(clean)
                        while (sessionConstraints.size > 5) {
                            sessionConstraints.removeAt(0)
                        }
                    }
                    sessionConstraints.toList()
                }
                buildString {
                    append("【原定完整任务目标（必须逐项完成全部要求后才可返回 done）】\n")
                    append(lastSubstantiveGoal)
                    append("\n\n【用户中途纠正/补充约束（必须严格遵守，高于一切默认习惯）】\n")
                    activeConstraints.forEachIndexed { idx, c ->
                        append(idx + 1).append(". ").append(c).append('\n')
                    }
                }.trimEnd()
            }
            isContinuationCommand(clean) && lastSubstantiveGoal.isNotBlank() -> {
                val activeConstraints = synchronized(sessionConstraints) { sessionConstraints.toList() }
                buildString {
                    append("【原定完整任务目标（必须逐项完成全部要求后才可返回 done）】\n")
                    append(lastSubstantiveGoal)
                    if (activeConstraints.isNotEmpty()) {
                        append("\n\n【用户中途纠正/补充约束（必须严格遵守，高于一切默认习惯）】\n")
                        activeConstraints.forEachIndexed { idx, c ->
                            append(idx + 1).append(". ").append(c).append('\n')
                        }
                    }
                    append("\n\n【用户本轮跟进指令】").append(clean)
                }
            }
            else -> {
                lastSubstantiveGoal = clean
                synchronized(sessionConstraints) {
                    sessionConstraints.clear()
                }
                clean
            }
        }
        startExecution(
            context = context,
            displayUserPrompt = clean,
            goalForModel = effectiveGoal,
            modeOverride = effectiveMode,
            initialScript = emptyList(),
            initialScriptName = "",
        )
    }

    suspend fun runAndAwaitSummary(
        context: Context,
        goal: String,
        presetName: String = "",
        modeOverride: PhoneAgentMode? = null,
        providedArgs: Map<String, String> = emptyMap(),
        triggerSource: String = "主对话",
        timeoutMs: Long = 45_000L,
    ): PhoneAgentRunResult {
        val appCtx = context.applicationContext ?: context
        if (!AccessibilityAgentPrefs(appCtx).isEnabled() || ScreenPerceptionBridge.currentService() == null) {
            return PhoneAgentRunResult(
                ok = false,
                summary = "手机操控无障碍服务尚未启用或未连接。请先前往「设置 → 悬浮窗手机操控 Agent」开启权限，然后再试。",
                trace = emptyList(),
                needsSetup = true,
            )
        }
        val store = PhoneAgentPresetStore(appCtx)
        val rawMatched = presetName.takeIf { it.isNotBlank() }?.let { store.findByNameOrId(it) }
        val cleanGoal = goal.trim()
        val matchedPreset = if (rawMatched != null) {
            val autoArgs = PhoneScriptTemplateEngine.extractArgsFromNaturalLanguage(cleanGoal, rawMatched)
            PhoneScriptTemplateEngine.applyVariables(rawMatched, autoArgs + providedArgs, appCtx)
        } else null
        val effectiveMode = modeOverride ?: matchedPreset?.mode ?: store.getMode()
        val display = if (matchedPreset != null) {
            "【预设：${matchedPreset.name}】" + if (cleanGoal.isNotBlank()) " $cleanGoal" else ""
        } else cleanGoal
        val goalForModel = buildString {
            if (matchedPreset != null) {
                append("执行预设「").append(matchedPreset.name).append("」：")
                append(matchedPreset.prompt.ifBlank { matchedPreset.description })
                if (cleanGoal.isNotBlank()) append("\n用户具体目标：").append(cleanGoal)
            } else {
                append(cleanGoal)
            }
        }
        val deferred = CompletableDeferred<PhoneAgentRunResult>()
        startExecution(
            context = appCtx,
            displayUserPrompt = display.ifBlank { "手机操控" },
            goalForModel = goalForModel.ifBlank { "总结当前屏幕" },
            modeOverride = effectiveMode,
            initialScript = matchedPreset?.steps.orEmpty(),
            initialScriptName = matchedPreset?.name.orEmpty(),
            initialHandoffToAi = matchedPreset?.handoffToAi ?: false,
            presetId = matchedPreset?.id.orEmpty(),
            allowAiSelfHeal = matchedPreset?.allowAiSelfHeal ?: true,
            triggerSource = triggerSource,
            onComplete = { res -> if (!deferred.isCompleted) deferred.complete(res) },
        )
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: PhoneAgentRunResult(
                ok = false,
                summary = "手机操控任务仍在执行或超时（已运行超过 ${timeoutMs / 1000} 秒），当前进度可在悬浮窗查看。",
                trace = emptyList(),
            )
    }

    private fun startExecution(
        context: Context,
        displayUserPrompt: String,
        goalForModel: String,
        modeOverride: PhoneAgentMode,
        initialScript: List<PhoneScriptStep>,
        initialScriptName: String,
        initialHandoffToAi: Boolean = false,
        presetId: String = "",
        allowAiSelfHeal: Boolean = true,
        triggerSource: String = "手动",
        onComplete: ((PhoneAgentRunResult) -> Unit)? = null,
    ) {
        stop()
        val appCtx = context.applicationContext ?: context
        val priorMsgs = PhoneAgentBus.state.value.messages
            .filter { it.role in setOf("user", "agent", "step") }
            .takeLast(8)
        val recentDialogContext = if (priorMsgs.isEmpty()) "" else {
            sanitizeUtf16(
                priorMsgs.joinToString("\n") { m ->
                    val tag = when (m.role) {
                        "user" -> "用户"
                        "step" -> "步骤"
                        else -> "助理"
                    }
                    "$tag：${sanitizeUtf16(m.text, 140)}"
                },
                1200,
            )
        }
        PhoneAgentBus.syncMode(modeOverride)
        PhoneAgentBus.update { it.copy(stepProgress = "") }
        PhoneAgentBus.appendMessage("user", displayUserPrompt)

        activeJob = scope.launch {
            val startedAtMs = System.currentTimeMillis()
            val trace = mutableListOf<String>()
            val recordedSteps = mutableListOf<PhoneScriptStep>()
            val visionBlocked = BooleanArray(1)
            val sessionAllowedPackages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            var finalAgentSay = ""
            var finalOk = true
            var hasPlannedScript = false
            PhoneAgentBus.update { it.copy(running = true, statusText = "准备中…") }
            delay(350L)
            try {
                val settings = ModelSettings(appCtx)
                val loadedConfig = runCatching { settings.load() }.getOrNull()
                val needsAiConfig = modeOverride != PhoneAgentMode.SCRIPT_AUTO ||
                    initialScript.isEmpty() ||
                    initialHandoffToAi ||
                    allowAiSelfHeal ||
                    initialScript.any { PhoneAgentSafety.canonicalAction(it.action) == "read_screen" }
                if (needsAiConfig && (loadedConfig == null || !loadedConfig.configured)) {
                    val err = "尚未配置云端模型 API Key，请先在个人助理「设置 → 模型与电脑连接」完成配置。"
                    PhoneAgentBus.appendMessage("error", err)
                    finalOk = false
                    finalAgentSay = err
                    if (presetId.isNotBlank()) {
                        PhoneAgentPresetStore(appCtx).recordPresetRun(
                            presetId,
                            PhoneAutomationRunRecord(System.currentTimeMillis(), false, err.take(120), 0L, triggerSource),
                        )
                    }
                    onComplete?.invoke(PhoneAgentRunResult(false, err, trace, needsSetup = true))
                    return@launch
                }
                val config = loadedConfig ?: ModelConfig()
                val svc = ScreenPerceptionBridge.currentService()
                if (svc == null) {
                    val err = "无障碍服务尚未连接，请在系统无障碍设置中开启「个人助理屏幕感知（实验）」。"
                    PhoneAgentBus.appendMessage("error", err)
                    finalOk = false
                    finalAgentSay = err
                    if (presetId.isNotBlank()) {
                        PhoneAgentPresetStore(appCtx).recordPresetRun(
                            presetId,
                            PhoneAutomationRunRecord(System.currentTimeMillis(), false, err.take(120), 0L, triggerSource),
                        )
                    }
                    onComplete?.invoke(PhoneAgentRunResult(false, err, trace, needsSetup = true))
                    return@launch
                }
                svc.setEmergencyKeyFilterActive(PhoneGuardrailPrefs(appCtx).isVolumeStopEnabled())
                val cloud = CloudModel(settings)

                when (modeOverride) {
                    PhoneAgentMode.QUIZ -> {
                        val continuous = when {
                            Regex("单题|只答当前|仅答本题|只做这题").containsMatchIn(goalForModel) -> false
                            Regex("连答|连续答题").containsMatchIn(goalForModel) -> true
                            else -> PhoneAgentPresetStore(appCtx).isQuizContinuous()
                        }
                        finalAgentSay = PhoneQuizEngine.runQuizSession(
                            context = appCtx,
                            svc = svc,
                            cloud = cloud,
                            config = config,
                            goal = goalForModel,
                            continuous = continuous,
                            trace = trace,
                            visionBlocked = visionBlocked,
                            sessionAllowedPackages = sessionAllowedPackages,
                        )
                    }

                    PhoneAgentMode.READ_ONLY -> {
                        if (initialScript.isNotEmpty() && PhoneAgentSafety.containsMutatingSteps(initialScript)) {
                            val blockedMsg = "当前处于「只读」模式，已阻止包含点击/输入/打开应用的脚本。如需执行请切换到「稳妥」或「脚本」模式。"
                            PhoneAgentBus.appendMessage("error", blockedMsg)
                            finalAgentSay = blockedMsg
                            finalOk = false
                        } else {
                            finalAgentSay = runReadOnlyObserve(svc, cloud, config, goalForModel, trace, recentDialogContext)
                        }
                    }

                    PhoneAgentMode.STEP_BY_STEP -> {
                        if (initialScript.isNotEmpty()) {
                            val scriptRes = executeScriptSteps(
                                appCtx = appCtx,
                                svc = svc,
                                steps = initialScript,
                                goal = goalForModel,
                                trace = trace,
                                scriptLabel = initialScriptName.ifBlank { "预设" },
                                sessionAllowedPackages = sessionAllowedPackages,
                            )
                            if (scriptRes.userCancelled || scriptRes.sensitiveBlocked) {
                                finalAgentSay = scriptRes.message
                                finalOk = false
                            } else if (scriptRes.needsHeal) {
                                if (!allowAiSelfHeal) {
                                    finalAgentSay = "⏹ 纯确定模式已停在阻塞处：${scriptRes.message}"
                                    finalOk = false
                                    PhoneAgentBus.appendMessage("agent", finalAgentSay)
                                } else {
                                    PhoneAgentBus.appendMessage("step", "⚡ ${scriptRes.message}，自动切换 AI 观察继续…")
                                    finalAgentSay = runStepByStepLoop(
                                        appCtx = appCtx,
                                        svc = svc,
                                        cloud = cloud,
                                        config = config,
                                        goal = goalForModel,
                                        trace = trace,
                                        maxSteps = MAX_HEAL_STEPS,
                                        healNote = scriptRes.message,
                                        recordedSteps = recordedSteps,
                                        recentContext = recentDialogContext,
                                        sessionAllowedPackages = sessionAllowedPackages,
                                    )
                                }
                            } else {
                                finalAgentSay = runStepByStepLoop(
                                    appCtx = appCtx,
                                    svc = svc,
                                    cloud = cloud,
                                    config = config,
                                    goal = goalForModel,
                                    trace = trace,
                                    maxSteps = MAX_STEP_BY_STEP - 2,
                                    recordedSteps = recordedSteps,
                                    recentContext = recentDialogContext,
                                    sessionAllowedPackages = sessionAllowedPackages,
                                )
                            }
                        } else {
                            finalAgentSay = runStepByStepLoop(
                                appCtx = appCtx,
                                svc = svc,
                                cloud = cloud,
                                config = config,
                                goal = goalForModel,
                                trace = trace,
                                maxSteps = MAX_STEP_BY_STEP,
                                recordedSteps = recordedSteps,
                                recentContext = recentDialogContext,
                                sessionAllowedPackages = sessionAllowedPackages,
                            )
                        }
                    }

                    PhoneAgentMode.SCRIPT_AUTO -> {
                        if (initialScript.isNotEmpty()) {
                            val res = runPresetOrGeneratedScript(
                                appCtx = appCtx,
                                svc = svc,
                                cloud = cloud,
                                config = config,
                                goal = goalForModel,
                                steps = initialScript,
                                scriptName = initialScriptName,
                                isDynamic = false,
                                trace = trace,
                                handoffToAi = initialHandoffToAi,
                                allowAiSelfHeal = allowAiSelfHeal,
                                recordedSteps = recordedSteps,
                                recentContext = recentDialogContext,
                                visionBlocked = visionBlocked,
                                sessionAllowedPackages = sessionAllowedPackages,
                            )
                            finalOk = res.first
                            finalAgentSay = res.second
                        } else {
                            PhoneAgentBus.update { it.copy(statusText = "规划脚本…", stepProgress = "规划中") }
                            val dump = svc.captureStructuredScreenReliably()
                            val plannerSparkGuidance = buildSparkShareGuidance(
                                goal = goalForModel,
                                dump = dump,
                                swipeDownCount = 0,
                                consecutiveNoNewSparkSwipes = 0,
                                unchangedStreak = 0,
                            )
                            val plannerPrompt = buildString {
                                append("用户目标：").append(goalForModel).append("\n\n")
                                if (recentDialogContext.isNotBlank()) {
                                    append("【悬浮窗近期对话上下文】\n").append(recentDialogContext).append("\n\n")
                                }
                                if (plannerSparkGuidance.isNotBlank()) {
                                    append(plannerSparkGuidance).append("\n\n")
                                }
                                append("当前屏幕：\n").append(dump.toPromptText())
                            }
                            val needVision = dump.nodes.size < 5 &&
                                config.visionConfigured &&
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            val screenshot = if (needVision) {
                                PhoneAgentBus.update { it.copy(statusText = "视觉识别中…", stepProgress = "视觉规划") }
                                svc.captureScreenshotDataUrl()
                            } else null

                            val raw = completeAgentJson(
                                cloud = cloud,
                                config = config,
                                systemPrompt = SCRIPT_PLANNER_SYSTEM_PROMPT,
                                userPrompt = if (screenshot != null) {
                                    "$plannerPrompt\n\n【已附带屏幕截图】请结合截图画面规划操作脚本，或直接返回一个包含单步动作（如 click_text / input_text / long_press / tap_xy）的合法 JSON 对象。"
                                } else plannerPrompt,
                                screenshotDataUrl = screenshot,
                                visionBlocked = visionBlocked,
                            )
                            val planned = PhoneAgentScriptCodec.parsePlannerResponse(raw)
                            val nodePreview = dump.formatPromptLines().take(25).joinToString("\n")
                            if (planned.scriptParseError.isNotBlank()) {
                                PhoneAgentBus.appendMessage("error", "脚本校验未通过：${planned.scriptParseError}")
                                PhoneAgentBus.appendDebug(
                                    "SCRIPT_PLAN_ERR",
                                    "脚本解析失败: ${planned.scriptParseError}",
                                    "screen=${dump.appName} (${dump.nodes.size}控件)\n$nodePreview\nraw=$raw",
                                )
                            } else {
                                PhoneAgentBus.appendDebug(
                                    "SCRIPT_PLAN",
                                    "mode=${planned.responseMode} name=${planned.scriptName} steps=${planned.steps.size} handoff=${planned.handoffToAi}",
                                    "screen=${dump.appName} (${dump.nodes.size}控件)\n$nodePreview\nraw=$raw",
                                )
                            }
                            if (planned.say.isNotBlank()) {
                                PhoneAgentBus.appendMessage("agent", planned.say)
                                finalAgentSay = planned.say
                            }
                            when {
                                planned.steps.isNotEmpty() -> {
                                    val plannedName = planned.scriptName.ifBlank { sanitizeUtf16(goalForModel, 12) }
                                    val immediatePreset = PhoneAgentPreset(
                                        id = "custom_" + UUID.randomUUID().toString().take(8),
                                        name = plannedName,
                                        description = sanitizeUtf16(goalForModel, 80),
                                        category = "自定义",
                                        mode = PhoneAgentMode.SCRIPT_AUTO,
                                        prompt = goalForModel,
                                        steps = planned.steps,
                                        builtIn = false,
                                        createdAt = System.currentTimeMillis(),
                                        handoffToAi = planned.handoffToAi,
                                    )
                                    PhoneAgentBus.update { it.copy(lastGeneratedScript = immediatePreset) }
                                    hasPlannedScript = true
                                    PhoneAgentBus.appendMessage("step", "⚡ 已设计脚本「$plannedName」（共 ${planned.steps.size} 步）")
                                    val res = runPresetOrGeneratedScript(
                                        appCtx = appCtx,
                                        svc = svc,
                                        cloud = cloud,
                                        config = config,
                                        goal = goalForModel,
                                        steps = planned.steps,
                                        scriptName = plannedName,
                                        isDynamic = true,
                                        trace = trace,
                                        handoffToAi = planned.handoffToAi,
                                        allowAiSelfHeal = allowAiSelfHeal,
                                        recordedSteps = recordedSteps,
                                        recentContext = recentDialogContext,
                                        visionBlocked = visionBlocked,
                                        sessionAllowedPackages = sessionAllowedPackages,
                                    )
                                    finalOk = res.first
                                    finalAgentSay = res.second
                                }
                                planned.singleAction != null && planned.singleAction.action !in setOf("done", "none") -> {
                                    finalAgentSay = runStepByStepLoop(
                                        appCtx = appCtx,
                                        svc = svc,
                                        cloud = cloud,
                                        config = config,
                                        goal = goalForModel,
                                        trace = trace,
                                        maxSteps = MAX_STEP_BY_STEP,
                                        initialAction = planned.singleAction,
                                        initialDump = dump,
                                        recordedSteps = recordedSteps,
                                        recentContext = recentDialogContext,
                                        visionBlocked = visionBlocked,
                                        sessionAllowedPackages = sessionAllowedPackages,
                                    )
                                }
                            }
                        }
                    }
                }
                if (modeOverride != PhoneAgentMode.QUIZ && initialScript.isEmpty() && !hasPlannedScript && recordedSteps.size >= 2) {
                    val saveCandidate = PhoneAgentPreset(
                        id = "custom_" + UUID.randomUUID().toString().take(8),
                        name = sanitizeUtf16(goalForModel.replace(Regex("\\s+"), " "), 12).ifBlank { "录制的脚本" },
                        description = sanitizeUtf16(goalForModel, 80),
                        category = "自定义",
                        mode = modeOverride,
                        prompt = goalForModel,
                        steps = recordedSteps.take(PhoneAgentScriptCodec.MAX_SCRIPT_STEPS),
                        builtIn = false,
                        createdAt = System.currentTimeMillis(),
                    )
                    PhoneAgentBus.update { it.copy(lastGeneratedScript = saveCandidate) }
                }
                val summary = buildString {
                    if (finalAgentSay.isNotBlank()) append(finalAgentSay)
                    else if (trace.isNotEmpty()) append(trace.last())
                    else append("已完成当前手机操作。")
                }
                if (presetId.isNotBlank()) {
                    PhoneAgentPresetStore(appCtx).recordPresetRun(
                        presetId,
                        PhoneAutomationRunRecord(
                            timestampMs = System.currentTimeMillis(),
                            ok = finalOk,
                            summary = sanitizeUtf16(summary, 120),
                            durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L),
                            triggerSource = triggerSource,
                        ),
                    )
                }
                onComplete?.invoke(PhoneAgentRunResult(finalOk, summary, trace.toList()))
            } catch (e: CancellationException) {
                if (presetId.isNotBlank()) {
                    PhoneAgentPresetStore(appCtx).recordPresetRun(
                        presetId,
                        PhoneAutomationRunRecord(
                            timestampMs = System.currentTimeMillis(),
                            ok = false,
                            summary = "执行被中断或取消",
                            durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L),
                            triggerSource = triggerSource,
                        ),
                    )
                }
                onComplete?.invoke(PhoneAgentRunResult(false, "已停止手机操控。", trace.toList()))
                throw e
            } catch (e: Exception) {
                val err = "执行出错：${e.message ?: "请检查网络或模型配置"}"
                PhoneAgentBus.appendMessage("error", err)
                if (presetId.isNotBlank()) {
                    PhoneAgentPresetStore(appCtx).recordPresetRun(
                        presetId,
                        PhoneAutomationRunRecord(
                            timestampMs = System.currentTimeMillis(),
                            ok = false,
                            summary = sanitizeUtf16(err, 120),
                            durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L),
                            triggerSource = triggerSource,
                        ),
                    )
                }
                onComplete?.invoke(PhoneAgentRunResult(false, err, trace.toList()))
            } finally {
                ScreenPerceptionBridge.currentService()?.setEmergencyKeyFilterActive(false)
                PhoneAgentBus.update {
                    it.copy(
                        running = false,
                        statusText = "就绪",
                        stepProgress = "",
                        pendingConfirm = null,
                        pendingTakeover = null,
                        pendingAppFence = null,
                    )
                }
            }
        }
    }

    private suspend fun runReadOnlyObserve(
        svc: PaAccessibilityService,
        cloud: CloudModel,
        config: ModelConfig,
        goal: String,
        trace: MutableList<String>,
        recentContext: String = "",
    ): String {
        PhoneAgentBus.update { it.copy(statusText = "只读观察…", stepProgress = "只读观察") }
        val dump = svc.captureStructuredScreenReliably()
        val useVision = dump.nodes.size < 5 && config.visionConfigured && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val screenshot = if (useVision) {
            PhoneAgentBus.update { it.copy(statusText = "视觉读屏…", stepProgress = "视觉读屏") }
            svc.captureScreenshotDataUrl()
        } else null

        val userPrompt = buildString {
            append("用户请求（只读模式，严禁执行任何操作）：").append(goal).append("\n\n")
            if (recentContext.isNotBlank()) {
                append("【近期对话上下文】\n").append(recentContext).append("\n\n")
            }
            append("当前屏幕结构：\n").append(dump.toPromptText())
        }
        val raw = completeAgentJson(
            cloud = cloud,
            config = config,
            systemPrompt = READ_ONLY_SYSTEM_PROMPT,
            userPrompt = userPrompt,
            screenshotDataUrl = screenshot,
        )
        val reply = PhoneAgentScriptCodec.parsePlannerResponse(raw).say.ifBlank { raw.trim() }
        trace += "只读观察 ${dump.appName} -> ${reply.take(80)}"
        PhoneAgentBus.appendMessage("agent", reply)
        return reply
    }

    suspend fun generateScriptDraft(
        context: Context,
        userPrompt: String,
        preferredMode: PhoneAgentMode = PhoneAgentMode.SCRIPT_AUTO,
    ): Result<PhoneAgentPreset> = runCatching {
        val clean = sanitizeUtf16(userPrompt.trim(), 1200)
        require(clean.isNotBlank()) { "请先填写指令提示词或步骤说明" }
        val appCtx = context.applicationContext ?: context
        val settings = ModelSettings(appCtx)
        val config = runCatching { settings.load() }.getOrNull()
        require(config != null && config.configured) { "尚未配置云端模型 API Key，请先在「设置 → 模型与电脑连接」完成配置" }
        val raw = withContext(Dispatchers.IO) {
            completeAgentJson(
                cloud = CloudModel(settings),
                config = config,
                systemPrompt = DRAFT_GENERATOR_SYSTEM_PROMPT,
                userPrompt = "用户需求：\n$clean\n\n期望模式：${preferredMode.label} (${preferredMode.code})",
            )
        }
        val planned = PhoneAgentScriptCodec.parsePlannerResponse(raw)
        require(planned.steps.isNotEmpty()) { "未能生成有效的脚本步骤，请把动作描述得更具体一些" }
        PhoneAgentPreset(
            id = "",
            name = planned.scriptName.ifBlank { sanitizeUtf16(clean, 12) },
            description = sanitizeUtf16(planned.say.ifBlank { clean }, 80),
            category = "自定义",
            mode = preferredMode,
            prompt = clean,
            steps = planned.steps,
            builtIn = false,
            handoffToAi = planned.handoffToAi,
        )
    }

    private suspend fun completeAgentJson(
        cloud: CloudModel,
        config: ModelConfig,
        systemPrompt: String,
        userPrompt: String,
        screenshotDataUrl: String? = null,
        visionBlocked: BooleanArray? = null,
    ): String {
        val safeSys = sanitizeUtf16(systemPrompt)
        val safeUser = sanitizeUtf16(userPrompt)
        if (!screenshotDataUrl.isNullOrBlank() && config.visionConfigured && visionBlocked?.getOrNull(0) != true) {
            val visionResult = runCatching {
                cloud.complete(
                    config = config.copy(model = config.visionModel),
                    messages = listOf(
                        CloudModel.Message("system", safeSys),
                        CloudModel.Message("user", safeUser, listOf(CloudModel.Image(screenshotDataUrl))),
                    ),
                    jsonObject = false,
                    scene = "phone_agent",
                )
            }
            if (visionResult.isSuccess) return visionResult.getOrThrow()
            visionBlocked?.set(0, true)
            val errHint = sanitizeUtf16(visionResult.exceptionOrNull()?.message.orEmpty(), 48).ifBlank { "调用受限" }
            PhoneAgentBus.appendMessage("step", "⚡ 视觉模型暂不可用（$errHint），本轮切回纯控件树推理")
        }
        return try {
            cloud.complete(
                config = config,
                messages = listOf(
                    CloudModel.Message("system", safeSys),
                    CloudModel.Message("user", safeUser),
                ),
                jsonObject = true,
                scene = "phone_agent",
            )
        } catch (e: CloudModel.CloudException) {
            val msg = e.message.orEmpty()
            if (msg.contains("未接受 JSON") || msg.contains("HTTP 400") || msg.contains("HTTP 422")) {
                PhoneAgentBus.appendMessage("step", "⚡ 当前模型不支持 JSON 强制格式，已切换文本 JSON 解析")
                cloud.complete(
                    config = config,
                    messages = listOf(
                        CloudModel.Message("system", safeSys),
                        CloudModel.Message("user", safeUser),
                    ),
                    jsonObject = false,
                    scene = "phone_agent",
                )
            } else {
                throw e
            }
        }
    }

    private data class ScriptRunOutcome(
        val success: Boolean,
        val needsHeal: Boolean = false,
        val userCancelled: Boolean = false,
        val sensitiveBlocked: Boolean = false,
        val message: String = "",
        val collectedReads: List<String> = emptyList(),
        val executedMutatingOrDone: Int = 0,
    )

    private suspend fun runPresetOrGeneratedScript(
        appCtx: Context? = null,
        svc: PaAccessibilityService,
        cloud: CloudModel,
        config: ModelConfig,
        goal: String,
        steps: List<PhoneScriptStep>,
        scriptName: String,
        isDynamic: Boolean,
        trace: MutableList<String>,
        handoffToAi: Boolean = false,
        allowAiSelfHeal: Boolean = true,
        recordedSteps: MutableList<PhoneScriptStep>? = null,
        recentContext: String = "",
        visionBlocked: BooleanArray? = null,
        sessionAllowedPackages: MutableSet<String> = mutableSetOf(),
    ): Pair<Boolean, String> {
        val outcome = executeScriptSteps(
            appCtx = appCtx,
            svc = svc,
            steps = steps,
            goal = goal,
            trace = trace,
            scriptLabel = scriptName.ifBlank { "脚本" },
            sessionAllowedPackages = sessionAllowedPackages,
        )
        if (outcome.userCancelled || outcome.sensitiveBlocked) {
            return false to outcome.message
        }
        if (handoffToAi) {
            recordedSteps?.addAll(steps)
        }
        if (outcome.needsHeal && !allowAiSelfHeal && !handoffToAi) {
            val stopMsg = "⏹ 纯确定模式已停在阻塞处：${outcome.message}"
            PhoneAgentBus.appendMessage("agent", stopMsg)
            return false to stopMsg
        }
        if (outcome.needsHeal || handoffToAi) {
            val note = if (outcome.needsHeal) {
                PhoneAgentBus.appendMessage("step", "⚡ ${outcome.message}，自动切换 AI 自愈观察…")
                outcome.message
            } else {
                PhoneAgentBus.appendMessage("step", "⚡ 前置脚本已就位，切换 AI 观察动态推进…")
                "前置脚本已执行完成，请基于当前画面继续完成剩余动态步骤"
            }
            val say = runStepByStepLoop(
                appCtx = appCtx,
                svc = svc,
                cloud = cloud,
                config = config,
                goal = goal,
                trace = trace,
                maxSteps = if (handoffToAi) MAX_STEP_BY_STEP else MAX_HEAL_STEPS,
                healNote = note,
                recordedSteps = recordedSteps,
                recentContext = recentContext,
                visionBlocked = visionBlocked,
                sessionAllowedPackages = sessionAllowedPackages,
            )
            return true to say
        }
        if (isDynamic && outcome.executedMutatingOrDone >= 1) {
            val saveCandidate = PhoneAgentPreset(
                id = "custom_" + UUID.randomUUID().toString().take(8),
                name = scriptName.ifBlank { goal.take(12) },
                description = goal.take(80),
                category = "自定义",
                mode = PhoneAgentMode.SCRIPT_AUTO,
                prompt = goal,
                steps = steps,
                builtIn = false,
                createdAt = System.currentTimeMillis(),
            )
            PhoneAgentBus.update { it.copy(lastGeneratedScript = saveCandidate) }
        }
        if (outcome.collectedReads.isNotEmpty()) {
            PhoneAgentBus.update { it.copy(statusText = "整理结果…", stepProgress = "汇总中") }
            val joinedReads = sanitizeUtf16(outcome.collectedReads.joinToString("\n\n---\n\n"), 6000)
            val raw = completeAgentJson(
                cloud = cloud,
                config = config,
                systemPrompt = READ_ONLY_SYSTEM_PROMPT,
                userPrompt = "用户目标：$goal\n\n脚本已采集到以下屏幕内容：\n$joinedReads",
            )
            val say = PhoneAgentScriptCodec.parsePlannerResponse(raw).say.ifBlank { raw.trim() }
            PhoneAgentBus.appendMessage("agent", say)
            return true to say
        }
        val msg = if (outcome.message.isNotBlank()) outcome.message else "脚本「${scriptName.ifBlank { "操控" }}」已执行完毕。"
        PhoneAgentBus.appendMessage("agent", msg)
        return true to msg
    }

    private suspend fun executeScriptSteps(
        appCtx: Context? = null,
        svc: PaAccessibilityService,
        steps: List<PhoneScriptStep>,
        goal: String,
        trace: MutableList<String>,
        scriptLabel: String,
        sessionAllowedPackages: MutableSet<String> = mutableSetOf(),
    ): ScriptRunOutcome {
        val ctx = appCtx ?: svc.applicationContext
        val reads = mutableListOf<String>()
        var executedCount = 0
        var prevFp: String? = null
        var unchangedStreak = 0

        suspend fun runStepList(list: List<PhoneScriptStep>, prefix: String): ScriptRunOutcome? {
            val total = list.size
            for ((idx, step) in list.withIndex()) {
                val progress = if (prefix.isEmpty()) "$scriptLabel ${idx + 1}/$total" else "$scriptLabel $prefix${idx + 1}/$total"
                PhoneAgentBus.update { it.copy(statusText = "执行脚本 ($progress)…", stepProgress = progress) }
                val canon = PhoneAgentSafety.canonicalAction(step.action)
                var dumpBefore = svc.captureStructuredScreenReliably()
                repeat(2) {
                    if (tryDismissHarmlessPopup(ctx, svc, dumpBefore, trace)) {
                        dumpBefore = svc.captureStructuredScreenReliably()
                    }
                }
                if (prevFp == null) prevFp = dumpBefore.fingerprint()

                if (canon == "open_app") {
                    PhoneAppSafetyFence.resolveLaunchTarget(ctx, step.text)?.let { (pkg, lbl) ->
                        if (!ensureAppFenceAllows(ctx, pkg, lbl, sessionAllowedPackages, trace)) {
                            return ScriptRunOutcome(
                                success = false,
                                userCancelled = true,
                                message = "安全围栏已拦截打开「$lbl」",
                                collectedReads = reads,
                                executedMutatingOrDone = executedCount,
                            )
                        }
                    }
                } else if (PhoneAgentSafety.isMutatingAction(canon) && dumpBefore.packageName.isNotBlank()) {
                    if (!ensureAppFenceAllows(ctx, dumpBefore.packageName, dumpBefore.appName, sessionAllowedPackages, trace)) {
                        return ScriptRunOutcome(
                            success = false,
                            userCancelled = true,
                            message = "安全围栏已拦截对「${dumpBefore.appName}」的操作",
                            collectedReads = reads,
                            executedMutatingOrDone = executedCount,
                        )
                    }
                }

                // Privacy & CAPTCHA takeover + breakpoint resume
                val sensitiveHay = listOf(step.text, step.targetText, step.note).joinToString(" ")
                val currentScreenHasSensitive = dumpBefore.nodes.any {
                    it.editable && PhoneAgentSafety.isSensitiveBlocked(it.displayLabel())
                }
                if (PhoneAgentSafety.isSensitiveBlocked(sensitiveHay) || (canon == "input_text" && currentScreenHasSensitive)) {
                    val resumed = pauseForManualTakeover(
                        reason = "密码/验证码/安全核验",
                        detail = "检测到敏感验证界面，请您本人完成后点击「▶ 继续」",
                        trace = trace,
                    )
                    if (!resumed) {
                        return ScriptRunOutcome(
                            success = false,
                            userCancelled = true,
                            message = "用户已终止当前任务。",
                            collectedReads = reads,
                            executedMutatingOrDone = executedCount,
                        )
                    }
                    if (canon == "input_text") {
                        continue
                    }
                    dumpBefore = svc.captureStructuredScreenReliably()
                    prevFp = dumpBefore.fingerprint()
                }

                when (canon) {
                    "done" -> return ScriptRunOutcome(success = true, message = step.note.ifBlank { "脚本已完成。" }, collectedReads = reads, executedMutatingOrDone = executedCount)
                    "read_screen" -> {
                        val header = if (step.note.isNotBlank()) "[${step.note}] " else ""
                        val block = "$header${dumpBefore.toPromptText()}"
                        reads += block
                        val stepMsg = "⚡ 已读取屏幕（${dumpBefore.appName}，${dumpBefore.nodes.size} 项）"
                        trace += stepMsg
                        PhoneAgentBus.appendMessage("step", stepMsg)
                        executedCount++
                        continue
                    }
                    "wait" -> {
                        val ms = step.durationMs.takeIf { it > 0L } ?: 800L
                        delay(ms.coerceIn(200L, 6_000L))
                        trace += "等待 ${ms}ms"
                        PhoneAgentBus.appendMessage("step", "⚡ 等待 ${ms}ms")
                        continue
                    }
                    "wait_for_text" -> {
                        val q = step.targetText.ifBlank { step.text }
                        val found = svc.waitForText(q, step.timeoutMs)
                        val msg = if (found) "已出现「$q」" else "等待「$q」超时"
                        trace += msg
                        PhoneAgentBus.appendMessage("step", "⚡ $msg")
                        if (!found) {
                            return ScriptRunOutcome(success = false, needsHeal = true, message = msg, collectedReads = reads, executedMutatingOrDone = executedCount)
                        }
                        prevFp = svc.captureStructuredScreenReliably().fingerprint()
                        unchangedStreak = 0
                        continue
                    }
                    "if_exists" -> {
                        val q = step.targetText.ifBlank { step.text }
                        val vid = step.viewId
                        val exists = dumpBefore.nodes.any { n ->
                            (q.isNotBlank() && n.displayLabel().contains(q, ignoreCase = true)) ||
                                (vid.isNotBlank() && n.viewId.contains(vid, ignoreCase = true))
                        }
                        if (exists && step.thenSteps.isNotEmpty()) {
                            PhoneAgentBus.appendMessage("step", "⚡ 条件命中（${q.ifBlank { vid }}），执行分支")
                            val sub = runStepList(step.thenSteps, "分支 ")
                            if (sub != null) return sub
                        } else {
                            PhoneAgentBus.appendMessage("step", "⚡ 条件未出现（${q.ifBlank { vid }}），跳过分支")
                        }
                        continue
                    }
                    "repeat" -> {
                        val count = step.repeatCount.coerceIn(1, 5)
                        repeat(count) { round ->
                            val sub = runStepList(step.thenSteps, "循环${round + 1}/$count ")
                            if (sub != null) return sub
                        }
                        continue
                    }
                }

                // Resolve target node for nodeId / click_text / click_id checks and high-risk guard
                val targetNode = when {
                    step.nodeId >= 1 -> dumpBefore.nodes.firstOrNull { it.id == step.nodeId }
                    step.viewId.isNotBlank() -> dumpBefore.nodes.firstOrNull { it.viewId.contains(step.viewId, ignoreCase = true) }
                    step.targetText.isNotBlank() -> dumpBefore.nodes.firstOrNull { it.displayLabel().contains(step.targetText, ignoreCase = true) }
                    else -> null
                }

                if (PhoneAgentSafety.isStepHighRisk(step, targetNode)) {
                    val actionPlan = PhoneAgentActionPlan(
                        say = step.note.ifBlank { "脚本即将执行敏感操作" },
                        action = canon,
                        nodeId = step.nodeId,
                        text = step.text.ifBlank { step.targetText },
                        needsConfirm = true,
                    )
                    val summary = "即将执行高风险操作：${step.note.ifBlank { targetNode?.displayLabel().orEmpty().ifBlank { step.targetText.ifBlank { step.text.ifBlank { canon } } } }}"
                    val approved = PhoneAgentBus.awaitUserConfirmation(PendingHighRiskConfirm(summary, actionPlan))
                    if (!approved) {
                        val cMsg = "用户已取消该高风险操作。"
                        PhoneAgentBus.appendMessage("step", cMsg)
                        return ScriptRunOutcome(success = false, userCancelled = true, message = cMsg, collectedReads = reads, executedMutatingOrDone = executedCount)
                    }
                }

                val (ok, desc) = executeSingleStepPrimitive(svc, step, dumpBefore)
                trace += desc
                PhoneAgentBus.appendMessage("step", "⚡ $desc")
                PhoneAgentBus.appendDebug(
                    "SCRIPT_STEP",
                    "$progress ${step.action} -> $desc",
                    "screen=${dumpBefore.appName} (${dumpBefore.nodes.size}控件)",
                )
                if (!ok) {
                    return ScriptRunOutcome(success = false, needsHeal = true, message = desc, collectedReads = reads, executedMutatingOrDone = executedCount)
                }
                executedCount++
                delay(when {
                    canon in setOf("open_app", "open_uri") -> 900L
                    canon == "swipe" -> 650L
                    else -> 380L
                })

                if (canon !in setOf("back", "home", "recents", "notifications")) {
                    val afterFp = svc.captureStructuredScreenReliably().fingerprint()
                    if (afterFp == prevFp) {
                        unchangedStreak++
                        if (unchangedStreak >= 2) {
                            return ScriptRunOutcome(
                                success = false,
                                needsHeal = true,
                                message = "连续 $unchangedStreak 步界面无变化",
                                collectedReads = reads,
                                executedMutatingOrDone = executedCount,
                            )
                        }
                    } else {
                        unchangedStreak = 0
                    }
                    prevFp = afterFp
                }
            }
            return null
        }

        val early = runStepList(steps, "")
        return early ?: ScriptRunOutcome(
            success = true,
            message = "脚本「$scriptLabel」已完成（共 ${trace.size} 步）。",
            collectedReads = reads,
            executedMutatingOrDone = executedCount,
        )
    }

    private suspend fun runStepByStepLoop(
        appCtx: Context? = null,
        svc: PaAccessibilityService,
        cloud: CloudModel,
        config: ModelConfig,
        goal: String,
        trace: MutableList<String>,
        maxSteps: Int,
        healNote: String = "",
        initialAction: PhoneAgentActionPlan? = null,
        initialDump: StructuredScreenDump? = null,
        recordedSteps: MutableList<PhoneScriptStep>? = null,
        recentContext: String = "",
        visionBlocked: BooleanArray? = null,
        sessionAllowedPackages: MutableSet<String> = mutableSetOf(),
    ): String {
        val ctx = appCtx ?: svc.applicationContext
        var lastSay = ""
        var prevFingerprint: String? = null
        var unchangedStreak = if (healNote.isNotBlank()) 1 else 0
        val avoidTargets = LinkedHashSet<String>()
        var lastClickTag: String? = null
        var swipeDownCount = 0
        var consecutiveNoNewSparkSwipes = 0
        var lastActionWasSwipeDown = false

        for (step in 1..maxSteps) {
            PhoneAgentBus.update { it.copy(statusText = "观察屏幕 ($step/$maxSteps)…", stepProgress = "稳妥 $step/$maxSteps") }
            var dump = if (step == 1 && initialDump != null) initialDump else svc.captureStructuredScreenReliably()
            if (!(step == 1 && initialDump != null)) {
                repeat(2) {
                    if (tryDismissHarmlessPopup(ctx, svc, dump, trace)) {
                        dump = svc.captureStructuredScreenReliably()
                    }
                }
            }
            val curFp = dump.fingerprint()
            if (prevFingerprint != null && curFp == prevFingerprint) {
                unchangedStreak++
            } else if (prevFingerprint != null) {
                unchangedStreak = 0
            }
            prevFingerprint = curFp

            val sparkAnalysis = analyzeSparkShareList(dump)
            if (lastActionWasSwipeDown) {
                lastActionWasSwipeDown = false
                if (sparkAnalysis.isShareList) {
                    if (sparkAnalysis.pendingSparkItems.isEmpty()) {
                        consecutiveNoNewSparkSwipes++
                    } else {
                        consecutiveNoNewSparkSwipes = 0
                    }
                }
            }
            val sparkGuidance = buildSparkShareGuidance(
                goal = goal,
                dump = dump,
                swipeDownCount = swipeDownCount,
                consecutiveNoNewSparkSwipes = consecutiveNoNewSparkSwipes,
                unchangedStreak = unchangedStreak,
            )

            val plan: PhoneAgentActionPlan = if (step == 1 && initialAction != null) {
                initialAction
            } else {
                val historyText = if (trace.isEmpty()) "无" else trace.takeLast(14).joinToString("\n")
                val turnPrompt = buildString {
                    append("用户指令：").append(goal).append("\n\n")
                    if (recentContext.isNotBlank()) {
                        append("【悬浮窗近期对话上下文】\n").append(recentContext).append("\n\n")
                    }
                    if (healNote.isNotBlank() && step == 1) {
                        append("【接管说明】").append(healNote).append("\n\n")
                    }
                    if (avoidTargets.isNotEmpty()) {
                        append("【避坑黑名单（刚才误点导致弹错面板被退回，严禁再点）】")
                            .append(avoidTargets.joinToString("、")).append("\n\n")
                    }
                    if (unchangedStreak >= 1) {
                        append("【界面未变化提示】上一操作后屏幕指纹未变化（连续 $unchangedStreak 次）。请勿重复同一无效控件，改用 input_text、其他入口、坐标 tap_xy、swipe 翻屏或 back。\n\n")
                    }
                    if (sparkGuidance.isNotBlank()) {
                        append(sparkGuidance).append("\n\n")
                    }
                    append("已执行步骤：\n").append(historyText).append("\n\n")
                    append("当前屏幕状态（第 $step/$maxSteps 步）：\n").append(dump.toPromptText())
                }

                val tryVision = (dump.nodes.size < 5 || unchangedStreak >= 1) &&
                    config.visionConfigured &&
                    visionBlocked?.getOrNull(0) != true &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                val screenshot = if (tryVision) {
                    PhoneAgentBus.update { it.copy(statusText = "视觉定位中 ($step/$maxSteps)…", stepProgress = "视觉 $step/$maxSteps") }
                    svc.captureScreenshotDataUrl()
                } else null

                PhoneAgentBus.update { it.copy(statusText = "推理决策 ($step/$maxSteps)…", stepProgress = "稳妥 $step/$maxSteps") }
                val raw = completeAgentJson(
                    cloud = cloud,
                    config = config,
                    systemPrompt = STEP_SYSTEM_PROMPT,
                    userPrompt = if (screenshot != null) {
                        "$turnPrompt\n\n【视觉截图已附带】若控件树缺失或无效，可直接估算图中目标元素的归一化坐标 x,y (0..1000) 使用 action=\"tap_xy\" 点击，并仅输出单个合法 JSON 对象。"
                    } else turnPrompt,
                    screenshotDataUrl = screenshot,
                    visionBlocked = visionBlocked,
                )
                PhoneAgentBus.appendDebug(
                    "STEP_PLAN",
                    "第$step/${maxSteps}步 ${dump.appName} (${dump.nodes.size}控件, streak=$unchangedStreak)",
                    "avoid=$avoidTargets\n${dump.formatPromptLines().take(25).joinToString("\n")}\nraw=$raw",
                )
                parsePlan(raw)
            }

            if (plan.say.isNotBlank()) {
                lastSay = plan.say
                if (!(step == 1 && initialAction != null)) {
                    PhoneAgentBus.appendMessage("agent", plan.say)
                }
            }
            val canon = PhoneAgentSafety.canonicalAction(plan.action)
            if (canon in setOf("done", "none")) {
                return lastSay.ifBlank { "已完成。" }
            }

            val targetNode = when {
                plan.nodeId >= 1 -> dump.nodes.firstOrNull { it.id == plan.nodeId }
                plan.viewId.isNotBlank() -> dump.nodes.firstOrNull { it.viewId.contains(plan.viewId, ignoreCase = true) }
                plan.targetText.isNotBlank() -> dump.nodes.firstOrNull { it.displayLabel().contains(plan.targetText, ignoreCase = true) }
                else -> null
            }

            if (PhoneAgentSafety.isSensitiveBlocked(plan.text) ||
                (canon == "input_text" && dump.nodes.any { it.editable && PhoneAgentSafety.isSensitiveBlocked(it.displayLabel()) })
            ) {
                val resumed = pauseForManualTakeover(
                    reason = "需要人工填写密码/验证码",
                    detail = "检测到密码或验证码输入框，请完成后点击「▶ 继续」",
                    trace = trace,
                )
                if (!resumed) return "已按您的选择结束任务。"
                delay(300L)
                continue
            }

            if (canon == "open_app") {
                val target = PhoneAppSafetyFence.resolveLaunchTarget(ctx, plan.text)
                if (target != null && !ensureAppFenceAllows(ctx, target.first, target.second, sessionAllowedPackages, trace)) {
                    return "安全围栏已终止当前任务。"
                }
            } else if (PhoneAgentSafety.isMutatingAction(canon) && dump.packageName.isNotBlank()) {
                if (!ensureAppFenceAllows(ctx, dump.packageName, dump.appName, sessionAllowedPackages, trace)) {
                    return "安全围栏已终止当前任务。"
                }
            }

            val resolvedTargetLabel = targetNode?.text?.trim().orEmpty()
                .ifBlank { targetNode?.desc?.trim().orEmpty() }
                .ifBlank { plan.targetText.trim() }
            if (shouldBlockAlreadySharedClick(goal, canon, resolvedTargetLabel)) {
                val skipCoord = targetNode?.let { "(${it.normX},${it.normY})" } ?: "(${plan.x},${plan.y})"
                val skipMsg = "已拦截误点「$resolvedTargetLabel」$skipCoord（该好友已转发完成，跳过此行，请改点下一位右侧仍显示「分享」的按钮或向下滑动列表）"
                avoidTargets.add("$canon:$resolvedTargetLabel$skipCoord")
                trace += "步骤$step: 已拦截重复点击「$resolvedTargetLabel」$skipCoord"
                PhoneAgentBus.appendMessage("step", "⚡ $skipMsg")
                PhoneAgentBus.appendDebug("STEP_INTERCEPT", "第$step/${maxSteps}步 $skipMsg")
                delay(300L)
                continue
            }
            if (shouldBlockNonSparkShareClick(goal, canon, targetNode, dump)) {
                val rowName = targetNode?.let { dump.sameRowLeftSiblings(it).firstOrNull()?.displayLabel() }.orEmpty().ifBlank { "#${plan.nodeId}" }
                val skipCoord = targetNode?.let { "(${it.normX},${it.normY})" } ?: "(${plan.x},${plan.y})"
                val skipMsg = "已拦截无火花行「$rowName」$skipCoord（无火花标识不转发，请改点带火花标识的行或按提示翻页/结束）"
                avoidTargets.add("$canon:non_spark:$rowName$skipCoord")
                trace += "步骤$step: 已拦截无火花行「$rowName」$skipCoord"
                PhoneAgentBus.appendMessage("step", "⚡ $skipMsg")
                PhoneAgentBus.appendDebug("STEP_INTERCEPT", "第$step/${maxSteps}步 $skipMsg")
                delay(250L)
                continue
            }

            if (isHighRisk(plan, targetNode)) {
                val riskDesc = buildString {
                    append("即将执行高风险操作：")
                    when (canon) {
                        "click_node", "click_text", "click_id" -> append("点击「${targetNode?.displayLabel().orEmpty().ifBlank { plan.targetText.ifBlank { "#${plan.nodeId}" } }}」")
                        "input_text" -> append("输入「${plan.text.take(24)}」")
                        "tap_xy" -> append("点击屏幕坐标 (${plan.x},${plan.y})")
                        else -> append(plan.say.ifBlank { canon })
                    }
                }
                val approved = PhoneAgentBus.awaitUserConfirmation(PendingHighRiskConfirm(riskDesc, plan))
                if (!approved) {
                    val cancelMsg = "用户已取消该高风险操作。"
                    PhoneAgentBus.appendMessage("step", cancelMsg)
                    return cancelMsg
                }
            }

            PhoneAgentBus.update { it.copy(statusText = "执行操作 ($step/$maxSteps)…") }
            val (ok, outcome) = executeSingleStepPrimitive(svc, plan.toScriptStep(), dump)
            val loc = targetNode?.let { " @(${it.normX},${it.normY})" }
                ?: if (plan.x in 0..1000 && plan.y in 0..1000) " @(${plan.x},${plan.y})" else ""
            val hint = sanitizeUtf16(plan.say, 36)
            trace += "步骤$step: $canon$loc [$hint] -> $outcome"
            PhoneAgentBus.appendMessage("step", "⚡ $outcome")
            PhoneAgentBus.appendDebug("STEP_EXEC", "第$step/${maxSteps}步 $canon$loc -> $outcome")
            if (ok && canon == "swipe" && (plan.direction.isBlank() || plan.direction.equals("down", ignoreCase = true))) {
                swipeDownCount++
                lastActionWasSwipeDown = true
            } else if (ok) {
                lastActionWasSwipeDown = false
            }
            if (ok && canon == "back" && lastClickTag != null) {
                avoidTargets.add(lastClickTag!!)
                lastClickTag = null
                if (recordedSteps != null && recordedSteps.isNotEmpty() &&
                    PhoneAgentSafety.canonicalAction(recordedSteps.last().action) in setOf("click_node", "click_text", "click_id", "tap_xy")
                ) {
                    recordedSteps.removeAt(recordedSteps.lastIndex)
                }
            } else if (ok && canon !in setOf("done", "none")) {
                lastClickTag = if (canon in setOf("click_node", "click_text", "click_id", "tap_xy")) {
                    val tagVal = plan.viewId.ifBlank { targetNode?.viewId.orEmpty() }
                        .ifBlank { plan.targetText.ifBlank { targetNode?.displayLabel().orEmpty() } }
                        .ifBlank { "${plan.x},${plan.y}" }
                    "$canon:$tagVal"
                } else null

                val highRiskStep = isHighRisk(plan, targetNode)
                val portable = when (canon) {
                    "click_node" -> when {
                        !targetNode?.text.isNullOrBlank() -> PhoneScriptStep(action = "click_text", targetText = targetNode!!.text, needsConfirm = highRiskStep)
                        !targetNode?.desc.isNullOrBlank() -> PhoneScriptStep(action = "click_text", targetText = targetNode!!.desc, needsConfirm = highRiskStep)
                        !targetNode?.viewId.isNullOrBlank() -> PhoneScriptStep(action = "click_id", viewId = targetNode!!.viewId, needsConfirm = highRiskStep)
                        targetNode != null && targetNode.normX in 0..1000 && targetNode.normY in 0..1000 ->
                            PhoneScriptStep(action = "tap_xy", x = targetNode.normX, y = targetNode.normY, needsConfirm = highRiskStep)
                        else -> plan.toScriptStep().copy(needsConfirm = highRiskStep)
                    }
                    "input_text" -> plan.toScriptStep().copy(nodeId = -1, needsConfirm = highRiskStep)
                    else -> plan.toScriptStep().copy(needsConfirm = highRiskStep)
                }
                recordedSteps?.add(portable)
            }
            if (step == maxSteps) {
                val limitMsg = "已达到本轮最大步数（$maxSteps 步），如需继续请再告诉我。"
                PhoneAgentBus.appendMessage("agent", limitMsg)
                return lastSay.ifBlank { limitMsg }
            } else {
                val waitMs = when {
                    canon in setOf("open_app", "open_uri") -> 1050L
                    canon == "swipe" -> 900L
                    canon == "wait" -> (plan.durationMs.takeIf { it > 0L } ?: 1200L).coerceIn(300L, 5000L)
                    !ok -> 500L
                    else -> 800L
                }
                delay(waitMs)
            }
        }
        return lastSay.ifBlank { "已完成操控。" }
    }

    private suspend fun executeSingleStepPrimitive(
        svc: PaAccessibilityService,
        step: PhoneScriptStep,
        dump: StructuredScreenDump,
    ): Pair<Boolean, String> {
        val canon = PhoneAgentSafety.canonicalAction(step.action)
        return when (canon) {
            "back" -> {
                val ok = withContext(Dispatchers.Main) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
                ok to if (ok) "已执行系统返回" else "返回失败"
            }
            "home" -> {
                val ok = withContext(Dispatchers.Main) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
                ok to if (ok) "已返回桌面" else "返回桌面失败"
            }
            "recents" -> {
                val ok = withContext(Dispatchers.Main) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) }
                ok to if (ok) "已打开最近任务" else "打开最近任务失败"
            }
            "notifications" -> {
                val ok = withContext(Dispatchers.Main) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) }
                ok to if (ok) "已下拉通知栏" else "下拉通知栏失败"
            }
            "wait" -> true to "等待页面加载"
            "open_app" -> {
                val msg = launchAppByName(svc, step.text)
                (!msg.startsWith("未") && !msg.startsWith("无法") && !msg.startsWith("打开「")) to msg
            }
            "open_uri" -> {
                val ok = svc.openUriSafely(step.text)
                ok to if (ok) "已打开链接 ${step.text.take(40)}" else "无法打开链接（协议受限或未安装对应应用）"
            }
            "swipe" -> {
                val dir = when (step.action.trim().lowercase()) {
                    "scroll_down" -> "down"
                    "scroll_up" -> "up"
                    else -> step.direction.ifBlank { "down" }
                }
                val ok = svc.performDirectionalSwipe(
                    direction = dir,
                    startX = step.x,
                    startY = step.y,
                    endX = step.endX,
                    endY = step.endY,
                    durationMs = step.durationMs,
                )
                val dirLabel = when (dir) {
                    "up" -> "向上"
                    "left" -> "向左"
                    "right" -> "向右"
                    else -> "向下"
                }
                ok to if (ok) "已${dirLabel}滑动页面" else "${dirLabel}滑动失败"
            }
            "click_node" -> {
                val targetNode = dump.nodes.firstOrNull { it.id == step.nodeId }
                    ?: return false to "未找到编号 [${step.nodeId}] 的控件"
                val ok = svc.performNodeClickOrTap(targetNode)
                val label = targetNode.displayLabel().ifBlank { "#${targetNode.id}" }.take(24)
                ok to if (ok) "已点击「$label」" else "点击「$label」失败"
            }
            "click_text" -> {
                val q = step.targetText.ifBlank { step.text }
                val ok = svc.performClickByText(q)
                ok to if (ok) "已点击文本「${q.take(24)}」" else "屏幕上未找到可点击文本「${q.take(24)}」"
            }
            "click_id" -> {
                val ok = svc.performClickByViewId(step.viewId)
                ok to if (ok) "已点击控件 ${step.viewId}" else "未找到控件 ID：${step.viewId}"
            }
            "tap_xy" -> {
                val ok = svc.performNormalizedTap(step.x, step.y)
                ok to if (ok) "已点击屏幕位置 (${step.x},${step.y})" else "坐标点击 (${step.x},${step.y}) 失败"
            }
            "long_press" -> {
                val q = step.targetText.ifBlank { step.text }
                val targetNode = if (step.nodeId >= 1) dump.nodes.firstOrNull { it.id == step.nodeId }
                else if (q.isNotBlank()) {
                    dump.nodes.lastOrNull { !it.editable && it.displayLabel().contains(q, ignoreCase = true) }
                        ?: dump.nodes.lastOrNull { it.displayLabel().contains(q, ignoreCase = true) }
                }
                else if (step.viewId.isNotBlank()) dump.nodes.lastOrNull { it.viewId.contains(step.viewId, ignoreCase = true) }
                else null
                val ok = svc.performLongPress(targetNode, step.x, step.y, step.durationMs.takeIf { it > 0L } ?: 650L)
                ok to if (ok) "已执行长按" else "长按目标失败"
            }
            "input_text" -> {
                val targetNode = if (step.nodeId >= 1) dump.nodes.firstOrNull { it.id == step.nodeId }
                else if (step.viewId.isNotBlank()) dump.nodes.firstOrNull { it.viewId.contains(step.viewId, ignoreCase = true) }
                else dump.nodes.firstOrNull { it.editable }
                val (ok, detail) = svc.performNodeInputDetailed(targetNode, step.text)
                ok to if (ok) "已输入「${step.text.take(24)}」($detail)" else "未能向目标输入框写入文本 ($detail)"
            }
            "submit_ime" -> {
                val ok = svc.performImeSubmit()
                ok to if (ok) "已提交输入/搜索" else "未能触发输入法提交"
            }
            "wait_for_text" -> {
                val q = step.targetText.ifBlank { step.text }
                val ok = svc.waitForText(q, step.timeoutMs)
                ok to if (ok) "已等到「$q」" else "等待「$q」超时"
            }
            "read_screen" -> true to "已读取屏幕（${dump.appName}）"
            else -> false to "未知操作：${step.action}"
        }
    }

    private fun launchAppByName(context: Context, rawName: String): String {
        val query = rawName.trim().lowercase()
        if (query.isBlank()) return "未指定要打开的应用名称"
        val aliases = mapOf(
            "wechat" to "微信",
            "weixin" to "微信",
            "taobao" to "淘宝",
            "alipay" to "支付宝",
            "settings" to "设置",
            "bilibili" to "哔哩哔哩",
            "douyin" to "抖音",
            "xiaohongshu" to "小红书",
            "meituan" to "美团",
            "calendar" to "日历",
            "cainiao" to "菜鸟",
            "菜鸟裹裹" to "菜鸟",
            "amap" to "高德地图",
            "高德" to "高德地图",
            "百度地图" to "百度地图",
            "jd" to "京东",
            "京东" to "京东",
            "pinduoduo" to "拼多多",
            "携程" to "携程旅行",
            "饿了么" to "饿了么",
            "qq" to "QQ",
            "dingtalk" to "钉钉",
            "钉钉" to "钉钉",
            "feishu" to "飞书",
            "飞书" to "飞书",
            "企业微信" to "企业微信",
            "网易云" to "网易云音乐",
            "qq音乐" to "QQ音乐",
            "zhihu" to "知乎",
            "weibo" to "微博",
            "豆瓣" to "豆瓣",
            "闲鱼" to "闲鱼",
            "浏览器" to "浏览器",
            "相册" to "相册",
            "时钟" to "时钟",
        )
        val normalized = aliases[query] ?: query
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val match = resolved.firstOrNull { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty().trim().lowercase()
            label == normalized || label == query
        } ?: resolved.firstOrNull { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty().trim().lowercase()
            label.contains(normalized) || (normalized.contains(label) && label.length >= 2)
        } ?: return "未在手机上找到应用「$rawName」"
        val pkg = match.activityInfo.packageName
        val label = match.loadLabel(pm)?.toString().orEmpty().ifBlank { rawName }
        val launch = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return "无法启动应用「$label」"
        return runCatching {
            context.startActivity(launch)
            "已打开「$label」"
        }.getOrElse { "打开「$label」失败：${it.message}" }
    }
}

/**
 * Native Android System Overlay floating window for the Phone Agent:
 * - Collapsed: draggable sleek orb (FLAG_NOT_FOCUSABLE, zero interference with underlying apps).
 * - Expanded: interactive mini-console with mode pills, scrollable preset chips, live step trace,
 *   one-tap "Save as Preset", risk confirmation & EditText keyboard input.
 */
internal class PhoneAgentOverlayWindow(private val service: PaAccessibilityService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectorJob: Job? = null

    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var orbView: TextView? = null
    private var panelView: LinearLayout? = null
    private var recordingPillView: LinearLayout? = null
    private var recordingStatusTv: TextView? = null
    private var recordingPauseBtn: TextView? = null
    private var takeoverPillView: LinearLayout? = null
    private var takeoverReasonTv: TextView? = null
    private var statusBadge: TextView? = null
    private var modeButtons: Map<PhoneAgentMode, TextView> = emptyMap()
    private var savePresetBtn: TextView? = null
    private var editDraftBtn: TextView? = null
    private var quizSubModeBtn: TextView? = null
    private var quizKbScopeBtn: TextView? = null
    private var presetContainer: LinearLayout? = null
    private var lastPresetsVersion: Int = -1
    private var messagesContainer: LinearLayout? = null
    private var messagesScroll: ScrollView? = null
    private var confirmBar: LinearLayout? = null
    private var confirmText: TextView? = null
    private var appFenceBar: LinearLayout? = null
    private var appFenceText: TextView? = null
    private var countdownBar: LinearLayout? = null
    private var countdownText: TextView? = null
    private var countdownCancelBtn: TextView? = null
    private var countdownRunBtn: TextView? = null
    private var varFormBar: LinearLayout? = null
    private var varFormTitle: TextView? = null
    private var varFormFieldsContainer: LinearLayout? = null
    private val varInputMap = LinkedHashMap<String, EditText>()
    private var renderedVarPromptKey: String = ""
    private var lastRecordingActive: Boolean = false
    private var lastTakeoverActive: Boolean = false
    private var inputField: EditText? = null
    private var sendBtn: TextView? = null
    private var stopOrClearBtn: TextView? = null
    private var expanded = false
    private var savedOrbX = 16
    private var savedOrbY = 260

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        service.resources.displayMetrics,
    ).toInt()

    fun isShowing(): Boolean = rootView != null

    fun show(startExpanded: Boolean = false): Boolean {
        if (!Settings.canDrawOverlays(service)) return false
        if (rootView != null) {
            if (startExpanded && !expanded) setExpanded(true)
            return true
        }
        val presetStore = PhoneAgentPresetStore(service)
        PhoneAgentBus.syncMode(presetStore.getMode())
        PhoneAgentBus.update {
            it.copy(
                quizContinuous = presetStore.isQuizContinuous(),
                quizKbScope = presetStore.getQuizKbScope(),
            )
        }
        lastPresetsVersion = -1
        val root = FrameLayout(service)
        val orb = buildOrbView()
        val panel = buildPanelView()
        val recPill = buildRecordingPillView()
        val tkPill = buildTakeoverPillView()
        panel.visibility = View.GONE
        recPill.visibility = View.GONE
        tkPill.visibility = View.GONE
        root.addView(orb)
        root.addView(panel)
        root.addView(recPill)
        root.addView(tkPill)

        val dm = service.resources.displayMetrics
        savedOrbX = (dm.widthPixels - dp(68)).coerceAtLeast(dp(12))
        savedOrbY = (dm.heightPixels * 0.32f).toInt()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedOrbX
            y = savedOrbY
        }

        val added = runCatching { wm.addView(root, lp); true }.getOrDefault(false)
        if (!added) return false

        rootView = root
        layoutParams = lp
        orbView = orb
        panelView = panel
        recordingPillView = recPill
        takeoverPillView = tkPill
        lastRecordingActive = false
        lastTakeoverActive = false
        expanded = false
        PhoneAgentBus.update { it.copy(overlayVisible = true, expanded = false) }
        startStateCollection()
        if (startExpanded) setExpanded(true)
        return true
    }

    fun hide() {
        collectorJob?.cancel()
        collectorJob = null
        val v = rootView
        rootView = null
        layoutParams = null
        orbView = null
        panelView = null
        recordingPillView = null
        recordingStatusTv = null
        recordingPauseBtn = null
        takeoverPillView = null
        takeoverReasonTv = null
        modeButtons = emptyMap()
        quizSubModeBtn = null
        quizKbScopeBtn = null
        savePresetBtn = null
        editDraftBtn = null
        appFenceBar = null
        appFenceText = null
        countdownBar = null
        countdownText = null
        countdownCancelBtn = null
        countdownRunBtn = null
        varFormBar = null
        varFormTitle = null
        varFormFieldsContainer = null
        varInputMap.clear()
        renderedVarPromptKey = ""
        lastRecordingActive = false
        lastTakeoverActive = false
        presetContainer = null
        expanded = false
        if (v != null) runCatching { wm.removeView(v) }
        PhoneAgentBus.update { it.copy(overlayVisible = false, expanded = false) }
    }

    suspend fun <T> withTemporarilyHidden(block: suspend () -> T): T {
        val wasVisible = rootView != null
        val wasExpanded = expanded
        if (wasVisible) {
            withContext(Dispatchers.Main) {
                rootView?.visibility = View.GONE
            }
            delay(120L)
        }
        return try {
            block()
        } finally {
            if (wasVisible) {
                delay(120L)
                withContext(Dispatchers.Main) {
                    rootView?.visibility = View.VISIBLE
                    if (wasExpanded && rootView != null) {
                        panelView?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun startStateCollection() {
        collectorJob?.cancel()
        collectorJob = uiScope.launch {
            combine(PhoneAgentBus.state, PhoneAutomationRecorder.state) { st, rec ->
                st to rec
            }.collect { (st, rec) ->
                renderState(st, rec)
            }
        }
    }

    private fun renderState(st: PhoneAgentUiState, rec: PhoneRecorderState) {
        if (rec.recording != lastRecordingActive) {
            lastRecordingActive = rec.recording
            val root = rootView
            val lp = layoutParams
            if (root != null && lp != null) {
                if (rec.recording) {
                    hideKeyboard()
                    orbView?.visibility = View.GONE
                    panelView?.visibility = View.GONE
                    recordingPillView?.visibility = View.VISIBLE
                    lp.width = WindowManager.LayoutParams.WRAP_CONTENT
                    lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                    lp.gravity = Gravity.TOP or Gravity.START
                    lp.x = dp(12)
                    lp.y = savedOrbY
                    lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    runCatching { wm.updateViewLayout(root, lp) }
                } else {
                    recordingPillView?.visibility = View.GONE
                    setExpanded(expanded)
                }
            }
        }
        if (rec.recording) {
            recordingStatusTv?.text = if (rec.paused) {
                "⏸ 暂停 (${rec.steps.size}步)"
            } else {
                "🔴 录 ${rec.steps.size} 步"
            }
            recordingPauseBtn?.text = if (rec.paused) "▶" else "⏸"
            return
        }

        val takeoverActive = st.pendingTakeover != null
        if (takeoverActive != lastTakeoverActive) {
            lastTakeoverActive = takeoverActive
            val root = rootView
            val lp = layoutParams
            if (root != null && lp != null) {
                if (takeoverActive) {
                    hideKeyboard()
                    orbView?.visibility = View.GONE
                    panelView?.visibility = View.GONE
                    recordingPillView?.visibility = View.GONE
                    takeoverPillView?.visibility = View.VISIBLE
                    lp.width = WindowManager.LayoutParams.WRAP_CONTENT
                    lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                    lp.gravity = Gravity.TOP or Gravity.START
                    lp.x = dp(12)
                    lp.y = dp(48)
                    lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    runCatching { wm.updateViewLayout(root, lp) }
                } else {
                    takeoverPillView?.visibility = View.GONE
                    setExpanded(expanded)
                }
            }
        }
        if (takeoverActive) {
            takeoverReasonTv?.text = "🔐 ${st.pendingTakeover?.reason ?: "待您处理"}"
            return
        }

        statusBadge?.text = st.stepProgress.ifBlank { st.statusText }
        val orb = orbView
        if (orb != null) {
            orb.text = if (st.running) "⚡" else "AI"
            orb.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (st.running) Color.parseColor("#2E8B63") else Color.parseColor("#1F6FEB"))
                setStroke(dp(2), Color.WHITE)
            }
        }
        modeButtons.forEach { (mode, tv) ->
            val selected = mode == st.mode
            tv.setTextColor(Color.parseColor(if (selected) "#FFFFFF" else "#475467"))
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(if (selected) "#1F6FEB" else "#EEF2F7"))
            }
        }
        quizSubModeBtn?.let { qBtn ->
            if (st.mode == PhoneAgentMode.QUIZ) {
                qBtn.visibility = View.VISIBLE
                qBtn.text = if (st.quizContinuous) "↻ 连答" else "① 单题"
                qBtn.setTextColor(Color.parseColor(if (st.quizContinuous) "#1D6F4B" else "#1F6FEB"))
                qBtn.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor(if (st.quizContinuous) "#E7F5EE" else "#EAF2FE"))
                    setStroke(dp(1), Color.parseColor(if (st.quizContinuous) "#A6D9BE" else "#C5DCFC"))
                }
            } else {
                qBtn.visibility = View.GONE
            }
        }
        quizKbScopeBtn?.let { kBtn ->
            if (st.mode == PhoneAgentMode.QUIZ) {
                kBtn.visibility = View.VISIBLE
                val isOff = st.quizKbScope == DocumentKnowledgeBase.QUIZ_SCOPE_OFF
                kBtn.text = when (st.quizKbScope) {
                    DocumentKnowledgeBase.QUIZ_SCOPE_ALL -> "📚 全部题库"
                    DocumentKnowledgeBase.QUIZ_SCOPE_OFF -> "📚 题库关"
                    else -> "📚 ${st.quizKbScope}"
                }
                kBtn.setTextColor(Color.parseColor(if (isOff) "#667085" else "#6941C6"))
                kBtn.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor(if (isOff) "#F2F4F7" else "#F4EBFF"))
                    setStroke(dp(1), Color.parseColor(if (isOff) "#D0D5DD" else "#D6BBFB"))
                }
            } else {
                kBtn.visibility = View.GONE
            }
        }
        val hasDraft = !st.running && st.lastGeneratedScript != null
        savePresetBtn?.visibility = if (hasDraft) View.VISIBLE else View.GONE
        editDraftBtn?.visibility = if (hasDraft) View.VISIBLE else View.GONE

        if (lastPresetsVersion != st.presetsVersion) {
            lastPresetsVersion = st.presetsVersion
            rebuildPresetChips()
        }

        stopOrClearBtn?.text = if (st.running) "停止" else "清空"
        sendBtn?.text = if (st.mode == PhoneAgentMode.QUIZ) "开答" else "发送"
        sendBtn?.alpha = if (st.running) 0.55f else 1f
        inputField?.hint = if (st.mode == PhoneAgentMode.QUIZ) {
            "直接点「开答」，或补充学科/只答N题"
        } else {
            "发指令给助理（如：打开菜鸟 / 总结屏幕）"
        }

        val bar = confirmBar
        if (bar != null) {
            val pending = st.pendingConfirm
            if (pending != null) {
                bar.visibility = View.VISIBLE
                confirmText?.text = pending.summary
            } else {
                bar.visibility = View.GONE
            }
        }

        val afBar = appFenceBar
        if (afBar != null) {
            val af = st.pendingAppFence
            if (af != null) {
                afBar.visibility = View.VISIBLE
                appFenceText?.text = "🛡️ 安全围栏拦截「${af.appLabel}」：${af.reason}（仅本次任务可临时放行）"
            } else {
                afBar.visibility = View.GONE
            }
        }

        val cDownBar = countdownBar
        if (cDownBar != null) {
            val cd = st.pendingCountdown
            val ul = st.pendingUnlockPrompt
            when {
                cd != null -> {
                    cDownBar.visibility = View.VISIBLE
                    countdownText?.text = "⏰ ${cd.secondsLeft} 秒后自动执行「${cd.presetName}」"
                    countdownCancelBtn?.text = "取消"
                    countdownCancelBtn?.setOnClickListener {
                        PhoneAgentEngine.cancelScheduledCountdown(service, runNow = false)
                    }
                    countdownRunBtn?.setOnClickListener {
                        PhoneAgentEngine.cancelScheduledCountdown(service, runNow = true)
                    }
                }
                ul != null -> {
                    cDownBar.visibility = View.VISIBLE
                    countdownText?.text = "⏰ 锁屏期间「${ul.presetName}」已到点，是否现在运行？"
                    countdownCancelBtn?.text = "跳过"
                    countdownCancelBtn?.setOnClickListener {
                        PhoneAgentEngine.resolveUnlockPrompt(service, runNow = false)
                    }
                    countdownRunBtn?.setOnClickListener {
                        PhoneAgentEngine.resolveUnlockPrompt(service, runNow = true)
                    }
                }
                else -> cDownBar.visibility = View.GONE
            }
        }

        val vBar = varFormBar
        val vContainer = varFormFieldsContainer
        if (vBar != null && vContainer != null) {
            val vp = st.pendingVarPrompt
            if (vp != null && vp.variables.isNotEmpty()) {
                val promptKey = "${vp.preset.id}:${vp.variables.joinToString(",") { "${it.name}=${it.defaultValue}" }}"
                if (promptKey != renderedVarPromptKey) {
                    renderedVarPromptKey = promptKey
                    varFormTitle?.text = "填写「${vp.preset.name}」参数"
                    vContainer.removeAllViews()
                    varInputMap.clear()
                    vp.variables.forEach { v ->
                        val et = EditText(service).apply {
                            hint = v.label.ifBlank { v.name }
                            setText(v.defaultValue)
                            setTextColor(Color.parseColor("#182230"))
                            setHintTextColor(Color.parseColor("#98A2B3"))
                            textSize = 12.5f
                            isSingleLine = true
                            setPadding(dp(8), dp(6), dp(8), dp(6))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(8).toFloat()
                                setColor(Color.WHITE)
                                setStroke(dp(1), Color.parseColor("#D0D5DD"))
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { setMargins(0, dp(4), 0, 0) }
                        }
                        varInputMap[v.name] = et
                        vContainer.addView(et)
                    }
                }
                vBar.visibility = View.VISIBLE
            } else {
                renderedVarPromptKey = ""
                varInputMap.clear()
                vBar.visibility = View.GONE
            }
        }

        val container = messagesContainer ?: return
        container.removeAllViews()
        if (st.messages.isEmpty()) {
            val emptyTv = TextView(service).apply {
                text = if (st.mode == PhoneAgentMode.QUIZ) {
                    "已切到「答题」模式（${if (st.quizContinuous) "连续答题" else "单题模式"}）。打开题目页面后直接点右下角「开答」即可；多选/计算/反向题会自动二次复核，遇分歧或交卷自动暂停。"
                } else {
                    "已就绪（${st.mode.label}模式）。点击上方预设一键执行，或输入操控指令（如「打开菜鸟查待取快递」）。"
                }
                setTextColor(Color.parseColor("#66768A"))
                textSize = 12f
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
            container.addView(emptyTv)
        } else {
            st.messages.forEach { msg ->
                container.addView(buildMessageRow(msg))
            }
        }
        messagesScroll?.post { messagesScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun rebuildPresetChips() {
        val row = presetContainer ?: return
        row.removeAllViews()
        val store = PhoneAgentPresetStore(service)
        store.listAll().forEach { preset ->
            val chip = TextView(service).apply {
                text = preset.name
                setTextColor(Color.parseColor("#1F6FEB"))
                textSize = 11.5f
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor("#EAF2FE"))
                    setStroke(dp(1), Color.parseColor("#C5DCFC"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, 0, dp(5), 0) }
                setOnClickListener {
                    hideKeyboard()
                    PhoneAgentEngine.runPreset(service, preset)
                }
            }
            row.addView(chip)
        }
    }

    private fun buildMessageRow(msg: PhoneAgentLogItem): View {
        val wrapper = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (msg.role == "user") Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, dp(3), 0, dp(3)) }
        }
        val bgColor = when (msg.role) {
            "user" -> Color.parseColor("#DCEBFA")
            "step" -> Color.parseColor("#E7F5EE")
            "error" -> Color.parseColor("#FDECEC")
            else -> Color.parseColor("#F1F5FA")
        }
        val inkColor = when (msg.role) {
            "step" -> Color.parseColor("#1D6F4B")
            "error" -> Color.parseColor("#B42318")
            else -> Color.parseColor("#182230")
        }
        val tv = TextView(service).apply {
            text = msg.text
            setTextColor(inkColor)
            textSize = if (msg.role == "step") 11.5f else 13f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(bgColor)
            }
            maxWidth = (service.resources.displayMetrics.widthPixels * 0.72f).toInt()
        }
        wrapper.addView(tv)
        return wrapper
    }

    private fun setExpanded(next: Boolean) {
        val root = rootView ?: return
        val lp = layoutParams ?: return
        expanded = next
        val dm = service.resources.displayMetrics
        if (next) {
            orbView?.visibility = View.GONE
            recordingPillView?.visibility = View.GONE
            takeoverPillView?.visibility = View.GONE
            panelView?.visibility = View.VISIBLE
            lp.width = (dm.widthPixels * 0.90f).toInt()
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.x = 0
            lp.y = dp(48)
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        } else {
            hideKeyboard()
            panelView?.visibility = View.GONE
            recordingPillView?.visibility = View.GONE
            takeoverPillView?.visibility = View.GONE
            orbView?.visibility = View.VISIBLE
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = savedOrbX
            lp.y = savedOrbY
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        runCatching { wm.updateViewLayout(root, lp) }
        PhoneAgentBus.update { it.copy(expanded = next) }
    }

    private fun hideKeyboard() {
        val imm = service.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        inputField?.windowToken?.let { imm?.hideSoftInputFromWindow(it, 0) }
    }

    private fun buildOrbView(): TextView {
        val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        return TextView(service).apply {
            text = "AI"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1F6FEB"))
                setStroke(dp(2), Color.WHITE)
            }
            setOnTouchListener { _, event ->
                layoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = this@PhoneAgentOverlayWindow.layoutParams?.x ?: 0
                        startY = this@PhoneAgentOverlayWindow.layoutParams?.y ?: 0
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                        if (moved) {
                            val wlp = this@PhoneAgentOverlayWindow.layoutParams ?: return@setOnTouchListener true
                            wlp.x = startX + dx
                            wlp.y = (startY + dy).coerceAtLeast(dp(24))
                            savedOrbX = wlp.x
                            savedOrbY = wlp.y
                            rootView?.let { rv -> runCatching { wm.updateViewLayout(rv, wlp) } }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) setExpanded(true)
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun buildRecordingPillView(): LinearLayout {
        val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(10).toFloat()
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#182230"))
                setStroke(dp(1), Color.parseColor("#F04438"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnTouchListener { _, event ->
                layoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = this@PhoneAgentOverlayWindow.layoutParams?.x ?: 0
                        startY = this@PhoneAgentOverlayWindow.layoutParams?.y ?: 0
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                        if (moved) {
                            val wlp = this@PhoneAgentOverlayWindow.layoutParams ?: return@setOnTouchListener true
                            wlp.x = startX + dx
                            wlp.y = (startY + dy).coerceAtLeast(dp(24))
                            savedOrbY = wlp.y
                            rootView?.let { rv -> runCatching { wm.updateViewLayout(rv, wlp) } }
                        }
                        true
                    }
                    else -> moved
                }
            }
        }

        val statusTv = TextView(service).apply {
            text = "🔴 录 0 步"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(6), 0)
        }
        recordingStatusTv = statusTv
        pill.addView(statusTv)

        val pauseBtn = makeMiniButton("⏸", "#182230", "#F2F4F7", leftMargin = false) {
            PhoneAutomationRecorder.togglePause()
        }
        recordingPauseBtn = pauseBtn
        pill.addView(pauseBtn)

        val stopRecBtn = makeMiniButton("⏹ 完成", "#FFFFFF", "#F04438") {
            val draft = PhoneAutomationRecorder.stop(service)
            setExpanded(true)
            if (draft != null) {
                PhoneAgentBus.appendMessage(
                    "step",
                    "✅ 已录制 ${draft.steps.size} 步操作，可点「★ 存为预设」快速保存，或点「✎ 精细编辑」设变量/AI 优化",
                )
            } else {
                PhoneAgentBus.appendMessage("agent", "未录制到有效操作（已自动过滤密码框与系统键盘点击）。")
            }
        }
        pill.addView(stopRecBtn)
        return pill
    }

    private fun buildTakeoverPillView(): LinearLayout {
        val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(10).toFloat()
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#1D2939"))
                setStroke(dp(1), Color.parseColor("#F79009"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnTouchListener { _, event ->
                layoutParams ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = this@PhoneAgentOverlayWindow.layoutParams?.x ?: 0
                        startY = this@PhoneAgentOverlayWindow.layoutParams?.y ?: 0
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                        if (moved) {
                            val wlp = this@PhoneAgentOverlayWindow.layoutParams ?: return@setOnTouchListener true
                            wlp.x = startX + dx
                            wlp.y = (startY + dy).coerceAtLeast(dp(24))
                            rootView?.let { rv -> runCatching { wm.updateViewLayout(rv, wlp) } }
                        }
                        true
                    }
                    else -> moved
                }
            }
        }

        val reasonTv = TextView(service).apply {
            text = "🔐 待您处理"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(6), 0)
        }
        takeoverReasonTv = reasonTv
        pill.addView(reasonTv)

        pill.addView(makeMiniButton("▶ 继续", "#FFFFFF", "#12B76A", leftMargin = false) {
            PhoneAgentBus.resolveTakeover(true)
        })
        pill.addView(makeMiniButton("⏹ 结束", "#FFFFFF", "#F04438") {
            PhoneAgentBus.resolveTakeover(false)
        })
        return pill
    }

    private fun buildPanelView(): LinearLayout {
        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(12).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#FAFCFF"))
                setStroke(dp(1), Color.parseColor("#C9D8EA"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // Header
        val header = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(service).apply {
            val agentName = runCatching { AgentProfileStore(service).load().name }.getOrDefault("个人助理")
            text = "$agentName · 手机操控"
            setTextColor(Color.parseColor("#182230"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badge = TextView(service).apply {
            text = "就绪"
            setTextColor(Color.parseColor("#1F6FEB"))
            textSize = 11f
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#E6F0FD"))
            }
        }
        statusBadge = badge
        val collapseBtn = makeMiniButton("收起", "#475467", "#EEF2F7") { setExpanded(false) }
        val closeBtn = makeMiniButton("×", "#B42318", "#FDECEC") {
            PhoneAgentEngine.stop()
            AccessibilityAgentPrefs(service).setOverlayEnabled(false)
            hide()
        }
        header.addView(titleTv)
        header.addView(badge)
        header.addView(collapseBtn)
        header.addView(closeBtn)
        panel.addView(header)

        // Mode switcher row + quiz toggle + optional "Save as Preset" chip
        val modeScroll = HorizontalScrollView(service).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, dp(6), 0, 0) }
        }
        val modeRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeBtnMap = mutableMapOf<PhoneAgentMode, TextView>()
        PhoneAgentMode.entries.forEachIndexed { i, mode ->
            val btn = TextView(service).apply {
                text = mode.label
                textSize = 11.5f
                setPadding(dp(8), dp(3), dp(8), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { if (i > 0) setMargins(dp(4), 0, 0, 0) }
                setOnClickListener { PhoneAgentEngine.setMode(service, mode) }
            }
            modeBtnMap[mode] = btn
            modeRow.addView(btn)
        }
        modeButtons = modeBtnMap

        val qSubBtn = TextView(service).apply {
            text = "↻ 连答"
            textSize = 11f
            visibility = View.GONE
            setPadding(dp(8), dp(3), dp(8), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(6), 0, 0, 0) }
            setOnClickListener {
                PhoneAgentEngine.setQuizContinuous(service, !PhoneAgentBus.state.value.quizContinuous)
            }
        }
        quizSubModeBtn = qSubBtn
        modeRow.addView(qSubBtn)

        val kScopeBtn = TextView(service).apply {
            text = "📚 全部题库"
            textSize = 11f
            visibility = View.GONE
            setPadding(dp(8), dp(3), dp(8), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(5), 0, 0, 0) }
            setOnClickListener {
                PhoneAgentEngine.cycleQuizKbScope(service)
            }
        }
        quizKbScopeBtn = kScopeBtn
        modeRow.addView(kScopeBtn)

        val saveBtn = TextView(service).apply {
            text = "★ 存为预设"
            setTextColor(Color.parseColor("#1D6F4B"))
            textSize = 11.5f
            visibility = View.GONE
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#E7F5EE"))
                setStroke(dp(1), Color.parseColor("#A6D9BE"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(6), 0, 0, 0) }
            setOnClickListener {
                val candidate = PhoneAgentBus.state.value.lastGeneratedScript ?: return@setOnClickListener
                val saved = PhoneAgentPresetStore(service).saveCustomPreset(candidate)
                PhoneAgentBus.update { it.copy(lastGeneratedScript = null) }
                PhoneAgentBus.appendMessage("step", "⚡ 已保存为预设「${saved.name}」，可随时一键复用")
            }
        }
        savePresetBtn = saveBtn
        modeRow.addView(saveBtn)

        val eDraftBtn = TextView(service).apply {
            text = "✎ 精细编辑"
            setTextColor(Color.parseColor("#1F6FEB"))
            textSize = 11.5f
            visibility = View.GONE
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#EAF2FE"))
                setStroke(dp(1), Color.parseColor("#C5DCFC"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(5), 0, 0, 0) }
            setOnClickListener {
                setExpanded(false)
                val openIntent = Intent(service, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    putExtra(PhoneAutomationScheduler.EXTRA_OPEN_DRAFT_EDITOR, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { service.startActivity(openIntent) }
            }
        }
        editDraftBtn = eDraftBtn
        modeRow.addView(eDraftBtn)

        modeScroll.addView(modeRow)
        panel.addView(modeScroll)

        // Messages ScrollView
        val scroll = ScrollView(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(168),
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
            isVerticalScrollBarEnabled = true
        }
        val msgList = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        scroll.addView(msgList)
        messagesScroll = scroll
        messagesContainer = msgList
        panel.addView(scroll)

        // High-risk confirm bar (hidden by default)
        val cBar = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#FFF7E6"))
                setStroke(dp(1), Color.parseColor("#F5C369"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(6)) }
        }
        val cText = TextView(service).apply {
            setTextColor(Color.parseColor("#8A4B08"))
            textSize = 12f
        }
        confirmText = cText
        val cBtns = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
        }
        cBtns.addView(makeMiniButton("取消", "#B42318", "#FDECEC") { PhoneAgentBus.resolveConfirmation(false) })
        cBtns.addView(makeMiniButton("确认执行", "#FFFFFF", "#2E8B63") { PhoneAgentBus.resolveConfirmation(true) })
        cBar.addView(cText)
        cBar.addView(cBtns)
        confirmBar = cBar
        panel.addView(cBar)

        // App Safety Fence bar (hidden by default)
        val afBar = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#FEF3F2"))
                setStroke(dp(1), Color.parseColor("#FDA29B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(6)) }
        }
        val afText = TextView(service).apply {
            setTextColor(Color.parseColor("#B42318"))
            textSize = 12f
        }
        appFenceText = afText
        val afBtns = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
        }
        afBtns.addView(makeMiniButton("🛑 终止任务", "#FFFFFF", "#D92D20") {
            PhoneAgentBus.resolveAppFenceOverride(false)
        })
        afBtns.addView(makeMiniButton("🔓 本次临时放行", "#B42318", "#FEE4E2") {
            PhoneAgentBus.resolveAppFenceOverride(true)
        })
        afBar.addView(afText)
        afBar.addView(afBtns)
        appFenceBar = afBar
        panel.addView(afBar)

        // Countdown / Unlock deferred prompt bar (hidden by default)
        val cdBar = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#EFF8FF"))
                setStroke(dp(1), Color.parseColor("#84CAFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(6)) }
        }
        val cdText = TextView(service).apply {
            setTextColor(Color.parseColor("#175CD3"))
            textSize = 12f
        }
        countdownText = cdText
        val cdBtns = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(4), 0, 0)
        }
        val cdCancel = makeMiniButton("取消", "#B42318", "#FDECEC") { }
        val cdRun = makeMiniButton("立即执行", "#FFFFFF", "#1F6FEB") { }
        countdownCancelBtn = cdCancel
        countdownRunBtn = cdRun
        cdBtns.addView(cdCancel)
        cdBtns.addView(cdRun)
        cdBar.addView(cdText)
        cdBar.addView(cdBtns)
        countdownBar = cdBar
        panel.addView(cdBar)

        // Inline Variable Input Form Bar (hidden by default)
        val vfBar = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#F9FAFB"))
                setStroke(dp(1), Color.parseColor("#D0D5DD"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(6)) }
        }
        val vfTitle = TextView(service).apply {
            setTextColor(Color.parseColor("#182230"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        }
        varFormTitle = vfTitle
        val vfFields = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        varFormFieldsContainer = vfFields
        val vfBtns = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        vfBtns.addView(makeMiniButton("取消", "#475467", "#EEF2F7") {
            hideKeyboard()
            PhoneAgentEngine.dismissVarPrompt()
        })
        vfBtns.addView(makeMiniButton("立即运行", "#FFFFFF", "#1F6FEB") {
            hideKeyboard()
            val values = varInputMap.mapValues { (_, et) -> et.text?.toString().orEmpty() }
            PhoneAgentEngine.submitVarPrompt(service, values)
        })
        vfBar.addView(vfTitle)
        vfBar.addView(vfFields)
        vfBar.addView(vfBtns)
        varFormBar = vfBar
        panel.addView(vfBar)

        // Horizontal scrollable preset chips bar
        val presetScroll = HorizontalScrollView(service).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(5)) }
        }
        val presetRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScroll.addView(presetRow)
        presetContainer = presetRow
        panel.addView(presetScroll)

        // Quick action chips
        val quickRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(6)) }
        }
        quickRow.addView(makeMiniButton("返回", "#344054", "#F2F4F7", leftMargin = false) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            PhoneAgentBus.appendMessage("step", "⚡ 已执行返回")
        })
        quickRow.addView(makeMiniButton("桌面", "#344054", "#F2F4F7") {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            PhoneAgentBus.appendMessage("step", "⚡ 已返回桌面")
        })
        quickRow.addView(makeMiniButton("最近", "#344054", "#F2F4F7") {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            PhoneAgentBus.appendMessage("step", "⚡ 已打开最近任务")
        })
        quickRow.addView(makeMiniButton("🔴 录制", "#B42318", "#FEF3F2") {
            hideKeyboard()
            PhoneAutomationRecorder.start(service)
        })
        val copyBtn = makeMiniButton("复制", "#1F6FEB", "#EAF2FE") {
            val text = PhoneAgentBus.exportMessagesForClipboard(3600)
            if (text.isBlank()) {
                Toast.makeText(service, "暂无对话可复制", Toast.LENGTH_SHORT).show()
            } else {
                val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("pa_agent_messages", text))
                Toast.makeText(service, "已复制近期对话（≤3600字，长按复制精简诊断）", Toast.LENGTH_SHORT).show()
            }
        }
        copyBtn.setOnLongClickListener {
            val report = PhoneAgentBus.exportCompactDebugForClipboard(service, 3600)
            val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("pa_agent_debug", report))
            Toast.makeText(service, "已复制精简诊断（≤3600字防微信崩溃；完整日志请在应用内发 .txt 文件）", Toast.LENGTH_SHORT).show()
            true
        }
        quickRow.addView(copyBtn)
        val stopClear = makeMiniButton("清空", "#667085", "#F2F4F7") {
            if (PhoneAgentBus.state.value.running) PhoneAgentEngine.stop() else PhoneAgentBus.clearMessages()
        }
        stopOrClearBtn = stopClear
        quickRow.addView(stopClear)
        panel.addView(quickRow)

        // Input row
        val inputRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val edit = EditText(service).apply {
            hint = "发指令给助理（如：打开菜鸟 / 总结屏幕）"
            setHintTextColor(Color.parseColor("#98A2B3"))
            setTextColor(Color.parseColor("#182230"))
            textSize = 13f
            maxLines = 2
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#F3F6FA"))
                setStroke(dp(1), Color.parseColor("#D5E0EC"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitInput()
                    true
                } else false
            }
        }
        inputField = edit
        val send = TextView(service).apply {
            text = "发送"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#1F6FEB"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(6), 0, 0, 0) }
            setOnClickListener { submitInput() }
        }
        sendBtn = send
        inputRow.addView(edit)
        inputRow.addView(send)
        panel.addView(inputRow)

        return panel
    }

    private fun submitInput() {
        val st = PhoneAgentBus.state.value
        val text = inputField?.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) {
            if (st.mode == PhoneAgentMode.QUIZ && !st.running) {
                hideKeyboard()
                val prompt = if (st.quizContinuous) "开始连续高精度答题" else "解答当前这道题"
                PhoneAgentEngine.runUserPrompt(service, prompt, modeOverride = PhoneAgentMode.QUIZ)
            }
            return
        }
        inputField?.setText("")
        hideKeyboard()
        PhoneAgentEngine.runUserPrompt(service, text)
    }

    private fun makeMiniButton(
        label: String,
        textColorHex: String,
        bgHex: String,
        leftMargin: Boolean = true,
        onClick: () -> Unit,
    ): TextView = TextView(service).apply {
        text = label
        setTextColor(Color.parseColor(textColorHex))
        textSize = 11.5f
        setPadding(dp(9), dp(4), dp(9), dp(4))
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(bgHex))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { if (leftMargin) setMargins(dp(5), 0, 0, 0) }
        setOnClickListener { onClick() }
    }

    fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}

internal suspend fun PaAccessibilityService.dispatchTapGesture(x: Float, y: Float): Boolean =
    suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(
            desc,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null,
        )
        if (!dispatched && cont.isActive) cont.resume(false)
    }

internal suspend fun PaAccessibilityService.dispatchLongPressGesture(
    x: Float,
    y: Float,
    durationMs: Long = 650L,
): Boolean = suspendCancellableCoroutine { cont ->
    val path = Path().apply { moveTo(x, y) }
    val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(450L, 1500L))
    val desc = GestureDescription.Builder().addStroke(stroke).build()
    val dispatched = dispatchGesture(
        desc,
        object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        },
        null,
    )
    if (!dispatched && cont.isActive) cont.resume(false)
}

internal data class SwipeGestureSpec(
    val sx: Float,
    val sy: Float,
    val ex: Float,
    val ey: Float,
    val dragMs: Long,
    val holdMs: Long,
)

internal fun computeSwipeGestureSpec(
    widthPx: Float,
    heightPx: Float,
    direction: String,
    startNormX: Int = -1,
    startNormY: Int = -1,
    endNormX: Int = -1,
    endNormY: Int = -1,
    durationMs: Long = 0L,
): SwipeGestureSpec {
    val w = widthPx.coerceAtLeast(16f)
    val h = heightPx.coerceAtLeast(16f)
    val hasCustom = startNormX in 0..1000 && startNormY in 0..1000 && endNormX in 0..1000 && endNormY in 0..1000
    val (sx, sy, ex, ey) = when {
        hasCustom -> listOf(
            (w * (startNormX / 1000f)).coerceIn(4f, w - 4f),
            (h * (startNormY / 1000f)).coerceIn(4f, h - 4f),
            (w * (endNormX / 1000f)).coerceIn(4f, w - 4f),
            (h * (endNormY / 1000f)).coerceIn(4f, h - 4f),
        )
        direction == "up" -> listOf(w * 0.5f, h * 0.42f, w * 0.5f, h * 0.76f)
        direction == "left" -> listOf(w * 0.80f, h * 0.50f, w * 0.18f, h * 0.50f)
        direction == "right" -> listOf(w * 0.20f, h * 0.50f, w * 0.82f, h * 0.50f)
        else -> listOf(w * 0.5f, h * 0.76f, w * 0.5f, h * 0.42f) // down = 34% controlled drag with ~2-3 overlap rows
    }
    val isVertical = kotlin.math.abs(ey - sy) >= kotlin.math.abs(ex - sx)
    val dragMs = if (isVertical) {
        if (durationMs > 0L) durationMs.coerceIn(260L, 1200L) else 600L
    } else {
        if (durationMs > 0L) durationMs.coerceIn(180L, 1200L) else 320L
    }
    val holdMs = if (isVertical) 180L else 0L
    return SwipeGestureSpec(sx = sx, sy = sy, ex = ex, ey = ey, dragMs = dragMs, holdMs = holdMs)
}

internal suspend fun PaAccessibilityService.dispatchSwipeGesture(down: Boolean): Boolean =
    dispatchCustomSwipeGesture(if (down) "down" else "up")

internal suspend fun PaAccessibilityService.dispatchCustomSwipeGesture(
    direction: String,
    startNormX: Int = -1,
    startNormY: Int = -1,
    endNormX: Int = -1,
    endNormY: Int = -1,
    durationMs: Long = 0L,
): Boolean = suspendCancellableCoroutine { cont ->
    val dm = resources.displayMetrics
    val spec = computeSwipeGestureSpec(
        widthPx = dm.widthPixels.toFloat(),
        heightPx = dm.heightPixels.toFloat(),
        direction = direction,
        startNormX = startNormX,
        startNormY = startNormY,
        endNormX = endNormX,
        endNormY = endNormY,
        durationMs = durationMs,
    )
    val dragPath = Path().apply {
        moveTo(spec.sx, spec.sy)
        lineTo(spec.ex, spec.ey)
    }
    if (spec.holdMs <= 0L) {
        val stroke = GestureDescription.StrokeDescription(dragPath, 0L, spec.dragMs)
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(
            desc,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null,
        )
        if (!dispatched && cont.isActive) cont.resume(false)
        return@suspendCancellableCoroutine
    }

    val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, spec.dragMs, true)
    val phase1Desc = GestureDescription.Builder().addStroke(dragStroke).build()
    val dispatched = dispatchGesture(
        phase1Desc,
        object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (!cont.isActive) return
                val holdPath = Path().apply {
                    moveTo(spec.ex, spec.ey)
                    lineTo(spec.ex, spec.ey)
                }
                val holdStroke = dragStroke.continueStroke(holdPath, 0L, spec.holdMs, false)
                val phase2Desc = GestureDescription.Builder().addStroke(holdStroke).build()
                val holdDispatched = dispatchGesture(
                    phase2Desc,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null,
                )
                if (!holdDispatched && cont.isActive) cont.resume(false)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        },
        null,
    )
    if (!dispatched && cont.isActive) cont.resume(false)
}

internal fun openOverlayPermissionSettings(context: Context): Boolean = runCatching {
    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
}.getOrDefault(false)
