package ai.pa.android.local

import android.test.InstrumentationTestCase

@Suppress("DEPRECATION")
class MemoryIntentTest : InstrumentationTestCase() {
    fun testScreenshotFollowupsResolveOnlyTheRecentUserFact() {
        for (request in listOf("你记录下", "计入资料", "记入个人资料", "请记住这个", "把这个记录下", "保存到资料")) {
            val authority = MemoryIntent.resolve(request, listOf("我喜欢喝奶茶", "你记录下"))
            assertEquals(request, "我喜欢喝奶茶", authority.antecedent)
            assertTrue(request, MemoryIntent.grounded(authority.evidence, "用户喜欢喝奶茶。"))
        }
    }
    fun testNoReferenceAcrossAChangedTopicOrAmbiguousFact() {
        for (prior in listOf("今天怎么样", "我喜欢喝奶茶，也喜欢喝咖啡。", "他说我喜欢喝奶茶", "我可能喜欢喝奶茶", "我喜欢喝奶茶吗？", "小说里的我喜欢喝奶茶")) {
            assertNull(prior, MemoryIntent.resolve("你记录下", listOf("我喜欢喝奶茶", prior)).antecedent)
        }
        assertNull(MemoryIntent.resolve("你记录下", emptyList()).antecedent)
        assertNull(MemoryIntent.resolve("不要记录", listOf("我喜欢喝奶茶")).antecedent)
    }
    fun testDirectRequestsGroundOnlySupportedFacts() {
        assertEquals("我喜欢喝奶茶", MemoryIntent.simpleFact("记录我喜欢喝奶茶"))
        assertTrue(MemoryIntent.grounded("记录我喜欢喝奶茶", "你喜欢喝奶茶。"))
        assertFalse(MemoryIntent.grounded("记录我喜欢喝奶茶", "用户喜欢喝咖啡。"))
        assertFalse(MemoryIntent.grounded("不要记住我喜欢喝奶茶", "喜欢喝奶茶"))
        assertFalse(MemoryIntent.grounded("例如记住我喜欢喝奶茶", "喜欢喝奶茶"))
        assertTrue(MemoryIntent.grounded("帮我写一个幽默小故事，帮我记录我喜欢吃抹茶蛋糕，帮我记录我明天9点要上课", "喜欢吃抹茶蛋糕"))
        assertFalse(MemoryIntent.grounded("写个短故事，主角说我喜欢喝奶茶", "喜欢喝奶茶"))
        assertTrue(MemoryIntent.grounded("记住我现在戒糖了，不吃抹茶蛋糕了", "我现在戒糖了，不吃抹茶蛋糕了"))
        assertTrue(MemoryIntent.grounded("记住我现在戒糖，不吃抹茶蛋糕了", "现在戒糖，不吃抹茶蛋糕"))
        assertFalse(MemoryIntent.grounded("记住我喜欢喝奶茶，帮我写个短故事主角喜欢吃榴莲", "喜欢吃榴莲"))
        assertEquals("已更新你的资料，旧记录已移入「已更新 / 历史记录」，不再作为当前事实。",
            ExecutionPolicy.memoryReply(listOf("记忆已更新：profile.md（旧记录已移入「已更新 / 历史记录」，不再作为当前事实）。")))
        // Pure reminder/todo phrases with "记住/记录" must NOT trigger empty-memory warnings (0.5.33)
        assertTrue(MemoryIntent.isPureTodoOrReminderRequest("10分钟之后有一场比赛，记住等一下提醒我。"))
        assertTrue(MemoryIntent.isPureTodoOrReminderRequest("记录这场等会提醒我。"))
        assertFalse(MemoryIntent.isPureTodoOrReminderRequest("帮我记录我喜欢吃抹茶蛋糕，帮我记录我明天9点要上课"))
        assertFalse(MemoryIntent.isPureTodoOrReminderRequest("记住我喜欢喝奶茶"))
    }
    fun testFalseSuccessPhrasesUseActualReceipts() {
        for (reply in listOf("好，记下了：你喜欢喝奶茶。", "记住了。", "好，把“喜欢喝奶茶”计入个人资料。", "已帮你记下：口味。")) {
            assertEquals(reply, "", ExecutionPolicy.replyContent(reply))
        }
        assertEquals("故事结尾。", ExecutionPolicy.replyContent("故事结尾。—— 已帮你记下：口味。"))
        assertEquals("今天适合散步。", ExecutionPolicy.replyContent("今天适合散步。"))
    }
}
