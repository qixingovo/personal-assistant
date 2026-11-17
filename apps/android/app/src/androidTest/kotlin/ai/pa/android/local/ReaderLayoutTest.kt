package ai.pa.android.local

import android.app.Application
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.CompositionLocalProvider
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*

/** Uses actual Work composable in a transient activity; never touches production files/settings. */
@Suppress("DEPRECATION")
class ReaderLayoutTest : InstrumentationTestCase() {
    fun testLargeTypeReaderCanReachResultEndWithoutPersistentInput() {
        val root = File(instrumentation.targetContext.cacheDir, "reader-ui-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val runtime = LocalRuntime(context, store, ModelSettings(context))
        val task = store.createTask("零基础学习 Python 的四周计划", "固定布局样例", "general", "learning", "draft", "test")
        val answer = "# 四周 Python 学习计划\n\n> 每天学习一小时。\n\n" + (1..24).joinToString("\n\n") { "## 第 $it 节\n\n**学习目标**\n- 能运行 Python 程序。\n- 使用变量、列表和函数。\n\n练习：编写可运行的程序，并记录错误。" } + "\n\nREADER_FINAL_SENTINEL 最后一段完整保留。"
        store.updateTask(task, "completed", result = answer)
        val app = instrumentation.targetContext.applicationContext as Application
        lateinit var model: LocalViewModel
        instrumentation.runOnMainSync { model = LocalViewModel(app, runtime) }
        repeat(100) { if(model.data.rows("tasks").isEmpty()) { instrumentation.waitForIdleSync(); Thread.sleep(20) } }
        assertEquals(1, model.data.rows("tasks").size)
        // Render host and pixel evidence only; assertions below use UiAutomation node tree.
        val activity = instrumentation.startActivitySync(android.content.Intent(instrumentation.targetContext, ai.pa.android.MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            instrumentation.runOnMainSync {
                model.selectedTask = task
                activity.setContentView(ComposeView(activity).apply { setContent {
                    MaterialTheme(typography = readingTypography, colorScheme = lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF47748B))) {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                            Scaffold(topBar = { TaskReaderHeader {} }, bottomBar = { TodayDock(2, {}, "", {}, {}, false, false) }) { insets ->
                                Box(Modifier.fillMaxSize().padding(insets)) { Work(model, 0, {}) }
                            }
                        }
                    }
                } })
            }
            instrumentation.waitForIdleSync()
            assertEquals(answer, store.snapshot().rows("tasks").single().str("result"))
            val automation = instrumentation.uiAutomation
            instrumentation.runOnMainSync { activity.window.decorView.requestFocus() }
            var tree = automation.rootInActiveWindow
            repeat(50) { if(tree == null) { Thread.sleep(100); tree = automation.rootInActiveWindow } }
            assertNotNull("reader accessibility window", tree)
            assertTrue(findText(tree, "补充要求"))
            assertFalse(findEditable(tree))
            capture("reader-0513-top.png")
            var endVisible = findText(tree, "— 结果结束 —")
            repeat(140) {
                if(!endVisible) {
                    scroll(instrumentation.uiAutomation.rootInActiveWindow)
                    instrumentation.waitForIdleSync()
                    Thread.sleep(250)
                    endVisible = findText(instrumentation.uiAutomation.rootInActiveWindow, "— 结果结束 —")
                }
            }
            capture("reader-0513-end.png")
            assertTrue("large type result end is reachable", endVisible)
            val followNode = findNode(instrumentation.uiAutomation.rootInActiveWindow, "补充要求")
            assertNotNull(followNode)
            assertTrue(followNode!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            Thread.sleep(300)
            assertTrue("follow input appears only after click", findEditable(instrumentation.uiAutomation.rootInActiveWindow))
            capture("reader-0513-follow.png")
            val completion = "任务「零基础学习 Python 的四周计划」已完成：\n$answer"
            var opened = false
            instrumentation.runOnMainSync {
                activity.setContentView(ComposeView(activity).apply { setContent {
                    MaterialTheme(typography = readingTypography, colorScheme = lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF47748B))) {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                            Scaffold(topBar = { TodayHeader("就绪", {}, {}) }, bottomBar = { TodayDock(0, {}, "", {}, {}, false, true) }) { insets ->
                                Column(Modifier.fillMaxSize().padding(insets)) {
                                    TodayMessage("user", "帮我制定零基础学习 Python 的四周计划")
                                    TodayMessage("reply", "计划已整理好，可以进入任务页逐周阅读。")
                                    TodayMessage("state", completion, chatNotice(completion, store.snapshot().rows("tasks")), { id -> opened = id == task })
                                }
                            }
                        }
                    }
                } })
            }
            instrumentation.waitForIdleSync()
            Thread.sleep(300)
            val chatTree = automation.rootInActiveWindow
            assertTrue(findText(chatTree, "查看完整结果"))
            assertFalse("long task result is not duplicated in main chat", findText(chatTree, "READER_FINAL_SENTINEL"))
            capture("reader-0513-chat.png")
            assertTrue(findNode(chatTree, "查看完整结果")!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            assertTrue("completion card identifies its exact unambiguous task", opened)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            runtime.close()
            check(root.parentFile == instrumentation.targetContext.cacheDir && root.name.startsWith("reader-ui-"))
            root.deleteRecursively()
        }
    }
    private fun capture(name: String) {
        val output = File(instrumentation.targetContext.filesDir, name)
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
    }
    private fun findText(node: android.view.accessibility.AccessibilityNodeInfo?, value: String): Boolean {
        if(node == null) return false
        if(node.text?.contains(value) == true) return true
        return (0 until node.childCount).any { findText(node.getChild(it), value) }
    }
    private fun findNode(node: android.view.accessibility.AccessibilityNodeInfo?, value: String): android.view.accessibility.AccessibilityNodeInfo? {
        if(node == null) return null
        if(node.text?.contains(value) == true) {
            var current: android.view.accessibility.AccessibilityNodeInfo? = node
            while(current != null) { if(current.isClickable) return current; current = current.parent }
        }
        return (0 until node.childCount).firstNotNullOfOrNull { findNode(node.getChild(it), value) }
    }
    private fun findEditable(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean = node != null && (node.isEditable || (0 until node.childCount).any { findEditable(node.getChild(it)) })
    private fun scroll(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean {
        if(node == null) return false
        if(node.isScrollable && node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
        return (0 until node.childCount).any { scroll(node.getChild(it)) }
    }
}
