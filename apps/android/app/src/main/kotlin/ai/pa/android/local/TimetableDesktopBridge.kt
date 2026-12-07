package ai.pa.android.local

import ai.pa.android.R
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CalendarContract
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal object TimetableDesktopStateBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.value = System.currentTimeMillis()
    }
}

internal data class OngoingDisplayConfig(
    val displayMode: String = "both", // "both" | "courses_only" | "todos_only"
    val showUndatedTodos: Boolean = true,
    val showRoomAndTeacher: Boolean = true,
    val showLiveCountdown: Boolean = true,
)

internal object TimetableDesktopPrefs {
    private const val PREFS_NAME = "pa_timetable_desktop_bridge"
    private const val KEY_ONGOING_ENABLED = "ongoing_enabled"
    private const val KEY_CALENDAR_SYNC_AT_MS = "calendar_sync_at_ms"
    private const val KEY_CALENDAR_SYNC_COUNT = "calendar_sync_count"
    private const val KEY_CALENDAR_NAME = "calendar_name"
    private const val KEY_SYNCED_EVENT_IDS = "synced_event_ids"
    private const val KEY_AUTO_SYNC_TODOS = "auto_sync_todos_to_calendar"
    private const val KEY_SYNCED_TODO_EVENT_IDS = "synced_todo_event_ids"
    private const val KEY_LAST_TODO_SYNC_COUNT = "last_todo_sync_count"
    private const val KEY_LAST_TODO_FINGERPRINT = "last_todo_calendar_fingerprint"
    private const val KEY_ONGOING_DISPLAY_MODE = "ongoing_display_mode"
    private const val KEY_ONGOING_SHOW_UNDATED = "ongoing_show_undated"
    private const val KEY_ONGOING_SHOW_ROOM_TEACHER = "ongoing_show_room_teacher"
    private const val KEY_ONGOING_LIVE_COUNTDOWN = "ongoing_live_countdown"

    data class Snapshot(
        val ongoingEnabled: Boolean = false,
        val lastCalendarSyncAtMs: Long = 0L,
        val lastCalendarSyncCount: Int = 0,
        val lastCalendarName: String = "",
        val autoSyncTodosToCalendar: Boolean = true,
        val lastTodoSyncCount: Int = 0,
        val ongoingConfig: OngoingDisplayConfig = OngoingDisplayConfig(),
    )

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadOngoingConfig(context: Context): OngoingDisplayConfig {
        val p = prefs(context)
        val rawMode = p.getString(KEY_ONGOING_DISPLAY_MODE, "both").orEmpty()
        val mode = if (rawMode in setOf("both", "courses_only", "todos_only")) rawMode else "both"
        return OngoingDisplayConfig(
            displayMode = mode,
            showUndatedTodos = p.getBoolean(KEY_ONGOING_SHOW_UNDATED, true),
            showRoomAndTeacher = p.getBoolean(KEY_ONGOING_SHOW_ROOM_TEACHER, true),
            showLiveCountdown = p.getBoolean(KEY_ONGOING_LIVE_COUNTDOWN, true),
        )
    }

    fun updateOngoingConfig(
        context: Context,
        transform: (OngoingDisplayConfig) -> OngoingDisplayConfig,
    ): OngoingDisplayConfig {
        val next = transform(loadOngoingConfig(context))
        val cleanMode = if (next.displayMode in setOf("both", "courses_only", "todos_only")) next.displayMode else "both"
        val normalized = next.copy(displayMode = cleanMode)
        prefs(context).edit()
            .putString(KEY_ONGOING_DISPLAY_MODE, normalized.displayMode)
            .putBoolean(KEY_ONGOING_SHOW_UNDATED, normalized.showUndatedTodos)
            .putBoolean(KEY_ONGOING_SHOW_ROOM_TEACHER, normalized.showRoomAndTeacher)
            .putBoolean(KEY_ONGOING_LIVE_COUNTDOWN, normalized.showLiveCountdown)
            .apply()
        TimetableDesktopStateBus.notifyChanged()
        return normalized
    }

    fun loadSnapshot(context: Context): Snapshot {
        val p = prefs(context)
        return Snapshot(
            ongoingEnabled = p.getBoolean(KEY_ONGOING_ENABLED, false),
            lastCalendarSyncAtMs = p.getLong(KEY_CALENDAR_SYNC_AT_MS, 0L),
            lastCalendarSyncCount = p.getInt(KEY_CALENDAR_SYNC_COUNT, 0),
            lastCalendarName = p.getString(KEY_CALENDAR_NAME, "").orEmpty(),
            autoSyncTodosToCalendar = p.getBoolean(KEY_AUTO_SYNC_TODOS, true),
            lastTodoSyncCount = p.getInt(KEY_LAST_TODO_SYNC_COUNT, 0),
            ongoingConfig = loadOngoingConfig(context),
        )
    }

