package ai.pa.android.local

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.OutcomeReceiver
import android.os.Process
import android.provider.CalendarContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * R7 Phone App Connectors:
 * 1. System Calendar (CalendarContract read + conflict detection + explicit confirmed write)
 * 2. App Usage Stats (UsageStatsManager local-only daily summary + grounded insight)
 * 3. Xiaomi Health / Mi Fitness (Android 14+ Health Connect + local step sensor + Mi Fitness CSV/JSON import)
 *
 * Privacy guarantees:
 * - Every connector is OFF by default until explicitly enabled by the user.
 * - Disconnecting a connector immediately stops reading OS data and clears cached snapshots.
 * - Main chat only receives bounded read-only excerpts when the user asks about that domain AND the connector is ON.
 */

internal data class ConnectorConfig(
    val calendarEnabled: Boolean = false,
    val calendarWriteEnabled: Boolean = false,
    val usageStatsEnabled: Boolean = false,
    val xiaomiHealthEnabled: Boolean = false,
)

internal class ConnectorSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): ConnectorConfig = ConnectorConfig(
        calendarEnabled = prefs.getBoolean(KEY_CAL_ENABLED, false),
        calendarWriteEnabled = prefs.getBoolean(KEY_CAL_WRITE, false),
        usageStatsEnabled = prefs.getBoolean(KEY_USAGE_ENABLED, false),
        xiaomiHealthEnabled = prefs.getBoolean(KEY_MI_HEALTH_ENABLED, false),
    )

    fun setCalendar(enabled: Boolean, writeEnabled: Boolean? = null) {
        prefs.edit().apply {
            putBoolean(KEY_CAL_ENABLED, enabled)
            if (!enabled) putBoolean(KEY_CAL_WRITE, false)
            else if (writeEnabled != null) putBoolean(KEY_CAL_WRITE, writeEnabled)
        }.apply()
    }

    fun setUsageStats(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USAGE_ENABLED, enabled).apply()
    }

    fun setXiaomiHealth(enabled: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_MI_HEALTH_ENABLED, enabled)
            if (!enabled) {
                remove(KEY_MI_IMPORT_JSON)
                remove(KEY_STEP_BASE_DATE)
                remove(KEY_STEP_BASE_COUNT)
            }
        }.apply()
    }

    fun saveImportedHealth(metrics: HealthDayMetrics) {
        prefs.edit().putString(KEY_MI_IMPORT_JSON, json.encodeToString(metrics)).apply()
    }

    fun loadImportedHealth(): HealthDayMetrics? {
        val raw = prefs.getString(KEY_MI_IMPORT_JSON, null) ?: return null
        return runCatching { json.decodeFromString<HealthDayMetrics>(raw) }.getOrNull()
    }

    fun computeTodayStepsFromSensor(totalSinceBoot: Float): Int {
        val today = LocalDate.now().toString()
        val savedDate = prefs.getString(KEY_STEP_BASE_DATE, "")
        val savedBase = prefs.getFloat(KEY_STEP_BASE_COUNT, -1f)
        val total = totalSinceBoot.toInt().coerceAtLeast(0)
        if (savedDate != today || savedBase < 0f || total < savedBase.toInt()) {
            prefs.edit().putString(KEY_STEP_BASE_DATE, today).putFloat(KEY_STEP_BASE_COUNT, total.toFloat()).apply()
            return 0
        }
        return (total - savedBase.toInt()).coerceAtLeast(0)
    }

    companion object {
        private const val PREFS_NAME = "phone_connectors_v1"
        private const val KEY_CAL_ENABLED = "calendar_enabled"
        private const val KEY_CAL_WRITE = "calendar_write_enabled"
        private const val KEY_USAGE_ENABLED = "usage_stats_enabled"
        private const val KEY_MI_HEALTH_ENABLED = "xiaomi_health_enabled"
        private const val KEY_MI_IMPORT_JSON = "mi_health_import_json"
        private const val KEY_STEP_BASE_DATE = "step_base_date"
        private const val KEY_STEP_BASE_COUNT = "step_base_count"
    }
}

