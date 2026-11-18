package ai.pa.android.local

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.UUID

/** Renders actual LocalApp screens in an isolated temp directory and captures UI screenshots. */
@Suppress("DEPRECATION")
class UiVisualCaptureTest : InstrumentationTestCase() {
    fun testCaptureBeautifiedScreensAndAdaptiveLayouts() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "ui-visual-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("${root.name}-$name", mode)
        }
        val store = LocalStore(context)
        val settings = ModelSettings(context)
        val runtime = LocalRuntime(context, store, settings)

        val longTitle = "零基础学习 Python 的四周学习计划与每日练习、周末小项目和阶段自查清单"
        val richMarkdown = buildString {
            append("# 四周 Python 学习计划\n\n")
            append("> 每天学习一小时，重在运行可验证的小脚本。\n\n")
            append("## 第 1 周：基础语法与运行环境\n\n")
            append("### 学习目标\n")
            append("- 使用 `print()` 与变量完成命令行输入输出。\n")
            append("- 掌握列表、字典和函数拆分，写出 **可独立运行** 的小工具。\n\n")
            append("```python\ndef greet(name: str) -> str:\n    return f\"Hello, {name}!\"\n\nprint(greet(\"Python\"))\n```\n\n")
            for (sec in 2..14) {
                append("## 第 $sec 节：循序练习\n\n")
                append("- 阅读示例并手动输入运行。\n")
                append("- 记录一条常见报错与修正方法。\n\n")
            }
            append("## 阶段自查清单\n\n")
            append("- 能不看参考写出基础循环与函数。\n\n")
            append("UI_FINAL_SENTINEL 完整结果已保留至末尾。")
        }

        val completedTask = store.createTask(longTitle, "请制定零基础四周学习计划，含每天练习、每周项目和自查清单。", "general", "learning", "draft", "test")
        store.updateTask(completedTask, "completed", result = richMarkdown)
        store.appendTaskEvent(completedTask, "state", "来自本条用户消息：请制定零基础四周学习计划")
        store.appendTaskEvent(completedTask, "tool_start", "开始独立云端文本任务（general / learning）。")
        store.appendTaskEvent(completedTask, "tool_end", richMarkdown)

        val failedTask = store.createTask("抓取公开 API 接口结构并生成示例脚本", "请求公开接口并输出 Python 示例", "general", "projects", "draft", "test")
        store.updateTask(failedTask, "failed", error = "云端模型响应在 8192 tokens 上限处截断；未保存半截内容，请缩小范围或分步后重试。")
        store.appendTaskEvent(failedTask, "error", "finish_reason=length，未保存半截结果")

        val runningTask = store.createTask("整理本周学习笔记摘要", "汇总本周阅读记录", "research", "learning", "running", "test")
        val codingTask = store.createTask("检查本地项目单元测试输出", "运行本地项目单元测试并总结失败用例", "coding", "projects", "waiting_computer", "test")

        store.appendChat("user", "帮我制定零基础学习 Python 的四周计划，并记住我每天晚上学习一小时。")
        store.appendChat("state", "本地执行回执：\n记忆已追加到 profile.md。")
        store.appendChat("reply", "已为你整理好 **四周 Python 学习计划**，每天建议 `1小时` 练习。\n\n- 完整大纲已放入独立任务\n- 每日练习含自查清单")
        store.appendChat("state", "任务「$longTitle」已完成：\n${richMarkdown.take(300)}\n完整结果可在工作页继续查看。")

        val todoId = store.addTodo("明天 9:00 Python 第一周练习", "明天 09:00", reminderStatus = "pending_time")
        val doneTodoId = store.addTodo("整理学习环境清单", "今天 20:00")
        store.setTodoDone(doneTodoId, true)

        val profileRev = runCatching { store.readFile("profile.md").str("revision") }.getOrNull()
        store.applyExplicitMemory("profile.md", "- 每天晚上学习 Python 1 小时。", profileRev, "对话记录", "ui-mem-applied")
        store.addProposal("learning/python-plan.md", "- 每周末完成一个可独立运行的小脚本并记录自查。", null, "助手整理建议", "ui-mem-proposal")

        store.saveFile("learning/python.md", "# Python 学习记录\n\n- 每天固定晚间练习 1 小时。\n- 从基础语法与命令行脚本开始。", null)
        store.saveFile("life/diary/2026-11-18/evening.md", "# 夜晚的学习节奏\n\n今天重新梳理了前端阅读版式，留白和层级舒服了很多。", null)
        store.saveFile("life/diary/2026-11-17/notes.md", "# 开始整理资料库\n\n把平时零散的想法归类到了生活和学习目录。", null)

        val app = real.applicationContext as Application
        lateinit var model: LocalViewModel
        instrumentation.runOnMainSync {
            model = LocalViewModel(app, runtime)
            model.refresh()
        }
        repeat(80) {
            if (model.data.rows("tasks").size < 4 || model.libraryDocuments.isEmpty()) {
                instrumentation.waitForIdleSync()
                Thread.sleep(30)
            }
        }

        var fontScale by mutableFloatStateOf(1.0f)
        var narrowWidth by mutableStateOf(false)

        val activity = instrumentation.startActivitySync(
            android.content.Intent(real, ai.pa.android.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            instrumentation.runOnMainSync {
                activity.setContentView(ComposeView(activity).apply {
                    setContent {
                        val baseDensity = LocalDensity.current
                        CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
                            if (narrowWidth) {
                                Box(Modifier.fillMaxSize().background(Color(0xFF1F2D3D))) {
                                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                                        LocalApp(model)
                                    }
                                }
                            } else {
                                LocalApp(model)
                            }
                        }
                    }
                })
            }
            val automation = instrumentation.uiAutomation
            repeat(60) {
                if (automation.rootInActiveWindow == null) Thread.sleep(100)
            }
            waitForText("查看完整结果")
            Thread.sleep(400)
            capture("ui-0521-chat.png")

            // Keyboard / input focused state on Chat
            val inputNode = node(automation.rootInActiveWindow, "消息输入")
            assertNotNull("Input node missing", inputNode)
            val inputRect = Rect()
            inputNode!!.getBoundsInScreen(inputRect)
            val downTime = SystemClock.uptimeMillis()
            fun injectTouch(action: Int, at: Long) {
                val ev = MotionEvent.obtain(downTime, at, action, inputRect.centerX().toFloat(), inputRect.centerY().toFloat(), 0)
                ev.source = InputDevice.SOURCE_TOUCHSCREEN
                automation.injectInputEvent(ev, true)
                ev.recycle()
            }
            injectTouch(MotionEvent.ACTION_DOWN, downTime)
            injectTouch(MotionEvent.ACTION_UP, downTime + 40)
            instrumentation.runOnMainSync {
                model.input = "明天提醒我复习变量和函数"
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(activity.window.decorView.findFocus() ?: activity.window.decorView, InputMethodManager.SHOW_IMPLICIT)
            }
            instrumentation.waitForIdleSync()
            Thread.sleep(700)
            capture("ui-0521-chat-keyboard.png")
            instrumentation.runOnMainSync {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
                model.input = ""
            }
            instrumentation.waitForIdleSync()
            Thread.sleep(300)

            // Error + retry banner state on Chat
            store.setChatStatus("failed", "请求超时（12.4 秒）。未收到服务商确认前不自动重试。")
            repeat(40) {
                if (model.data.str("chatStatus") != "failed") {
                    instrumentation.runOnMainSync { model.refresh() }
                    instrumentation.waitForIdleSync()
                    Thread.sleep(150)
                }
            }
            waitForText("确认重试上条消息")
            Thread.sleep(300)
            capture("ui-0521-chat-retry.png")
            store.setChatStatus("idle", "")
            repeat(20) {
                if (model.data.str("chatStatus") != "idle") {
                    instrumentation.runOnMainSync { model.refresh() }
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                }
            }

            // Work list
            instrumentation.runOnMainSync { model.tab = 2; model.selectedTask = null; model.refresh() }
            waitForText("等待电脑执行端")
            Thread.sleep(350)
            capture("ui-0521-work-list.png")

            // Work detail completed at 1.3x font scale
            fontScale = 1.3f
            instrumentation.runOnMainSync { model.selectedTask = completedTask }
            waitForText("完整结果")
            Thread.sleep(400)
            capture("ui-0521-task-top.png")

            var endVisible = findText(automation.rootInActiveWindow, "— 结果结束 —")
            repeat(120) {
                if (!endVisible) {
                    scrollForward(automation.rootInActiveWindow)
                    instrumentation.waitForIdleSync()
                    Thread.sleep(200)
                    endVisible = findText(automation.rootInActiveWindow, "— 结果结束 —")
                }
            }
            assertTrue("1.3x font task result must scroll to end marker", endVisible)
            capture("ui-0521-task-end.png")

            click("补充要求")
            waitForText("补充任务要求")
            Thread.sleep(300)
            capture("ui-0521-task-follow.png")
            click("继续阅读")

            // Narrow 320dp screen + 1.3x font + long title check
            narrowWidth = true
            instrumentation.waitForIdleSync()
            Thread.sleep(350)
            capture("ui-0521-task-small.png")
            narrowWidth = false

            // Failed task detail
            fontScale = 1.0f
            instrumentation.runOnMainSync { model.selectedTask = failedTask }
            waitForText("补充 / 重试")
            Thread.sleep(350)
            capture("ui-0521-task-failed.png")

            // Today page
            instrumentation.runOnMainSync { model.selectedTask = null; model.tab = 1 }
            waitForText("今日待办")
            Thread.sleep(350)
            capture("ui-0521-today.png")

            // Library page + document detail
            instrumentation.runOnMainSync { model.tab = 3; model.closeFile() }
            waitForText("个人资料")
            Thread.sleep(350)
            capture("ui-0521-library.png")

            instrumentation.runOnMainSync { model.openFile("learning/python.md") }
            waitForText("Python 学习记录")
            Thread.sleep(350)
            capture("ui-0521-library-doc.png")
            instrumentation.runOnMainSync { model.closeFile() }

            // Diary page
            instrumentation.runOnMainSync { model.tab = 4 }
            waitForText("所有日记 · 2 篇")
            Thread.sleep(350)
            capture("ui-0521-diary.png")

            // Search dialog
            instrumentation.runOnMainSync { model.tab = 0 }
            click("搜索")
            waitForText("输入关键词搜索…")
            Thread.sleep(300)
            val edit = findEditable(automation.rootInActiveWindow)
            if (edit != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Python")
                }
                edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                instrumentation.waitForIdleSync()
                Thread.sleep(350)
            }
            capture("ui-0521-search.png")
            click("关闭")

            // Settings page
            click("设置")
            waitForText("模型服务")
            Thread.sleep(350)
            capture("ui-0521-settings.png")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            runtime.close()
            real.deleteSharedPreferences("${root.name}-local_model")
            check(root.parentFile == real.cacheDir && root.name.startsWith("ui-visual-"))
            root.deleteRecursively()
        }
    }

    private fun capture(name: String) {
        val output = File(instrumentation.targetContext.filesDir, name)
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        } ?: error("takeScreenshot returned null for $name")
    }

    private fun node(root: AccessibilityNodeInfo?, value: String): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.text?.contains(value) == true || root.contentDescription?.contains(value) == true) return root
        return (0 until root.childCount).firstNotNullOfOrNull { node(root.getChild(it), value) }
    }

    private fun findText(root: AccessibilityNodeInfo?, value: String): Boolean = node(root, value) != null

    private fun waitForText(value: String) {
        repeat(60) {
            if (findText(instrumentation.uiAutomation.rootInActiveWindow, value)) return
            instrumentation.waitForIdleSync()
            Thread.sleep(100)
        }
        fail("Expected UI text not found: $value | tree=${dumpTree(instrumentation.uiAutomation.rootInActiveWindow)}")
    }

    private fun dumpTree(node: AccessibilityNodeInfo?): String = buildString {
        fun visit(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (n.text != null || n.contentDescription != null) {
                append("[${n.text}|${n.contentDescription}] ")
            }
            for (i in 0 until n.childCount) visit(n.getChild(i))
        }
        visit(node)
    }.take(1200)

    private fun click(value: String) {
        var target = node(instrumentation.uiAutomation.rootInActiveWindow, value)
        var retries = 0
        while (target == null && retries < 30) {
            instrumentation.waitForIdleSync()
            Thread.sleep(100)
            target = node(instrumentation.uiAutomation.rootInActiveWindow, value)
            retries++
        }
        while (target != null && !target.isClickable) target = target.parent
        assertNotNull("Click target not found: $value", target)
        assertTrue("Failed click on $value", target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        return (0 until node.childCount).firstNotNullOfOrNull { findEditable(node.getChild(it)) }
    }

    private fun scrollForward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isScrollable && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
        return (0 until node.childCount).any { scrollForward(node.getChild(it)) }
    }
}
