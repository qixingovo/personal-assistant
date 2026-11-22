package ai.pa.android.local

import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

/** R3.4 / R3.5 / R3.7 / CR-017 (3A) & G3 retrieval boundary tests. */
@Suppress("DEPRECATION")
class LocalRetrieverTest : InstrumentationTestCase() {
    fun testExplainableRetrievalFindsRelevantDocBeyondFirstThreeAlphabeticalFiles() = isolated { store ->
        store.saveFile("learning/a_notes.md", "基础代数笔记：矩阵乘法与向量空间。", null)
        store.saveFile("learning/b_notes.md", "数据结构笔记：红黑树与堆排序。", null)
        store.saveFile("learning/c_notes.md", "操作系统笔记：虚拟内存与页表。", null)
        store.saveFile("learning/d_notes.md", "计算机网络笔记：TCP 拥塞控制。", null)
        store.saveFile("learning/z_quantum.md", "量子计算笔记：贝尔态纠缠与量子比特叠加原理。", null)

        val result = store.retrieveContext("帮我复习贝尔态纠缠和量子比特", primaryDomain = "learning", allowCrossDomain = false)
        assertTrue("top hit must be z_quantum.md, got=${result.hits.map { it.path }}", result.hits.firstOrNull()?.path == "learning/z_quantum.md")
        assertTrue("matched terms must be explainable", result.hits.first().matchedTerms.isNotEmpty())
        assertTrue(result.contextText.contains("贝尔态纠缠"))
    }

    fun testControlledCrossDomainRecallIncludesRelevantAndBlocksUnrelatedOrDiary() = isolated { store ->
        store.saveFile("learning/python.md", "Python 学习进度：正在练习协程与 asyncio。", null)
        store.saveFile("projects/robot_arm.md", "机械臂控制项目：使用树莓派与逆运动学求解器。", null)
        store.saveFile("life/unrelated.md", "周末准备去公园散步和买水果。", null)
        store.saveFile("life/diary/2026-11-22.md", "日记秘密：今天也在想逆运动学求解器。", null)

        // Main chat: primaryDomain=learning, query mentions projects/robot_arm.md specifics
        val mainChat = store.retrieveContext(
            "我的 Python 协程怎么配合树莓派的逆运动学求解器？",
            primaryDomain = "learning",
            allowCrossDomain = true,
        )
        assertTrue("primary doc recalled", mainChat.hits.any { it.path == "learning/python.md" && !it.crossDomain })
        assertTrue("high-relevance cross-domain doc recalled", mainChat.hits.any { it.path == "projects/robot_arm.md" && it.crossDomain })
        assertFalse("unrelated other-domain doc must stay excluded", mainChat.hits.any { it.path == "life/unrelated.md" })
        assertFalse("diary must never leak into retrieval", mainChat.contextText.contains("日记秘密"))

        // Independent task: strict single-domain isolation (allowCrossDomain = false)
        val taskContext = store.retrieveContext(
            "我的 Python 协程怎么配合树莓派的逆运动学求解器？",
            primaryDomain = "learning",
            allowCrossDomain = false,
        )
        assertTrue(taskContext.hits.any { it.path == "learning/python.md" })
        assertFalse("task retrieval must not cross domains", taskContext.hits.any { it.path == "projects/robot_arm.md" })
        assertFalse(taskContext.contextText.contains("逆运动学求解器"))
    }

    fun testArchivedDocumentsAndSupersededHistoryNeverRecallOrAppearInFileSearch() = isolated { store ->
        val saved = store.saveFile(
            "life/hobby.md",
            "# 爱好\n\n" + "一般记录内容。\n".repeat(30) + "深层正文关键词：手冲咖啡研磨度。\n\n$MEMORY_HISTORY_HEADING\n\n- [已更新 2026-11-22] 喜欢喝可乐（原因：偏好更新）\n",
            null,
        )

        // Active deep body text IS retrievable and searchable; history section is NOT.
        val beforeArchive = store.retrieveContext("手冲咖啡研磨度 可乐", primaryDomain = "life", allowCrossDomain = true)
        assertTrue(beforeArchive.contextText.contains("手冲咖啡研磨度"))
        assertFalse("history entry must not leak into retrieval", beforeArchive.contextText.contains("喜欢喝可乐"))

        val docsBefore = store.listFiles().map { file ->
            val path = file.str("path")
            val content = store.readFile(path).str("content")
            libraryDocument(LibrarySource(path, file.str("size").toLongOrNull() ?: 0L, content))
        }
        assertTrue("file search finds deep body keyword", todaySearchHits(emptyList(), docsBefore, "手冲咖啡研磨度", 1).isNotEmpty())
        assertTrue("file search excludes superseded history keyword", todaySearchHits(emptyList(), docsBefore, "喜欢喝可乐", 1).isEmpty())

        // Archive/delete removes it immediately from retrieval and search.
        store.deleteFile("life/hobby.md", saved.str("revision"))
        val afterArchive = store.retrieveContext("手冲咖啡研磨度", primaryDomain = "life", allowCrossDomain = true)
        assertFalse("archived file must not be recalled", afterArchive.contextText.contains("手冲咖啡研磨度"))
        val docsAfter = store.listFiles().map { file ->
            val path = file.str("path")
            val content = store.readFile(path).str("content")
            libraryDocument(LibrarySource(path, file.str("size").toLongOrNull() ?: 0L, content))
        }
        assertTrue("archived file must not appear in file search", todaySearchHits(emptyList(), docsAfter, "手冲咖啡研磨度", 1).isEmpty())
    }

    private fun isolated(action: (LocalStore) -> Unit) {
        val parent = instrumentation.targetContext.cacheDir.canonicalFile
        val key = "r3-retriever-${UUID.randomUUID()}"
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