internal data class CalendarEventItem(
    val id: Long,
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
    val calendarName: String,
    val location: String = "",
) {
    fun timeLabel(zone: ZoneId = ZoneId.systemDefault()): String {
        val start = Instant.ofEpochMilli(startMillis).atZone(zone)
        val end = Instant.ofEpochMilli(endMillis).atZone(zone)
        val today = LocalDate.now(zone)
        val dayPrefix = when (start.toLocalDate()) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            else -> start.format(DateTimeFormatter.ofPattern("MM-dd"))
        }
        if (allDay) return "$dayPrefix 全天"
        val hm = DateTimeFormatter.ofPattern("HH:mm")
        return "$dayPrefix ${start.format(hm)}–${end.format(hm)}"
    }

    fun isToday(zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val today = LocalDate.now(zone)
        val startDay = Instant.ofEpochMilli(startMillis).atZone(zone).toLocalDate()
        val endDay = Instant.ofEpochMilli((endMillis - 1L).coerceAtLeast(startMillis)).atZone(zone).toLocalDate()
        return !today.isBefore(startDay) && !today.isAfter(endDay)
    }
}

internal data class TodoCalendarConflict(
    val todoId: String,
    val todoTitle: String,
    val eventTitle: String,
    val eventTimeLabel: String,
    val reason: String,
)

internal data class CalendarSnapshot(
    val enabled: Boolean = false,
    val writeEnabled: Boolean = false,
    val hasReadPermission: Boolean = false,
    val hasWritePermission: Boolean = false,
    val accountCount: Int = 0,
    val todayEvents: List<CalendarEventItem> = emptyList(),
    val upcomingEvents: List<CalendarEventItem> = emptyList(),
    val conflicts: List<TodoCalendarConflict> = emptyList(),
    val error: String = "",
)

internal data class AppUsageItem(
    val packageName: String,
    val appName: String,
    val minutes: Int,
)

internal data class AppUsageSnapshot(
    val enabled: Boolean = false,
    val hasPermission: Boolean = false,
    val totalMinutes: Int = 0,
    val topApps: List<AppUsageItem> = emptyList(),
    val insight: String = "",
    val error: String = "",
)

@Serializable
internal data class HealthDayMetrics(
    val date: String = "",
    val steps: Int = 0,
    val sleepMinutes: Int = 0,
    val heartRateBpm: Int = 0,
    val activeCalories: Int = 0,
    val source: String = "",
)

internal data class XiaomiHealthSnapshot(
    val enabled: Boolean = false,
    val miHealthInstalled: Boolean = false,
    val healthConnectAvailable: Boolean = false,
    val hasHealthConnectPermission: Boolean = false,
    val hasActivityPermission: Boolean = false,
    val metrics: HealthDayMetrics? = null,
    val note: String = "",
)

internal data class PhoneConnectorsSnapshot(
    val calendar: CalendarSnapshot = CalendarSnapshot(),
    val usage: AppUsageSnapshot = AppUsageSnapshot(),
    val xiaomiHealth: XiaomiHealthSnapshot = XiaomiHealthSnapshot(),
    val refreshedAt: String = "",
) {
    val enabledCount: Int
        get() = listOf(calendar.enabled, usage.enabled, xiaomiHealth.enabled).count { it }
}

