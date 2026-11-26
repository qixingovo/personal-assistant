package ai.pa.android.local

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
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
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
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
) {
    fun displayLabel(): String = listOf(text, desc).filter { it.isNotBlank() }.distinct().joinToString(" / ")

    fun toPromptLine(): String {
        val label = displayLabel().take(60)
        val flags = buildList {
            if (clickable) add("可点击")
            if (editable) add("可输入")
        }.joinToString(",")
        val flagPart = if (flags.isNotBlank()) " ($flags)" else ""
        return "[$id] $role \"$label\"$flagPart"
    }
}

internal data class StructuredScreenDump(
    val packageName: String,
    val appName: String,
    val nodes: List<CapturedUiNode>,
) {
    fun toPromptText(): String {
        if (nodes.isEmpty()) return "当前应用：$appName ($packageName)\n（当前界面未检测到可读控件）"
        val body = nodes.joinToString("\n") { it.toPromptLine() }
        return "当前应用：$appName ($packageName)\n界面元素（共 ${nodes.size} 项）：\n$body"
    }
}

internal data class PhoneAgentActionPlan(
    val say: String = "",
    val action: String = "done", // none | click | input | scroll_down | scroll_up | back | home | open_app | wait | done
    val nodeId: Int = -1,
    val text: String = "",
    val needsConfirm: Boolean = false,
)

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

internal data class PhoneAgentUiState(
    val running: Boolean = false,
    val overlayVisible: Boolean = false,
    val expanded: Boolean = false,
    val statusText: String = "就绪",
    val messages: List<PhoneAgentLogItem> = emptyList(),
    val pendingConfirm: PendingHighRiskConfirm? = null,
)

internal object PhoneAgentBus {
    private val _state = MutableStateFlow(PhoneAgentUiState())
    val state: StateFlow<PhoneAgentUiState> = _state.asStateFlow()

    @Volatile
    private var confirmDeferred: CompletableDeferred<Boolean>? = null

    fun update(transform: (PhoneAgentUiState) -> PhoneAgentUiState) {
        _state.value = transform(_state.value)
    }

    fun appendMessage(role: String, text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        update { cur -> cur.copy(messages = (cur.messages + PhoneAgentLogItem(role = role, text = clean)).takeLast(40)) }
    }

    fun clearMessages() {
        update { it.copy(messages = emptyList(), pendingConfirm = null, statusText = if (it.running) it.statusText else "就绪") }
    }

    suspend fun awaitUserConfirmation(confirm: PendingHighRiskConfirm): Boolean {
        val d = CompletableDeferred<Boolean>()
        confirmDeferred?.cancel()
        confirmDeferred = d
        update { it.copy(pendingConfirm = confirm, statusText = "等待高风险确认") }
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
}

internal object PhoneAgentEngine {
    private const val MAX_STEPS = 8
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val HIGH_RISK_RE = Regex(
        "支付|付款|转账|确认订单|提交订单|立即购买|立即支付|去结算|发红包|确认转账|删除|永久删除|卸载|注销|清空全部|格式化|密码|验证码",
    )

