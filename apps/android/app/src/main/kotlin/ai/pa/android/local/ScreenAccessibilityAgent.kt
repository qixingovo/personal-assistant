package ai.pa.android.local

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * #14 Opt-in Experimental Android Accessibility Screen Perception & DSH-style Floating Phone Agent.
 *
 * Strict privacy & safety guarantees:
 * - OFF by default; requires explicit in-app toggle + Android System Accessibility permission (+ Overlay for floating console).
 * - Automatically skips password fields (isPassword == true).
 * - Keeps at most 5 recent screen text snapshots purely in RAM; turning OFF wipes RAM & closes overlay immediately.
 * - High-risk actions (payment / transfer / order / delete / uninstall) always pause for explicit confirmation in the overlay.
 */
internal data class ScreenSnapshot(
    val packageName: String,
    val appName: String,
    val excerpt: String,
    val capturedAtMillis: Long,
)

internal class AccessibilityAgentPrefs(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            setOverlayEnabled(false)
            PhoneAgentEngine.stop()
            ScreenPerceptionBridge.clear()
        }
    }

    fun isOverlayEnabled(): Boolean = prefs.getBoolean(KEY_OVERLAY, false)

    fun setOverlayEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OVERLAY, enabled).apply()
        if (!enabled) {
            ScreenPerceptionBridge.hideOverlay()
        } else {
            ScreenPerceptionBridge.showOverlay(startExpanded = false)
        }
    }

    companion object {
        private const val PREFS_NAME = "accessibility_agent_v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_OVERLAY = "overlay_enabled"
    }
}

internal object ScreenPerceptionBridge {
    private val buffer = CopyOnWriteArrayList<ScreenSnapshot>()
    @Volatile
    private var serviceRef: WeakReference<PaAccessibilityService>? = null

    fun attach(service: PaAccessibilityService) {
        serviceRef = WeakReference(service)
        val prefs = AccessibilityAgentPrefs(service.applicationContext)
        if (prefs.isEnabled() && prefs.isOverlayEnabled() && Settings.canDrawOverlays(service)) {
            service.showAgentOverlay(startExpanded = false)
        }
    }

    fun detach(service: PaAccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
        }
        PhoneAgentBus.update { it.copy(overlayVisible = false, expanded = false) }
    }

    fun currentService(): PaAccessibilityService? = serviceRef?.get()

    fun showOverlay(startExpanded: Boolean = false): Boolean =
        serviceRef?.get()?.showAgentOverlay(startExpanded) ?: false

    fun hideOverlay() {
        serviceRef?.get()?.hideAgentOverlay()
    }

    fun record(snap: ScreenSnapshot) {
        if (snap.excerpt.isBlank()) return
        val last = buffer.lastOrNull()
        if (last != null && last.packageName == snap.packageName && last.excerpt == snap.excerpt) return
        buffer.add(snap)
        while (buffer.size > 5) buffer.removeAt(0)
    }

    fun recentSnapshots(): List<ScreenSnapshot> = buffer.toList().asReversed()

    fun clear() {
        buffer.clear()
    }

    fun isSystemServiceEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val expected = ComponentName(context, PaAccessibilityService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.endsWith("/${PaAccessibilityService::class.java.name}", ignoreCase = true) }
    }

    fun openAccessibilitySettings(context: Context): Boolean = runCatching {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    fun chatContextIfEnabled(context: Context, query: String): String {
        if (!AccessibilityAgentPrefs(context).isEnabled()) return ""
        if (!Regex("屏幕|刚才看的|当前页面|界面|画面|帮我看.*屏|刚打开的").containsMatchIn(query)) return ""
        val snaps = recentSnapshots()
        if (snaps.isEmpty()) return ""
        val lines = snaps.take(2).joinToString("\n---\n") { s ->
            "[${SmsConnector.formatTime(s.capturedAtMillis)}] ${s.appName}：\n${s.excerpt.take(800)}"
        }
        return "【无障碍屏幕感知（仅内存最近记录，用户已显式开启）】\n$lines"
    }
}

