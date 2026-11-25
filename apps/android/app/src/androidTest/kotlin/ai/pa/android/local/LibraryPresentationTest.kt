package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.time.ZoneId

@Suppress("DEPRECATION")
class LibraryPresentationTest : InstrumentationTestCase() {
    fun testCondenseProfileMarkdownPreservesFactsAndRawDiskUnchanged() {
        val raw = """
            - **姓名**：林兴宇 <!-- evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e -->
              - 来源摘录：姓名：林兴宇
            - **性别**：男 <!-- evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e -->
              - 来源摘录：性别 男
            - **学号**：2500303325 <!-- evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e -->
              - 来源摘录：学号 2500303325

            ## 来源摘录

            原始识别文本保留给 Agent。
        """.trimIndent()

        val condensed = LibraryPresentation.condenseMarkdownForUser(raw)
        assertTrue(condensed.contains("- **姓名**：林兴宇"))
        assertTrue(condensed.contains("- **性别**：男"))
        assertTrue(condensed.contains("- **学号**：2500303325"))
        assertFalse(condensed.contains("evidence:"))
        assertFalse(condensed.contains("f1bc8fbb"))
        assertFalse(condensed.contains("来源摘录"))
        assertFalse(condensed.contains("原始识别文本"))

        // Clean memory text removes raw ** markers and HTML comments for cards.
        assertEquals(
            "姓名：林兴宇",
            LibraryPresentation.cleanMemoryText("**姓名**：林兴宇 <!-- evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e -->"),
        )
        assertEquals(
            "2026-11-24 20:40",
            LibraryPresentation.formatCompactTime("2026-11-24T12:40:30.473274Z", ZoneId.of("Asia/Shanghai")),
        )
        assertEquals(
            "资料确认入库",
            LibraryPresentation.formatFriendlySource("personal-draft:0b9aef18-51e5-4705-a379-8b62c1111111"),
        )
        assertEquals("个人资料", LibraryPresentation.formatFriendlyPath("profile.md"))

        val doc = libraryDocument(LibrarySource("profile.md", raw.length.toLong(), raw))
        assertEquals("个人资料", doc.title)
        assertFalse(doc.summary.contains("evidence:"))
        assertFalse(doc.summary.contains("来源摘录"))
        assertFalse(doc.summary.contains("**"))
        assertTrue(doc.summary.contains("姓名：林兴宇"))
    }

    fun testActiveMemoriesExcludeSourceQuotesWhileRawProfileRetainedForAgent() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "library-pres-fixture-${System.nanoTime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        val store = LocalStore(isolated)
        val rawEntry = "- **姓名**：林兴宇 <!-- evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e -->\n" +
            "  - 来源摘录：姓名：林兴宇\n" +
            "- **学号**：2500303325 <!-- evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e -->\n" +
            "  - 来源摘录：学号 2500303325"
        store.applyExplicitMemory("profile.md", rawEntry, null, "personal-draft:0b9aef18-51e5-4705-a379-8b6200000001", "op-profile-1")

        // Raw file on disk stays 100% intact for Agent/DOCX/evidence tracing.
        val storedContent = store.readFile("profile.md").str("content")
        assertTrue(storedContent.contains("evidence:f1bc8fbb-0c1a-4d32-9188-609f2741b10e"))
        assertTrue(storedContent.contains("来源摘录：姓名：林兴宇"))

        // Active memory cards contain only the 2 real facts, not the 2 duplicate source quotes.
        val active = store.snapshot().rows("active_memories")
        assertEquals(2, active.size)
        assertTrue(active.none { it.str("text").contains("来源摘录") })
        assertTrue(active.any { LibraryPresentation.cleanMemoryText(it.str("text")) == "姓名：林兴宇" })
        assertTrue(active.any { LibraryPresentation.cleanMemoryText(it.str("text")) == "学号：2500303325" })
    }
}
