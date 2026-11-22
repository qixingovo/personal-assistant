package ai.pa.android.local

/**
 * R3.4 / R3.5 / R3.7: Deterministic, zero-cost, explainable local Markdown retrieval.
 *
 * Guarantees:
 * - Operates strictly on active personal Markdown documents (deleted/archived files are absent).
 * - Always strips the "## 已更新 / 历史记录" section before scoring and injecting context, so
 *   superseded/expired facts never leak back into model prompts as current truth.
 * - Never reads diary files (life/diary/), index files, chat history, task private events,
 *   state.json, or credentials.
 * - Single-domain mode (allowCrossDomain = false) preserves strict task domain isolation.
 * - Main-chat mode (allowCrossDomain = true) prioritizes primaryDomain and admits high-scoring
 *   cross-domain snippets under a bounded budget with transparent hit metadata.
 */
internal object LocalRetriever {
    data class Document(val path: String, val content: String)
    data class Hit(
        val path: String,
        val domain: String,
        val score: Int,
        val matchedTerms: List<String>,
        val crossDomain: Boolean,
        val excerpt: String,
    )
    data class Result(val contextText: String, val hits: List<Hit>)

    private val allowedDomains = setOf("learning", "life", "projects")
    private val stopWords = setOf(
        "请问", "帮我", "一下", "什么", "怎么", "如何", "可以", "这个", "那个", "现在", "今天", "明天",
        "昨天", "我们", "你们", "他们", "自己", "已经", "还是", "或者", "因为", "所以", "如果", "需要",
        "关于", "记住", "记下", "记录", "保存", "待办", "任务", "提醒", "资料", "文档", "内容",
        "the", "and", "for", "with", "that", "this", "from", "have", "what", "when", "where", "how",
    )

    fun extractQueryTerms(query: String): List<String> {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return emptyList()
        val terms = LinkedHashSet<String>()
        // ASCII / Latin / number tokens (length >= 2)
        Regex("[a-z0-9][a-z0-9_+.-]{1,31}").findAll(normalized).forEach { match ->
            val token = match.value.trim('.', '-', '_')
            if (token.length >= 2 && token !in stopWords) terms += token
        }
        // CJK contiguous runs -> full run (up to 8 chars) + 2-grams (+ 3-grams for precision)
        Regex("[\\u4E00-\\u9FFF]{2,}").findAll(normalized).forEach { match ->
            val run = match.value
            if (run.length <= 8 && run !in stopWords) terms += run
            if (run.length >= 2) {
                for (i in 0..(run.length - 2)) {
                    val bi = run.substring(i, i + 2)
                    if (bi !in stopWords) terms += bi
                }
            }
            if (run.length >= 3) {
                for (i in 0..(run.length - 3)) {
                    val tri = run.substring(i, i + 3)
                    if (tri !in stopWords) terms += tri
                }
            }
        }
        return terms.take(40)
    }

