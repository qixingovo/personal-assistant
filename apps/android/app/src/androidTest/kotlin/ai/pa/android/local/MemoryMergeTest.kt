package ai.pa.android.local

import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Suppress("DEPRECATION")
class MemoryMergeTest : InstrumentationTestCase() {
    private val cake = "喜欢吃抹茶蛋糕"
    private val tea = "喜欢喝奶茶"

    fun testScreenshotAndWholeModelDocumentOnlyAppendNewFact() {
        assertEquals("$cake\n\n$tea\n", appendMemoryFacts(cake, "$cake\n$tea"))
        val screenshot = "$cake\n\n$cake\n$tea"
        assertEquals("$cake\n\n$tea", deduplicateMemoryPreview(screenshot))
        // Existing duplicate bytes are never cleaned by production append.
        assertEquals(screenshot, appendMemoryFacts(screenshot, "$cake\n$tea"))
        assertEquals("$screenshot\n\n喜欢喝咖啡\n", appendMemoryFacts(screenshot, "$cake\n$tea\n喜欢喝咖啡"))
    }

    fun testFiniteSubjectAndTerminalPunctuationNormalizationKeepsNegation() {
        val before = "用户喜欢吃抹茶蛋糕。\n"
        assertEquals(before, appendMemoryFacts(before, "本人喜欢吃抹茶蛋糕！\n我喜欢吃抹茶蛋糕"))
        assertEquals(before + "\n我不喜欢吃抹茶蛋糕\n", appendMemoryFacts(before, "我不喜欢吃抹茶蛋糕"))
        assertEquals(before + "\n我喜欢的蛋糕是抹茶味\n", appendMemoryFacts(before, "我喜欢的蛋糕是抹茶味"))
        assertEquals("用户喜欢吃抹茶蛋糕。\n\n", deduplicateMemoryPreview(before + "\n本人喜欢吃抹茶蛋糕！\n"))
        assertNull(deduplicateMemoryPreview("$cake\n不喜欢吃抹茶蛋糕"))
        // These are different people/subjects, not removable aliases.
        assertEquals("我妹妹喜欢蛋糕\n\n妹妹喜欢蛋糕\n", appendMemoryFacts("我妹妹喜欢蛋糕", "妹妹喜欢蛋糕"))
        assertEquals("我爱人喜欢蛋糕\n\n爱人喜欢蛋糕\n", appendMemoryFacts("我爱人喜欢蛋糕", "爱人喜欢蛋糕"))
    }

    fun testCrLfAndBlankLayoutRemainExact() {
        val before = "$cake\r\n \t\r\n"
        assertEquals(before + "$tea\r\n", appendMemoryFacts(before, "$cake\r\n$tea\r\n"))
        val source = "\r\n$cake\r\n \t\r\n我$cake。\r\n\r\n$tea\r\n\r\n"
        val expected = "\r\n$cake\r\n \t\r\n\r\n$tea\r\n\r\n"
        assertEquals(expected, deduplicateMemoryPreview(source))
        val blankLayout = "# Notes\r\n\r\n\r\n$tea\r\n \t\r\n喜欢喝咖啡\r\n"
        assertEquals(blankLayout, appendMemoryFacts("", blankLayout))
        assertNull(deduplicateMemoryPreview(blankLayout))
    }

    fun testAllDuplicateAppendReturnsEveryOriginalByte() {
        val before = "\r\n$cake\r\n \t\r\n$cake\r\n\r\n"
        assertEquals(before, appendMemoryFacts(before, "\n本人$cake。\n\n我$cake！\n"))
        assertEquals("New fact.\n", appendMemoryFacts("", "New fact.\n\nNew fact."))
        assertEquals("# Facts\r\n\r\nExisting fact.\r\n", appendMemoryFacts("# Facts\r\n\r\nExisting fact.\r\n", "Existing fact."))
    }

    fun testFencedCodeBlankLinesAndNestedMarkersAreAtomic() {
        for (fence in listOf("```", "~~~~")) {
            val code = "$fence text\r\n$cake\r\n\r\n$cake\r\n```\r\n$tea\r\n$fence\r\n"
            assertNull(deduplicateMemoryPreview(code))
            assertEquals(code, appendMemoryFacts("", code))
            assertEquals("$cake\n\n$code", appendMemoryFacts(cake, code))
            assertEquals("$code\r\n$cake\r\n", appendMemoryFacts(code, cake))
        }
        val unclosed = "```text\n$cake\n\n$cake\n$tea"
        assertNull(deduplicateMemoryPreview(unclosed))
        assertEquals("$unclosed\n", appendMemoryFacts("", unclosed))
    }

    fun testSimpleUnorderedFactsMatchButOrderedAndComplexListsStayIntact() {
        assertEquals("$cake\n\n- $tea\n", appendMemoryFacts(cake, "- 我$cake。\n- $tea"))
        assertEquals("- $cake\n\n$tea\n", appendMemoryFacts("- $cake", "$cake\n$tea"))
        val protected = listOf(
            "- $cake\n- $cake\n",
            "1. $cake\n2. $cake\n",
            "1) $cake\n2) $cake\n",
            "- [x] $cake\n- [ ] $cake\n",
            "- $cake\n  $cake\n",
            "- $cake\n$tea\n",
        )
        for (text in protected) {
            assertNull("preview preserves every list", deduplicateMemoryPreview(text))
            if (!text.startsWith("- $cake\n- $cake")) {
                assertEquals("complex list is atomic", "$cake\n\n$text", appendMemoryFacts(cake, text))
            }
        }
    }

