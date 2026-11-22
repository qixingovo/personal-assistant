package ai.pa.android.local

import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

/** R3.1 / R3.2 / R3.3 / R3.6 / CR-017 (2A) tests. */
@Suppress("DEPRECATION")
class MemoryTaxonomyAndSupersedeTest : InstrumentationTestCase() {
    fun testTaxonomyClassifiesFactPreferenceGoalAndTemporary() {
        assertEquals(MemoryCategory.PREFERENCE, MemoryTaxonomy.classify("我喜欢吃抹茶蛋糕", "life/food.md"))
        assertEquals(MemoryCategory.GOAL, MemoryTaxonomy.classify("今年目标是学会 Rust 并完成个人项目", "profile.md"))
        assertEquals(MemoryCategory.TEMPORARY, MemoryTaxonomy.classify("这周出差去深圳参加会议", "life/schedule.md"))
        assertEquals(MemoryCategory.FACT, MemoryTaxonomy.classify("我住在杭州", "profile.md"))
        assertEquals(MemoryCategory.GOAL, MemoryTaxonomy.classify("自定义覆盖", "profile.md", "goal"))
        assertEquals("全局个人资料", MemoryTaxonomy.scopeLabel("profile.md"))
        assertEquals("生活领域", MemoryTaxonomy.scopeLabel("life/food.md"))
        assertEquals("学习领域", MemoryTaxonomy.scopeLabel("learning/python.md"))
        assertEquals("项目领域", MemoryTaxonomy.scopeLabel("projects/agent.md"))
    }

    fun testContradictionSupersedesOldPreferenceIntoHistoryAndExcludesFromContext() = isolated { store ->
        val firstId = store.applyExplicitMemory("life/food.md", "喜欢吃抹茶蛋糕", null, "user: 记住我喜欢吃抹茶蛋糕", "op-1")
        val afterFirst = store.readFile("life/food.md")
        assertTrue(afterFirst.str("content").contains("喜欢吃抹茶蛋糕"))

        val secondId = store.applyExplicitMemory(
            "life/food.md",
            "现在戒糖，不吃抹茶蛋糕了",
            afterFirst.str("revision"),
            "user: 记住我现在戒糖，不吃抹茶蛋糕了",
            "op-2",
        )
        val afterSecond = store.readFile("life/food.md").str("content")
        assertTrue("new preference stays active: $afterSecond", stripMemoryHistory(afterSecond).contains("现在戒糖，不吃抹茶蛋糕了"))
        assertFalse("old contradicted preference leaves active section: $afterSecond", stripMemoryHistory(afterSecond).contains("喜欢吃抹茶蛋糕"))
        assertTrue("old preference preserved in history section: $afterSecond", afterSecond.contains(MEMORY_HISTORY_HEADING))
        assertTrue("history section records old line: $afterSecond", afterSecond.substringAfter(MEMORY_HISTORY_HEADING).contains("喜欢吃抹茶蛋糕"))

        val secondProposal = store.snapshot().rows("proposals").single { it.str("id") == secondId }
        assertEquals("1", secondProposal.str("superseded_count"))
        assertTrue(secondProposal.str("superseded_summary").contains("喜欢吃抹茶蛋糕"))
        assertEquals("preference", secondProposal.str("memory_category"))
        assertEquals("偏好", secondProposal.str("memory_category_label"))
        assertEquals("生活领域", secondProposal.str("scope_label"))

        val domainContext = store.contextFor("life")
        assertTrue("context includes new fact: $domainContext", domainContext.contains("现在戒糖，不吃抹茶蛋糕了"))
        assertFalse("context strictly excludes history section: $domainContext", domainContext.contains("喜欢吃抹茶蛋糕"))

        // Undoing the contradiction restores the exact prior active document.
        store.undoMemory(secondId)
        assertEquals(afterFirst.str("content"), store.readFile("life/food.md").str("content"))
        assertTrue(firstId.isNotBlank())
    }