    fun isOngoingEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ONGOING_ENABLED, false)

    fun setOngoingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONGOING_ENABLED, enabled).apply()
        TimetableDesktopStateBus.notifyChanged()
    }

    fun isAutoSyncTodosToCalendar(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_SYNC_TODOS, true)

    fun setAutoSyncTodosToCalendar(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC_TODOS, enabled).apply()
        TimetableDesktopStateBus.notifyChanged()
    }

    fun hasSyncedCalendarBefore(context: Context): Boolean {
        val p = prefs(context)
        return p.getLong(KEY_CALENDAR_SYNC_AT_MS, 0L) > 0L ||
            p.getInt(KEY_CALENDAR_SYNC_COUNT, 0) > 0 ||
            p.getInt(KEY_LAST_TODO_SYNC_COUNT, 0) > 0
    }

    fun getLastTodoFingerprint(context: Context): String =
        prefs(context).getString(KEY_LAST_TODO_FINGERPRINT, "").orEmpty()

    fun getSyncedEventIds(context: Context): Set<Long> {
        val raw = prefs(context).getString(KEY_SYNCED_EVENT_IDS, "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
    }

    fun getSyncedTodoEventIds(context: Context): Set<Long> {
        val raw = prefs(context).getString(KEY_SYNCED_TODO_EVENT_IDS, "").orEmpty()
        if (raw.isBlank()) return emptySet()
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
    }

    fun recordCalendarSync(context: Context, eventIds: List<Long>, calendarName: String) {
        prefs(context).edit()
            .putString(KEY_SYNCED_EVENT_IDS, eventIds.joinToString(","))
            .putLong(KEY_CALENDAR_SYNC_AT_MS, System.currentTimeMillis())
            .putInt(KEY_CALENDAR_SYNC_COUNT, eventIds.size)
            .putString(KEY_CALENDAR_NAME, calendarName)
            .apply()
        TimetableDesktopStateBus.notifyChanged()
    }

    fun recordTodoCalendarSync(context: Context, todoEventIds: List<Long>, fingerprint: String, calendarName: String) {
        val p = prefs(context)
        val curAt = p.getLong(KEY_CALENDAR_SYNC_AT_MS, 0L)
        p.edit()
            .putString(KEY_SYNCED_TODO_EVENT_IDS, todoEventIds.joinToString(","))
            .putInt(KEY_LAST_TODO_SYNC_COUNT, todoEventIds.size)
            .putString(KEY_LAST_TODO_FINGERPRINT, fingerprint)
            .apply {
                if (curAt <= 0L) putLong(KEY_CALENDAR_SYNC_AT_MS, System.currentTimeMillis())
                if (p.getString(KEY_CALENDAR_NAME, "").isNullOrBlank() && calendarName.isNotBlank()) {
                    putString(KEY_CALENDAR_NAME, calendarName)
                }
            }
            .apply()
        TimetableDesktopStateBus.notifyChanged()
    }

    fun clearCalendarSyncRecord(context: Context) {
        prefs(context).edit()
            .remove(KEY_SYNCED_EVENT_IDS)
            .remove(KEY_SYNCED_TODO_EVENT_IDS)
            .putLong(KEY_CALENDAR_SYNC_AT_MS, 0L)
            .putInt(KEY_CALENDAR_SYNC_COUNT, 0)
            .putInt(KEY_LAST_TODO_SYNC_COUNT, 0)
            .putString(KEY_LAST_TODO_FINGERPRINT, "")
            .putString(KEY_CALENDAR_NAME, "")
            .apply()
        TimetableDesktopStateBus.notifyChanged()
    }
}

internal enum class TodoBucket {
    TIMED,
    ALL_DAY,
    OVERDUE,
    UNDATED,
}

internal data class DesktopTodoItem(
    val id: String,
    val title: String,
    val bucket: TodoBucket,
    val dueDate: LocalDate?,
    val dueTime: LocalTime?,
    val dueLabel: String,
    val priority: String = "",
    val note: String = "",
    val isOverdue: Boolean = false,
)

internal data class DesktopTodoPlan(
    val timedForDate: List<DesktopTodoItem>,
    val allDayForDate: List<DesktopTodoItem>,
    val overdue: List<DesktopTodoItem>,
    val undated: List<DesktopTodoItem>,
    val calendarEligible: List<DesktopTodoItem>,
    val weekDated: Map<LocalDate, List<DesktopTodoItem>>,
) {
    val todayRelevantCount: Int get() = timedForDate.size + allDayForDate.size + overdue.size
    val totalPendingCount: Int get() = timedForDate.size + allDayForDate.size + overdue.size + undated.size
}

