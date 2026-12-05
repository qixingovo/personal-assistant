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
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal object TimetableDesktopStateBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun notifyChanged() {
        _version.value = System.currentTimeMillis()
    }
}

internal object TimetableDesktopPrefs {
    private const val PREFS_NAME = "pa_timetable_desktop_bridge"
    private const val KEY_ONGOING_ENABLED = "ongoing_enabled"
    private const val KEY_CALENDAR_SYNC_AT_MS = "calendar_sync_at_ms"
    private const val KEY_CALENDAR_SYNC_COUNT = "calendar_sync_count"
    private const val KEY_CALENDAR_NAME = "calendar_name"
    private const val KEY_SYNCED_EVENT_IDS = "synced_event_ids"

    data class Snapshot(
        val ongoingEnabled: Boolean = false,
        val lastCalendarSyncAtMs: Long = 0L,
        val lastCalendarSyncCount: Int = 0,
        val lastCalendarName: String = "",
    )

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSnapshot(context: Context): Snapshot {
        val p = prefs(context)
        return Snapshot(
            ongoingEnabled = p.getBoolean(KEY_ONGOING_ENABLED, false),
            lastCalendarSyncAtMs = p.getLong(KEY_CALENDAR_SYNC_AT_MS, 0L),
            lastCalendarSyncCount = p.getInt(KEY_CALENDAR_SYNC_COUNT, 0),
            lastCalendarName = p.getString(KEY_CALENDAR_NAME, "").orEmpty(),
        )
    }

    fun isOngoingEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ONGOING_ENABLED, false)

    fun setOngoingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONGOING_ENABLED, enabled).apply()
        TimetableDesktopStateBus.notifyChanged()
    }

    fun getSyncedEventIds(context: Context): Set<Long> {
        val raw = prefs(context).getString(KEY_SYNCED_EVENT_IDS, "").orEmpty()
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

    fun clearCalendarSyncRecord(context: Context) {
        prefs(context).edit()
            .remove(KEY_SYNCED_EVENT_IDS)
            .putLong(KEY_CALENDAR_SYNC_AT_MS, 0L)
            .putInt(KEY_CALENDAR_SYNC_COUNT, 0)
            .putString(KEY_CALENDAR_NAME, "")
            .apply()
        TimetableDesktopStateBus.notifyChanged()
    }
}

internal object TimetableCalendarSync {
    const val SYNC_MARKER = "[PA-TIMETABLE]"

    data class CalendarSyncSummary(
        val insertedCount: Int,
        val deletedCount: Int,
        val calendarName: String,
        val startWeek: Int,
        val endWeek: Int,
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

    fun syncToSystemCalendar(
        context: Context,
        config: TimetableConfig,
        fromDate: LocalDate = LocalDate.now(),
    ): Result<CalendarSyncSummary> = runCatching {
        val appCtx = context.applicationContext ?: context
        require(hasCalendarPermissions(appCtx)) { "尚未授予系统日历读写权限" }
        require(config.courses.isNotEmpty()) { "当前课表为空，请先导入或添加课程" }

        val targetCalendar = findBestWritableCalendar(appCtx)
            ?: error("未找到可写入的本地或账户系统日历")

        val deletedCount = deleteAllSyncedEvents(appCtx)
        val sessions = expandSemesterSessions(config, fromDate)
        val startWeek = TimetableCalculator.currentWeekNumber(config, fromDate).coerceAtLeast(1)
        val endWeek = config.maxWeek.coerceAtLeast(startWeek)

        val zone = ZoneId.systemDefault()
        val zoneIdStr = zone.id
        val insertedIds = mutableListOf<Long>()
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
            uri?.lastPathSegment?.toLongOrNull()?.let { insertedIds += it }
        }

        TimetableDesktopPrefs.recordCalendarSync(appCtx, insertedIds, targetCalendar.displayName)
        CalendarSyncSummary(
            insertedCount = insertedIds.size,
            deletedCount = deletedCount,
            calendarName = targetCalendar.displayName,
            startWeek = startWeek,
            endWeek = endWeek,
        )
    }

    fun clearSyncedEvents(context: Context): Result<Int> = runCatching {
        val appCtx = context.applicationContext ?: context
        require(hasCalendarPermissions(appCtx)) { "尚未授予系统日历读写权限" }
        val deleted = deleteAllSyncedEvents(appCtx)
        TimetableDesktopPrefs.clearCalendarSyncRecord(appCtx)
        deleted
    }

    private fun deleteAllSyncedEvents(context: Context): Int {
        val resolver = context.contentResolver
        var deleted = 0
        val savedIds = TimetableDesktopPrefs.getSyncedEventIds(context)
        for (id in savedIds) {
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

class TimetableOngoingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            TimetableOngoingNotification.ACTION_ONGOING_REFRESH -> {
                TimetableWidgets.refreshAll(context)
            }
            TimetableOngoingNotification.ACTION_ONGOING_DISMISS -> {
                TimetableOngoingNotification.setEnabled(context, false)
            }
        }
    }
}

internal object TimetableOngoingNotification {
    const val CHANNEL_TIMETABLE_ONGOING = "pa_timetable_ongoing_v1"
    const val NOTIFICATION_ID = 46_201
    const val ACTION_ONGOING_REFRESH = "ai.pa.android.local.ACTION_TIMETABLE_ONGOING_REFRESH"
    const val ACTION_ONGOING_DISMISS = "ai.pa.android.local.ACTION_TIMETABLE_ONGOING_DISMISS"