    private const val AGENT_SYSTEM_PROMPT = """你是运行在用户 Android 手机上的「悬浮窗 GUI 操控 Agent」（观察屏幕 → 规划决策 → 单步精准执行）。
每轮你会收到：1) 用户的目标指令；2) 已执行步骤与结果轨迹；3) 当前活动窗口的编号控件列表。

必须且只能返回一个合法 JSON 对象：
{
  "say": "给用户看的一句简短自然的中文汇报（正在做什么，或最终回答）",
  "action": "click | input | scroll_down | scroll_up | back | home | open_app | wait | done",
  "node_id": -1,
  "text": "",
  "needs_confirm": false
}

【核心操控策略】
1. 问答即止：若用户只是让你读屏、总结、翻译、比价或提取信息，或者目标页面已经达到用户要求，立即返回 action="done"，在 say 中给出清晰完整的结论，绝不多余点击。
2. 跨应用启动：若当前不在目标 App 内，优先使用 action="open_app" 并在 text 填入准确的中文应用名（如 "微信"、"淘宝"、"拼多多"、"菜鸟"、"设置"、"高德地图"、"小红书"、"哔哩哔哩"），比回桌面翻找图标更稳更快。
3. 搜索与输入两步法：用 action="input" 填入 node_id 与 text 后，下一步仔细观察屏幕是否已填入文字，再点击对应的「搜索 / 发送 / 确定」按钮，切勿对已填好内容的同一输入框重复执行 input。
4. 防死循环与自愈：仔细核对「已执行步骤」。若上一步刚点击过某 node_id 但当前界面毫无变化，严禁原地重复点击同一控件——应改试相邻父级入口、搜索栏、scroll_down 翻屏寻找，或坦诚告知用户卡点并 done。
5. 高风险强制确认（红线）：凡涉及【支付、付款、转账、发红包、提交/确认订单、外发消息/评论/朋友圈、删除文件/聊天记录、卸载应用、退出账号】的最后一步动作，必须将 needs_confirm 设为 true，并在 say 中说明即将点击的具体按钮请用户确认。
6. 隐私与验证止步：遇到密码框、短信验证码、人脸/指纹核验、滑块或图形 CAPTCHA 时，严禁尝试绕过或代填，立即返回 action="done" 并在 say 中请用户本人完成后再继续。"""

    fun isHighRisk(plan: PhoneAgentActionPlan, targetNode: CapturedUiNode?): Boolean {
        if (plan.needsConfirm) return true
        if (plan.action !in setOf("click", "input")) return false
        val hay = listOf(targetNode?.displayLabel().orEmpty(), plan.text, plan.say).joinToString(" ")
        return HIGH_RISK_RE.containsMatchIn(hay)
    }

