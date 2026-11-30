package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.File

/** Synthetic local fixtures only: verifies KB auto-indexing, exclusion rules, quiz option-text alignment & global search. */
@Suppress("DEPRECATION")
class DocumentKnowledgeBaseTest : InstrumentationTestCase() {

    fun testAutoIndexesDocumentsButExcludesFilledFormCopiesAndPersistsOverrides() {
        isolated { context, root ->
            val attachments = AttachmentStore(context)
            val bank = attachments.importFile(
                File(root, "计网复习题库.txt").apply { writeText("TCP 建立连接需要三次握手。", Charsets.UTF_8) },
                "计网复习题库.txt",
                "text/plain",
            )
            val filledForm = attachments.importFile(
                File(root, "申请表-已填写.txt").apply { writeText("姓名：合成姓名\n学号：20260001", Charsets.UTF_8) },
                "申请表-已填写.txt",
                "text/plain",
            )
            val kb = DocumentKnowledgeBase(context)
            val list = kb.listIndexedDocs()
            val bankDoc = list.single { it.asset.id == bank.id }
            val formDoc = list.single { it.asset.id == filledForm.id }
            assertTrue(bankDoc.enabled)
            assertFalse(bankDoc.autoExcluded)
            assertFalse(formDoc.enabled)
            assertTrue(formDoc.autoExcluded)

            kb.setDocSubject(bank.id, "计网")
            kb.setDocEnabled(filledForm.id, true)
            val reloaded = DocumentKnowledgeBase(context).listIndexedDocs()
            assertEquals("计网", reloaded.single { it.asset.id == bank.id }.subject)
            assertTrue(reloaded.single { it.asset.id == filledForm.id }.enabled)

            // Sidecar metadata must never disturb blank LocalStore snapshot checks.
            assertTrue(LocalStore(context).backupTargetSnapshot().blank)
        }
    }

    fun testQuizQuestionBankRetrievalFindsShuffledOptionQuestionAndFiltersBySubject() {
        isolated { context, root ->
            val attachments = AttachmentStore(context)
            val netBank = attachments.importFile(
                File(root, "net_bank.txt").apply {
                    writeText(
                        """
                        1. TCP 建立连接需要几次握手？
                        A. 二次
                        B. 三次
                        C. 四次
                        D. 一次
                        答案：B
                        解析：SYN -> SYN+ACK -> ACK 共三次握手。

                        2. HTTP 默认端口号是多少？
                        A. 80
                        B. 443
                        答案：A
                        """.trimIndent(),
                        Charsets.UTF_8,
                    )
                },
                "net_bank.txt",
                "text/plain",
            )
            val politicsBank = attachments.importFile(
                File(root, "politics.txt").apply {
                    writeText("1. 实践是检验真理的唯一标准。\n答案：TRUE", Charsets.UTF_8)
                },
                "politics.txt",
                "text/plain",
            )
            val kb = DocumentKnowledgeBase(context)
            kb.setDocSubject(netBank.id, "计网")
            kb.setDocSubject(politicsBank.id, "马原")

            // Screen question with shuffled options!
            val screenQuestion = ExtractedQuizQuestion(
                numberLabel = "5",
                type = QuizQuestionType.SINGLE,
                stem = "TCP 建立连接需要几次握手？",
                options = listOf(
                    QuizOptionItem("A", "四次"),
                    QuizOptionItem("B", "一次"),
                    QuizOptionItem("C", "二次"),
                    QuizOptionItem("D", "三次"),
                ),
            )
            val netHit = kb.retrieveForQuizQuestion(screenQuestion, scope = "计网", localStore = null)
            assertTrue(netHit.hasHighSimilarityHit)
            assertTrue(netHit.hits.first().snippet.contains("答案：B"))
            assertTrue(netHit.hits.first().snippet.contains("三次"))
            assertTrue(netHit.promptSection.contains("严禁直接照抄字母"))

            val wrongSubjectHit = kb.retrieveForQuizQuestion(screenQuestion, scope = "马原", localStore = null)
            assertFalse(wrongSubjectHit.hasHighSimilarityHit)
            assertTrue(wrongSubjectHit.hits.isEmpty())

            val offHit = kb.retrieveForQuizQuestion(screenQuestion, scope = DocumentKnowledgeBase.QUIZ_SCOPE_OFF, localStore = null)
            assertTrue(offHit.hits.isEmpty())
        }
    }

    fun testSecondPassSkippedOnlyWhenHighSimKbAlignedWithHighConfidence() {
        val multiQ = ExtractedQuizQuestion("3", QuizQuestionType.MULTIPLE, "以下属于 TCP 拥塞控制阶段的是？")
        val aligned = QuizSolution(
            selectedKeys = listOf("A", "C"),
            confidence = "high",
            kbAligned = true,
            kbSource = "net_bank.txt，第 1–10 行",
        )
        assertFalse(PhoneQuizEngine.shouldRunSecondVerification(multiQ, aligned, hasHighSimKbHit = true))
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(multiQ, aligned.copy(kbAligned = false), hasHighSimKbHit = true))
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(multiQ, aligned.copy(confidence = "medium"), hasHighSimKbHit = true))
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(multiQ, aligned, hasHighSimKbHit = false))
    }

    fun testChatOnDemandRetrievalSkipsChitchatAndAdmitsRelevantMultiDocHits() {
        isolated { context, root ->
            val attachments = AttachmentStore(context)
            attachments.importFile(
                File(root, "os_notes.txt").apply {
                    writeText("发生死锁的四个必要条件：互斥条件、请求与保持条件、不可剥夺条件、循环等待条件。", Charsets.UTF_8)
                },
                "操作系统复习提纲.txt",
                "text/plain",
            )
            val kb = DocumentKnowledgeBase(context)
            val chitchat = kb.retrieveForChat("你好呀", null)
            assertEquals(0, chitchat.hitCount)
            assertEquals("", chitchat.contextText)

            val hit = kb.retrieveForChat("死锁的四个必要条件是什么", null)
            assertTrue(hit.hitCount >= 1)
            assertTrue(hit.contextText.contains("操作系统复习提纲.txt"))
            assertTrue(hit.contextText.contains("循环等待条件"))
        }
    }

    fun testGlobalSearchFindsDocumentByBodyTextWithLocatorSnippet() {
        isolated { context, root ->
            val attachments = AttachmentStore(context)
            val lecture = attachments.importFile(
                File(root, "lecture01.txt").apply {
                    writeText("第三章进程同步\n银行家算法用于避免系统进入不安全状态和死锁。", Charsets.UTF_8)
                },
                "lecture01.txt",
                "text/plain",
            )
            val kb = DocumentKnowledgeBase(context)
            val snippets = kb.searchFilesFullText("银行家算法", emptyList(), emptyList())
            assertTrue(snippets.containsKey("att:${lecture.id}"))

            val results = todaySearchCollectFiles(
                events = emptyList(),
                assistantFiles = emptyList(),
                documents = emptyList(),
                agentName = "个人助理",
                senderFilter = SearchSenderFilter.ALL,
                query = "银行家算法",
                kbAssets = kb.listIndexedDocs().map { it.asset },
                fullTextSnippets = snippets,
            )
            assertEquals(1, results.size)
            assertEquals("lecture01.txt", results.single().name)
            assertTrue(results.single().matchSnippet.contains("银行家算法"))
            assertTrue(results.single().matchLocator.contains("第"))
        }
    }

    private fun isolated(action: (Context, File) -> Unit) {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "doc-kb-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = real.getSharedPreferences("${root.name}-$name", mode)
        }
        action(context, root)
    }
}