internal object SystemCalendarConnector {
    fun hasReadPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun hasWritePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun readSnapshot(context: Context, enabled: Boolean, writeEnabled: Boolean, todos: List<JsonObject>): CalendarSnapshot {
        val canRead = hasReadPermission(context)
        val canWrite = hasWritePermission(context)
        if (!enabled) {
            return CalendarSnapshot(enabled = false, writeEnabled = false, hasReadPermission = canRead, hasWritePermission = canWrite)
        }
        if (!canRead) {
            return CalendarSnapshot(
                enabled = true,
                writeEnabled = writeEnabled,
                hasReadPermission = false,
                hasWritePermission = canWrite,
                error = "尚未授予系统日历读取权限",
            )
        }
        return runCatching {
            val zone = ZoneId.systemDefault()
            val startOfToday = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val endWindow = LocalDate.now(zone).plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
            val calNames = mutableMapOf<Long, String>()
            var accountCount = 0
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
                "${CalendarContract.Calendars.VISIBLE} = 1",
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    accountCount++
                    calNames[c.getLong(0)] = c.getString(1).orEmpty().ifBlank { "系统日历" }
                }
            }
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            android.content.ContentUris.appendId(builder, startOfToday)
            android.content.ContentUris.appendId(builder, endWindow)
            val projection = arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.CALENDAR_ID,
                CalendarContract.Instances.EVENT_LOCATION,
            )
            val all = mutableListOf<CalendarEventItem>()
            context.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                while (c.moveToNext() && all.size < 40) {
                    val title = c.getString(1).orEmpty().trim()
                    if (title.isBlank()) continue
                    val begin = c.getLong(2)
                    val end = c.getLong(3).coerceAtLeast(begin)
                    val allDay = c.getInt(4) == 1
                    val calId = c.getLong(5)
                    val loc = c.getString(6).orEmpty().trim()
                    all += CalendarEventItem(
                        id = c.getLong(0),
                        title = title,
                        startMillis = begin,
                        endMillis = end,
                        allDay = allDay,
                        calendarName = calNames[calId] ?: "系统日历",
                        location = loc,
                    )
                }
            }
            val todayList = all.filter { it.isToday(zone) }
            val conflicts = detectConflicts(all, todos, zone)
            CalendarSnapshot(
                enabled = true,
                writeEnabled = writeEnabled,
                hasReadPermission = true,
                hasWritePermission = canWrite,
                accountCount = accountCount,
                todayEvents = todayList,
                upcomingEvents = all,
                conflicts = conflicts,
            )
        }.getOrElse { e ->
            CalendarSnapshot(
                enabled = true,
                writeEnabled = writeEnabled,
                hasReadPermission = true,
                hasWritePermission = canWrite,
                error = "读取系统日历失败：${e.message ?: "未知错误"}",
            )
        }
    }

    /** Pure, testable conflict detector between calendar events and pending local todos with resolved times. */
    fun detectConflicts(
        events: List<CalendarEventItem>,
        todos: List<JsonObject>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<TodoCalendarConflict> {
        if (events.isEmpty() || todos.isEmpty()) return emptyList()
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val out = mutableListOf<TodoCalendarConflict>()
        for (todo in todos) {
            if (todo.str("status") == "done") continue
            val resolved = todo.str("due_at").ifBlank { todo.str("resolved_due_at") }.trim()
            if (resolved.length < 16) continue
            val todoMillis = runCatching {
                LocalDateTime.parse(resolved.take(16), fmt).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull() ?: continue
            val todoTitle = todo.str("title").trim()
            for (ev in events) {
                if (ev.allDay) continue
                val overlap = todoMillis in (ev.startMillis - 30 * 60_000L)..(ev.endMillis + 30 * 60_000L)
                if (overlap) {
                    val timeLabel = ev.timeLabel(zone)
                    out += TodoCalendarConflict(
                        todoId = todo.str("id"),
                        todoTitle = todoTitle,
                        eventTitle = ev.title,
                        eventTimeLabel = timeLabel,
                        reason = "待办「$todoTitle」（$resolved）与系统日历「${ev.title}」（$timeLabel）时间接近或重叠",
                    )
                    break
                }
            }
        }
        return out
    }

    fun writeEvent(context: Context, title: String, startMillis: Long, endMillis: Long, description: String = ""): Long {
        require(hasWritePermission(context)) { "尚未授予系统日历写入权限" }
        val calId = findPrimaryWritableCalendarId(context) ?: throw IllegalStateException("未找到可写入的系统日历账户")
        val values = ContentValues().apply {
            put(CalendarContract.Events.DTSTART, startMillis)
            put(CalendarContract.Events.DTEND, endMillis.coerceAtLeast(startMillis + 30 * 60_000L))
            put(CalendarContract.Events.TITLE, title.trim())
            put(CalendarContract.Events.DESCRIPTION, description.trim())
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw IllegalStateException("写入系统日历失败")
        return uri.lastPathSegment?.toLongOrNull() ?: 0L
    }

    private fun findPrimaryWritableCalendarId(context: Context): Long? {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        var fallback: Long? = null
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}",
            null,
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (fallback == null) fallback = id
                if (c.getInt(1) == 1) return id
            }
        }
        return fallback
    }
}

