package ai.pa.android.local

import android.test.InstrumentationTestCase

@Suppress("DEPRECATION")
class TodoReceiptsTest : InstrumentationTestCase() {
    fun testSingleTodoReceiptRemainsUnchanged() {
        val entry = TodoSaveEntry("完成金工图纸设计", "，事项时间：今天", "事项时间均为：今天")
        assertEquals(listOf("待办已保存：完成金工图纸设计，事项时间：今天。"), formatTodoSaveReceipts(listOf(entry)))
    }

    fun testFourTodosWithSameTimeUseOneConciseReceipt() {
        val titles = listOf("完成金工图纸设计", "完成离散数学作业", "完成计算机网络作业", "豆包额度使用")
        val entries = titles.map {
            TodoSaveEntry(it, "，事项时间：今天（推算：2026-11-24）", "事项时间均为：今天（推算：2026-11-24）")
        }
        val receipts = formatTodoSaveReceipts(entries)
        assertEquals(1, receipts.size)
        assertTrue(receipts.single().startsWith("待办已保存 4 项："))
        titles.forEach { assertTrue(receipts.single().contains(it)) }
        assertTrue(receipts.single().contains("事项时间均为：今天（推算：2026-11-24）"))
        assertFalse(receipts.single().contains("待办已保存：完成"))
    }

    fun testDifferentTimesStayVisiblePerTodo() {
        val receipts = formatTodoSaveReceipts(listOf(
            TodoSaveEntry("事项甲", "，事项时间：明天 09:00", "事项时间均为：明天 09:00"),
            TodoSaveEntry("事项乙", "，事项时间：今天 18:00", "事项时间均为：今天 18:00"),
        ))
        assertEquals(1, receipts.size)
        assertTrue(receipts.single().contains("· 事项甲，事项时间：明天 09:00"))
        assertTrue(receipts.single().contains("· 事项乙，事项时间：今天 18:00"))
        assertFalse(receipts.single().contains("事项时间均为"))
    }

    fun testBatchUsesPerItemGuidanceInsteadOfAmbiguousChatQuestion() {
        val question = "你希望提前多久提醒？可在今日页补充时间（待补充提醒提前量或时间，当前提醒未生效）。"
        val receipts = mergeTodoReminderReceipts(List(4) { question }, batchCount = 4, reminder = "")
        assertEquals(listOf("这 4 项待办的提醒提前量可在今日页逐项补充；当前提醒未生效。"), receipts)
        assertFalse(receipts.single().contains("你希望提前多久提醒"))
        assertEquals(listOf(question), mergeTodoReminderReceipts(listOf(question), batchCount = 1, reminder = ""))
    }

    fun testIdenticalReminderQuestionAppearsOnlyOnce() {
        val question = "你希望提前多久提醒？可在今日页补充时间（待补充提醒提前量或时间，当前提醒未生效）。"
        assertEquals(listOf(question), mergeTodoReminderReceipts(List(4) { question }))
        val adjusted = "已按截止时间安排本地提醒；你希望提前多久提醒？可在今日页调整。"
        assertEquals(listOf(question, adjusted), mergeTodoReminderReceipts(listOf(question, adjusted, question)))
    }
}