internal object TimetableTodoPlanner {
    private val hmFmt = DateTimeFormatter.ofPattern("HH:mm")
    private val dateFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val localDateTimeFormats = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
        DateTimeFormatter.ISO_LOCAL_DATE_TIME,
    )

    fun loadPendingTodos(context: Context): List<JsonObject> =
        runCatching {
            val appCtx = context.applicationContext ?: context
            LocalStore(appCtx).snapshot().rows("todos").filter { it.str("status") != "done" }
        }.getOrDefault(emptyList())

    fun computeTodoFingerprint(rawTodos: List<JsonObject>): String =
        rawTodos
            .filter { it.str("status") != "done" && it.str("title").isNotBlank() }
            .sortedBy { it.str("id") }
            .joinToString("\n") { row ->
                "${row.str("id")}|${row.str("title")}|${row.str("due")}|${row.str("due_at")}|${row.str("priority")}|${row.str("note")}"
            }

    internal fun parsePendingTodos(
        rawTodos: List<JsonObject>,
        today: LocalDate = LocalDate.now(),
        nowTime: LocalTime = LocalTime.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<DesktopTodoItem> {
        val nowZoned = ZonedDateTime.of(today, nowTime, zone)
        val parsed = rawTodos.mapNotNull { row ->
            if (row.str("status") == "done") return@mapNotNull null
            val title = row.str("title").trim()
            if (title.isBlank()) return@mapNotNull null
            val id = row.str("id").ifBlank { "todo_${title.hashCode()}" }
            val dueAtRaw = row.str("due_at").trim()
            val dueRaw = row.str("due").trim()
            val effectiveDue = dueAtRaw.ifBlank {
                if (TodoTimeResolver.isRelativeDuration(dueRaw)) {
                    val createdAnchor = runCatching { Instant.parse(row.str("created_at").trim()).atZone(zone) }.getOrNull()
                    if (createdAnchor != null) TodoTimeResolver.resolve(dueRaw, createdAnchor)
                    else TodoTimeResolver.resolve(dueRaw, nowZoned)
                } else {
                    TodoTimeResolver.resolve(dueRaw, nowZoned)
                }
            }.ifBlank { dueRaw }

            val (dueDate, dueTime) = parseDateAndTime(effectiveDue, zone)
            val bucket: TodoBucket
            val isOverdue: Boolean
            val dueLabel: String

            when {
                dueDate == null -> {
                    bucket = TodoBucket.UNDATED
                    isOverdue = false
                    dueLabel = "无截止"
                }
                dueDate.isBefore(today) || (dueDate == today && dueTime != null && dueTime.isBefore(nowTime)) -> {
                    bucket = TodoBucket.OVERDUE
                    isOverdue = true
                    dueLabel = if (dueDate.isBefore(today)) {
                        "逾期 ${dueDate.monthValue}/${dueDate.dayOfMonth}"
                    } else {
                        "逾期 ${dueTime?.format(hmFmt).orEmpty()}"
                    }
                }
                dueTime != null -> {
                    bucket = TodoBucket.TIMED
                    isOverdue = false
                    dueLabel = if (dueDate == today) dueTime.format(hmFmt) else "${dueDate.monthValue}/${dueDate.dayOfMonth} ${dueTime.format(hmFmt)}"
                }
                else -> {
                    bucket = TodoBucket.ALL_DAY
                    isOverdue = false
                    dueLabel = if (dueDate == today) "今日全天" else "${dueDate.monthValue}/${dueDate.dayOfMonth}"
                }
            }

            DesktopTodoItem(
                id = id,
                title = title,
                bucket = bucket,
                dueDate = dueDate,
                dueTime = dueTime,
                dueLabel = dueLabel,
                priority = row.str("priority").trim(),
                note = row.str("note").trim(),
                isOverdue = isOverdue,
            )
        }

        return parsed.sortedWith(
            compareBy<DesktopTodoItem>(
                { it.bucket.ordinal },
                { it.dueDate ?: LocalDate.MAX },
                { it.dueTime ?: LocalTime.MAX },
                { it.id },
            ),
        )
    }

    internal fun planForDayAndWeek(
        items: List<DesktopTodoItem>,
        targetDate: LocalDate,
        weekDates: Set<LocalDate> = emptySet(),
        includeOverdueToday: Boolean = true,
    ): DesktopTodoPlan {
        val timedForDate = items
            .filter { it.bucket == TodoBucket.TIMED && it.dueDate == targetDate }
            .sortedBy { it.dueTime }
        val allDayForDate = items
            .filter { it.bucket == TodoBucket.ALL_DAY && it.dueDate == targetDate }
        val overdue = if (includeOverdueToday) {
            items.filter { it.bucket == TodoBucket.OVERDUE }
        } else emptyList()
        val undated = items.filter { it.bucket == TodoBucket.UNDATED }
        val calendarEligible = items.filter {
            it.bucket == TodoBucket.TIMED || it.bucket == TodoBucket.ALL_DAY || it.bucket == TodoBucket.OVERDUE
        }

        val weekMap = linkedMapOf<LocalDate, MutableList<DesktopTodoItem>>()
        if (weekDates.isNotEmpty()) {
            for (item in items) {
                when (item.bucket) {
                    TodoBucket.TIMED, TodoBucket.ALL_DAY -> {
                        val d = item.dueDate ?: continue
                        if (d in weekDates) {
                            weekMap.getOrPut(d) { mutableListOf() }.add(item)
                        }
                    }
                    TodoBucket.OVERDUE -> {
                        if (includeOverdueToday && targetDate in weekDates) {
                            weekMap.getOrPut(targetDate) { mutableListOf() }.add(item)
                        }
                    }
                    TodoBucket.UNDATED -> Unit
                }
            }
        }

        return DesktopTodoPlan(
            timedForDate = timedForDate,
            allDayForDate = allDayForDate,
            overdue = overdue,
            undated = undated,
            calendarEligible = calendarEligible,
            weekDated = weekMap,
        )
    }

    private fun parseDateAndTime(raw: String, zone: ZoneId): Pair<LocalDate?, LocalTime?> {
        val text = raw.trim()
        if (text.isEmpty()) return null to null
        runCatching { Instant.parse(text).atZone(zone).toLocalDateTime() }.getOrNull()?.let {
            return it.toLocalDate() to it.toLocalTime().withSecond(0).withNano(0)
        }
        runCatching { OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDateTime() }.getOrNull()?.let {
            return it.toLocalDate() to it.toLocalTime().withSecond(0).withNano(0)
        }
        runCatching { ZonedDateTime.parse(text).withZoneSameInstant(zone).toLocalDateTime() }.getOrNull()?.let {
            return it.toLocalDate() to it.toLocalTime().withSecond(0).withNano(0)
        }
        for (formatter in localDateTimeFormats) {
            runCatching { LocalDateTime.parse(text, formatter) }.getOrNull()?.let {
                return it.toLocalDate() to it.toLocalTime().withSecond(0).withNano(0)
            }
        }
        if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(text)) {
            runCatching { LocalDate.parse(text, dateFormatter) }.getOrNull()?.let {
                return it to null
            }
        }
        val key = TodoDates.dateKey(text, zone)
        if (key.isNotBlank()) {
            runCatching { LocalDate.parse(key, dateFormatter) }.getOrNull()?.let {
                return it to null
            }
        }
        return null to null
    }
}

internal object TimetableCalendarSync {
    const val SYNC_MARKER = "[PA-TIMETABLE]"
    const val TODO_SYNC_MARKER = "[PA-TODO]"

    data class CalendarSyncSummary(
        val insertedCount: Int,
        val deletedCount: Int,
        val calendarName: String,
        val startWeek: Int,
        val endWeek: Int,
        val todoInsertedCount: Int = 0,
        val todoDeletedCount: Int = 0,
    )

    private data class WritableCalendar(val id: Long, val displayName: String)

    fun hasCalendarPermissions(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val readOk = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        val writeOk = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
        return readOk && writeOk
    }

    internal fun expandSemesterSessions(
        config: TimetableConfig,
        fromDate: LocalDate = LocalDate.now(),
    ): List<ResolvedClassSession> {
        if (config.courses.isEmpty()) return emptyList()
        val currentWeek = TimetableCalculator.currentWeekNumber(config, fromDate).coerceAtLeast(1)
        val endWeek = config.maxWeek.coerceAtLeast(currentWeek)
        val out = mutableListOf<ResolvedClassSession>()
        for (week in currentWeek..endWeek) {
            for (dow in 1..7) {
                val date = TimetableCalculator.dateFor(config, week, dow)
                if (date.isBefore(fromDate)) continue
                out += TimetableCalculator.sessionsForDate(config, date)
            }
        }
        return out
            .distinctBy { "${it.date}|${it.entry.id}|${it.entry.startNode}|${it.entry.step}" }
            .sortedWith(compareBy<ResolvedClassSession> { it.date }.thenBy { it.startTime }.thenBy { it.entry.startNode })
    }

