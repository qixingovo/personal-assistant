package ai.pa.android.local

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Verifies real viewport positioning across IME open/close/multiline growth, true 320 dp + 1.3x
 * font-scale layouts with long titles/status badges, and strict end-of-content visibility.
 */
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

        val longCodeLine = "val veryLongConfigurationLine = buildLearningPipeline(week = 1, topic = \"python_basics_variables_loops_functions\", mode = \"interactive_practice\", marker = \"LONG_CODE_TAIL_SENTINEL\")"
        val longTitle = "零基础学习 Python 的四周完整学习计划与每日编程练习、周末小项目和阶段自查清单（含环境搭建说明）"
        val interruptedLongTitle = "离线分析本地读书笔记并生成跨领域知识图谱索引与周复习清单（长标题与长状态标签适配校验）"
        val richMarkdown = buildString {
            append("# 四周 Python 学习计划\n\n")
            append("> 每天学习一小时，重在运行可验证的小脚本。\n\n")
            append("## 第 1 周：基础语法与运行环境\n\n")
            append("### 学习目标\n")
            append("- 使用 `print()` 与变量完成命令行输入输出。\n")
            append("- 掌握列表、字典和函数拆分，写出 **可独立运行** 的小工具。\n\n")
            append("```python\n$longCodeLine\ndef greet(name: str) -> str:\n    return f\"Hello, {name}!\"\n\nprint(greet(\"Python\"))\n```\n\n")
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

        val interruptedTask = store.createTask(interruptedLongTitle, "整理本周笔记生成知识图谱与复习清单，中断后等待用户确认重试。", "general", "projects", "draft", "test")
        store.updateTask(interruptedTask, "interrupted", error = "应用在后台被系统中断；已保留原需求，请确认后重试。")
        store.appendTaskEvent(interruptedTask, "state", "任务曾被中断")

        val failedTask = store.createTask("抓取公开 API 接口结构并生成示例脚本", "请求公开接口并输出 Python 示例", "general", "projects", "draft", "test")
        store.updateTask(failedTask, "failed", error = "云端模型响应在 8192 tokens 上限处截断；未保存半截内容，请缩小范围或分步后重试。")
        store.appendTaskEvent(failedTask, "error", "finish_reason=length，未保存半截结果")

        val codingTask = store.createTask("检查本地项目单元测试输出", "运行本地项目单元测试并总结失败用例", "coding", "projects", "waiting_computer", "test")

        val longChatReply = buildString {
            append("## 长回答示例与代码片段\n\n")
            append("```kotlin\n$longCodeLine\n```\n\n")
            for (i in 1..20) {
                append("- 第 $i 条补充建议：每天保持专注练习并记录关键问题。\n")
            }
            append("\nLONG_CHAT_TAIL_SENTINEL 长聊天气泡末尾已完整到达。")
        }

        store.appendChat("user", "CHAT_HISTORY_TOP_SENTINEL 我每天晚上习惯学习一小时，记住这个习惯，并提醒我明天9点做第一周练习。")
        store.appendChat("reply", "好的，已记住你的节奏并记下待办。")
        store.appendChat("state", "本地执行回执：\n记忆已保存：profile.md（今日可撤销，资料可编辑）。\n待办已保存：明天 9:00 Python 第一周练习，事项时间：明天 09:00（推算：2026-11-22 09:00）。\n你希望提前多久提醒？可在今日页填写。")
        store.appendChat("user", "帮我建一个定时任务，每天上午 9:00 整理 Python 复习要点。")
        store.appendChat("reply", "好的，我把这项每日复习要求保存成了定时任务草稿。")
        store.appendChat("state", "已在手机创建定时任务：「每日 Python 复习」\n周期：每天上午 9:00\n定时执行与系统通知尚未接通（R4 接入），当前已保存为本地计划草稿。")
        // Additional normal turns ensure tall screens (e.g. 1080x2400 / 914 dp) genuinely overflow
        // so history-reading tests actually scroll away from bottom before opening IME.
        for (turn in 1..6) {
            store.appendChat("user", "第 $turn 轮日常确认：今天学习状态不错，先按节奏推进基础语法练习。")
            store.appendChat("reply", "挺好的，保持每天固定时段练习最稳。完成当前小节后，随时告诉我卡住的地方，我们一步步拆解。")
        }
        store.appendChat("user", "帮我检查一下本地项目单元测试输出。")
        store.appendChat("reply", "好，我把本地项目单元测试排成了一个独立任务，需要连接电脑后再在电脑上运行。")
        store.appendChat("state", "已在手机创建 1 个独立任务，分别使用各自提示词与领域摘要。")
        store.appendChat("state", "任务「检查本地项目单元测试输出」等待电脑：尚未连接电脑，尚未在电脑执行。")
        store.appendChat("user", "帮我制定零基础学习 Python 的四周计划，含每周小项目和自查清单。")
        store.appendChat("reply", "好，我把这份零基础 Python 四周学习计划排成一个独立任务。它会作为云端文本工作生成，完成后在聊天里给你结果；不涉及联网检索，也不会在电脑上执行任何代码。")
        store.appendChat("state", "已在手机创建 1 个独立任务，分别使用各自提示词与领域摘要。")
        store.appendChat("state", "任务「$longTitle」已完成：\n${richMarkdown.take(300)}\n完整结果可在工作页继续查看。")

        store.createSchedule("每日 Python 复习", "每天上午 9:00", "整理昨天练习中的错题并生成今日 3 个小练习。", "learning", "test")
        store.addTodo("明天 9:00 Python 第一周练习", "明天 09:00", reminderStatus = "pending_time", dueAt = "2026-11-22 09:00")
        val doneTodoId = store.addTodo("整理学习环境清单", "今天 20:00", dueAt = "2026-11-21 20:00")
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
        var narrow320Mode by mutableStateOf(false)
        var measuredRootWidthPx by mutableIntStateOf(0)
        val densityValue = real.resources.displayMetrics.density

        val activity = instrumentation.startActivitySync(
            android.content.Intent(real, ai.pa.android.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            instrumentation.runOnMainSync {
                activity.setContentView(ComposeView(activity).apply {
                    setContent {
                        val baseConfig = LocalConfiguration.current
                        val baseDensity = LocalDensity.current
                        val targetWidthPx = (320f * baseDensity.density).roundToInt()
                        val effectiveConfig = remember(baseConfig, narrow320Mode) {
                            if (narrow320Mode) Configuration(baseConfig).apply { screenWidthDp = 320 }
                            else baseConfig
                        }
                        CompositionLocalProvider(
                            LocalConfiguration provides effectiveConfig,
                            LocalDensity provides Density(baseDensity.density, fontScale),
                        ) {
                            if (narrow320Mode) {
                                Box(Modifier.fillMaxSize().background(Color(0xFF1F2D3D))) {
                                    Layout(
                                        content = {
                                            Box(Modifier.onGloballyPositioned { measuredRootWidthPx = it.size.width }) {
                                                LocalApp(model)
                                            }
                                        },
                                    ) { measurables, constraints ->
                                        val fixed = constraints.copy(minWidth = targetWidthPx, maxWidth = targetWidthPx)
                                        val placeable = measurables.single().measure(fixed)
                                        layout(constraints.maxWidth, constraints.maxHeight) {
                                            placeable.placeRelative(0, 0)
                                        }
                                    }
                                }
                            } else {
                                Box(Modifier.fillMaxSize().onGloballyPositioned { measuredRootWidthPx = it.size.width }) {
                                    LocalApp(model)
                                }
                            }
                        }
                    }
                })
            }
            val automation = instrumentation.uiAutomation
            repeat(60) {
                if (automation.rootInActiveWindow == null) Thread.sleep(100)
            }

            fun chatHeaderBottom(): Int = boundsOf("设置").bottom
            fun chatDockTop(): Int = boundsOf("消息输入").top - (8f * densityValue).roundToInt()

            // Dialog Redesign (1): Collapsed state shows corner [▣] badge only; attached cards stay hidden.
            waitForText("展开任务记录")
            Thread.sleep(400)
            val dockTopBeforeIme = chatDockTop()
            assertVisibleInContentViewport("展开任务记录", chatHeaderBottom(), dockTopBeforeIme)
            assertFalse("Collapsed state must hide 任务已创建 card", isVisibleInViewport("任务已创建", chatHeaderBottom(), dockTopBeforeIme))
            assertFalse("Collapsed state must hide 查看完整结果 card", isVisibleInViewport("查看完整结果", chatHeaderBottom(), dockTopBeforeIme))
            capture("ui-0523-chat-collapsed.png")

            // Dialog Redesign (2): Expand bottom [▣] badge -> cards open cleanly below bubble with zero duplication.
            clickLast("展开任务记录")
            waitForText("查看完整结果")
            Thread.sleep(450)
            assertVisibleInContentViewport("收起任务记录", chatHeaderBottom(), dockTopBeforeIme)
            assertVisibleInContentViewport("任务已创建", chatHeaderBottom(), dockTopBeforeIme)
            assertVisibleInContentViewport("查看完整结果", chatHeaderBottom(), dockTopBeforeIme)
            assertEquals(
                "Task creation detail must not be duplicated when expanded",
                1,
                countMatches(automation.rootInActiveWindow, "已在手机创建 1 个独立任务"),
            )
            capture("ui-0523-chat-expanded.png")

            // P2-01 (2): Open soft keyboard while expanded and assert tail completion card stays visible above dock.
            openImeOn("消息输入", activity, automation)
            var dockTopWithIme = chatDockTop()
            repeat(40) {
                if (dockTopBeforeIme - dockTopWithIme < (120f * densityValue).roundToInt()) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                    dockTopWithIme = chatDockTop()
                }
            }
            assertTrue(
                "Soft keyboard must visibly shrink chat viewport (before=$dockTopBeforeIme, withIme=$dockTopWithIme)",
                dockTopBeforeIme - dockTopWithIme >= (120f * densityValue).roundToInt(),
            )
            Thread.sleep(450)
            assertVisibleInContentViewport("查看完整结果", chatHeaderBottom(), chatDockTop())
            capture("ui-0523-chat-keyboard.png")

            // P2-01 (3): Multiline composer growth (1 -> 4 lines) keeps tail visible.
            val dockTopSingleLine = chatDockTop()
            val multilineText = "第一行补充问题\n第二行测试多行输入框增高\n第三行核对最新任务完成卡依然贴底\n第四行确认底部不被遮挡"
            val editInput = node(automation.rootInActiveWindow, "消息输入")
            if (editInput != null) {
                val args = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, multilineText)
                }
                editInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            instrumentation.runOnMainSync { model.input = multilineText }
            var dockTopMultiline = chatDockTop()
            repeat(25) {
                if (dockTopSingleLine - dockTopMultiline < (30f * densityValue).roundToInt()) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                    dockTopMultiline = chatDockTop()
                }
            }
            Thread.sleep(400)
            val settledDockTopMultiline = chatDockTop()
            assertTrue(
                "Multiline input must grow dock upward (single=$dockTopSingleLine, multi=$settledDockTopMultiline)",
                dockTopSingleLine - settledDockTopMultiline >= (30f * densityValue).roundToInt(),
            )
            assertVisibleInContentViewport("查看完整结果", chatHeaderBottom(), settledDockTopMultiline)
            capture("ui-0523-chat-multiline.png")

            // P2-01 (4): Hide keyboard & clear input -> viewport restores and tail remains visible.
            hideIme(activity)
            Thread.sleep(250)
            val clearInput = node(automation.rootInActiveWindow, "消息输入")
            if (clearInput != null) {
                val clearArgs = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                clearInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            }
            instrumentation.runOnMainSync { model.input = "" }
            repeat(40) {
                if (dockTopBeforeIme - chatDockTop() > (20f * densityValue).roundToInt()) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                }
            }
            Thread.sleep(350)
            capture("ui-0523-chat-after-ime.png")
            assertVisibleInContentViewport("查看完整结果", chatHeaderBottom(), chatDockTop())

            // Dialog Redesign (3): True 320 dp + 1.3x font scale on Chat collapsed & expanded.
            fontScale = 1.3f
            narrow320Mode = true
            val expected320Px = (320f * densityValue).roundToInt()
            repeat(30) {
                if (measuredRootWidthPx != expected320Px) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(80)
                }
            }
            assertEquals("Root layout must strictly enforce 320 dp ($expected320Px px)", expected320Px, measuredRootWidthPx)
            Thread.sleep(350)
            assertVisibleInContentViewport("展开任务记录", chatHeaderBottom(), chatDockTop(), expected320Px)
            assertFalse("Default 320 dp state must hide 任务已创建 card", isVisibleInViewport("任务已创建", chatHeaderBottom(), chatDockTop(), expected320Px))
            capture("ui-0523-small-chat-collapsed.png")
            clickLast("展开任务记录")
            waitForText("查看完整结果")
            Thread.sleep(450)
            assertVisibleInContentViewport("收起任务记录", chatHeaderBottom(), chatDockTop(), expected320Px)
            assertVisibleInContentViewport("任务已创建", chatHeaderBottom(), chatDockTop(), expected320Px)
            assertVisibleInContentViewport("查看完整结果", chatHeaderBottom(), chatDockTop(), expected320Px)
            capture("ui-0523-small-chat-expanded.png")
            clickLast("收起任务记录")
            var reCollapsed = !isVisibleInViewport("任务已创建", chatHeaderBottom(), chatDockTop(), expected320Px)
            repeat(20) { attempt ->
                if (!reCollapsed) {
                    if (attempt == 5 && isVisibleInViewport("收起任务记录", chatHeaderBottom(), chatDockTop(), expected320Px)) {
                        clickLast("收起任务记录")
                    }
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                    reCollapsed = !isVisibleInViewport("任务已创建", chatHeaderBottom(), chatDockTop(), expected320Px)
                }
            }
            assertTrue(
                "Re-collapsed 320 dp state must hide 任务已创建 card (collapse=${countMatches(freshRoot(), "收起任务记录")}, expand=${countMatches(freshRoot(), "展开任务记录")}, created=${countMatches(freshRoot(), "任务已创建")})",
                reCollapsed,
            )

            // Restore standard viewport for multi-badge & history tests.
            narrow320Mode = false
            fontScale = 1.0f
            Thread.sleep(300)

            // Dialog Redesign (4) & P2-01 (5): Scroll up to Turn 1 (Memory + Todo badges) & Turn 2 (Schedule clock badge).
            var topVisible = isVisibleInViewport("CHAT_HISTORY_TOP_SENTINEL", chatHeaderBottom(), chatDockTop())
            assertFalse("History fixture must overflow viewport so reading history truly leaves bottom", topVisible)
            repeat(40) {
                if (!topVisible) {
                    scrollBackward(automation.rootInActiveWindow)
                    instrumentation.waitForIdleSync()
                    Thread.sleep(220)
                    topVisible = isVisibleInViewport("CHAT_HISTORY_TOP_SENTINEL", chatHeaderBottom(), chatDockTop())
                }
            }
            assertTrue("Must scroll up to top historical message", topVisible)
            assertVisibleInContentViewport("展开资料记录", chatHeaderBottom(), chatDockTop())
            assertVisibleInContentViewport("展开待办记录", chatHeaderBottom(), chatDockTop())
            assertFalse("Memory card must stay collapsed initially", isVisibleInViewport("处理记录 · 资料", chatHeaderBottom(), chatDockTop()))
            capture("ui-0524-chat-multi-collapsed.png")

            // Expand ONLY Memory badge -> Todo stays collapsed; also expand Schedule clock badge if visible.
            click("展开资料记录")
            waitForText("处理记录 · 资料")
            Thread.sleep(350)
            assertVisibleInContentViewport("处理记录 · 资料", chatHeaderBottom(), chatDockTop())
            assertFalse("Expanding Memory must NOT expand Todo", isVisibleInViewport("处理记录 · 待办", chatHeaderBottom(), chatDockTop()))
            if (isVisibleInViewport("展开定时任务记录", chatHeaderBottom(), chatDockTop())) {
                click("展开定时任务记录")
                waitForText("草稿 · 待接通")
                Thread.sleep(350)
                assertVisibleInContentViewport("草稿 · 待接通", chatHeaderBottom(), chatDockTop())
            }
            capture("ui-0524-chat-multi-expanded.png")

            // Open keyboard while reading history -> stays at top, does not jump to bottom.
            openImeOn("消息输入", activity, automation)
            Thread.sleep(500)
            assertVisibleInContentViewport("CHAT_HISTORY_TOP_SENTINEL", chatHeaderBottom(), chatDockTop())
            assertFalse(
                "Reading history must NOT jump back to bottom when IME opens",
                isVisibleInViewport("查看完整结果", chatHeaderBottom(), chatDockTop()),
            )
            capture("ui-0524-chat-history-ime.png")
            hideIme(activity)
            Thread.sleep(300)

            // Wait for hideIme animation to finish before measuring dockTop and scrolling.
            repeat(30) {
                if (dockTopBeforeIme - chatDockTop() > (20f * densityValue).roundToInt()) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                }
            }
            // P3-01: Ultra-long chat reply bubble (with >140-char code line) scrolls to tail cleanly.
            store.appendChat("reply", longChatReply)
            repeat(30) {
                if (!model.data.rows("events").any { it.str("content").contains("LONG_CHAT_TAIL_SENTINEL") }) {
                    instrumentation.runOnMainSync { model.refresh() }
                    instrumentation.waitForIdleSync()
                    Thread.sleep(100)
                }
            }
            var chatLongTailVisible = isVisibleInViewport("LONG_CHAT_TAIL_SENTINEL", chatHeaderBottom(), chatDockTop())
            var scrollTrueCount = 0
            repeat(40) {
                if (!chatLongTailVisible) {
                    if (scrollForward(freshRoot())) {
                        scrollTrueCount++
                    } else {
                        val cx = real.resources.displayMetrics.widthPixels / 2f
                        val startY = (chatDockTop() - (80f * densityValue)).coerceAtLeast(chatHeaderBottom() + 100f)
                        val endY = (chatHeaderBottom() + (80f * densityValue)).coerceAtMost(startY - 100f)
                        swipeVertical(automation, cx, startY, endY)
                    }
                    instrumentation.waitForIdleSync()
                    Thread.sleep(220)
                    chatLongTailVisible = isVisibleInViewport("LONG_CHAT_TAIL_SENTINEL", chatHeaderBottom(), chatDockTop())
                }
            }
            assertTrue(
                "Ultra-long chat bubble must scroll to LONG_CHAT_TAIL_SENTINEL above dock (scrolls=$scrollTrueCount, matches=${countMatches(freshRoot(), "LONG_CHAT_TAIL_SENTINEL")}, top=${chatHeaderBottom()}, dock=${chatDockTop()}, events=${model.data.rows("events").size})",
                chatLongTailVisible,
            )
            assertVisibleInContentViewport("LONG_CHAT_TAIL_SENTINEL", chatHeaderBottom(), chatDockTop())
            capture("ui-0524-chat-long-tail.png")

            // P2-02: True 320 dp viewport + 1.3x font scale verification on Work list & Work detail.
            fontScale = 1.3f
            narrow320Mode = true
            repeat(30) {
                if (measuredRootWidthPx != expected320Px) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(80)
                }
            }
            assertEquals("Root layout must strictly enforce 320 dp ($expected320Px px)", expected320Px, measuredRootWidthPx)

            instrumentation.runOnMainSync { model.tab = 2; model.selectedTask = null; model.refresh() }
            waitForText("已中断，等待确认重试")
            Thread.sleep(400)
            val taskListHeaderBottom = boundsOf("新建任务菜单").bottom
            val dockTopSmall = boundsOf("对话").top - (10f * densityValue).roundToInt()
            assertVisibleInContentViewport("已中断，等待确认重试", taskListHeaderBottom, dockTopSmall, expected320Px)
            assertVisibleInContentViewport("零基础学习 Python", taskListHeaderBottom, dockTopSmall, expected320Px)
            capture("ui-0523-small-work-list.png")

            // Open interrupted long-title task at 320 dp + 1.3x font scale.
            instrumentation.runOnMainSync { model.selectedTask = interruptedTask }
            waitForText("补充 / 重试")
            Thread.sleep(400)
            val readerHeaderBottom = boundsOf("任务结果").bottom
            val retryActionBarTop = boundsOf("补充 / 重试").top - (8f * densityValue).roundToInt()
            assertVisibleInContentViewport("已中断，等待确认重试", readerHeaderBottom, retryActionBarTop, expected320Px)
            assertVisibleInContentViewport("项目领域", readerHeaderBottom, retryActionBarTop, expected320Px)
            assertVisibleInContentViewport(interruptedLongTitle, readerHeaderBottom, retryActionBarTop, expected320Px)
            assertVisibleInContentViewport("补充 / 重试", readerHeaderBottom, dockTopSmall, expected320Px)
            capture("ui-0523-small-task-top.png")

            // Follow-up dialog + IME at 320 dp + 1.3x font scale.
            click("补充 / 重试")
            waitForText("补充任务要求")
            openImeOn("补充要求（可留空）", activity, automation)
            Thread.sleep(450)
            assertTrue("Dialog confirm button must be visible above IME", isVisibleInViewport("确认重试", 0, real.resources.displayMetrics.heightPixels))
            capture("ui-0523-small-task-keyboard.png")
            hideIme(activity)
            click("继续阅读")
            Thread.sleep(300)

            // Open completed long-title task at 320 dp + 1.3x font scale and scroll strictly to end sentinel.
            instrumentation.runOnMainSync { model.selectedTask = completedTask }
            waitForText("完整结果")
            Thread.sleep(350)
            val completeActionBarTop = boundsOf("补充要求").top - (8f * densityValue).roundToInt()
            assertVisibleInContentViewport(longTitle, readerHeaderBottom, completeActionBarTop, expected320Px)
            var endVisible = isVisibleInViewport("UI_FINAL_SENTINEL", readerHeaderBottom, completeActionBarTop, expected320Px) &&
                isVisibleInViewport("— 结果结束 —", readerHeaderBottom, completeActionBarTop, expected320Px)
            repeat(160) {
                if (!endVisible) {
                    scrollForward(automation.rootInActiveWindow)
                    instrumentation.waitForIdleSync()
                    Thread.sleep(180)
                    endVisible = isVisibleInViewport("UI_FINAL_SENTINEL", readerHeaderBottom, completeActionBarTop, expected320Px) &&
                        isVisibleInViewport("— 结果结束 —", readerHeaderBottom, completeActionBarTop, expected320Px)
                }
            }
            assertTrue("320 dp + 1.3x task result must scroll until UI_FINAL_SENTINEL & end marker are cleanly above bottom bar", endVisible)
            assertVisibleInContentViewport("UI_FINAL_SENTINEL", readerHeaderBottom, completeActionBarTop, expected320Px)
            assertVisibleInContentViewport("— 结果结束 —", readerHeaderBottom, completeActionBarTop, expected320Px)
            capture("ui-0523-small-task-end.png")

            // Restore standard viewport and capture Today / Library / Diary consistency checks.
            narrow320Mode = false
            fontScale = 1.0f
            instrumentation.runOnMainSync { model.selectedTask = null; model.tab = 1 }
            waitForText("今日待办")
            waitForText("早晚报 · 内容偏好")
            waitForText("展开 ⌄")
            assertNull("Briefing preference details must start collapsed", node(freshRoot(), "早间简报"))
            // 0.5.34: Completed todos remain visible at the bottom of 今日待办 so accidental taps can be undone.
            waitForText("明天 9:00 Python 第一周练习")
            waitForText("整理学习环境清单")
            waitForText("已完成 · 取消勾选可恢复")
            val pendingTop = boundsOf("明天 9:00 Python 第一周练习").top
            val doneTop = boundsOf("整理学习环境清单").top
            assertTrue(
                "Completed todo must be sorted below pending todo on Today (pendingTop=$pendingTop, doneTop=$doneTop)",
                doneTop > pendingTop,
            )
            // 0.5.34: Foreground reminder bubble appears above content when a reminder fires in-app.
            InAppReminderBus.emit(
                InAppReminderAlert(
                    id = "TODO:ui-test:1",
                    kind = ReminderKind.TODO,
                    itemId = doneTodoId,
                    title = "待办提醒 · 明天 9:00 Python 第一周练习",
                    body = "截止：2026-11-22 09:00",
                    navTarget = ReminderNavTarget(tab = 1),
                    notificationId = 50099,
                ),
            )
            waitForText("待办到期提醒")
            waitForText("待办提醒 · 明天 9:00 Python 第一周练习")
            Thread.sleep(250)
            capture("ui-0534-foreground-bubble.png")
            click("关闭")
            repeat(20) {
                if (node(freshRoot(), "待办到期提醒") != null) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(80)
                }
            }
            assertNull("Foreground reminder bubble must dismiss cleanly", node(freshRoot(), "待办到期提醒"))

            click("早晚报 · 内容偏好")
            waitForText("开启早晚报功能")
            waitForText("早间简报")
            waitForText("收起 ⌃")
            Thread.sleep(250)
            capture("ui-0529-today-briefing-expanded.png")
            click("早晚报 · 内容偏好")
            waitForText("展开 ⌄")
            Thread.sleep(250)
            capture("ui-0523-today.png")

            // Verify Work -> Schedules R4 live panel (2A: active toggle + opt-in auto-execute switch)
            instrumentation.runOnMainSync { model.tab = 2; model.selectedTask = null }
            waitForText("定时")
            click("定时")
            waitForText("本地定时提醒已接通")
            Thread.sleep(250)
            capture("ui-0529-work-schedules.png")

            instrumentation.runOnMainSync { model.tab = 3; model.closeFile() }
            waitForText("记忆管理")
            waitForText("个人资料")
            Thread.sleep(350)
            capture("ui-0525-library.png")

            click("待办")
            waitForText("待办目录与事项导航")
            click("待办目录与事项导航")
            waitForText("待办 Wiki 索引")
            waitForText("当前待办（")
            waitForText("添加日期")
            waitForText("截止日期")
            waitForText("完成日期")
            assertNull("Wiki source must be collapsed by default", node(freshRoot(), "Markdown 内容"))
            clickExactText("完成日期")
            waitForText("整理学习环境清单")
            Thread.sleep(250)
            capture("ui-061-todo-wiki.png")
            for (step in 0 until 30) {
                if(node(freshRoot(), "查看 Wiki Markdown 与手写区") != null) break
                scrollForward(freshRoot())
                instrumentation.waitForIdleSync()
                Thread.sleep(100)
            }
            click("查看 Wiki Markdown 与手写区")
            for (step in 0 until 20) {
                if(node(freshRoot(), "保存手写区") != null) break
                scrollForward(freshRoot())
                instrumentation.waitForIdleSync()
                Thread.sleep(100)
            }
            waitForText("保存手写区")
            capture("ui-061-todo-source.png")
            click("‹ 资料")
            waitForText("待办目录与事项导航")
            click("‹ 资料")
            waitForText("个人资料")

            // CR-017 (1A + Plan A): Open unified Memory Management hub from Library and verify 3-tab structure & boundary notice.
            click("记忆管理")
            waitForText("当前生效 (")
            waitForText("变更记录 (")
            waitForText("删除、纠正与召回边界说明")
            Thread.sleep(300)
            capture("ui-0527-memory-hub-active.png")
            click("变更记录 (")
            waitForText("仅每份文档的「最近一次改动」支持一键撤销")
            Thread.sleep(250)
            capture("ui-0527-memory-hub-logs.png")
            click("‹ 资料")
            waitForText("个人资料")
            Thread.sleep(250)

            instrumentation.runOnMainSync { model.tab = 4 }
            waitForText("所有日记 · 2 篇")
            Thread.sleep(350)
            capture("ui-0523-diary.png")
        } finally {
            hideIme(activity)
            instrumentation.runOnMainSync { activity.finish() }
            runtime.close()
            real.deleteSharedPreferences("${root.name}-local_model")
            check(root.parentFile == real.cacheDir && root.name.startsWith("ui-visual-"))
            root.deleteRecursively()
        }
    }

    private fun openImeOn(label: String, activity: android.app.Activity, automation: android.app.UiAutomation) {
        val target = node(automation.rootInActiveWindow, label)
        assertNotNull("Input node missing: $label", target)
        val rect = Rect()
        target!!.getBoundsInScreen(rect)
        val downTime = SystemClock.uptimeMillis()
        fun inject(action: Int, at: Long) {
            val ev = MotionEvent.obtain(downTime, at, action, rect.centerX().toFloat(), rect.centerY().toFloat(), 0)
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(ev, true)
            ev.recycle()
        }
        inject(MotionEvent.ACTION_DOWN, downTime)
        inject(MotionEvent.ACTION_UP, downTime + 40)
        instrumentation.runOnMainSync {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(activity.window.decorView.findFocus() ?: activity.window.decorView, InputMethodManager.SHOW_IMPLICIT)
        }
        instrumentation.waitForIdleSync()
    }

    private fun hideIme(activity: android.app.Activity) {
        instrumentation.runOnMainSync {
            activity.currentFocus?.clearFocus()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                activity.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
            }
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        }
        instrumentation.waitForIdleSync()
    }

    private fun freshRoot(): AccessibilityNodeInfo? =
        instrumentation.uiAutomation.rootInActiveWindow?.apply { refresh() }

    private fun boundsOf(value: String): Rect {
        val n = node(freshRoot(), value)
        assertNotNull("Node missing for bounds: $value", n)
        n!!.refresh()
        val r = Rect()
        n.getBoundsInScreen(r)
        return r
    }

    private fun isVisibleInViewport(
        value: String,
        topBoundPx: Int,
        bottomBoundPx: Int,
        maxRightPx: Int = Int.MAX_VALUE,
    ): Boolean {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        allNodes(freshRoot(), value, matches)
        return matches.any { n ->
            if (!n.refresh() || !n.isVisibleToUser) return@any false
            val r = Rect()
            n.getBoundsInScreen(r)
            r.width() > 0 && r.height() > 0 &&
                r.top >= topBoundPx &&
                r.bottom <= bottomBoundPx &&
                r.right <= maxRightPx
        }
    }

    private fun assertVisibleInContentViewport(
        value: String,
        topBoundPx: Int,
        bottomBoundPx: Int,
        maxRightPx: Int = Int.MAX_VALUE,
    ) {
        var lastRects: List<String> = emptyList()
        repeat(15) { attempt ->
            val matches = mutableListOf<AccessibilityNodeInfo>()
            allNodes(freshRoot(), value, matches)
            val satisfied = matches.any { n ->
                if (!n.refresh() || !n.isVisibleToUser) return@any false
                val r = Rect()
                n.getBoundsInScreen(r)
                r.width() > 0 && r.height() > 0 &&
                    r.top >= topBoundPx &&
                    r.bottom <= bottomBoundPx &&
                    r.right <= maxRightPx
            }
            if (satisfied) return
            lastRects = matches.map { n ->
                val r = Rect()
                n.getBoundsInScreen(r)
                "${n.isVisibleToUser}:$r"
            }
            if (attempt < 14) {
                instrumentation.waitForIdleSync()
                Thread.sleep(100)
            }
        }
        assertTrue("Expected node missing: $value", lastRects.isNotEmpty())
        fail("No '$value' node strictly inside content viewport [top>=$topBoundPx, bottom<=$bottomBoundPx, right<=$maxRightPx]; found=$lastRects")
    }

    private fun capture(name: String) {
        val output = File(instrumentation.targetContext.filesDir, name)
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        } ?: error("takeScreenshot returned null for $name")
    }

    private fun allNodes(root: AccessibilityNodeInfo?, value: String, out: MutableList<AccessibilityNodeInfo>) {
        if (root == null) return
        if (root.text?.contains(value) == true || root.contentDescription?.contains(value) == true) out.add(root)
        for (i in 0 until root.childCount) allNodes(root.getChild(i), value, out)
    }

    private fun countMatches(root: AccessibilityNodeInfo?, value: String): Int {
        val list = mutableListOf<AccessibilityNodeInfo>()
        allNodes(root, value, list)
        return list.size
    }

    private fun clickExactText(value: String) {
        repeat(30) {
            val matches = mutableListOf<AccessibilityNodeInfo>()
            allNodes(freshRoot(), value, matches)
            var target = matches.firstOrNull {
                it.text?.toString() == value || it.contentDescription?.toString() == value
            }
            while (target != null && !target.isClickable) target = target.parent
            if (target != null) {
                assertTrue("Failed exact click on $value", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.waitForIdleSync()
                return
            }
            scrollForward(freshRoot())
            instrumentation.waitForIdleSync()
            Thread.sleep(100)
        }
        fail("No exact clickable text: $value")
    }

    private fun clickLast(value: String) {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        var retries = 0
        while (matches.isEmpty() && retries < 30) {
            allNodes(freshRoot(), value, matches)
            if (matches.isEmpty()) {
                instrumentation.waitForIdleSync()
                Thread.sleep(100)
                retries++
            }
        }
        var target: AccessibilityNodeInfo? = matches.lastOrNull()?.apply { refresh() }
        while (target != null && !target.isClickable) target = target.parent
        assertNotNull("Click target not found: $value", target)
        assertTrue("Failed clickLast on $value", target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        instrumentation.waitForIdleSync()
    }

    private fun node(root: AccessibilityNodeInfo?, value: String): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.text?.contains(value) == true || root.contentDescription?.contains(value) == true) return root
        return (0 until root.childCount).firstNotNullOfOrNull { node(root.getChild(it), value) }
    }

    private fun waitForText(value: String) {
        repeat(60) {
            if (node(instrumentation.uiAutomation.rootInActiveWindow, value) != null) return
            instrumentation.waitForIdleSync()
            Thread.sleep(100)
        }
        fail("Expected UI text not found: $value")
    }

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

    private fun scrollForward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isScrollable && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
        return (0 until node.childCount).any { scrollForward(node.getChild(it)) }
    }

    private fun scrollBackward(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        if (node.isScrollable && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true
        return (0 until node.childCount).any { scrollBackward(node.getChild(it)) }
    }

    private fun swipeVertical(automation: android.app.UiAutomation, x: Float, startY: Float, endY: Float) {
        val downTime = SystemClock.uptimeMillis()
        val steps = 10
        fun inject(action: Int, at: Long, y: Float) {
            val ev = MotionEvent.obtain(downTime, at, action, x, y, 0)
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(ev, true)
            ev.recycle()
        }
        inject(MotionEvent.ACTION_DOWN, downTime, startY)
        for (step in 1..steps) {
            val fraction = step.toFloat() / steps
            val y = startY + (endY - startY) * fraction
            inject(MotionEvent.ACTION_MOVE, downTime + step * 18L, y)
            Thread.sleep(15)
        }
        inject(MotionEvent.ACTION_UP, downTime + (steps + 1) * 18L, endY)
    }
}
