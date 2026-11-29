package ai.pa.android.local

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

@Serializable
internal data class TimetableSectionSlot(
    val node: Int,
    val startTime: String,
    val endTime: String,
)

@Serializable
internal data class TimetableCourseEntry(
    val id: String,
    val name: String,
    val room: String = "",
    val teacher: String = "",
    val dayOfWeek: Int, // 1=Mon .. 7=Sun
    val startNode: Int,
    val step: Int = 2,
    val startWeek: Int = 1,
    val endWeek: Int = 16,
    val weekType: Int = 0, // 0=every, 1=odd, 2=even
    val customWeeks: List<Int> = emptyList(),
    val colorHex: String = "",
    val note: String = "",
) {
    val endNode: Int get() = (startNode + step - 1).coerceAtLeast(startNode)

    fun matchesWeek(week: Int): Boolean {
        if (customWeeks.isNotEmpty()) return week in customWeeks
        if (week !in startWeek..endWeek) return false
        return when (weekType) {
            1 -> week % 2 == 1
            2 -> week % 2 == 0
            else -> true
        }
    }

    fun weekTypeLabel(): String = when (weekType) {
        1 -> "单周"
        2 -> "双周"
        else -> "每周"
    }
}

@Serializable
internal data class TimetableConfig(
    val termName: String = "本学期课表",
    val startDate: String = defaultSemesterMonday(),
    val maxWeek: Int = 20,
    val maxNodes: Int = 12,
    val showWeekend: Boolean = true,
    val showOtherWeekCourses: Boolean = true,
    val widgetTheme: String = "light", // "light" | "dark" | "glass"
    val preClassReminderEnabled: Boolean = false,
    val preClassLeadMinutes: Int = 15,
    val timeSlots: List<TimetableSectionSlot> = defaultTimetableTimeSlots(),
    val courses: List<TimetableCourseEntry> = emptyList(),
    val updatedAtMs: Long = 0L,
)

internal data class ResolvedClassSession(
    val entry: TimetableCourseEntry,
    val date: LocalDate,
    val week: Int,
    val startTime: LocalTime,
    val endTime: LocalTime,
    val startLabel: String,
    val endLabel: String,
)

internal fun defaultSemesterMonday(today: LocalDate = LocalDate.now()): String =
    today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()

internal fun defaultTimetableTimeSlots(): List<TimetableSectionSlot> = listOf(
    TimetableSectionSlot(1, "08:00", "08:45"),
    TimetableSectionSlot(2, "08:55", "09:40"),
    TimetableSectionSlot(3, "10:00", "10:45"),
    TimetableSectionSlot(4, "10:55", "11:40"),
    TimetableSectionSlot(5, "14:00", "14:45"),
    TimetableSectionSlot(6, "14:55", "15:40"),
    TimetableSectionSlot(7, "16:00", "16:45"),
    TimetableSectionSlot(8, "16:55", "17:40"),
    TimetableSectionSlot(9, "19:00", "19:45"),
    TimetableSectionSlot(10, "19:55", "20:40"),
    TimetableSectionSlot(11, "20:50", "21:35"),
    TimetableSectionSlot(12, "21:45", "22:30"),
)

internal val TIMETABLE_PALETTE_HEX = listOf(
    "#3B82F6", "#10B981", "#F59E0B", "#8B5CF6", "#EC4899",
    "#0EA5E9", "#14B8A6", "#F97316", "#6366F1", "#E11D48",
)

internal fun pickCourseColorHex(name: String, explicit: String = ""): String {
    val clean = explicit.trim()
    if (Regex("^#[0-9A-Fa-f]{6}$").matches(clean)) return clean
    if (Regex("^#[0-9A-Fa-f]{8}$").matches(clean)) return "#" + clean.substring(3)
    val idx = (name.hashCode() and 0x7fffffff) % TIMETABLE_PALETTE_HEX.size
    return TIMETABLE_PALETTE_HEX[idx]
}

internal fun weekdayLabelCn(dayOfWeek: Int): String = when (dayOfWeek) {
    1 -> "周一"
    2 -> "周二"
    3 -> "周三"
    4 -> "周四"
    5 -> "周五"
    6 -> "周六"
    7 -> "周日"
    else -> "周$dayOfWeek"
}

internal object TimetableBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.value = _version.value + 1L
    }
}

internal object TimetableCalculator {
    private val hmFmt = DateTimeFormatter.ofPattern("HH:mm")

