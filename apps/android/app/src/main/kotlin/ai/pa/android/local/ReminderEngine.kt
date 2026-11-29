package ai.pa.android.local

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

internal enum class ReminderKind { TODO, SCHEDULE, BRIEFING, COURSE }

internal data class QuietHoursConfig(
    val enabled: Boolean = false,
    val start: String = "23:00",
    val end: String = "07:00",
)

internal data class TriggerPlan(
    val kind: ReminderKind,
    val itemId: String,
    val title: String,
    val body: String,
    val triggerAtMillis: Long,
    val triggerLabel: String,
    val deferredByQuietHours: Boolean = false,
    val autoExecute: Boolean = false,
    val domain: String = "life",
    val prompt: String = "",
) {
    val registryKey: String get() = "${kind.name}:$itemId"
}

internal data class TodoTriggerResolution(
    val triggerAt: ZonedDateTime?,
    val usedDefaultTime: Boolean = false,
    val reasonIfUnscheduled: String = "",
)

/**
 * Pure, deterministic scheduling & quiet-hours engine for R4 (CR-018: 1A / 2A / 3A).
 * Zero Android framework calls so every edge case is unit-testable with an explicit clock.
 */
internal object ReminderEngine {
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val hhmmRegex = Regex("^(?:[01][0-9]|2[0-3]):[0-5][0-9]$")

    fun isValidTimeHm(value: String): Boolean = hhmmRegex.matches(value.trim())

    fun parseTimeHm(value: String): LocalTime? {
        val clean = value.trim()
        if (!hhmmRegex.matches(clean)) return null
        val h = clean.substring(0, 2).toIntOrNull() ?: return null
        val m = clean.substring(3, 5).toIntOrNull() ?: return null
        return runCatching { LocalTime.of(h, m) }.getOrNull()
    }

    fun formatTriggerLabel(time: ZonedDateTime): String = time.format(dateTimeFormatter)

    /** Deduplication bucket per minute so duplicate alarms or reboot reschedules never double-fire. */
    fun dedupKey(kind: ReminderKind, itemId: String, scheduledAtMillis: Long): String =
        "${kind.name}:$itemId:${scheduledAtMillis / 60_000L}"

