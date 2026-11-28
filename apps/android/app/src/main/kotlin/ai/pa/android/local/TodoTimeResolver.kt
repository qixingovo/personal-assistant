package ai.pa.android.local

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/**
 * Pure, deterministic resolver for clear relative/explicit todo times.
 * Always preserves the user's original wording separately; returns "" for vague or ambiguous text.
 */
internal object TodoTimeResolver {
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val vaguePattern = Regex("改天|有空|抽空|找时间|回头|以后|尽快|待定|不确定|再说|看情况|someday|whenever|later|tbd", RegexOption.IGNORE_CASE)

    private val zhNumber = "(?:[一二三四五六七八九十两]+)"
    private val minuteOffsetRegex = Regex("(?<!\\d)(\\d{1,4}|$zhNumber)\\s*个?(?:分钟|分)(?:钟)?(?:以?后|之后|后)")
    private val hourMinuteOffsetRegex = Regex("(?<!\\d)(\\d{1,3}|$zhNumber)\\s*个?(?:小时|钟头)(?:零?(\\d{1,2}|$zhNumber)\\s*(?:分钟|分)?)?(?:以?后|之后|后)")
    private val halfHourPlusOffsetRegex = Regex("(?<!\\d)(\\d{1,2}|$zhNumber)\\s*个半(?:小时|钟头)(?:以?后|之后|后)")
    private val halfHourOffsetRegex = Regex("(?:半个?(?:小时|钟头))(?:以?后|之后|后)")
    private val quarterHourOffsetRegex = Regex("一刻钟(?:以?后|之后|后)")
    private val dayOffsetRegex = Regex("(?<!\\d)(\\d{1,3}|$zhNumber)\\s*(?:天|日)(?:以?后|之后|后)")
    private val enMinuteOffsetRegex = Regex("(?:\\bin\\s+(\\d{1,4})\\s*(?:mins?|minutes?)\\b|\\b(\\d{1,4})\\s*(?:mins?|minutes?)\\s+later\\b)", RegexOption.IGNORE_CASE)
    private val enHourOffsetRegex = Regex("(?:\\bin\\s+(\\d{1,3})\\s*(?:hrs?|hours?)\\b|\\b(\\d{1,3})\\s*(?:hrs?|hours?)\\s+later\\b)", RegexOption.IGNORE_CASE)
    private val enDayOffsetRegex = Regex("(?:\\bin\\s+(\\d{1,3})\\s*days?\\b|\\b(\\d{1,3})\\s*days?\\s+later\\b)", RegexOption.IGNORE_CASE)