    fun retrieve(
        documents: List<Document>,
        query: String,
        primaryDomain: String,
        allowCrossDomain: Boolean,
        maxChars: Int = 6000,
        maxPrimaryDocs: Int = 4,
        maxCrossDomainDocs: Int = 2,
        crossDomainBudget: Int = 2200,
    ): Result {
        require(primaryDomain in allowedDomains) { "Invalid context domain: $primaryDomain" }
        val eligible = documents.mapNotNull { doc ->
            val path = doc.path
            val domain = path.substringBefore('/', "")
            if (domain !in allowedDomains) return@mapNotNull null
            if (path.endsWith("/index.md") || path.startsWith("life/diary/")) return@mapNotNull null
            if (!allowCrossDomain && domain != primaryDomain) return@mapNotNull null
            val active = stripMemoryHistory(doc.content).trim()
            if (active.isEmpty()) return@mapNotNull null
            Triple(path, domain, active)
        }.sortedBy { it.first }

        if (eligible.isEmpty() || maxChars <= 0) return Result("", emptyList())

        val terms = extractQueryTerms(query)
        val scored = eligible.map { (path, domain, active) ->
            scoreDocument(path, domain, active, terms, primaryDomain)
        }

        val primaryScored = scored.filter { !it.crossDomain }
            .sortedWith(compareByDescending<ScoredDoc> { it.score }.thenBy { it.path })
        val crossScored = if (allowCrossDomain && terms.isNotEmpty()) {
            scored.filter { it.crossDomain && it.score >= CROSS_DOMAIN_MIN_SCORE }
                .sortedWith(compareByDescending<ScoredDoc> { it.score }.thenBy { it.path })
                .take(maxCrossDomainDocs)
        } else {
            emptyList()
        }

        val chosenPrimary = if (terms.isNotEmpty() && primaryScored.any { it.score > 0 }) {
            val positive = primaryScored.filter { it.score > 0 }.take(maxPrimaryDocs)
            if (positive.size < 2) {
                (positive + primaryScored.filter { it.score == 0 }.take(2 - positive.size)).distinctBy { it.path }
            } else {
                positive
            }
        } else {
            primaryScored.take(3)
        }

        val hits = mutableListOf<Hit>()
        var remaining = maxChars
        val out = StringBuilder()

        fun appendDoc(item: ScoredDoc, cap: Int) {
            if (remaining <= 0 || cap <= 0) return
            val header = if (item.crossDomain) "## ${item.path}（跨领域参考：${domainLabel(item.domain)}）\n" else "## ${item.path}\n"
            val bodyBudget = (minOf(remaining, cap) - header.length - 1).coerceAtLeast(0)
            if (bodyBudget < 40) return
            val excerpt = selectExcerpt(item.activeContent, item.matchedTerms, bodyBudget)
            val block = "$header$excerpt\n"
            val part = block.take(remaining)
            out.append(part)
            remaining -= part.length
            hits += Hit(item.path, item.domain, item.score, item.matchedTerms, item.crossDomain, excerpt)
        }

        val primaryReserve = if (crossScored.isNotEmpty()) (maxChars - minOf(crossDomainBudget, maxChars / 2)).coerceAtLeast(1800) else maxChars
        var primaryUsed = 0
        for (doc in chosenPrimary) {
            val leftForPrimary = (primaryReserve - primaryUsed).coerceAtLeast(0)
            if (leftForPrimary < 80) break
            val beforeLen = out.length
            appendDoc(doc, minOf(leftForPrimary, 2600))
            primaryUsed += (out.length - beforeLen)
        }

        var crossUsed = 0
        for (doc in crossScored) {
            val leftForCross = minOf(remaining, (crossDomainBudget - crossUsed).coerceAtLeast(0))
            if (leftForCross < 80) break
            val beforeLen = out.length
            appendDoc(doc, minOf(leftForCross, 1200))
            crossUsed += (out.length - beforeLen)
        }

        return Result(out.toString(), hits)
    }

    private data class ScoredDoc(
        val path: String,
        val domain: String,
        val activeContent: String,
        val score: Int,
        val matchedTerms: List<String>,
        val crossDomain: Boolean,
    )

    private const val CROSS_DOMAIN_MIN_SCORE = 8

    private fun scoreDocument(
        path: String,
        domain: String,
        activeContent: String,
        terms: List<String>,
        primaryDomain: String,
    ): ScoredDoc {
        if (terms.isEmpty()) {
            return ScoredDoc(path, domain, activeContent, 0, emptyList(), domain != primaryDomain)
        }
        val pathLower = path.lowercase()
        val bodyLower = activeContent.lowercase()
        var score = 0
        val matched = mutableListOf<String>()
        for (term in terms) {
            var termScore = 0
            if (pathLower.contains(term)) {
                termScore += if (term.length >= 3) 10 else 6
            }
            val occurrences = countOccurrences(bodyLower, term, limit = 5)
            if (occurrences > 0) {
                val baseWeight = when {
                    term.length >= 4 -> 7
                    term.length == 3 -> 5
                    else -> 3
                }
                termScore += baseWeight + (occurrences - 1) * 2
            }
            if (termScore > 0) {
                score += termScore
                matched += term
            }
        }
        // Distinct term coverage bonus for multi-keyword relevance.
        if (matched.size >= 2) score += matched.size * 2
        return ScoredDoc(path, domain, activeContent, score, matched.distinct().take(8), domain != primaryDomain)
    }

    private fun countOccurrences(haystack: String, needle: String, limit: Int): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0 && count < limit) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun selectExcerpt(content: String, matchedTerms: List<String>, budget: Int): String {
        if (content.length <= budget) return content
        if (matchedTerms.isEmpty()) return content.take(budget)
        val lower = content.lowercase()
        val firstHit = matchedTerms.mapNotNull { term ->
            lower.indexOf(term).takeIf { it >= 0 }
        }.minOrNull() ?: 0
        val suffix = "\n…（已按相关性节选）"
        val windowBudget = (budget - suffix.length).coerceAtLeast(40)
        val start = (firstHit - windowBudget / 4).coerceAtLeast(0)
        val end = (start + windowBudget).coerceAtMost(content.length)
        val prefix = if (start > 0) "…" else ""
        return (prefix + content.substring(start, end).trim() + suffix).take(budget)
    }

    private fun domainLabel(domain: String): String = when (domain) {
        "learning" -> "学习领域"
        "projects" -> "项目领域"
        else -> "生活领域"
    }
}
