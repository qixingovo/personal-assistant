package ai.pa.android.local

import android.content.Context
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
internal data class KbDocMeta(
    val attachmentId: String,
    val enabled: Boolean = true,
    val subject: String = "",
    val explicitOverride: Boolean = false,
    val updatedAt: String = "",
)

internal data class KbIndexedDoc(
    val asset: AttachmentAsset,
    val enabled: Boolean,
    val subject: String,
    val autoExcluded: Boolean,
)

internal data class KbSearchSnippet(
    val id: String,
    val locator: String,
    val excerpt: String,
    val score: Int,
)

internal data class KbChatRetrievalResult(
    val contextText: String,
    val hitCount: Int,
)

internal data class QuizKbHit(
    val sourceName: String,
    val locator: String,
    val snippet: String,
    val stemSimilarity: Double,
    val score: Int,
    val isHighSimilarityQuestion: Boolean,
)

internal data class QuizKbMatchResult(
    val hits: List<QuizKbHit>,
    val hasHighSimilarityHit: Boolean,
    val promptSection: String,
)

internal object DocumentKbBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.value = _version.value + 1L
    }
}

/**
 * Local full-text document & question-bank knowledge base:
 * - Reuses extracted.json from AttachmentStore + active learning notes without altering LocalStore backup snapshots.
 * - Excludes auto-filled "-已填写.*" copies by default unless explicitly enabled by the user.
 * - Serves 0-token retrieval for Quiz Mode option-text alignment, on-demand main chat Q&A, and Global Search.
 */
