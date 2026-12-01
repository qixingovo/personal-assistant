package ai.pa.android.local

import android.content.Context
import android.os.Build
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class QuizQuestionType(val wire: String, val label: String) {
    SINGLE("single", "单选"),
    MULTIPLE("multiple", "多选"),
    TRUE_FALSE("true_false", "判断"),
    FILL_BLANK("fill_blank", "填空");

    companion object {
        fun fromWire(raw: String): QuizQuestionType = when (raw.trim().lowercase()) {
            "multiple", "multi", "多选", "多选题" -> MULTIPLE
            "true_false", "judge", "bool", "判断", "判断题" -> TRUE_FALSE
            "fill_blank", "blank", "fill", "填空", "填空题", "简答", "简答题" -> FILL_BLANK
            else -> SINGLE
        }
    }
}

internal data class QuizOptionItem(
    val key: String,
    val text: String,
    val nodeId: Int = -1,
    val normX: Int = -1,
    val normY: Int = -1,
    val currentlySelected: Boolean = false,
)

internal data class ExtractedQuizQuestion(
    val numberLabel: String,
    val type: QuizQuestionType,
    val stem: String,
    val options: List<QuizOptionItem> = emptyList(),
    val blankNodeIds: List<Int> = emptyList(),
    val blankCoords: List<Pair<Int, Int>> = emptyList(),
    val incompleteNeedScroll: Boolean = false,
    val hasMathOrDiagram: Boolean = false,
    val isNegativeTrap: Boolean = false,
)

internal data class ExtractedQuizPage(
    val pageLayout: String, // "single" | "list" | "none"
    val questions: List<ExtractedQuizQuestion>,
    val nextButtonText: String = "",
    val nextButtonNodeId: Int = -1,
    val confirmAnswerButtonText: String = "",
    val confirmAnswerButtonNodeId: Int = -1,
    val hasSubmitExamButton: Boolean = false,
    val submitExamButtonText: String = "",
    val submitExamButtonNodeId: Int = -1,
)

internal data class QuizSolution(
    val selectedKeys: List<String> = emptyList(),
    val selectedTexts: List<String> = emptyList(),
    val fillAnswers: List<String> = emptyList(),
    val confidence: String = "medium", // "high" | "medium" | "low"
    val reasoningSummary: String = "",
    val trapCheck: String = "",
    val needsCalculation: Boolean = false,
    val kbAligned: Boolean = false,
    val kbSource: String = "",
)

internal data class QuizSolveOutcome(
    val primary: QuizSolution,
    val secondary: QuizSolution? = null,
    val agreed: Boolean = true,
) {
    val preferredSolution: QuizSolution get() = secondary ?: primary
}

/**
 * High-accuracy Screen Control Quiz Mode:
 * 1) Dual-channel screen reading (full 500-char accessibility nodes + 1536px screenshot) with scroll stitching
 * 2) Deep reasoning (auto-routing to deepseek-reasoner on DeepSeek official API) + zero-bias second-pass verification
 * 3) Multi-tier option targeting + post-click selection verification + hard stop on exam submission & low confidence
 */
internal object PhoneQuizEngine {
    private val compactJson = Json { ignoreUnknownKeys = true }

    private val EXAM_SUBMIT_RE = Regex(
        "^(?:立即|确认|确定|现在|我要|点击)?(?:交卷|提交试卷|提交答卷|结束考试|结束测验|全部提交|提交整卷|完成并交卷|交卷并查看结果)(?:\\s*[\\(（][^()（）]{0,12}[\\)）])?$"
    )
    private val ANTI_CHEAT_RE = Regex(
        "人脸识别|活体检测|请完成安全验证|拖动滑块|图形验证码|滑动验证|安全验证"
    )
    internal val NEGATIVE_STEM_RE = Regex(
        "不正确|错误的是|不正确的是|不属于|不符合|不合理|不恰当|不包括|不能|不可|除外|有误的是|说法错误|理解错误|表述错误|并非|未体现|没有体现|选非"
    )

    fun isExamSubmitLabel(label: String): Boolean {
        val clean = label.replace(Regex("[\\s\\u200B]+"), "").trim()
        return clean.isNotEmpty() && EXAM_SUBMIT_RE.matches(clean)
    }

    fun detectAntiCheatOrCaptcha(dump: StructuredScreenDump): String? {
        for (node in dump.nodes) {
            val text = node.displayLabel()
            if (text.isBlank()) continue
            if (PhoneAgentSafety.isSensitiveBlocked(text) || ANTI_CHEAT_RE.containsMatchIn(text)) {
                return sanitizeUtf16(text, 48)
            }
        }
        return null
    }

    /** Formats the full accessibility tree without 60-char truncation so long stems/options stay intact. */
    fun formatFullScreenForQuiz(dump: StructuredScreenDump): String {
        val sorted = dump.nodes.sortedWith(compareBy<CapturedUiNode>({ it.bounds.top }, { it.bounds.left }))
        val lines = sorted.take(120).map { node ->
            val label = sanitizeUtf16(node.displayLabel(), 500)
            val flags = buildList {
                if (node.clickable) add("可点")
                if (node.editable) add("可输入")
                if (node.checked) add("已勾选")
                if (node.selected) add("已选中")
                if (node.scrollable) add("可滚动")
            }.joinToString(",")
            val idPart = if (node.viewId.isNotBlank()) " id=${node.viewId}" else ""
            val coordPart = if (node.normX in 0..1000 && node.normY in 0..1000) " (${node.normX},${node.normY})" else ""
            val box = " [${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}]"
            val flagPart = if (flags.isNotBlank()) " ($flags)" else ""
            "[${node.id}] ${node.role} \"$label\"$idPart$coordPart$box$flagPart"
        }
        return "当前应用：${dump.appName} (${dump.packageName})\n界面控件（共 ${dump.nodes.size} 项，坐标系 0..1000）：\n" +
            lines.joinToString("\n")
    }

