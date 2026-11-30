package ai.pa.android.local

import android.graphics.Rect
import android.test.InstrumentationTestCase

/** Synthetic local fixtures only: tests PhoneQuizEngine parsing, verification triggers, node matching & guards. */
@Suppress("DEPRECATION")
class PhoneQuizEngineTest : InstrumentationTestCase() {

    fun testExtractJsonObjectHandlesReasonerProseAndFencedJson() {
        val fenced = "```json\n{\"selected_keys\":[\"B\"],\"confidence\":\"high\",\"reasoning_summary\":\"ok\"}\n```"
        assertEquals("high", PhoneQuizEngine.extractJsonObject(fenced)?.get("confidence")?.toString()?.trim('"'))

        val proseWrapped = """
            Let me analyze carefully: {step 1: x = {1, 2}}. Note that string "}" inside quotes shouldn't break.
            {"selected_keys":["C"],"selected_texts":["O(n log n)"],"confidence":"high","reasoning_summary":"归并排序"}
        """.trimIndent()
        val parsed = PhoneQuizEngine.parseQuizSolution(proseWrapped)
        assertNotNull(parsed)
        assertEquals(listOf("C"), parsed!!.selectedKeys)
        assertEquals(listOf("O(n log n)"), parsed.selectedTexts)
        assertEquals("high", parsed.confidence)
    }

    fun testSecondPassVerificationTriggersAndAgreementLogic() {
        val singleHigh = ExtractedQuizQuestion("1", QuizQuestionType.SINGLE, "下列时间复杂度最小的是？")
        val solHigh = QuizSolution(selectedKeys = listOf("A"), confidence = "high")
        assertFalse(PhoneQuizEngine.shouldRunSecondVerification(singleHigh, solHigh))

        val negativeSingle = ExtractedQuizQuestion("2", QuizQuestionType.SINGLE, "以下关于 HTTP 的说法不正确的是？")
        assertTrue(negativeSingle.isNegativeTrap || PhoneQuizEngine.NEGATIVE_STEM_RE.containsMatchIn(negativeSingle.stem))
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(negativeSingle, solHigh))

