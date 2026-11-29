package ai.pa.android.local

import android.content.Context
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class ProfileFactCandidate(
    val field: String,
    val value: String,
    val evidenceIds: List<String>,
    val source: String,
    val confidence: Double,
)

internal data class AwardCandidate(
    val title: String,
    val level: String = "",
    val issuer: String = "",
    val date: String = "",
    val recipient: String = "",
    val description: String = "",
    val evidenceIds: List<String> = emptyList(),
    val source: String = "",
    val confidence: Double = 0.0,
)

internal data class PersonalDraft(
    val id: String,
    val createdAt: String,
    val status: String,
    val sourceLabel: String,
    val facts: List<ProfileFactCandidate>,
    val awards: List<AwardCandidate>,
    val operationId: String = "",
)

internal data class AwardRecord(
    val id: String,
    val path: String,
    val title: String,
    val level: String,
    val issuer: String,
    val date: String,
    val recipient: String,
    val evidenceIds: List<String>,
    val content: String,
    val revision: String,
)

/** Confirmed personal facts and awards live in normal Markdown; this root stores reviewable drafts only. */
internal class PersonalStore(context: Context, private val store: LocalStore, private val attachments: AttachmentStore) {
    private val draftRoot = File(context.filesDir, "personal-drafts")

    fun saveDraft(draft: PersonalDraft) {
        require(draft.id.matches(Regex("[a-f0-9-]{36}"))) { "资料草稿 ID 无效" }
        require(draft.status in setOf("pending", "confirmed", "dismissed")) { "资料草稿状态无效" }
        if(!draftRoot.mkdirs() && !draftRoot.isDirectory) throw AttachmentException("无法创建资料草稿目录")
        val target = File(draftRoot, "${draft.id}.json")
        val temporary = File(draftRoot, ".${draft.id}.tmp")
        temporary.writeText(draftToJson(draft).toString(), Charsets.UTF_8)
        if(target.exists()) {
            val backup = File(draftRoot, ".${draft.id}.old")
            backup.delete()
            if(!target.renameTo(backup)) throw AttachmentException("资料草稿更新失败")
            if(!temporary.renameTo(target)) { backup.renameTo(target); throw AttachmentException("资料草稿发布失败") }
            backup.delete()
        } else if(!temporary.renameTo(target)) throw AttachmentException("资料草稿保存失败")
    }

    fun newDraft(
        facts: List<ProfileFactCandidate>,
        awards: List<AwardCandidate>,
        sourceLabel: String,
        operationId: String = "",
    ): PersonalDraft =
        PersonalDraft(UUID.randomUUID().toString(), Instant.now().toString(), "pending", sourceLabel.take(300), facts, awards, operationId)
            .also { saveDraft(it) }

    fun allDrafts(): List<PersonalDraft> = drafts()
    fun pending(): List<PersonalDraft> = drafts().filter { it.status == "pending" && (it.facts.isNotEmpty() || it.awards.isNotEmpty()) }
    fun draft(id: String): PersonalDraft = readDraft(File(draftRoot, "$id.json"))

    fun updateCandidates(id: String, facts: List<ProfileFactCandidate>, awards: List<AwardCandidate>): PersonalDraft {
        val current = draft(id)
        require(current.status == "pending") { "该资料草稿已处理" }
        require(facts.size == current.facts.size && awards.size == current.awards.size) { "草稿字段数量不匹配" }
        val updated = current.copy(facts = facts, awards = awards)
        saveDraft(updated)
        return updated
    }

    fun dismiss(id: String) {
        val current = draft(id)
        require(current.status == "pending") { "该资料草稿已处理" }
        saveDraft(current.copy(status = "dismissed"))
    }

