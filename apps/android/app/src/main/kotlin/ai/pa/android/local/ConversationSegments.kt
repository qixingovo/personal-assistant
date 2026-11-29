package ai.pa.android.local

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal const val AUTO_SEGMENT_GAP_MS: Long = 60L * 60L * 1000L

internal data class SegmentMemoryCandidate(
    val id: String,
    val path: String,
    val content: String,
    val category: String,
    val reason: String = "",
)

internal data class SegmentBoundaryRecord(
    val afterEventId: String,
    val createdAt: String,
    val manual: Boolean,
    val bridged: Boolean = false,
    val autoBridged: Boolean = false,
    val distillStatus: String = "none", // none | running | ready | confirmed | dismissed
    val candidates: List<SegmentMemoryCandidate> = emptyList(),
    val topicSummary: String = "",
)

internal data class EpisodicSegmentEntry(
    val afterEventId: String,
    val startAt: String,
    val endAt: String,
    val topic: String,
    val keywords: List<String>,
    val digest: String,
)

internal object ConversationSegmentBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.value = _version.value + 1L
    }
}

/**
 * Sidecar persistence strictly isolated from personal/, assistant-state/, and assistant-archive/
 * so LocalStore schema validation and blank-restore detection remain unaffected.
 */
internal class ConversationSegmentStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "conversation-segments")
    private val file = File(dir, "segments.json")
    private val lock = locks.getOrPut(file.canonicalPath) { Any() }

    private data class StoreData(
        val boundaries: LinkedHashMap<String, SegmentBoundaryRecord> = linkedMapOf(),
        val episodic: LinkedHashMap<String, EpisodicSegmentEntry> = linkedMapOf(),
        val evaluatedDistills: LinkedHashSet<String> = linkedSetOf(),
    )

    fun boundariesMap(): Map<String, SegmentBoundaryRecord> = synchronized(lock) {
        LinkedHashMap(readLocked().boundaries)
    }

    fun listEpisodic(): List<EpisodicSegmentEntry> = synchronized(lock) {
        readLocked().episodic.values.toList()
    }

    fun isDistillEvaluated(afterEventId: String): Boolean = synchronized(lock) {
        afterEventId in readLocked().evaluatedDistills
    }

    fun markDistillEvaluated(afterEventId: String) = synchronized(lock) {
        if (afterEventId.isBlank()) return@synchronized
        val data = readLocked()
        if (data.evaluatedDistills.add(afterEventId)) {
            writeLocked(data)
        }
    }

    fun upsertBoundary(record: SegmentBoundaryRecord) = synchronized(lock) {
        if (record.afterEventId.isBlank()) return@synchronized
        val data = readLocked()
        data.boundaries[record.afterEventId] = record
        writeLocked(data)
    }

    fun setBridged(afterEventId: String, bridged: Boolean, fallbackRecord: SegmentBoundaryRecord? = null) = synchronized(lock) {
        if (afterEventId.isBlank()) return@synchronized
        val data = readLocked()
        val existing = data.boundaries[afterEventId] ?: fallbackRecord ?: SegmentBoundaryRecord(
            afterEventId = afterEventId,
            createdAt = Instant.now().toString(),
            manual = false,
        )
        data.boundaries[afterEventId] = existing.copy(bridged = bridged, autoBridged = false)
        writeLocked(data)
    }

    fun upsertEpisodicAll(entries: List<EpisodicSegmentEntry>) = synchronized(lock) {
        if (entries.isEmpty()) return@synchronized
        val data = readLocked()
        var changed = false
        for (entry in entries) {
            if (entry.afterEventId.isNotBlank() && data.episodic[entry.afterEventId] != entry) {
                data.episodic[entry.afterEventId] = entry
                changed = true
            }
        }
        // Keep the latest 160 segments bounded cleanly.
        if (data.episodic.size > 160) {
            val trimKeys = data.episodic.keys.take(data.episodic.size - 160)
            trimKeys.forEach { data.episodic.remove(it) }
            changed = true
        }
        if (changed) writeLocked(data)
    }

    private fun readLocked(): StoreData {
        if (!file.isFile && !File(file.path + ".bak").isFile) return StoreData()
        return runCatching {
            val raw = AtomicFile(file).openRead().use { it.readBytes().toString(Charsets.UTF_8) }
            val root = Json.parseToJsonElement(raw) as? JsonObject ?: return@runCatching StoreData()
            val boundaries = linkedMapOf<String, SegmentBoundaryRecord>()
            (root["boundaries"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach { obj ->
                val afterId = obj.strField("after_event_id")
                if (afterId.isBlank()) return@forEach
                val cands = (obj["candidates"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { c ->
                    val cid = c.strField("id")
                    val path = c.strField("path")
                    val content = c.strField("content")
                    if (cid.isBlank() || path.isBlank() || content.isBlank()) null
                    else SegmentMemoryCandidate(
                        id = cid,
                        path = path,
                        content = content,
                        category = c.strField("category").ifBlank { "fact" },
                        reason = c.strField("reason"),
                    )
                }
                boundaries[afterId] = SegmentBoundaryRecord(
                    afterEventId = afterId,
                    createdAt = obj.strField("created_at"),
                    manual = obj.boolField("manual"),
                    bridged = obj.boolField("bridged"),
                    autoBridged = obj.boolField("auto_bridged"),
                    distillStatus = obj.strField("distill_status").ifBlank { "none" },
                    candidates = cands,
                    topicSummary = obj.strField("topic_summary"),
                )
            }
            val episodic = linkedMapOf<String, EpisodicSegmentEntry>()
            (root["episodic"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach { obj ->
                val afterId = obj.strField("after_event_id")
                if (afterId.isBlank()) return@forEach
                val kw = (obj["keywords"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                episodic[afterId] = EpisodicSegmentEntry(
                    afterEventId = afterId,
                    startAt = obj.strField("start_at"),
                    endAt = obj.strField("end_at"),
                    topic = obj.strField("topic"),
                    keywords = kw,
                    digest = obj.strField("digest"),
                )
            }
            val evaluated = linkedSetOf<String>()
            (root["evaluated_distills"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.forEach {
                if (it.isNotBlank()) evaluated += it
            }
            StoreData(boundaries, episodic, evaluated)
        }.getOrDefault(StoreData())
    }

    private fun writeLocked(data: StoreData) {
        if (!dir.isDirectory) dir.mkdirs()
        val payload = buildJsonObject {
            put("boundaries", JsonArray(data.boundaries.values.map { b ->
                buildJsonObject {
                    put("after_event_id", b.afterEventId)
                    put("created_at", b.createdAt)
                    put("manual", b.manual)
                    put("bridged", b.bridged)
                    put("auto_bridged", b.autoBridged)
                    put("distill_status", b.distillStatus)
                    put("topic_summary", b.topicSummary)
                    put("candidates", JsonArray(b.candidates.map { c ->
                        buildJsonObject {
                            put("id", c.id)
                            put("path", c.path)
                            put("content", c.content)
                            put("category", c.category)
                            put("reason", c.reason)
                        }
                    }))
                }
            }))
            put("episodic", JsonArray(data.episodic.values.map { e ->
                buildJsonObject {
                    put("after_event_id", e.afterEventId)
                    put("start_at", e.startAt)
                    put("end_at", e.endAt)
                    put("topic", e.topic)
                    put("keywords", JsonArray(e.keywords.map(::JsonPrimitive)))
                    put("digest", e.digest)
                }
            }))
            put("evaluated_distills", JsonArray(data.evaluatedDistills.toList().takeLast(300).map(::JsonPrimitive)))
        }.toString().toByteArray(Charsets.UTF_8)
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(payload)
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
        ConversationSegmentBus.notifyChanged()
    }

    companion object {
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    }
}

internal object ConversationSegmentEngine {
    private val CONTINUATION_HEAD_RE = Regex(
        "^(?:继续|接着|再说说|展开说说|详细说说|那(?:么|个|条|场|步|第|如果|要是)?|刚才|刚刚|上面|前面|上一(?:条|步|个|轮)|第[二三四五六23456](?:步|点|个|问|部分)|还有呢|然后呢|顺便问下|补充一下|不对[，,\\s]|我是说)",
    )
    private val CONTINUATION_BODY_RE = Regex(
        "刚才(?:那|说的|聊的|发的|提的)|上面(?:那|说的|发的|列的)|接着(?:刚才|上面)",
    )
    private val PAST_RECALL_RE = Regex(
        "上次|之前|以前|昨天|前天|那天|早些|早先|刚才那段|前面聊|之前聊|之前查|之前发|还记得.*(?:聊|说|问|发)|翻一下|找一下.*记录",
    )
    private val SUBSTANTIVE_PERSONAL_RE = Regex(
        "我|本人|我们|计划|准备|目标|正在|喜欢|不喜欢|爱吃|爱喝|习惯|忌口|过敏|项目|比赛|竞赛|科研|论文|实验|课程|考试|备考|工作|实习|学校|学院|专业|班级|决定|打算",
    )

    private fun parseMillis(iso: String): Long? {
        if (iso.isBlank()) return null
        return runCatching { Instant.parse(iso.trim()).toEpochMilli() }.getOrNull()
    }

    fun isContinuationMessage(message: String): Boolean {
        val clean = message.trim()
        if (clean.isEmpty()) return false
        if (clean.startsWith("> 引用：")) return true
        return CONTINUATION_HEAD_RE.containsMatchIn(clean) || CONTINUATION_BODY_RE.containsMatchIn(clean)
    }

    /** Computes effective segment boundaries keyed by `afterEventId` (auto >= 60 min gaps merged with stored state). */
    fun computeBoundaries(
        events: List<JsonObject>,
        stored: Map<String, SegmentBoundaryRecord>,
    ): Map<String, SegmentBoundaryRecord> {
        if (events.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, SegmentBoundaryRecord>()
        val eventIds = events.map { it.strField("id") }.toSet()

        // Group each user event with its trailing non-user events until the next user event.
        val turnRanges = mutableListOf<IntRange>()
        var i = 0
        while (i < events.size) {
            if (events[i].strField("type") == "user") {
                var end = i
                var j = i + 1
                while (j < events.size && events[j].strField("type") != "user") {
                    end = j
                    j++
                }
                turnRanges += (i..end)
                i = j
            } else {
                i++
            }
        }

        for (t in 0 until turnRanges.size - 1) {
            val prevRange = turnRanges[t]
            val nextRange = turnRanges[t + 1]
            val prevTail = events[prevRange.last]
            val prevUser = events[prevRange.first]
            val nextUser = events[nextRange.first]
            val prevId = prevTail.strField("id")
            if (prevId.isBlank()) continue
            val existing = stored[prevId]
            if (existing != null) {
                result[prevId] = existing
                continue
            }
            val prevMs = parseMillis(prevTail.strField("created_at")) ?: parseMillis(prevUser.strField("created_at"))
            val nextMs = parseMillis(nextUser.strField("created_at"))
            if (prevMs != null && nextMs != null && nextMs - prevMs >= AUTO_SEGMENT_GAP_MS) {
                result[prevId] = SegmentBoundaryRecord(
                    afterEventId = prevId,
                    createdAt = nextUser.strField("created_at"),
                    manual = false,
                )
            }
        }

        // Preserve any stored manual or bridged boundaries whose anchor event still exists.
        stored.forEach { (id, rec) ->
            if (id in eventIds && id !in result) {
                result[id] = rec
            }
        }
        return result
    }

    /**
     * Finds the start event index of the active conversation window for [currentUserIndex].
     * Automatically bridges the nearest auto-gap boundary when [currentMessage] carries continuation cues.
     */
    fun resolveActiveWindowStart(
        events: List<JsonObject>,
        currentUserIndex: Int,
        currentMessage: String,
        segmentStore: ConversationSegmentStore,
    ): Pair<Int, Boolean> {
        if (events.isEmpty() || currentUserIndex <= 0) return 0 to false
        val boundedEvents = events.take(currentUserIndex + 1)
        val stored = segmentStore.boundariesMap()
        val boundaries = computeBoundaries(boundedEvents, stored)
        if (boundaries.isEmpty()) return 0 to false

        var bridgedAny = false
        var sawNearestUnbridged = false
        for (idx in (currentUserIndex - 1) downTo 0) {
            val evId = boundedEvents[idx].strField("id")
            val b = boundaries[evId] ?: continue
            if (b.bridged) continue
            if (!sawNearestUnbridged) {
                sawNearestUnbridged = true
                val canAutoBridge = isContinuationMessage(currentMessage) && (!b.manual || currentMessage.trim().startsWith("> 引用："))
                if (canAutoBridge) {
                    segmentStore.upsertBoundary(b.copy(bridged = true, autoBridged = true))
                    bridgedAny = true
                    continue
                }
            }
            return (idx + 1) to bridgedAny
        }
        return 0 to bridgedAny
    }

    /** Layer 1: builds compact local 0-token episodic summaries for all closed segments before [cutoffIndex]. */
    fun indexSegmentsBefore(
        events: List<JsonObject>,
        cutoffIndex: Int,
        boundaries: Map<String, SegmentBoundaryRecord>,
        segmentStore: ConversationSegmentStore,
    ) {
        if (cutoffIndex <= 0 || events.isEmpty()) return
        val existingIds = segmentStore.listEpisodic().map { it.afterEventId }.toSet()
        val limit = cutoffIndex.coerceAtMost(events.size)
        val newEntries = mutableListOf<EpisodicSegmentEntry>()
        var segStart = 0
        for (idx in 0 until limit) {
            val evId = events[idx].strField("id")
            val b = boundaries[evId]
            val atCutoff = idx == limit - 1
            val isEnd = (b != null && !b.bridged) || atCutoff
            if (!isEnd) continue
            val slice = events.subList(segStart, idx + 1)
            segStart = idx + 1
            if (evId.isBlank() || evId in existingIds) continue
            buildEpisodicEntry(evId, slice)?.let { newEntries += it }
        }
        if (newEntries.isNotEmpty()) {
            segmentStore.upsertEpisodicAll(newEntries)
        }
    }

    private fun buildEpisodicEntry(afterEventId: String, slice: List<JsonObject>): EpisodicSegmentEntry? {
        val dialogue = slice.filter { it.strField("type") in setOf("user", "reply") }
        if (dialogue.isEmpty()) return null
        val startAt = dialogue.first().strField("created_at")
        val endAt = dialogue.last().strField("created_at")
        val userMsgs = dialogue.filter { it.strField("type") == "user" }
        val replyMsgs = dialogue.filter { it.strField("type") == "reply" }

        val firstTopicRaw = userMsgs.firstNotNullOfOrNull { u ->
            val content = u.strField("content").replace(Regex("\\s+"), " ").trim()
            content.takeIf { it.isNotBlank() } ?: AttachmentAsset.fromEvent(u).joinToString("、") { it.name }.takeIf { it.isNotBlank() }
        }.orEmpty().ifBlank { "历史对话段" }
        val topic = firstTopicRaw.take(24)

        val keywordCorpus = buildString {
            userMsgs.forEach { append(it.strField("content")).append(' ') }
            replyMsgs.forEach { r ->
                Regex("(?m)^#{1,3}\\s+(.+)$").findAll(r.strField("content")).forEach { m ->
                    append(m.groupValues[1]).append(' ')
                }
            }
        }
        val keywords = LocalRetriever.extractQueryTerms(keywordCorpus).take(20)

        val digest = buildString {
            userMsgs.take(2).forEach { u ->
                val txt = u.strField("content").replace(Regex("\\s+"), " ").trim().take(80)
                if (txt.isNotBlank()) append("问：").append(txt).append("；")
            }
            val lastReply = replyMsgs.lastOrNull()?.strField("content").orEmpty()
                .let { DeepSeekWebTools.splitSourcesFooter(it).body }
                .replace(Regex("(?m)^\\s*\\|[-:|\\s]+\\|\\s*$"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(150)
            if (lastReply.isNotBlank()) append("答：").append(lastReply)
        }.trim().take(320)

        return EpisodicSegmentEntry(
            afterEventId = afterEventId,
            startAt = startAt,
            endAt = endAt,
            topic = topic,
            keywords = keywords,
            digest = digest,
        )
    }

    /** Retrieves episodic digests on demand when the user recalls past chats or matches a strong past topic. */
    fun retrieveEpisodicContext(
        query: String,
        segmentStore: ConversationSegmentStore,
        maxChars: Int = 900,
    ): String {
        val entries = segmentStore.listEpisodic()
        if (entries.isEmpty() || query.isBlank()) return ""
        val explicitRecall = PAST_RECALL_RE.containsMatchIn(query)
        val terms = LocalRetriever.extractQueryTerms(query)
        val scored = entries.map { entry ->
            val hay = "${entry.topic} ${entry.keywords.joinToString(" ")} ${entry.digest}".lowercase()
            val score = terms.sumOf { t -> if (hay.contains(t)) t.length.coerceAtLeast(2) else 0 }
            entry to score
        }
        val chosen = if (explicitRecall) {
            val positive = scored.filter { it.second > 0 }.sortedByDescending { it.second }.take(3).map { it.first }
            positive.ifEmpty { entries.takeLast(2).reversed() }
        } else {
            scored.filter { it.second >= 8 }.sortedByDescending { it.second }.take(2).map { it.first }
        }
        if (chosen.isEmpty()) return ""
        return buildString {
            append("以下为已归档历史对话段的轻量情景索引（仅在用户追问往期对话时参考，非当前活跃上下文，且优先以现行个人资料为准）：\n")
            chosen.forEach { e ->
                val timeLabel = formatShortTimestamp(e.endAt.ifBlank { e.startAt })
                val line = "- [${timeLabel.ifBlank { "较早" }} · ${e.topic}] ${e.digest}\n"
                if (length + line.length <= maxChars) append(line)
            }
        }.trim()
    }

    fun shouldDistillSegment(
        segmentEvents: List<JsonObject>,
        allProposals: List<JsonObject>,
        manual: Boolean,
    ): Boolean {
        val users = segmentEvents.filter { it.strField("type") == "user" }
        val replies = segmentEvents.filter { it.strField("type") == "reply" }
        if (users.isEmpty() || replies.isEmpty()) return false
        val combinedUser = users.joinToString("\n") { it.strField("content").trim() }.trim()
        if (combinedUser.length < 6) return false
        val recordedOpPrefixes = allProposals.mapNotNull { p ->
            p.strField("operation_id").substringBefore(':').takeIf { it.isNotBlank() }
        }.toSet()
        if (users.all { it.strField("id") in recordedOpPrefixes }) return false
        val zeroCostOnly = users.all { u ->
            val t = u.strField("content")
            ApiUsageChatRouter.isApiUsageQuery(t) || TimetableChatHelper.isTimetableDirectQuery(t)
        }
        if (zeroCostOnly) return false
        return if (manual) {
            combinedUser.length >= 10
        } else {
            combinedUser.length >= 14 && SUBSTANTIVE_PERSONAL_RE.containsMatchIn(combinedUser)
        }
    }

    suspend fun distillSegmentMemories(
        cloud: CloudModel,
        config: ModelConfig,
        localStore: LocalStore,
        segmentStore: ConversationSegmentStore,
        afterEventId: String,
        segmentEvents: List<JsonObject>,
        manual: Boolean,
    ) {
        if (afterEventId.isBlank() || segmentStore.isDistillEvaluated(afterEventId)) return
        if (!config.configured) return
        if (!manual && !config.endpoint.trim().startsWith("https://", ignoreCase = true)) return
        val existingBoundary = segmentStore.boundariesMap()[afterEventId] ?: return
        segmentStore.markDistillEvaluated(afterEventId)
        segmentStore.upsertBoundary(existingBoundary.copy(distillStatus = "running"))

        try {
            val transcript = buildString {
                segmentEvents.filter { it.strField("type") in setOf("user", "reply") }.forEach { ev ->
                    val role = if (ev.strField("type") == "user") "用户" else "助理"
                    val body = ev.strField("content").let {
                        if (ev.strField("type") == "reply") DeepSeekWebTools.splitSourcesFooter(it).body else it
                    }.replace(Regex("\\s+"), " ").trim().take(420)
                    if (body.isNotBlank()) append(role).append("：").append(body).append('\n')
                }
            }.take(3200)
            if (transcript.isBlank()) {
                segmentStore.upsertBoundary(existingBoundary.copy(distillStatus = "none"))
                return
            }
            val currentProfile = runCatching {
                stripMemoryHistory(localStore.readFile("profile.md").strField("content")).take(1000)
            }.getOrDefault("")
            val userPrompt = buildString {
                if (currentProfile.isNotBlank()) {
                    append("用户已有 profile.md（请勿重复提取已存在的事实）：\n").append(currentProfile).append("\n\n")
                }
                append("已结束的一段对话内容（只读数据）：\n").append(transcript)
            }
            val raw = cloud.complete(
                config = config,
                messages = listOf(
                    CloudModel.Message("system", DISTILL_SYSTEM),
                    CloudModel.Message("user", userPrompt),
                ),
                jsonObject = true,
                scene = "memory_distill",
            )
            val cleanJson = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val root = runCatching { Json.parseToJsonElement(cleanJson) as? JsonObject }.getOrNull()
            if (root == null) {
                segmentStore.upsertBoundary(existingBoundary.copy(distillStatus = "none"))
                return
            }
            val topic = root.strField("topic").trim().take(20)
            val rawItems = (root["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.take(3)
            val candidates = rawItems.mapNotNull { item ->
                val path = item.strField("path").trim()
                val content = item.strField("content").trim().take(220)
                if (!ChatPlanCodec.validMemoryPath(path) || content.isBlank()) return@mapNotNull null
                val activeBefore = runCatching {
                    stripMemoryHistory(localStore.readFile(path).strField("content"))
                }.getOrDefault("")
                if (MemoryIntent.delta(activeBefore, content).isBlank()) return@mapNotNull null
                SegmentMemoryCandidate(
                    id = UUID.randomUUID().toString().take(8),
                    path = path,
                    content = content,
                    category = item.strField("category").ifBlank { "fact" },
                    reason = item.strField("reason").trim().take(40),
                )
            }
            val latestBoundary = segmentStore.boundariesMap()[afterEventId] ?: existingBoundary
            segmentStore.upsertBoundary(
                latestBoundary.copy(
                    distillStatus = if (candidates.isEmpty()) "none" else "ready",
                    candidates = candidates,
                    topicSummary = topic.ifBlank { latestBoundary.topicSummary },
                ),
            )
        } catch (_: Exception) {
            val latestBoundary = segmentStore.boundariesMap()[afterEventId] ?: existingBoundary
            segmentStore.upsertBoundary(latestBoundary.copy(distillStatus = "none"))
        }
    }

    private fun formatShortTimestamp(iso: String): String {
        if (iso.isBlank()) return ""
        return runCatching {
            Instant.parse(iso.trim()).atZone(ZoneId.systemDefault()).format(SHORT_TIME_FMT)
        }.getOrDefault("")
    }

    private val SHORT_TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    private const val DISTILL_SYSTEM = """你是个人助理的「对话段记忆沉淀提炼器」。你将阅读一段刚结束的对话，判断其中是否有值得长期留存的个人事实、偏好、长期目标或项目进展。
严格只返回一个合法 JSON 对象：
{"topic":"不超过10字的话题名","items":[{"path":"profile.md 或 learning/notes.md 或 life/preferences.md 或 projects/notes.md","content":"精炼单行事实（不含「用户说/我」等冗余前缀）","category":"fact|preference|goal","reason":"不超过15字的留存价值说明"}]}

提炼准则（宁缺毋滥）：
1. 绝大多数纯知识问答、代码排错、查课表、看锁屏截图、一次性翻译/文案都不含长期个人记忆，请直接返回 "items": []。
2. 只提炼用户明确表达的个人属性、长期偏好、重要考试/比赛/科研/项目目标或阶段结论；严禁提取他人信息、假设举例、否定句或已有 profile.md 中已存在的内容。
3. 最多返回 3 条；每条 content 保持简洁准确的一句话。"""
}

@Composable
internal fun ChatSegmentDividerAndCard(
    boundary: SegmentBoundaryRecord,
    busy: Boolean,
    onToggleBridge: (Boolean) -> Unit,
    onConfirmCandidates: (Set<String>) -> Unit,
    onDismissCandidates: () -> Unit,
) {
    val timeLabel = remember(boundary.createdAt) {
        runCatching {
            Instant.parse(boundary.createdAt.trim())
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("HH:mm"))
        }.getOrDefault("")
    }
    val topicPart = boundary.topicSummary.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HorizontalDivider(modifier = Modifier.weight(1f), color = TodayPalette.BorderSubtle)
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (boundary.bridged) TodayPalette.PrimaryContainer.copy(alpha = 0.72f) else TodayPalette.CardPure.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, if (boundary.bridged) TodayPalette.Primary.copy(alpha = 0.25f) else TodayPalette.BorderSoft),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = buildString {
                            append(if (boundary.bridged) "🔗 " else "✦ ")
                            if (timeLabel.isNotBlank()) append(timeLabel).append(' ')
                            append(if (boundary.bridged) "已连通上文" else "新对话段 · 已隔离上文")
                            append(topicPart)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (boundary.bridged) TodayPalette.Primary else TodayPalette.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 196.dp),
                    )
                    Text(
                        text = if (boundary.bridged) "重新隔离" else "续接上文",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (boundary.bridged) TodayPalette.InkSecondary else TodayPalette.Primary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(enabled = !busy) { onToggleBridge(!boundary.bridged) }
                            .padding(horizontal = 3.dp, vertical = 1.dp),
                    )
                }
            }
            HorizontalDivider(modifier = Modifier.weight(1f), color = TodayPalette.BorderSubtle)
        }

        when (boundary.distillStatus) {
            "running" -> {
                Text(
                    text = "✦ 正在提炼上一段可留存记忆…",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
            "ready" -> if (boundary.candidates.isNotEmpty()) {
                val selectedIds = remember(boundary.afterEventId, boundary.candidates) {
                    mutableStateListOf<String>().also { list -> list.addAll(boundary.candidates.map { it.id }) }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = TodayPalette.CardPure,
                    border = BorderStroke(1.dp, TodayPalette.Primary.copy(alpha = 0.28f)),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "✦ 上一段发现 ${boundary.candidates.size} 条可留存记忆",
                            style = MaterialTheme.typography.labelLarge,
                            color = TodayPalette.Primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        boundary.candidates.forEach { cand ->
                            val checked = cand.id in selectedIds
                            Surface(
                                color = Color(0xFFF6F9FC),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    if (checked) selectedIds.remove(cand.id) else selectedIds.add(cand.id)
                                },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = {
                                            if (checked) selectedIds.remove(cand.id) else selectedIds.add(cand.id)
                                        },
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = cand.content,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TodayPalette.Ink,
                                        )
                                        val scope = MemoryTaxonomy.scopeLabel(cand.path)
                                        val meta = if (cand.reason.isNotBlank()) "$scope · ${cand.reason}" else scope
                                        Text(
                                            text = meta,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TodayPalette.Muted,
                                        )
                                    }
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = onDismissCandidates,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                            ) { Text("忽略", fontSize = 12.sp, color = TodayPalette.Muted) }
                            FilledTonalButton(
                                onClick = { onConfirmCandidates(selectedIds.toSet()) },
                                enabled = !busy && selectedIds.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 32.dp),
                            ) { Text("确认留存", fontSize = 12.sp) }
                        }
                    }
                }
            }
            "confirmed" -> {
                Text(
                    text = "✓ 已留存本段重点记忆到个人资料",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Success.text,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

private fun JsonObject.strField(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.boolField(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