    data class OngoingNotificationContent(
        val title: String,
        val summaryText: String,
        val expandedText: String,
    )

    internal fun buildNotificationContent(
        config: TimetableConfig,
        now: LocalDateTime = LocalDateTime.now(),
    ): OngoingNotificationContent {
        if (config.courses.isEmpty()) {
            return OngoingNotificationContent(
                title = "课表尚未导入",
                summaryText = "点击进入「课程表」导入 WakeUp 或 .ics 课表",
                expandedText = "当前还没有课程数据，导入后将在这里常驻显示今日上课安排与下节教室。",
            )
        }

        val today = now.toLocalDate()
        val week = TimetableCalculator.currentWeekNumber(config, today)
        val todaySessions = TimetableCalculator.sessionsForDate(config, today)
        val (highlight, isOngoing) = TimetableCalculator.nextOrOngoingSession(config, now)
        val tomorrow = today.plusDays(1)
        val tomorrowSessions = TimetableCalculator.sessionsForDate(config, tomorrow)
        val showTomorrowPreview = todaySessions.isNotEmpty() && highlight == null

        fun formatRow(s: ResolvedClassSession): String {
            val room = if (s.entry.room.isNotBlank()) " · ${s.entry.room}" else ""
            return "${s.startLabel}-${s.endLabel}  ${s.entry.name}$room"
        }

        if (highlight != null) {
            val room = if (highlight.entry.room.isNotBlank()) " · ${highlight.entry.room}" else ""
            val title = if (isOngoing) {
                "上课中：${highlight.entry.name}$room"
            } else {
                val mins = ChronoUnit.MINUTES.between(now.toLocalTime(), highlight.startTime).coerceAtLeast(0L)
                val waitLabel = if (mins < 60L) "${mins}分后" else "${mins / 60}小时后"
                "下节($waitLabel)：${highlight.entry.name}$room"
            }
            val startIdx = todaySessions.indexOfFirst { it.entry.id == highlight.entry.id && it.startTime == highlight.startTime }
            val remaining = if (startIdx > 0) todaySessions.drop(startIdx) else todaySessions
            val summaryText = "${highlight.startLabel}-${highlight.endLabel} · 今日共 ${todaySessions.size} 节（第${week}周）"
            val expandedText = remaining.joinToString("\n") { formatRow(it) }
            return OngoingNotificationContent(title, summaryText, expandedText)
        }

        if (showTomorrowPreview) {
            val tomorrowWeek = TimetableCalculator.currentWeekNumber(config, tomorrow)
            val title = "今日课程已结束 · 明日预告（第${tomorrowWeek}周）"
            val summaryText = if (tomorrowSessions.isEmpty()) {
                "明日全天无课，好好休息"
            } else {
                val first = tomorrowSessions.first()
                val room = if (first.entry.room.isNotBlank()) " · ${first.entry.room}" else ""
                "明日共 ${tomorrowSessions.size} 节 · 首节 ${first.startLabel} ${first.entry.name}$room"
            }
            val expandedText = if (tomorrowSessions.isEmpty()) {
                "明日全天无课。"
            } else {
                tomorrowSessions.joinToString("\n") { formatRow(it) }
            }
            return OngoingNotificationContent(title, summaryText, expandedText)
        }

        return OngoingNotificationContent(
            title = "今日无课 · ${weekdayLabelCn(today.dayOfWeek.value)} 第${week}周",
            summaryText = if (tomorrowSessions.isEmpty()) "今日全天无课，点击查看整周课表" else "今日无课，明日有 ${tomorrowSessions.size} 节课",
            expandedText = if (tomorrowSessions.isEmpty()) {
                "今日全天无课，点击打开完整课程表。"
            } else {
                "明日课程预览：\n" + tomorrowSessions.joinToString("\n") { formatRow(it) }
            },
        )
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_TIMETABLE_ONGOING,
            "通知栏与锁屏常驻课表",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "静音展示今日及下一节课时间教室，可在锁屏与下拉通知栏直接查看，不响铃不震动。"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        mgr.createNotificationChannel(channel)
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
            return true to "已开启通知栏与锁屏常驻课表，状态将随上下课准点静默刷新。"
        } else {
            runCatching { NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID) }
            if (TimetableWidgets.placementStatus(appCtx).totalCount == 0) {
                TimetableWidgets.cancelAutoRefresh(appCtx)
            }
            return true to "已关闭通知栏常驻课表。"
        }
    }

    fun syncIfEnabled(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (!TimetableDesktopPrefs.isOngoingEnabled(appCtx)) {
            runCatching { NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID) }
            return
        }
        if (!NotificationManagerCompat.from(appCtx).areNotificationsEnabled()) return

        ensureChannel(appCtx)
        val config = TimetableStore(appCtx).load()
        val content = buildNotificationContent(config)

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

        val notification = NotificationCompat.Builder(appCtx, CHANNEL_TIMETABLE_ONGOING)
            .setSmallIcon(R.drawable.ic_appica_calendar_event)
            .setContentTitle(content.title)
            .setContentText(content.summaryText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.expandedText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(contentPi)
            .addAction(0, "刷新", refreshPi)
            .addAction(0, "关闭常驻", dismissPi)
            .build()

        runCatching { NotificationManagerCompat.from(appCtx).notify(NOTIFICATION_ID, notification) }
    }
}