class PaAccessibilityService : AccessibilityService() {
    private var overlay: PhoneAgentOverlayWindow? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = PhoneAgentOverlayWindow(this)
        ScreenPerceptionBridge.attach(this)
    }

    internal fun showAgentOverlay(startExpanded: Boolean = false): Boolean {
        val w = overlay ?: PhoneAgentOverlayWindow(this).also { overlay = it }
        var ok = false
        w.runOnMain { ok = w.show(startExpanded) }
        return ok || w.isShowing()
    }

    internal fun hideAgentOverlay() {
        overlay?.let { w -> w.runOnMain { w.hide() } }
    }

    private fun findTargetAppRoot(): Pair<String, AccessibilityNodeInfo?> {
        // Prefer the active application window that is NOT our own overlay/app package.
        val winList = runCatching { windows }.getOrNull().orEmpty()
        val candidateWin = winList.firstOrNull { w ->
            val r = w.root
            val p = r?.packageName?.toString().orEmpty()
            w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                p.isNotBlank() && p != packageName && p != "com.android.systemui"
        } ?: winList.firstOrNull { w ->
            val r = w.root
            val p = r?.packageName?.toString().orEmpty()
            w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && p.isNotBlank()
        }
        val root = candidateWin?.root ?: rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        return pkg to root
    }

    internal fun captureStructuredScreen(): StructuredScreenDump {
        val (pkg, root) = findTargetAppRoot()
        if (root == null) return StructuredScreenDump(pkg, pkg.ifBlank { "未知界面" }, emptyList())
        val out = mutableListOf<CapturedUiNode>()
        collectStructuredNodes(root, out, depth = 0)
        val appName = if (pkg.isNotBlank()) AppUsageConnector.resolveAppLabel(packageManager, pkg) else "当前页面"
        return StructuredScreenDump(packageName = pkg, appName = appName, nodes = out)
    }

    private fun collectStructuredNodes(node: AccessibilityNodeInfo?, out: MutableList<CapturedUiNode>, depth: Int) {
        if (node == null || depth > 14 || out.size >= 55) return
        if (node.isPassword || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val editable = node.isEditable
        val clickable = node.isClickable
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val hasBounds = rect.width() > 4 && rect.height() > 4

        if (hasBounds && (text.isNotBlank() || desc.isNotBlank() || editable)) {
            val cls = node.className?.toString().orEmpty().substringAfterLast('.')
            val role = when {
                editable -> "输入框"
                cls.contains("Button", ignoreCase = true) -> "按钮"
                cls.contains("Switch", ignoreCase = true) || cls.contains("CheckBox", ignoreCase = true) -> "开关"
                clickable -> "可点项"
                else -> "文本"
            }
            val dup = out.lastOrNull()?.let { it.text == text && it.desc == desc && it.bounds == rect } == true
            if (!dup) {
                out += CapturedUiNode(
                    id = out.size + 1,
                    role = role,
                    text = text.take(80),
                    desc = desc.take(60),
                    clickable = clickable,
                    editable = editable,
                    bounds = rect,
                )
            }
        }
        for (i in 0 until node.childCount) {
            collectStructuredNodes(node.getChild(i), out, depth + 1)
        }
    }

    internal suspend fun performNodeClickOrTap(target: CapturedUiNode): Boolean {
        val w = overlay
        val runClick: suspend () -> Boolean = {
            val clickedByNode = withContext(Dispatchers.Main) {
                val (_, root) = findTargetAppRoot()
                val label = target.text.ifBlank { target.desc }
                val matched = if (root != null && label.isNotBlank()) {
                    root.findAccessibilityNodeInfosByText(label)?.firstOrNull { n ->
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        abs(r.centerX() - target.bounds.centerX()) <= 40 && abs(r.centerY() - target.bounds.centerY()) <= 40
                    }
                } else null
                var cur = matched
                var depth = 0
                var ok = false
                while (cur != null && depth < 5) {
                    if (cur.isClickable) {
                        ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        if (ok) break
                    }
                    cur = cur.parent
                    depth++
                }
                ok
            }
            if (clickedByNode) true else {
                val cx = target.bounds.centerX().toFloat()
                val cy = target.bounds.centerY().toFloat()
                if (cx > 0f && cy > 0f) withContext(Dispatchers.Main) { dispatchTapGesture(cx, cy) } else false
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runClick) else runClick()
    }

    internal suspend fun performNodeInput(target: CapturedUiNode?, text: String): Boolean {
        val w = overlay
        val runInput: suspend () -> Boolean = {
            if (target != null) {
                val cx = target.bounds.centerX().toFloat()
                val cy = target.bounds.centerY().toFloat()
                if (cx > 0f && cy > 0f) {
                    withContext(Dispatchers.Main) { dispatchTapGesture(cx, cy) }
                    delay(260L)
                }
            }
            withContext(Dispatchers.Main) {
                val (_, root) = findTargetAppRoot()
                if (root == null) return@withContext false
                val editableNode = findFirstEditableNode(root, target)
                    ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (editableNode != null) {
                    editableNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } else false
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runInput) else runInput()
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo?, target: CapturedUiNode?): AccessibilityNodeInfo? {
        if (root == null || root.isPassword) return null
        if (root.isEditable && root.isVisibleToUser) {
            if (target == null) return root
            val r = Rect()
            root.getBoundsInScreen(r)
            if (abs(r.centerX() - target.bounds.centerX()) <= 80 && abs(r.centerY() - target.bounds.centerY()) <= 80) {
                return root
            }
        }
        for (i in 0 until root.childCount) {
            val found = findFirstEditableNode(root.getChild(i), target)
            if (found != null) return found
        }
        return null
    }

    internal suspend fun performScreenSwipe(down: Boolean): Boolean {
        val w = overlay
        val runSwipe: suspend () -> Boolean = {
            withContext(Dispatchers.Main) { dispatchSwipeGesture(down) }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runSwipe) else runSwipe()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!AccessibilityAgentPrefs(applicationContext).isEnabled()) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == packageName || pkg == "com.android.systemui") return
        val root = rootInActiveWindow ?: return
        val parts = mutableListOf<String>()
        collectVisibleText(root, parts, depth = 0)
        val joined = parts.distinct().joinToString(" | ").take(1200)
        if (joined.length >= 6) {
            val appName = AppUsageConnector.resolveAppLabel(packageManager, pkg)
            ScreenPerceptionBridge.record(
                ScreenSnapshot(
                    packageName = pkg,
                    appName = appName,
                    excerpt = joined,
                    capturedAtMillis = System.currentTimeMillis(),
                ),
            )
        }
    }

    private fun collectVisibleText(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 12 || out.size >= 45) return
        if (node.isPassword) return
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotBlank() && text.length <= 120) out += text
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotBlank() && desc != text && desc.length <= 80) out += desc
        for (i in 0 until node.childCount) {
            collectVisibleText(node.getChild(i), out, depth + 1)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        PhoneAgentEngine.stop()
        hideAgentOverlay()
        ScreenPerceptionBridge.detach(this)
        super.onDestroy()
    }
}