        val multipleQ = ExtractedQuizQuestion("3", QuizQuestionType.MULTIPLE, "以下属于面向对象特征的是？")
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(multipleQ, solHigh))

        val fillQ = ExtractedQuizQuestion("4", QuizQuestionType.FILL_BLANK, "TCP 三次握手第 ____ 次携带 ACK。")
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(fillQ, QuizSolution(fillAnswers = listOf("2"), confidence = "high")))

        val mediumSol = solHigh.copy(confidence = "medium")
        assertTrue(PhoneQuizEngine.shouldRunSecondVerification(singleHigh, mediumSol))

        // Agreement normalization
        assertTrue(
            PhoneQuizEngine.solutionsAgree(
                multipleQ,
                QuizSolution(selectedKeys = listOf("c", "A")),
                QuizSolution(selectedKeys = listOf("A.", "C")),
            )
        )
        assertFalse(
            PhoneQuizEngine.solutionsAgree(
                multipleQ,
                QuizSolution(selectedKeys = listOf("A", "B")),
                QuizSolution(selectedKeys = listOf("A", "C")),
            )
        )
        val tfQ = ExtractedQuizQuestion("5", QuizQuestionType.TRUE_FALSE, "栈是先进后出的数据结构。")
        assertTrue(
            PhoneQuizEngine.solutionsAgree(
                tfQ,
                QuizSolution(selectedKeys = listOf("正确")),
                QuizSolution(selectedKeys = listOf("对")),
            )
        )
    }

    fun testOptionNodeMatcherSelectsExactOptionAndRejectsFullScreenContainer() {
        val container = CapturedUiNode(
            id = 1, role = "文本",
            text = "A. O(1)\nB. O(log n)\nC. O(n)\nD. O(n^2)",
            desc = "", clickable = true, editable = false,
            bounds = Rect(0, 100, 1080, 1800), normX = 500, normY = 500,
        )
        val optA = CapturedUiNode(2, "可点项", "A. O(1)", "", true, false, Rect(40, 600, 1040, 720), normX = 500, normY = 300)
        val optB = CapturedUiNode(3, "可点项", "B. O(log n)", "", true, false, Rect(40, 740, 1040, 860), normX = 500, normY = 360)
        val optC = CapturedUiNode(4, "可点项", "C. O(n)", "", true, false, Rect(40, 880, 1040, 1000), normX = 500, normY = 420)
        val optD = CapturedUiNode(5, "可点项", "D. O(n^2)", "", true, false, Rect(40, 1020, 1040, 1140), normX = 500, normY = 480)
        val dump = StructuredScreenDump("com.test.quiz", "测试刷题", listOf(container, optA, optB, optC, optD))

        val options = listOf(
            QuizOptionItem("A", "O(1)", nodeId = 2, normX = 500, normY = 300),
            QuizOptionItem("B", "O(log n)", nodeId = 999, normX = 500, normY = 360),
            QuizOptionItem("C", "O(n)", nodeId = 999, normX = 500, normY = 420),
            QuizOptionItem("D", "O(n^2)", nodeId = 999, normX = 500, normY = 480),
        )
        val matchedB = PhoneQuizEngine.findBestOptionNode(dump, options[1], options, screenHeightHint = 2400)
        assertNotNull(matchedB)
        assertEquals(3, matchedB!!.id)

        val matchedC = PhoneQuizEngine.findBestOptionNode(dump, options[2], options, screenHeightHint = 2400)
        assertNotNull(matchedC)
        assertEquals(4, matchedC!!.id)
    }

    fun testExamSubmitGuardDistinguishesNextQuestionFromSubmitPaper() {
        assertTrue(PhoneQuizEngine.isExamSubmitLabel("交卷"))
        assertTrue(PhoneQuizEngine.isExamSubmitLabel("提交试卷"))
        assertTrue(PhoneQuizEngine.isExamSubmitLabel("确认交卷"))
        assertTrue(PhoneQuizEngine.isExamSubmitLabel("结束考试"))
        assertFalse(PhoneQuizEngine.isExamSubmitLabel("下一题"))
        assertFalse(PhoneQuizEngine.isExamSubmitLabel("下一道"))
        assertFalse(PhoneQuizEngine.isExamSubmitLabel("确定"))
        assertFalse(PhoneQuizEngine.isExamSubmitLabel("提交本题"))
    }

    fun testQuestionFingerprintDeduplicatesAcrossScrollPositions() {
        val opts = listOf(QuizOptionItem("A", "北京"), QuizOptionItem("B", "上海"))
        val q1 = ExtractedQuizQuestion("1", QuizQuestionType.SINGLE, "1. 中国的首都是哪里？", opts)
        val q2 = ExtractedQuizQuestion("第1题", QuizQuestionType.SINGLE, "【单选题】中国的首都是哪里?", opts)
        assertEquals(PhoneQuizEngine.questionFingerprint(q1), PhoneQuizEngine.questionFingerprint(q2))
    }

    fun testQuizModeEnumPresetAndContinuousPreferenceRoundTrip() {
        assertEquals(PhoneAgentMode.QUIZ, PhoneAgentMode.fromCode("quiz"))
        val preset = PhoneAgentPresetStore.BUILT_IN_PRESETS.firstOrNull { it.id == "builtin_auto_quiz" }
        assertNotNull(preset)
        assertEquals(PhoneAgentMode.QUIZ, preset!!.mode)

        val store = PhoneAgentPresetStore(instrumentation.targetContext)
        store.setQuizContinuous(false)
        assertFalse(store.isQuizContinuous())
        store.setQuizContinuous(true)
        assertTrue(store.isQuizContinuous())
    }
}
