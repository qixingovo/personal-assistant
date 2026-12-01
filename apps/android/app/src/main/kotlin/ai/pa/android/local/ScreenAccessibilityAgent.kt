package ai.pa.android.local

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.BackHandler
import androidx.core.content.ContextCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * #14 Opt-in Experimental Android Accessibility Screen Perception & Floating Phone Agent.
 *
 * Strict privacy & safety guarantees:
 * - OFF by default; requires explicit in-app toggle + Android System Accessibility permission (+ Overlay for floating console).
 * - Automatically skips password fields (isPassword == true).
 * - Keeps at most 5 recent screen text snapshots purely in RAM; turning OFF wipes RAM & closes overlay immediately.
 * - Screenshots for vision fallback (Android 11+) stay strictly in RAM (never written to disk) and hide the overlay first.
 * - High-risk actions (payment / transfer / order / send / delete / uninstall) always pause for explicit confirmation.
 */
internal data class ScreenSnapshot(
    val packageName: String,
    val appName: String,
    val excerpt: String,
    val capturedAtMillis: Long,
)

private val SEMANTIC_VIEW_ID_WORD_RE = Regex(
    "btn|send|back|close|search|input|edit|chat|msg|emoji|more|share|forward|add|confirm|cancel|submit|tab|home|menu|clear|delete",
    RegexOption.IGNORE_CASE,
)
private val VALID_VIEW_ID_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]{3,47}$")

internal fun isSemanticViewId(viewId: String): Boolean {
    if (viewId.length < 4 || !VALID_VIEW_ID_RE.matches(viewId)) return false
    return viewId.contains('_') || viewId.any { it.isUpperCase() } || SEMANTIC_VIEW_ID_WORD_RE.containsMatchIn(viewId)
}

