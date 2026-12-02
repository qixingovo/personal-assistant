package ai.pa.android.local

import android.content.Context
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal class MemoryHygienePrefs(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getThresholdDays(): Int {
        val raw = prefs.getInt(KEY_THRESHOLD_DAYS, DEFAULT_THRESHOLD_DAYS)
        return when {
            raw <= 7 -> 7
            raw <= 14 -> 14
            else -> 30
        }
    }

    fun setThresholdDays(days: Int) {
        val clean = when {
            days <= 7 -> 7
            days <= 14 -> 14
            else -> 30
        }
        prefs.edit().putInt(KEY_THRESHOLD_DAYS, clean).apply()
    }

    fun ignoredIds(): Set<String> =
        prefs.getStringSet(KEY_IGNORED_IDS, emptySet())?.toSet().orEmpty()

    fun ignore(id: String) {
        val clean = id.trim()
        if (clean.isBlank()) return
        val next = ignoredIds().toMutableSet().apply { add(clean) }
        prefs.edit().putStringSet(KEY_IGNORED_IDS, next).apply()
    }

    fun clearIgnored() {
        prefs.edit().remove(KEY_IGNORED_IDS).apply()
    }

    companion object {
        private const val PREFS_NAME = "memory_hygiene_v1"
        private const val KEY_THRESHOLD_DAYS = "expiry_threshold_days"
        private const val KEY_IGNORED_IDS = "ignored_ids"
        const val DEFAULT_THRESHOLD_DAYS = 14
    }
}

internal enum class MemoryHygieneKind(val label: String) {
    EXPIRED_TEMPORARY("超期临时记忆"),
    SIMILAR_DUPLICATE("高度相似重复"),
    POTENTIAL_CONFLICT("潜在冲突记忆"),
}

internal data class MemoryHygieneItem(
    val id: String,
    val kind: MemoryHygieneKind,
    val path: String,
    val text: String,
    val cleanText: String,
    val createdAt: String,
    val ageDays: Long?,
    val reason: String,
    val counterpartPath: String = "",
    val counterpartText: String = "",
    val counterpartCleanText: String = "",
    val counterpartCreatedAt: String = "",
    val similarityScore: Double = 0.0,
)

internal data class MemoryHygieneReport(
    val thresholdDays: Int,
    val expiredTemporary: List<MemoryHygieneItem>,
    val duplicates: List<MemoryHygieneItem>,
    val conflicts: List<MemoryHygieneItem>,
) {
    val totalCount: Int get() = expiredTemporary.size + duplicates.size + conflicts.size
    val allItems: List<MemoryHygieneItem> get() = expiredTemporary + duplicates + conflicts
}

internal object MemoryHygieneEngine {
    private val TEMPORARY_HINT_RE = Regex(
        "最近|这周|本周|这几天|这阵子|目前暂时|暂时|临时|出差|考试期间|这学期|这个月|本月|这周末|近期",
    )

    // Check negative polarity BEFORE positive so "不喜欢" is never misclassified as "喜欢".
    private val NEGATIVE_POLARITY_RE = Regex(
        "(?:不喜欢|不爱吃|不爱喝|讨厌|不吃|不喝|戒掉|戒了|戒|忌口|过敏|不再|放弃|不想|不打算|很少喝|很少吃)\\s*([^，,。；;！？!?\\s]{1,16})",
    )
    private val POSITIVE_POLARITY_RE = Regex(
        "(?:喜欢|爱吃|爱喝|偏好|常喝|常吃|习惯|坚持|热衷|爱上|打算|准备坚持)\\s*([^，,。；;！？!?\\s]{1,16})",
    )

    private data class ParsedMemoryEntry(
        val id: String,
        val path: String,
        val text: String,
        val cleanText: String,
        val norm: String,
        val category: String,
        val createdAt: String,
        val instant: Instant?,
        val ageDays: Long?,
        val index: Int,
    )

    fun parseIsoInstant(raw: String): Instant? {
        val clean = raw.trim()
        if (clean.isBlank()) return null
        return runCatching { Instant.parse(clean) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(clean).toInstant() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(clean).atZone(ZoneId.systemDefault()).toInstant() }.getOrNull()
            ?: runCatching { LocalDate.parse(clean.take(10)).atStartOfDay(ZoneId.systemDefault()).toInstant() }.getOrNull()
    }