    /** Preflight all conflicts and evidence before any selected write. Unselected items remain pending. */
    fun confirm(id: String, factIndices: Set<Int>, awardIndices: Set<Int>): PersonalDraft {
        val current = draft(id)
        require(current.status == "pending") { "该资料草稿已处理" }
        require(factIndices.all { it in current.facts.indices } && awardIndices.all { it in current.awards.indices }) { "资料草稿选择无效" }
        val selectedFacts = current.facts.filterIndexed { index, _ -> index in factIndices }
        val selectedAwards = current.awards.filterIndexed { index, _ -> index in awardIndices }
        val existingFacts = confirmedFacts()
        selectedFacts.forEach { fact ->
            val old = existingFacts[fact.field].orEmpty()
            require(old.isBlank() || compact(old) == compact(fact.value)) {
                "字段「${fact.field}」已有不同内容「$old」。请取消勾选冲突项，先在个人资料原文中核对。"
            }
        }
        val evidenceIds = (selectedFacts.flatMap { it.evidenceIds } + selectedAwards.flatMap { it.evidenceIds }).distinct()
        evidenceIds.forEach { evidence -> attachments.verifyOriginal(attachments.get(evidence)) }

        if(selectedFacts.isNotEmpty()) {
            val old = try { store.readFile("profile.md") } catch(e: LocalStore.StoreException) {
                if(e.code == "NOT_FOUND") null else throw e
            }
            val additions = selectedFacts.filter { compact(existingFacts[it.field].orEmpty()) != compact(it.value) }
            if(additions.isNotEmpty()) {
                val text = additions.joinToString("\n") { fact ->
                    val evidence = fact.evidenceIds.joinToString(",")
                    "- **${cleanInline(fact.field)}**：${cleanInline(fact.value)}" +
                        (if(evidence.isBlank()) "" else " <!-- evidence:$evidence -->") +
                        (if(fact.source.isBlank()) "" else "\n  - 来源摘录：${cleanInline(fact.source.take(300))}")
                }
                val operationId = "personal-draft:$id:profile:" + sha256(text).take(20)
                store.applyExplicitMemory("profile.md", text, old?.str("revision"), "personal-draft:$id",
                    operationId, "fact")
            }
        }
        val beforeAwards = listAwards()
        selectedAwards.forEach { award -> saveAward(award, beforeAwards) }
        if(selectedAwards.isNotEmpty()) rebuildAwardIndex()
        val remainingFacts = current.facts.filterIndexed { index, _ -> index !in factIndices }
        val remainingAwards = current.awards.filterIndexed { index, _ -> index !in awardIndices }
        val updated = current.copy(
            status = if(remainingFacts.isEmpty() && remainingAwards.isEmpty()) "confirmed" else "pending",
            facts = remainingFacts, awards = remainingAwards,
        )
        saveDraft(updated)
        return updated
    }

    fun confirmedFacts(): Map<String, String> {
        val content = try { stripMemoryHistory(store.readFile("profile.md").str("content")) } catch(e: LocalStore.StoreException) {
            if(e.code == "NOT_FOUND") return emptyMap() else throw e
        }
        val result = LinkedHashMap<String, String>()
        Regex("(?m)^\\s*(?:-\\s*)?(?:\\*\\*)?([^：:\\n*]{1,30})(?:\\*\\*)?\\s*[:：]\\s*([^\\n]+)").findAll(content).forEach { match ->
            val field = match.groupValues[1].trim()
            if(field in setOf("来源摘录", "source")) return@forEach
            val value = match.groupValues[2].replace(Regex("\\s*<!--\\s*evidence:[^>]*-->"), "").trim()
            if(field.isNotBlank() && value.isNotBlank()) result[field] = value
        }
        return result
    }