@Composable
internal fun AccessibilityAgentScreen(
    onSendScreenToChat: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { AccessibilityAgentPrefs(context) }
    var enabled by remember { mutableStateOf(prefs.isEnabled()) }
    var overlayEnabled by remember { mutableStateOf(prefs.isOverlayEnabled()) }
    var sysEnabled by remember { mutableStateOf(ScreenPerceptionBridge.isSystemServiceEnabled(context)) }
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var snapshots by remember { mutableStateOf(ScreenPerceptionBridge.recentSnapshots()) }
    val agentState by PhoneAgentBus.state.collectAsState()
    var bannerMsg by remember { mutableStateOf<String?>(null) }

    BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("悬浮窗手机操控 Agent", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = {
                sysEnabled = ScreenPerceptionBridge.isSystemServiceEnabled(context)
                canOverlay = Settings.canDrawOverlays(context)
                snapshots = ScreenPerceptionBridge.recentSnapshots()
            }) { Text("刷新") }
        }

        bannerMsg?.let { msg ->
            Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                Text(msg, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary, modifier = Modifier.padding(12.dp))
            }
        }

        // 1. DSH-style Floating Overlay Phone Agent Card
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("启用屏幕感知与 Agent 控制", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text("自动跳过密码框；支付、转账、删除等高风险操作会先弹窗确认。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { next ->
                            enabled = next
                            prefs.setEnabled(next)
                            if (!next) overlayEnabled = false
                            snapshots = ScreenPerceptionBridge.recentSnapshots()
                        },
                    )
                }
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("开启悬浮窗控制台（类 DSH）", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Ink)
                        Text("在任意 App 顶部悬浮气泡，点开即可输入指令、查看助理回复与操作步骤。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(
                        checked = overlayEnabled,
                        enabled = enabled,
                        onCheckedChange = { next ->
                            sysEnabled = ScreenPerceptionBridge.isSystemServiceEnabled(context)
                            canOverlay = Settings.canDrawOverlays(context)
                            if (next && !canOverlay) {
                                bannerMsg = "请先授予「悬浮窗」权限后再开启悬浮窗控制台。"
                                openOverlayPermissionSettings(context)
                            } else if (next && !sysEnabled) {
                                bannerMsg = "请先在系统无障碍设置中开启「个人助理屏幕感知（实验）」。"
                                ScreenPerceptionBridge.openAccessibilitySettings(context)
                            } else {
                                overlayEnabled = next
                                prefs.setOverlayEnabled(next)
                                bannerMsg = if (next) "悬浮窗已开启，可点屏幕侧边蓝色「AI」圆球展开输入指令。" else "悬浮窗已关闭。"
                            }
                        },
                    )
                }
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        if (sysEnabled) "1. 系统无障碍服务：已开启" else "1. 系统无障碍服务：未开启",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (sysEnabled) TodayPalette.Success.text else TodayPalette.Warning.text,
                    )
                    TextButton(onClick = { ScreenPerceptionBridge.openAccessibilitySettings(context) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("去无障碍设置 ›") }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        if (canOverlay) "2. 系统悬浮窗权限：已开启" else "2. 系统悬浮窗权限：未开启",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (canOverlay) TodayPalette.Success.text else TodayPalette.Warning.text,
                    )
                    TextButton(onClick = { openOverlayPermissionSettings(context) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("去悬浮窗设置 ›") }
                }
                if (enabled && sysEnabled && canOverlay) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                overlayEnabled = true
                                prefs.setOverlayEnabled(true)
                                val ok = ScreenPerceptionBridge.showOverlay(startExpanded = true)
                                bannerMsg = if (ok) "已展开悬浮窗控制台。" else "无障碍服务正在重连，请稍候再点一次。"
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text(if (agentState.overlayVisible) "展开悬浮窗" else "立即弹出悬浮窗") }
                        if (agentState.overlayVisible) {
                            OutlinedButton(
                                onClick = {
                                    overlayEnabled = false
                                    prefs.setOverlayEnabled(false)
                                    bannerMsg = "悬浮窗已收起关闭。"
                                },
                                shape = RoundedCornerShape(12.dp),
                            ) { Text("关闭") }
                        }
                    }
                }
            }
        }

        // 2. Recent Agent Console Logs
        if (agentState.messages.isNotEmpty()) {
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("悬浮窗 Agent 最近对话（${agentState.messages.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        TextButton(onClick = PhoneAgentBus::clearMessages, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("清空", style = MaterialTheme.typography.labelSmall) }
                    }
                    agentState.messages.takeLast(8).forEach { msg ->
                        val prefix = when (msg.role) {
                            "user" -> "你："
                            "step" -> ""
                            "error" -> "提示："
                            else -> "助理："
                        }
                        Text(
                            "$prefix${msg.text}",
                            style = MaterialTheme.typography.labelSmall,
                            color = when (msg.role) {
                                "step" -> TodayPalette.Success.text
                                "error" -> TodayPalette.Danger.text
                                else -> TodayPalette.InkSecondary
                            },
                        )
                    }
                }
            }
        }

        // 3. Recent RAM-only Screen Snapshots
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("最近感知屏幕（${snapshots.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    if (snapshots.isNotEmpty()) {
                        TextButton(onClick = { ScreenPerceptionBridge.clear(); snapshots = emptyList() }) { Text("清空内存", style = MaterialTheme.typography.labelSmall) }
                    }
                }
                if (snapshots.isEmpty()) {
                    Text("开启开关与系统无障碍权限后，切换到其他 App 再切回即可查看，或直接点开悬浮窗输入指令操控手机。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                } else {
                    snapshots.forEach { s ->
                        Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("${s.appName} · ${SmsConnector.formatTime(s.capturedAtMillis)}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                    TextButton(
                                        onClick = { onSendScreenToChat("帮我分析刚才在「${s.appName}」看到的屏幕内容：\n${s.excerpt.take(1000)}") },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                        modifier = Modifier.height(26.dp),
                                    ) { Text("问助理 ›", style = MaterialTheme.typography.labelSmall) }
                                }
                                Text(s.excerpt, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