    fun parsePlan(rawText: String): PhoneAgentActionPlan {
        val cleaned = rawText.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val slice = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned
        val obj = runCatching { json.parseToJsonElement(slice) as? JsonObject }.getOrNull()
            ?: return PhoneAgentActionPlan(say = rawText.trim().take(300), action = "done")
        val say = (obj["say"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val action = (obj["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty().ifBlank { "done" }
        val nodeId = (obj["node_id"] as? JsonPrimitive)?.intOrNull ?: -1
        val text = (obj["text"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val needsConfirm = (obj["needs_confirm"] as? JsonPrimitive)?.booleanOrNull ?: false
        return PhoneAgentActionPlan(say = say, action = action, nodeId = nodeId, text = text, needsConfirm = needsConfirm)
    }

    fun stop() {
        PhoneAgentBus.resolveConfirmation(false)
        activeJob?.cancel()
        activeJob = null
        PhoneAgentBus.update { it.copy(running = false, statusText = "已停止", pendingConfirm = null) }
    }

    fun runUserPrompt(context: Context, userPrompt: String) {
        val clean = userPrompt.trim()
        if (clean.isBlank()) return
        stop()
        PhoneAgentBus.appendMessage("user", clean)
        val appCtx = context.applicationContext ?: context
        activeJob = scope.launch {
            PhoneAgentBus.update { it.copy(running = true, statusText = "思考中…") }
            try {
                val settings = ModelSettings(appCtx)
                val config = runCatching { settings.load() }.getOrNull()
                if (config == null || !config.configured) {
                    PhoneAgentBus.appendMessage("error", "尚未配置云端模型 API Key，请先在个人助理「设置 → 模型与电脑连接」完成配置。")
                    return@launch
                }
                val svc = ScreenPerceptionBridge.currentService()
                if (svc == null) {
                    PhoneAgentBus.appendMessage("error", "无障碍服务尚未连接，请在系统无障碍设置中开启「个人助理屏幕感知（实验）」。")
                    return@launch
                }
                val cloud = CloudModel(settings)
                val stepHistory = mutableListOf<String>()

                for (step in 1..MAX_STEPS) {
                    PhoneAgentBus.update { it.copy(statusText = "观察屏幕 ($step/$MAX_STEPS)…") }
                    val dump = withContext(Dispatchers.Main) { svc.captureStructuredScreen() }
                    val historyText = if (stepHistory.isEmpty()) "无" else stepHistory.joinToString("\n")
                    val turnPrompt = buildString {
                        append("用户指令：").append(clean).append("\n\n")
                        append("已执行步骤：\n").append(historyText).append("\n\n")
                        append("当前屏幕状态（第 $step/$MAX_STEPS 步）：\n").append(dump.toPromptText())
                    }
                    PhoneAgentBus.update { it.copy(statusText = "推理决策 ($step/$MAX_STEPS)…") }
                    val raw = cloud.complete(
                        config = config,
                        messages = listOf(
                            CloudModel.Message("system", AGENT_SYSTEM_PROMPT),
                            CloudModel.Message("user", turnPrompt),
                        ),
                        jsonObject = true,
                    )
                    val plan = parsePlan(raw)
                    if (plan.say.isNotBlank()) {
                        PhoneAgentBus.appendMessage("agent", plan.say)
                    }
                    if (plan.action == "done" || plan.action == "none") {
                        break
                    }

                    val targetNode = dump.nodes.firstOrNull { it.id == plan.nodeId }
                    if (isHighRisk(plan, targetNode)) {
                        val riskDesc = buildString {
                            append("即将执行高风险操作：")
                            when (plan.action) {
                                "click" -> append("点击「${targetNode?.displayLabel().orEmpty().ifBlank { "#${plan.nodeId}" }}」")
                                "input" -> append("输入「${plan.text.take(24)}」")
                                else -> append(plan.action)
                            }
                        }
                        val approved = PhoneAgentBus.awaitUserConfirmation(PendingHighRiskConfirm(riskDesc, plan))
                        if (!approved) {
                            PhoneAgentBus.appendMessage("step", "用户已取消该高风险操作。")
                            break
                        }
                    }

                    PhoneAgentBus.update { it.copy(statusText = "执行操作 ($step/$MAX_STEPS)…") }
                    val outcome = executeAction(svc, plan, targetNode)
                    stepHistory += "步骤$step: ${plan.action}(${plan.nodeId}, ${plan.text.take(20)}) -> $outcome"
                    PhoneAgentBus.appendMessage("step", "⚡ $outcome")
                    if (step == MAX_STEPS) {
                        PhoneAgentBus.appendMessage("agent", "已达到单次最大步数（$MAX_STEPS 步），如需继续请再告诉我。")
                    } else {
                        delay(if (plan.action == "wait") 1200L else 950L)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PhoneAgentBus.appendMessage("error", "执行出错：${e.message ?: "请检查网络或模型配置"}")
            } finally {
                PhoneAgentBus.update { it.copy(running = false, statusText = "就绪", pendingConfirm = null) }
            }
        }
    }

    private suspend fun executeAction(
        svc: PaAccessibilityService,
        plan: PhoneAgentActionPlan,
        targetNode: CapturedUiNode?,
    ): String {
        return when (plan.action) {
            "back" -> {
                val ok = withContext(Dispatchers.Main) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
                if (ok) "已执行系统返回" else "返回失败"
            }
            "home" -> {
                val ok = withContext(Dispatchers.Main) { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
                if (ok) "已返回桌面" else "返回桌面失败"
            }
            "wait" -> "等待页面加载"
            "open_app" -> launchAppByName(svc, plan.text)
            "scroll_down" -> {
                val ok = svc.performScreenSwipe(down = true)
                if (ok) "已向下滚动页面" else "向下滚动失败"
            }
            "scroll_up" -> {
                val ok = svc.performScreenSwipe(down = false)
                if (ok) "已向上滚动页面" else "向上滚动失败"
            }
            "click" -> {
                if (targetNode == null) return "未找到编号 [${plan.nodeId}] 的控件"
                val ok = svc.performNodeClickOrTap(targetNode)
                val label = targetNode.displayLabel().ifBlank { "#${targetNode.id}" }.take(24)
                if (ok) "已点击「$label」" else "点击「$label」失败"
            }
            "input" -> {
                val ok = svc.performNodeInput(targetNode, plan.text)
                if (ok) "已输入「${plan.text.take(24)}」" else "未能向目标输入框写入文本"
            }
            else -> "跳过未知操作：${plan.action}"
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
            label.contains(normalized) || normalized.contains(label) && label.length >= 2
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
 * Native Android System Overlay floating window for the Phone Agent (DSH-style):
 * - Collapsed: draggable sleek orb (FLAG_NOT_FOCUSABLE, zero interference with underlying apps).
 * - Expanded: interactive mini-console with live agent replies, step trace, risk confirmation & EditText keyboard input.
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
    private var statusBadge: TextView? = null
    private var messagesContainer: LinearLayout? = null
    private var messagesScroll: ScrollView? = null
    private var confirmBar: LinearLayout? = null
    private var confirmText: TextView? = null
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
        val root = FrameLayout(service)
        val orb = buildOrbView()
        val panel = buildPanelView()
        panel.visibility = View.GONE
        root.addView(orb)
        root.addView(panel)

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
                        // Keep panel expanded if user had it open
                        panelView?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun startStateCollection() {
        collectorJob?.cancel()
        collectorJob = uiScope.launch {
            PhoneAgentBus.state.collect { st ->
                renderState(st)
            }
        }
    }

    private fun renderState(st: PhoneAgentUiState) {
        statusBadge?.text = st.statusText
        val orb = orbView
        if (orb != null) {
            orb.text = if (st.running) "⚡" else "AI"
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (st.running) Color.parseColor("#2E8B63") else Color.parseColor("#1F6FEB"))
                setStroke(dp(2), Color.WHITE)
            }
            orb.background = bg
        }
        stopOrClearBtn?.text = if (st.running) "停止" else "清空"
        sendBtn?.alpha = if (st.running) 0.55f else 1f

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

        val container = messagesContainer ?: return
        container.removeAllViews()
        if (st.messages.isEmpty()) {
            val emptyTv = TextView(service).apply {
                text = "已就绪。输入想让助理在手机上执行的操作（如「打开微信」「总结当前页面」「向下翻页并点进第一条」）。"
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
                val lp = layoutParams ?: return@setOnTouchListener false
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

        // Messages ScrollView
        val scroll = ScrollView(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(190),
            ).apply { setMargins(0, dp(8), 0, dp(6)) }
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

        // Quick action chips
        val quickRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, dp(6)) }
        }
        quickRow.addView(makeMiniButton("读当前屏", "#1F6FEB", "#EAF2FE") {
            PhoneAgentEngine.runUserPrompt(service, "请读取并简洁总结当前屏幕显示的核心内容，不需要点击任何按钮。")
        })
        quickRow.addView(makeMiniButton("返回", "#344054", "#F2F4F7") {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            PhoneAgentBus.appendMessage("step", "⚡ 已执行返回")
        })
        quickRow.addView(makeMiniButton("桌面", "#344054", "#F2F4F7") {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            PhoneAgentBus.appendMessage("step", "⚡ 已返回桌面")
        })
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
            hint = "发指令给助理（如：打开微信 / 帮我点…）"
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
        val text = inputField?.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        inputField?.setText("")
        hideKeyboard()
        PhoneAgentEngine.runUserPrompt(service, text)
    }

    private fun makeMiniButton(label: String, textColorHex: String, bgHex: String, onClick: () -> Unit): TextView =
        TextView(service).apply {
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
            ).apply { setMargins(dp(5), 0, 0, 0) }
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

internal suspend fun PaAccessibilityService.dispatchSwipeGesture(down: Boolean): Boolean =
    suspendCancellableCoroutine { cont ->
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val startY = if (down) dm.heightPixels * 0.72f else dm.heightPixels * 0.30f
        val endY = if (down) dm.heightPixels * 0.28f else dm.heightPixels * 0.74f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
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

internal fun openOverlayPermissionSettings(context: Context): Boolean = runCatching {
    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
}.getOrDefault(false)
