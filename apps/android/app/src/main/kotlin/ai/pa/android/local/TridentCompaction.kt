package ai.pa.android.local

/**
 * Trident 三阶确定性上下文压缩（Android 本地引擎版）：
 * 1. Supersede：对较早轮次中重复/高度相似的检索或冗余输出进行精简占位；
 * 2. Collapse：折叠超出预算的早期单条长消息（保留首尾核心语义）；
 * 3. Budget + 成对边界保护：按 token 估算上限裁剪早期历史，确保不从半轮问答中间截断，
 *    且始终保留最近 [keepRecentMessages] 条完整对话消息。
 */
internal object TridentCompaction {
    data class Stats(
        val originalCount: Int,
        val compactedCount: Int,
        val droppedCount: Int,
        val supersededCount: Int,
        val collapsedCount: Int,
        val estimatedTokensBefore: Int,
        val estimatedTokensAfter: Int,
    )

    private const val DEFAULT_TOKEN_BUDGET = 14_000
    private const val DEFAULT_KEEP_RECENT = 6
    private const val DEFAULT_MAX_MSG_CHARS = 1_400
    private const val CHARS_PER_TOKEN = 4

    fun estimateTokens(msg: CloudModel.Message): Int {
        val textLen = msg.content.length + msg.images.sumOf { 256 }
        return ((16 + textLen) / CHARS_PER_TOKEN).coerceAtLeast(1)
    }

    fun compact(
        history: List<CloudModel.Message>,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET,
        keepRecentMessages: Int = DEFAULT_KEEP_RECENT,
        maxOldMessageChars: Int = DEFAULT_MAX_MSG_CHARS,
    ): Pair<List<CloudModel.Message>, Stats> {
        if (history.isEmpty()) {
            return history to Stats(0, 0, 0, 0, 0, 0, 0)
        }
        val tokensBefore = history.sumOf(::estimateTokens)
        val working = history.toMutableList()
        val safeTailStart = findSafeBoundary(working, (working.size - keepRecentMessages).coerceAtLeast(0))

        var superseded = 0
        var collapsed = 0

        // Stage 1: Supersede — 同一方向（如联网检索正文/附件重复段落）在保护尾部前被覆盖
        val seenSignatures = mutableSetOf<String>()
        for (i in (safeTailStart - 1) downTo 0) {
            val m = working[i]
            val sig = "${m.role}:${m.content.take(80).trim()}"
            if (m.content.length > 260 && !seenSignatures.add(sig)) {
                working[i] = m.copy(content = "[较早的同类重复上下文已压缩归档]")
                superseded += 1
            }
        }

        // Stage 2: Collapse — 折叠过长的历史单条消息（保留首尾）
        for (i in 0 until safeTailStart) {
            val m = working[i]
            if (m.content.length > maxOldMessageChars) {
                val head = (maxOldMessageChars * 0.6).toInt().coerceAtLeast(120)
                val tail = (maxOldMessageChars * 0.25).toInt().coerceAtLeast(60)
                val omitted = m.content.length - head - tail
                if (omitted > 0) {
                    val collapsedText = "${m.content.take(head)}\n... [已折叠 $omitted 字符] ...\n${m.content.takeLast(tail)}"
                    working[i] = m.copy(content = collapsedText)
                    collapsed += 1
                }
            }
        }

        // Stage 3: Budget + 安全边界裁剪（绝不以裸 assistant 结尾丢失对应 user 提问）
        var dropped = 0
        var result: List<CloudModel.Message> = working
        if (result.sumOf(::estimateTokens) > tokenBudget && result.size > 2) {
            var cut = findSafeBoundary(result, (result.size - keepRecentMessages).coerceAtLeast(1))
            while (cut < result.size - 2 && result.drop(cut).sumOf(::estimateTokens) > tokenBudget) {
                val nextCut = findSafeBoundary(result, cut + 1)
                if (nextCut <= cut) break
                cut = nextCut
            }
            if (cut > 0 && cut < result.size) {
                val droppedSlice = result.take(cut)
                dropped = droppedSlice.size
                val topics = droppedSlice
                    .filter { it.role == "user" }
                    .takeLast(3)
                    .map { it.content.replace(Regex("\\s+"), " ").take(48) }
                val summary = buildString {
                    append("[历史对话压缩摘要] 已归档更早的 ").append(dropped).append(" 条历史消息。")
                    if (topics.isNotEmpty()) {
                        append("\n近期话题摘录：").append(topics.joinToString(" | "))
                    }
                }
                result = listOf(CloudModel.Message("user", summary)) + result.drop(cut)
            }
        }

        val tokensAfter = result.sumOf(::estimateTokens)
        return result to Stats(
            originalCount = history.size,
            compactedCount = result.size,
            droppedCount = dropped,
            supersededCount = superseded,
            collapsedCount = collapsed,
            estimatedTokensBefore = tokensBefore,
            estimatedTokensAfter = tokensAfter,
        )
    }

    private fun findSafeBoundary(messages: List<CloudModel.Message>, desiredStart: Int): Int {
        var idx = desiredStart.coerceIn(0, messages.size)
        // 若边界刚好切在 assistant 回复上，向前退一位把对应的 user 提问一并保留
        if (idx > 0 && idx < messages.size && messages[idx].role == "assistant") {
            idx -= 1
        }
        return idx
    }
}