    fun listAwards(): List<AwardRecord> = store.listFiles().mapNotNull { file ->
        val path = file.str("path")
        if(!path.startsWith("awards/") || path == AWARD_INDEX || !path.endsWith(".md")) return@mapNotNull null
        val document = store.readFile(path)
        val content = document.str("content")
        val front = parseFrontMatter(content)
        val title = front["title"].orEmpty().ifBlank {
            Regex("(?m)^#\\s+(.+)$").find(content)?.groupValues?.get(1).orEmpty()
        }
        if(title.isBlank()) return@mapNotNull null
        AwardRecord(
            id = front["award_id"].orEmpty().ifBlank { path.substringAfterLast('/').removeSuffix(".md") },
            path = path, title = title, level = front["level"].orEmpty(), issuer = front["issuer"].orEmpty(),
            date = front["date"].orEmpty(), recipient = front["recipient"].orEmpty(),
            evidenceIds = Regex("attachment:([a-zA-Z0-9-]+)").findAll(content).map { it.groupValues[1] }.distinct().toList(),
            content = content, revision = document.str("revision"),
        )
    }.sortedByDescending { it.date }

    fun awardContext(query: String, maxChars: Int = 4000): String {
        val records = listAwards()
        if(records.isEmpty()) return ""
        val terms = LocalRetriever.extractQueryTerms(query)
        val ranked = records.map { record ->
            val text = "${record.title} ${record.level} ${record.issuer} ${record.date} ${record.recipient}".lowercase()
            record to terms.sumOf { if(text.contains(it)) it.length.coerceAtLeast(2) else 0 }
        }
        val chosen = if(ranked.none { it.second > 0 }) records.take(8) else ranked.filter { it.second > 0 }
            .sortedByDescending { it.second }.map { it.first }.take(8)
        return buildString {
            append("以下仅包含已确认获奖，不包含待确认草稿；附件 ID 可用于定位原佐证：\n")
            chosen.forEach { record ->
                val block = "- [[${record.path}|${record.title}]]；日期=${record.date.ifBlank { "未记录" }}；级别=${record.level.ifBlank { "未记录" }}；颁发方=${record.issuer.ifBlank { "未记录" }}；佐证=" +
                    record.evidenceIds.joinToString(",") { "attachment:$it" }.ifBlank { "无" } + "\n"
                if(length + block.length > maxChars) return@forEach
                append(block)
            }
        }.take(maxChars)
    }

    fun rebuildAwardIndex() {
        val records = listAwards()
        val block = buildString {
            append(INDEX_START).append('\n')
            append("## 按获奖日期\n\n")
            records.groupBy { it.date.ifBlank { "未记录日期" } }.toSortedMap(reverseOrder()).forEach { (date, items) ->
                append("### ").append(inline(date)).append("\n")
                items.forEach { record ->
                    append("- [[${record.path}|${inline(record.title)}]] · ").append(inline(record.level.ifBlank { "未记录级别" }))
                        .append(" · 佐证 ").append(record.evidenceIds.size).append(" 份\n")
                    record.evidenceIds.forEach { evidence ->
                        val name = runCatching { attachments.get(evidence).name }.getOrDefault("佐证缺失")
                        append("  - [[attachment:").append(evidence).append('|').append(inline(name)).append("]]\n")
                    }
                }
                append('\n')
            }
            if(records.isEmpty()) append("尚无已确认获奖；待确认提取不会出现在正式索引。\n")
            append(INDEX_END)
        }
        val old = try { store.readFile(AWARD_INDEX) } catch(e: LocalStore.StoreException) {
            if(e.code == "NOT_FOUND") null else throw e
        }
        val content = mergeIndex(old?.str("content").orEmpty(), block)
        if(old == null) store.saveFile(AWARD_INDEX, content, null)
        else if(old.str("content") != content) store.saveFile(AWARD_INDEX, content, old.str("revision"))
    }