internal object AppUsageConnector {
    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun openUsageSettings(context: Context): Boolean = runCatching {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun readSnapshot(context: Context, enabled: Boolean): AppUsageSnapshot {
        val granted = hasPermission(context)
        if (!enabled) return AppUsageSnapshot(enabled = false, hasPermission = granted)
        if (!granted) {
            return AppUsageSnapshot(
                enabled = true,
                hasPermission = false,
                error = "尚未在系统设置中开启「使用情况访问权限」",
            )
        }
        return runCatching {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val zone = ZoneId.systemDefault()
            val start = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val now = System.currentTimeMillis()
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, now).orEmpty()
            val pm = context.packageManager
            val byPkg = mutableMapOf<String, Long>()
            for (s in stats) {
                val fg = s.totalTimeInForeground
                if (fg <= 0L) continue
                val pkg = s.packageName ?: continue
                if (pkg == "android" || pkg.contains("systemui") || pkg.contains("launcher") || pkg.contains("inputmethod")) continue
                byPkg[pkg] = (byPkg[pkg] ?: 0L) + fg
            }
            val items = byPkg.entries
                .map { (pkg, ms) ->
                    val label = runCatching {
                        val info = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(info)?.toString().orEmpty()
                    }.getOrNull().orEmpty().ifBlank { pkg.substringAfterLast('.') }
                    AppUsageItem(pkg, label, (ms / 60_000L).toInt())
                }
                .filter { it.minutes >= 1 }
                .sortedByDescending { it.minutes }
            val total = items.sumOf { it.minutes }
            val top = items.take(8)
            AppUsageSnapshot(
                enabled = true,
                hasPermission = true,
                totalMinutes = total,
                topApps = top,
                insight = buildUsageInsight(total, top),
            )
        }.getOrElse { e ->
            AppUsageSnapshot(enabled = true, hasPermission = true, error = "读取应用使用统计失败：${e.message ?: "未知错误"}")
        }
    }

    fun buildUsageInsight(totalMinutes: Int, topApps: List<AppUsageItem>): String {
        if (totalMinutes <= 0 || topApps.isEmpty()) return "今日暂未记录到明显前台使用时长。"
        val top = topApps.first()
        val totalDesc = formatMinutes(totalMinutes)
        return when {
            totalMinutes >= 300 -> "今日累计亮屏使用约 $totalDesc，其中「${top.appName}」占比最高（${formatMinutes(top.minutes)}），建议注意分段休息。"
            top.minutes >= 90 -> "今日累计使用 $totalDesc，主要集中在「${top.appName}」（${formatMinutes(top.minutes)}）。"
            else -> "今日累计使用 $totalDesc，使用最多的应用为「${top.appName}」（${formatMinutes(top.minutes)}）。"
        }
    }

    fun formatMinutes(minutes: Int): String = when {
        minutes < 60 -> "${minutes} 分钟"
        minutes % 60 == 0 -> "${minutes / 60} 小时"
        else -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    }
}

internal object XiaomiHealthConnector {
    private val MI_HEALTH_PACKAGES = listOf("com.mi.health", "com.xiaomi.hm.health")
    private const val HEALTH_CONNECT_PKG = "com.google.android.apps.healthdata"

    fun isXiaomiHealthInstalled(context: Context): Boolean =
        MI_HEALTH_PACKAGES.any { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        }

