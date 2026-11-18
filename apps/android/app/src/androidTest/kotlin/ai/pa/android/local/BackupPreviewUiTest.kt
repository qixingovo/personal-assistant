package ai.pa.android.local

import android.app.Application
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class BackupPreviewUiTest : InstrumentationTestCase() {
    fun testSettingsReadOnlyPreviewAndDismiss() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "backup-ui-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val runtime = LocalRuntime(context, store, ModelSettings(context))
        val before = store.exportFiles().associate { it.first to it.second.toList() }
        lateinit var model: LocalViewModel
        instrumentation.runOnMainSync { model = LocalViewModel(real.applicationContext as Application, runtime) }
        val activity = instrumentation.startActivitySync(android.content.Intent(real, ai.pa.android.MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        var opened = 0
        try {
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply { setContent {
                MaterialTheme(typography = readingTypography) {
                    var show by remember { mutableStateOf(false) }
                    SettingsHome(model, {}, {}, {}, { opened++; show = true })
                    if(show) BackupPreviewDialog(BackupPreview("2026-11-17T14:00:00Z", "test-0.5.17", 8, 2, 8192, 3, 2, 1,
                        comparisons = listOf(BackupComparison("personal/life/conflict.md", BackupDifference.CONFLICT), BackupComparison("personal/life/local-only.md", BackupDifference.LOCAL_ONLY)),
                        planInspection = BackupPlanInspection(1, 2, listOf(BackupPlanIssue("fixture-op", true, listOf("原用户消息引用缺失")))))) { show = false }
                }
            } }) }
            waitFor("数据与隐私")
            repeat(12) {
                if(node(instrumentation.uiAutomation.rootInActiveWindow, "校验并预览备份") == null) {
                    val rootNode = instrumentation.uiAutomation.rootInActiveWindow
                    val bounds = android.graphics.Rect(); rootNode?.getBoundsInScreen(bounds)
                    val x = bounds.centerX().toFloat(); val y = bounds.height() * 0.65f
                    val start = android.os.SystemClock.uptimeMillis()
                    fun inject(action: Int, at: Long, pos: Float) {
                        val event = android.view.MotionEvent.obtain(start, at, action, x, pos, 0)
                        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                        instrumentation.uiAutomation.injectInputEvent(event, true); event.recycle()
                    }
                    inject(android.view.MotionEvent.ACTION_DOWN, start, y)
                    for(step in 1..10) inject(android.view.MotionEvent.ACTION_MOVE, start + step*30L, y-step*18)
                    inject(android.view.MotionEvent.ACTION_UP, start+330, y-180)
                    instrumentation.waitForIdleSync(); Thread.sleep(500)
                }
            }
            capture("backup-0515-settings-diagnostic.png")
            File(real.filesDir, "backup-0515-tree.txt").writeText(dump(instrumentation.uiAutomation.rootInActiveWindow))
            waitFor("校验并预览备份")
            click("校验并预览备份")
            waitFor("备份校验预览")
            assertEquals(1, opened)
            waitFor("计划重试预检")
            click("查看计划预检问题")
            waitFor("fixture-op"); waitFor("原用户消息引用缺失")
            capture("backup-0517-plan-issues.png")
            click("返回摘要")
            waitFor("与手机当前快照比较")
            click("查看逐项差异")
            waitFor("personal/life/conflict.md"); waitFor("personal/life/local-only.md")
            capture("backup-0516-differences.png")
            click("返回摘要")
            waitFor("SHA-256")
            assertNull(node(instrumentation.uiAutomation.rootInActiveWindow, "确认恢复"))
            capture("backup-0515-preview.png")
            click("关闭预览")
            waitFor("校验并预览备份")
            assertEquals(before, store.exportFiles().associate { it.first to it.second.toList() })
        } finally {
            instrumentation.runOnMainSync { activity.finish() }; runtime.close()
            real.deleteSharedPreferences("${root.name}-local_model")
            check(root.parentFile == real.cacheDir && root.name.startsWith("backup-ui-")); root.deleteRecursively()
        }
    }
    private fun dump(root: AccessibilityNodeInfo?): String = if(root == null) "null" else "${root.text} / ${root.contentDescription} scroll=${root.isScrollable}\n" + (0 until root.childCount).joinToString("") { dump(root.getChild(it)) }
    private fun node(root: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if(root == null) return null
        if(root.text?.contains(text) == true || root.contentDescription?.contains(text) == true) return root
        return (0 until root.childCount).firstNotNullOfOrNull { node(root.getChild(it), text) }
    }
    private fun scrollable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if(root == null) return null
        if(root.isScrollable) return root
        return (0 until root.childCount).firstNotNullOfOrNull { scrollable(root.getChild(it)) }
    }
    private fun waitFor(text: String) {
        repeat(50) { if(node(instrumentation.uiAutomation.rootInActiveWindow, text) != null) return; Thread.sleep(100) }
        fail("UI node missing: $text")
    }
    private fun click(text: String) {
        var target = node(instrumentation.uiAutomation.rootInActiveWindow, text)
        while(target != null && !target.isClickable) target = target.parent
        assertNotNull(target); assertTrue(target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }
    private fun capture(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("no screenshot")
        File(instrumentation.targetContext.filesDir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