    /** Parses lead time in minutes from reminder text (e.g. "提前30分钟", "提前1小时", "提前1天", "准时"). */
    fun parseLeadMinutes(reminderText: String): Long? {
        val text = reminderText.trim()
        if (text.isEmpty()) return 0L
        Regex("提前\\s*(\\d+)\\s*(?:分钟|分|min|mins|minutes?)", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val v = m.groupValues[1].toLongOrNull() ?: return null
            if (v in 0..10_080) return v
        }
        Regex("提前\\s*(\\d+)\\s*(?:小时|钟头|h|hr|hrs|hours?)", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val v = m.groupValues[1].toLongOrNull() ?: return null
            if (v in 0..168) return v * 60L
        }
        Regex("提前\\s*(\\d+)\\s*(?:天|日|d|days?)", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val v = m.groupValues[1].toLongOrNull() ?: return null
            if (v in 0..30) return v * 1_440L
        }
        if (Regex("准时|到时|当时|当天提醒|on\\s*time", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return 0L
        }
        return null
    }

    /**
     * Computes the exact next trigger time for a pending todo.
     * Snooze overrides due_at while still in the future.
     */
    fun computeTodoTrigger(
        dueAt: String,
        dueRaw: String,
        reminderText: String,
        now: ZonedDateTime,
        snoozeUntilMillis: Long? = null,
        createdAtIso: String = "",
    ): TodoTriggerResolution {
        if (snoozeUntilMillis != null && snoozeUntilMillis > now.toInstant().toEpochMilli()) {
            val snoozed = ZonedDateTime.ofInstant(Instant.ofEpochMilli(snoozeUntilMillis), now.zone)
            return TodoTriggerResolution(triggerAt = snoozed)
        }
        val trimmedRaw = dueRaw.trim()
        val effectiveDueAt = dueAt.trim().ifBlank {
            if (TodoTimeResolver.isRelativeDuration(trimmedRaw)) {
                val createdAnchor = runCatching { Instant.parse(createdAtIso.trim()).atZone(now.zone) }.getOrNull()
                if (createdAnchor != null) TodoTimeResolver.resolve(trimmedRaw, createdAnchor) else ""
            } else {
                TodoTimeResolver.resolve(trimmedRaw, now)
            }
        }
        if (effectiveDueAt.isBlank()) {
            return TodoTriggerResolution(null, reasonIfUnscheduled = "待补充具体日期时间")
        }
        val parsedDateTime = runCatching { LocalDateTime.parse(effectiveDueAt, dateTimeFormatter) }.getOrNull()
        val parsedDateOnly = if (parsedDateTime == null) runCatching { LocalDate.parse(effectiveDueAt, dateFormatter) }.getOrNull() else null
        if (parsedDateTime == null && parsedDateOnly == null) {
            return TodoTriggerResolution(null, reasonIfUnscheduled = "日期时间格式无法识别")
        }

        val explicitReminderClock = if (!reminderText.contains("提前")) parseClockInText(reminderText) else null
        val baseDateTime: LocalDateTime
        val usedDefault: Boolean
        if (parsedDateTime != null) {
            baseDateTime = if (explicitReminderClock != null) {
                LocalDateTime.of(parsedDateTime.toLocalDate(), explicitReminderClock)
            } else {
                parsedDateTime
            }
            usedDefault = false
        } else {
            val clock = explicitReminderClock ?: LocalTime.of(9, 0)
            baseDateTime = LocalDateTime.of(parsedDateOnly!!, clock)
            usedDefault = explicitReminderClock == null
        }

        val leadMinutes = if (explicitReminderClock != null) 0L else (parseLeadMinutes(reminderText) ?: 0L)
        val trigger = baseDateTime.minusMinutes(leadMinutes).atZone(now.zone)
        if (!trigger.isAfter(now.minusSeconds(30))) {
            return TodoTriggerResolution(null, usedDefaultTime = usedDefault, reasonIfUnscheduled = "提醒时间已过")
        }
        return TodoTriggerResolution(triggerAt = trigger, usedDefaultTime = usedDefault)
    }

    /**
     * Computes next trigger time for an active scheduled task and applies quiet hours deferral.
     * Returns (triggerAt, deferredByQuietHours).
     */
    fun computeNextScheduleTrigger(
        cadence: String,
        now: ZonedDateTime,
        quiet: QuietHoursConfig,
    ): Pair<ZonedDateTime?, Boolean> {
        val text = cadence.trim()
        if (text.isEmpty()) return null to false
        val threshold = now.plusSeconds(30)

        // 1. Interval cadence: "每 30 分钟", "每 2 小时"
        Regex("每\\s*(\\d+)\\s*(分钟|分|小时)").find(text)?.let { match ->
            val count = match.groupValues[1].toLongOrNull() ?: return null to false
            val unit = match.groupValues[2]
            if (count <= 0) return null to false
            val candidate = if (unit == "小时") {
                if (count > 168) return null to false
                now.plusHours(count).withSecond(0).withNano(0)
            } else {
                if (count > 1440) return null to false
                now.plusMinutes(count).withSecond(0).withNano(0)
            }
            val (adjusted, deferred) = applyQuietHours(candidate, quiet)
            return adjusted to deferred
        }

        val clock = parseClockInText(text) ?: defaultClockForCadence(text) ?: return null to false

        // 2. Monthly cadence: "每月 15 号", "每月1日"
        Regex("每月\\s*(\\d{1,2})\\s*[日号]?").find(text)?.let { match ->
            val desiredDay = match.groupValues[1].toIntOrNull()?.coerceIn(1, 31) ?: return null to false
            var monthAnchor = now.toLocalDate().withDayOfMonth(1)
            repeat(13) {
                val day = desiredDay.coerceAtMost(monthAnchor.lengthOfMonth())
                val candidate = monthAnchor.withDayOfMonth(day).atTime(clock).atZone(now.zone)
                if (candidate.isAfter(threshold)) {
                    val (adjusted, deferred) = applyQuietHours(candidate, quiet)
                    return adjusted to deferred
                }
                monthAnchor = monthAnchor.plusMonths(1)
            }
            return null to false
        }

        // 3. Workday / Weekend / Weekly cadence
        val targetDays = parseRecurringWeekdays(text)
        if (targetDays.isNotEmpty()) {
            var date = now.toLocalDate()
            repeat(8) {
                if (date.dayOfWeek in targetDays) {
                    val candidate = date.atTime(clock).atZone(now.zone)
                    if (candidate.isAfter(threshold)) {
                        val (adjusted, deferred) = applyQuietHours(candidate, quiet)
                        return adjusted to deferred
                    }
                }
                date = date.plusDays(1)
            }
            return null to false
        }

        // 4. Daily cadence or explicit clock time ("每天 09:00", "每晚 21:30", "08:30")
        val isDailyLike = Regex("每天|每日|每早|每晚|daily|every\\s+day", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
            parseClockInText(text) != null
        if (isDailyLike) {
            val todayCandidate = now.toLocalDate().atTime(clock).atZone(now.zone)
            val candidate = if (todayCandidate.isAfter(threshold)) todayCandidate else todayCandidate.plusDays(1)
            val (adjusted, deferred) = applyQuietHours(candidate, quiet)
            return adjusted to deferred
        }

        return null to false
    }

    /**
     * Computes next trigger time for Morning/Evening briefing and applies quiet hours deferral.
     */
    fun computeNextBriefingTrigger(
        timeHm: String,
        now: ZonedDateTime,
        quiet: QuietHoursConfig,
    ): Pair<ZonedDateTime?, Boolean> {
        val clock = parseTimeHm(timeHm) ?: return null to false
        val threshold = now.plusSeconds(30)
        val todayCandidate = now.toLocalDate().atTime(clock).atZone(now.zone)
        val candidate = if (todayCandidate.isAfter(threshold)) todayCandidate else todayCandidate.plusDays(1)
        val (adjusted, deferred) = applyQuietHours(candidate, quiet)
        return adjusted to deferred
    }

    /**
     * Defers non-urgent periodic reminders that land inside configured quiet hours to quiet-hours end.
     * Handles both overnight ranges (e.g. 23:00-07:00) and same-day ranges (e.g. 12:00-14:00).
     */
    fun applyQuietHours(triggerAt: ZonedDateTime, quiet: QuietHoursConfig): Pair<ZonedDateTime, Boolean> {
        if (!quiet.enabled) return triggerAt to false
        val start = parseTimeHm(quiet.start) ?: return triggerAt to false
        val end = parseTimeHm(quiet.end) ?: return triggerAt to false
        if (start == end) return triggerAt to false

        val localTime = triggerAt.toLocalTime()
        return if (start.isAfter(end)) {
            // Overnight range, e.g., 23:00 -> 07:00
            when {
                !localTime.isBefore(start) -> {
                    triggerAt.toLocalDate().plusDays(1).atTime(end).atZone(triggerAt.zone) to true
                }
                localTime.isBefore(end) -> {
                    triggerAt.toLocalDate().atTime(end).atZone(triggerAt.zone) to true
                }
                else -> triggerAt to false
            }
        } else {
            // Same-day range, e.g., 12:00 -> 14:00
            if (!localTime.isBefore(start) && localTime.isBefore(end)) {
                triggerAt.toLocalDate().atTime(end).atZone(triggerAt.zone) to true
            } else {
                triggerAt to false
            }
        }
    }

    fun isCurrentlyInQuietHours(now: ZonedDateTime, quiet: QuietHoursConfig): Boolean =
        applyQuietHours(now, quiet).second

    private fun defaultClockForCadence(text: String): LocalTime? = when {
        Regex("每早|每天早|早晨|清晨").containsMatchIn(text) -> LocalTime.of(8, 0)
        Regex("每晚|每天晚|睡前").containsMatchIn(text) -> LocalTime.of(21, 0)
        Regex("中午|午间").containsMatchIn(text) -> LocalTime.of(12, 0)
        Regex("每天|每日|每周|每星期|工作日|周末|每月").containsMatchIn(text) -> LocalTime.of(9, 0)
        else -> null
    }

    private fun parseRecurringWeekdays(text: String): Set<DayOfWeek> {
        if (text.contains("工作日") || Regex("\\bweekdays?\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
        }
        if (text.contains("周末") || Regex("\\bweekends?\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        }
        val matches = Regex("(?:每周|每星期|星期|周)([一二三四五六日天])").findAll(text)
        val days = mutableSetOf<DayOfWeek>()
        for (match in matches) {
            when (match.groupValues[1]) {
                "一" -> days += DayOfWeek.MONDAY
                "二" -> days += DayOfWeek.TUESDAY
                "三" -> days += DayOfWeek.WEDNESDAY
                "四" -> days += DayOfWeek.THURSDAY
                "五" -> days += DayOfWeek.FRIDAY
                "六" -> days += DayOfWeek.SATURDAY
                "日", "天" -> days += DayOfWeek.SUNDAY
            }
        }
        return days
    }

    internal fun parseClockInText(text: String): LocalTime? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val period = when {
            Regex("凌晨|半夜").containsMatchIn(clean) -> 1
            Regex("下午|傍晚|晚上|每晚|晚间|夜里|pm", RegexOption.IGNORE_CASE).containsMatchIn(clean) -> 3
            clean.contains("中午") -> 2
            Regex("早上|早晨|清晨|上午|每早|am", RegexOption.IGNORE_CASE).containsMatchIn(clean) -> 1
            else -> 0
        }
        fun adjustHour(raw: Int): Int? {
            if (raw !in 0..23) return null
            val adj = when (period) {
                1 -> if (raw == 12) 0 else raw
                2 -> if (raw in 1..10) raw + 12 else raw
                3 -> if (raw in 1..11) raw + 12 else raw
                else -> raw
            }
            return adj.takeIf { it in 0..23 }
        }

        // 1. am/pm: 9am, 9:30 pm
        Regex("\\b(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val rawH = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: 0
            if (rawH !in 1..12 || min !in 0..59) return null
            val pm = m.groupValues[3].equals("pm", ignoreCase = true)
            val h = when {
                pm && rawH < 12 -> rawH + 12
                !pm && rawH == 12 -> 0
                else -> rawH
            }
            return LocalTime.of(h, min)
        }

        // 2. Colon HH:mm or H:mm / H：mm
        Regex("(?<!\\d)(\\d{1,2})[:：](\\d{2})(?!\\d)").find(clean)?.let { m ->
            val rawH = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: return null
            val h = adjustHour(rawH) ?: return null
            if (min !in 0..59) return null
            return LocalTime.of(h, min)
        }

        // 3. Arabic clock: 9点, 9点半, 9点15分
        Regex("(?<!\\d)(\\d{1,2})\\s*[点时](?:\\s*(半|一刻|三刻|(\\d{1,2})\\s*分?))?").find(clean)?.let { m ->
            val rawH = m.groupValues[1].toIntOrNull() ?: return null
            val suffix = m.groupValues[2]
            val minDigits = m.groupValues[3]
            val min = when {
                suffix == "半" -> 30
                suffix == "一刻" -> 15
                suffix == "三刻" -> 45
                minDigits.isNotEmpty() -> minDigits.toIntOrNull() ?: return null
                else -> 0
            }
            val h = adjustHour(rawH) ?: return null
            if (min !in 0..59) return null
            return LocalTime.of(h, min)
        }

        // 4. Chinese numeral clock: 九点, 八点半
        Regex("(十二|十一|十|两|二|一|三|四|五|六|七|八|九)\\s*[点时](?:\\s*(半|一刻|三刻))?").find(clean)?.let { m ->
            val rawH = when (m.groupValues[1]) {
                "一" -> 1; "二", "两" -> 2; "三" -> 3; "四" -> 4; "五" -> 5; "六" -> 6
                "七" -> 7; "八" -> 8; "九" -> 9; "十" -> 10; "十一" -> 11; "十二" -> 12
                else -> return null
            }
            val min = when (m.groupValues[2]) {
                "半" -> 30; "一刻" -> 15; "三刻" -> 45; else -> 0
            }
            val h = adjustHour(rawH) ?: return null
            return LocalTime.of(h, min)
        }

        return null
    }
}