    fun parseFlexibleDate(raw: String): LocalDate? {
        val clean = raw.trim().replace('/', '-').replace('.', '-')
        Regex("^(\\d{4})-(\\d{1,2})-(\\d{1,2})$").matchEntire(clean)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return null
            val mo = m.groupValues[2].toIntOrNull() ?: return null
            val d = m.groupValues[3].toIntOrNull() ?: return null
            return runCatching { LocalDate.of(y, mo, d) }.getOrNull()
        }
        return runCatching { LocalDate.parse(clean) }.getOrNull()
    }

    fun parseFlexibleTime(raw: String): LocalTime? {
        val clean = raw.trim()
        Regex("^(\\d{1,2}):(\\d{2})(?::\\d{2})?$").matchEntire(clean)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: return null
            if (h in 0..23 && min in 0..59) return LocalTime.of(h, min)
        }
        return null
    }

    fun parseMondayStart(startDate: String, fallbackToday: LocalDate = LocalDate.now()): LocalDate {
        val parsed = parseFlexibleDate(startDate) ?: fallbackToday
        return parsed.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    }

    fun currentWeekNumber(config: TimetableConfig, date: LocalDate = LocalDate.now()): Int {
        val startMonday = parseMondayStart(config.startDate, date)
        val days = ChronoUnit.DAYS.between(startMonday, date)
        return Math.floorDiv(days, 7L).toInt() + 1
    }

    fun dateFor(config: TimetableConfig, week: Int, dayOfWeek: Int): LocalDate {
        val startMonday = parseMondayStart(config.startDate)
        return startMonday.plusWeeks((week - 1).toLong()).plusDays((dayOfWeek.coerceIn(1, 7) - 1).toLong())
    }

    fun resolveTimes(config: TimetableConfig, startNode: Int, step: Int): Pair<LocalTime, LocalTime> {
        val endNode = (startNode + step - 1).coerceAtLeast(startNode)
        val slots = config.timeSlots.ifEmpty { defaultTimetableTimeSlots() }
        val startSlot = slots.firstOrNull { it.node == startNode }
            ?: defaultTimetableTimeSlots().firstOrNull { it.node == startNode }
        val endSlot = slots.firstOrNull { it.node == endNode }
            ?: defaultTimetableTimeSlots().firstOrNull { it.node == endNode }
        val sTime = startSlot?.let { parseFlexibleTime(it.startTime) }
            ?: LocalTime.of((7 + startNode).coerceIn(7, 22), 0)
        val eTime = endSlot?.let { parseFlexibleTime(it.endTime) }
            ?: sTime.plusMinutes((45 * step.coerceIn(1, 6)).toLong())
        return sTime to eTime
    }

    fun sessionsForDate(config: TimetableConfig, date: LocalDate): List<ResolvedClassSession> {
        val week = currentWeekNumber(config, date)
        val dow = date.dayOfWeek.value
        return config.courses
            .filter { it.dayOfWeek == dow && it.matchesWeek(week) }
            .map { entry ->
                val (s, e) = resolveTimes(config, entry.startNode, entry.step)
                ResolvedClassSession(
                    entry = entry,
                    date = date,
                    week = week,
                    startTime = s,
                    endTime = e,
                    startLabel = s.format(hmFmt),
                    endLabel = e.format(hmFmt),
                )
            }
            .sortedWith(compareBy<ResolvedClassSession> { it.entry.startNode }.thenBy { it.startTime })
    }

    fun sessionsForWeek(config: TimetableConfig, week: Int): List<Pair<TimetableCourseEntry, Boolean>> =
        config.courses
            .map { it to it.matchesWeek(week) }
            .sortedWith(compareBy<Pair<TimetableCourseEntry, Boolean>>({ it.first.dayOfWeek }, { it.first.startNode }))

    fun nextOrOngoingSession(
        config: TimetableConfig,
        now: LocalDateTime = LocalDateTime.now(),
    ): Pair<ResolvedClassSession?, Boolean> {
        val today = now.toLocalDate()
        val nowTime = now.toLocalTime()
        val todayList = sessionsForDate(config, today)
        val ongoing = todayList.firstOrNull { !nowTime.isBefore(it.startTime) && nowTime.isBefore(it.endTime) }
        if (ongoing != null) return ongoing to true
        val upcomingToday = todayList.firstOrNull { it.startTime.isAfter(nowTime) }
        if (upcomingToday != null) return upcomingToday to false
        return null to false
    }

    fun findNextClassTrigger(
        config: TimetableConfig,
        now: ZonedDateTime,
        quietHours: QuietHoursConfig,
    ): TriggerPlan? {
        if (!config.preClassReminderEnabled || config.courses.isEmpty()) return null
        val lead = config.preClassLeadMinutes.coerceIn(5, 60).toLong()
        val threshold = now.minusSeconds(30)
        for (offset in 0..7) {
            val date = now.toLocalDate().plusDays(offset.toLong())
            val sessions = sessionsForDate(config, date)
            for (s in sessions) {
                val classStart = date.atTime(s.startTime).atZone(now.zone)
                val rawTrigger = classStart.minusMinutes(lead)
                if (!rawTrigger.isAfter(threshold)) continue
                val (adjusted, deferred) = ReminderEngine.applyQuietHours(rawTrigger, quietHours)
                if (deferred && adjusted.isAfter(classStart)) continue
                val roomPart = if (s.entry.room.isNotBlank()) " · 教室 ${s.entry.room}" else ""
                val title = "课前提醒：${s.entry.name}"
                val body = "${s.startLabel}-${s.endLabel}（第${s.entry.startNode}-${s.entry.endNode}节$roomPart）"
                val itemId = "${s.date}_${s.entry.id}"
                return TriggerPlan(
                    kind = ReminderKind.COURSE,
                    itemId = itemId,
                    title = title,
                    body = body,
                    triggerAtMillis = adjusted.toInstant().toEpochMilli(),
                    triggerLabel = ReminderEngine.formatTriggerLabel(adjusted) + if (deferred) "（安静时段顺延）" else "",
                    deferredByQuietHours = deferred,
                    autoExecute = false,
                    domain = "learning",
                )
            }
        }
        return null
    }
}

internal object TimetableImporter {
    private val compactJson = Json { ignoreUnknownKeys = true }
    private val recoveryBlockRegex = Regex("<!--\\s*PA_TIMETABLE_JSON\\s*\\n([\\s\\S]*?)\\n-->")

    fun autoImport(rawText: String, fileName: String = ""): Result<TimetableConfig> {
        val text = rawText.removePrefix("\uFEFF").trim()
        if (text.isBlank()) return Result.failure(IllegalArgumentException("文件内容为空"))

        recoveryBlockRegex.find(text)?.let { match ->
            val recovered = runCatching { compactJson.decodeFromString<TimetableConfig>(match.groupValues[1].trim()) }
            if (recovered.isSuccess && recovered.getOrThrow().courses.isNotEmpty()) {
                return recovered
            }
        }

        val lowerName = fileName.trim().lowercase(Locale.US)
        if (lowerName.endsWith(".ics") || text.contains("BEGIN:VCALENDAR", ignoreCase = true)) {
            return parseIcsCalendar(text)
        }
        return parseWakeUpSchedule(text)
    }