    internal fun buildCalendarEventDescription(
        session: ResolvedClassSession,
        termName: String,
    ): String {
        val lines = mutableListOf<String>()
        lines += "第${session.week}周 · 第${session.entry.startNode}-${session.entry.endNode}节（${session.startLabel}-${session.endLabel}）"
        if (session.entry.teacher.isNotBlank()) {
            lines += "教师：${session.entry.teacher.trim()}"
        }
        if (session.entry.note.isNotBlank()) {
            lines += "备注：${session.entry.note.trim()}"
        }
        lines += "来源：${termName.ifBlank { "个人助理课表" }}"
        lines += SYNC_MARKER
        return lines.joinToString("\n")
    }

    internal fun buildTodoCalendarEventDescription(item: DesktopTodoItem): String {
        val lines = mutableListOf<String>()
        val kindText = when (item.bucket) {
            TodoBucket.OVERDUE -> "逾期待办（原定 ${item.dueDate?.toString().orEmpty()} ${item.dueTime?.toString().orEmpty()}）".trim()
            TodoBucket.TIMED -> "定时待办 · ${item.dueDate} ${item.dueLabel}"
            TodoBucket.ALL_DAY -> "全天待办 · ${item.dueDate}"
            TodoBucket.UNDATED -> "待办"
        }
        lines += kindText
        if (item.priority.isNotBlank()) lines += "优先级：${item.priority}"
        if (item.note.isNotBlank()) lines += "备注：${item.note}"
        lines += "来源：个人助理待办"
        lines += TODO_SYNC_MARKER
        return lines.joinToString("\n")
    }