    fun normalizeForSimilarity(raw: String): String {
        val clean = LibraryPresentation.cleanMemoryText(raw)
            .replace(Regex("^(?:用户|本人|我|目前|现在|平时|一般)\\s*"), "")
            .replace(Regex("[\\s\\p{Punct}，。？！；：、“”‘’（）【】《》·…—~～]+"), "")
            .lowercase()
        return clean
    }

    fun bigramSimilarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0
        val setA = HashSet<String>(a.length)
        for (i in 0 until a.length - 1) setA += a.substring(i, i + 2)
        val setB = HashSet<String>(b.length)
        for (i in 0 until b.length - 1) setB += b.substring(i, i + 2)
        var intersection = 0
        for (g in setA) if (g in setB) intersection++
        val union = setA.size + setB.size - intersection
        val jaccard = if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        return if (shorter.length >= 6 && longer.contains(shorter) && (shorter.length.toDouble() / longer.length.toDouble()) >= 0.62) {
            maxOf(jaccard, 0.85)
        } else {
            jaccard
        }
    }

    fun extractPolarityTopic(cleanText: String): Pair<Int, String>? {
        val negMatch = NEGATIVE_POLARITY_RE.find(cleanText)
        val posMatch = if (negMatch == null) POSITIVE_POLARITY_RE.find(cleanText) else null
        val (polarity, rawTopic) = when {
            negMatch != null -> -1 to negMatch.groupValues[1]
            posMatch != null -> 1 to posMatch.groupValues[1]
            else -> return null
        }
        val normalized = rawTopic.trim()
            .replace(Regex("^(?:喝点|吃点|吃|喝|用|做|看|去|学|玩)"), "")
            .replace(Regex("(?:了|的|吧|呀|啊)+$"), "")
            .trim()
            .lowercase()
        return if (normalized.length >= 2) polarity to normalized else null
    }

    fun audit(
        activeMemories: List<JsonObject>,
        thresholdDays: Int = MemoryHygienePrefs.DEFAULT_THRESHOLD_DAYS,
        now: Instant = Instant.now(),
        ignoredIds: Set<String> = emptySet(),
    ): MemoryHygieneReport {
        val cleanThreshold = when {
            thresholdDays <= 7 -> 7
            thresholdDays <= 14 -> 14
            else -> 30
        }
        val entries = activeMemories.mapIndexedNotNull { idx, obj ->
            val path = obj.str("path")
            val text = obj.str("text")
            if (path.isBlank() || text.isBlank()) return@mapIndexedNotNull null
            val clean = LibraryPresentation.cleanMemoryText(text)
            val norm = normalizeForSimilarity(text)
            val createdAt = obj.str("created_at")
            val instant = parseIsoInstant(createdAt)
            val ageDays = instant?.let { ChronoUnit.DAYS.between(it, now).coerceAtLeast(0L) }
            ParsedMemoryEntry(
                id = obj.str("id").ifBlank { "$path::$idx::$norm" },
                path = path,
                text = text,
                cleanText = clean,
                norm = norm,
                category = obj.str("memory_category"),
                createdAt = createdAt,
                instant = instant,
                ageDays = ageDays,
                index = idx,
            )
        }

        // 1. Expired temporary memories
        val expiredList = mutableListOf<MemoryHygieneItem>()
        for (e in entries) {
            val isTemp = e.category == MemoryCategory.TEMPORARY.code || TEMPORARY_HINT_RE.containsMatchIn(e.cleanText)
            val age = e.ageDays
            if (isTemp && age != null && age >= cleanThreshold.toLong()) {
                val itemId = "exp::${e.path}::${e.norm}"
                if (itemId !in ignoredIds) {
                    expiredList += MemoryHygieneItem(
                        id = itemId,
                        kind = MemoryHygieneKind.EXPIRED_TEMPORARY,
                        path = e.path,
                        text = e.text,
                        cleanText = e.cleanText,
                        createdAt = e.createdAt,
                        ageDays = age,
                        reason = "临时上下文记忆已满 $age 天（超过 ${cleanThreshold} 天阈值）",
                    )
                }
            }
        }

        // 2. Intra-file & cross-file near-duplicate memories
        val duplicateList = mutableListOf<MemoryHygieneItem>()
        val flaggedRedundantKeys = HashSet<String>()
        for (i in entries.indices) {
            val a = entries[i]
            if (a.norm.length < 4) continue
            for (j in (i + 1) until entries.size) {
                val b = entries[j]
                if (b.norm.length < 4) continue
                val sim = bigramSimilarity(a.norm, b.norm)
                if (sim >= 0.68) {
                    val (keep, redundant) = pickKeepAndRedundant(a, b)
                    val dedupKey = "${redundant.path}::${redundant.norm}"
                    if (!flaggedRedundantKeys.add(dedupKey)) continue
                    val itemId = "dup::$dedupKey"
                    if (itemId !in ignoredIds) {
                        val scopeHint = if (keep.path == redundant.path) "同文件相似重复" else "跨文件高度相似重复"
                        val pct = (sim * 100.0).toInt().coerceIn(68, 100)
                        duplicateList += MemoryHygieneItem(
                            id = itemId,
                            kind = MemoryHygieneKind.SIMILAR_DUPLICATE,
                            path = redundant.path,
                            text = redundant.text,
                            cleanText = redundant.cleanText,
                            createdAt = redundant.createdAt,
                            ageDays = redundant.ageDays,
                            reason = "$scopeHint（相似度 ${pct}%），建议保留对照条目并移出本条",
                            counterpartPath = keep.path,
                            counterpartText = keep.text,
                            counterpartCleanText = keep.cleanText,
                            counterpartCreatedAt = keep.createdAt,
                            similarityScore = sim,
                        )
                    }
                }
            }
        }

        // 3. Opposite-polarity conflicts on matching topics
        val conflictList = mutableListOf<MemoryHygieneItem>()
        val seenConflictPairs = HashSet<String>()
        val polarities = entries.map { e -> e to extractPolarityTopic(e.cleanText) }
        for (i in polarities.indices) {
            val (a, polTopicA) = polarities[i]
            if (polTopicA == null) continue
            val (polA, topicA) = polTopicA
            for (j in (i + 1) until polarities.size) {
                val (b, polTopicB) = polarities[j]
                if (polTopicB == null) continue
                val (polB, topicB) = polTopicB
                if (polA == polB) continue
                val topicMatch = topicA == topicB ||
                    (topicA.length >= 2 && topicB.length >= 2 && (topicA.contains(topicB) || topicB.contains(topicA))) ||
                    bigramSimilarity(topicA, topicB) >= 0.65
                if (!topicMatch) continue

                val (older, newer) = pickRedundantFirst(a, b)
                val pairKey = "${older.path}::${older.norm}::${newer.norm}"
                if (!seenConflictPairs.add(pairKey)) continue
                val itemId = "conf::$pairKey"
                if (itemId !in ignoredIds) {
                    val sameTopic = if (topicA.length <= topicB.length) topicA else topicB
                    conflictList += MemoryHygieneItem(
                        id = itemId,
                        kind = MemoryHygieneKind.POTENTIAL_CONFLICT,
                        path = older.path,
                        text = older.text,
                        cleanText = older.cleanText,
                        createdAt = older.createdAt,
                        ageDays = older.ageDays,
                        reason = "关于「$sameTopic」的两条记录立场相反，建议核对后保留最新结论",
                        counterpartPath = newer.path,
                        counterpartText = newer.text,
                        counterpartCleanText = newer.cleanText,
                        counterpartCreatedAt = newer.createdAt,
                    )
                }
            }
        }

        return MemoryHygieneReport(
            thresholdDays = cleanThreshold,
            expiredTemporary = expiredList,
            duplicates = duplicateList,
            conflicts = conflictList,
        )
    }

    private fun pickKeepAndRedundant(a: ParsedMemoryEntry, b: ParsedMemoryEntry): Pair<ParsedMemoryEntry, ParsedMemoryEntry> {
        val ta = a.instant?.toEpochMilli() ?: Long.MIN_VALUE
        val tb = b.instant?.toEpochMilli() ?: Long.MIN_VALUE
        return when {
            ta > tb -> a to b
            tb > ta -> b to a
            b.cleanText.length > a.cleanText.length -> b to a
            else -> a to b
        }
    }

    private fun pickRedundantFirst(a: ParsedMemoryEntry, b: ParsedMemoryEntry): Pair<ParsedMemoryEntry, ParsedMemoryEntry> {
        val ta = a.instant?.toEpochMilli() ?: Long.MIN_VALUE
        val tb = b.instant?.toEpochMilli() ?: Long.MIN_VALUE
        return when {
            ta < tb -> a to b
            tb < ta -> b to a
            else -> a to b
        }
    }
}