    fun parseWakeUpSchedule(rawText: String): Result<TimetableConfig> = runCatching {
        val clean = rawText.removePrefix("\uFEFF").trim()
        require(clean.isNotBlank()) { "WakeUp 课表内容为空" }

        // Single JSON object variant (some community tools / exports wrap everything in one JSON object)
        if (clean.startsWith("{")) {
            val obj = compactJson.parseToJsonElement(clean) as? JsonObject
            if (obj != null && (obj["courses"] is JsonArray || obj["tableName"] != null)) {
                return@runCatching parseSingleJsonWakeUp(obj)
            }
        }

        // Standard WakeUp 5-line text export:
        // line[0] = courseConfig / table settings OR timeNodes JSON array (varies slightly across WakeUp versions; inspect element shape!)
        val lines = clean.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var metaObj: JsonObject? = null
        var timeArray: JsonArray? = null
        var courseArray: JsonArray? = null
        var detailArray: JsonArray? = null

        for (line in lines) {
            val el = runCatching { compactJson.parseToJsonElement(line) }.getOrNull() ?: continue
            when (el) {
                is JsonObject -> {
                    if (el["startDate"] != null || el["tableName"] != null || el["maxWeek"] != null || el["nodes"] != null) {
                        metaObj = el
                    }
                }
                is JsonArray -> {
                    val first = el.firstOrNull() as? JsonObject ?: continue
                    when {
                        first["startTime"] != null && first["node"] != null -> {
                            // Keep the active time table (usually first timeNodes array or matching table)
                            if (timeArray == null || first.str("startTime") != "08:00" || el.size >= 4) {
                                // Only take the first matching non-empty time list unless empty
                                if (timeArray == null) timeArray = el
                            }
                        }
                        first["courseName"] != null && first["day"] == null -> {
                            if (courseArray == null) courseArray = el
                        }
                        first["day"] != null && first["startNode"] != null -> {
                            detailArray = el
                        }
                        first["courses"] is JsonArray -> {
                            // Nested edge case
                        }
                    }
                }
                else -> {}
            }
        }

        // Also handle standard exact WakeUp 5-line order when timeTable list wraps time nodes with timeTable==1
        if (timeArray == null) {
            for (line in lines) {
                val arr = runCatching { compactJson.parseToJsonElement(line) as? JsonArray }.getOrNull() ?: continue
                if (arr.any { (it as? JsonObject)?.containsKey("startTime") == true }) {
                    timeArray = arr
                    break
                }
            }
        }

        val parsedSlots = mutableListOf<TimetableSectionSlot>()
        if (timeArray != null) {
            val targetTimeTableId = metaObj?.int("timeTable") ?: 1
            val candidates = timeArray.mapNotNull { it as? JsonObject }
            val filtered = candidates.filter { obj ->
                val tt = obj.int("timeTable")
                tt == null || tt == targetTimeTableId
            }.ifEmpty { candidates }
            for (obj in filtered) {
                val node = obj.int("node") ?: continue
                val startT = obj.str("startTime").trim()
                val endT = obj.str("endTime").trim()
                if (node in 1..24 && TimetableCalculator.parseFlexibleTime(startT) != null && TimetableCalculator.parseFlexibleTime(endT) != null) {
                    if (parsedSlots.none { it.node == node }) {
                        parsedSlots += TimetableSectionSlot(node, normalizeHm(startT), normalizeHm(endT))
                    }
                }
            }
        }
        val finalSlots = if (parsedSlots.isNotEmpty()) {
            parsedSlots.sortedBy { it.node }
        } else {
            defaultTimetableTimeSlots()
        }

        val courseMetaById = mutableMapOf<Int, JsonObject>()
        courseArray?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            val id = obj.int("id") ?: return@forEach
            courseMetaById[id] = obj
        }

        val entries = mutableListOf<TimetableCourseEntry>()
        detailArray?.forEachIndexed { idx, el ->
            val obj = el as? JsonObject ?: return@forEachIndexed
            val refId = obj.int("id")
            val defObj = refId?.let { courseMetaById[it] }
            val courseName = obj.str("courseName").ifBlank { defObj?.str("courseName").orEmpty() }
                .ifBlank { obj.str("name") }.trim()
            if (courseName.isBlank()) return@forEachIndexed
            val day = (obj.int("day") ?: obj.int("dayOfWeek") ?: 1).coerceIn(1, 7)
            val startNode = (obj.int("startNode") ?: 1).coerceIn(1, 24)
            val step = (obj.int("step") ?: obj.int("endNode")?.let { it - startNode + 1 } ?: 2).coerceIn(1, 12)
            val startWeek = (obj.int("startWeek") ?: 1).coerceIn(1, 40)
            val endWeek = (obj.int("endWeek") ?: 16).coerceIn(startWeek, 40)
            val weekType = (obj.int("type") ?: obj.int("weekType") ?: 0).coerceIn(0, 2)
            val room = obj.str("room").ifBlank { obj.str("position") }.trim()
            val teacher = obj.str("teacher").trim()
            val color = pickCourseColorHex(courseName, defObj?.str("color").orEmpty().ifBlank { obj.str("color") })
            val note = defObj?.str("note").orEmpty().ifBlank { obj.str("note") }.trim()
            entries += TimetableCourseEntry(
                id = "wu_${refId ?: idx}_${day}_${startNode}_${startWeek}_$idx",
                name = courseName.take(60),
                room = room.take(60),
                teacher = teacher.take(40),
                dayOfWeek = day,
                startNode = startNode,
                step = step,
                startWeek = startWeek,
                endWeek = endWeek,
                weekType = weekType,
                colorHex = color,
                note = note.take(120),
            )
        }

        // Fallback if there was only courseArray where courses already contained day/startNode directly
        if (entries.isEmpty() && courseArray != null) {
            courseArray.forEachIndexed { idx, el ->
                val obj = el as? JsonObject ?: return@forEachIndexed
                val courseName = obj.str("courseName").ifBlank { obj.str("name") }.trim()
                val startNode = obj.int("startNode") ?: return@forEachIndexed
                if (courseName.isBlank()) return@forEachIndexed
                val day = (obj.int("day") ?: 1).coerceIn(1, 7)
                val step = (obj.int("step") ?: obj.int("endNode")?.let { it - startNode + 1 } ?: 2).coerceIn(1, 12)
                val sw = (obj.int("startWeek") ?: 1).coerceIn(1, 40)
                val ew = (obj.int("endWeek") ?: 16).coerceIn(sw, 40)
                entries += TimetableCourseEntry(
                    id = "wu_flat_$idx",
                    name = courseName.take(60),
                    room = obj.str("room").ifBlank { obj.str("position") }.trim().take(60),
                    teacher = obj.str("teacher").trim().take(40),
                    dayOfWeek = day,
                    startNode = startNode.coerceIn(1, 24),
                    step = step,
                    startWeek = sw,
                    endWeek = ew,
                    weekType = (obj.int("type") ?: 0).coerceIn(0, 2),
                    colorHex = pickCourseColorHex(courseName, obj.str("color")),
                    note = obj.str("note").trim().take(120),
                )
            }
        }

        require(entries.isNotEmpty()) { "未从 WakeUp 文件中解析到有效课程数据，请确认导出文件内容完整。" }