internal class DocumentKnowledgeBase(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val attachmentStore = AttachmentStore(appContext)
    private val metaRoot = File(appContext.filesDir, "document-kb")
    private val metaFile = File(metaRoot, "kb_meta.json")

    // ---------------------------------------------------------------- Management

    fun listIndexedDocs(): List<KbIndexedDoc> {
        val metaMap = loadMetaMap()
        return attachmentStore.list()
            .filter { !it.isImage && !it.isScannedPdf && it.usable && it.charCount > 0 }
            .map { asset ->
                val meta = metaMap[asset.id]
                val autoExcluded = isAutoExcludedFormCopy(asset.name)
                val enabled = if (meta?.explicitOverride == true) meta.enabled else !autoExcluded
                KbIndexedDoc(
                    asset = asset,
                    enabled = enabled,
                    subject = meta?.subject.orEmpty(),
                    autoExcluded = autoExcluded,
                )
            }
    }

    fun setDocEnabled(attachmentId: String, enabled: Boolean) {
        updateMeta(attachmentId) { prev ->
            (prev ?: KbDocMeta(attachmentId)).copy(
                enabled = enabled,
                explicitOverride = true,
                updatedAt = Instant.now().toString(),
            )
        }
        DocumentKbBus.notifyChanged()
    }

    fun setDocSubject(attachmentId: String, subject: String) {
        val clean = subject.trim().take(24)
        updateMeta(attachmentId) { prev ->
            val current = prev ?: KbDocMeta(
                attachmentId = attachmentId,
                enabled = !isAutoExcludedFormCopy(runCatching { attachmentStore.get(attachmentId).name }.getOrDefault("")),
            )
            current.copy(subject = clean, updatedAt = Instant.now().toString())
        }
        DocumentKbBus.notifyChanged()
    }

    fun deleteMetaAndEvictCache(attachmentId: String) {
        synchronized(metaLock) {
            val map = loadMetaMapLocked()
            if (map.remove(attachmentId) != null) saveMetaMapLocked(map)
        }
        sectionCache.keys.toList().filter { it.startsWith("$attachmentId:") }.forEach { sectionCache.remove(it) }
        DocumentKbBus.notifyChanged()
    }

    fun availableSubjects(): List<String> = listIndexedDocs()
        .filter { it.enabled && it.subject.isNotBlank() }
        .map { it.subject }
        .distinct()
        .sorted()

    // ---------------------------------------------------------------- 1. Quiz Question-Bank Alignment

    fun retrieveForQuizQuestion(
        q: ExtractedQuizQuestion,
        scope: String,
        localStore: LocalStore?,
    ): QuizKbMatchResult {
        val cleanScope = scope.trim()
        if (cleanScope == QUIZ_SCOPE_OFF) return QuizKbMatchResult(emptyList(), false, "")
        val docs = listIndexedDocs().filter { doc ->
            doc.enabled && (cleanScope.isBlank() || doc.subject.equals(cleanScope, ignoreCase = true) || doc.asset.name.contains(cleanScope, ignoreCase = true))
        }
        val stemClean = normalizeForGrams(stripQuestionPrefix(q.stem))
        val stemGrams = charGrams(stemClean)
        val stemTerms = LocalRetriever.extractQueryTerms(q.stem)
        val optionTerms = q.options.map { normalizeForGrams(it.text) }.filter { it.length >= 2 }

        val candidates = ArrayList<QuizKbHit>()

        docs.forEach { doc ->
            val sections = cachedSections(doc.asset)
            sections.forEach { sec ->
                splitIntoQuestionChunks(sec.text).forEach { chunk ->
                    evaluateQuizChunk(doc.asset.name, sec.locator, chunk, stemClean, stemGrams, stemTerms, optionTerms)?.let { candidates += it }
                }
            }
        }

        if (localStore != null) {
            runCatching { localStore.listFiles() }.getOrNull().orEmpty().forEach { row ->
                val path = (row["path"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
                if (!path.startsWith("learning/") || path == "learning/index.md") return@forEach
                val active = runCatching { stripMemoryHistory((localStore.readFile(path)["content"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()).trim() }.getOrDefault("")
                if (active.isBlank()) return@forEach
                if (cleanScope.isNotBlank() && !path.contains(cleanScope, ignoreCase = true) && !active.contains(cleanScope, ignoreCase = true)) {
                    return@forEach
                }
                splitIntoQuestionChunks(active).forEach { chunk ->
                    evaluateQuizChunk(path.substringAfterLast('/'), "学习笔记", chunk, stemClean, stemGrams, stemTerms, optionTerms)?.let { candidates += it }
                }
            }
        }

        val ranked = candidates
            .sortedWith(compareByDescending<QuizKbHit> { it.isHighSimilarityQuestion }.thenByDescending { it.stemSimilarity }.thenByDescending { it.score })
            .distinctBy { "${it.sourceName}::${it.snippet.take(80)}" }
            .take(3)
        if (ranked.isEmpty()) return QuizKbMatchResult(emptyList(), false, "")

        val hasHigh = ranked.any { it.isHighSimilarityQuestion }
        val promptSection = buildString {
            if (hasHigh) {
                append("【本地题库/复习资料高相似命中（务必执行选项文字对齐与改题核验）】\n")
                append("⚠️ 防翻车铁律：\n")
                append("1. 线上题目常打乱 A/B/C/D 选项顺序！若下方题库给出原答案字母（如 B），严禁直接照抄字母，必须找出原题该答案对应的【具体选项文字】，再对齐当前屏幕选项的实际字母！\n")
                append("2. 逐字核查当前屏幕题干与题库原题是否改了数字、条件，或把「正确」改成了「不正确/错误」；若有改动，必须按当前屏幕题干重新推理！\n")
                append("3. 仅当题干条件与正反问法完全一致且选项文字明确对应时，在输出 JSON 中设置 \"kb_aligned\":true 及 \"kb_source\":\"文件名，定位\"。\n\n")
            } else {
                append("【本地课件/复习资料相关知识点参考（纯只读资料）】\n")
            }
            ranked.forEach { hit ->
                append("### 来源：《").append(hit.sourceName).append("》（").append(hit.locator)
                append("，匹配度 ").append((hit.stemSimilarity * 100).toInt().coerceIn(0, 100)).append("%）\n")
                append(hit.snippet.take(900)).append("\n\n")
            }
        }.trim()

        return QuizKbMatchResult(ranked, hasHigh, promptSection)
    }

    private fun evaluateQuizChunk(
        sourceName: String,
        locator: String,
        chunk: String,
        stemClean: String,
        stemGrams: Set<String>,
        stemTerms: List<String>,
        optionTexts: List<String>,
    ): QuizKbHit? {
        val chunkClean = normalizeForGrams(chunk)
        if (chunkClean.isEmpty()) return null
        val matchedGrams = if (stemGrams.isNotEmpty()) stemGrams.count { it in chunkClean } else 0
        val gramRecall = if (stemGrams.isNotEmpty()) matchedGrams.toDouble() / stemGrams.size else 0.0

        val lower = chunk.lowercase()
        val matchedTerms = stemTerms.count { it in lower }
        val optOverlap = optionTexts.count { it in chunkClean }

        val containsFullStem = stemClean.length >= 6 && chunkClean.contains(stemClean.take(28))
        val isHigh = containsFullStem ||
            (stemGrams.size >= 4 && gramRecall >= 0.60) ||
            (stemGrams.size >= 3 && gramRecall >= 0.45 && optOverlap >= 2)
        val score = (gramRecall * 100).toInt() + matchedTerms * 5 + optOverlap * 8

        if (!isHigh && gramRecall < 0.32 && (matchedTerms < 2 || score < 24)) return null
        return QuizKbHit(
            sourceName = sourceName,
            locator = locator,
            snippet = chunk.trim(),
            stemSimilarity = if (containsFullStem) maxOf(gramRecall, 0.95) else gramRecall,
            score = score,
            isHighSimilarityQuestion = isHigh,
        )
    }

    // ---------------------------------------------------------------- 2. On-Demand Main Chat Cross-Doc Retrieval

    fun retrieveForChat(
        query: String,
        localStore: LocalStore?,
        maxChars: Int = 5200,
    ): KbChatRetrievalResult {
        val clean = query.trim()
        if (clean.length < 4 || CHITCHAT_RE.matches(clean)) return KbChatRetrievalResult("", 0)

        val docs = listIndexedDocs().filter { it.enabled }
        if (docs.isEmpty()) return KbChatRetrievalResult("", 0)

        val explicitCue = EXPLICIT_DOC_CUE_RE.containsMatchIn(clean)
        val terms = LocalRetriever.extractQueryTerms(clean)
        if (terms.isEmpty() && !explicitCue) return KbChatRetrievalResult("", 0)

        val queryLower = clean.lowercase()
        data class SecHit(val doc: KbIndexedDoc, val section: AttachmentSection, val score: Int, val matchedTerms: List<String>)

        val scored = ArrayList<SecHit>()
        docs.forEach { doc ->
            val nameLower = doc.asset.name.lowercase()
            val nameBase = nameLower.substringBeforeLast('.')
            val subjectLower = doc.subject.lowercase()
            val nameBonus = if (
                (nameBase.length >= 2 && queryLower.contains(nameBase)) ||
                (subjectLower.length >= 2 && queryLower.contains(subjectLower)) ||
                terms.any { it.length >= 2 && nameBase.contains(it) }
            ) 10 else 0

            val sections = cachedSections(doc.asset)
            sections.forEach { sec ->
                val bodyLower = sec.text.lowercase()
                var score = nameBonus
                val matched = ArrayList<String>()
                for (t in terms) {
                    if (t in bodyLower) {
                        matched += t
                        score += when {
                            t.length >= 4 -> 8
                            t.length == 3 -> 5
                            else -> 3
                        }
                    }
                }
                if (matched.size >= 2) score += matched.size * 2
                val qualified = if (explicitCue) (score >= 6 && (matched.isNotEmpty() || nameBonus > 0))
                else ((score >= 15 && matched.size >= 2) || score >= 20)
                if (qualified) {
                    scored += SecHit(doc, sec, score, matched)
                }
            }
        }

        if (scored.isEmpty()) return KbChatRetrievalResult("", 0)
        val sorted = scored.sortedWith(compareByDescending<SecHit> { it.score }.thenBy { it.doc.asset.name })

        // Pick up to 6 diverse sections (max 2 per doc unless only 1 doc matched)
        val distinctDocCount = sorted.map { it.doc.asset.id }.distinct().size
        val perDocCap = if (distinctDocCount <= 1) 4 else 2
        val perDocCounts = HashMap<String, Int>()
        val selected = ArrayList<SecHit>()
        for (hit in sorted) {
            if (selected.size >= 6) break
            val cur = perDocCounts[hit.doc.asset.id] ?: 0
            if (cur >= perDocCap) continue
            selected += hit
            perDocCounts[hit.doc.asset.id] = cur + 1
        }

        val out = StringBuilder()
        var remaining = maxChars
        selected.forEach { hit ->
            if (remaining < 80) return@forEach
            val header = "【${hit.doc.asset.name}，${hit.section.locator}】\n"
            val budget = (minOf(remaining, 1800) - header.length - 2).coerceAtLeast(60)
            val excerpt = selectExcerpt(hit.section.text, hit.matchedTerms, budget)
            val block = "$header$excerpt\n\n"
            if (block.length <= remaining) {
                out.append(block)
                remaining -= block.length
            }
        }
        return KbChatRetrievalResult(out.toString().trim(), selected.size)
    }

    // ---------------------------------------------------------------- 3. Global Search Full-Text

    fun searchFilesFullText(
        query: String,
        assistantFiles: List<AssistantFileRecord>,
        libraryDocs: List<LibraryDocument>,
    ): Map<String, KbSearchSnippet> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyMap()
        val terms = LocalRetriever.extractQueryTerms(needle)
        val out = LinkedHashMap<String, KbSearchSnippet>()

        // 3.1 All readable AttachmentAssets
        attachmentStore.list()
            .filter { !it.isImage && !it.isScannedPdf && it.usable && it.charCount > 0 }
            .forEach { asset ->
                var best: KbSearchSnippet? = null
                cachedSections(asset).forEach { sec ->
                    val hit = scoreTextForSearch("att:${asset.id}", sec.locator, sec.text, needle, terms)
                    if (hit != null && (best == null || hit.score > best!!.score)) best = hit
                }
                best?.let { out[it.id] = it }
            }

        // 3.2 Previewable AssistantFiles (bounded <= 8 MB)
        assistantFiles
            .filter { it.sizeBytes in 1L..(8L * 1024 * 1024) && AssistantFilesManager.isPreviewableText(it.name, it.mimeType) }
            .forEach { rec ->
                val text = AssistantFilesManager.readTextPreview(rec, appContext).orEmpty()
                if (text.isNotBlank()) {
                    scoreTextForSearch("af:${rec.name}", "助理文件", text, needle, terms)?.let { out[it.id] = it }
                }
            }

        // 3.3 Library Markdown Documents (searchableText + summary)
        libraryDocs.forEach { doc ->
            val hay = doc.searchableText.ifBlank { doc.summary }
            if (hay.isNotBlank()) {
                scoreTextForSearch("doc:${doc.path}", doc.path, hay, needle, terms)?.let { out[it.id] = it }
            }
        }

        return out
    }

    /** Direct local search used inside the Knowledge Base management screen. */
    fun searchKbDocs(query: String): Map<String, KbSearchSnippet> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyMap()
        val terms = LocalRetriever.extractQueryTerms(needle)
        val out = LinkedHashMap<String, KbSearchSnippet>()
        listIndexedDocs().forEach { doc ->
            var best: KbSearchSnippet? = null
            cachedSections(doc.asset).forEach { sec ->
                val hit = scoreTextForSearch(doc.asset.id, sec.locator, sec.text, needle, terms)
                if (hit != null && (best == null || hit.score > best!!.score)) best = hit
            }
            best?.let { out[doc.asset.id] = it }
        }
        return out
    }

    private fun scoreTextForSearch(
        id: String,
        locator: String,
        text: String,
        needle: String,
        terms: List<String>,
    ): KbSearchSnippet? {
        if (text.contains(needle, ignoreCase = true)) {
            return KbSearchSnippet(id = id, locator = locator, excerpt = todaySearchExcerpt(text, needle), score = 100 + needle.length)
        }
        if (terms.size < 2) return null
        val lower = text.lowercase()
        val matched = terms.filter { it in lower }
        if (matched.size < 2 && matched.size < (terms.size * 0.6f)) return null
        val primaryTerm = matched.maxByOrNull { it.length } ?: needle
        return KbSearchSnippet(
            id = id,
            locator = locator,
            excerpt = todaySearchExcerpt(text, primaryTerm),
            score = matched.sumOf { it.length * 4 } + matched.size * 6,
        )
    }

    // ---------------------------------------------------------------- Helpers & Caching

    private fun cachedSections(asset: AttachmentAsset): List<AttachmentSection> {
        val key = "${asset.id}:${asset.sha256}"
        sectionCache[key]?.let { return it }
        val loaded = runCatching { attachmentStore.sections(asset) }.getOrDefault(emptyList())
        if (sectionCache.size >= 80) sectionCache.clear()
        sectionCache[key] = loaded
        return loaded
    }

    private fun selectExcerpt(text: String, matchedTerms: List<String>, budget: Int): String {
        if (text.length <= budget) return text.trim()
        val lower = text.lowercase()
        val pos = matchedTerms.mapNotNull { t -> lower.indexOf(t).takeIf { it >= 0 } }.minOrNull() ?: 0
        val start = (pos - budget / 4).coerceAtLeast(0)
        val end = (start + budget).coerceAtMost(text.length)
        return ((if (start > 0) "…" else "") + text.substring(start, end).trim() + (if (end < text.length) "\n…（节选）" else "")).take(budget)
    }

    private fun loadMetaMap(): MutableMap<String, KbDocMeta> = synchronized(metaLock) { loadMetaMapLocked() }

    private fun updateMeta(attachmentId: String, transform: (KbDocMeta?) -> KbDocMeta) {
        synchronized(metaLock) {
            val map = loadMetaMapLocked()
            map[attachmentId] = transform(map[attachmentId])
            saveMetaMapLocked(map)
        }
    }

    private fun loadMetaMapLocked(): MutableMap<String, KbDocMeta> {
        if (!metaFile.isFile) return LinkedHashMap()
        val list = runCatching { jsonCodec.decodeFromString<List<KbDocMeta>>(metaFile.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        return list.associateByTo(LinkedHashMap()) { it.attachmentId }
    }

    private fun saveMetaMapLocked(map: Map<String, KbDocMeta>) {
        if (!metaRoot.mkdirs() && !metaRoot.isDirectory) return
        val tmp = File(metaRoot, ".kb_meta.tmp")
        runCatching {
            tmp.writeText(jsonCodec.encodeToString(map.values.toList()), Charsets.UTF_8)
            if (!tmp.renameTo(metaFile)) {
                metaFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    companion object {
        const val QUIZ_SCOPE_ALL = ""
        const val QUIZ_SCOPE_OFF = "__off__"

        private val metaLock = Any()
        private val jsonCodec = Json { ignoreUnknownKeys = true; prettyPrint = false }
        private val sectionCache = ConcurrentHashMap<String, List<AttachmentSection>>()

        private val CHITCHAT_RE = Regex("^(?:你好|你好呀|嗨|hi|hello|在吗|早安|晚安|谢谢|感谢|哈哈|好的|明白|收到|嗯嗯|ok)[。！!~～\\s]*$", RegexOption.IGNORE_CASE)
        private val EXPLICIT_DOC_CUE_RE = Regex("题库|课件|讲义|复习资料|资料库|文档里|材料里|附件里|上传过|导入的|PPT|PDF|Excel|Word|表格里", RegexOption.IGNORE_CASE)
        private val Q_BOUNDARY_RE = Regex("(?m)^(?=\\s*(?:第\\s*\\d+\\s*题|\\(?\\d{1,3}[\\.、\\)）]\\s*\\S|【[单多判填简]选题?】))")

        fun isAutoExcludedFormCopy(fileName: String): Boolean =
            Regex("-已填写\\.[a-z0-9]+$", RegexOption.IGNORE_CASE).containsMatchIn(fileName.trim())

        internal fun stripQuestionPrefix(raw: String): String =
            raw.replace(Regex("^(?:第\\s*\\d+\\s*题|\\(?\\d{1,3}[\\.、\\)）]\\s*|【[^】]{1,10}】\\s*)+"), "").trim()

        internal fun normalizeForGrams(raw: String): String =
            raw.lowercase().replace(Regex("[\\s\\p{Punct}，。？！；：、“”‘’（）【】《》_—–-]"), "")

        internal fun charGrams(clean: String): Set<String> {
            if (clean.length <= 2) return if (clean.isEmpty()) emptySet() else setOf(clean)
            val grams = LinkedHashSet<String>()
            for (i in 0..(clean.length - 2)) grams += clean.substring(i, i + 2)
            for (i in 0..(clean.length - 3)) grams += clean.substring(i, i + 3)
            return grams.take(80).toSet()
        }

        /** Keeps each question's stem + options + trailing answer/explanation together inside <= 650-char chunks. */
        internal fun splitIntoQuestionChunks(text: String): List<String> {
            val clean = text.trim()
            if (clean.isEmpty()) return emptyList()
            if (clean.length <= 650) return listOf(clean)
            val byQuestions = Q_BOUNDARY_RE.split(clean).map { it.trim() }.filter { it.isNotEmpty() }
            val result = ArrayList<String>()
            val pieces = if (byQuestions.size >= 2) byQuestions else listOf(clean)
            pieces.forEach { block ->
                if (block.length <= 650) {
                    result += block
                } else {
                    var start = 0
                    while (start < block.length) {
                        val end = (start + 600).coerceAtMost(block.length)
                        result += block.substring(start, end)
                        if (end >= block.length) break
                        start += 420
                    }
                }
            }
            return result
        }
    }
}