    fun syncToSystemCalendar(
        context: Context,
        config: TimetableConfig,
        fromDate: LocalDate = LocalDate.now(),
        rawTodos: List<JsonObject> = TimetableTodoPlanner.loadPendingTodos(context),
    ): Result<CalendarSyncSummary> = runCatching {
        val appCtx = context.applicationContext ?: context
        require(hasCalendarPermissions(appCtx)) { "尚未授予系统日历读写权限" }

        val parsedTodos = TimetableTodoPlanner.parsePendingTodos(rawTodos, today = fromDate)
        val eligibleTodos = TimetableTodoPlanner.planForDayAndWeek(parsedTodos, fromDate).calendarEligible
        require(config.courses.isNotEmpty() || eligibleTodos.isNotEmpty()) {
            "当前课表与带日期的待办均为空，请先导入课程或添加待办"
        }

        val targetCalendar = findBestWritableCalendar(appCtx)
            ?: error("未找到可写入的本地或账户系统日历")

        val deletedCourseCount = deleteSyncedCourseEvents(appCtx)
        val sessions = expandSemesterSessions(config, fromDate)
        val startWeek = TimetableCalculator.currentWeekNumber(config, fromDate).coerceAtLeast(1)
        val endWeek = config.maxWeek.coerceAtLeast(startWeek)

        val zone = ZoneId.systemDefault()
        val zoneIdStr = zone.id
        val insertedCourseIds = mutableListOf<Long>()
        val resolver = appCtx.contentResolver

        for (session in sessions) {
            val startMillis = session.date.atTime(session.startTime).atZone(zone).toInstant().toEpochMilli()
            val endMillis = session.date.atTime(session.endTime).atZone(zone).toInstant().toEpochMilli()
                .coerceAtLeast(startMillis + 15 * 60_000L)
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, targetCalendar.id)
                put(CalendarContract.Events.DTSTART, startMillis)
                put(CalendarContract.Events.DTEND, endMillis)
                put(CalendarContract.Events.TITLE, session.entry.name)
                if (session.entry.room.isNotBlank()) {
                    put(CalendarContract.Events.EVENT_LOCATION, session.entry.room.trim())
                }
                put(CalendarContract.Events.DESCRIPTION, buildCalendarEventDescription(session, config.termName))
                put(CalendarContract.Events.EVENT_TIMEZONE, zoneIdStr)
                put(CalendarContract.Events.HAS_ALARM, 0)
            }
            val uri = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            uri?.lastPathSegment?.toLongOrNull()?.let { insertedCourseIds += it }
        }

        TimetableDesktopPrefs.recordCalendarSync(appCtx, insertedCourseIds, targetCalendar.displayName)
        val (todoInserted, todoDeleted) = syncTodosOnlyToSystemCalendar(appCtx, rawTodos, fromDate).getOrDefault(0 to 0)

        CalendarSyncSummary(
            insertedCount = insertedCourseIds.size,
            deletedCount = deletedCourseCount,
            calendarName = targetCalendar.displayName,
            startWeek = startWeek,
            endWeek = endWeek,
            todoInsertedCount = todoInserted,
            todoDeletedCount = todoDeleted,
        )
    }

    internal fun syncTodosOnlyToSystemCalendar(
        context: Context,
        rawTodos: List<JsonObject>,
        today: LocalDate = LocalDate.now(),
    ): Result<Pair<Int, Int>> = runCatching {
        val appCtx = context.applicationContext ?: context
        require(hasCalendarPermissions(appCtx)) { "尚未授予系统日历读写权限" }
        val targetCalendar = findBestWritableCalendar(appCtx)
            ?: error("未找到可写入的本地或账户系统日历")

        val deletedCount = deleteSyncedTodoEvents(appCtx)
        val parsed = TimetableTodoPlanner.parsePendingTodos(rawTodos, today = today)
        val eligible = TimetableTodoPlanner.planForDayAndWeek(parsed, today).calendarEligible

        val zone = ZoneId.systemDefault()
        val zoneIdStr = zone.id
        val resolver = appCtx.contentResolver
        val insertedIds = mutableListOf<Long>()

        for (item in eligible) {
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, targetCalendar.id)
                put(CalendarContract.Events.DESCRIPTION, buildTodoCalendarEventDescription(item))
                put(CalendarContract.Events.HAS_ALARM, 0)
                if (item.bucket == TodoBucket.TIMED && item.dueDate != null && item.dueTime != null) {
                    val startMillis = item.dueDate.atTime(item.dueTime).atZone(zone).toInstant().toEpochMilli()
                    put(CalendarContract.Events.DTSTART, startMillis)
                    put(CalendarContract.Events.DTEND, startMillis + 30 * 60_000L)
                    put(CalendarContract.Events.EVENT_TIMEZONE, zoneIdStr)
                    put(CalendarContract.Events.ALL_DAY, 0)
                    put(CalendarContract.Events.TITLE, "[待办] ${item.title}")
                } else {
                    val targetDay = if (item.bucket == TodoBucket.OVERDUE) today else (item.dueDate ?: today)
                    val startUtc = targetDay.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    val endUtc = targetDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    put(CalendarContract.Events.DTSTART, startUtc)
                    put(CalendarContract.Events.DTEND, endUtc)
                    put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
                    put(CalendarContract.Events.ALL_DAY, 1)
                    put(
                        CalendarContract.Events.TITLE,
                        if (item.bucket == TodoBucket.OVERDUE) "[逾期待办] ${item.title}" else "[待办] ${item.title}",
                    )
                }
            }
            val uri = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            uri?.lastPathSegment?.toLongOrNull()?.let { insertedIds += it }
        }

        val fp = TimetableTodoPlanner.computeTodoFingerprint(rawTodos)
        TimetableDesktopPrefs.recordTodoCalendarSync(appCtx, insertedIds, fp, targetCalendar.displayName)
        insertedIds.size to deletedCount
    }

    fun clearSyncedEvents(context: Context): Result<Int> = runCatching {
        val appCtx = context.applicationContext ?: context
        require(hasCalendarPermissions(appCtx)) { "尚未授予系统日历读写权限" }
        val deleted = deleteSyncedCourseEvents(appCtx) + deleteSyncedTodoEvents(appCtx)
        TimetableDesktopPrefs.clearCalendarSyncRecord(appCtx)
        deleted
    }

    private fun deleteSyncedCourseEvents(context: Context): Int {
        val resolver = context.contentResolver
        var deleted = 0
        for (id in TimetableDesktopPrefs.getSyncedEventIds(context)) {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)
            deleted += runCatching { resolver.delete(uri, null, null) }.getOrDefault(0)
        }
        deleted += runCatching {
            resolver.delete(
                CalendarContract.Events.CONTENT_URI,
                "${CalendarContract.Events.DESCRIPTION} LIKE ?",
                arrayOf("%$SYNC_MARKER%"),
            )
        }.getOrDefault(0)
        return deleted
    }

    private fun deleteSyncedTodoEvents(context: Context): Int {
        val resolver = context.contentResolver
        var deleted = 0
        for (id in TimetableDesktopPrefs.getSyncedTodoEventIds(context)) {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)
            deleted += runCatching { resolver.delete(uri, null, null) }.getOrDefault(0)
        }
        deleted += runCatching {
            resolver.delete(
                CalendarContract.Events.CONTENT_URI,
                "${CalendarContract.Events.DESCRIPTION} LIKE ?",
                arrayOf("%$TODO_SYNC_MARKER%"),
            )
        }.getOrDefault(0)
        return deleted
    }

    private fun findBestWritableCalendar(context: Context): WritableCalendar? {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.VISIBLE,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        var visiblePrimary: WritableCalendar? = null
        var firstVisible: WritableCalendar? = null
        var firstAny: WritableCalendar? = null
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}",
            null,
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: "本地日历"
                val isPrimary = c.getInt(2) == 1
                val isVisible = c.getInt(3) == 1
                val item = WritableCalendar(id, name)
                if (firstAny == null) firstAny = item
                if (isVisible && firstVisible == null) firstVisible = item
                if (isVisible && isPrimary && visiblePrimary == null) visiblePrimary = item
            }
        }
        return visiblePrimary ?: firstVisible ?: firstAny
    }
}

internal object TimetableDesktopSyncCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var debounceJob: Job? = null

    fun onTodosChanged(context: Context, rawTodos: List<JsonObject>) {
        val appCtx = context.applicationContext ?: context
        synchronized(lock) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(250L)
                runCatching { TimetableWidgets.refreshAll(appCtx, preloadedTodos = rawTodos) }
                if (TimetableDesktopPrefs.isAutoSyncTodosToCalendar(appCtx) &&
                    TimetableDesktopPrefs.hasSyncedCalendarBefore(appCtx) &&
                    TimetableCalendarSync.hasCalendarPermissions(appCtx)
                ) {
                    val fp = TimetableTodoPlanner.computeTodoFingerprint(rawTodos)
                    if (fp != TimetableDesktopPrefs.getLastTodoFingerprint(appCtx)) {
                        runCatching { TimetableCalendarSync.syncTodosOnlyToSystemCalendar(appCtx, rawTodos) }
                    }
                }
            }
        }
    }
}

class TimetableOngoingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext ?: context
        when (intent.action) {
            TimetableOngoingNotification.ACTION_ONGOING_REFRESH -> {
                val pendingResult = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        TimetableWidgets.refreshAll(appCtx)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            TimetableOngoingNotification.ACTION_ONGOING_DISMISS -> {
                TimetableOngoingNotification.setEnabled(appCtx, false)
            }
            TimetableOngoingNotification.ACTION_ONGOING_COMPLETE_TODO -> {
                val todoId = intent.getStringExtra(TimetableOngoingNotification.EXTRA_TODO_ID).orEmpty()
                if (todoId.isBlank()) return
                val todoTitle = intent.getStringExtra(TimetableOngoingNotification.EXTRA_TODO_TITLE).orEmpty()
                val pendingResult = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        val store = LocalStore(appCtx)
                        runCatching { store.setTodoDone(todoId, true) }
                        val rs = ReminderSettings(appCtx)
                        rs.clearTodoSnooze(todoId)
                        rs.appendLog("待办", todoTitle.ifBlank { todoId }, "常驻通知栏一键完成")
                        InAppReminderBus.dismissForItem(ReminderKind.TODO, todoId)
                        SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, todoId)
                        InAppReminderBus.notifyDataChanged()
                        TimetableWidgets.refreshAll(appCtx)
                        LocalReminderScheduler.syncAll(appCtx, store)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }
}

