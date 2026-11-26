package ai.pa.android.local

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #14 Opt-in Experimental Android Accessibility Screen Perception & Confirmed Action Agent.
 *
 * Strict privacy & safety guarantees:
 * - OFF by default; requires BOTH user toggle in-app AND explicit Android System Accessibility permission.
 * - Automatically skips password fields (isPassword == true) and own-app sensitive settings.
 * - Keeps at most 5 recent screen text snapshots purely in RAM (never persisted to disk); turning OFF wipes RAM immediately.
 * - Never executes unattended clicks; actions only run via explicit user button confirmation.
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
        if (!enabled) ScreenPerceptionBridge.clear()
    }

    companion object {
        private const val PREFS_NAME = "accessibility_agent_v1"
        private const val KEY_ENABLED = "enabled"
    }
}

internal object ScreenPerceptionBridge {
    private val buffer = CopyOnWriteArrayList<ScreenSnapshot>()
    @Volatile
    private var serviceRef: WeakReference<PaAccessibilityService>? = null

    fun attach(service: PaAccessibilityService) {
        serviceRef = WeakReference(service)
    }

    fun detach(service: PaAccessibilityService) {
        if (serviceRef?.get() === service) serviceRef = null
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

    /** Confirmed single-step accessibility action (only invoked by explicit user trigger). */
    fun executeConfirmedAction(action: String, targetText: String = ""): String {
        val svc = serviceRef?.get() ?: return "无障碍服务尚未连接，请在系统无障碍设置中开启。"
        return when (action) {
            "back" -> if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) "已执行返回操作" else "返回操作失败"
            "home" -> if (svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) "已返回桌面" else "返回桌面失败"
            "click" -> {
                val root = svc.rootInActiveWindow ?: return "当前无法读取活动窗口节点"
                val matches = root.findAccessibilityNodeInfosByText(targetText)
                val clickable = matches?.firstOrNull { it.isClickable } ?: matches?.firstOrNull()?.parent?.takeIf { it.isClickable }
                if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    "已点击「$targetText」"
                } else {
                    "未找到可点击的「$targetText」节点"
                }
            }
            else -> "不支持的操作类型"
        }
    }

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
    override fun onServiceConnected() {
        super.onServiceConnected()
        ScreenPerceptionBridge.attach(this)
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
        if (node.isPassword) return // Strict security: never read password fields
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
    var sysEnabled by remember { mutableStateOf(ScreenPerceptionBridge.isSystemServiceEnabled(context)) }
    var snapshots by remember { mutableStateOf(ScreenPerceptionBridge.recentSnapshots()) }

    BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("无障碍屏幕感知", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = {
                sysEnabled = ScreenPerceptionBridge.isSystemServiceEnabled(context)
                snapshots = ScreenPerceptionBridge.recentSnapshots()
            }) { Text("刷新") }
        }

        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("启用屏幕感知（实验功能）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                        Text("仅在内存保留最近 5 屏非密码文本，关闭立即清空，绝不自动点击。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { next ->
                            enabled = next
                            prefs.setEnabled(next)
                            snapshots = ScreenPerceptionBridge.recentSnapshots()
                        },
                    )
                }
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        if (sysEnabled) "系统无障碍服务：已开启" else "系统无障碍服务：未开启",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (sysEnabled) TodayPalette.Success.text else TodayPalette.Warning.text,
                    )
                    TextButton(onClick = { ScreenPerceptionBridge.openAccessibilitySettings(context) }) { Text("去系统设置 ›") }
                }
            }
        }

        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("最近感知屏幕（${snapshots.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    if (snapshots.isNotEmpty()) {
                        TextButton(onClick = { ScreenPerceptionBridge.clear(); snapshots = emptyList() }) { Text("清空内存", style = MaterialTheme.typography.labelSmall) }
                    }
                }
                if (snapshots.isEmpty()) {
                    Text("开启开关与系统无障碍权限后，切换到其他 App 再切回即可查看或让助理分析屏幕内容。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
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