internal class AccessibilityAgentPrefs(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            setOverlayEnabled(false)
            PhoneAgentEngine.stop()
            PhoneAgentBus.clearMessages()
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
        val presetStore = PhoneAgentPresetStore(service.applicationContext)
        PhoneAgentBus.syncMode(presetStore.getMode())
        PhoneAgentBus.update {
            it.copy(
                quizContinuous = presetStore.isQuizContinuous(),
                quizKbScope = presetStore.getQuizKbScope(),
            )
        }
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
    private var touchHighlight: PhoneTouchHighlightOverlay? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private val volumeStopDetector = VolumeDoublePressDetector()
    @Volatile
    private var emergencyKeyFilterActive = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay = PhoneAgentOverlayWindow(this)
        touchHighlight = PhoneTouchHighlightOverlay(this)
        ScreenPerceptionBridge.attach(this)
        registerUnlockPromptReceiver()
    }

    internal fun setEmergencyKeyFilterActive(active: Boolean) {
        emergencyKeyFilterActive = active
        volumeStopDetector.reset()
        runCatching {
            val info = serviceInfo ?: return
            val nextFlags = if (active) {
                info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            } else {
                info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
            }
            if (info.flags != nextFlags) {
                info.flags = nextFlags
                serviceInfo = info
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (!emergencyKeyFilterActive || event == null) return false
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0
        ) {
            val st = PhoneAgentBus.state.value
            if (st.running || st.pendingCountdown != null || st.pendingTakeover != null || st.pendingAppFence != null) {
                if (volumeStopDetector.onVolumeDownPressed(System.currentTimeMillis())) {
                    triggerEmergencyVibration()
                    PhoneAgentEngine.stop()
                    PhoneAgentBus.appendMessage("error", "🛑 已通过双击音量减键触发物理急停")
                    return true
                }
            }
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun triggerEmergencyVibration() {
        runCatching {
            val effect = VibrationEffect.createWaveform(longArrayOf(0L, 120L, 80L, 160L), -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(effect)
            } else {
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(effect)
            }
        }
    }

    private fun registerUnlockPromptReceiver() {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                val svc = this@PaAccessibilityService
                val pending = PhoneAutomationScheduler.peekFreshPendingUnlock(svc) ?: return
                if (!AccessibilityAgentPrefs(svc).isEnabled() || !Settings.canDrawOverlays(svc)) return
                showAgentOverlay(startExpanded = true)
                PhoneAgentBus.update { it.copy(pendingUnlockPrompt = pending, statusText = "有待执行定时脚本") }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_EXPORTED,
            )
            unlockReceiver = receiver
        }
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

    private fun findTargetAppRoots(): Pair<String, List<AccessibilityNodeInfo>> {
        // Collect all windows of the active non-self app (sorted active + top layer first),
        // so transparent/sub windows in apps like Douyin never hide the main chat window.
        val winList = runCatching { windows }.getOrNull().orEmpty()
        val appWindows = winList.mapNotNull { w ->
            val r = w.root ?: return@mapNotNull null
            val p = r.packageName?.toString().orEmpty()
            if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                p.isNotBlank() && p != packageName && p != "com.android.systemui"
            ) {
                Triple(w, r, p)
            } else null
        }.sortedWith(
            compareByDescending<Triple<android.view.accessibility.AccessibilityWindowInfo, AccessibilityNodeInfo, String>> { it.first.isActive }
                .thenByDescending { it.first.layer },
        )

        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val activePkg = activeRoot?.packageName?.toString().orEmpty()
        val validActiveRoot = if (activeRoot != null && activePkg.isNotBlank() && activePkg != packageName && activePkg != "com.android.systemui") {
            activeRoot
        } else null

        val topPkg = appWindows.firstOrNull()?.third ?: activePkg
        val roots = mutableListOf<AccessibilityNodeInfo>()
        appWindows.filter { it.third == topPkg }.forEach { (_, r, _) ->
            if (roots.none { it == r }) roots += r
        }
        if (validActiveRoot != null && (topPkg.isBlank() || activePkg == topPkg) && roots.none { it == validActiveRoot }) {
            roots += validActiveRoot
        }
        return topPkg to roots
    }

    private fun findTargetAppRoot(): Pair<String, AccessibilityNodeInfo?> {
        val (pkg, roots) = findTargetAppRoots()
        return pkg to roots.firstOrNull()
    }

    internal fun captureStructuredScreen(): StructuredScreenDump {
        val (pkg, roots) = findTargetAppRoots()
        if (roots.isEmpty()) return StructuredScreenDump(pkg, pkg.ifBlank { "未知界面" }, emptyList())
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1)
        val sh = dm.heightPixels.coerceAtLeast(1)
        val out = mutableListOf<CapturedUiNode>()
        val visited = IntArray(1)
        for (root in roots) {
            collectStructuredNodes(root, out, depth = 0, screenWidth = sw, screenHeight = sh, requireVisible = true, visited = visited)
        }
        if (out.size < 5) {
            // ByteDance/Douyin & custom ViewGroups often mark containers isVisibleToUser=false while overlay is showing.
            // Re-collect relying on on-screen bounds without pruning children by isVisibleToUser.
            out.clear()
            visited[0] = 0
            for (root in roots) {
                collectStructuredNodes(root, out, depth = 0, screenWidth = sw, screenHeight = sh, requireVisible = false, visited = visited)
            }
        }
        val appName = if (pkg.isNotBlank()) AppUsageConnector.resolveAppLabel(packageManager, pkg) else "当前页面"
        return StructuredScreenDump(packageName = pkg, appName = appName, nodes = out)
    }

    internal suspend fun captureStructuredScreenReliably(): StructuredScreenDump {
        val first = withContext(Dispatchers.Main) { captureStructuredScreen() }
        val w = overlay
        if (first.nodes.size >= 3 || w == null || !w.isShowing()) return first
        val retried = w.withTemporarilyHidden {
            withContext(Dispatchers.Main) { captureStructuredScreen() }
        }
        return if (retried.nodes.size > first.nodes.size) retried else first
    }

    private fun collectStructuredNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<CapturedUiNode>,
        depth: Int,
        screenWidth: Int,
        screenHeight: Int,
        requireVisible: Boolean,
        visited: IntArray,
    ) {
        if (node == null || depth > 36 || out.size >= 110 || visited[0] >= 1500) return
        if (node.isPassword) return
        visited[0]++

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty().take(48)
        val editable = node.isEditable
        val clickable = node.isClickable
        val checked = node.isChecked
        val selected = node.isSelected
        val scrollable = node.isScrollable
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val onScreen = rect.width() > 4 && rect.height() > 4 &&
            rect.right > 0 && rect.bottom > 0 && rect.left < screenWidth && rect.top < screenHeight
        val visibleOk = !requireVisible || node.isVisibleToUser

        if (onScreen && visibleOk && (text.isNotBlank() || desc.isNotBlank() || editable || (clickable && isSemanticViewId(viewId)))) {
            val cls = node.className?.toString().orEmpty().substringAfterLast('.')
            val role = when {
                editable -> "输入框"
                cls.contains("Button", ignoreCase = true) -> "按钮"
                cls.contains("Switch", ignoreCase = true) || cls.contains("CheckBox", ignoreCase = true) -> "开关"
                clickable -> "可点项"
                else -> "文本"
            }
            val dup = out.any { it.text == text && it.desc == desc && it.bounds == rect }
            if (!dup) {
                val nx = ((rect.centerX() * 1000f) / screenWidth).toInt().coerceIn(0, 1000)
                val ny = ((rect.centerY() * 1000f) / screenHeight).toInt().coerceIn(0, 1000)
                out += CapturedUiNode(
                    id = out.size + 1,
                    role = role,
                    text = sanitizeUtf16(text, 80),
                    desc = sanitizeUtf16(desc, 60),
                    clickable = clickable,
                    editable = editable,
                    bounds = rect,
                    viewId = viewId,
                    checked = checked,
                    selected = selected,
                    scrollable = scrollable,
                    normX = nx,
                    normY = ny,
                )
            }
        }
        // Always traverse children even when a container reports isVisibleToUser == false.
        for (i in 0 until node.childCount) {
            if (out.size >= 110 || visited[0] >= 1500) break
            collectStructuredNodes(node.getChild(i), out, depth + 1, screenWidth, screenHeight, requireVisible, visited)
        }
    }

    internal suspend fun performNodeClickOrTap(target: CapturedUiNode, visualLabel: String = ""): Boolean {
        val w = overlay
        val labelHint = visualLabel.ifBlank { target.displayLabel().take(12) }
        val cx = target.bounds.centerX().toFloat()
        val cy = target.bounds.centerY().toFloat()
        val runClick: suspend () -> Boolean = {
            if (cx > 0f && cy > 0f) {
                touchHighlight?.showTap(cx, cy, labelHint, isLongPress = false)
            }
            val clickedByNode = withContext(Dispatchers.Main) {
                val (_, roots) = findTargetAppRoots()
                val label = target.text.ifBlank { target.desc }
                var ok = false
                for (root in roots) {
                    val matched = if (label.isNotBlank()) {
                        root.findAccessibilityNodeInfosByText(label)?.firstOrNull { n ->
                            val r = Rect()
                            n.getBoundsInScreen(r)
                            abs(r.centerX() - target.bounds.centerX()) <= 45 && abs(r.centerY() - target.bounds.centerY()) <= 45
                        }
                    } else null
                    var cur = matched
                    var depth = 0
                    while (cur != null && depth < 6) {
                        if (cur.isClickable) {
                            ok = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            if (ok) break
                        }
                        cur = cur.parent
                        depth++
                    }
                    if (ok) break
                }
                ok
            }
            if (clickedByNode) true else {
                if (cx > 0f && cy > 0f) withContext(Dispatchers.Main) { dispatchTapGesture(cx, cy) } else false
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runClick) else runClick()
    }

    internal suspend fun performClickByText(query: String): Boolean {
        val clean = query.trim()
        if (clean.isBlank()) return false
        val dump = captureStructuredScreenReliably()
        val nonEditable = dump.nodes.filterNot { it.editable }
        val match = nonEditable.firstOrNull { it.clickable && (it.text.equals(clean, ignoreCase = true) || it.desc.equals(clean, ignoreCase = true)) }
            ?: nonEditable.firstOrNull { it.clickable && (it.text.contains(clean, ignoreCase = true) || it.desc.contains(clean, ignoreCase = true)) }
            ?: nonEditable.firstOrNull { it.text.equals(clean, ignoreCase = true) || it.desc.equals(clean, ignoreCase = true) }
            ?: nonEditable.firstOrNull { it.text.contains(clean, ignoreCase = true) || it.desc.contains(clean, ignoreCase = true) }
            ?: dump.nodes.firstOrNull { it.text.equals(clean, ignoreCase = true) || it.desc.equals(clean, ignoreCase = true) }
            ?: dump.nodes.firstOrNull { it.text.contains(clean, ignoreCase = true) || it.desc.contains(clean, ignoreCase = true) }
            ?: return false
        return performNodeClickOrTap(match)
    }

    internal suspend fun performClickByViewId(viewIdQuery: String): Boolean {
        val clean = viewIdQuery.trim()
        if (clean.isBlank()) return false
        val dump = captureStructuredScreenReliably()
        val match = dump.nodes.firstOrNull { it.clickable && it.viewId.equals(clean, ignoreCase = true) }
            ?: dump.nodes.firstOrNull { it.viewId.equals(clean, ignoreCase = true) }
            ?: dump.nodes.firstOrNull { it.clickable && it.viewId.contains(clean, ignoreCase = true) }
            ?: dump.nodes.firstOrNull { it.viewId.contains(clean, ignoreCase = true) }
            ?: return false
        return performNodeClickOrTap(match)
    }

    internal suspend fun performNormalizedTap(normX: Int, normY: Int, visualLabel: String = ""): Boolean {
        if (normX !in 0..1000 || normY !in 0..1000) return false
        val w = overlay
        val runTap: suspend () -> Boolean = {
            withContext(Dispatchers.Main) {
                val dm = resources.displayMetrics
                val px = (dm.widthPixels * (normX / 1000f)).coerceIn(2f, (dm.widthPixels - 2).toFloat())
                val py = (dm.heightPixels * (normY / 1000f)).coerceIn(2f, (dm.heightPixels - 2).toFloat())
                touchHighlight?.showTap(px, py, visualLabel.ifBlank { "点击" }, isLongPress = false)
                dispatchTapGesture(px, py)
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runTap) else runTap()
    }

    internal suspend fun performLongPress(
        target: CapturedUiNode?,
        normX: Int,
        normY: Int,
        durationMs: Long = 650L,
        visualLabel: String = "",
    ): Boolean {
        val w = overlay
        val dur = durationMs.coerceIn(450L, 1500L)
        val runPress: suspend () -> Boolean = {
            withContext(Dispatchers.Main) {
                val dm = resources.displayMetrics
                val px = when {
                    target != null && target.bounds.centerX() > 0 -> target.bounds.centerX().toFloat()
                    normX in 0..1000 -> (dm.widthPixels * (normX / 1000f)).coerceIn(2f, (dm.widthPixels - 2).toFloat())
                    else -> -1f
                }
                val py = when {
                    target != null && target.bounds.centerY() > 0 -> target.bounds.centerY().toFloat()
                    normY in 0..1000 -> (dm.heightPixels * (normY / 1000f)).coerceIn(2f, (dm.heightPixels - 2).toFloat())
                    else -> -1f
                }
                if (px > 0f && py > 0f) {
                    touchHighlight?.showTap(
                        px,
                        py,
                        visualLabel.ifBlank { target?.displayLabel()?.take(10).orEmpty().ifBlank { "长按" } },
                        isLongPress = true,
                    )
                    dispatchLongPressGesture(px, py, dur)
                } else false
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runPress) else runPress()
    }

    internal suspend fun performNodeInput(target: CapturedUiNode?, text: String): Boolean =
        performNodeInputDetailed(target, text).first

    internal suspend fun performNodeInputDetailed(target: CapturedUiNode?, text: String): Pair<Boolean, String> {
        val w = overlay
        val trySetOrPaste: (AccessibilityNodeInfo) -> Pair<Boolean, String> = { node ->
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                true to "setText_ok"
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val prevClip = runCatching { cm?.primaryClip }.getOrNull()
                val copied = runCatching {
                    cm?.setPrimaryClip(ClipData.newPlainText("pa_input", text))
                    true
                }.getOrDefault(false)
                val pasted = copied && node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (prevClip != null) {
                    runCatching { cm?.setPrimaryClip(prevClip) }
                }
                if (pasted) (true to "paste_ok") else (false to if (!copied) "clipboard_failed" else "setText_and_paste_failed")
            }
        }
        val runInput: suspend () -> Pair<Boolean, String> = {
            var result: Pair<Boolean, String> = false to "no_editable_found"
            withContext(Dispatchers.Main) {
                val (_, roots) = findTargetAppRoots()
                for (root in roots) {
                    val editableNode = findFirstEditableNode(root, target)
                        ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && !it.isPassword }
                    if (editableNode != null) {
                        result = trySetOrPaste(editableNode)
                        if (result.first) break
                    }
                }
            }
            if (!result.first && target != null) {
                val cx = target.bounds.centerX().toFloat()
                val cy = target.bounds.centerY().toFloat()
                if (cx > 0f && cy > 0f) {
                    withContext(Dispatchers.Main) { dispatchTapGesture(cx, cy) }
                    delay(300L)
                    withContext(Dispatchers.Main) {
                        val (_, roots) = findTargetAppRoots()
                        for (root in roots) {
                            val editableNode = findFirstEditableNode(root, target)
                                ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && !it.isPassword }
                            if (editableNode != null) {
                                val r2 = trySetOrPaste(editableNode)
                                result = if (r2.first) (true to "tap_${r2.second}") else (false to "tap_${r2.second}")
                                if (result.first) break
                            }
                        }
                    }
                }
            }
            result
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runInput) else runInput()
    }

    internal suspend fun performImeSubmit(): Boolean {
        val w = overlay
        val runSubmit: suspend () -> Boolean = {
            val imeOk = withContext(Dispatchers.Main) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val (_, roots) = findTargetAppRoots()
                    var submitted = false
                    for (root in roots) {
                        val editable = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            ?: findFirstEditableNode(root, null)
                        if (editable?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true) {
                            submitted = true
                            break
                        }
                    }
                    submitted
                } else false
            }
            if (imeOk) true else {
                val dump = captureStructuredScreenReliably()
                val btnRe = Regex("^(搜索|搜一下|搜一搜|发送|前往|完成|确定|查询|Search|Send|Go)$", RegexOption.IGNORE_CASE)
                val btn = dump.nodes.firstOrNull { btnRe.matches(it.text.ifBlank { it.desc }.trim()) }
                if (btn != null) performNodeClickOrTap(btn) else false
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runSubmit) else runSubmit()
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo?, target: CapturedUiNode?): AccessibilityNodeInfo? {
        if (root == null || root.isPassword) return null
        if (root.isEditable) {
            val r = Rect()
            root.getBoundsInScreen(r)
            if (r.width() > 4 && r.height() > 4) {
                if (target == null) return root
                if (abs(r.centerX() - target.bounds.centerX()) <= 80 && abs(r.centerY() - target.bounds.centerY()) <= 80) {
                    return root
                }
            }
        }
        for (i in 0 until root.childCount) {
            val found = findFirstEditableNode(root.getChild(i), target)
            if (found != null) return found
        }
        return null
    }

    internal suspend fun performScreenSwipe(down: Boolean): Boolean =
        performDirectionalSwipe(if (down) "down" else "up")

    internal suspend fun performDirectionalSwipe(
        direction: String,
        startX: Int = -1,
        startY: Int = -1,
        endX: Int = -1,
        endY: Int = -1,
        durationMs: Long = 0L,
        visualLabel: String = "",
    ): Boolean {
        val w = overlay
        val runSwipe: suspend () -> Boolean = {
            withContext(Dispatchers.Main) {
                val dm = resources.displayMetrics
                val spec = computeSwipeGestureSpec(
                    widthPx = dm.widthPixels.toFloat(),
                    heightPx = dm.heightPixels.toFloat(),
                    direction = direction,
                    startNormX = startX,
                    startNormY = startY,
                    endNormX = endX,
                    endNormY = endY,
                    durationMs = durationMs,
                )
                val dirLabel = visualLabel.ifBlank {
                    when (direction) {
                        "up" -> "上滑"
                        "left" -> "左滑"
                        "right" -> "右滑"
                        else -> "下滑"
                    }
                }
                touchHighlight?.showSwipe(spec.sx, spec.sy, spec.ex, spec.ey, label = dirLabel)
                dispatchCustomSwipeGesture(direction, startX, startY, endX, endY, durationMs)
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(runSwipe) else runSwipe()
    }

    internal suspend fun waitForText(query: String, timeoutMs: Long = 5000L): Boolean {
        val clean = query.trim()
        if (clean.isBlank()) return false
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500L, 20_000L)
        while (System.currentTimeMillis() <= deadline) {
            val dump = withContext(Dispatchers.Main) { captureStructuredScreen() }
            if (dump.nodes.any { it.displayLabel().contains(clean, ignoreCase = true) }) {
                return true
            }
            delay(350L)
        }
        return false
    }

    internal fun openUriSafely(uri: String): Boolean {
        if (!PhoneAgentSafety.isAllowedUri(uri)) return false
        return runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    internal suspend fun captureScreenshotDataUrl(maxSide: Int = 768, jpegQuality: Int = 72): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val limit = maxSide.coerceIn(480, 2048)
        val quality = jpegQuality.coerceIn(50, 92)
        val w = overlay
        val captureBlock: suspend () -> String? = {
            withContext(Dispatchers.Main) { touchHighlight?.clearImmediate() }
            withTimeoutOrNull(3_500L) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            mainExecutor,
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    val encoded = runCatching {
                                        val hw = screenshot.hardwareBuffer
                                        try {
                                            val hwBmp = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                                                ?: return@runCatching null
                                            val soft = try {
                                                hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                            } finally {
                                                hwBmp.recycle()
                                            } ?: return@runCatching null
                                            val maxDim = maxOf(soft.width, soft.height)
                                            val scaled = if (maxDim > limit) {
                                                val ratio = limit.toFloat() / maxDim
                                                val outW = (soft.width * ratio).toInt().coerceAtLeast(1)
                                                val outH = (soft.height * ratio).toInt().coerceAtLeast(1)
                                                val bmp = Bitmap.createScaledBitmap(soft, outW, outH, true)
                                                if (bmp !== soft) soft.recycle()
                                                bmp
                                            } else soft
                                            try {
                                                val baos = ByteArrayOutputStream()
                                                scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                                                "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                            } finally {
                                                scaled.recycle()
                                            }
                                        } finally {
                                            hw.close()
                                        }
                                    }.getOrNull()
                                    if (cont.isActive) cont.resume(encoded)
                                }

                                override fun onFailure(errorCode: Int) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            },
                        )
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }
        return if (w != null && w.isShowing()) w.withTemporarilyHidden(captureBlock) else captureBlock()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (PhoneAutomationRecorder.state.value.recording) {
            PhoneAutomationRecorder.onAccessibilityEvent(this, event)
        }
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
        setEmergencyKeyFilterActive(false)
        touchHighlight?.clearImmediate()
        touchHighlight = null
        unlockReceiver?.let { r -> runCatching { unregisterReceiver(r) } }
        unlockReceiver = null
        PhoneAutomationRecorder.stop(this)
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
    val presetStore = remember(context) { PhoneAgentPresetStore(context) }
    val visionModel = remember(context) { runCatching { ModelSettings(context).view().visionModel }.getOrDefault("") }

    var enabled by remember { mutableStateOf(prefs.isEnabled()) }
    var overlayEnabled by remember { mutableStateOf(prefs.isOverlayEnabled()) }
    var sysEnabled by remember { mutableStateOf(ScreenPerceptionBridge.isSystemServiceEnabled(context)) }
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var snapshots by remember { mutableStateOf(ScreenPerceptionBridge.recentSnapshots()) }
    val agentState by PhoneAgentBus.state.collectAsState()
    var presets by remember(agentState.presetsVersion) { mutableStateOf(presetStore.listAll()) }
    var bannerMsg by remember { mutableStateOf<String?>(null) }

    // Preset Create / Edit / Schedule / Variable launch dialog state
    var showPresetEditor by remember { mutableStateOf(false) }
    var editingSourcePreset by remember { mutableStateOf<PhoneAgentPreset?>(null) }
    var editorCopyAsNew by remember { mutableStateOf(false) }
    var schedulingPreset by remember { mutableStateOf<PhoneAgentPreset?>(null) }
    var runningVarPreset by remember { mutableStateOf<PhoneAgentPreset?>(null) }
    var showAllLogs by remember { mutableStateOf(false) }
    var showDebugDetails by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        PhoneAgentBus.syncMode(presetStore.getMode())
        PhoneAutomationRecorder.consumeFinishedDraft()?.let { recordedDraft ->
            editingSourcePreset = recordedDraft
            editorCopyAsNew = false
            showPresetEditor = true
            bannerMsg = "已载入刚录制的 ${recordedDraft.steps.size} 步脚本，可直观调整步骤、设为变量或 AI 泛化优化后保存。"
        }
    }

    fun openEditor(source: PhoneAgentPreset?, copyAsNew: Boolean) {
        editingSourcePreset = source
        editorCopyAsNew = copyAsNew
        showPresetEditor = true
    }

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
                presets = presetStore.listAll()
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
                        Text("自动跳过密码框；支付、转账、外发消息、删除等高风险动作必先确认。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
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
                        Text("开启悬浮窗控制台", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Ink)
                        Text("悬浮在任意 App 顶部，支持切换执行模式、点击预设脚本或直接发指令。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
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

        // 2. Execution Mode & Vision Fallback Status Card
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("默认操控模式", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PhoneAgentMode.entries.forEach { mode ->
                        val selected = agentState.mode == mode
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.primary else TodayPalette.CardSoft,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else TodayPalette.BorderSoft),
                            modifier = Modifier.weight(1f).clickable {
                                PhoneAgentEngine.setMode(context, mode)
                                bannerMsg = "已切换为「${mode.label}」模式：${mode.desc}"
                            },
                        ) {
                            Column(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    mode.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else TodayPalette.Ink,
                                )
                            }
                        }
                    }
                }
                Text(agentState.mode.desc, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                HorizontalDivider(color = TodayPalette.BorderSoft)
                val visionStatus = when {
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> "视觉截图回退需 Android 11+（当前系统暂不支持，仅使用控件树）"
                    visionModel.isNotBlank() -> "视觉回退：已就绪（$visionModel）· 无控件页面或卡住时自动截屏坐标点击"
                    else -> "视觉回退：未配置视觉模型（在「模型服务」填写支持图片的模型后，WebView/无控件页面将自动启用截图坐标点击）"
                }
                Text(
                    visionStatus,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && visionModel.isNotBlank()) TodayPalette.Success.text else TodayPalette.Muted,
                )
            }
        }

        PhoneGuardrailsCard(onStatusBanner = { bannerMsg = it })

        // 3. Preset Script Library Card
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("预设脚本库（${presets.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text("支持悬浮交互录制、模板变量、定时自动执行与桌面快捷方式。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(
                            onClick = {
                                sysEnabled = ScreenPerceptionBridge.isSystemServiceEnabled(context)
                                canOverlay = Settings.canDrawOverlays(context)
                                val svc = ScreenPerceptionBridge.currentService()
                                if (!enabled || !sysEnabled || svc == null) {
                                    bannerMsg = "请先启用「屏幕感知与 Agent 控制」及系统无障碍服务，再开始录制。"
                                } else if (!canOverlay) {
                                    bannerMsg = "请先授予「悬浮窗」权限后再开始交互录制。"
                                    openOverlayPermissionSettings(context)
                                } else {
                                    overlayEnabled = true
                                    prefs.setOverlayEnabled(true)
                                    ScreenPerceptionBridge.showOverlay(startExpanded = false)
                                    PhoneAutomationRecorder.start(svc)
                                    (context as? Activity)?.moveTaskToBack(true)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) { Text("🔴 录制", color = TodayPalette.Danger.text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold) }
                        TextButton(onClick = { openEditor(null, copyAsNew = false) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text("＋ 新建", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                presets.forEach { preset ->
                    val userVars = remember(preset) { PhoneScriptTemplateEngine.extractUserVariables(preset) }
                    val activeSched = preset.schedule?.takeIf { it.enabled }
                    val lastRun = preset.lastRun
                    Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                                    Text(preset.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(8.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft)) {
                                        Text(
                                            if (preset.builtIn) "内置 · ${preset.mode.label}" else "自定义 · ${preset.mode.label}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TodayPalette.Muted,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Text(
                                    when {
                                        preset.steps.isNotEmpty() && preset.handoffToAi -> "${preset.steps.size} 步 + AI"
                                        preset.steps.isNotEmpty() -> "${preset.steps.size} 步"
                                        else -> "AI 规划"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.InkSecondary,
                                )
                            }
                            if (preset.description.isNotBlank()) {
                                Text(preset.description, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (userVars.isNotEmpty() || activeSched != null || !preset.allowAiSelfHeal) {
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (userVars.isNotEmpty()) {
                                        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft)) {
                                            Text("{{${userVars.size} 变量}}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary, modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
                                        }
                                    }
                                    if (activeSched != null) {
                                        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft)) {
                                            Text("⏰ ${activeSched.summaryLabel()}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Success.text, modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
                                        }
                                    }
                                    if (!preset.allowAiSelfHeal) {
                                        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, TodayPalette.BorderSoft)) {
                                            Text("纯确定 0 Token", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
                                        }
                                    }
                                }
                            }
                            if (lastRun != null) {
                                val runTime = SmsConnector.formatTime(lastRun.timestampMs)
                                val statusMark = if (lastRun.ok) "✓" else "✗"
                                Text(
                                    "最近：$statusMark $runTime · ${lastRun.triggerSource} · ${lastRun.summary}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (lastRun.ok) TodayPalette.Success.text else TodayPalette.Danger.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(
                                    onClick = { schedulingPreset = preset },
                                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) { Text(if (activeSched != null) "改定时" else "定时", style = MaterialTheme.typography.labelSmall) }
                                TextButton(
                                    onClick = {
                                        PhoneAutomationScheduler.requestPinPresetShortcut(context, preset)
                                            .onSuccess { added ->
                                                bannerMsg = if (added) "已向桌面发起固定快捷方式「${preset.name}」，如系统弹窗请确认添加。" else "已发起桌面快捷方式请求，请在系统提示中确认。"
                                            }
                                            .onFailure { e ->
                                                bannerMsg = e.message ?: "无法创建桌面快捷方式"
                                            }
                                    },
                                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) { Text("桌面图标", style = MaterialTheme.typography.labelSmall) }
                                if (!preset.builtIn) {
                                    TextButton(
                                        onClick = {
                                            presetStore.deleteCustomPreset(preset.id)
                                            PhoneAutomationScheduler.syncAll(context)
                                            presets = presetStore.listAll()
                                            bannerMsg = "已删除预设「${preset.name}」。"
                                        },
                                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                                        modifier = Modifier.height(28.dp),
                                    ) { Text("删除", color = TodayPalette.Danger.text, style = MaterialTheme.typography.labelSmall) }
                                }
                                TextButton(
                                    onClick = { openEditor(preset, copyAsNew = preset.builtIn) },
                                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) { Text(if (preset.builtIn) "复制编辑" else "编辑", style = MaterialTheme.typography.labelSmall) }
                                TextButton(
                                    onClick = {
                                        val svc = ScreenPerceptionBridge.currentService()
                                        if (!enabled || svc == null) {
                                            bannerMsg = "请先启用「屏幕感知与 Agent 控制」及系统无障碍服务，再运行预设。"
                                        } else if (userVars.isNotEmpty()) {
                                            runningVarPreset = preset
                                        } else {
                                            if (canOverlay) {
                                                overlayEnabled = true
                                                prefs.setOverlayEnabled(true)
                                                ScreenPerceptionBridge.showOverlay(startExpanded = true)
                                            }
                                            PhoneAgentEngine.runPreset(context, preset, promptVariablesIfNeeded = false)
                                            bannerMsg = "已启动预设「${preset.name}」。"
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) { Text("运行 ›", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
            }
        }

        // 4. Recent Agent Console Logs & Debug Exporter
        if (agentState.messages.isNotEmpty() || agentState.debugEvents.isNotEmpty()) {
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("悬浮窗 Agent 最近对话（${agentState.messages.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        TextButton(onClick = PhoneAgentBus::clearMessages, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("清空", style = MaterialTheme.typography.labelSmall) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val text = PhoneAgentBus.exportMessagesForClipboard(3600)
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("pa_agent_messages", text))
                                bannerMsg = if (text.isBlank()) "当前没有可复制的对话记录。" else "已复制近期对话（${text.length} 字，≤3600 字防微信闪退）。"
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(30.dp),
                        ) { Text("复制对话", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(
                            onClick = {
                                val report = PhoneAgentBus.exportCompactDebugForClipboard(context, 3600)
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("pa_agent_debug", report))
                                bannerMsg = "已复制精简诊断（${report.length} 字，防微信粘贴崩溃）；完整控件树与 JSON 请点「发 .txt 文件」。"
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(30.dp),
                        ) { Text("复制精简诊断", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(
                            onClick = {
                                PhoneAgentBus.shareDebugReportAsTxtFile(context)
                                    .onSuccess { f -> bannerMsg = "已生成完整诊断文件 ${f.name}，请在分享面板发送。" }
                                    .onFailure { e -> bannerMsg = "生成诊断文件失败：${e.message ?: "未知错误"}" }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(30.dp),
                        ) { Text("发 .txt 文件", style = MaterialTheme.typography.labelSmall) }
                    }
                    val visibleMsgs = if (showAllLogs) agentState.messages else agentState.messages.takeLast(10)
                    visibleMsgs.forEach { msg ->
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        if (agentState.messages.size > 10) {
                            TextButton(
                                onClick = { showAllLogs = !showAllLogs },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp),
                            ) { Text(if (showAllLogs) "收起消息 ▲" else "展开全部 ${agentState.messages.size} 条 ▼", style = MaterialTheme.typography.labelSmall) }
                        } else {
                            Spacer(Modifier.width(1.dp))
                        }
                        if (agentState.debugEvents.isNotEmpty()) {
                            TextButton(
                                onClick = { showDebugDetails = !showDebugDetails },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp),
                            ) { Text(if (showDebugDetails) "隐藏底层调试 ▲" else "查看底层调试（${agentState.debugEvents.size}）▼", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                    if (showDebugDetails && agentState.debugEvents.isNotEmpty()) {
                        Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                agentState.debugEvents.takeLast(10).forEach { ev ->
                                    Text(
                                        "[${ev.time}][${ev.phase}] ${ev.summary}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                                        color = TodayPalette.InkSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. Recent RAM-only Screen Snapshots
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

    if (showPresetEditor) {
        PhoneAutomationEditorDialog(
            initialSource = editingSourcePreset,
            copyAsNew = editorCopyAsNew,
            onDismiss = { showPresetEditor = false },
            onSave = { draft ->
                val saved = presetStore.saveCustomPreset(draft)
                PhoneAutomationScheduler.syncAll(context)
                presets = presetStore.listAll()
                bannerMsg = "已保存预设「${saved.name}」（共 ${saved.steps.size} 步）。"
                showPresetEditor = false
            },
        )
    }

    schedulingPreset?.let { targetPreset ->
        PhonePresetScheduleDialog(
            preset = targetPreset,
            onDismiss = { schedulingPreset = null },
            onSave = { sched ->
                presetStore.updatePresetSchedule(targetPreset.id, sched)
                PhoneAutomationScheduler.syncAll(context)
                presets = presetStore.listAll()
                bannerMsg = when {
                    sched == null || !sched.enabled -> "已关闭「${targetPreset.name}」的定时执行。"
                    else -> "已设置「${targetPreset.name}」定时：${sched.summaryLabel()}。"
                }
                schedulingPreset = null
            },
        )
    }

    runningVarPreset?.let { targetPreset ->
        PhonePresetVariableLaunchDialog(
            preset = targetPreset,
            triggerSource = "手动",
            onDismiss = { runningVarPreset = null },
            onRun = { args ->
                runningVarPreset = null
                if (canOverlay) {
                    overlayEnabled = true
                    prefs.setOverlayEnabled(true)
                    ScreenPerceptionBridge.showOverlay(startExpanded = true)
                }
                PhoneAgentEngine.runPreset(
                    context = context,
                    preset = targetPreset,
                    providedArgs = args,
                    triggerSource = "手动",
                    promptVariablesIfNeeded = false,
                )
                bannerMsg = "已启动预设「${targetPreset.name}」。"
            },
        )
    }
}