    private fun saveAward(candidate: AwardCandidate, existing: List<AwardRecord>) {
        val duplicate = existing.singleOrNull {
            compact(it.title) == compact(candidate.title) && it.date == candidate.date &&
                (it.recipient.isBlank() || candidate.recipient.isBlank() || compact(it.recipient) == compact(candidate.recipient))
        }
        if(duplicate != null) {
            val additions = candidate.evidenceIds.filterNot { it in duplicate.evidenceIds }
            if(additions.isEmpty()) return
            val evidence = additions.joinToString("\n") { "- ${evidenceLink(it)}" }
            store.saveFile(duplicate.path, duplicate.content.trimEnd() + "\n" + evidence + "\n", duplicate.revision)
            return
        }
        val id = UUID.randomUUID().toString()
        val path = "awards/$id.md"
        val content = buildString {
            append("---\naward_id: ").append(id).append("\ntitle: ").append(front(candidate.title))
            append("\nlevel: ").append(front(candidate.level)).append("\nissuer: ").append(front(candidate.issuer))
            append("\ndate: ").append(front(candidate.date)).append("\nrecipient: ").append(front(candidate.recipient))
            append("\nconfirmed_at: ").append(Instant.now()).append("\n---\n\n# ").append(inline(candidate.title)).append("\n\n")
            if(candidate.description.isNotBlank()) append(candidate.description.trim()).append("\n\n")
            if(candidate.source.isNotBlank()) append("## 来源摘录\n\n").append(candidate.source.trim()).append("\n\n")
            append("## 佐证材料\n\n")
            if(candidate.evidenceIds.isEmpty()) append("未关联佐证文件。\n")
            else candidate.evidenceIds.forEach { append("- ").append(evidenceLink(it)).append('\n') }
        }
        store.saveFile(path, content, null)
    }

    private fun evidenceLink(id: String): String {
        val asset = attachments.get(id)
        return "[[attachment:$id|${inline(asset.name)}]] · ${asset.kind.label} · SHA-256 ${asset.sha256}"
    }

    private fun drafts(): List<PersonalDraft> = draftRoot.listFiles().orEmpty().filter { it.extension == "json" }
        .mapNotNull { runCatching { readDraft(it) }.getOrNull() }.sortedByDescending { it.createdAt }

    private fun readDraft(file: File): PersonalDraft {
        if(!file.isFile || file.length() > 2 * 1024 * 1024) throw AttachmentException("资料草稿不存在或过大")
        return draftFromJson(Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject)
    }

    private fun mergeIndex(existing: String, block: String): String {
        if(existing.isBlank() || !existing.contains(INDEX_START)) {
            val prefix = existing.ifBlank { "# 获奖与佐证\n\n" }.trimEnd()
            return prefix + "\n\n" + block + "\n"
        }
        val start = existing.indexOf(INDEX_START)
        val end = existing.indexOf(INDEX_END)
        require(start >= 0 && end > start && existing.indexOf(INDEX_START, start + 1) < 0 &&
            existing.indexOf(INDEX_END, end + 1) < 0) { "获奖索引标记不完整，未覆盖原文" }
        return existing.substring(0, start) + block + existing.substring(end + INDEX_END.length)
    }

    private fun parseFrontMatter(content: String): Map<String, String> {
        if(!content.startsWith("---")) return emptyMap()
        val end = content.indexOf("\n---", 3)
        if(end < 0) return emptyMap()
        return content.substring(3, end).lineSequence().mapNotNull { line ->
            val index = line.indexOf(':')
            if(index <= 0) null else line.take(index).trim() to line.substring(index + 1).trim()
        }.toMap()
    }

    private fun front(value: String) = value.replace(Regex("[\\r\\n]+"), " ").take(500)
    private fun inline(value: String) = cleanInline(value).replace("[", "&#91;").replace("]", "&#93;").replace("|", "&#124;")
    private fun cleanInline(value: String) = value.replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ").trim()
    private fun compact(value: String) = value.replace(Regex("\\s+"), "").lowercase()

