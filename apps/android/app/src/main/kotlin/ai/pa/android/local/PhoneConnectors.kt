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
    val alarmClockEnabled: Boolean = false,
    val calendarEnabled: Boolean = false,
    val calendarWriteEnabled: Boolean = false,
    val usageStatsEnabled: Boolean = false,
    val contactsEnabled: Boolean = false,
    val filesEnabled: Boolean = false,
    val locationEnabled: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val smsEnabled: Boolean = false,
    val taobaoEnabled: Boolean = false,
    val neteaseMailEnabled: Boolean = false,
    val weixinEnabled: Boolean = false,
    val xiaomiHealthEnabled: Boolean = false,
)

internal class ConnectorSettings(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): ConnectorConfig = ConnectorConfig(
        alarmClockEnabled = prefs.getBoolean(KEY_ALARM_ENABLED, false),
        calendarEnabled = prefs.getBoolean(KEY_CAL_ENABLED, false),
        calendarWriteEnabled = prefs.getBoolean(KEY_CAL_WRITE, false),
        usageStatsEnabled = prefs.getBoolean(KEY_USAGE_ENABLED, false),
        contactsEnabled = prefs.getBoolean(KEY_CONTACTS_ENABLED, false),
        filesEnabled = prefs.getBoolean(KEY_FILES_ENABLED, false),
        locationEnabled = prefs.getBoolean(KEY_LOCATION_ENABLED, false),
        notificationsEnabled = prefs.getBoolean(KEY_NOTIFS_ENABLED, false),
        smsEnabled = prefs.getBoolean(KEY_SMS_ENABLED, false),
        taobaoEnabled = prefs.getBoolean(KEY_TAOBAO_ENABLED, false),
        neteaseMailEnabled = prefs.getBoolean(KEY_NETEASE_MAIL_ENABLED, false),
        weixinEnabled = prefs.getBoolean(KEY_WEIXIN_ENABLED, false),
        xiaomiHealthEnabled = prefs.getBoolean(KEY_MI_HEALTH_ENABLED, false),
    )

    fun setAlarmClock(enabled: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_ALARM_ENABLED, enabled)
            if (!enabled) {
                remove(KEY_ALARM_LAST_ACTION)
                remove(KEY_SAVED_ALARMS_JSON)
            }
        }.apply()
    }

    fun setLastAlarmAction(desc: String) {
        prefs.edit().putString(KEY_ALARM_LAST_ACTION, desc.take(120)).apply()
    }

    fun loadLastAlarmAction(): String = prefs.getString(KEY_ALARM_LAST_ACTION, "").orEmpty()

    fun addSavedAlarm(record: SavedAlarmRecord) {
        val current = loadSavedAlarms().filterNot {
            it.kind == record.kind && it.timeLabel == record.timeLabel && it.label == record.label
        }
        val next = (listOf(record) + current).take(20)
        prefs.edit().putString(KEY_SAVED_ALARMS_JSON, json.encodeToString(next)).apply()
    }

    fun removeSavedAlarm(id: String) {
        val next = loadSavedAlarms().filterNot { it.id == id }
        prefs.edit().putString(KEY_SAVED_ALARMS_JSON, json.encodeToString(next)).apply()
    }

    fun loadSavedAlarms(): List<SavedAlarmRecord> {
        val raw = prefs.getString(KEY_SAVED_ALARMS_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<SavedAlarmRecord>>(raw) }.getOrDefault(emptyList())
    }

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

    fun setContacts(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONTACTS_ENABLED, enabled).apply()
    }

    fun setFiles(enabled: Boolean) {
        if (!enabled) {
            for (folder in loadGrantedFolders()) {
                runCatching {
                    appContext.contentResolver.releasePersistableUriPermission(
                        Uri.parse(folder.uri),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            prefs.edit().putBoolean(KEY_FILES_ENABLED, false).remove(KEY_FILES_FOLDERS_JSON).apply()
        } else {
            prefs.edit().putBoolean(KEY_FILES_ENABLED, true).apply()
        }
    }

    fun addGrantedFolder(uri: Uri) {
        val label = PhoneFilesConnector.labelFromTreeUri(uri)
        val updated = (loadGrantedFolders().filterNot { it.uri == uri.toString() } + GrantedFolder(uri.toString(), label)).takeLast(5)
        prefs.edit()
            .putBoolean(KEY_FILES_ENABLED, true)
            .putString(KEY_FILES_FOLDERS_JSON, json.encodeToString(updated))
            .apply()
    }

    fun removeGrantedFolder(uriStr: String) {
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                Uri.parse(uriStr),
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val updated = loadGrantedFolders().filterNot { it.uri == uriStr }
        prefs.edit().putString(KEY_FILES_FOLDERS_JSON, json.encodeToString(updated)).apply()
    }

    fun loadGrantedFolders(): List<GrantedFolder> {
        val raw = prefs.getString(KEY_FILES_FOLDERS_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<GrantedFolder>>(raw) }.getOrDefault(emptyList())
    }

    fun setLocation(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOCATION_ENABLED, enabled).apply()
    }

    fun setNotifications(enabled: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_NOTIFS_ENABLED, enabled)
            if (!enabled) remove(KEY_NOTIFS_BUFFER_JSON)
        }.apply()
    }

    fun appendCapturedNotification(item: CapturedNotification) {
        val current = loadCapturedNotifications()
        val isDup = current.any {
            it.packageName == item.packageName &&
                it.title == item.title &&
                it.text == item.text &&
                abs(it.timestampMillis - item.timestampMillis) < 60_000L
        }
        if (isDup) return
        val next = (current + item).sortedBy { it.timestampMillis }.takeLast(40)
        prefs.edit().putString(KEY_NOTIFS_BUFFER_JSON, json.encodeToString(next)).apply()
    }

    fun loadCapturedNotifications(): List<CapturedNotification> {
        val raw = prefs.getString(KEY_NOTIFS_BUFFER_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<CapturedNotification>>(raw) }.getOrDefault(emptyList())
    }

    fun clearCapturedNotifications() {
        prefs.edit().remove(KEY_NOTIFS_BUFFER_JSON).apply()
    }

    fun setSms(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMS_ENABLED, enabled).apply()
    }

    fun setTaobao(enabled: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_TAOBAO_ENABLED, enabled)
            if (!enabled) remove(KEY_PICKED_EXPRESS_JSON)
        }.apply()
    }

    fun loadPickedExpressKeys(): Set<String> {
        val raw = prefs.getString(KEY_PICKED_EXPRESS_JSON, null) ?: return emptySet()
        return runCatching { json.decodeFromString<List<String>>(raw).toSet() }.getOrDefault(emptySet())
    }

    fun setExpressPicked(key: String, picked: Boolean) {
        if (key.isBlank()) return
        val cur = loadPickedExpressKeys().toMutableList()
        cur.remove(key)
        if (picked) cur.add(key)
        prefs.edit().putString(KEY_PICKED_EXPRESS_JSON, json.encodeToString(cur.takeLast(100))).apply()
    }

    fun saveNeteaseMailSync(email: String, sync: NeteaseMailConnector.SyncResult) {
        prefs.edit()
            .putBoolean(KEY_NETEASE_MAIL_ENABLED, true)
            .putString(KEY_NETEASE_MAIL_EMAIL, email.trim().lowercase())
            .putInt(KEY_NETEASE_MAIL_TOTAL, sync.totalInboxCount)
            .putString(KEY_NETEASE_MAIL_LAST_SYNC, sync.syncedAt)
            .putLong(KEY_NETEASE_MAIL_LAST_SYNC_MS, System.currentTimeMillis())
            .putString(KEY_NETEASE_MAIL_CACHE_JSON, json.encodeToString(sync.recentMails.take(20)))
            .apply()
    }

    fun setNeteaseMail(enabled: Boolean) {
        if (!enabled) {
            NeteaseMailSecretStore(appContext).clear()
            prefs.edit()
                .putBoolean(KEY_NETEASE_MAIL_ENABLED, false)
                .remove(KEY_NETEASE_MAIL_EMAIL)
                .remove(KEY_NETEASE_MAIL_TOTAL)
                .remove(KEY_NETEASE_MAIL_LAST_SYNC)
                .remove(KEY_NETEASE_MAIL_LAST_SYNC_MS)
                .remove(KEY_NETEASE_MAIL_CACHE_JSON)
                .apply()
        } else {
            prefs.edit().putBoolean(KEY_NETEASE_MAIL_ENABLED, true).apply()
        }
    }

    fun loadNeteaseMailEmail(): String = prefs.getString(KEY_NETEASE_MAIL_EMAIL, "").orEmpty()
    fun loadNeteaseMailTotal(): Int = prefs.getInt(KEY_NETEASE_MAIL_TOTAL, 0)
    fun loadNeteaseMailLastSync(): String = prefs.getString(KEY_NETEASE_MAIL_LAST_SYNC, "").orEmpty()
    fun loadNeteaseMailLastSyncMs(): Long = prefs.getLong(KEY_NETEASE_MAIL_LAST_SYNC_MS, 0L)
    fun loadNeteaseMailCache(): List<MailSummaryItem> {
        val raw = prefs.getString(KEY_NETEASE_MAIL_CACHE_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<MailSummaryItem>>(raw) }.getOrDefault(emptyList())
    }

    fun setWeixin(enabled: Boolean, botId: String = "", llmModel: String = "") {
        prefs.edit().apply {
            putBoolean(KEY_WEIXIN_ENABLED, enabled)
            if (!enabled) {
                remove(KEY_WEIXIN_BOT_ID)
                remove(KEY_WEIXIN_LLM_MODEL)
            } else {
                if (botId.isNotBlank()) putString(KEY_WEIXIN_BOT_ID, botId.trim())
                if (llmModel.isNotBlank()) putString(KEY_WEIXIN_LLM_MODEL, llmModel.trim())
            }
        }.apply()
    }

    fun loadWeixinBotId(): String = prefs.getString(KEY_WEIXIN_BOT_ID, "").orEmpty()
    fun loadWeixinLlmModel(): String = prefs.getString(KEY_WEIXIN_LLM_MODEL, "").orEmpty()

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
        saveHealthHistory(listOf(metrics))
    }

    fun saveHealthHistory(days: List<HealthDayMetrics>) {
        val merged = (loadHealthHistory() + days)
            .filter { it.date.isNotBlank() }
            .associateBy { it.date }
            .values
            .sortedBy { it.date }
            .takeLast(14)
        prefs.edit().putString(KEY_MI_IMPORT_JSON, json.encodeToString(merged)).apply()
    }

    fun loadHealthHistory(): List<HealthDayMetrics> {
        val raw = prefs.getString(KEY_MI_IMPORT_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<HealthDayMetrics>>(raw) }.getOrNull()
            ?: runCatching { listOf(json.decodeFromString<HealthDayMetrics>(raw)) }.getOrDefault(emptyList())
    }

    fun loadImportedHealth(): HealthDayMetrics? = loadHealthHistory().lastOrNull()

    fun computeTodayStepsFromSensor(totalSinceBoot: Float): Int {
        val today = LocalDate.now().toString()
        val savedDate = prefs.getString(KEY_STEP_BASE_DATE, "")
        val savedBase = prefs.getFloat(KEY_STEP_BASE_COUNT, -1f)
        val total = totalSinceBoot.toInt().coerceAtLeast(0)
        val steps = if (savedDate != today || savedBase < 0f || total < savedBase.toInt()) {
            prefs.edit().putString(KEY_STEP_BASE_DATE, today).putFloat(KEY_STEP_BASE_COUNT, total.toFloat()).apply()
            0
        } else {
            (total - savedBase.toInt()).coerceAtLeast(0)
        }
        if (steps > 0) {
            val existingToday = loadHealthHistory().firstOrNull { it.date == today }
            val updated = (existingToday ?: HealthDayMetrics(date = today, source = "本机步数传感器"))
                .let { cur -> if (steps > cur.steps) cur.copy(steps = steps) else cur }
            saveHealthHistory(listOf(updated))
        }
        return steps
    }

    companion object {
        private const val PREFS_NAME = "phone_connectors_v1"
        private const val KEY_ALARM_ENABLED = "alarm_clock_enabled"
        private const val KEY_ALARM_LAST_ACTION = "alarm_last_action"
        private const val KEY_SAVED_ALARMS_JSON = "saved_alarms_json"
        private const val KEY_CAL_ENABLED = "calendar_enabled"
        private const val KEY_CAL_WRITE = "calendar_write_enabled"
        private const val KEY_USAGE_ENABLED = "usage_stats_enabled"
        private const val KEY_CONTACTS_ENABLED = "contacts_enabled"
        private const val KEY_FILES_ENABLED = "files_enabled"
        private const val KEY_FILES_FOLDERS_JSON = "files_folders_json"
        private const val KEY_LOCATION_ENABLED = "location_enabled"
        private const val KEY_NOTIFS_ENABLED = "notifications_enabled"
        private const val KEY_NOTIFS_BUFFER_JSON = "notifications_buffer_json"
        private const val KEY_SMS_ENABLED = "sms_enabled"
        private const val KEY_TAOBAO_ENABLED = "taobao_enabled"
        private const val KEY_PICKED_EXPRESS_JSON = "picked_express_keys_json"
        private const val KEY_NETEASE_MAIL_ENABLED = "netease_mail_enabled"
        private const val KEY_NETEASE_MAIL_EMAIL = "netease_mail_email"
        private const val KEY_NETEASE_MAIL_TOTAL = "netease_mail_total"
        private const val KEY_NETEASE_MAIL_LAST_SYNC = "netease_mail_last_sync"
        private const val KEY_NETEASE_MAIL_LAST_SYNC_MS = "netease_mail_last_sync_ms"
        private const val KEY_NETEASE_MAIL_CACHE_JSON = "netease_mail_cache_json"
        private const val KEY_WEIXIN_ENABLED = "weixin_enabled"
        private const val KEY_WEIXIN_BOT_ID = "weixin_bot_id"
        private const val KEY_WEIXIN_LLM_MODEL = "weixin_llm_model"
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
    val recentDays: List<HealthDayMetrics> = emptyList(),
    val note: String = "",
)