    fun testPreviewProtectsOriginalStructuresAndRepeatedParagraphs() {
        val paragraph = "${"喜欢研究长段落".repeat(15)}。\n第二行保留原文。\n"
        val repeatedFactsParagraph = "$cake\n$tea\n\n$cake\n$tea\n"
        val protected = listOf(
            "# $cake\n\n# $cake\n",
            "$cake\n===\n\n$cake\n===\n",
            "| Preference | Value |\n| --- | --- |\n| cake | $cake |\n| cake | $cake |\n",
            "> $cake\n> $cake\n",
            "    $cake\n    $cake\n",
            "    $cake\n\n    $cake\n",
            "---\n$cake\n\n$cake\n---\n",
            "<pre>\n$cake\n\n$cake\n</pre>\n",
            "喜欢用 `Kotlin`\n\n喜欢用 `Kotlin`\n",
            "喜欢阅读这一段文字，\n然后继续读下一行。\n\n喜欢阅读这一段文字，\n然后继续读下一行。\n",
            paragraph + "\n" + paragraph,
            repeatedFactsParagraph,
            "---\nname: $cake\n---\n",
            "$cake  \n$cake  \n",
        )
        for (text in protected) assertNull("structure/paragraph stays exact: $text", deduplicateMemoryPreview(text))
        val mixed = "# Preferences\r\n\r\n$cake\r\n\r\n- $cake\r\n\r\n我$cake。\r\n\r\n| A | B |\r\n| - | - |\r\n"
        val expected = mixed.replace("我$cake。\r\n", "")
        assertEquals(expected, deduplicateMemoryPreview(mixed))
        assertNull(deduplicateMemoryPreview(expected))
    }

    fun testAppendPreservesLongParagraphAndOriginalNewStructure() {
        val paragraph = "${"喜欢研究长段落".repeat(15)}。\n第二行保留原文。\n"
        val incoming = "# Preferences\r\n\r\n\r\n| A | B |\r\n| - | - |\r\n\r\n```text\r\n$cake\r\n\r\n$cake\r\n```\r\n"
        assertEquals("$cake\n\n$paragraph", appendMemoryFacts(cake, paragraph))
        assertEquals("$cake\n\n$incoming", appendMemoryFacts(cake, incoming))
    }

    fun testProductionMergePreservesCasOperationSourceAndUndoContract() = isolated { store ->
        val path = "profile.md"
        val before = store.saveFile(path, "$cake\r\n", null)
        val input = "我$cake。\n$tea"
        val first = store.applyExplicitMemory(path, input, before.str("revision"), "source-a", "op")
        val applied = store.readFile(path)
        assertEquals("$cake\r\n\r\n$tea\r\n", applied.str("content"))
        assertEquals(first, store.applyExplicitMemory(path, input, null, "source-a", "op"))
        assertEquals(applied, store.readFile(path))
        expectError("OPERATION_CONFLICT") { store.applyExplicitMemory(path, "$input!", null, "source-a", "op") }
        val proposalCount = store.snapshot()["proposals"]!!.jsonArray.size
        expectError("REVISION_CONFLICT") { store.applyExplicitMemory(path, "喜欢喝咖啡", before.str("revision"), "source-a", "stale") }
        assertEquals(proposalCount, store.snapshot()["proposals"]!!.jsonArray.size)
        val duplicate = store.applyExplicitMemory(path, input, applied.str("revision"), "source-b", "op")
        assertTrue(duplicate != first)
        assertEquals(applied, store.readFile(path))
        val proposal = store.snapshot()["proposals"]!!.jsonArray.map { it.jsonObject }.single { it.str("id") == duplicate }
        assertEquals("source-b", proposal.str("source"))
        assertEquals(input, proposal.str("input_content"))
        assertEquals("append", proposal.str("memory_mode"))
        store.undoMemory(duplicate)
        store.undoMemory(first)
        assertEquals(before, store.readFile(path))
        assertEquals(first, store.applyExplicitMemory(path, input, null, "source-a", "op"))
        assertEquals(before, store.readFile(path))
    }

    fun testConfirmedDuplicatePreviewCanUndoAndStalePreviewCannotOverwrite() = isolated { store ->
        val path = "profile.md"
        val original = store.saveFile(path, "$cake\n\n$cake\n$tea", null)
        val cleaned = deduplicateMemoryPreview(original.str("content"))!!
        val id = store.addProposal(path, cleaned, original.str("revision"), "user: preview", "clean")
        store.resolveProposal(id, true)
        assertEquals("$cake\n\n$tea", store.readFile(path).str("content"))
        store.undoMemory(id)
        assertEquals(original, store.readFile(path))
        val stale = store.addProposal(path, cleaned, original.str("revision"), "user: preview", "clean-again")
        store.saveFile(path, "$cake\n$tea\n新增事实", original.str("revision"))
        expectError("REVISION_CONFLICT") { store.resolveProposal(stale, true) }
        assertTrue(store.readFile(path).str("content").contains("新增事实"))
    }

    private fun JsonObject.str(key: String) = get(key)?.jsonPrimitive?.content.orEmpty()

    private fun expectError(code: String, action: () -> Unit) {
        try { action(); fail("expected $code") }
        catch (error: LocalStore.StoreException) { assertEquals(code, error.code) }
    }

    private fun isolated(action: (LocalStore) -> Unit) {
        val parent = instrumentation.targetContext.cacheDir.canonicalFile
        val key = "memory-merge-${UUID.randomUUID()}"
        val root = File(parent, key).apply { check(mkdirs()) }.canonicalFile
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getFilesDir() = root
        }
        try { action(LocalStore(context)) }
        finally {
            check(root.parentFile.canonicalFile == parent && root.name == key)
            check(root.deleteRecursively())
        }
    }
}