internal object TimetableOngoingNotification {
    private const val LEGACY_CHANNEL_TIMETABLE_ONGOING = "pa_timetable_ongoing_v1"
    const val CHANNEL_TIMETABLE_ONGOING = "pa_timetable_ongoing_v2"
    const val NOTIFICATION_ID = 46_201
    const val ACTION_ONGOING_REFRESH = "ai.pa.android.local.ACTION_TIMETABLE_ONGOING_REFRESH"
    const val ACTION_ONGOING_DISMISS = "ai.pa.android.local.ACTION_TIMETABLE_ONGOING_DISMISS"
    const val ACTION_ONGOING_COMPLETE_TODO = "ai.pa.android.local.ACTION_TIMETABLE_ONGOING_COMPLETE_TODO"
    const val EXTRA_TODO_ID = "extra_ongoing_todo_id"
    const val EXTRA_TODO_TITLE = "extra_ongoing_todo_title"

    data class OngoingNotificationContent(
        val title: String,
        val summaryText: String,
        val expandedText: String,
        val inboxLines: List<String> = emptyList(),
        val inboxSummary: String = "",
        val countdownTargetMillis: Long? = null,
        val countdownLabel: String = "",
        val quickCompleteTodoId: String? = null,
        val quickCompleteTodoTitle: String? = null,
    )

    private fun capInboxLines(allLines: List<String>): List<String> {
        if (allLines.size <= 7) return allLines
        return allLines.take(6) + "还有 ${allLines.size - 6} 项安排，点击查看全部"
    }