    companion object {
        internal const val AWARD_INDEX = "awards/index.md"
        private const val INDEX_START = "<!-- pa:awards:start -->"
        private const val INDEX_END = "<!-- pa:awards:end -->"
        private fun sha256(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

internal object PersonalExtractionCodec {
    fun decode(raw: String, assets: List<AttachmentAsset>): Pair<List<ProfileFactCandidate>, List<AwardCandidate>> {
        val clean = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val root = Json.parseToJsonElement(clean).jsonObject
        val allowed = assets.map { it.id }.toSet()
        fun evidence(value: JsonObject): List<String> {
            val node = value["evidence_ids"] as? JsonArray
            val declared = node?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            require(declared.all { it in allowed }) { "模型引用了本次材料之外的附件 ID；未生成资料草稿" }
            val explicit = declared.distinct()
            return if(node == null && allowed.size == 1) listOf(allowed.single()) else explicit
        }
        val facts = (root["profile"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }.take(20).mapNotNull { item ->
            val field = item.text("field").trim().take(30)
            val value = item.text("value").trim().take(1000)
            val source = item.text("source").trim().take(500)
            if(field.isBlank() || value.isBlank() || source.isBlank()) null else ProfileFactCandidate(
                field, value, evidence(item), source, item.confidence(),
            )
        }
        val awards = (root["awards"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }.take(12).mapNotNull { item ->
            val title = item.text("title").trim().take(300)
            val source = item.text("source").trim().take(500)
            if(title.isBlank() || source.isBlank()) null else AwardCandidate(
                title = title, level = item.text("level").trim().take(100), issuer = item.text("issuer").trim().take(200),
                date = item.text("date").trim().take(40), recipient = item.text("recipient").trim().take(100),
                description = item.text("description").trim().take(2000), evidenceIds = evidence(item), source = source,
                confidence = item.confidence(),
            )
        }
        if(facts.isEmpty() && awards.isEmpty()) throw AttachmentException("模型未返回可核对的个人字段或获奖候选；没有资料入库")
        return facts to awards
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.confidence() = (this["confidence"] as? JsonPrimitive)?.doubleOrNull?.coerceIn(0.0, 1.0) ?: 0.0
}

private fun draftToJson(draft: PersonalDraft): JsonObject = buildJsonObject {
    put("id", draft.id); put("created_at", draft.createdAt); put("status", draft.status); put("source_label", draft.sourceLabel)
    if (draft.operationId.isNotBlank()) put("operation_id", draft.operationId)
    put("profile", JsonArray(draft.facts.map { fact -> buildJsonObject {
        put("field", fact.field); put("value", fact.value); put("evidence_ids", JsonArray(fact.evidenceIds.map(::JsonPrimitive)))
        put("source", fact.source); put("confidence", fact.confidence)
    } }))
    put("awards", JsonArray(draft.awards.map { award -> buildJsonObject {
        put("title", award.title); put("level", award.level); put("issuer", award.issuer); put("date", award.date)
        put("recipient", award.recipient); put("description", award.description)
        put("evidence_ids", JsonArray(award.evidenceIds.map(::JsonPrimitive))); put("source", award.source); put("confidence", award.confidence)
    } }))
}

private fun draftFromJson(root: JsonObject): PersonalDraft {
    fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    fun JsonObject.confidence() = (this["confidence"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
    fun JsonObject.evidence() = (this["evidence_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    return PersonalDraft(
        id = root.text("id"), createdAt = root.text("created_at"), status = root.text("status"), sourceLabel = root.text("source_label"),
        facts = (root["profile"] as? JsonArray ?: JsonArray(emptyList())).map { it.jsonObject }.map {
            ProfileFactCandidate(it.text("field"), it.text("value"), it.evidence(), it.text("source"), it.confidence())
        },
        awards = (root["awards"] as? JsonArray ?: JsonArray(emptyList())).map { it.jsonObject }.map {
            AwardCandidate(it.text("title"), it.text("level"), it.text("issuer"), it.text("date"), it.text("recipient"),
                it.text("description"), it.evidence(), it.text("source"), it.confidence())
        },
        operationId = root.text("operation_id"),
    )
}