    /**
     * Extracts the exact verbatim relative-duration substring from the user's message when the model
     * slightly paraphrased the due phrase (e.g. user wrote "32分钟之后", model emitted "32分钟后").
     */
    fun extractRelativeDurationSpan(source: String): String {
        val text = source.trim()
        if (text.isEmpty()) return ""
        val patterns = listOf(
            halfHourPlusOffsetRegex,
            halfHourOffsetRegex,
            quarterHourOffsetRegex,
            hourMinuteOffsetRegex,
            minuteOffsetRegex,
            enHourOffsetRegex,
            enMinuteOffsetRegex,
            dayOffsetRegex,
            enDayOffsetRegex,
        )
        for (pattern in patterns) {
            pattern.find(text)?.value?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    /**
     * Extracts the exact verbatim resolvable time span from a user utterance (relative countdown,
     * explicit date, or relative day + clock time). Only returns spans accepted by [resolve].
     */
    fun extractTimeSpan(source: String, now: ZonedDateTime = ZonedDateTime.now()): String {
        val text = source.trim()
        if (text.isEmpty() || vaguePattern.containsMatchIn(text)) return ""
        val optionalClock = "(?:\\s*(?:凌晨|清晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里|今晚|明早|明晚))?(?:\\s*(?:\\d{1,2}[:：]\\d{2}|\\d{1,2}\\s*[点时](?:\\s*(?:半|一刻|三刻|\\d{1,2}\\s*分?))?|$zhNumber\\s*[点时](?:\\s*(?:半|一刻|三刻|$zhNumber\\s*分?))?|\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)))?"
        val dayOffsetWithClock = Regex("(?<!\\d)(?:\\d{1,3}|$zhNumber)\\s*(?:天|日)(?:以?后|之后|后)$optionalClock", RegexOption.IGNORE_CASE)
        val fullDateWithClock = Regex("\\d{4}[-/年]\\d{1,2}[-/月]\\d{1,2}日?$optionalClock", RegexOption.IGNORE_CASE)
        val monthDayWithClock = Regex("\\d{1,2}月\\d{1,2}[日号]$optionalClock", RegexOption.IGNORE_CASE)
        val relativeDayWithClock = Regex("(?:大后天|后天|明天|明日|明早|明晚|今天|今日|今早|今晚|(?:本周|这周|本星期|这星期|下周|下星期|星期|周)[一二三四五六日天]|\\bday\\s+after\\s+tomorrow\\b|\\btomorrow\\b|\\btoday\\b|\\btonight\\b)$optionalClock", RegexOption.IGNORE_CASE)

        val candidates = buildList {
            dayOffsetWithClock.find(text)?.value?.trim()?.let { add(it) }
            extractRelativeDurationSpan(text).takeIf { it.isNotEmpty() }?.let { add(it) }
            fullDateWithClock.find(text)?.value?.trim()?.let { add(it) }
            monthDayWithClock.find(text)?.value?.trim()?.let { add(it) }
            relativeDayWithClock.find(text)?.value?.trim()?.let { add(it) }
        }
        return candidates.firstOrNull { resolve(it, now).isNotBlank() }.orEmpty()
    }

    /** Formats device local date, time, Chinese weekday, and timezone for model system context. */
    fun formatDeviceTimeContext(now: ZonedDateTime = ZonedDateTime.now()): String {
        val weekday = when (now.dayOfWeek) {
            DayOfWeek.MONDAY -> "星期一"
            DayOfWeek.TUESDAY -> "星期二"
            DayOfWeek.WEDNESDAY -> "星期三"
            DayOfWeek.THURSDAY -> "星期四"
            DayOfWeek.FRIDAY -> "星期五"
            DayOfWeek.SATURDAY -> "星期六"
            DayOfWeek.SUNDAY -> "星期日"
        }
        val offset = now.offset.id.let { if (it == "Z") "+00:00" else it }
        return "${now.format(dateTimeFormatter)}（$weekday，时区：${now.zone.id} UTC$offset）"
    }

    /** True when the raw expression is a relative countdown offset like "两分钟后" or "半小时后". */
    fun isRelativeDuration(rawDue: String): Boolean {
        val text = rawDue.trim()
        if (text.isEmpty() || vaguePattern.containsMatchIn(text)) return false
        return halfHourPlusOffsetRegex.containsMatchIn(text) ||
            halfHourOffsetRegex.containsMatchIn(text) ||
            quarterHourOffsetRegex.containsMatchIn(text) ||
            hourMinuteOffsetRegex.containsMatchIn(text) ||
            minuteOffsetRegex.containsMatchIn(text) ||
            dayOffsetRegex.containsMatchIn(text) ||
            enMinuteOffsetRegex.containsMatchIn(text) ||
            enHourOffsetRegex.containsMatchIn(text) ||
            enDayOffsetRegex.containsMatchIn(text)
    }

    fun resolve(rawDue: String, now: ZonedDateTime = ZonedDateTime.now()): String {
        val text = rawDue.trim()
        if (text.isEmpty() || vaguePattern.containsMatchIn(text)) return ""
        val today = now.toLocalDate()

        // 0. Relative duration offsets: "两分钟后", "2分钟后", "半小时后", "1小时30分钟后", "三天后上午9点"
        resolveRelativeDuration(text, now)?.let { return it }

        // 1. Explicit ISO / slash / Chinese full date: YYYY-MM-DD, YYYY/MM/DD, YYYY年M月D日
        val fullDateMatch = Regex("(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})日?").find(text)
        if (fullDateMatch != null) {
            val year = fullDateMatch.groupValues[1].toIntOrNull() ?: return ""
            val month = fullDateMatch.groupValues[2].toIntOrNull() ?: return ""
            val day = fullDateMatch.groupValues[3].toIntOrNull() ?: return ""
            val date = safeDate(year, month, day) ?: return ""
            val rest = text.removeRange(fullDateMatch.range)
            return formatResult(date, parseTimeOfDay(rest, text) ?: defaultPeriodClock(text))
        }

        // 2. Chinese month-day without year: M月D日 / M月D号
        val monthDayMatch = Regex("(\\d{1,2})月(\\d{1,2})[日号]").find(text)
        if (monthDayMatch != null) {
            val month = monthDayMatch.groupValues[1].toIntOrNull() ?: return ""
            val day = monthDayMatch.groupValues[2].toIntOrNull() ?: return ""
            val thisYear = safeDate(today.year, month, day)
            val date = when {
                thisYear != null && !thisYear.isBefore(today) -> thisYear
                thisYear != null -> safeDate(today.year + 1, month, day) ?: return ""
                else -> return ""
            }
            val rest = text.removeRange(monthDayMatch.range)
            return formatResult(date, parseTimeOfDay(rest, text) ?: defaultPeriodClock(text))
        }

        // 3. Relative day anchors (Chinese & English)
        val anchorDate = resolveRelativeDate(text, today) ?: return ""
        val time = parseTimeOfDay(text, text) ?: defaultPeriodClock(text)
        return formatResult(anchorDate, time)
    }

    private fun resolveRelativeDuration(text: String, now: ZonedDateTime): String? {
        fun formatOffset(target: ZonedDateTime): String {
            val rounded = if (target.second >= 30) target.plusMinutes(1) else target
            return rounded.withSecond(0).withNano(0).format(dateTimeFormatter)
        }
        fun parseCount(token: String): Long? =
            token.toLongOrNull() ?: parseChineseNumber(token)?.toLong()

        halfHourPlusOffsetRegex.find(text)?.let { m ->
            val hours = parseCount(m.groupValues[1]) ?: return null
            if (hours !in 1..168) return null
            return formatOffset(now.plusHours(hours).plusMinutes(30))
        }
        if (halfHourOffsetRegex.containsMatchIn(text)) {
            return formatOffset(now.plusMinutes(30))
        }
        if (quarterHourOffsetRegex.containsMatchIn(text)) {
            return formatOffset(now.plusMinutes(15))
        }
        hourMinuteOffsetRegex.find(text)?.let { m ->
            val hours = parseCount(m.groupValues[1]) ?: return null
            val mins = m.groupValues[2].takeIf { it.isNotEmpty() }?.let { parseCount(it) } ?: 0L
            if (hours !in 1..168 || mins !in 0..59) return null
            return formatOffset(now.plusHours(hours).plusMinutes(mins))
        }
        minuteOffsetRegex.find(text)?.let { m ->
            val mins = parseCount(m.groupValues[1]) ?: return null
            if (mins !in 1..10_080) return null
            return formatOffset(now.plusMinutes(mins))
        }
        enHourOffsetRegex.find(text)?.let { m ->
            val hours = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toLongOrNull() ?: return null
            if (hours !in 1..168) return null
            return formatOffset(now.plusHours(hours))
        }
        enMinuteOffsetRegex.find(text)?.let { m ->
            val mins = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toLongOrNull() ?: return null
            if (mins !in 1..10_080) return null
            return formatOffset(now.plusMinutes(mins))
        }
        dayOffsetRegex.find(text)?.let { m ->
            val days = parseCount(m.groupValues[1]) ?: return null
            if (days !in 1..365) return null
            val date = now.toLocalDate().plusDays(days)
            val rest = text.removeRange(m.range)
            return formatResult(date, parseTimeOfDay(rest, text))
        }
        enDayOffsetRegex.find(text)?.let { m ->
            val days = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toLongOrNull() ?: return null
            if (days !in 1..365) return null
            val date = now.toLocalDate().plusDays(days)
            val rest = text.removeRange(m.range)
            return formatResult(date, parseTimeOfDay(rest, text))
        }
        return null
    }

    private fun resolveRelativeDate(text: String, today: LocalDate): LocalDate? {
        return when {
            text.contains("大后天") -> today.plusDays(3)
            text.contains("后天") || Regex("\\bday\\s+after\\s+tomorrow\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> today.plusDays(2)
            Regex("明天|明日|明早|明晚|\\btomorrow\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> today.plusDays(1)
            Regex("今天|今日|今早|今晚|\\btoday\\b|\\btonight\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> today
            else -> resolveWeekday(text, today)
        }
    }

    private fun resolveWeekday(text: String, today: LocalDate): LocalDate? {
        val match = Regex("(本周|这周|本星期|这星期|下周|下星期|星期|周)([一二三四五六日天])").find(text) ?: return null
        val prefix = match.groupValues[1]
        val dow = when (match.groupValues[2]) {
            "一" -> DayOfWeek.MONDAY
            "二" -> DayOfWeek.TUESDAY
            "三" -> DayOfWeek.WEDNESDAY
            "四" -> DayOfWeek.THURSDAY
            "五" -> DayOfWeek.FRIDAY
            "六" -> DayOfWeek.SATURDAY
            "日", "天" -> DayOfWeek.SUNDAY
            else -> return null
        }
        val currentMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return when {
            prefix.startsWith("下") -> currentMonday.plusWeeks(1).plusDays((dow.value - 1).toLong())
            prefix.startsWith("本") || prefix.startsWith("这") -> currentMonday.plusDays((dow.value - 1).toLong())
            else -> today.with(TemporalAdjusters.nextOrSame(dow))
        }
    }

    private fun parseTimeOfDay(segment: String, fullText: String): Pair<Int, Int>? {
        val period = detectPeriod(fullText)

        // English 12-hour format: 9am, 9:30 pm
        val amPmMatch = Regex("\\b(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b", RegexOption.IGNORE_CASE).find(segment)
        if (amPmMatch != null) {
            val rawHour = amPmMatch.groupValues[1].toIntOrNull() ?: return null
            val minute = amPmMatch.groupValues[2].toIntOrNull() ?: 0
            if (rawHour !in 1..12 || minute !in 0..59) return null
            val isPm = amPmMatch.groupValues[3].equals("pm", ignoreCase = true)
            val hour = when {
                isPm && rawHour < 12 -> rawHour + 12
                !isPm && rawHour == 12 -> 0
                else -> rawHour
            }
            return hour to minute
        }

        // Colon time: 09:00, 14:30, 9：30
        val colonMatch = Regex("(?<!\\d)(\\d{1,2})[:：](\\d{2})(?!\\d)").find(segment)
        if (colonMatch != null) {
            val rawHour = colonMatch.groupValues[1].toIntOrNull() ?: return null
            val minute = colonMatch.groupValues[2].toIntOrNull() ?: return null
            val hour = applyPeriod(rawHour, period) ?: return null
            if (minute !in 0..59) return null
            return hour to minute
        }

        // Arabic hour with 点/时: 9点, 9点半, 9点15分, 9点一刻, 14时30分
        val arabicClock = Regex("(?<!\\d)(\\d{1,2})\\s*[点时](?:\\s*(半|一刻|三刻|(\\d{1,2})\\s*分?))?").find(segment)
        if (arabicClock != null) {
            val rawHour = arabicClock.groupValues[1].toIntOrNull() ?: return null
            val suffix = arabicClock.groupValues[2]
            val minuteDigits = arabicClock.groupValues[3]
            val minute = when {
                suffix == "半" -> 30
                suffix == "一刻" -> 15
                suffix == "三刻" -> 45
                minuteDigits.isNotEmpty() -> minuteDigits.toIntOrNull() ?: return null
                else -> 0
            }
            val hour = applyPeriod(rawHour, period) ?: return null
            if (minute !in 0..59) return null
            return hour to minute
        }

        // Chinese numeral clock: 九点, 两点半, 十一点十五分
        val zhClock = Regex("(十二|十一|十|两|二|一|三|四|五|六|七|八|九)\\s*[点时](?:\\s*(半|一刻|三刻|([一二三四五六七八九十]+)\\s*分?))?").find(segment)
        if (zhClock != null) {
            val rawHour = parseChineseNumber(zhClock.groupValues[1]) ?: return null
            val suffix = zhClock.groupValues[2]
            val minuteZh = zhClock.groupValues[3]
            val minute = when {
                suffix == "半" -> 30
                suffix == "一刻" -> 15
                suffix == "三刻" -> 45
                minuteZh.isNotEmpty() -> parseChineseNumber(minuteZh) ?: return null
                else -> 0
            }
            val hour = applyPeriod(rawHour, period) ?: return null
            if (minute !in 0..59) return null
            return hour to minute
        }

        return null
    }

    private fun defaultPeriodClock(text: String): Pair<Int, Int>? = when (detectPeriod(text)) {
        DayPeriod.DAWN -> 6 to 30
        DayPeriod.MORNING -> if (text.contains("上午")) 9 to 30 else 8 to 30
        DayPeriod.NOON -> 12 to 0
        DayPeriod.AFTERNOON_EVENING -> if (text.contains("下午")) 14 to 30 else if (text.contains("傍晚")) 18 to 0 else 20 to 0
        DayPeriod.NONE -> null
    }

    private enum class DayPeriod { NONE, DAWN, MORNING, NOON, AFTERNOON_EVENING }

    private fun detectPeriod(text: String): DayPeriod = when {
        Regex("凌晨|半夜").containsMatchIn(text) -> DayPeriod.DAWN
        Regex("下午|傍晚|晚上|今晚|明晚|夜里|晚间|tonight", RegexOption.IGNORE_CASE).containsMatchIn(text) -> DayPeriod.AFTERNOON_EVENING
        text.contains("中午") -> DayPeriod.NOON
        Regex("早上|早晨|清晨|上午|今早|明早").containsMatchIn(text) -> DayPeriod.MORNING
        else -> DayPeriod.NONE
    }

    private fun applyPeriod(rawHour: Int, period: DayPeriod): Int? {
        if (rawHour !in 0..23) return null
        val adjusted = when (period) {
            DayPeriod.DAWN -> if (rawHour == 12) 0 else rawHour
            DayPeriod.MORNING -> if (rawHour == 12) 0 else rawHour
            DayPeriod.NOON -> if (rawHour in 1..10) rawHour + 12 else rawHour
            DayPeriod.AFTERNOON_EVENING -> if (rawHour in 1..11) rawHour + 12 else rawHour
            DayPeriod.NONE -> rawHour
        }
        return adjusted.takeIf { it in 0..23 }
    }

    private fun parseChineseNumber(token: String): Int? = when (token) {
        "零" -> 0; "一" -> 1; "二", "两" -> 2; "三" -> 3; "四" -> 4; "五" -> 5
        "六" -> 6; "七" -> 7; "八" -> 8; "九" -> 9; "十" -> 10
        else -> {
            val parts = token.split("十")
            if (parts.size != 2) null
            else {
                val tens = if (parts[0].isEmpty()) 1 else parseChineseNumber(parts[0])
                val ones = if (parts[1].isEmpty()) 0 else parseChineseNumber(parts[1])
                if (tens != null && ones != null && tens in 1..9 && ones in 0..9) tens * 10 + ones else null
            }
        }
    }

    private fun safeDate(year: Int, month: Int, day: Int): LocalDate? =
        if (year !in 1970..2199) null else runCatching { LocalDate.of(year, month, day) }.getOrNull()

    private fun formatResult(date: LocalDate, time: Pair<Int, Int>?): String =
        if (time == null) date.format(dateFormatter)
        else LocalDateTime.of(date.year, date.month, date.dayOfMonth, time.first, time.second).format(dateTimeFormatter)
}
