package ai.pa.android.local

import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Shared local-date rules for the generated Wiki index and all current-todo views. */
internal object TodoDates {
    enum class Kind { CREATED, DUE, COMPLETED }

    const val MISSING_CREATED = "未记录添加日期"
    const val MISSING_DUE = "未指定截止日期"
    const val MISSING_COMPLETED = "未记录完成日期"

    private val localDateTimeFormats = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
        DateTimeFormatter.ISO_LOCAL_DATE_TIME,
    )

    fun dateKey(raw: String, zone: ZoneId = ZoneId.systemDefault()): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        runCatching { Instant.parse(text).atZone(zone).toLocalDate() }.getOrNull()?.let { return it.toString() }
        runCatching { OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDate() }.getOrNull()?.let { return it.toString() }
        runCatching { ZonedDateTime.parse(text).withZoneSameInstant(zone).toLocalDate() }.getOrNull()?.let { return it.toString() }
        for (formatter in localDateTimeFormats) {
            runCatching { LocalDateTime.parse(text, formatter).toLocalDate() }.getOrNull()?.let { return it.toString() }
        }
        if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(text)) {
            runCatching { LocalDate.parse(text) }.getOrNull()?.let { return it.toString() }
        }
        return ""
    }

    fun dateKey(todo: JsonObject, kind: Kind, zone: ZoneId = ZoneId.systemDefault()): String = when(kind) {
        Kind.CREATED -> dateKey(todo.str("created_at"), zone)
        Kind.DUE -> dateKey(todo.str("due_at"), zone).ifBlank { dateKey(todo.str("due"), zone) }
        Kind.COMPLETED -> dateKey(todo.str("completed_at"), zone)
    }

    fun isCurrent(todo: JsonObject, now: ZonedDateTime = ZonedDateTime.now()): Boolean =
        todo.str("status") != "done" ||
            (dateKey(todo, Kind.COMPLETED, now.zone).isNotBlank() && dateKey(todo, Kind.COMPLETED, now.zone) == now.toLocalDate().toString())

    /** Pending items plus only items completed today. Historical done items remain in date indexes. */
    fun currentTodos(todos: List<JsonObject>, now: ZonedDateTime = ZonedDateTime.now()): List<JsonObject> {
        val pending = todos.filter { it.str("status") != "done" }.sortedWith(
            compareBy<JsonObject>({ dateKey(it, Kind.DUE, now.zone).ifBlank { "9999-12-31" } },
                { it.str("due_at").ifBlank { it.str("due") } }, { it.str("created_at") }, { it.str("id") })
        )
        val doneToday = todos.filter { it.str("status") == "done" && isCurrent(it, now) }
            .sortedWith(compareByDescending<JsonObject> { it.str("completed_at") }.thenBy { it.str("id") })
        return pending + doneToday
    }

    fun grouped(todos: List<JsonObject>, kind: Kind, zone: ZoneId = ZoneId.systemDefault()): Map<String, List<JsonObject>> {
        val eligible = if(kind == Kind.COMPLETED) todos.filter { it.str("status") == "done" } else todos
        val missing = when(kind) {
            Kind.CREATED -> MISSING_CREATED
            Kind.DUE -> MISSING_DUE
            Kind.COMPLETED -> MISSING_COMPLETED
        }
        return eligible.groupBy { todo -> dateKey(todo, kind, zone).ifBlank { missing } }
            .mapValues { (_, rows) -> rows.sortedWith(compareByDescending<JsonObject> { it.str("created_at") }.thenBy { it.str("id") }) }
    }

    /** Bounded, relevant Wiki links for main-chat lookups; full index remains available on disk. */
    fun retrievalExcerpt(index: String, query: String, maxChars: Int = 6000): String {
        if(index.length <= maxChars) return index
        require(maxChars >= 300) { "Todo Wiki retrieval budget is too small" }
        data class Entry(val section: String, val date: String, val line: String)
        val entries = mutableListOf<Entry>()
        var section = ""
        var date = ""
        index.lineSequence().forEach { line ->
            when {
                line.startsWith("## ") -> { section = line.removePrefix("## ").trim(); date = "" }
                line.startsWith("### ") -> date = line.removePrefix("### ").trim()
                line.startsWith("- [[") -> entries += Entry(section, date, line)
            }
        }
        val terms = LocalRetriever.extractQueryTerms(query)
        val matched = entries.filter { entry ->
            terms.any { term -> entry.line.contains(term, true) || entry.section.contains(term, true) || entry.date.contains(term, true) }
        }
        val preferredSection = when {
            Regex("完成|昨日|昨天").containsMatchIn(query) -> "按完成日期"
            Regex("截止|到期").containsMatchIn(query) -> "按截止日期"
            Regex("添加日期|创建日期").containsMatchIn(query) -> "按添加日期"
            else -> "当前待办"
        }
        val chosen = (matched.ifEmpty { entries.filter { it.section == preferredSection } })
            .distinctBy { it.line.substringBefore('；') }
        val out = StringBuilder("# 待办 Wiki 检索摘要\n")
        var previousGroup = ""
        var omitted = 0
        for(entry in chosen) {
            val group = entry.section + "\n" + entry.date
            val header = if(group == previousGroup) "" else "\n## ${entry.section}" +
                (if(entry.date.isBlank()) "" else " / ${entry.date}") + "\n"
            val part = header + entry.line + "\n"
            if(out.length + part.length > maxChars - 50) { omitted++; continue }
            out.append(part)
            previousGroup = group
        }
        if(omitted > 0) out.append("\n另有 $omitted 条匹配链接未注入，可缩小查询范围。\n")
        return out.toString().take(maxChars)
    }
}
