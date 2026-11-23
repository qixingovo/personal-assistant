package ai.pa.android.local

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal data class ReminderConfig(
    val briefingEnabled: Boolean = false,
    val briefingAutoExecute: Boolean = false,
    val quietHours: QuietHoursConfig = QuietHoursConfig(),
)

internal data class ReminderLogEntry(
    val timestamp: String,
    val kind: String,
    val title: String,
    val outcome: String,
    val detail: String = "",
)

/**
 * Dedicated local preferences for R4 reminder controls, briefing master switch,
 * quiet hours, snooze targets, deduplication keys, and execution logs.
 * Deliberately isolated from "briefing_preferences" so BriefingPreferences stays pure.
 */
internal class ReminderSettings(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ReminderConfig = synchronized(prefs) {
        ReminderConfig(
            briefingEnabled = prefs.getBoolean(KEY_BRIEFING_ENABLED, false),
            briefingAutoExecute = prefs.getBoolean(KEY_BRIEFING_AUTO_EXEC, false),
            quietHours = QuietHoursConfig(
                enabled = prefs.getBoolean(KEY_QUIET_ENABLED, false),
                start = prefs.getString(KEY_QUIET_START, "23:00") ?: "23:00",
                end = prefs.getString(KEY_QUIET_END, "07:00") ?: "07:00",
            ),
        )
    }

    fun save(config: ReminderConfig) {
        require(ReminderEngine.isValidTimeHm(config.quietHours.start)) { "安静时段开始时间请使用 HH:mm（00:00 至 23:59）" }
        require(ReminderEngine.isValidTimeHm(config.quietHours.end)) { "安静时段结束时间请使用 HH:mm（00:00 至 23:59）" }
        synchronized(prefs) {
            check(
                prefs.edit()
                    .putBoolean(KEY_BRIEFING_ENABLED, config.briefingEnabled)
                    .putBoolean(KEY_BRIEFING_AUTO_EXEC, config.briefingAutoExecute)
                    .putBoolean(KEY_QUIET_ENABLED, config.quietHours.enabled)
                    .putString(KEY_QUIET_START, config.quietHours.start.trim())
                    .putString(KEY_QUIET_END, config.quietHours.end.trim())
                    .commit(),
            ) { "提醒设置保存失败，请检查设备存储空间" }
        }
    }

    fun setBriefingEnabled(enabled: Boolean) {
        val current = load()
        save(current.copy(briefingEnabled = enabled))
    }

    fun setBriefingAutoExecute(autoExecute: Boolean) {
        val current = load()
        save(current.copy(briefingAutoExecute = autoExecute))
    }

    fun getTodoSnoozeMillis(todoId: String): Long? = synchronized(prefs) {
        val raw = prefs.getLong("$PREFIX_SNOOZE$todoId", -1L)
        raw.takeIf { it > 0L }
    }

    fun setTodoSnoozeMillis(todoId: String, triggerAtMillis: Long) = synchronized(prefs) {
        prefs.edit().putLong("$PREFIX_SNOOZE$todoId", triggerAtMillis).commit()
    }

    fun clearTodoSnooze(todoId: String) = synchronized(prefs) {
        prefs.edit().remove("$PREFIX_SNOOZE$todoId").commit()
    }

    /** Returns true if this dedup key had NOT fired before and is now recorded; false if duplicate. */
    fun recordFiredIfNew(key: String): Boolean = synchronized(prefs) {
        val existing = readStringListLocked(KEY_FIRED_KEYS).toMutableList()
        if (key in existing) return false
        existing += key
        val trimmed = if (existing.size > MAX_FIRED_KEYS) existing.takeLast(MAX_FIRED_KEYS) else existing
        writeStringListLocked(KEY_FIRED_KEYS, trimmed)
        true
    }

    fun hasFired(key: String): Boolean = synchronized(prefs) {
        key in readStringListLocked(KEY_FIRED_KEYS)
    }

    fun registeredAlarmKeys(): Set<String> = synchronized(prefs) {
        readStringListLocked(KEY_ACTIVE_ALARMS).toSet()
    }

    fun saveRegisteredAlarmKeys(keys: Collection<String>) = synchronized(prefs) {
        writeStringListLocked(KEY_ACTIVE_ALARMS, keys.distinct())
    }

    fun appendLog(kind: String, title: String, outcome: String, detail: String = "") = synchronized(prefs) {
        val current = readLogsLocked().toMutableList()
        val entry = ReminderLogEntry(
            timestamp = ZonedDateTime.now().format(LOG_TIME_FORMAT),
            kind = kind,
            title = title.take(120),
            outcome = outcome,
            detail = detail.take(240),
        )
        current.add(0, entry)
        val trimmed = current.take(MAX_LOGS)
        val array = JsonArray(trimmed.map { e ->
            buildJsonObject {
                put("timestamp", e.timestamp)
                put("kind", e.kind)
                put("title", e.title)
                put("outcome", e.outcome)
                put("detail", e.detail)
            }
        })
        prefs.edit().putString(KEY_LOGS, array.toString()).commit()
    }

    fun recentLogs(limit: Int = 20): List<ReminderLogEntry> = synchronized(prefs) {
        readLogsLocked().take(limit)
    }

    private fun readStringListLocked(key: String): List<String> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return parsed.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }

    private fun writeStringListLocked(key: String, values: List<String>) {
        val encoded = JsonArray(values.map { JsonPrimitive(it) }).toString()
        prefs.edit().putString(key, encoded).commit()
    }

    private fun readLogsLocked(): List<ReminderLogEntry> {
        val raw = prefs.getString(KEY_LOGS, null) ?: return emptyList()
        val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return parsed.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            ReminderLogEntry(
                timestamp = (obj["timestamp"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                outcome = (obj["outcome"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                detail = (obj["detail"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
        }
    }

    companion object {
        private const val PREFS_NAME = "reminder_settings"
        private const val KEY_BRIEFING_ENABLED = "briefing_feature_enabled"
        private const val KEY_BRIEFING_AUTO_EXEC = "briefing_auto_execute"
        private const val KEY_QUIET_ENABLED = "quiet_enabled"
        private const val KEY_QUIET_START = "quiet_start"
        private const val KEY_QUIET_END = "quiet_end"
        private const val KEY_FIRED_KEYS = "fired_dedup_keys"
        private const val KEY_ACTIVE_ALARMS = "active_alarm_keys"
        private const val KEY_LOGS = "reminder_logs"
        private const val PREFIX_SNOOZE = "todo_snooze_"
        private const val MAX_FIRED_KEYS = 200
        private const val MAX_LOGS = 40
        private val LOG_TIME_FORMAT = DateTimeFormatter.ofPattern("MM-dd HH:mm")
    }
}
