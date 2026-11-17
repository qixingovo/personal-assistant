package ai.pa.android.local

import android.app.Application
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.platform.ComposeView
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class PageHeaderNavigationTest : InstrumentationTestCase() {
    fun testLibraryMenuAndDiaryUsePageOwnedHeaders() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "header-ui-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val runtime = LocalRuntime(context, store, ModelSettings(context))
        lateinit var model: LocalViewModel
        instrumentation.runOnMainSync { model = LocalViewModel(real.applicationContext as Application, runtime); model.tab = 3 }
        val activity = instrumentation.startActivitySync(android.content.Intent(real, ai.pa.android.MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply { setContent { LocalApp(model) } }) }
            val automation = instrumentation.uiAutomation
            var tree: AccessibilityNodeInfo? = null
            repeat(60) { if(tree == null) { Thread.sleep(100); tree = automation.rootInActiveWindow } }
            instrumentation.waitForIdleSync(); Thread.sleep(400)
            assertTrue(has("资料操作菜单"))
            assertFalse(has("个人助理"))
            assertFalse(has("记忆在手机 · 电脑可选"))
            capture("header-0514-library.png")
            click("资料操作菜单")
            assertTrue(has("新建文档")); assertTrue(has("搜索资料")); assertTrue(has("导出备份"))
            assertTrue(has("和助理聊聊")); assertTrue(has("连接应用 · 尚未接入"))
            capture("header-0514-menu.png")
            click("连接应用 · 尚未接入")
            assertTrue(has("当前资料保存在手机"))
            click("知道了")
            click("资料操作菜单"); click("和助理聊聊")
            assertEquals(0, model.tab)
            assertTrue(has("个人助理"))
            // Navigate via actual bottom bar: diary content owns its only heading.
            click("日记")
            assertEquals(4, model.tab)
            repeat(40) { if(!has("写日记")) { instrumentation.waitForIdleSync(); Thread.sleep(100) } }
            capture("header-0514-diary.png")
            assertTrue("diary own action remains visible", has("写日记"))
            assertFalse(has("个人助理")); assertFalse(has("记忆在手机 · 电脑可选"))
            assertTrue(has("所有日记"))
            capture("header-0514-diary.png")
            click("资料")
            assertEquals(3, model.tab)
            repeat(40) { if(!has("资料操作菜单")) { instrumentation.waitForIdleSync(); Thread.sleep(100) } }
            assertTrue(has("资料操作菜单"))
            click("资料操作菜单"); click("搜索资料")
            assertTrue("search page remains reachable", has("搜索"))
            assertEquals("no navigation writes tasks", 0, store.snapshot().rows("tasks").size)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            runtime.close()
            real.deleteSharedPreferences("${root.name}-local_model")
            check(root.parentFile == real.cacheDir && root.name.startsWith("header-ui-"))
            root.deleteRecursively()
        }
    }
    private fun node(root: AccessibilityNodeInfo?, value: String): AccessibilityNodeInfo? {
        if(root == null) return null
        if(root.text?.contains(value) == true || root.contentDescription?.contains(value) == true) return root
        return (0 until root.childCount).firstNotNullOfOrNull { node(root.getChild(it), value) }
    }
    private fun has(value: String): Boolean {
        repeat(25) {
            if(node(instrumentation.uiAutomation.rootInActiveWindow, value) != null) return true
            instrumentation.waitForIdleSync(); Thread.sleep(80)
        }
        return false
    }
    private fun click(value: String) {
        var target = node(instrumentation.uiAutomation.rootInActiveWindow, value)
        while(target != null && !target.isClickable) target = target.parent
        assertNotNull("click target $value", target)
        assertTrue(target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync(); Thread.sleep(300)
    }
    private fun capture(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("screenshot missing")
        File(instrumentation.targetContext.filesDir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