    internal fun buildNotificationContent(
        config: TimetableConfig,
        now: LocalDateTime = LocalDateTime.now(),
        rawTodos: List<JsonObject> = emptyList(),
        displayConfig: OngoingDisplayConfig = OngoingDisplayConfig(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): OngoingNotificationContent {
        val includeCourses = displayConfig.displayMode != "todos_only"
        val includeTodos = displayConfig.displayMode != "courses_only"
        val today = now.toLocalDate()
        val parsedTodos = if (includeTodos) {
            TimetableTodoPlanner.parsePendingTodos(rawTodos, today, now.toLocalTime(), zone)
        } else emptyList()
        val rawPlan = TimetableTodoPlanner.planForDayAndWeek(parsedTodos, today)
        val visibleUndated = if (displayConfig.showUndatedTodos) rawPlan.undated else emptyList()
        val pendingTodoCount = if (!includeTodos) 0 else {
            rawPlan.timedForDate.size + rawPlan.overdue.size + rawPlan.allDayForDate.size + visibleUndated.size
        }

        val quickTodo = if (!includeTodos) null else {
            rawPlan.timedForDate.firstOrNull()
                ?: rawPlan.overdue.firstOrNull()
                ?: rawPlan.allDayForDate.firstOrNull()
                ?: visibleUndated.firstOrNull()
        }

        if ((!includeCourses || config.courses.isEmpty()) && pendingTodoCount == 0) {
            val emptyTitle = if (displayConfig.displayMode == "todos_only") "今日待办已清零" else "课表与待办尚未导入"
            val emptySummary = if (displayConfig.displayMode == "todos_only") {
                "暂无未完成待办，点击进入查看"
            } else {
                "点击进入「课程表」导入课表或添加待办事项"
            }
            val emptyLine = if (displayConfig.displayMode == "todos_only") {
                "当前没有待完成的待办事项，点击打开日程与待办。"
            } else {
                "当前还没有课程和待办数据，导入后将在这里常驻显示今日安排与待办清单。"
            }
            return OngoingNotificationContent(
                title = emptyTitle,
                summaryText = emptySummary,
                expandedText = emptyLine,
                inboxLines = listOf(emptyLine),
                inboxSummary = "个人助理常驻日程",
            )
        }

        val week = TimetableCalculator.currentWeekNumber(config, today)
        val todaySessions = if (includeCourses) TimetableCalculator.sessionsForDate(config, today) else emptyList()
        val (highlight, isOngoing) = if (includeCourses) TimetableCalculator.nextOrOngoingSession(config, now) else (null to false)
        val tomorrow = today.plusDays(1)
        val tomorrowSessions = if (includeCourses) TimetableCalculator.sessionsForDate(config, tomorrow) else emptyList()
        val showTomorrowPreview = includeCourses && todaySessions.isNotEmpty() && highlight == null

        fun formatClassRow(s: ResolvedClassSession): String {
            val details = if (displayConfig.showRoomAndTeacher) {
                listOfNotNull(
                    s.entry.room.takeIf { it.isNotBlank() },
                    s.entry.teacher.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
            } else ""
            val suffix = if (details.isNotBlank()) " · $details" else ""
            return "${s.startLabel}-${s.endLabel}  ${s.entry.name}$suffix"
        }

        fun appendTodoFooter(lines: MutableList<String>) {
            if (!includeTodos) return
            for (item in rawPlan.overdue) {
                lines += "[${item.dueLabel}] ${item.title}"
            }
            for (item in rawPlan.allDayForDate) {
                lines += "[今日待办] ${item.title}"
            }
            val undatedShown = visibleUndated.take(3)
            for (item in undatedShown) {
                lines += "[待办] ${item.title}"
            }
            if (visibleUndated.size > 3) {
                lines += "还有 ${visibleUndated.size - 3} 条无期限待办"
            }
        }

        fun buildMergedTodayLines(sessions: List<ResolvedClassSession>): List<String> {
            val timeline = mutableListOf<Pair<LocalTime, String>>()
            for (s in sessions) {
                timeline += s.startTime to formatClassRow(s)
            }
            if (includeTodos) {
                for (t in rawPlan.timedForDate) {
                    val time = t.dueTime ?: LocalTime.MAX
                    timeline += time to "[待办 ${t.dueLabel}] ${t.title}"
                }
            }
            val lines = timeline
                .sortedBy { it.first }
                .map { it.second }
                .toMutableList()
            appendTodoFooter(lines)
            return lines
        }

        val nextTimedTodo = if (includeTodos) rawPlan.timedForDate.firstOrNull() else null
        val (countdownTargetMillis, countdownLabel) = when {
            !displayConfig.showLiveCountdown -> null to ""
            includeCourses && highlight != null && isOngoing -> {
                today.atTime(highlight.endTime).atZone(zone).toInstant().toEpochMilli() to "距下课"
            }
            includeCourses && highlight != null -> {
                today.atTime(highlight.startTime).atZone(zone).toInstant().toEpochMilli() to "距上课"
            }
            nextTimedTodo?.dueTime != null -> {
                today.atTime(nextTimedTodo.dueTime).atZone(zone).toInstant().toEpochMilli() to "距待办"
            }
            else -> null to ""
        }

        val todoBadgeSuffix = if (pendingTodoCount > 0) " · ${pendingTodoCount}项待办" else ""

        if (includeCourses && highlight != null) {
            val roomSuffix = if (displayConfig.showRoomAndTeacher && highlight.entry.room.isNotBlank()) " · ${highlight.entry.room}" else ""
            val title = if (isOngoing) {
                "上课中：${highlight.entry.name}$roomSuffix"
            } else {
                val mins = ChronoUnit.MINUTES.between(now.toLocalTime(), highlight.startTime).coerceAtLeast(0L)
                val waitLabel = if (mins < 60L) "${mins}分后" else "${mins / 60}小时后"
                "下节($waitLabel)：${highlight.entry.name}$roomSuffix"
            }
            val startIdx = todaySessions.indexOfFirst { it.entry.id == highlight.entry.id && it.startTime == highlight.startTime }
            val remaining = if (startIdx > 0) todaySessions.drop(startIdx) else todaySessions
            val countdownBit = if (countdownLabel.isNotBlank()) " · $countdownLabel" else ""
            val summaryText = "${highlight.startLabel}-${highlight.endLabel}$countdownBit · 今日${todaySessions.size}节课$todoBadgeSuffix"
            val allLines = buildMergedTodayLines(remaining)
            return OngoingNotificationContent(
                title = title,
                summaryText = summaryText,
                expandedText = allLines.joinToString("\n"),
                inboxLines = capInboxLines(allLines),
                inboxSummary = "第${week}周 · 今日${todaySessions.size}节课$todoBadgeSuffix",
                countdownTargetMillis = countdownTargetMillis,
                countdownLabel = countdownLabel,
                quickCompleteTodoId = quickTodo?.id,
                quickCompleteTodoTitle = quickTodo?.title,
            )
        }

        if (quickTodo != null) {
            val titlePrefix = if (showTomorrowPreview) "今日课程已结束 · " else ""
            val title = "${titlePrefix}待办(${pendingTodoCount})：${quickTodo.title}"
            val summaryText = buildString {
                append(quickTodo.dueLabel)
                if (countdownLabel.isNotBlank()) append(" · $countdownLabel")
                if (pendingTodoCount > 1) append(" · 共 ${pendingTodoCount} 项待办")
                if (showTomorrowPreview && tomorrowSessions.isNotEmpty()) append(" · 明日${tomorrowSessions.size}节课")
            }
            val allLines = buildMergedTodayLines(emptyList()).toMutableList()
            if (showTomorrowPreview && tomorrowSessions.isNotEmpty()) {
                allLines += "—— 明日课程预览 ——"
                allLines += tomorrowSessions.take(3).map { formatClassRow(it) }
            }
            return OngoingNotificationContent(
                title = title,
                summaryText = summaryText,
                expandedText = allLines.joinToString("\n"),
                inboxLines = capInboxLines(allLines),
                inboxSummary = if (includeCourses) "第${week}周 · 待办 ${pendingTodoCount} 项" else "待办 ${pendingTodoCount} 项",
                countdownTargetMillis = countdownTargetMillis,
                countdownLabel = countdownLabel,
                quickCompleteTodoId = quickTodo.id,
                quickCompleteTodoTitle = quickTodo.title,
            )
        }

        if (showTomorrowPreview) {
            val tomorrowWeek = TimetableCalculator.currentWeekNumber(config, tomorrow)
            val title = "今日课程已结束 · 明日预告（第${tomorrowWeek}周）"
            val summaryText = if (tomorrowSessions.isEmpty()) {
                "明日全天无课，好好休息"
            } else {
                val first = tomorrowSessions.first()
                val room = if (displayConfig.showRoomAndTeacher && first.entry.room.isNotBlank()) " · ${first.entry.room}" else ""
                "明日共 ${tomorrowSessions.size} 节 · 首节 ${first.startLabel} ${first.entry.name}$room"
            }
            val allLines = if (tomorrowSessions.isEmpty()) {
                listOf("明日全天无课。")
            } else {
                tomorrowSessions.map { formatClassRow(it) }
            }
            return OngoingNotificationContent(
                title = title,
                summaryText = summaryText,
                expandedText = allLines.joinToString("\n"),
                inboxLines = capInboxLines(allLines),
                inboxSummary = "明日第${tomorrowWeek}周 · 共${tomorrowSessions.size}节",
            )
        }

        val freeTitle = "今日无课 · ${weekdayLabelCn(today.dayOfWeek.value)} 第${week}周"
        val freeSummary = if (tomorrowSessions.isEmpty()) "今日全天无课，点击查看整周课表" else "今日无课，明日有 ${tomorrowSessions.size} 节课"
        val allLines = if (tomorrowSessions.isEmpty()) {
            listOf("今日全天无课，点击打开完整课程表。")
        } else {
            listOf("明日课程预览：") + tomorrowSessions.map { formatClassRow(it) }
        }
        return OngoingNotificationContent(
            title = freeTitle,
            summaryText = freeSummary,
            expandedText = allLines.joinToString("\n"),
            inboxLines = capInboxLines(allLines),
            inboxSummary = "第${week}周 · ${weekdayLabelCn(today.dayOfWeek.value)}",
        )
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { mgr.deleteNotificationChannel(LEGACY_CHANNEL_TIMETABLE_ONGOING) }
        val channel = NotificationChannel(
            CHANNEL_TIMETABLE_ONGOING,
            "通知栏与锁屏常驻课表",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "静音高可见展示今日课程、实时倒计时与待办清单，可在锁屏与通知栏顶部常驻查看，不响铃不震动。"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        mgr.createNotificationChannel(channel)
    }

    fun openOngoingChannelSettings(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext ?: context
        ensureChannel(appCtx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, appCtx.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_TIMETABLE_ONGOING)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (channelIntent.resolveActivity(appCtx.packageManager) != null &&
                runCatching { appCtx.startActivity(channelIntent) }.isSuccess
            ) {
                return true to "已打开常驻课表通知渠道设置，请确认开启「锁屏显示 / 悬浮窗外显示」，设为静音即可置顶不打扰。"
            }
        }
        val appNotifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, appCtx.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (runCatching { appCtx.startActivity(appNotifIntent) }.isSuccess) {
            true to "已打开系统通知权限设置页，请找到「通知栏与锁屏常驻课表」允许锁屏显示。"
        } else {
            false to "无法自动跳转系统通知设置，请在系统设置 → 通知与状态栏 → 个人助理中开启锁屏通知。"
        }
    }

    fun setEnabled(context: Context, enabled: Boolean): Pair<Boolean, String> {
        val appCtx = context.applicationContext ?: context
        if (enabled && !NotificationManagerCompat.from(appCtx).areNotificationsEnabled()) {
            return false to "请先开启「个人助理」的系统通知权限，再开启通知栏/锁屏常驻课表。"
        }
        TimetableDesktopPrefs.setOngoingEnabled(appCtx, enabled)
        if (enabled) {
            syncIfEnabled(appCtx)
            TimetableWidgets.scheduleNextAutoRefresh(appCtx)
            return true to "已开启通知栏与锁屏常驻课表与待办，支持实时倒计时与通知栏一键完成待办。"
        } else {
            runCatching { NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID) }
            if (TimetableWidgets.placementStatus(appCtx).totalCount == 0) {
                TimetableWidgets.cancelAutoRefresh(appCtx)
            }
            return true to "已关闭通知栏常驻课表。"
        }
    }

    fun syncIfEnabled(context: Context, preloadedTodos: List<JsonObject>? = null) {
        val appCtx = context.applicationContext ?: context
        if (!TimetableDesktopPrefs.isOngoingEnabled(appCtx)) {
            runCatching { NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID) }
            return
        }
        if (!NotificationManagerCompat.from(appCtx).areNotificationsEnabled()) return

        ensureChannel(appCtx)
        val config = TimetableStore(appCtx).load()
        val todos = preloadedTodos ?: TimetableTodoPlanner.loadPendingTodos(appCtx)
        val displayConfig = TimetableDesktopPrefs.loadOngoingConfig(appCtx)
        val content = buildNotificationContent(config, rawTodos = todos, displayConfig = displayConfig)

        val openIntent = LocalReminderScheduler.buildLaunchIntent(
            appCtx,
            ReminderNavTarget(tab = 1, subScreen = "timetable"),
        )
        val contentPi = PendingIntent.getActivity(
            appCtx,
            46_202,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val refreshPi = PendingIntent.getBroadcast(
            appCtx,
            46_203,
            Intent(appCtx, TimetableOngoingActionReceiver::class.java).apply { action = ACTION_ONGOING_REFRESH },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissPi = PendingIntent.getBroadcast(
            appCtx,
            46_204,
            Intent(appCtx, TimetableOngoingActionReceiver::class.java).apply { action = ACTION_ONGOING_DISMISS },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle(content.title)
        if (content.inboxSummary.isNotBlank()) {
            inboxStyle.setSummaryText(content.inboxSummary)
        }
        val lines = content.inboxLines.ifEmpty {
            content.expandedText.lines().filter { it.isNotBlank() }
        }
        for (line in lines) {
            inboxStyle.addLine(line)
        }

        val builder = NotificationCompat.Builder(appCtx, CHANNEL_TIMETABLE_ONGOING)
            .setSmallIcon(R.drawable.ic_appica_calendar_event)
            .setContentTitle(content.title)
            .setContentText(content.summaryText)
            .setStyle(inboxStyle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(contentPi)

        val targetMillis = content.countdownTargetMillis
        if (targetMillis != null && targetMillis > System.currentTimeMillis()) {
            builder
                .setWhen(targetMillis)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        } else {
            builder
                .setShowWhen(false)
                .setUsesChronometer(false)
        }

        val quickTodoId = content.quickCompleteTodoId
        if (!quickTodoId.isNullOrBlank()) {
            val shortTitle = content.quickCompleteTodoTitle.orEmpty().trim().take(6).ifBlank { "待办" }
            val completePi = PendingIntent.getBroadcast(
                appCtx,
                46_205,
                Intent(appCtx, TimetableOngoingActionReceiver::class.java).apply {
                    action = ACTION_ONGOING_COMPLETE_TODO
                    putExtra(EXTRA_TODO_ID, quickTodoId)
                    putExtra(EXTRA_TODO_TITLE, content.quickCompleteTodoTitle.orEmpty())
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "✓ 完成：$shortTitle", completePi)
        }

        builder
            .addAction(0, "刷新", refreshPi)
            .addAction(0, "关闭常驻", dismissPi)

        runCatching { NotificationManagerCompat.from(appCtx).notify(NOTIFICATION_ID, builder.build()) }
    }
}