internal data class WeixinConnectorSnapshot(
    val enabled: Boolean = false,
    val cloudSignedIn: Boolean = false,
    val connected: Boolean = false,
    val online: Boolean = false,
    val botId: String = "",
    val llmConfigured: Boolean = false,
    val llmModel: String = "",
    val lastError: String = "",
    val recentMessages: List<WeixinMessageRecord> = emptyList(),
)

internal data class PhoneConnectorsSnapshot(
    val alarmClock: SystemAlarmSnapshot = SystemAlarmSnapshot(),
    val calendar: CalendarSnapshot = CalendarSnapshot(),
    val usage: AppUsageSnapshot = AppUsageSnapshot(),
    val contacts: ContactsSnapshot = ContactsSnapshot(),
    val files: PhoneFilesSnapshot = PhoneFilesSnapshot(),
    val location: LocationSnapshot = LocationSnapshot(),
    val notifications: NotificationsSnapshot = NotificationsSnapshot(),
    val sms: SmsSnapshot = SmsSnapshot(),
    val taobao: TaobaoExpressSnapshot = TaobaoExpressSnapshot(),
    val neteaseMail: NeteaseMailSnapshot = NeteaseMailSnapshot(),
    val weixin: WeixinConnectorSnapshot = WeixinConnectorSnapshot(),
    val xiaomiHealth: XiaomiHealthSnapshot = XiaomiHealthSnapshot(),
    val refreshedAt: String = "",
) {
    val enabledCount: Int
        get() = listOf(
            alarmClock.enabled,
            calendar.enabled,
            usage.enabled,
            contacts.enabled,
            files.enabled,
            location.enabled,
            notifications.enabled,
            sms.enabled,
            taobao.enabled,
            neteaseMail.enabled,
            weixin.enabled,
            xiaomiHealth.enabled,
        ).count { it }

    companion object {
        const val TOTAL_CONNECTORS = 12
    }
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
    internal data class RawUsageEvent(val packageName: String, val eventType: Int, val timestamp: Long)

    private val IGNORED_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.miui.home",
        "com.miui.aod",
        "com.miui.securitycenter",
        "com.android.launcher",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.huawei.android.launcher",
        "com.oppo.launcher",
        "com.bbk.launcher2",
    )

    private val KNOWN_APP_LABELS = mapOf(
        "com.tencent.mm" to "微信",
        "com.tencent.mobileqq" to "QQ",
        "tv.danmaku.bili" to "哔哩哔哩",
        "com.ss.android.ugc.aweme" to "抖音",
        "com.xingin.xhs" to "小红书",
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.taobao.taobao" to "淘宝",
        "com.jingdong.app.mall" to "京东",
        "com.xunmeng.pinduoduo" to "拼多多",
        "com.sina.weibo" to "微博",
        "com.zhihu.android" to "知乎",
        "com.netease.cloudmusic" to "网易云音乐",
        "com.tencent.qqmusic" to "QQ音乐",
        "com.autonavi.minimap" to "高德地图",
        "com.baidu.BaiduMap" to "百度地图",
        "com.sankuai.meituan" to "美团",
        "com.miui.gallery" to "小米相册",
        "com.google.android.apps.photos" to "Google 相册",
        "com.mi.health" to "小米运动健康",
        "com.netease.uu.remote" to "UU远程",
        "com.netease.uuremote" to "UU远程",
        "com.android.chrome" to "Chrome",
        "com.microsoft.emmx" to "Edge",
        "com.deepseek.chat" to "DeepSeek",
        "com.openai.chatgpt" to "ChatGPT",
        "com.larus.nova" to "豆包",
    )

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

    private fun isIgnoredPackage(pkg: String): Boolean =
        pkg in IGNORED_PACKAGES ||
            pkg.contains("systemui") ||
            pkg.contains("launcher") ||
            pkg.contains("inputmethod") ||
            pkg.contains(".ime") ||
            pkg.endsWith(".aod")

    internal fun resolveAppLabel(pm: PackageManager?, pkg: String): String {
        val fromPm = pm?.let {
            runCatching {
                val info = it.getApplicationInfo(pkg, 0)
                it.getApplicationLabel(info)?.toString().orEmpty().trim()
            }.getOrNull()
        }.orEmpty()
        if (fromPm.isNotBlank() && !fromPm.contains('.') && fromPm != pkg) return fromPm
        KNOWN_APP_LABELS[pkg]?.let { return it }
        if (fromPm.isNotBlank() && fromPm != pkg) return fromPm
        return pkg.substringAfterLast('.')
    }

    /**
     * Exact single-foreground session accumulator over UsageEvents strictly within [windowStart, windowEnd].
     * Prevents INTERVAL_DAILY rolling-bucket double counting and yesterday bleed.
     */
    internal fun computeForegroundMillis(
        events: List<RawUsageEvent>,
        windowStart: Long,
        windowEnd: Long,
    ): Map<String, Long> {
        val resumedTypes = setOf(
            android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, // 1 (same as MOVE_TO_FOREGROUND)
        )
        val pausedTypes = setOf(
            android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED, // 2 (same as MOVE_TO_BACKGROUND)
            android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED, // 23
        )
        val screenOffTypes = setOf(
            android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE, // 16
            android.app.usage.UsageEvents.Event.KEYGUARD_SHOWN, // 17
            android.app.usage.UsageEvents.Event.DEVICE_SHUTDOWN, // 26
        )
        val totals = mutableMapOf<String, Long>()
        var activePkg: String? = null
        var activeStart = 0L

        fun closeActive(endTs: Long) {
            val pkg = activePkg ?: return
            val clampedStart = activeStart.coerceIn(windowStart, windowEnd)
            val clampedEnd = endTs.coerceIn(windowStart, windowEnd)
            val delta = clampedEnd - clampedStart
            if (delta in 1L..(windowEnd - windowStart)) {
                if (!isIgnoredPackage(pkg)) {
                    totals[pkg] = (totals[pkg] ?: 0L) + delta
                }
            }
            activePkg = null
            activeStart = 0L
        }

        for (ev in events.sortedBy { it.timestamp }) {
            val ts = ev.timestamp.coerceIn(windowStart, windowEnd)
            when {
                ev.eventType in resumedTypes -> {
                    if (activePkg != null && activePkg != ev.packageName) {
                        closeActive(ts)
                    }
                    if (activePkg == null) {
                        activePkg = ev.packageName
                        activeStart = ts
                    }
                }
                ev.eventType in pausedTypes -> {
                    if (activePkg == ev.packageName) {
                        closeActive(ts)
                    }
                }
                ev.eventType in screenOffTypes -> {
                    closeActive(ts)
                }
            }
        }
        // Close currently-open foreground session (bounded cleanly to now).
        if (activePkg != null) {
            closeActive(windowEnd)
        }
        return totals
    }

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
            val rawEvents = mutableListOf<RawUsageEvent>()
            val ue = usm.queryEvents(start, now)
            val evObj = android.app.usage.UsageEvents.Event()
            while (ue != null && ue.hasNextEvent()) {
                ue.getNextEvent(evObj)
                val pkg = evObj.packageName.orEmpty()
                rawEvents += RawUsageEvent(pkg, evObj.eventType, evObj.timeStamp)
            }
            val byPkg = computeForegroundMillis(rawEvents, start, now)
            val pm = context.packageManager
            val items = byPkg.entries
                .map { (pkg, ms) ->
                    AppUsageItem(pkg, resolveAppLabel(pm, pkg), (ms / 60_000L).toInt())
                }
                .filter { it.minutes >= 1 }
                .sortedByDescending { it.minutes }
            val elapsedMinutes = ((now - start) / 60_000L).toInt().coerceAtLeast(1)
            val total = items.sumOf { it.minutes }.coerceAtMost(elapsedMinutes)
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

    fun readMultiDaySummary(context: Context, days: Int = 3): List<Pair<String, AppUsageSnapshot>> {
        if (!hasPermission(context)) return emptyList()
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return emptyList()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val now = System.currentTimeMillis()
        val pm = context.packageManager
        val out = mutableListOf<Pair<String, AppUsageSnapshot>>()
        for (offset in (days - 1) downTo 0) {
            val day = today.minusDays(offset.toLong())
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = if (offset == 0) now else day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val rawEvents = mutableListOf<RawUsageEvent>()
            val ue = runCatching { usm.queryEvents(start, end) }.getOrNull()
            val evObj = android.app.usage.UsageEvents.Event()
            while (ue != null && ue.hasNextEvent()) {
                ue.getNextEvent(evObj)
                rawEvents += RawUsageEvent(evObj.packageName.orEmpty(), evObj.eventType, evObj.timeStamp)
            }
            val byPkg = computeForegroundMillis(rawEvents, start, end)
            val items = byPkg.entries
                .map { (pkg, ms) -> AppUsageItem(pkg, resolveAppLabel(pm, pkg), (ms / 60_000L).toInt()) }
                .filter { it.minutes >= 1 }
                .sortedByDescending { it.minutes }
            val capMins = ((end - start) / 60_000L).toInt().coerceAtLeast(1)
            val total = items.sumOf { it.minutes }.coerceAtMost(capMins)
            out += day.toString() to AppUsageSnapshot(
                enabled = true,
                hasPermission = true,
                totalMinutes = total,
                topApps = items.take(5),
                insight = buildUsageInsight(total, items.take(5)),
            )
        }
        return out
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

    fun hasHealthConnectPerm(context: Context, perm: String): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun grantedHealthConnectLabels(context: Context): List<String> = buildList {
        if (hasHealthConnectPerm(context, "android.permission.health.READ_STEPS")) add("步数")
        if (hasHealthConnectPerm(context, "android.permission.health.READ_SLEEP")) add("睡眠")
        if (hasHealthConnectPerm(context, "android.permission.health.READ_HEART_RATE")) add("心率")
    }

    fun hasHealthConnectPermissions(context: Context): Boolean =
        grantedHealthConnectLabels(context).isNotEmpty()

    fun hasAllHealthConnectPermissions(context: Context): Boolean =
        grantedHealthConnectLabels(context).size == 3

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

        // Priority 1: Android 14+ platform Health Connect (last 7 days synced from Mi Fitness / any HC writer)
        val grantedLabels = grantedHealthConnectLabels(context)
        val hcResult: Pair<List<HealthDayMetrics>, String> = if (Build.VERSION.SDK_INT >= 34 && hasHc) {
            readPlatformHealthConnectHistory(context, days = 7)
        } else emptyList<HealthDayMetrics>() to ""
        val hcDays = hcResult.first
        val hcError = hcResult.second

        // Priority 2: User-imported Xiaomi Health CSV/JSON + saved local history
        val storedDays = settings.loadHealthHistory()
        val mergedByDate = linkedMapOf<String, HealthDayMetrics>()
        for (d in storedDays) mergedByDate[d.date] = d
        for (d in hcDays) mergedByDate[d.date] = d

        // Priority 3: Local hardware step counter sensor (zero-dependency fallback for CN Xiaomi/HyperOS)
        val todayStr = LocalDate.now().toString()
        if (hasAct) {
            val sensorSteps = readLocalStepSensorToday(context, settings)
            if (sensorSteps != null && sensorSteps > 0) {
                val cur = mergedByDate[todayStr]
                if (cur == null || cur.steps == 0) {
                    mergedByDate[todayStr] = (cur ?: HealthDayMetrics(date = todayStr)).copy(
                        steps = sensorSteps,
                        source = if (cur?.source.isNullOrBlank()) "本机步数传感器" else "${cur!!.source} + 本机计步",
                    )
                }
            }
        }

        val recentDays = mergedByDate.values.sortedBy { it.date }.takeLast(7)
        val metrics = mergedByDate[todayStr] ?: recentDays.lastOrNull()

        val note = when {
            hcDays.isNotEmpty() -> {
                val latest = hcDays.last()
                val detail = listOfNotNull(
                    if (latest.steps > 0) "步数 ${latest.steps}" else null,
                    if (latest.sleepMinutes > 0) "睡眠 ${AppUsageConnector.formatMinutes(latest.sleepMinutes)}" else null,
                    if (latest.heartRateBpm > 0) "心率 ${latest.heartRateBpm}" else null,
                ).joinToString(" · ")
                "已通过系统健康连接同步近 ${hcDays.size} 天数据（${latest.date}${if (detail.isNotBlank()) " · $detail" else ""}）"
            }
            hasHc && hcError.isNotBlank() ->
                "系统健康连接已授权（${grantedLabels.joinToString("/")}），读取失败：$hcError"
            hasHc ->
                "系统健康连接已授权（${grantedLabels.joinToString("/")}），但健康连接库内近 7 天暂无其他 App 写入的记录（国行版小米运动健康通常不写入 Android 健康连接，请在小米健康「我的 → 第三方数据」核对，或导出 CSV/JSON 导入）。当前步数来自本机计步传感器。"
            recentDays.size > 1 -> "已汇总最近 ${recentDays.size} 天数据（最新来源：${metrics?.source.orEmpty()}，仅本机读取）"
            metrics != null && metrics.source.contains("步数传感器") -> "当前仅通过本机步数传感器读到今日步数（不含历史日期、心率与睡眠）；可授权系统健康连接或导入小米健康 CSV/JSON。"
            metrics != null -> "数据来源：${metrics.source.ifBlank { "本地健康汇总" }}（仅本机读取）"
            hcAvailable -> "已检测到系统健康连接：点击「授权健康连接」即可读取其他 App 写入的步数、睡眠与心率。"
            miInstalled -> "已检测到小米运动健康。国行 HyperOS 若未内置系统健康连接，可开启本机计步或导入 CSV/JSON 数据。"
            else -> "未检测到小米运动健康 App；可开启本机步数传感器或导入 CSV/JSON 数据。"
        }

        return XiaomiHealthSnapshot(
            enabled = true,
            miHealthInstalled = miInstalled,
            healthConnectAvailable = hcAvailable,
            hasHealthConnectPermission = hasHc,
            hasActivityPermission = hasAct,
            metrics = metrics,
            recentDays = recentDays,
            note = note,
        )
    }

    private suspend fun readPlatformHealthConnectHistory(context: Context, days: Int = 7): Pair<List<HealthDayMetrics>, String> {
        if (Build.VERSION.SDK_INT < 34) return emptyList<HealthDayMetrics>() to ""
        val mgr = runCatching { context.getSystemService(android.health.connect.HealthConnectManager::class.java) }.getOrNull()
            ?: return emptyList<HealthDayMetrics>() to "系统健康连接服务不可用"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val startWindow = today.minusDays((days - 1).toLong()).atStartOfDay(zone).toInstant()
        val now = Instant.now()
        val exec = Executors.newSingleThreadExecutor()
        val errors = mutableListOf<String>()
        val stepsByDay = mutableMapOf<String, Int>()
        val sleepByDay = mutableMapOf<String, Int>()
        val hrByDay = mutableMapOf<String, Int>()

        try {
            // 1. Steps: prefer Health Connect aggregate() per day (deduplicated & never overflows 1000-record pagination), fallback to readRecords(descending).
            if (hasHealthConnectPerm(context, "android.permission.health.READ_STEPS")) {
                for (offset in (days - 1) downTo 0) {
                    val day = today.minusDays(offset.toLong())
                    val dayStart = day.atStartOfDay(zone).toInstant()
                    val dayEnd = if (offset == 0) now else day.plusDays(1).atStartOfDay(zone).toInstant()
                    if (!dayEnd.isAfter(dayStart)) continue
                    val dayTotal = runCatching {
                        withTimeoutOrNull(2_000L) {
                            suspendCancellableCoroutine<Long?> { cont ->
                                val aggReq = android.health.connect.AggregateRecordsRequest.Builder<Long>(
                                    android.health.connect.TimeInstantRangeFilter.Builder()
                                        .setStartTime(dayStart)
                                        .setEndTime(dayEnd)
                                        .build(),
                                ).addAggregationType(android.health.connect.datatypes.StepsRecord.STEPS_COUNT_TOTAL).build()
                                mgr.aggregate(
                                    aggReq,
                                    exec,
                                    object : OutcomeReceiver<android.health.connect.AggregateRecordsResponse<Long>, android.health.connect.HealthConnectException> {
                                        override fun onResult(result: android.health.connect.AggregateRecordsResponse<Long>) {
                                            val v = result.get(android.health.connect.datatypes.StepsRecord.STEPS_COUNT_TOTAL)
                                            if (cont.isActive) cont.resume(v)
                                        }
                                        override fun onError(error: android.health.connect.HealthConnectException) {
                                            if (cont.isActive) cont.resume(null)
                                        }
                                    },
                                )
                            }
                        }
                    }.getOrNull()
                    if (dayTotal != null && dayTotal > 0L) {
                        stepsByDay[day.toString()] = dayTotal.toInt()
                    }
                }
                if (stepsByDay.isEmpty()) {
                    runCatching {
                        withTimeoutOrNull(3_000L) {
                            suspendCancellableCoroutine<Unit> { cont ->
                                val req = android.health.connect.ReadRecordsRequestUsingFilters.Builder(
                                    android.health.connect.datatypes.StepsRecord::class.java,
                                ).setTimeRangeFilter(
                                    android.health.connect.TimeInstantRangeFilter.Builder().setStartTime(startWindow).setEndTime(now).build(),
                                ).setAscending(false).setPageSize(1000).build()
                                mgr.readRecords(req, exec, object : OutcomeReceiver<android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord>, android.health.connect.HealthConnectException> {
                                    override fun onResult(result: android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.StepsRecord>) {
                                        for (rec in result.records) {
                                            val d = rec.endTime.atZone(zone).toLocalDate().toString()
                                            stepsByDay[d] = (stepsByDay[d] ?: 0) + rec.count.toInt()
                                        }
                                        if (cont.isActive) cont.resume(Unit)
                                    }
                                    override fun onError(error: android.health.connect.HealthConnectException) {
                                        errors += "步数:${error.message ?: error.errorCode}"
                                        if (cont.isActive) cont.resume(Unit)
                                    }
                                })
                            }
                        }
                    }.onFailure { errors += "步数:${it.message ?: "异常"}" }
                }
            }

            // 2. Sleep: isolated query (descending, newest first)
            if (hasHealthConnectPerm(context, "android.permission.health.READ_SLEEP")) {
                runCatching {
                    withTimeoutOrNull(3_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            val req = android.health.connect.ReadRecordsRequestUsingFilters.Builder(
                                android.health.connect.datatypes.SleepSessionRecord::class.java,
                            ).setTimeRangeFilter(
                                android.health.connect.TimeInstantRangeFilter.Builder().setStartTime(startWindow.minusSeconds(12 * 3600)).setEndTime(now).build(),
                            ).setAscending(false).setPageSize(200).build()
                            mgr.readRecords(req, exec, object : OutcomeReceiver<android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.SleepSessionRecord>, android.health.connect.HealthConnectException> {
                                override fun onResult(result: android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.SleepSessionRecord>) {
                                    for (rec in result.records) {
                                        val d = rec.endTime.atZone(zone).toLocalDate().toString()
                                        val mins = ((rec.endTime.epochSecond - rec.startTime.epochSecond) / 60L).coerceAtLeast(0L).toInt()
                                        sleepByDay[d] = (sleepByDay[d] ?: 0) + mins
                                    }
                                    if (cont.isActive) cont.resume(Unit)
                                }
                                override fun onError(error: android.health.connect.HealthConnectException) {
                                    errors += "睡眠:${error.message ?: error.errorCode}"
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            })
                        }
                    }
                }.onFailure { errors += "睡眠:${it.message ?: "异常"}" }
            }

            // 3. Heart Rate: isolated query (descending, newest first so latest samples aren't truncated by 1000-record cap)
            if (hasHealthConnectPerm(context, "android.permission.health.READ_HEART_RATE")) {
                runCatching {
                    withTimeoutOrNull(3_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            val req = android.health.connect.ReadRecordsRequestUsingFilters.Builder(
                                android.health.connect.datatypes.HeartRateRecord::class.java,
                            ).setTimeRangeFilter(
                                android.health.connect.TimeInstantRangeFilter.Builder().setStartTime(startWindow).setEndTime(now).build(),
                            ).setAscending(false).setPageSize(500).build()
                            mgr.readRecords(req, exec, object : OutcomeReceiver<android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.HeartRateRecord>, android.health.connect.HealthConnectException> {
                                override fun onResult(result: android.health.connect.ReadRecordsResponse<android.health.connect.datatypes.HeartRateRecord>) {
                                    for (rec in result.records) {
                                        val d = rec.endTime.atZone(zone).toLocalDate().toString()
                                        if (hrByDay.containsKey(d)) continue
                                        val latest = rec.samples.lastOrNull()?.beatsPerMinute?.toInt() ?: 0
                                        if (latest > 0) hrByDay[d] = latest
                                    }
                                    if (cont.isActive) cont.resume(Unit)
                                }
                                override fun onError(error: android.health.connect.HealthConnectException) {
                                    errors += "心率:${error.message ?: error.errorCode}"
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            })
                        }
                    }
                }.onFailure { errors += "心率:${it.message ?: "异常"}" }
            }

            val allDates = (stepsByDay.keys + sleepByDay.keys + hrByDay.keys).sorted()
            val list = allDates.mapNotNull { d ->
                val s = stepsByDay[d] ?: 0
                val sl = sleepByDay[d] ?: 0
                val h = hrByDay[d] ?: 0
                if (s == 0 && sl == 0 && h == 0) null
                else HealthDayMetrics(date = d, steps = s, sleepMinutes = sl, heartRateBpm = h, source = "系统健康连接")
            }
            return list to errors.joinToString("；")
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

    /** Pure, testable multi-day parser for Xiaomi Health / Mi Fitness exported CSV or JSON files (keeps up to 14 most recent days). */
    fun parseXiaomiHealthExportMultiDay(fileName: String, rawText: String): List<HealthDayMetrics> {
        val trimmed = rawText.trim().removePrefix("\uFEFF")
        require(trimmed.isNotEmpty()) { "导入的健康数据文件为空" }
        val lowerName = fileName.lowercase()
        val srcLabel = "小米健康导入（${fileName.take(32)}）"
        if (lowerName.endsWith(".json") || trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val root = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
                ?: throw IllegalArgumentException("JSON 格式无法解析")
            val objs = when (root) {
                is JsonObject -> listOf(root)
                is JsonArray -> root.mapNotNull { it as? JsonObject }
                else -> emptyList()
            }
            require(objs.isNotEmpty()) { "未在 JSON 中找到健康数据记录" }
            val parsed = objs.mapNotNull { obj ->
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
                if (steps == 0 && sleep == 0 && hr == 0 && cal == 0) null
                else HealthDayMetrics(date = date.take(16), steps = steps, sleepMinutes = sleep, heartRateBpm = hr, activeCalories = cal, source = srcLabel)
            }.takeLast(14)
            require(parsed.isNotEmpty()) { "未识别到步数、睡眠或心率字段" }
            return parsed
        }

        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotBlank() }
        require(lines.size >= 2) { "CSV 至少需要表头与一行数据" }
        val headers = lines.first().split(',', '\t').map { it.trim().trim('"').lowercase() }
        val parsed = lines.drop(1).mapNotNull { rowLine ->
            val row = rowLine.split(',', '\t').map { it.trim().trim('"') }
            fun col(vararg patterns: String): String {
                val idx = headers.indexOfFirst { h -> patterns.any { p -> h.contains(p) } }
                return if (idx in row.indices) row[idx] else ""
            }
            val date = col("date", "day", "time", "日期").ifBlank { LocalDate.now().toString() }.take(16)
            val steps = col("step", "步数").toDoubleOrNull()?.toInt() ?: 0
            val sleepRaw = col("sleep", "睡眠").toDoubleOrNull() ?: 0.0
            val sleepMins = if (sleepRaw in 0.5..24.0 && headers.any { it.contains("hour") || it.contains("小时") }) (sleepRaw * 60).toInt() else sleepRaw.toInt()
            val hr = col("heart", "hr", "bpm", "心率").toDoubleOrNull()?.toInt() ?: 0
            val cal = col("cal", "kcal", "热量", "卡路里").toDoubleOrNull()?.toInt() ?: 0
            if (steps == 0 && sleepMins == 0 && hr == 0 && cal == 0) null
            else HealthDayMetrics(date = date, steps = steps, sleepMinutes = sleepMins, heartRateBpm = hr, activeCalories = cal, source = srcLabel)
        }.takeLast(14)
        require(parsed.isNotEmpty()) { "CSV 中未识别到步数/睡眠/心率列" }
        return parsed
    }

    fun parseXiaomiHealthExport(fileName: String, rawText: String): HealthDayMetrics =
        parseXiaomiHealthExportMultiDay(fileName, rawText).last()
}

