package ai.pa.android.local

import android.test.InstrumentationTestCase
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
class ChatEventPresentationTest : InstrumentationTestCase() {
    private fun task(id: String, title: String) = buildJsonObject { put("id", id); put("title", title) }
    fun testLegacyCompletionGetsCompactProjectionAndTaskLink() {
        val raw = "任务「Python四周计划」已完成：\n# 正文\n" + "很长的回答\n".repeat(200)
        val notice = chatNotice(raw, listOf(task("t1", "Python四周计划")))
        assertEquals("t1", notice.taskId)
        assertEquals("完整结果在任务页阅读", notice.detail)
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
}