    fun extractJsonObject(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val fenced = Regex("^```(?:json)?\\s*\\r?\\n?([\\s\\S]*?)\\r?\\n?```$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        val direct = (fenced?.groupValues?.get(1) ?: trimmed).trim()
        runCatching { compactJson.parseToJsonElement(direct) as? JsonObject }.getOrNull()?.let { return it }

        // Balance braces properly (ignoring strings) and try from the last closed object backwards.
        val candidates = ArrayList<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && start >= 0) {
                        candidates += trimmed.substring(start, i + 1)
                        start = -1
                    }
                }
            }
        }
        for (idx in candidates.indices.reversed()) {
            runCatching { compactJson.parseToJsonElement(candidates[idx]) as? JsonObject }.getOrNull()?.let { return it }
        }
        return null
    }

    fun normalizeOptionKey(raw: String): String {
        val clean = raw.trim().uppercase()
            .removePrefix("选项").removePrefix("答案")
            .trim()
        val letterMatch = Regex("^[\\(\\[（【]?([A-H])[\\.、\\)）】\\s:：]?$").matchEntire(clean)
        if (letterMatch != null) return letterMatch.groupValues[1]
        val leadingLetter = Regex("^([A-H])[\\.、\\)）】:：]\\s*.*").matchEntire(clean)
        if (leadingLetter != null) return leadingLetter.groupValues[1]
        return when {
            clean in setOf("对", "正确", "是", "TRUE", "T", "√", "YES", "Y", "A.对", "A.正确") -> "TRUE"
            clean in setOf("错", "错误", "否", "FALSE", "F", "×", "X", "NO", "N", "B.错", "B.错误") -> "FALSE"
            else -> clean
        }
    }

    fun questionFingerprint(q: ExtractedQuizQuestion): String {
        val cleanStem = q.stem
            .replace(Regex("^(?:第\\s*\\d+\\s*题|\\(?\\d{1,3}[\\.、\\)）]\\s*|【[^】]{1,10}】\\s*)+"), "")
            .replace(Regex("[\\s\\p{Punct}，。？！；：、“”‘’（）【】《》]"), "")
            .lowercase()
            .take(120)
        val cleanOpts = q.options.joinToString("|") {
            it.text.replace(Regex("[\\s\\p{Punct}，。？！；：]"), "").lowercase().take(40)
        }
        val payload = "${q.type.wire}::$cleanStem::$cleanOpts"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun parseMaxQuestionsHint(goal: String): Int? {
        val m = Regex("(?:只答|只做|做前|答前|最多答|连续答|一共答)\\s*(\\d{1,2})\\s*[道题]").find(goal)
            ?: Regex("(\\d{1,2})\\s*[道题]").find(goal)
        return m?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 50)
    }

    fun resolveReasoningConfig(config: ModelConfig): Pair<ModelConfig, Boolean> {
        val url = config.endpoint.toHttpUrlOrNull()
        val officialDeepSeek = url?.scheme == "https" && url.host == "api.deepseek.com" && url.port == 443
        return if (officialDeepSeek) config.copy(model = "deepseek-reasoner") to true else config to false
    }

    fun shouldRunSecondVerification(
        q: ExtractedQuizQuestion,
        first: QuizSolution,
        hasHighSimKbHit: Boolean = false,
    ): Boolean {
        if (hasHighSimKbHit && first.kbAligned && first.confidence == "high") return false
        if (first.confidence != "high") return true
        if (q.type == QuizQuestionType.MULTIPLE || q.type == QuizQuestionType.FILL_BLANK) return true
        if (q.isNegativeTrap || NEGATIVE_STEM_RE.containsMatchIn(q.stem)) return true
        if (q.hasMathOrDiagram || first.needsCalculation) return true
        return false
    }

    fun solutionsAgree(q: ExtractedQuizQuestion, a: QuizSolution, b: QuizSolution): Boolean {
        if (q.type == QuizQuestionType.FILL_BLANK) {
            val fa = a.fillAnswers.map(::normalizeBlankAnswer).filter { it.isNotEmpty() }
            val fb = b.fillAnswers.map(::normalizeBlankAnswer).filter { it.isNotEmpty() }
            return fa.isNotEmpty() && fa == fb
        }
        val ka = a.selectedKeys.map(::normalizeOptionKey).filter { it.isNotEmpty() }.sorted().distinct()
        val kb = b.selectedKeys.map(::normalizeOptionKey).filter { it.isNotEmpty() }.sorted().distinct()
        if (ka.isNotEmpty() && kb.isNotEmpty()) return ka == kb
        val ta = a.selectedTexts.map(::normalizeBlankAnswer).filter { it.isNotEmpty() }.sorted().distinct()
        val tb = b.selectedTexts.map(::normalizeBlankAnswer).filter { it.isNotEmpty() }.sorted().distinct()
        return ta.isNotEmpty() && ta == tb
    }

    private fun normalizeBlankAnswer(raw: String): String = raw.trim()
        .replace('，', ',').replace('（', '(').replace('）', ')').replace('：', ':')
        .replace(Regex("\\s+"), "")
        .lowercase()

    fun findBestOptionNode(
        dump: StructuredScreenDump,
        opt: QuizOptionItem,
        allOptions: List<QuizOptionItem>,
        screenHeightHint: Int = 2400,
    ): CapturedUiNode? {
        val optionPrefixes = Regex("(?:^|\\n|\\s)([A-H])[\\.、\\)）:：]")
        val candidates = dump.nodes.filter { node ->
            if (node.editable) return@filter false
            val label = node.displayLabel()
            if (label.isBlank()) return@filter false
            // Never pick an outer giant quiz-card container wrapping the whole question or multiple options.
            if (screenHeightHint > 0 && node.bounds.height() > (screenHeightHint * 0.42f)) return@filter false
            val foundKeys = optionPrefixes.findAll(label).map { it.groupValues[1].uppercase() }.distinct().toList()
            foundKeys.size < 2
        }
        if (candidates.isEmpty()) return null

        val normKey = normalizeOptionKey(opt.key)
        val cleanOptText = opt.text.replace(Regex("[\\s]+"), " ").trim()

        fun distanceScore(node: CapturedUiNode): Int {
            if (opt.normY !in 0..1000 || node.normY !in 0..1000) return 0
            return abs(node.normY - opt.normY) + abs(node.normX - opt.normX) / 4
        }

        // Tier 1: exact extracted nodeId with matching label
        candidates.firstOrNull { node ->
            node.id == opt.nodeId && (
                (normKey.isNotEmpty() && normalizeOptionKey(node.displayLabel()) == normKey) ||
                    (cleanOptText.isNotBlank() && node.displayLabel().contains(cleanOptText.take(12), ignoreCase = true))
                )
        }?.let { return it }

        // Tier 2: explicit option letter prefix match ("A.", "A、", "(A)", "A ")
        if (normKey.length == 1 && normKey[0] in 'A'..'H') {
            val prefixRe = Regex("^(?:选项)?\\s*[\\(\\[（【]?${Regex.escape(normKey)}[\\.、\\)）】\\s:：]")
            val byPrefix = candidates.filter { prefixRe.containsMatchIn(it.displayLabel().trim()) }
            if (byPrefix.isNotEmpty()) {
                return byPrefix.sortedWith(compareByDescending<CapturedUiNode> { it.clickable }.thenBy(::distanceScore)).first()
            }
        }

        // Tier 3: option body text exact / substring match (handles True/False & split badge layouts)
        val textTargets = buildList {
            if (cleanOptText.isNotBlank()) add(cleanOptText)
            if (normKey == "TRUE") addAll(listOf("正确", "对", "True", "√", "是"))
            if (normKey == "FALSE") addAll(listOf("错误", "错", "False", "×", "否"))
        }.distinct()
        for (target in textTargets) {
            val exact = candidates.filter {
                val lbl = it.displayLabel().trim()
                lbl.equals(target, ignoreCase = true) ||
                    (target.length >= 2 && lbl.replace(Regex("^[A-H][\\.、\\)）】\\s:：]+"), "").equals(target, ignoreCase = true))
            }
            if (exact.isNotEmpty()) {
                return exact.sortedWith(compareByDescending<CapturedUiNode> { it.clickable }.thenBy(::distanceScore)).first()
            }
            if (target.length >= 2) {
                val partial = candidates.filter { it.displayLabel().contains(target, ignoreCase = true) }
                    .filter { cand ->
                        // Ensure we don't pick another option whose text happens to share a prefix
                        allOptions.none { other ->
                            other.key != opt.key && other.text.length > target.length &&
                                cand.displayLabel().contains(other.text, ignoreCase = true)
                        }
                    }
                if (partial.isNotEmpty()) {
                    return partial.sortedWith(compareByDescending<CapturedUiNode> { it.clickable }.thenBy(::distanceScore)).first()
                }
            }
        }

        // Tier 4: standalone badge node ("A", "B", ...) in middle quiz region
        if (normKey.length == 1 && normKey[0] in 'A'..'H') {
            val badgeMatches = candidates.filter {
                it.normY in 100..930 && it.displayLabel().trim().equals(normKey, ignoreCase = true)
            }
            if (badgeMatches.isNotEmpty()) {
                return badgeMatches.sortedBy(::distanceScore).first()
            }
        }
        return null
    }

    internal fun parseExtractedPage(raw: String): ExtractedQuizPage {
        val obj = extractJsonObject(raw) ?: return ExtractedQuizPage("none", emptyList())
        val layout = obj.str("page_layout").lowercase().ifBlank { "none" }
        val nextObj = obj["next_button"] as? JsonObject
        val nextText = nextObj?.str("text").orEmpty().trim()
        val nextNode = nextObj?.int("node_id") ?: -1
        val confirmObj = obj["confirm_button"] as? JsonObject
        val confirmText = confirmObj?.str("text").orEmpty().trim()
        val confirmNode = confirmObj?.int("node_id") ?: -1
        val submitObj = obj["submit_exam_button"] as? JsonObject
        val submitText = submitObj?.str("text").orEmpty().trim()
        val submitNode = submitObj?.int("node_id") ?: -1
        val hasSubmit = (submitObj?.bool("visible") ?: false) || submitText.isNotBlank() || isExamSubmitLabel(nextText)

        val questions = (obj["questions"] as? JsonArray).orEmpty().mapNotNull { el ->
            val qObj = el as? JsonObject ?: return@mapNotNull null
            val stem = qObj.str("stem").trim()
            if (stem.isBlank()) return@mapNotNull null
            val type = QuizQuestionType.fromWire(qObj.str("type"))
            val options = (qObj["options"] as? JsonArray).orEmpty().mapNotNull { oEl ->
                val oObj = oEl as? JsonObject ?: return@mapNotNull null
                val key = oObj.str("key").trim().ifBlank { oObj.str("label").trim() }
                val text = oObj.str("text").trim()
                if (key.isBlank() && text.isBlank()) return@mapNotNull null
                QuizOptionItem(
                    key = normalizeOptionKey(key.ifBlank { text.take(2) }),
                    text = text.ifBlank { key },
                    nodeId = oObj.int("node_id") ?: -1,
                    normX = oObj.int("norm_x") ?: -1,
                    normY = oObj.int("norm_y") ?: -1,
                    currentlySelected = oObj.bool("selected") ?: false,
                )
            }
            val blankIds = (qObj["blank_node_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }
            val blankCoords = (qObj["blank_coords"] as? JsonArray).orEmpty().mapNotNull { cEl ->
                val arr = cEl as? JsonArray ?: return@mapNotNull null
                val x = (arr.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                val y = (arr.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
                x to y
            }
            ExtractedQuizQuestion(
                numberLabel = qObj.str("number").trim(),
                type = type,
                stem = stem,
                options = options,
                blankNodeIds = blankIds,
                blankCoords = blankCoords,
                incompleteNeedScroll = qObj.bool("incomplete_need_scroll") ?: false,
                hasMathOrDiagram = qObj.bool("has_math_or_diagram") ?: false,
                isNegativeTrap = (qObj.bool("is_negative_trap") ?: false) || NEGATIVE_STEM_RE.containsMatchIn(stem),
            )
        }
        return ExtractedQuizPage(
            pageLayout = layout,
            questions = questions,
            nextButtonText = if (isExamSubmitLabel(nextText)) "" else nextText,
            nextButtonNodeId = if (isExamSubmitLabel(nextText)) -1 else nextNode,
            confirmAnswerButtonText = if (isExamSubmitLabel(confirmText)) "" else confirmText,
            confirmAnswerButtonNodeId = if (isExamSubmitLabel(confirmText)) -1 else confirmNode,
            hasSubmitExamButton = hasSubmit,
            submitExamButtonText = submitText.ifBlank { if (isExamSubmitLabel(nextText)) nextText else "" },
            submitExamButtonNodeId = if (submitNode >= 0) submitNode else if (isExamSubmitLabel(nextText)) nextNode else -1,
        )
    }

    internal fun parseQuizSolution(raw: String): QuizSolution? {
        val obj = extractJsonObject(raw) ?: return null
        val keys = (obj["selected_keys"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotBlank() }
        val texts = (obj["selected_texts"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotBlank() }
        val fills = (obj["fill_answers"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter { it.isNotBlank() }
        if (keys.isEmpty() && texts.isEmpty() && fills.isEmpty()) return null
        val conf = obj.str("confidence").trim().lowercase().let { if (it in setOf("high", "medium", "low")) it else "medium" }
        val summary = obj.str("reasoning_summary").trim().ifBlank { obj.str("reasoning").trim() }
        return QuizSolution(
            selectedKeys = keys.map(::normalizeOptionKey),
            selectedTexts = texts,
            fillAnswers = fills,
            confidence = conf,
            reasoningSummary = sanitizeUtf16(summary, 280),
            trapCheck = sanitizeUtf16(obj.str("trap_check").trim(), 120),
            needsCalculation = obj.bool("needs_calculation") ?: false,
            kbAligned = obj.bool("kb_aligned") ?: false,
            kbSource = sanitizeUtf16(obj.str("kb_source").trim(), 80),
        )
    }

    // ---------------------------------------------------------------- Live Session Runner

    suspend fun runQuizSession(
        context: Context,
        svc: PaAccessibilityService,
        cloud: CloudModel,
        config: ModelConfig,
        goal: String,
        continuous: Boolean,
        trace: MutableList<String>,
        visionBlocked: BooleanArray,
        sessionAllowedPackages: MutableSet<String> = mutableSetOf(),
    ): String {
        val maxQuestions = if (!continuous) 1 else (parseMaxQuestionsHint(goal) ?: 40)
        val kb = DocumentKnowledgeBase(context)
        val kbScope = PhoneAgentPresetStore(context).getQuizKbScope()
        val localStore = runCatching { LocalRuntime.get(context).store }.getOrNull()
        val answeredFingerprints = LinkedHashSet<String>()
        var answeredCount = 0
        var uncertainCount = 0
        var skippedCount = 0
        var noNewQuestionScrolls = 0
        var lastScreenSig = ""

        for (round in 1..48) {
            coroutineContext.ensureActive()
            PhoneAgentBus.update { it.copy(statusText = "高清读题中…", stepProgress = "已答 $answeredCount 题") }

            val initialCapture = capturePageWithOptionalVision(svc, cloud, config, visionBlocked)
            var dump = initialCapture.first
            var screenshot = initialCapture.second
            var page = initialCapture.third

            if (dump.packageName.isNotBlank() &&
                !PhoneAgentEngine.ensureAppFenceAllows(context, dump.packageName, dump.appName, sessionAllowedPackages, trace)
            ) {
                return "安全围栏已终止答题（本轮已答 $answeredCount 题）。"
            }

            val antiCheatAlert = detectAntiCheatOrCaptcha(dump)
            if (antiCheatAlert != null) {
                val resumed = PhoneAgentEngine.pauseForManualTakeover(
                    reason = "答题安全核验",
                    detail = "检测到 $antiCheatAlert，请完成后点「▶ 继续」继续答题（当前已答 $answeredCount 题）",
                    trace = trace,
                )
                if (!resumed) {
                    return "已终止答题（本轮已答 $answeredCount 题）。"
                }
                delay(350L)
                continue
            }

            if (page.questions.isEmpty()) {
                if (answeredCount > 0 && page.hasSubmitExamButton) {
                    handleExamSubmitPause(svc, answeredCount, uncertainCount, page, trace)
                    break
                }
                val emptyMsg = if (answeredCount == 0) {
                    "当前屏幕未识别到可作答的题目（可能未打开题目页，或需要向下滚动露出题干/选项）。已答 0 题。"
                } else {
                    "本轮答题结束：共作答 $answeredCount 题（其中复核分歧/低置信人工确认 $uncertainCount 题）。"
                }
                if (answeredCount == 0) PhoneAgentBus.appendMessage("error", emptyMsg)
                trace += emptyMsg
                return emptyMsg
            }

            // Pick next unanswered visible question
            var targetQ = page.questions.firstOrNull { questionFingerprint(it) !in answeredFingerprints }
            if (targetQ == null) {
                // All visible questions on screen have been answered. Try advancing page or scrolling!
                if (!continuous || answeredCount >= maxQuestions) break
                val advanced = advanceToNextQuizPageOrScroll(svc, page, dump, answeredCount, uncertainCount, trace)
                if (!advanced.moved) {
                    if (advanced.userHandledSubmit) break
                    noNewQuestionScrolls++
                    if (noNewQuestionScrolls >= 2 || page.pageLayout != "list") break
                } else {
                    val sig = dump.toPromptText()
                    if (sig == lastScreenSig && advanced.wasScroll) {
                        noNewQuestionScrolls++
                        if (noNewQuestionScrolls >= 2) break
                    } else {
                        noNewQuestionScrolls = 0
                    }
                    lastScreenSig = sig
                }
                continue
            }
            noNewQuestionScrolls = 0

            // Scroll-stitch cut-off single question when options/stem are truncated at bottom
            if (targetQ.incompleteNeedScroll) {
                PhoneAgentBus.update { it.copy(statusText = "长题滚屏补全中…", stepProgress = "补采选项") }
                svc.performDirectionalSwipe("down", 500, 740, 500, 410, durationMs = 550L)
                delay(480L)
                val secondCapture = capturePageWithOptionalVision(svc, cloud, config, visionBlocked, priorQuestion = targetQ)
                dump = secondCapture.first
                screenshot = secondCapture.second
                val stitchedPage = secondCapture.third
                val stitchedQ = stitchedPage.questions.firstOrNull { questionFingerprint(it) !in answeredFingerprints }
                if (stitchedQ != null && (stitchedQ.options.size >= targetQ.options.size || stitchedQ.stem.length >= targetQ.stem.length)) {
                    targetQ = stitchedQ
                    page = stitchedPage
                }
            }

            val fp = questionFingerprint(targetQ)
            val kbMatch = runCatching { kb.retrieveForQuizQuestion(targetQ, kbScope, localStore) }
                .getOrDefault(QuizKbMatchResult(emptyList(), false, ""))
            PhoneAgentBus.update {
                it.copy(
                    statusText = if (kbMatch.hasHighSimilarityHit) "题库命中·对齐核验…" else "深度思考解题…",
                    stepProgress = "第 ${answeredCount + 1} 题",
                )
            }
            val outcome = solveAndVerify(cloud, config, targetQ, goal, screenshot, kbMatch)

            var chosenSolution = outcome.preferredSolution
            var skippedByUser = false
            if (!outcome.agreed || chosenSolution.confidence == "low") {
                uncertainCount++
                val conflictNote = buildConflictPrompt(targetQ, outcome)
                PhoneAgentBus.appendMessage("agent", conflictNote)
                val approved = PhoneAgentBus.awaitUserConfirmation(
                    PendingHighRiskConfirm(
                        summary = "第 ${answeredCount + 1} 题存在分歧或低置信度，推荐：${formatSolutionLabel(targetQ, chosenSolution)}。点「确认执行」按推荐选填，点「取消」跳过此题自行作答。",
                        plan = PhoneAgentActionPlan(say = conflictNote, action = "done"),
                    )
                )
                if (!approved) {
                    skippedByUser = true
                }
            }

            answeredFingerprints += fp
            if (skippedByUser) {
                skippedCount++
                PhoneAgentBus.appendMessage("step", "⏭ 已跳过第 ${answeredCount + skippedCount} 题，保留由你手动选择")
                if (!continuous) break
                continue
            }

            PhoneAgentBus.update { it.copy(statusText = "精准点选验证中…", stepProgress = "第 ${answeredCount + 1} 题") }
            val applyRes = applySolutionWithVerification(svc, dump, targetQ, chosenSolution)
            if (!applyRes.success) {
                uncertainCount++
                val warnMsg = "⚠️ 未能可靠定位或输入「${formatSolutionLabel(targetQ, chosenSolution)}」（${applyRes.detail}），已停止自动点击防误触。请在浮窗查看推荐答案后手动点选。"
                PhoneAgentBus.appendMessage("error", warnMsg)
                trace += warnMsg
                return "$warnMsg\n本轮累计已答 $answeredCount 题。"
            }

            answeredCount++
            val verifyBadge = when {
                kbMatch.hasHighSimilarityHit && chosenSolution.kbAligned && outcome.secondary == null -> {
                    val src = chosenSolution.kbSource.ifBlank {
                        kbMatch.hits.firstOrNull()?.let { "${it.sourceName}，${it.locator}" }.orEmpty()
                    }
                    if (src.isNotBlank()) "📚 题库对齐《$src》" else "📚 题库对齐"
                }
                outcome.secondary != null && outcome.agreed -> "双轮复核一致"
                outcome.secondary != null && !outcome.agreed -> "人工确认后作答"
                else -> "深度推理·高置信"
            }
            val qLabel = targetQ.numberLabel.ifBlank { "第 $answeredCount 题" }
            val cardText = buildString {
                append("✅ ").append(qLabel).append(" [").append(targetQ.type.label).append("] → ")
                append(formatSolutionLabel(targetQ, chosenSolution)).append("（").append(verifyBadge).append("）")
                if (kbMatch.hits.isNotEmpty() && !chosenSolution.kbAligned) {
                    val top = kbMatch.hits.first()
                    append("\n📖 参考《").append(top.sourceName).append("》（").append(top.locator).append("）")
                }
                if (chosenSolution.reasoningSummary.isNotBlank()) {
                    append("\n依据：").append(chosenSolution.reasoningSummary)
                }
                if (chosenSolution.trapCheck.isNotBlank()) {
                    append("\n避坑：").append(chosenSolution.trapCheck)
                }
            }
            PhoneAgentBus.appendMessage("step", cardText)
            trace += "$qLabel[${targetQ.type.label}]: ${formatSolutionLabel(targetQ, chosenSolution)} ($verifyBadge)"

            if (!continuous || answeredCount >= maxQuestions) break

            if (applyRes.autoAdvanced) {
                delay(480L)
                continue
            }

            // Re-read current screen briefly to see if confirm/next button appeared or if more unanswered list items remain
            val postDump = svc.captureStructuredScreenReliably()
            val moreVisibleListQuestions = page.pageLayout == "list" &&
                page.questions.any { questionFingerprint(it) !in answeredFingerprints }
            if (moreVisibleListQuestions) {
                delay(220L)
                continue
            }

            if (page.confirmAnswerButtonText.isNotBlank() && !isExamSubmitLabel(page.confirmAnswerButtonText)) {
                val confirmNode = postDump.nodes.firstOrNull {
                    it.id == page.confirmAnswerButtonNodeId || it.displayLabel().trim() == page.confirmAnswerButtonText
                }
                if (confirmNode != null && !isExamSubmitLabel(confirmNode.displayLabel())) {
                    svc.performNodeClickOrTap(confirmNode)
                    delay(480L)
                    continue
                }
            }

            val adv = advanceToNextQuizPageOrScroll(svc, page, postDump, answeredCount, uncertainCount, trace)
            if (!adv.moved) break
        }

        val finalReport = buildString {
            append("答题完成：本轮共作答 **$answeredCount 题**")
            if (uncertainCount > 0) append("（其中存疑/人工确认 $uncertainCount 题）")
            if (skippedCount > 0) append("，跳过 $skippedCount 题")
            append("。")
            if (!continuous) append("\n当前为「① 单题」模式，翻到下一题后点「开答」或切「↻ 连答」即可继续。")
        }
        trace += finalReport
        return finalReport
    }

    private suspend fun capturePageWithOptionalVision(
        svc: PaAccessibilityService,
        cloud: CloudModel,
        config: ModelConfig,
        visionBlocked: BooleanArray,
        priorQuestion: ExtractedQuizQuestion? = null,
    ): Triple<StructuredScreenDump, String?, ExtractedQuizPage> {
        val dump = svc.captureStructuredScreenReliably()
        val fullTree = formatFullScreenForQuiz(dump)
        val useVision = config.visionConfigured && !visionBlocked[0] && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val screenshot = if (useVision) svc.captureScreenshotDataUrl(maxSide = 1536, jpegQuality = 86) else null

        val userPrompt = buildString {
            if (priorQuestion != null) {
                append("【上屏半截题拼接】上一屏题干未完整露出选项，题干如下，请结合下方滚动后新屏幕还原完整题目与当前屏选项节点 ID：\n")
                append("题干：").append(priorQuestion.stem).append("\n\n")
            }
            append(fullTree)
        }

        val raw = if (!screenshot.isNullOrBlank()) {
            val res = runCatching {
                cloud.complete(
                    config = config.copy(model = config.visionModel),
                    messages = listOf(
                        CloudModel.Message("system", QUIZ_EXTRACT_SYSTEM),
                        CloudModel.Message("user", userPrompt, listOf(CloudModel.Image(screenshot))),
                    ),
                    jsonObject = false,
                    taskOutput = true,
                    scene = "phone_quiz_extract",
                )
            }
            if (res.isSuccess) res.getOrThrow()
            else {
                visionBlocked[0] = true
                cloud.complete(
                    config = config,
                    messages = listOf(
                        CloudModel.Message("system", QUIZ_EXTRACT_SYSTEM),
                        CloudModel.Message("user", userPrompt),
                    ),
                    jsonObject = false,
                    taskOutput = true,
                    scene = "phone_quiz_extract",
                )
            }
        } else {
            cloud.complete(
                config = config,
                messages = listOf(
                    CloudModel.Message("system", QUIZ_EXTRACT_SYSTEM),
                    CloudModel.Message("user", userPrompt),
                ),
                jsonObject = false,
                taskOutput = true,
                scene = "phone_quiz_extract",
            )
        }
        return Triple(dump, screenshot, parseExtractedPage(raw))
    }

    private suspend fun solveAndVerify(
        cloud: CloudModel,
        config: ModelConfig,
        q: ExtractedQuizQuestion,
        userHint: String,
        screenshotDataUrl: String?,
        kbMatch: QuizKbMatchResult = QuizKbMatchResult(emptyList(), false, ""),
    ): QuizSolveOutcome {
        val (reasoningConfig, isReasoner) = resolveReasoningConfig(config)
        val prompt = formatQuestionForSolver(q, userHint, kbMatch.promptSection)
        val attachShot = !isReasoner && !screenshotDataUrl.isNullOrBlank() && config.visionConfigured
        val targetPass1Config = if (attachShot) reasoningConfig.copy(model = config.visionModel) else reasoningConfig

        val pass1Raw = runCatching {
            cloud.complete(
                config = targetPass1Config,
                messages = listOf(
                    CloudModel.Message("system", QUIZ_SOLVE_PASS1_SYSTEM),
                    CloudModel.Message("user", prompt, if (attachShot) listOf(CloudModel.Image(screenshotDataUrl!!)) else emptyList()),
                ),
                jsonObject = false,
                taskOutput = true,
                extendedTaskBudget = true,
                scene = "phone_quiz_solve",
            )
        }.getOrElse { err ->
            if (isReasoner) {
                cloud.complete(
                    config = config,
                    messages = listOf(
                        CloudModel.Message("system", QUIZ_SOLVE_PASS1_SYSTEM),
                        CloudModel.Message("user", prompt),
                    ),
                    jsonObject = false,
                    taskOutput = true,
                    extendedTaskBudget = true,
                    scene = "phone_quiz_solve",
                )
            } else throw err
        }

        val pass1 = parseQuizSolution(pass1Raw) ?: QuizSolution(
            confidence = "low",
            reasoningSummary = "模型未返回可解析的标准答案格式，请人工查看：${sanitizeUtf16(pass1Raw, 120)}",
        )

        if (!shouldRunSecondVerification(q, pass1, kbMatch.hasHighSimilarityHit)) {
            return QuizSolveOutcome(primary = pass1, secondary = null, agreed = true)
        }

        PhoneAgentBus.update { it.copy(statusText = "二次独立复核…") }
        val pass2Prompt = formatQuestionForSolver(
            q,
            userHint,
            if (kbMatch.hasHighSimilarityHit) "" else kbMatch.promptSection,
        )
        val pass2Raw = runCatching {
            cloud.complete(
                config = targetPass1Config,
                messages = listOf(
                    CloudModel.Message("system", QUIZ_VERIFY_PASS2_SYSTEM),
                    CloudModel.Message("user", pass2Prompt, if (attachShot) listOf(CloudModel.Image(screenshotDataUrl!!)) else emptyList()),
                ),
                jsonObject = false,
                taskOutput = true,
                extendedTaskBudget = true,
                scene = "phone_quiz_verify",
            )
        }.getOrNull()

        val pass2 = pass2Raw?.let(::parseQuizSolution)
            ?: return QuizSolveOutcome(primary = pass1, secondary = null, agreed = pass1.confidence == "high")

        return QuizSolveOutcome(
            primary = pass1,
            secondary = pass2,
            agreed = solutionsAgree(q, pass1, pass2),
        )
    }

    private fun formatQuestionForSolver(
        q: ExtractedQuizQuestion,
        userHint: String,
        kbSection: String = "",
    ): String = buildString {
        if (userHint.isNotBlank() && !Regex("^(开始|解答|自动答题|答题)").containsMatchIn(userHint.trim())) {
            append("【用户补充学科/要求】").append(userHint.take(240)).append("\n\n")
        }
        append("【题型】").append(q.type.label)
        if (q.isNegativeTrap) append("（⚠️注意反向否定词，务必逐字核对「不正确/不属于/错误」）")
        append('\n')
        if (q.numberLabel.isNotBlank()) append("【题号】").append(q.numberLabel).append('\n')
        append("【题干】\n").append(q.stem).append("\n\n")
        if (q.options.isNotEmpty()) {
            append("【当前屏幕选项】\n")
            q.options.forEach { opt ->
                append(opt.key).append(". ").append(opt.text).append('\n')
            }
        } else if (q.type == QuizQuestionType.FILL_BLANK) {
            val blanksCount = maxOf(q.blankNodeIds.size, q.blankCoords.size, 1)
            append("【空格数量】").append(blanksCount).append(" 空\n")
        }
        if (kbSection.isNotBlank()) {
            append('\n').append(kbSection)
        }
    }

    private data class ApplyResult(val success: Boolean, val autoAdvanced: Boolean = false, val detail: String = "")

    private suspend fun applySolutionWithVerification(
        svc: PaAccessibilityService,
        initialDump: StructuredScreenDump,
        q: ExtractedQuizQuestion,
        solution: QuizSolution,
    ): ApplyResult {
        if (q.type == QuizQuestionType.FILL_BLANK) {
            return applyFillBlank(svc, initialDump, q, solution)
        }
        val targets = resolveTargetOptions(q, solution)
        if (targets.isEmpty()) return ApplyResult(false, detail = "未匹配到对应选项文本或字母")

        val screenH = svc.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        var currentDump = initialDump

        if (q.type == QuizQuestionType.MULTIPLE) {
            val wantedKeys = targets.map { normalizeOptionKey(it.key) }.toSet()
            for (opt in q.options) {
                val normKey = normalizeOptionKey(opt.key)
                val node = findBestOptionNode(currentDump, opt, q.options, screenH)
                val isCurrentlySelected = node?.let { it.checked || it.selected } ?: opt.currentlySelected
                val shouldSelect = normKey in wantedKeys
                if (shouldSelect && !isCurrentlySelected) {
                    val ok = clickOptionNode(svc, node, opt)
                    if (!ok) return ApplyResult(false, detail = "无法点击选项 ${opt.key}")
                    delay(260L)
                    currentDump = svc.captureStructuredScreenReliably()
                } else if (!shouldSelect && isCurrentlySelected && node != null) {
                    svc.performNodeClickOrTap(node)
                    delay(240L)
                    currentDump = svc.captureStructuredScreenReliably()
                }
            }
            return ApplyResult(true, autoAdvanced = false)
        }

        // Single / True-False
        val chosen = targets.first()
        val node = findBestOptionNode(currentDump, chosen, q.options, screenH)
        if (node != null && (node.checked || node.selected)) {
            return ApplyResult(true, autoAdvanced = false)
        }
        val clicked = clickOptionNode(svc, node, chosen)
        if (!clicked) return ApplyResult(false, detail = "未找到选项 ${chosen.key}")

        delay(380L)
        val afterDump = svc.captureStructuredScreenReliably()
        if (screenAutoAdvanced(initialDump, afterDump, q)) {
            return ApplyResult(true, autoAdvanced = true)
        }
        val afterNode = findBestOptionNode(afterDump, chosen, q.options, screenH)
        val selectionConfirmed = afterNode != null && (afterNode.checked || afterNode.selected)
        if (!selectionConfirmed && afterNode != null && chosen.normX in 0..1000 && chosen.normY in 0..1000) {
            // If node click landed on a non-selectable label, gently tap row coordinates once as backup.
            svc.performNormalizedTap(chosen.normX, chosen.normY)
            delay(320L)
            val thirdDump = svc.captureStructuredScreenReliably()
            if (screenAutoAdvanced(initialDump, thirdDump, q)) return ApplyResult(true, autoAdvanced = true)
        }
        return ApplyResult(true, autoAdvanced = false)
    }

    private suspend fun clickOptionNode(
        svc: PaAccessibilityService,
        node: CapturedUiNode?,
        opt: QuizOptionItem,
    ): Boolean = when {
        node != null -> svc.performNodeClickOrTap(node)
        opt.normX in 0..1000 && opt.normY in 0..1000 -> svc.performNormalizedTap(opt.normX, opt.normY)
        else -> false
    }

    private fun resolveTargetOptions(q: ExtractedQuizQuestion, solution: QuizSolution): List<QuizOptionItem> {
        val wantedKeys = solution.selectedKeys.map(::normalizeOptionKey).toSet()
        val wantedTexts = solution.selectedTexts.map(::normalizeBlankAnswer).filter { it.isNotEmpty() }
        val byKey = q.options.filter { normalizeOptionKey(it.key) in wantedKeys }
        if (byKey.isNotEmpty()) return byKey
        val byText = q.options.filter { opt ->
            val clean = normalizeBlankAnswer(opt.text)
            wantedTexts.any { it == clean || (it.length >= 2 && clean.contains(it)) }
        }
        if (byText.isNotEmpty()) return byText
        // Fallback when vision didn't put all keys into q.options array
        return solution.selectedKeys.zip(solution.selectedTexts.ifEmpty { solution.selectedKeys }).map { (k, t) ->
            QuizOptionItem(key = normalizeOptionKey(k), text = t)
        }
    }

    private fun screenAutoAdvanced(before: StructuredScreenDump, after: StructuredScreenDump, q: ExtractedQuizQuestion): Boolean {
        val keyStem = q.stem.replace(Regex("\\s+"), "").take(22)
        if (keyStem.length < 6) return false
        val beforeHas = before.nodes.any { it.displayLabel().replace(Regex("\\s+"), "").contains(keyStem) }
        val afterHas = after.nodes.any { it.displayLabel().replace(Regex("\\s+"), "").contains(keyStem) }
        return beforeHas && !afterHas
    }

    private suspend fun applyFillBlank(
        svc: PaAccessibilityService,
        initialDump: StructuredScreenDump,
        q: ExtractedQuizQuestion,
        solution: QuizSolution,
    ): ApplyResult {
        val answers = solution.fillAnswers
        if (answers.isEmpty()) return ApplyResult(false, detail = "未生成填空文本")
        var dump = initialDump
        var editables = q.blankNodeIds.mapNotNull { id -> dump.nodes.firstOrNull { it.id == id && it.editable } }
        if (editables.isEmpty()) {
            editables = dump.nodes.filter { it.editable }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        }
        if (editables.isEmpty() && q.blankCoords.isNotEmpty()) {
            val (bx, by) = q.blankCoords.first()
            svc.performNormalizedTap(bx, by)
            delay(360L)
            dump = svc.captureStructuredScreenReliably()
            editables = dump.nodes.filter { it.editable }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        }
        if (editables.isEmpty()) return ApplyResult(false, detail = "未检测到可输入填空框")
        var anyTyped = false
        for ((idx, ans) in answers.withIndex()) {
            val target = editables.getOrNull(idx) ?: break
            val (ok, _) = svc.performNodeInputDetailed(target, ans)
            if (ok) anyTyped = true
            delay(220L)
        }
        return if (anyTyped) ApplyResult(true) else ApplyResult(false, detail = "输入框文本写入失败")
    }

    private data class AdvanceOutcome(val moved: Boolean, val wasScroll: Boolean = false, val userHandledSubmit: Boolean = false)

    private suspend fun advanceToNextQuizPageOrScroll(
        svc: PaAccessibilityService,
        page: ExtractedQuizPage,
        dump: StructuredScreenDump,
        answeredCount: Int,
        uncertainCount: Int,
        trace: MutableList<String>,
    ): AdvanceOutcome {
        val nextRegex = Regex("^(?:下一题|下一道|下一题\\s*[>›»]|Next|继续答题|进入下一题)$", RegexOption.IGNORE_CASE)
        val nextCandidate = dump.nodes.firstOrNull { node ->
            !node.editable && !isExamSubmitLabel(node.displayLabel()) && (
                (page.nextButtonNodeId >= 0 && node.id == page.nextButtonNodeId) ||
                    (page.nextButtonText.isNotBlank() && node.displayLabel().trim() == page.nextButtonText) ||
                    nextRegex.matches(node.displayLabel().trim())
                )
        }
        if (nextCandidate != null) {
            svc.performNodeClickOrTap(nextCandidate)
            delay(520L)
            return AdvanceOutcome(moved = true, wasScroll = false)
        }

        if (page.hasSubmitExamButton) {
            val approved = handleExamSubmitPause(svc, answeredCount, uncertainCount, page, trace)
            return AdvanceOutcome(moved = false, userHandledSubmit = approved)
        }

        return if (page.pageLayout == "list") {
            svc.performDirectionalSwipe("down", 500, 760, 500, 350, durationMs = 600L)
            delay(500L)
            AdvanceOutcome(moved = true, wasScroll = true)
        } else {
            val beforeText = dump.toPromptText()
            svc.performDirectionalSwipe("left")
            delay(500L)
            val afterText = svc.captureStructuredScreenReliably().toPromptText()
            AdvanceOutcome(moved = afterText != beforeText, wasScroll = true)
        }
    }

    private suspend fun handleExamSubmitPause(
        svc: PaAccessibilityService,
        answeredCount: Int,
        uncertainCount: Int,
        page: ExtractedQuizPage,
        trace: MutableList<String>,
    ): Boolean {
        val btnText = page.submitExamButtonText.ifBlank { "交卷/提交试卷" }
        val msg = "已答完可见题目（共 $answeredCount 题，存疑/人工确认 $uncertainCount 题），检测到「$btnText」。" +
            "为防误交卷已自动暂停，请检查无误后点「确认执行」完成提交，或点「取消」自行核对。"
        PhoneAgentBus.appendMessage("agent", msg)
        trace += "到达终态按钮「$btnText」，暂停等待用户确认"
        val approved = PhoneAgentBus.awaitUserConfirmation(
            PendingHighRiskConfirm(
                summary = msg,
                plan = PhoneAgentActionPlan(say = msg, action = "click_text", targetText = btnText, needsConfirm = true),
            )
        )
        if (!approved) return false
        val dump = svc.captureStructuredScreenReliably()
        val submitNode = dump.nodes.firstOrNull {
            it.id == page.submitExamButtonNodeId || isExamSubmitLabel(it.displayLabel())
        }
        if (submitNode != null) svc.performNodeClickOrTap(submitNode)
        return true
    }

    private fun buildConflictPrompt(q: ExtractedQuizQuestion, outcome: QuizSolveOutcome): String = buildString {
        val num = q.numberLabel.ifBlank { "本题" }
        append("⚠️ ").append(num).append("（").append(q.type.label).append("）需要你确认：\n")
        append("题干：").append(q.stem.take(90)).append(if (q.stem.length > 90) "…" else "").append('\n')
        append("• 首轮推理：").append(formatSolutionLabel(q, outcome.primary))
        if (outcome.primary.reasoningSummary.isNotBlank()) append("（").append(outcome.primary.reasoningSummary.take(100)).append("）")
        outcome.secondary?.let { sec ->
            append("\n• 二次复核：").append(formatSolutionLabel(q, sec))
            if (sec.reasoningSummary.isNotBlank()) append("（").append(sec.reasoningSummary.take(100)).append("）")
        }
    }

    private fun formatSolutionLabel(q: ExtractedQuizQuestion, sol: QuizSolution): String {
        if (q.type == QuizQuestionType.FILL_BLANK) return sol.fillAnswers.joinToString(" | ").ifBlank { "（未出答案）" }
        val keys = sol.selectedKeys.joinToString("、")
        val texts = sol.selectedTexts.joinToString("、")
        return when {
            keys.isNotBlank() && texts.isNotBlank() && keys != texts -> "$keys（${texts.take(36)}）"
            keys.isNotBlank() -> keys
            else -> texts.ifBlank { "（未确定）" }
        }
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private const val QUIZ_EXTRACT_SYSTEM = """你是高精度移动端刷题识题器。根据提供的截屏图片（如有）和无障碍控件树，完整提取当前屏幕上可见的所有待答题目、选项、输入框以及翻页/交卷按钮。
严格只返回单个 JSON 对象（不要额外解释）：
{"page_layout":"single|list|none","questions":[{"number":"1","type":"single|multiple|true_false|fill_blank","stem":"完整题干文本（保留公式、符号、条件、图中文字与否定词，如不正确/不属于）","options":[{"key":"A","text":"完整选项内容","node_id":12,"norm_x":250,"norm_y":480,"selected":false}],"blank_node_ids":[15],"blank_coords":[[500,420]],"incomplete_need_scroll":false,"has_math_or_diagram":false,"is_negative_trap":false}],"next_button":{"text":"下一题","node_id":30},"confirm_button":{"text":"确定","node_id":28},"submit_exam_button":{"visible":false,"text":"","node_id":-1}}

识题准则：
1. 若同时有图片与控件树，题目公式、上下标、电路/几何图与图表细节必须结合图片完整转录进 stem 与 options.text。
2. 明确判断 type：含“多选/不定项”或明显复选框为 multiple；含“判断/正确/错误/对/错”两项为 true_false；含括号空格待输入为 fill_blank；其余选择为 single。
3. 每个选项的 node_id 必须填对应具体选项（优先可点节点），严禁填包含多道题或全部选项的大容器。
4. 若某道未答题的题干或下方选项被屏幕底部截断、选项数量明显少于常见 4 项（如只看到 A/B），设 incomplete_need_scroll=true。
5. 若页面出现“交卷/提交试卷/结束考试”按钮，填入 submit_exam_button，不要把它写进 next_button。"""

    private const val QUIZ_SOLVE_PASS1_SYSTEM = """你是极高准确率的各学科解题专家。根据完整题目与选项进行严谨逐步推导，特别警惕反向否定题（“不正确/不属于/错误的是”）、多选题漏选/多选以及数值计算误差。
先认真验证每个选项或空格，最后严格输出一个合法 JSON 对象：
{"selected_keys":["B"],"selected_texts":["对应选项内容"],"fill_answers":[],"confidence":"high|medium|low","reasoning_summary":"80字内清晰核心依据","trap_check":"如有反向陷阱或易混点请简短注明，否则留空","needs_calculation":false,"kb_aligned":false,"kb_source":""}

要求：
1. 判断题 key 用 TRUE 或 FALSE（同时与选项实际文字对照）；单选/多选题 key 用大写字母 A–H（多选请全部列出并按字母升序，如 ["A","C","D"]）。
2. 填空题将答案按空顺序放入 fill_answers，注意单位与格式，selected_keys 留空。
3. 若提供了【本地题库/复习资料高相似命中】：必须先把题库答案对应到【具体选项文字】，再对齐【当前屏幕选项】的实际字母（防止 A/B/C/D 被打乱！），并逐字核查数字、条件、正确/不正确问法是否被修改；仅当原题一致且选项文字明确对齐时才设 kb_aligned=true 与 kb_source="文件名，定位"。
4. 严禁盲目高置信：只要题干信息疑似不全、图像模糊、常识边界不确定或存在歧义，confidence 必须标为 medium 或 low。"""

    private const val QUIZ_VERIFY_PASS2_SYSTEM = """你是独立的答题审题与复核专家。请从零开始独立求解下面这道题，逐一检验每个选项的正误或核对每一步推导（重点排查：是否选反了“正确/不正确”、多选题是否有漏选项、单位/边界条件是否有坑）。
先独立完成验证，再严格输出单个合法 JSON 对象：
{"selected_keys":["B"],"selected_texts":["对应选项内容"],"fill_answers":[],"confidence":"high|medium|low","reasoning_summary":"80字内独立核验结论","trap_check":"审题核查结果","needs_calculation":false}"""
}