    fun testSingleValuedProfileAttributeSupersedesOldCity() = isolated { store ->
        store.applyExplicitMemory("profile.md", "住在上海", null, "user: 记住我住在上海", "city-1")
        val rev1 = store.readFile("profile.md").str("revision")
        store.applyExplicitMemory("profile.md", "住在北京", rev1, "user: 记住我住在北京", "city-2")
        val raw = store.readFile("profile.md").str("content")
        val active = stripMemoryHistory(raw)
        assertTrue(active.contains("住在北京"))
        assertFalse(active.contains("住在上海"))
        assertTrue(raw.substringAfter(MEMORY_HISTORY_HEADING).contains("住在上海"))
    }

    fun testManualCorrectAndExpirePreserveHistoryAndExcludeFromRecall() = isolated { store ->
        val id = store.applyExplicitMemory("life/drink.md", "喜欢喝美式咖啡", null, "user: 记住我喜欢喝美式咖啡", "drink-1")
        val correctedId = store.correctMemory(id, "现在改喝乌龙茶")
        val afterCorrect = store.readFile("life/drink.md").str("content")
        assertTrue(stripMemoryHistory(afterCorrect).contains("现在改喝乌龙茶"))
        assertFalse(stripMemoryHistory(afterCorrect).contains("喜欢喝美式咖啡"))
        assertTrue(afterCorrect.substringAfter(MEMORY_HISTORY_HEADING).contains("喜欢喝美式咖啡"))

        val retrievedAfterCorrect = store.retrieveContext("喝什么饮料 乌龙茶 美式咖啡", primaryDomain = "life", allowCrossDomain = false)
        assertTrue(retrievedAfterCorrect.contextText.contains("现在改喝乌龙茶"))
        assertFalse(retrievedAfterCorrect.contextText.contains("喜欢喝美式咖啡"))

        // Mark the new fact expired as well.
        store.expireMemory(correctedId)
        val afterExpire = store.readFile("life/drink.md").str("content")
        assertFalse(stripMemoryHistory(afterExpire).contains("现在改喝乌龙茶"))
        assertTrue(afterExpire.substringAfter(MEMORY_HISTORY_HEADING).contains("现在改喝乌龙茶"))
        val retrievedAfterExpire = store.retrieveContext("乌龙茶", primaryDomain = "life", allowCrossDomain = false)
        assertFalse(retrievedAfterExpire.contextText.contains("现在改喝乌龙茶"))
    }

    fun testCommaSeparatedContradictionAndReversalMovePriorLinesToHistory() = isolated { store ->
        store.applyExplicitMemory("profile.md", "喜欢吃抹茶蛋糕\n\n喜欢喝奶茶", null, "user: 记住我喜欢吃抹茶蛋糕", "init-1")
        val rev1 = store.readFile("profile.md").str("revision")
        val updateId = store.applyExplicitMemory(
            "profile.md",
            "我现在戒糖了，不吃抹茶蛋糕了",
            rev1,
            "user: 记住我现在戒糖了，不吃抹茶蛋糕了",
            "update-1",
        )
        val afterUpdate = store.readFile("profile.md").str("content")
        val activeAfterUpdate = stripMemoryHistory(afterUpdate)
        assertFalse("old matcha line removed from active: $afterUpdate", activeAfterUpdate.contains("喜欢吃抹茶蛋糕"))
        assertTrue("unrelated milk tea line preserved in active: $afterUpdate", activeAfterUpdate.contains("喜欢喝奶茶"))
        assertTrue("new sugar-free line added to active: $afterUpdate", activeAfterUpdate.contains("我现在戒糖了，不吃抹茶蛋糕了"))
        assertTrue("old matcha line recorded in history: $afterUpdate", afterUpdate.substringAfter(MEMORY_HISTORY_HEADING).contains("喜欢吃抹茶蛋糕"))
        assertEquals("1", store.snapshot().rows("proposals").single { it.str("id") == updateId }.str("superseded_count"))

        // Reversing a comma-separated active preference also moves it into history.
        val rev2 = store.readFile("profile.md").str("revision")
        store.applyExplicitMemory("profile.md", "我又喜欢吃抹茶蛋糕了", rev2, "user: 记住我又喜欢吃抹茶蛋糕了", "update-2")
        val afterReversal = store.readFile("profile.md").str("content")
        assertFalse("comma-separated negative line moved out of active: $afterReversal", stripMemoryHistory(afterReversal).contains("我现在戒糖了，不吃抹茶蛋糕了"))
        assertTrue("reversal stays active: $afterReversal", stripMemoryHistory(afterReversal).contains("我又喜欢吃抹茶蛋糕了"))
        assertTrue("negative line preserved in history: $afterReversal", afterReversal.substringAfter(MEMORY_HISTORY_HEADING).contains("我现在戒糖了，不吃抹茶蛋糕了"))
    }

