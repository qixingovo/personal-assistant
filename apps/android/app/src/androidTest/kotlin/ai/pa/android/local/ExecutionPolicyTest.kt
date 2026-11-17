package ai.pa.android.local

import android.test.InstrumentationTestCase

@Suppress("DEPRECATION")
class ExecutionPolicyTest : InstrumentationTestCase() {
    fun testLocalStoreRecoveryAndUndo() {
        val report = LocalStore.selfTest(instrumentation.targetContext)
        android.util.Log.i("PA_R1", "LOCAL_STORE_REPORT=$report")
        assertFalse(report.toString(), report.toString().contains(":false"))
    }
    fun testAuthorityAndFormatting() {
        assertEquals("life/饮食偏好.md", ExecutionPolicy.normalizePath(" life / 饮食偏好.md "))
        assertTrue(ExecutionPolicy.explicitMemory("帮我记录我喜欢吃抹茶蛋糕", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("我最近看了蛋糕照片，你猜我喜欢什么", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("不要记住我喜欢吃抹茶蛋糕", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("记住我的口味", "用户喜欢吃抹茶蛋糕。"))
        assertFalse(ExecutionPolicy.explicitMemory("他说记住我喜欢蛋糕", "喜欢蛋糕"))
        assertTrue(ExecutionPolicy.todoAllowed("帮我记录明天9点上课"))
        assertTrue(ExecutionPolicy.todoGrounded("明天 9 点上课", "帮我记录我明天9点要上课"))
        assertFalse(ExecutionPolicy.todoGrounded("给老师打电话", "帮我记录我明天9点要上课"))
        assertFalse(ExecutionPolicy.todoGrounded("喜欢抹茶蛋糕", "帮我记录我喜欢抹茶蛋糕"))
        assertFalse(ExecutionPolicy.todoAllowed("不要记录明天9点上课"))
        assertEquals("明天9点", ExecutionPolicy.timeEvidence("明天 9 点", "帮我记录明天9点上课"))
        assertEquals("", ExecutionPolicy.timeEvidence("2026-11-18 09:00:00", "明天9点上课"))
        assertEquals("提前30分钟", ExecutionPolicy.reminderText("上课提前30分钟提醒"))
        assertTrue(ExecutionPolicy.shortOnly("讲一个小故事，记住我爱蛋糕"))
        assertFalse(ExecutionPolicy.shortOnly("并行处理一个项目以及一个小故事"))
        assertEquals("故事结尾。", ExecutionPolicy.replyContent("故事结尾。—— 已帮你记下：口味。"))
    }
}