internal class PhoneConnectorsManager(private val context: Context) {
    val settings = ConnectorSettings(context)

    suspend fun refresh(todos: List<JsonObject>): PhoneConnectorsSnapshot {
        val cfg = settings.load()
        val alarm = SystemAlarmConnector.readSnapshot(context, cfg.alarmClockEnabled, settings.loadLastAlarmAction(), settings.loadSavedAlarms())
        val cal = SystemCalendarConnector.readSnapshot(context, cfg.calendarEnabled, cfg.calendarWriteEnabled, todos)
        val usage = AppUsageConnector.readSnapshot(context, cfg.usageStatsEnabled)
        val contacts = ContactsConnector.readSnapshot(context, cfg.contactsEnabled)
        val files = PhoneFilesConnector.readSnapshot(context, settings, cfg.filesEnabled)
        val location = LocationConnector.readSnapshot(context, cfg.locationEnabled)
        val notifs = NotificationConnector.readSnapshot(context, settings, cfg.notificationsEnabled)
        val sms = SmsConnector.readSnapshot(context, cfg.smsEnabled)
        val taobao = TaobaoExpressConnector.readSnapshot(context, settings, cfg.taobaoEnabled)
        val neteaseMail = NeteaseMailConnector.readSnapshot(context, settings, cfg.neteaseMailEnabled)
        val bridge = ComputerBridge(context)
        val weixin = if (bridge.isCloudRelayMode) {
            runCatching {
                val st = bridge.weixinStatus()
                if (st.connected) {
                    settings.setWeixin(true, st.botId, st.llmModel)
                } else if (cfg.weixinEnabled && st.cloudSignedIn) {
                    settings.setWeixin(false)
                }
                WeixinConnectorSnapshot(
                    enabled = st.connected,
                    cloudSignedIn = st.cloudSignedIn,
                    connected = st.connected,
                    online = st.online,
                    botId = st.botId,
                    llmConfigured = st.llmConfigured,
                    llmModel = st.llmModel,
                    lastError = st.lastError,
                    recentMessages = st.recentMessages,
                )
            }.getOrElse { e ->
                WeixinConnectorSnapshot(
                    enabled = cfg.weixinEnabled,
                    cloudSignedIn = true,
                    connected = cfg.weixinEnabled,
                    botId = settings.loadWeixinBotId(),
                    llmModel = settings.loadWeixinLlmModel(),
                    lastError = e.message ?: "无法连接云端微信网关",
                )
            }
        } else {
            WeixinConnectorSnapshot(enabled = cfg.weixinEnabled, cloudSignedIn = false)
        }
        val health = XiaomiHealthConnector.readSnapshot(context, settings, cfg.xiaomiHealthEnabled)
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        return PhoneConnectorsSnapshot(
            alarmClock = alarm,
            calendar = cal,
            usage = usage,
            contacts = contacts,
            files = files,
            location = location,
            notifications = notifs,
            sms = sms,
            taobao = taobao,
            neteaseMail = neteaseMail,
            weixin = weixin,
            xiaomiHealth = health,
            refreshedAt = now,
        )
    }