        val termName = metaObj?.str("tableName")?.trim().orEmpty().ifBlank { "WakeUp 导入课表" }.take(40)
        val rawStartDate = metaObj?.str("startDate")?.trim().orEmpty()
        val normalizedStartDate = TimetableCalculator.parseFlexibleDate(rawStartDate)
            ?.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            ?.toString()
            ?: defaultSemesterMonday()
        val maxWeek = (metaObj?.int("maxWeek") ?: entries.maxOfOrNull { it.endWeek } ?: 20).coerceIn(1, 40)
        val maxNodes = (metaObj?.int("nodes") ?: entries.maxOfOrNull { it.endNode } ?: finalSlots.size).coerceIn(4, 20)
        val showWeekend = (metaObj?.bool("showSat") != false) || (metaObj?.bool("showSun") != false) ||
            entries.any { it.dayOfWeek >= 6 }
        val showOther = metaObj?.bool("showOtherWeekCourse") ?: metaObj?.bool("showNotThisWeek") ?: true

        TimetableConfig(
            termName = termName,
            startDate = normalizedStartDate,
            maxWeek = maxWeek,
            maxNodes = maxNodes,
            showWeekend = showWeekend,
            showOtherWeekCourses = showOther,
            timeSlots = finalSlots,
            courses = deduplicateCourses(entries),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseSingleJsonWakeUp(obj: JsonObject): TimetableConfig {
        val termName = obj.str("tableName").trim().ifBlank { "导入课表" }.take(40)
        val startDate = TimetableCalculator.parseFlexibleDate(obj.str("startDate"))
            ?.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            ?.toString()
            ?: defaultSemesterMonday()
        val slots = ((obj["timeSlots"] as? JsonArray) ?: (obj["timeNodes"] as? JsonArray))
            ?.mapNotNull { it as? JsonObject }
            ?.mapNotNull { s ->
                val n = s.int("node") ?: return@mapNotNull null
                val st = s.str("startTime").trim()
                val et = s.str("endTime").trim()
                if (TimetableCalculator.parseFlexibleTime(st) != null && TimetableCalculator.parseFlexibleTime(et) != null) {
                    TimetableSectionSlot(n, normalizeHm(st), normalizeHm(et))
                } else null
            }.orEmpty().ifEmpty { defaultTimetableTimeSlots() }
        val coursesArr = obj["courses"] as? JsonArray ?: JsonArray(emptyList())
        val entries = coursesArr.mapIndexedNotNull { idx, el ->
            val c = el as? JsonObject ?: return@mapIndexedNotNull null
            val name = c.str("name").ifBlank { c.str("courseName") }.trim()
            if (name.isBlank()) return@mapIndexedNotNull null
            val day = (c.int("day") ?: c.int("dayOfWeek") ?: 1).coerceIn(1, 7)
            val startNode = (c.int("startNode") ?: 1).coerceIn(1, 24)
            val endNodeRaw = c.int("endNode")
            val step = (c.int("step") ?: endNodeRaw?.let { it - startNode + 1 } ?: 2).coerceIn(1, 12)
            val sw = (c.int("startWeek") ?: 1).coerceIn(1, 40)
            val ew = (c.int("endWeek") ?: 16).coerceIn(sw, 40)
            TimetableCourseEntry(
                id = "json_${idx}_${day}_$startNode",
                name = name.take(60),
                room = c.str("position").ifBlank { c.str("room") }.trim().take(60),
                teacher = c.str("teacher").trim().take(40),
                dayOfWeek = day,
                startNode = startNode,
                step = step,
                startWeek = sw,
                endWeek = ew,
                weekType = (c.int("type") ?: c.int("weekType") ?: 0).coerceIn(0, 2),
                colorHex = pickCourseColorHex(name, c.str("color")),
                note = c.str("note").trim().take(120),
            )
        }
        require(entries.isNotEmpty()) { "JSON 中未包含有效课程条目" }
        val maxWeek = (obj.int("maxWeek") ?: entries.maxOfOrNull { it.endWeek } ?: 20).coerceIn(1, 40)
        val maxNodes = (obj.int("nodes") ?: entries.maxOfOrNull { it.endNode } ?: 12).coerceIn(4, 20)
        return TimetableConfig(
            termName = termName,
            startDate = startDate,
            maxWeek = maxWeek,
            maxNodes = maxNodes,
            showWeekend = entries.any { it.dayOfWeek >= 6 } || (obj.bool("showWeekend") != false),
            timeSlots = slots.sortedBy { it.node },
            courses = deduplicateCourses(entries),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private data class IcsOccurrence(
        val summary: String,
        val location: String,
        val description: String,
        val date: LocalDate,
        val startTime: LocalTime,
        val endTime: LocalTime,
    )

    fun parseIcsCalendar(rawText: String): Result<TimetableConfig> = runCatching {
        val normalized = rawText.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        // Unfold RFC 5545 folded lines
        val unfolded = normalized.replace(Regex("\n[ \t]"), "")
        val lines = unfolded.lines()

        var calName = ""
        val occurrences = mutableListOf<IcsOccurrence>()
        var inEvent = false
        var summary = ""
        var location = ""
        var description = ""
        var dtStartRaw = ""
        var dtEndRaw = ""
        var rruleRaw = ""

        fun resetEvent() {
            summary = ""; location = ""; description = ""
            dtStartRaw = ""; dtEndRaw = ""; rruleRaw = ""
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.equals("BEGIN:VEVENT", ignoreCase = true)) {
                inEvent = true
                resetEvent()
                continue
            }
            if (trimmed.equals("END:VEVENT", ignoreCase = true)) {
                inEvent = false
                val startDt = parseIcsDateTime(dtStartRaw)
                val endDt = parseIcsDateTime(dtEndRaw) ?: startDt?.plusMinutes(90)
                if (startDt != null && endDt != null && summary.isNotBlank()) {
                    val sTime = startDt.toLocalTime()
                    val eTime = endDt.toLocalTime().let { et -> if (et.isAfter(sTime)) et else sTime.plusMinutes(90) }
                    val expandedDates = expandIcsDates(startDt.toLocalDate(), rruleRaw)
                    for (d in expandedDates) {
                        occurrences += IcsOccurrence(
                            summary = unescapeIcsText(summary).take(60),
                            location = unescapeIcsText(location).take(60),
                            description = unescapeIcsText(description).take(120),
                            date = d,
                            startTime = sTime,
                            endTime = eTime,
                        )
                    }
                }
                continue
            }
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue
            val propPart = trimmed.substring(0, colon)
            val propName = propPart.substringBefore(';').uppercase(Locale.US)
            val value = trimmed.substring(colon + 1)
            if (!inEvent) {
                if (propName == "X-WR-CALNAME" && calName.isBlank()) {
                    calName = unescapeIcsText(value).take(40)
                }
                continue
            }
            when (propName) {
                "SUMMARY" -> summary = value
                "LOCATION" -> location = value
                "DESCRIPTION" -> description = value
                "DTSTART" -> dtStartRaw = "$propPart:$value"
                "DTEND" -> dtEndRaw = "$propPart:$value"
                "RRULE" -> rruleRaw = value
            }
        }

        require(occurrences.isNotEmpty()) { "未从 .ics 文件中解析到有效课程日程（VEVENT）。" }

        val minDate = occurrences.minOf { it.date }
        val startMonday = minDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val slots = defaultTimetableTimeSlots().toMutableList()
        val timePairToNodeRange = mutableMapOf<Pair<LocalTime, LocalTime>, Pair<Int, Int>>()

        // Try mapping to standard slots first; synthesize custom slots if class times differ significantly
        val uniqueTimePairs = occurrences.map { it.startTime to it.endTime }.distinct()
            .sortedBy { it.first }
        for ((sTime, eTime) in uniqueTimePairs) {
            val sMatch = slots.minByOrNull { slot ->
                val t = TimetableCalculator.parseFlexibleTime(slot.startTime) ?: sTime
                kotlin.math.abs(ChronoUnit.MINUTES.between(t, sTime))
            }
            val eMatch = slots.minByOrNull { slot ->
                val t = TimetableCalculator.parseFlexibleTime(slot.endTime) ?: eTime
                kotlin.math.abs(ChronoUnit.MINUTES.between(t, eTime))
            }
            val sDiff = sMatch?.let {
                val t = TimetableCalculator.parseFlexibleTime(it.startTime) ?: sTime
                kotlin.math.abs(ChronoUnit.MINUTES.between(t, sTime))
            } ?: 999L
            val eDiff = eMatch?.let {
                val t = TimetableCalculator.parseFlexibleTime(it.endTime) ?: eTime
                kotlin.math.abs(ChronoUnit.MINUTES.between(t, eTime))
            } ?: 999L
            if (sMatch != null && eMatch != null && sDiff <= 15L && eDiff <= 15L && eMatch.node >= sMatch.node) {
                timePairToNodeRange[sTime to eTime] = sMatch.node to (eMatch.node - sMatch.node + 1)
            } else {
                // Allocate or reuse closest startNode
                val startNode = sMatch?.node ?: 1
                val approxStep = ((ChronoUnit.MINUTES.between(sTime, eTime) + 25L) / 50L).toInt().coerceIn(1, 4)
                val endNode = (startNode + approxStep - 1).coerceAtMost(slots.size.coerceAtLeast(12))
                val idxS = slots.indexOfFirst { it.node == startNode }
                if (idxS >= 0) {
                    slots[idxS] = slots[idxS].copy(startTime = sTime.format(DateTimeFormatter.ofPattern("HH:mm")))
                }
                val idxE = slots.indexOfFirst { it.node == endNode }
                if (idxE >= 0 && endNode == startNode) {
                    slots[idxE] = slots[idxE].copy(endTime = eTime.format(DateTimeFormatter.ofPattern("HH:mm")))
                }
                timePairToNodeRange[sTime to eTime] = startNode to (endNode - startNode + 1).coerceAtLeast(1)
            }
        }

        val hmFmt = DateTimeFormatter.ofPattern("HH:mm")
        val grouped = occurrences.groupBy { occ ->
            listOf(occ.summary, occ.location, occ.date.dayOfWeek.value.toString(), occ.startTime.format(hmFmt), occ.endTime.format(hmFmt))
                .joinToString("|")
        }

        val entries = grouped.values.mapIndexed { idx, group ->
            val rep = group.first()
            val dow = rep.date.dayOfWeek.value
            val (startNode, step) = timePairToNodeRange[rep.startTime to rep.endTime] ?: (1 to 2)
            val weeks = group.map { occ ->
                (Math.floorDiv(ChronoUnit.DAYS.between(startMonday, occ.date), 7L).toInt() + 1).coerceAtLeast(1)
            }.distinct().sorted()
            val minW = weeks.first()
            val maxW = weeks.last()
            val isContiguousEvery = weeks == (minW..maxW).toList()
            val isContiguousOdd = weeks == (minW..maxW).filter { it % 2 == 1 }
            val isContiguousEven = weeks == (minW..maxW).filter { it % 2 == 0 }
            val (weekType, customWeeks) = when {
                isContiguousEvery -> 0 to emptyList()
                isContiguousOdd -> 1 to emptyList()
                isContiguousEven -> 2 to emptyList()
                else -> 0 to weeks
            }
            val parsedTeacher = Regex("(?:教师|老师|Teacher)[：:\\s]+([^\\s,;\\n]+)", RegexOption.IGNORE_CASE)
                .find(rep.description)?.groupValues?.get(1).orEmpty()
            TimetableCourseEntry(
                id = "ics_${idx}_${dow}_$startNode",
                name = rep.summary,
                room = rep.location,
                teacher = parsedTeacher.take(40),
                dayOfWeek = dow,
                startNode = startNode,
                step = step,
                startWeek = minW,
                endWeek = maxW,
                weekType = weekType,
                customWeeks = customWeeks,
                colorHex = pickCourseColorHex(rep.summary),
                note = rep.description,
            )
        }

        val maxWeek = (entries.maxOfOrNull { it.endWeek } ?: 20).coerceIn(1, 40)
        TimetableConfig(
            termName = calName.ifBlank { "ICS 导入课表" },
            startDate = startMonday.toString(),
            maxWeek = maxWeek,
            maxNodes = entries.maxOfOrNull { it.endNode }?.coerceIn(8, 16) ?: 12,
            showWeekend = entries.any { it.dayOfWeek >= 6 },
            timeSlots = slots.sortedBy { it.node },
            courses = deduplicateCourses(entries),
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseIcsDateTime(propAndValue: String): LocalDateTime? {
        if (propAndValue.isBlank()) return null
        val value = propAndValue.substringAfterLast(':').trim()
        val utc = value.endsWith("Z", ignoreCase = true)
        val clean = value.removeSuffix("Z").removeSuffix("z")
        Regex("^(\\d{4})(\\d{2})(\\d{2})T(\\d{2})(\\d{2})(\\d{2})?$").matchEntire(clean)?.let { m ->
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            val h = m.groupValues[4].toInt()
            val mi = m.groupValues[5].toInt()
            val s = m.groupValues[6].toIntOrNull() ?: 0
            val ldt = runCatching { LocalDateTime.of(y, mo, d, h, mi, s) }.getOrNull() ?: return null
            return if (utc) {
                ldt.atZone(ZoneId.of("UTC")).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()
            } else ldt
        }
        return null
    }

    private fun expandIcsDates(startDate: LocalDate, rruleRaw: String): List<LocalDate> {
        if (rruleRaw.isBlank()) return listOf(startDate)
        val parts = rruleRaw.split(';').mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) kv.substring(0, idx).uppercase(Locale.US) to kv.substring(idx + 1).trim() else null
        }.toMap()
        val freq = parts["FREQ"]?.uppercase(Locale.US).orEmpty()
        if (freq != "WEEKLY") return listOf(startDate)
        val interval = (parts["INTERVAL"]?.toIntOrNull() ?: 1).coerceIn(1, 4)
        val count = (parts["COUNT"]?.toIntOrNull() ?: 30).coerceIn(1, 35)
        val untilDate = parts["UNTIL"]?.let { until ->
            val clean = until.take(8)
            if (clean.length == 8 && clean.all(Char::isDigit)) {
                runCatching {
                    LocalDate.of(clean.substring(0, 4).toInt(), clean.substring(4, 6).toInt(), clean.substring(6, 8).toInt())
                }.getOrNull()
            } else null
        }
        val out = mutableListOf<LocalDate>()
        var cur = startDate
        repeat(count) {
            if (untilDate != null && cur.isAfter(untilDate)) return out
            out += cur
            cur = cur.plusWeeks(interval.toLong())
        }
        return out.ifEmpty { listOf(startDate) }
    }

    private fun unescapeIcsText(raw: String): String = raw
        .replace("\\n", "\n")
        .replace("\\N", "\n")
        .replace("\\,", ",")
        .replace("\\;", ";")
        .replace("\\\\", "\\")
        .trim()

    private fun normalizeHm(hm: String): String {
        val parts = hm.split(':')
        val h = parts.getOrNull(0)?.toIntOrNull() ?: 8
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return "%02d:%02d".format(Locale.US, h.coerceIn(0, 23), m.coerceIn(0, 59))
    }

    private fun deduplicateCourses(list: List<TimetableCourseEntry>): List<TimetableCourseEntry> =
        list.distinctBy { "${it.name}|${it.room}|${it.dayOfWeek}|${it.startNode}|${it.step}|${it.startWeek}|${it.endWeek}|${it.weekType}|${it.customWeeks}" }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}

internal class TimetableStore(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val compactJson = Json { ignoreUnknownKeys = true }
    private val prettyJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun load(): TimetableConfig = synchronized(LOCK) {
        val raw = prefs.getString(KEY_CONFIG, null).orEmpty()
        if (raw.isBlank()) return@synchronized TimetableConfig()
        runCatching { compactJson.decodeFromString<TimetableConfig>(raw) }
            .getOrDefault(TimetableConfig())
    }

    fun save(config: TimetableConfig, syncExternal: Boolean = true): TimetableConfig {
        val stamped = config.copy(updatedAtMs = if (config.updatedAtMs > 0L) config.updatedAtMs else System.currentTimeMillis())
        synchronized(LOCK) {
            prefs.edit().putString(KEY_CONFIG, compactJson.encodeToString(stamped)).apply()
        }
        TimetableBus.notifyChanged()
        if (syncExternal) {
            runCatching { syncToLibraryMarkdown(stamped) }
            runCatching { TimetableWidgets.refreshAll(appContext) }
            runCatching { LocalReminderScheduler.syncAll(appContext) }
        }
        return stamped
    }

    fun upsertCourse(entry: TimetableCourseEntry): TimetableConfig {
        val cur = load()
        val id = entry.id.ifBlank { "c_${UUID.randomUUID().toString().take(8)}" }
        val normalized = entry.copy(
            id = id,
            name = entry.name.trim().take(60),
            room = entry.room.trim().take(60),
            teacher = entry.teacher.trim().take(40),
            colorHex = pickCourseColorHex(entry.name, entry.colorHex),
        )
        val idx = cur.courses.indexOfFirst { it.id == id }
        val nextCourses = if (idx >= 0) {
            cur.courses.toMutableList().apply { this[idx] = normalized }
        } else {
            cur.courses + normalized
        }
        val nextNodes = maxOf(cur.maxNodes, normalized.endNode).coerceIn(4, 20)
        val nextWeekend = cur.showWeekend || normalized.dayOfWeek >= 6
        return save(cur.copy(courses = nextCourses, maxNodes = nextNodes, showWeekend = nextWeekend, updatedAtMs = System.currentTimeMillis()))
    }

    fun deleteCourse(courseId: String): TimetableConfig {
        val cur = load()
        return save(cur.copy(courses = cur.courses.filterNot { it.id == courseId }, updatedAtMs = System.currentTimeMillis()))
    }

    fun updateWidgetTheme(theme: String): TimetableConfig {
        val clean = theme.takeIf { it in setOf("light", "dark", "glass") } ?: "light"
        val saved = save(load().copy(widgetTheme = clean, updatedAtMs = System.currentTimeMillis()), syncExternal = false)
        runCatching { TimetableWidgets.refreshAll(appContext) }
        return saved
    }

    fun updatePreClassReminder(enabled: Boolean, leadMinutes: Int? = null): TimetableConfig {
        val cur = load()
        val next = cur.copy(
            preClassReminderEnabled = enabled,
            preClassLeadMinutes = (leadMinutes ?: cur.preClassLeadMinutes).coerceIn(5, 60),
            updatedAtMs = System.currentTimeMillis(),
        )
        return save(next)
    }

    fun tryRecoverFromLibrary(localStore: LocalStore = LocalStore(appContext)): TimetableConfig? {
        val doc = runCatching { localStore.readFile(LIBRARY_PATH) }.getOrNull() ?: return null
        val content = (doc["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val parsed = TimetableImporter.autoImport(content, LIBRARY_PATH).getOrNull() ?: return null
        return save(parsed, syncExternal = false).also {
            runCatching { TimetableWidgets.refreshAll(appContext) }
            runCatching { LocalReminderScheduler.syncAll(appContext) }
        }
    }

    fun hasLibraryBackup(localStore: LocalStore = LocalStore(appContext)): Boolean =
        runCatching {
            val content = (localStore.readFile(LIBRARY_PATH)["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            content.contains("PA_TIMETABLE_JSON")
        }.getOrDefault(false)

    private fun syncToLibraryMarkdown(config: TimetableConfig) {
        val store = LocalStore(appContext)
        val existingRev = runCatching {
            (store.readFile(LIBRARY_PATH)["revision"] as? JsonPrimitive)?.contentOrNull
        }.getOrNull()
        val md = buildLibraryMarkdown(config)
        store.saveFile(LIBRARY_PATH, md, existingRev)
    }

    fun buildLibraryMarkdown(config: TimetableConfig): String = buildString {
        append("# ").append(config.termName).append("\n\n")
        append("- 开学周一：").append(config.startDate).append('\n')
        append("- 学期周数：1–").append(config.maxWeek).append(" 周\n")
        append("- 课前提醒：").append(if (config.preClassReminderEnabled) "开启（提前 ${config.preClassLeadMinutes} 分钟）" else "关闭").append("\n\n")
        if (config.courses.isEmpty()) {
            append("暂无课程记录。\n")
        } else {
            for (day in 1..7) {
                val dayCourses = config.courses.filter { it.dayOfWeek == day }.sortedBy { it.startNode }
                if (dayCourses.isEmpty()) continue
                append("## ").append(weekdayLabelCn(day)).append('\n')
                dayCourses.forEach { c ->
                    val (st, et) = TimetableCalculator.resolveTimes(config, c.startNode, c.step)
                    val hm = DateTimeFormatter.ofPattern("HH:mm")
                    val weekSpan = if (c.customWeeks.isNotEmpty()) {
                        "第${c.customWeeks.joinToString(",")}周"
                    } else {
                        "${c.startWeek}-${c.endWeek}周(${c.weekTypeLabel()})"
                    }
                    val roomPart = if (c.room.isNotBlank()) " · 教室 ${c.room}" else ""
                    val teacherPart = if (c.teacher.isNotBlank()) " · ${c.teacher}" else ""
                    append("- **${c.name}**：第${c.startNode}-${c.endNode}节 (${st.format(hm)}-${et.format(hm)}) · $weekSpan$roomPart$teacherPart\n")
                }
                append('\n')
            }
        }
        append("<!-- PA_TIMETABLE_JSON\n")
        append(prettyJson.encodeToString(config))
        append("\n-->\n")
    }

    fun compactSubtitle(now: LocalDate = LocalDate.now()): String {
        val cfg = load()
        if (cfg.courses.isEmpty()) return "未导入课表 · 支持 WakeUp / .ics 与桌面组件"
        val week = TimetableCalculator.currentWeekNumber(cfg, now)
        val weekLabel = if (week in 1..cfg.maxWeek) "第 $week 周" else if (week < 1) "未开学" else "已结课"
        val count = TimetableCalculator.sessionsForDate(cfg, now).size
        return "$weekLabel · 今日 $count 节课 · ${cfg.courses.size} 条课程"
    }

    companion object {
        private const val PREFS_NAME = "timetable_v1"
        private const val KEY_CONFIG = "timetable_config_json"
        const val LIBRARY_PATH = "learning/课程表.md"
        private val LOCK = Any()
    }
}

internal object TimetableChatHelper {
    private val MUTATING_OR_NON_LOOKUP_RE = Regex("提醒|定闹钟|修改|改成|删掉|删除|添加|加上|导入|怎么|如何|帮我写|写个|设计|记住|不要|别")
    private val TIMETABLE_QUERY_RE = Regex(
        "(?:课程表|课表|第几周|哪几节课|有什么课|有课吗|几节课|上课|下节课|下一节课|第一节课|早八|教室在哪)",
        RegexOption.IGNORE_CASE,
    )
    private val SCHEDULE_INJECT_RE = Regex(
        "(?:课程表|课表|今天|明天|后天|本周|这周|下周|周[一二三四五六日天]|星期[一二三四五六日天]|礼拜[一二三四五六日天]|有空|空闲|什么时候|排期|安排|约|冲突|上课|早八)",
        RegexOption.IGNORE_CASE,
    )

    fun isTimetableDirectQuery(message: String): Boolean {
        val clean = message.trim()
        if (clean.isEmpty() || clean.length > 48) return false
        if (MUTATING_OR_NON_LOOKUP_RE.containsMatchIn(clean)) return false
        return TIMETABLE_QUERY_RE.containsMatchIn(clean)
    }

    fun answerDirectQuery(
        config: TimetableConfig,
        message: String,
        now: LocalDateTime = LocalDateTime.now(),
    ): String {
        if (config.courses.isEmpty()) {
            return "当前还没有导入课程表。你可以前往 **「今日」页 → 今日课程** 或 **「设置 → 课程表与桌面组件」** 一键导入 WakeUp 课表或 `.ics` 日历文件。"
        }
        val clean = message.trim()
        val today = now.toLocalDate()
        val currentWeek = TimetableCalculator.currentWeekNumber(config, today)

        if (Regex("^(?:现在|今天|这周|本周)?(?:是)?第几周[？?。！!]?$").matches(clean)) {
            val todaySessions = TimetableCalculator.sessionsForDate(config, today)
            return buildString {
                append("当前是 **「${config.termName}」第 $currentWeek 周**（共 ${config.maxWeek} 周，开学周一：${config.startDate}）。\n\n")
                append("今日（${weekdayLabelCn(today.dayOfWeek.value)}）共 **${todaySessions.size}** 节课")
                if (todaySessions.isNotEmpty()) {
                    append("：\n")
                    todaySessions.forEach { s ->
                        append("- ${s.startLabel}-${s.endLabel} **${s.entry.name}**（第${s.entry.startNode}-${s.entry.endNode}节${if (s.entry.room.isNotBlank()) " · ${s.entry.room}" else ""}）\n")
                    }
                } else {
                    append("，今天没课！")
                }
            }.trimEnd() + "\n\n> 本回复由本地课表直接查询生成（未消耗对话 Token）。"
        }

        if (Regex("(?:下[一]?节|接下[来]?|正在上).{0,6}课|下一节课在哪").containsMatchIn(clean)) {
            val (session, ongoing) = TimetableCalculator.nextOrOngoingSession(config, now)
            return if (session != null) {
                val prefix = if (ongoing) "当前正在上课" else "今日下一节课"
                val roomPart = if (session.entry.room.isNotBlank()) "，教室 **${session.entry.room}**" else ""
                val teacherPart = if (session.entry.teacher.isNotBlank()) "（${session.entry.teacher}）" else ""
                "$prefix：**${session.entry.name}**$teacherPart，时间 **${session.startLabel}-${session.endLabel}**（第${session.entry.startNode}-${session.entry.endNode}节）$roomPart。\n\n> 本回复由本地课表直接查询生成（未消耗对话 Token）。"
            } else {
                val tomorrow = today.plusDays(1)
                val tmrList = TimetableCalculator.sessionsForDate(config, tomorrow)
                if (tmrList.isEmpty()) {
                    "今天剩余时间及明天（${weekdayLabelCn(tomorrow.dayOfWeek.value)}）均已无课，可以放心安排其他事！\n\n> 本回复由本地课表直接查询生成（未消耗对话 Token）。"
                } else {
                    "今天已全部下课。明日（${weekdayLabelCn(tomorrow.dayOfWeek.value)}）共有 **${tmrList.size}** 节课，第一节是 **${tmrList.first().startLabel} ${tmrList.first().entry.name}**${if (tmrList.first().entry.room.isNotBlank()) "（${tmrList.first().entry.room}）" else ""}。\n\n> 本回复由本地课表直接查询生成（未消耗对话 Token）。"
                }
            }
        }

        val targetDate = resolveQueryDate(clean, today)
        if (targetDate != null) {
            val w = TimetableCalculator.currentWeekNumber(config, targetDate)
            var list = TimetableCalculator.sessionsForDate(config, targetDate)
            val periodLabel = when {
                clean.contains("上午") || clean.contains("早") -> {
                    list = list.filter { it.entry.startNode <= 4 }
                    "上午"
                }
                clean.contains("下午") -> {
                    list = list.filter { it.entry.startNode in 5..8 }
                    "下午"
                }
                clean.contains("晚上") || clean.contains("晚间") -> {
                    list = list.filter { it.entry.startNode >= 9 }
                    "晚上"
                }
                else -> ""
            }
            val dayLabel = "${targetDate}（${weekdayLabelCn(targetDate.dayOfWeek.value)} · 第 $w 周）"
            return buildString {
                append("### $dayLabel ${periodLabel}课表\n\n")
                if (list.isEmpty()) {
                    append("暂无课程安排。")
                } else {
                    list.forEach { s ->
                        val roomPart = if (s.entry.room.isNotBlank()) " · ${s.entry.room}" else ""
                        val teacherPart = if (s.entry.teacher.isNotBlank()) " · ${s.entry.teacher}" else ""
                        append("- **${s.entry.name}**：${s.startLabel}-${s.endLabel}（第${s.entry.startNode}-${s.entry.endNode}节$roomPart$teacherPart）\n")
                    }
                }
                append("\n> 本回复由本地课表直接查询生成（未消耗对话 Token），可在「设置 → 课程表与桌面组件」查看整周网格。")
            }
        }

        // Whole current/next week summary
        val askNextWeek = clean.contains("下周")
        val targetWeek = if (askNextWeek) currentWeek + 1 else currentWeek
        return buildString {
            append("### ${config.termName} · 第 $targetWeek 周课表\n\n")
            var total = 0
            for (d in 1..7) {
                val daySessions = TimetableCalculator.sessionsForDate(config, TimetableCalculator.dateFor(config, targetWeek, d))
                if (daySessions.isEmpty()) continue
                total += daySessions.size
                val summary = daySessions.joinToString("；") { "${it.startLabel} ${it.entry.name}" + if (it.entry.room.isNotBlank()) "(${it.entry.room})" else "" }
                append("- **${weekdayLabelCn(d)}**：$summary\n")
            }
            if (total == 0) append("本周暂无课程。")
            append("\n> 本回复由本地课表直接查询生成（未消耗对话 Token）。")
        }
    }

    private fun resolveQueryDate(clean: String, today: LocalDate): LocalDate? = when {
        clean.contains("今天") || clean.contains("今日") -> today
        clean.contains("明天") || clean.contains("明日") -> today.plusDays(1)
        clean.contains("后天") -> today.plusDays(2)
        else -> {
            val nextPrefix = clean.contains("下周") || clean.contains("下星期") || clean.contains("下礼拜")
            val match = Regex("(?:周|星期|礼拜)([一二三四五六日天])").find(clean)
            if (match != null) {
                val dow = when (match.groupValues[1]) {
                    "一" -> 1
                    "二" -> 2
                    "三" -> 3
                    "四" -> 4
                    "五" -> 5
                    "六" -> 6
                    else -> 7
                }
                val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                monday.plusWeeks(if (nextPrefix) 1L else 0L).plusDays((dow - 1).toLong())
            } else null
        }
    }

    fun chatScheduleContextIfRelevant(context: Context, userMessage: String, now: LocalDate = LocalDate.now()): String {
        if (!SCHEDULE_INJECT_RE.containsMatchIn(userMessage)) return ""
        val cfg = TimetableStore(context).load()
        if (cfg.courses.isEmpty()) return ""
        return buildString {
            val week = TimetableCalculator.currentWeekNumber(cfg, now)
            append("【用户课程表近期安排（「${cfg.termName}」，当前第 $week 周）】\n")
            for (offset in 0..3) {
                val d = now.plusDays(offset.toLong())
                val sessions = TimetableCalculator.sessionsForDate(cfg, d)
                val line = if (sessions.isEmpty()) "无课" else sessions.joinToString("、") {
                    "${it.startLabel}-${it.endLabel} ${it.entry.name}" + if (it.entry.room.isNotBlank()) "(${it.entry.room})" else ""
                }
                append("- $d (${weekdayLabelCn(d.dayOfWeek.value)})：$line\n")
            }
        }.trimEnd()
    }

    fun briefingSummary(context: Context, period: String, now: LocalDate = LocalDate.now()): String {
        val cfg = TimetableStore(context).load()
        if (cfg.courses.isEmpty()) return ""
        val targetDate = if (period == "evening") now.plusDays(1) else now
        val label = if (period == "evening") "明日课程预告" else "今日课程安排"
        val week = TimetableCalculator.currentWeekNumber(cfg, targetDate)
        val sessions = TimetableCalculator.sessionsForDate(cfg, targetDate)
        return buildString {
            append("$label（${weekdayLabelCn(targetDate.dayOfWeek.value)} · 第${week}周）：")
            if (sessions.isEmpty()) {
                append("无课")
            } else {
                append(sessions.joinToString("；") { "${it.startLabel} ${it.entry.name}" + if (it.entry.room.isNotBlank()) "@${it.entry.room}" else "" })
            }
        }
    }
}