    fun testActiveMemoriesProjectionAndConciseUndoScopeForPlanA() = isolated { store ->
        store.applyExplicitMemory("profile.md", "喜欢吃抹茶蛋糕", null, "user: 记住我喜欢吃抹茶蛋糕", "pa-1")
        val rev1 = store.readFile("profile.md").str("revision")
        store.applyExplicitMemory("profile.md", "喜欢喝奶茶", rev1, "user: 记住我喜欢喝奶茶", "pa-2")

        val snap1 = store.snapshot()
        val active1 = snap1.rows("active_memories")
        assertEquals(2, active1.size)
        assertTrue(active1.any { it.str("text") == "喜欢吃抹茶蛋糕" })
        assertTrue(active1.any { it.str("text") == "喜欢喝奶茶" })

        val correctId = store.correctMemoryLine("profile.md", "喜欢吃抹茶蛋糕", "现在戒糖，不吃抹茶蛋糕了")
        val snap2 = store.snapshot()
        val active2 = snap2.rows("active_memories")
        assertEquals(2, active2.size)
        assertTrue(active2.any { it.str("text") == "现在戒糖，不吃抹茶蛋糕了" })
        assertFalse(active2.any { it.str("text") == "喜欢吃抹茶蛋糕" })

        val correctRecord = snap2.rows("proposals").single { it.str("id") == correctId }
        assertEquals("correct", correctRecord.str("action_kind"))
        assertTrue("summary is concise, not full raw file: ${correctRecord.str("action_summary")}",
            correctRecord.str("action_summary").contains("将「喜欢吃抹茶蛋糕」改为「现在戒糖，不吃抹茶蛋糕了」"))
        assertFalse("summary excludes history heading", correctRecord.str("action_summary").contains(MEMORY_HISTORY_HEADING))
        assertTrue("undo scope mentions target file and restored item",
            correctRecord.str("undo_scope_summary").contains("profile.md") && correctRecord.str("undo_scope_summary").contains("喜欢吃抹茶蛋糕"))
        assertEquals("true", correctRecord.str("can_undo"))

        val expireId = store.expireMemoryLine("profile.md", "喜欢喝奶茶")
        val snap3 = store.snapshot()
        val active3 = snap3.rows("active_memories")
        assertEquals(1, active3.size)
        assertEquals("现在戒糖，不吃抹茶蛋糕了", active3.single().str("text"))

        // Only the latest change on profile.md is undoable; previous one is not.
        val prevAfterExpire = snap3.rows("proposals").single { it.str("id") == correctId }
        val latestExpire = snap3.rows("proposals").single { it.str("id") == expireId }
        assertEquals("false", prevAfterExpire.str("can_undo"))
        assertEquals("true", latestExpire.str("can_undo"))
        assertEquals("expire", latestExpire.str("action_kind"))
        assertTrue(latestExpire.str("action_summary").contains("停用「喜欢喝奶茶」"))

        // Undo the latest expire restores 喜欢喝奶茶 into active_memories.
        store.undoMemory(expireId)
        val active4 = store.snapshot().rows("active_memories")
        assertEquals(2, active4.size)
        assertTrue(active4.any { it.str("text") == "喜欢喝奶茶" })
    }

    private fun isolated(action: (LocalStore) -> Unit) {
        val parent = instrumentation.targetContext.cacheDir.canonicalFile
        val key = "r3-taxonomy-${UUID.randomUUID()}"
        val root = File(parent, key).apply { check(mkdirs()) }.canonicalFile
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = root
        }
        try {
            action(LocalStore(context))
        } finally {
            check(root.parentFile.canonicalFile == parent && root.name == key)
            check(root.deleteRecursively())
        }
    }
}