    /** Lightweight capability & live connection status manifest always injected into main chat (contains zero private data when OFF). */
    fun statusSummaryPrompt(): String {
        val cfg = settings.load()
        val savedAlarmCount = if (cfg.alarmClockEnabled) settings.loadSavedAlarms().size else 0
        val alarmState = if (cfg.alarmClockEnabled) {
            "已连接（可在对话中直接设置系统闹钟与倒计时；当前软件内已记录 $savedAlarmCount 个助理闹钟/倒计时）"
        } else "未开启"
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
        val contactsState = when {
            !cfg.contactsEnabled -> "未开启"
            !ContactsConnector.hasPermission(context) -> "已开启（待授予通讯录读取权限）"
            else -> "已连接（只读，可检索联系人与电话/邮箱）"
        }
        val assistantCount = AssistantFilesManager.listFiles(context).size
        val filesState = when {
            !cfg.filesEnabled -> "未开启（专用「助理文件夹」仍可在「资料 → 助理文件夹」查看，当前 $assistantCount 个文件）"
            settings.loadGrantedFolders().isEmpty() -> "已连接（默认可访问助理文件夹 $assistantCount 个文件与系统最近文件，还可一键授权 Download 目录）"
            else -> "已连接（助理文件夹 $assistantCount 个文件 + 最近文件 + 已授权 ${settings.loadGrantedFolders().size} 个目录）"
        }
        val locationState = when {
            !cfg.locationEnabled -> "未开启"
            !LocationConnector.hasPermission(context) -> "已开启（待授予大致位置权限）"
            else -> "已连接（按需获取当前城市/区域参考）"
        }
        val notifsState = when {
            !cfg.notificationsEnabled -> "未开启"
            !NotificationConnector.hasPermission(context) -> "已开启（待在系统设置授予「通知使用权」）"
            else -> "已连接（已缓存近期 ${settings.loadCapturedNotifications().size} 条通知）"
        }
        val smsState = when {
            !cfg.smsEnabled -> "未开启"
            !SmsConnector.hasPermission(context) -> "已开启（待授予短信读取权限）"
            else -> "已连接（只读，可查找取件码/车票/通知短信）"
        }
        val taobaoState = when {
            !cfg.taobaoEnabled -> "未开启"
            NotificationConnector.hasPermission(context) || SmsConnector.hasPermission(context) -> {
                val sources = listOfNotNull(
                    if (NotificationConnector.hasPermission(context)) "淘宝/拼多多/京东/菜鸟通知" else null,
                    if (SmsConnector.hasPermission(context)) "快递短信" else null,
                ).joinToString("+")
                "已连接（本机聚合 $sources，可查快递与取件码，自动过滤广告）"
            }
            else -> "已开启（待授予通知使用权或短信权限以聚合快递动态）"
        }
        val neteaseMailState = when {
            !cfg.neteaseMailEnabled -> "未开启"
            settings.loadNeteaseMailEmail().isBlank() -> "已开启（待填写网易邮箱地址与 IMAP 授权码）"
            else -> "已连接（${settings.loadNeteaseMailEmail()}，只读 IMAP，最近同步 ${settings.loadNeteaseMailLastSync().ifBlank { "待同步" }}）"
        }
        val weixinState = when {
            !cfg.weixinEnabled -> "未开启"
            settings.loadWeixinBotId().isNotBlank() -> {
                val llmTag = settings.loadWeixinLlmModel().takeIf { it.isNotBlank() }?.let { "，24×7 AI 模型：$it" } ?: ""
                "已连接（官方 OpenClaw ClawBot · ${settings.loadWeixinBotId()}$llmTag，支持微信内直接对话与 /电脑 派发任务）"
            }
            else -> "已开启（待扫码绑定微信 ClawBot）"
        }
        val miState = when {
            !cfg.xiaomiHealthEnabled -> "未开启"
            XiaomiHealthConnector.hasHealthConnectPermissions(context) -> "已连接（系统健康连接已授权）"
            settings.loadImportedHealth() != null -> "已连接（已导入小米健康数据）"
            XiaomiHealthConnector.hasActivityPermission(context) -> "已开启（本机计步已授权）"
            else -> "已开启（暂未授权健康连接或导入数据）"
        }
        return "当前手机内置「连接应用」实时状态（用户可在「设置 → 连接应用」或「资料 → 右上角菜单 → 连接应用」开启或断开）：\n" +
            "- 闹钟和计时器：$alarmState\n" +
            "- 安卓使用时间（手机应用使用统计）：$usageState\n" +
            "- 安卓日历（系统日历）：$calState\n" +
            "- 通讯录：$contactsState\n" +
            "- 安卓文件系统：$filesState\n" +
            "- 安卓位置：$locationState\n" +
            "- 通知：$notifsState\n" +
            "- 短信：$smsState\n" +
            "- 淘宝 / 拼多多 / 快递：$taobaoState\n" +
            "- 网易邮箱：$neteaseMailState\n" +
            "- 微信（官方 ClawBot）：$weixinState\n" +
            "- 小米运动健康：$miState\n" +
            "回答“连接了什么应用 / 你支持连接哪些应用 / 某连接状态”时请严格以此实时状态为准，不要漏报已开启项，也不要声称本应用不支持这些内置连接。"
    }