    fun openXiaomiHealthApp(context: Context): Boolean {
        for (pkg in MI_HEALTH_PACKAGES) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { context.startActivity(intent); true }.getOrDefault(false)
        }
        return false
    }

    fun isHealthConnectAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 34) {
            val mgr = runCatching { context.getSystemService(android.health.connect.HealthConnectManager::class.java) }.getOrNull()
            if (mgr != null) return true
        }
        return runCatching { context.packageManager.getPackageInfo(HEALTH_CONNECT_PKG, 0); true }.getOrDefault(false)
    }

    fun hasHealthConnectPermissions(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return ContextCompat.checkSelfPermission(context, "android.permission.health.READ_STEPS") == PackageManager.PERMISSION_GRANTED
    }

    fun hasActivityPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        } else true

    fun openHealthConnectSettings(context: Context): Boolean = runCatching {
        val action = if (Build.VERSION.SDK_INT >= 34) {
            "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS"
        } else {
            "androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"
        }
        val intent = Intent(action).apply {
            if (Build.VERSION.SDK_INT >= 34) putExtra(Intent.EXTRA_PACKAGE_NAME, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    suspend fun readSnapshot(context: Context, settings: ConnectorSettings, enabled: Boolean): XiaomiHealthSnapshot {
        val miInstalled = isXiaomiHealthInstalled(context)
        val hcAvailable = isHealthConnectAvailable(context)
        val hasHc = hasHealthConnectPermissions(context)
        val hasAct = hasActivityPermission(context)
        if (!enabled) {
            return XiaomiHealthSnapshot(
                enabled = false,
                miHealthInstalled = miInstalled,
                healthConnectAvailable = hcAvailable,
                hasHealthConnectPermission = hasHc,
                hasActivityPermission = hasAct,
            )
        }

        // Priority 1: Android 14+ platform Health Connect (receives synced Mi Fitness data)
        var metrics: HealthDayMetrics? = if (Build.VERSION.SDK_INT >= 34 && hasHc) {
            readPlatformHealthConnect(context)
        } else null

        // Priority 2: User-imported Xiaomi Health CSV/JSON export
        val imported = settings.loadImportedHealth()
        if (metrics == null && imported != null) {
            metrics = imported
        }

        // Priority 3: Local hardware step counter sensor (zero-dependency fallback for CN Xiaomi/HyperOS)
        if ((metrics == null || metrics.steps == 0) && hasAct) {
            val sensorSteps = readLocalStepSensorToday(context, settings)
            if (sensorSteps != null && sensorSteps > 0) {
                metrics = (metrics ?: HealthDayMetrics(date = LocalDate.now().toString())).copy(
                    steps = sensorSteps,
                    source = if (metrics?.source.isNullOrBlank()) "本机步数传感器" else "${metrics!!.source} + 本机计步",
                )
            }
        }

        val note = when {
            metrics != null -> "数据来源：${metrics.source.ifBlank { "本地健康汇总" }}（仅本机读取）"
            hcAvailable && !hasHc -> "已检测到系统健康连接：授予健康权限并在「小米运动健康 → 隐私/数据同步」开启同步即可自动读取步数与睡眠；也可直接导入小米健康导出文件。"
            miInstalled -> "已检测到小米运动健康。国行 HyperOS 若未内置系统健康连接，可开启本机计步权限，或在小米运动健康导出数据后一键导入（CSV/JSON）。"
            else -> "未检测到小米运动健康 App；你仍可开启本机步数传感器或导入小米健康导出的 CSV/JSON 数据。"
        }

        return XiaomiHealthSnapshot(
            enabled = true,
            miHealthInstalled = miInstalled,
            healthConnectAvailable = hcAvailable,
            hasHealthConnectPermission = hasHc,
            hasActivityPermission = hasAct,
            metrics = metrics,
            note = note,
        )
    }

    private suspend fun readPlatformHealthConnect(context: Context): HealthDayMetrics? {
        if (Build.VERSION.SDK_INT < 34) return null
        val mgr = runCatching { context.getSystemService(android.health.connect.HealthConnectManager::class.java) }.getOrNull() ?: return null
        val zone = ZoneId.systemDefault()
        val startToday = LocalDate.now(zone).atStartOfDay(zone).toInstant()
        val now = Instant.now()
        val exec = Executors.newSingleThreadExecutor()
        return try {
            val steps = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Int> { cont ->
                    val req = android.health.connect.ReadRecordsRequestUsingFilters.Builder(
                        android.health.connect.datatypes.StepsRecord::class.java,
                    ).setTimeRangeFilter(
                        android.health.connect.TimeInstantRangeFilter.Builder().setStartTime(startToday).setEndTime(now).build(),
                    ).build()
                    mgr.readRecords(req, exec, object : OutcomeReceiver<android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord>, android.health.connect.HealthConnectException> {
                        override fun onResult(result: android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord>) {
                            val total = result.records.sumOf { it.count }.toInt()
                            if (cont.isActive) cont.resume(total)
                        }
                        override fun onError(error: android.health.connect.HealthConnectException) {
                            if (cont.isActive) cont.resume(0)
                        }
                    })
                }
            } ?: 0

            val sleepMinutes = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Int> { cont ->
                    val req = android.health.connect.ReadRecordsRequestUsingFilters.Builder(
                        android.health.connect.datatypes.SleepSessionRecord::class.java,
                    ).setTimeRangeFilter(
                        android.health.connect.TimeInstantRangeFilter.Builder().setStartTime(startToday.minusSeconds(12 * 3600)).setEndTime(now).build(),
                    ).build()
                    mgr.readRecords(req, exec, object : OutcomeReceiver<android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.SleepSessionRecord>, android.health.connect.HealthConnectException> {
                        override fun onResult(result: android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.SleepSessionRecord>) {
                            val mins = result.records.sumOf { ((it.endTime.epochSecond - it.startTime.epochSecond) / 60L).coerceAtLeast(0L) }.toInt()
                            if (cont.isActive) cont.resume(mins)
                        }
                        override fun onError(error: android.health.connect.HealthConnectException) {
                            if (cont.isActive) cont.resume(0)
                        }
                    })
                }
            } ?: 0

            val hr = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Int> { cont ->
                    val req = android.health.connect.ReadRecordsRequestUsingFilters.Builder(
                        android.health.connect.datatypes.HeartRateRecord::class.java,
                    ).setTimeRangeFilter(
                        android.health.connect.TimeInstantRangeFilter.Builder().setStartTime(startToday).setEndTime(now).build(),
                    ).build()
                    mgr.readRecords(req, exec, object : OutcomeReceiver<android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.HeartRateRecord>, android.health.connect.HealthConnectException> {
                        override fun onResult(result: android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.HeartRateRecord>) {
                            val latest = result.records.lastOrNull()?.samples?.lastOrNull()?.beatsPerMinute?.toInt() ?: 0
                            if (cont.isActive) cont.resume(latest)
                        }
                        override fun onError(error: android.health.connect.HealthConnectException) {
                            if (cont.isActive) cont.resume(0)
                        }
                    })
                }
            } ?: 0

            if (steps == 0 && sleepMinutes == 0 && hr == 0) null
            else HealthDayMetrics(
                date = LocalDate.now(zone).toString(),
                steps = steps,
                sleepMinutes = sleepMinutes,
                heartRateBpm = hr,
                source = "系统健康连接（小米健康同步）",
            )
        } catch (_: Exception) {
            null
        } finally {
            exec.shutdown()
        }
    }

    private suspend fun readLocalStepSensorToday(context: Context, settings: ConnectorSettings): Int? {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null
        return withTimeoutOrNull(1_500L) {
            suspendCancellableCoroutine<Int?> { cont ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        sm.unregisterListener(this)
                        val v = event.values.firstOrNull()
                        if (cont.isActive) cont.resume(if (v != null) settings.computeTodayStepsFromSensor(v) else null)
                    }
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                cont.invokeOnCancellation { sm.unregisterListener(listener) }
            }
        }
    }

    /** Pure, testable parser for Xiaomi Health / Mi Fitness exported CSV or JSON files. */
    fun parseXiaomiHealthExport(fileName: String, rawText: String): HealthDayMetrics {
        val trimmed = rawText.trim().removePrefix("\uFEFF")
        require(trimmed.isNotEmpty()) { "导入的健康数据文件为空" }
        val lowerName = fileName.lowercase()
        if (lowerName.endsWith(".json") || trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val root = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
                ?: throw IllegalArgumentException("JSON 格式无法解析")
            val obj = when (root) {
                is JsonObject -> root
                is JsonArray -> root.lastOrNull { it is JsonObject } as? JsonObject
                else -> null
            } ?: throw IllegalArgumentException("未在 JSON 中找到健康数据记录")
            fun num(vararg keys: String): Int {
                for (k in keys) {
                    val v = (obj[k] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
                    v.toDoubleOrNull()?.let { return it.toInt() }
                }
                return 0
            }
            val date = listOf("date", "day", "time", "日期").firstNotNullOfOrNull { k ->
                (obj[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            } ?: LocalDate.now().toString()
            val steps = num("steps", "step", "step_count", "步数")
            val sleep = num("sleep_minutes", "sleepMinutes", "sleep", "睡眠分钟", "睡眠时长")
            val hr = num("heart_rate", "heartRate", "bpm", "avg_hr", "心率")
            val cal = num("calories", "active_calories", "kcal", "热量")
            require(steps > 0 || sleep > 0 || hr > 0 || cal > 0) { "未识别到步数、睡眠或心率字段" }
            return HealthDayMetrics(date = date.take(16), steps = steps, sleepMinutes = sleep, heartRateBpm = hr, activeCalories = cal, source = "小米健康导入（${fileName.take(32)}）")
        }

        // CSV parser (supports Chinese & English headers from Mi Fitness / Zepp Life exports)
        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotBlank() }
        require(lines.size >= 2) { "CSV 至少需要表头与一行数据" }
        val headers = lines.first().split(',', '\t').map { it.trim().trim('"').lowercase() }
        val lastRow = lines.last().split(',', '\t').map { it.trim().trim('"') }
        fun col(vararg patterns: String): String {
            val idx = headers.indexOfFirst { h -> patterns.any { p -> h.contains(p) } }
            return if (idx in lastRow.indices) lastRow[idx] else ""
        }
        val date = col("date", "day", "time", "日期").ifBlank { LocalDate.now().toString() }.take(16)
        val steps = col("step", "步数").toDoubleOrNull()?.toInt() ?: 0
        val sleepRaw = col("sleep", "睡眠").toDoubleOrNull() ?: 0.0
        val sleepMins = if (sleepRaw in 0.5..24.0 && headers.any { it.contains("hour") || it.contains("小时") }) (sleepRaw * 60).toInt() else sleepRaw.toInt()
        val hr = col("heart", "hr", "bpm", "心率").toDoubleOrNull()?.toInt() ?: 0
        val cal = col("cal", "kcal", "热量", "卡路里").toDoubleOrNull()?.toInt() ?: 0
        require(steps > 0 || sleepMins > 0 || hr > 0 || cal > 0) { "CSV 中未识别到步数/睡眠/心率列" }
        return HealthDayMetrics(
            date = date,
            steps = steps,
            sleepMinutes = sleepMins,
            heartRateBpm = hr,
            activeCalories = cal,
            source = "小米健康导入（${fileName.take(32)}）",
        )
    }
}

internal class PhoneConnectorsManager(private val context: Context) {
    val settings = ConnectorSettings(context)

    suspend fun refresh(todos: List<JsonObject>): PhoneConnectorsSnapshot {
        val cfg = settings.load()
        val cal = SystemCalendarConnector.readSnapshot(context, cfg.calendarEnabled, cfg.calendarWriteEnabled, todos)
        val usage = AppUsageConnector.readSnapshot(context, cfg.usageStatsEnabled)
        val health = XiaomiHealthConnector.readSnapshot(context, settings, cfg.xiaomiHealthEnabled)
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        return PhoneConnectorsSnapshot(calendar = cal, usage = usage, xiaomiHealth = health, refreshedAt = now)
    }

    /** Lightweight capability & live connection status manifest always injected into main chat (contains zero private data when OFF). */
    fun statusSummaryPrompt(): String {
        val cfg = settings.load()
        val calState = when {
            !cfg.calendarEnabled -> "未开启"
            !SystemCalendarConnector.hasReadPermission(context) -> "已开启（待授予系统日历读取权限）"
            cfg.calendarWriteEnabled && SystemCalendarConnector.hasWritePermission(context) -> "已连接（可读可写，已授权）"
            else -> "已连接（只读，已授权）"
        }
        val usageState = when {
            !cfg.usageStatsEnabled -> "未开启"
            !AppUsageConnector.hasPermission(context) -> "已开启（待在系统设置授予「使用情况访问权限」）"
            else -> "已连接（已授权，本机本地汇总）"
        }
        val miState = when {
            !cfg.xiaomiHealthEnabled -> "未开启"
            XiaomiHealthConnector.hasHealthConnectPermissions(context) -> "已连接（系统健康连接已授权）"
            settings.loadImportedHealth() != null -> "已连接（已导入小米健康数据）"
            XiaomiHealthConnector.hasActivityPermission(context) -> "已开启（本机计步已授权）"
            else -> "已开启（暂未授权健康连接或导入数据）"
        }
        return "当前手机内置「连接应用」实时状态（用户可在「设置 → 连接应用」或「资料 → 右上角菜单 → 连接应用」开启或断开）：\n" +
            "- 系统日历：$calState\n" +
            "- 手机应用使用统计：$usageState\n" +
            "- 小米运动健康：$miState\n" +
            "回答“连接了什么应用 / 你支持连接哪些应用 / 某连接状态”时请严格以此实时状态为准，不要漏报已开启项，也不要声称本应用不支持这些内置连接。"
    }

    /** Controlled, opt-in, read-only phone connector context for main chat. Returns empty unless connector is ON and query matches. */
    suspend fun chatContextFor(query: String, todos: List<JsonObject>): String {
        val cfg = settings.load()
        if (!cfg.calendarEnabled && !cfg.usageStatsEnabled && !cfg.xiaomiHealthEnabled) return ""
        val wantsOverview = Regex("连接.*应用|连了什么|连接了什么|应用连接|有哪些连接|还有连接").containsMatchIn(query)
        val wantsCal = cfg.calendarEnabled && (wantsOverview || Regex("日历|日程|课表|会议|安排|冲突|今天有什么|明天有什么|这周有什么").containsMatchIn(query))
        val wantsUsage = cfg.usageStatsEnabled && (wantsOverview || Regex("应用使用|使用情况|使用记录|手机使用|使用时长|屏幕时间|玩了多久|用了哪些|应用统计|沉迷|复盘|今日总结|app.*使用|软件.*使用", RegexOption.IGNORE_CASE).containsMatchIn(query))
        val wantsHealth = cfg.xiaomiHealthEnabled && (wantsOverview || Regex("小米健康|运动健康|步数|走了多少|睡眠|睡了多久|心率|运动|健康|卡路里").containsMatchIn(query))
        if (!wantsCal && !wantsUsage && !wantsHealth) return ""

        val parts = mutableListOf<String>()
        if (wantsCal) {
            val cal = SystemCalendarConnector.readSnapshot(context, enabled = true, writeEnabled = cfg.calendarWriteEnabled, todos = todos)
            if (cal.hasReadPermission) {
                val lines = cal.upcomingEvents.take(12).joinToString("\n") { ev ->
                    "- ${ev.timeLabel()} ${ev.title}" + (if (ev.location.isNotBlank()) "（${ev.location}）" else "")
                }
                val conflictText = if (cal.conflicts.isNotEmpty()) {
                    "\n时间冲突提示：\n" + cal.conflicts.joinToString("\n") { "- ${it.reason}" }
                } else ""
                parts += "【系统日历（只读，未来 7 天共 ${cal.upcomingEvents.size} 条）】\n" +
                    (lines.ifBlank { "未来 7 天暂无系统日历事件。" }) + conflictText
            } else {
                parts += "【系统日历】已开启连接，但尚未授予系统日历读取权限（请在「设置 → 连接应用」授权）。"
            }
        }
        if (wantsUsage) {
            val usage = AppUsageConnector.readSnapshot(context, enabled = true)
            if (usage.hasPermission) {
                val top = usage.topApps.take(6).joinToString("、") { "${it.appName} ${AppUsageConnector.formatMinutes(it.minutes)}" }
                parts += "【手机应用使用统计（今日本地汇总）】\n${usage.insight}" + (if (top.isNotBlank()) "\n明细：$top" else "")
            } else {
                parts += "【手机应用使用统计】已开启连接，但尚未在系统设置授予「使用情况访问权限」（请在「设置 → 连接应用」点击授权）。"
            }
        }
        if (wantsHealth) {
            val health = XiaomiHealthConnector.readSnapshot(context, settings, enabled = true)
            val m = health.metrics
            if (m != null) {
                val details = listOfNotNull(
                    if (m.steps > 0) "步数 ${m.steps} 步" else null,
                    if (m.sleepMinutes > 0) "睡眠 ${AppUsageConnector.formatMinutes(m.sleepMinutes)}" else null,
                    if (m.heartRateBpm > 0) "心率 ${m.heartRateBpm} bpm" else null,
                    if (m.activeCalories > 0) "热量 ${m.activeCalories} kcal" else null,
                ).joinToString("，")
                parts += "【小米健康 / 运动数据（${m.date} · ${m.source}）】\n$details"
            } else {
                parts += "【小米健康】已开启连接，但暂未读到今日数据（${health.note}）。"
            }
        }
        return parts.joinToString("\n\n")
    }
}
