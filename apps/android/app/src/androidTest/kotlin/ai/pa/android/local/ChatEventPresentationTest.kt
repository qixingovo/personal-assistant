package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class ChatEventPresentationTest : InstrumentationTestCase() {
    private fun task(id: String, title: String) = buildJsonObject { put("id", id); put("title", title) }
    private fun event(id: String, type: String, content: String) = buildJsonObject {
        put("id", id); put("type", type); put("content", content)
    }

    fun testLegacyCompletionGetsCompactProjectionAndTaskLink() {
        val raw = "任务「Python四周计划」已完成：\n# 正文\n" + "很长的回答\n".repeat(200)
        val notice = chatNotice(raw, listOf(task("t1", "Python四周计划")))
        assertEquals("t1", notice.taskId)
        assertEquals("完整结果在任务页阅读", notice.detail)
        assertEquals("已完成", notice.statusBadge)
        assertEquals("Python四周计划", notice.displayTitle)
        assertFalse(notice.title.contains("#"))
        assertTrue(raw.contains("# 正文"))
    }

    fun testDuplicateTitlesNeverNavigateToArbitraryTask() {
        val notice = chatNotice("任务「同名」已完成：\n旧结果", listOf(task("a", "同名"), task("b", "同名")))
        assertNull(notice.taskId)
    }

    fun testMemoryReceiptsRetainCompleteDetail() {
        val detail = "记忆已保存：profile.md。\n提醒尚未接通。"
        assertEquals(detail, chatNotice("本地执行回执：\n$detail", emptyList()).detail)
    }

    fun testOtherStateTextIsStillAvailable() {
        val raw = "任务失败。\n第二行诊断"
        assertEquals(raw, chatNotice(raw, emptyList()).detail)
    }

    fun testIndependentTaskCreationUsesInlineRecordProjection() {
        val raw = "已在手机创建独立任务：Python四周计划。"
        val notice = chatNotice(raw, emptyList())
        assertEquals("已创建独立任务", notice.title)
        assertEquals(raw, notice.detail)
        assertNull(notice.taskId)
    }

    fun testScheduledTaskCreationUsesInlineRecordProjection() {
        val raw = "已在手机创建定时任务：每天早上九点复习。"
        val notice = chatNotice(raw, emptyList())
        assertEquals("已创建定时任务", notice.title)
        assertEquals(raw, notice.detail)
        assertNull(notice.taskId)

        val structured = "已在手机创建定时任务：「每日晨间复盘」\n周期：每天上午 9:00\n定时执行与系统通知尚未接通（R4 接入），当前已保存为本地计划草稿。"
        val structuredNotice = chatNotice(structured, emptyList())
        assertEquals(ChatNoticeKind.SCHEDULE, structuredNotice.kind)
        assertEquals("每日晨间复盘", structuredNotice.displayTitle)
        assertEquals("草稿 · 待接通", structuredNotice.statusBadge)
        assertFalse(structuredNotice.detail.contains("已在手机创建定时任务"))
        assertTrue(structuredNotice.detail.contains("每天上午 9:00"))
    }

    fun testWaitingComputerNoticeSeparatesTitleStatusAndReasonWithoutDuplication() {
        val raw = "任务「零基础 Python 四周学习计划」等待电脑：尚未连接电脑，尚未在电脑执行。"
        val notice = chatNotice(raw, listOf(task("t-py", "零基础 Python 四周学习计划")))
        assertEquals(ChatNoticeKind.RESULT, notice.kind)
        assertEquals("t-py", notice.taskId)
        assertEquals("等待电脑", notice.statusBadge)
        assertEquals("零基础 Python 四周学习计划", notice.displayTitle)
        assertEquals("尚未连接电脑，尚未在电脑执行。", notice.detail)
        assertFalse(notice.detail.contains("零基础 Python 四周学习计划"))
    }

    fun testSameTurnTaskDispatchAndStatusAttachIntoSingleTaskBadgeGroup() {
        val events = listOf(
            event("e1", "user", "帮我制定零基础 Python 四周学习计划"),
            event("e2", "reply", "好，我把这份零基础 Python 四周学习计划排成一个独立任务。"),
            event("e3", "state", "已在手机创建 1 个独立任务，分别使用各自提示词与领域摘要。"),
            event("e4", "state", "任务「零基础 Python 四周学习计划」等待电脑：尚未连接电脑，尚未在电脑执行。"),
        )
        val items = projectChatDisplayItems(events, listOf(task("t1", "零基础 Python 四周学习计划")))
        assertEquals(2, items.size)
        assertEquals("e1", items[0].key)
        assertTrue(items[0].attachedGroups.isEmpty())

        val replyItem = items[1]
        assertEquals("e2", replyItem.key)
        assertEquals(1..3, replyItem.rawIndices)
        assertEquals(1, replyItem.attachedGroups.size)
        val group = replyItem.attachedGroups.single()
        assertEquals(ChatBadgeCategory.TASK, group.category)
        assertEquals(2, group.operations.size)
        assertEquals(ChatNoticeKind.TASK, group.operations[0].notice.kind)
        assertEquals(ChatNoticeKind.RESULT, group.operations[1].notice.kind)
        assertEquals("t1", group.operations[1].notice.taskId)

        assertEquals(0, displayIndexForRawEvent(items, 0))
        assertEquals(1, displayIndexForRawEvent(items, 1))
        assertEquals(1, displayIndexForRawEvent(items, 3))
    }

    fun testMixedReceiptSplitsIntoDistinctMemoryAndTodoBadgesAlongsideTask() {
        val events = listOf(
            event("e1", "reply", "好的，都为你安排好了。"),
            event("e2", "state", "本地执行回执：\n记忆已保存：profile.md（今日可撤销，资料可编辑）。\n待办已保存：明天9点上课，事项时间：明天 09:00。\n你希望提前多久提醒？可在今日页填写。"),
            event("e3", "state", "已在手机创建 1 个独立任务，分别使用各自提示词与领域摘要。"),
        )
        val items = projectChatDisplayItems(events, emptyList())
        assertEquals(1, items.size)
        val categories = items[0].attachedGroups.map { it.category }
        assertEquals(listOf(ChatBadgeCategory.MEMORY, ChatBadgeCategory.TODO, ChatBadgeCategory.TASK), categories)
        assertTrue(items[0].attachedGroups[0].operations.single().notice.detail.contains("profile.md"))
        assertFalse(items[0].attachedGroups[0].operations.single().notice.detail.contains("待办已保存"))
        assertTrue(items[0].attachedGroups[1].operations.single().notice.detail.contains("待办已保存"))
        assertTrue(items[0].attachedGroups[1].operations.single().notice.detail.contains("提前多久提醒"))
    }

    fun testDelayedCrossTurnTaskCompletionRemainsStandaloneNotHiddenInUnrelatedReply() {
        val events = listOf(
            event("e1", "user", "今天晚饭吃什么？"),
            event("e2", "reply", "可以煮一碗番茄鸡蛋面，清淡又快手。"),
            event("e3", "state", "任务「零基础 Python 四周学习计划」已完成：\n# 第1周\n内容"),
        )
        val items = projectChatDisplayItems(events, listOf(task("t1", "零基础 Python 四周学习计划")))
        assertEquals(3, items.size)
        assertTrue("Unrelated reply must not absorb delayed completion", items[1].attachedGroups.isEmpty())
        assertEquals("e3", items[2].key)
        assertEquals("t1", items[2].notice?.taskId)
        assertEquals(ChatNoticeKind.RESULT, items[2].notice?.kind)
    }

    fun testOrphanStateAfterUserRemainsStandalone() {
        val events = listOf(
            event("e1", "user", "帮我整理资料"),
            event("e2", "state", "主助理请求失败；消息已保存，可显式重试。"),
        )
        val items = projectChatDisplayItems(events, emptyList())
        assertEquals(2, items.size)
        assertTrue(items[0].attachedGroups.isEmpty())
        assertEquals("e2", items[1].key)
    }
}