    fun enabledConnectorIds(): Set<String> {
        val cfg = settings.load()
        return buildSet {
            if (cfg.alarmClockEnabled) add("alarm")
            if (cfg.calendarEnabled) add("calendar")
            if (cfg.usageStatsEnabled) add("usage")
            if (cfg.contactsEnabled) add("contacts")
            if (cfg.filesEnabled) add("files")
            if (cfg.locationEnabled) add("location")
            if (cfg.notificationsEnabled) add("notifications")
            if (cfg.smsEnabled) add("sms")
            if (cfg.taobaoEnabled) add("taobao")
            if (cfg.neteaseMailEnabled) add("netease_mail")
            if (cfg.weixinEnabled) add("weixin")
            if (cfg.xiaomiHealthEnabled) add("health")
        }
    }

    /** Controlled, opt-in, read-only phone connector context for main chat. Driven by BoundaryAuditor semantic routing when available, with offline heuristic fallback. */
    suspend fun chatContextFor(
        query: String,
        todos: List<JsonObject>,
        route: BoundaryAuditor.ConnectorRoute? = null,
    ): String {
        val cfg = settings.load()
        val enabledIds = enabledConnectorIds()
        if (enabledIds.isEmpty()) return ""

        val useAgentRoute = route != null && route.invoked
        val effectiveQuery = if (useAgentRoute && route!!.searchHint.isNotBlank()) {
            "${route.searchHint} $query"
        } else query

        val wantsOverview = !useAgentRoute && Regex("连接.*应用|连了什么|连接了什么|应用连接|有哪些连接|还有连接").containsMatchIn(query)
        val wantsAlarm = cfg.alarmClockEnabled && if (useAgentRoute) "alarm" in route!!.connectors else (wantsOverview || Regex("闹钟|倒计时|计时器|叫醒").containsMatchIn(query))
        val wantsCal = cfg.calendarEnabled && if (useAgentRoute) "calendar" in route!!.connectors else (wantsOverview || Regex("日历|日程|课表|会议|安排|冲突|今天有什么|明天有什么|这周有什么|(?:今天|今晚|明天).*(?:闹钟|提醒|提前)").containsMatchIn(query))
        val wantsUsage = cfg.usageStatsEnabled && if (useAgentRoute) "usage" in route!!.connectors else (wantsOverview || Regex("应用使用|使用情况|使用记录|手机使用|使用时长|屏幕时间|玩了多久|用了哪些|应用统计|沉迷|复盘|今日总结|app.*使用|软件.*使用", RegexOption.IGNORE_CASE).containsMatchIn(query))
        val wantsContacts = cfg.contactsEnabled && if (useAgentRoute) "contacts" in route!!.connectors else (wantsOverview || Regex("通讯录|联系人|联系方式|电话号码|手机号|电话|号码|找.*联系|查.*电话|打给").containsMatchIn(query))
        val wantsFiles = cfg.filesEnabled && if (useAgentRoute) "files" in route!!.connectors else (wantsOverview || Regex("助理文件夹|电脑传.*文件|传过来.*文件|最近.*文件|文件.*内容|下载.*文件|手机文件|文件系统|本地文件|下载目录|文件夹|找.*文件|查.*文件|pdf|docx|文档|手机里.*(?:文件|文档|资料)", RegexOption.IGNORE_CASE).containsMatchIn(query))
        val wantsLocation = cfg.locationEnabled && if (useAgentRoute) "location" in route!!.connectors else (wantsOverview || Regex("我在哪|当前位置|定位|位置|所在城市|城市|附近|周边|这里天气|本地天气|今天天气|天气").containsMatchIn(query))
        val wantsNotifs = cfg.notificationsEnabled && if (useAgentRoute) "notifications" in route!!.connectors else (wantsOverview || Regex("通知|推送|提醒消息|未读消息|刚才.*消息|最近.*通知|梳理.*通知|重要通知").containsMatchIn(query))
        val wantsSms = cfg.smsEnabled && if (useAgentRoute) "sms" in route!!.connectors else (wantsOverview || Regex("短信|取件码|快递|菜鸟|丰巢|驿站|验证码|火车票|高铁|12306|航班|登机|账单短信").containsMatchIn(query))
        val wantsTaobao = cfg.taobaoEnabled && if (useAgentRoute) "taobao" in route!!.connectors else (wantsOverview || Regex("淘宝|拼多多|京东|快递|包裹|取件码|菜鸟|丰巢|驿站|发货|派件|物流|签收").containsMatchIn(query))
        val wantsNeteaseMail = cfg.neteaseMailEnabled && if (useAgentRoute) "netease_mail" in route!!.connectors else (wantsOverview || Regex("网易邮箱|163|126|yeah|邮箱|邮件|收件箱|发票|offer", RegexOption.IGNORE_CASE).containsMatchIn(query))
        val wantsWeixin = cfg.weixinEnabled && if (useAgentRoute) "weixin" in route!!.connectors else (wantsOverview || Regex("微信|clawbot|openclaw|微信机器人|微信助理", RegexOption.IGNORE_CASE).containsMatchIn(query))
        val wantsHealth = cfg.xiaomiHealthEnabled && if (useAgentRoute) "health" in route!!.connectors else (wantsOverview || Regex("小米健康|运动健康|步数|走了多少|睡眠|睡了多久|心率|运动|健康|卡路里").containsMatchIn(query))

        val parts = mutableListOf<String>()
        if (wantsAlarm) {
            val alarms = settings.loadSavedAlarms()
            val last = settings.loadLastAlarmAction()
            val listText = if (alarms.isNotEmpty()) {
                "\n已记录的助理闹钟/倒计时：\n" + alarms.take(6).joinToString("\n") { "- ${it.timeLabel} ${it.label}（${if (it.kind == "timer") "倒计时" else "闹钟"}）" }
            } else ""
            parts += "【闹钟和计时器】已开启，可在对话中直接设置系统闹钟或开始倒计时。" + (if (last.isNotBlank()) "（$last）" else "") + listText
        }
        if (wantsCal) {
            val cal = SystemCalendarConnector.readSnapshot(context, enabled = true, writeEnabled = cfg.calendarWriteEnabled, todos = todos)
            if (cal.hasReadPermission) {
                val lines = cal.upcomingEvents.take(12).joinToString("\n") { ev ->
                    "- ${ev.timeLabel()} ${ev.title}" + (if (ev.location.isNotBlank()) "（${ev.location}）" else "")
                }
                val conflictText = if (cal.conflicts.isNotEmpty()) {
                    "\n时间冲突提示：\n" + cal.conflicts.joinToString("\n") { "- ${it.reason}" }
                } else ""
                parts += "【安卓日历（只读，未来 7 天共 ${cal.upcomingEvents.size} 条）】\n" +
                    (lines.ifBlank { "未来 7 天暂无系统日历事件。" }) + conflictText
            } else {
                parts += "【安卓日历】已开启连接，但尚未授予系统日历读取权限（请在「设置 → 连接应用」授权）。"
            }
        }
        if (wantsUsage) {
            val wantsMultiDay = (useAgentRoute && route!!.multiDayUsage) ||
                Regex("昨天|前天|近两天|这两天|最近几天|近几天|近7天|近七天|本周|这周|对比").containsMatchIn(query)
            if (wantsMultiDay && AppUsageConnector.hasPermission(context)) {
                val multi = AppUsageConnector.readMultiDaySummary(context, days = 3)
                val rows = multi.joinToString("\n") { (day, snap) ->
                    val top = snap.topApps.take(4).joinToString("、") { "${it.appName} ${AppUsageConnector.formatMinutes(it.minutes)}" }
                    "- $day：总计 ${AppUsageConnector.formatMinutes(snap.totalMinutes)}" + (if (top.isNotBlank()) "（$top）" else "")
                }
                parts += "【手机应用使用统计（近 3 天本机精确前台汇总）】\n$rows"
            } else {
                val usage = AppUsageConnector.readSnapshot(context, enabled = true)
                if (usage.hasPermission) {
                    val top = usage.topApps.take(6).joinToString("、") { "${it.appName} ${AppUsageConnector.formatMinutes(it.minutes)}" }
                    parts += "【手机应用使用统计（今日本地精确前台汇总）】\n${usage.insight}" + (if (top.isNotBlank()) "\n明细：$top" else "")
                } else {
                    parts += "【手机应用使用统计】已开启连接，但尚未在系统设置授予「使用情况访问权限」（请在「设置 → 连接应用」点击授权）。"
                }
            }
        }
        if (wantsContacts) {
            if (ContactsConnector.hasPermission(context)) {
                val hits = ContactsConnector.searchForChat(context, effectiveQuery)
                val lines = hits.joinToString("\n") { c ->
                    val info = listOfNotNull(
                        c.phone.takeIf { it.isNotBlank() }?.let { "电话：$it" },
                        c.email.takeIf { it.isNotBlank() }?.let { "邮箱：$it" },
                    ).joinToString("，")
                    "- ${c.name}" + (if (info.isNotBlank()) "（$info）" else "")
                }
                parts += "【通讯录（只读检索结果，共 ${hits.size} 条）】\n" + (lines.ifBlank { "未在通讯录中找到匹配联系人。" })
            } else {
                parts += "【通讯录】已开启连接，但尚未授予通讯录读取权限（请在「设置 → 连接应用」授权）。"
            }
        }
        if (wantsFiles) {
            val (files, excerpt) = PhoneFilesConnector.searchForChat(context, settings, effectiveQuery)
            val lines = files.joinToString("\n") { f ->
                val sz = PhoneFilesConnector.formatSize(f.sizeBytes).let { if (it.isBlank()) "" else "，$it" }
                "- ${f.name}（位置：${f.folderLabel}$sz）"
            }
            parts += "【安卓文件系统（助理文件夹 + 系统最近文件 + 已授权目录，匹配 ${files.size} 个文件）】\n" +
                (lines.ifBlank { "暂未发现文件；可在「资料 → 助理文件夹」同步电脑文件，或在「连接应用 → 安卓文件系统」一键授权 Download 目录。" }) +
                (if (excerpt.isNotBlank()) "\n\n$excerpt" else "")
        }
        if (wantsLocation) {
            val loc = LocationConnector.readSnapshot(context, enabled = true)
            parts += when {
                !loc.hasPermission -> "【安卓位置】已开启连接，但尚未授予位置权限（请在「设置 → 连接应用」授权）。"
                loc.placeLabel.isNotBlank() -> "【安卓位置（大致位置参考）】当前位置：${loc.placeLabel}（更新时间：${loc.updatedAt}）"
                else -> "【安卓位置】已开启连接，但暂未读到最近位置（${loc.error}）。"
            }
        }
        if (wantsNotifs) {
            val notifs = NotificationConnector.readSnapshot(context, settings, enabled = true)
            if (!notifs.hasPermission) {
                parts += "【通知】已开启连接，但尚未在系统设置开启「通知使用权」（请在「设置 → 连接应用」授权）。"
            } else {
                val lines = notifs.recent.take(20).joinToString("\n") { n ->
                    val t = SmsConnector.formatTime(n.timestampMillis)
                    val body = listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString("：")
                    "- [$t] ${n.appName}：$body"
                }
                parts += "【手机近期通知（共 ${notifs.recent.size} 条，仅展示最近 20 条）】\n" +
                    (lines.ifBlank { "开启后暂未收到新的系统通知。" })
            }
        }
        if (wantsSms) {
            if (!SmsConnector.hasPermission(context)) {
                parts += "【短信】已开启连接，但尚未授予短信读取权限（请在「设置 → 连接应用」授权）。"
            } else {
                val hits = SmsConnector.searchForChat(context, effectiveQuery)
                val lines = hits.joinToString("\n") { m ->
                    "- [${SmsConnector.formatTime(m.timestampMillis)}] ${m.sender}：${m.body}"
                }
                parts += "【短信（只读检索结果，共 ${hits.size} 条）】\n" + (lines.ifBlank { "收件箱中未找到相关短信。" })
            }
        }
        if (wantsTaobao) {
            val tb = TaobaoExpressConnector.readSnapshot(context, settings, enabled = true)
            if (!tb.hasNotificationPermission && !tb.hasSmsPermission) {
                parts += "【淘宝 / 拼多多 / 快递】已开启连接，但尚未授予「通知使用权」或「短信读取权限」（请在「设置 → 连接应用」授予至少一项即可自动查快递与取件码）。"
            } else {
                val active = tb.items.filter { !it.pickedUp }
                val done = tb.items.filter { it.pickedUp }
                val activeLines = active.take(15).joinToString("\n") { item ->
                    val codeTag = if (item.pickupCode.isNotBlank()) "【取件码：${item.pickupCode}】" else ""
                    "- [${SmsConnector.formatTime(item.timestampMillis)}] [${item.status}] ${item.courier} $codeTag ${item.summary}（${item.source}）"
                }
                val doneNote = if (done.isNotEmpty()) "\n（另有 ${done.size} 个用户已勾选「已取件/已签收」的历史包裹）" else ""
                parts += "【淘宝 / 拼多多 / 快递物流聚合（未取/在途 ${active.size} 条，仅本机只读）】\n" +
                    (activeLines.ifBlank { "当前没有待取或在途快递。" }) + doneNote
            }
        }
        if (wantsNeteaseMail) {
            val email = settings.loadNeteaseMailEmail()
            val secretStore = NeteaseMailSecretStore(context)
            val authCode = if (email.isNotBlank()) secretStore.loadAuthCode(email) else null
            if (email.isBlank() || authCode.isNullOrBlank()) {
                parts += "【网易邮箱】已开启，但尚未配置邮箱地址与 IMAP 授权码（请在「设置 → 连接应用 → 网易邮箱」配置）。"
            } else {
                // Auto-refresh over TLS IMAP if cache is empty or older than 5 minutes
                val ageMs = System.currentTimeMillis() - settings.loadNeteaseMailLastSyncMs()
                var mails = settings.loadNeteaseMailCache()
                if (mails.isEmpty() || ageMs > 5 * 60_000L) {
                    runCatching {
                        val sync = NeteaseMailConnector.syncInbox(email, authCode, limit = 20)
                        settings.saveNeteaseMailSync(email, sync)
                        mails = sync.recentMails
                    }
                }
                val hits = NeteaseMailConnector.searchCached(mails, effectiveQuery, maxResults = 10)
                val lines = hits.joinToString("\n") { m ->
                    val tag = if (m.unseen) "[未读] " else ""
                    "- [${m.date}] $tag${m.subject}（发件人：${m.from}）"
                }
                val wantsBody = Regex("内容|正文|写了什么|说了什么|详情|具体|读一下|看下这封|总结一下这封").containsMatchIn(query)
                val snippet = if (wantsBody && hits.isNotEmpty()) {
                    runCatching { NeteaseMailConnector.fetchBodySnippet(email, authCode, hits.first().uid) }
                        .getOrNull().orEmpty()
                        .takeIf { it.isNotBlank() }
                        ?.let { "\n\n最相关邮件「${hits.first().subject}」正文节选：\n$it" }
                        .orEmpty()
                } else ""
                parts += "【网易邮箱（$email，只读 IMAP，收件箱最新匹配 ${hits.size} 封）】\n" +
                    (lines.ifBlank { "收件箱暂无匹配邮件。" }) + snippet
            }
        }
        if (wantsWeixin) {
            val bridge = ComputerBridge(context)
            val st = runCatching { bridge.weixinStatus() }.getOrNull()
            if (st != null && st.connected) {
                val recent = st.recentMessages.takeLast(8).joinToString("\n") { m ->
                    val role = if (m.direction == "in") "用户(微信)" else "助理回复"
                    "- $role：${m.text.take(180)}"
                }
                val llmDesc = if (st.llmConfigured) "24×7 AI 对话已就绪（${st.llmModel}）" else "尚未同步 AI 模型"
                parts += "【微信（官方 OpenClaw ClawBot，${if (st.online) "云端 24×7 在线" else "已绑定"}，Bot: ${st.botId}，$llmDesc）】\n" +
                    "微信内支持指令：/电脑 <需求>（派发到电脑并自动回传结果）、/存文件 <名称> <内容>（存入手机助理文件夹）、/状态、/帮助。\n" +
                    (if (recent.isNotBlank()) "近期微信交互：\n$recent" else "暂无近期微信对话记录。")
            } else {
                parts += "【微信（官方 ClawBot）】已开启连接，但当前未绑定或云端离线（请在「设置 → 连接应用 → 微信（官方 ClawBot）」扫码绑定）。"
            }
        }
        if (wantsHealth) {
            val health = XiaomiHealthConnector.readSnapshot(context, settings, enabled = true)
            if (health.recentDays.isNotEmpty()) {
                val dayLines = health.recentDays.takeLast(7).joinToString("\n") { m ->
                    val details = listOfNotNull(
                        if (m.steps > 0) "步数 ${m.steps} 步" else null,
                        if (m.sleepMinutes > 0) "睡眠 ${AppUsageConnector.formatMinutes(m.sleepMinutes)}" else null,
                        if (m.heartRateBpm > 0) "心率 ${m.heartRateBpm} bpm" else null,
                        if (m.activeCalories > 0) "热量 ${m.activeCalories} kcal" else null,
                    ).joinToString("，")
                    "- ${m.date}（${m.source}）：$details"
                }
                parts += "【小米健康 / 运动数据（最近 ${health.recentDays.size} 天）】\n$dayLines\n说明：${health.note}"
            } else {
                parts += "【小米健康】已开启连接，但暂未读到数据（${health.note}）。"
            }
        }
        return parts.joinToString("\n\n")
    }
}
