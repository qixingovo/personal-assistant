package ai.pa.android.local

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Serializable
internal data class SavedAlarmRecord(
    val id: String,
    val kind: String, // "alarm" | "timer"
    val timeLabel: String,
    val hour: Int = 0,
    val minute: Int = 0,
    val durationSeconds: Int = 0,
    val label: String,
    val createdAt: String,
)

internal data class ChatAlarmAction(
    val hour: Int = 0,
    val minute: Int = 0,
    val seconds: Int = 0,
    val label: String = "",
    val isTimer: Boolean = false,
    val needsEnable: Boolean = false,
)

internal data class SystemAlarmSnapshot(
    val enabled: Boolean = false,
    val hasClockApp: Boolean = false,
    val lastAction: String = "",
    val savedAlarms: List<SavedAlarmRecord> = emptyList(),
)

@Serializable
internal data class AssistantFileMeta(
    val name: String,
    val source: String = "助理生成", // "电脑传送" | "助理生成" | "本机保存"
    val remoteId: String = "",
    val sha256: String = "",
    val mimeType: String = "application/octet-stream",
    val note: String = "",
    val savedAt: String = "",
)

internal data class AssistantFileRecord(
    val name: String,
    val file: File,
    val sizeBytes: Long,
    val lastModified: Long,
    val source: String,
    val mimeType: String,
    val note: String = "",
)

internal data class ContactItem(
    val name: String,
    val phone: String = "",
    val email: String = "",
)

internal data class ContactsSnapshot(
    val enabled: Boolean = false,
    val hasPermission: Boolean = false,
    val totalCount: Int = 0,
    val sampleContacts: List<ContactItem> = emptyList(),
    val error: String = "",
)

@Serializable
internal data class GrantedFolder(
    val uri: String,
    val label: String,
)

internal data class PhoneFileItem(
    val name: String,
    val folderLabel: String,
    val uri: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModified: Long,
)

internal data class PhoneFilesSnapshot(
    val enabled: Boolean = false,
    val assistantFileCount: Int = 0,
    val mediaRecentCount: Int = 0,
    val folders: List<GrantedFolder> = emptyList(),
    val recentFiles: List<PhoneFileItem> = emptyList(),
    val error: String = "",
)

internal data class LocationSnapshot(
    val enabled: Boolean = false,
    val hasPermission: Boolean = false,
    val placeLabel: String = "",
    val latitude: Double? = null,
    val longitude: Double? = null,
    val updatedAt: String = "",
    val error: String = "",
)

@Serializable
internal data class CapturedNotification(
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val timestampMillis: Long,
)

internal data class NotificationsSnapshot(
    val enabled: Boolean = false,
    val hasPermission: Boolean = false,
    val recent: List<CapturedNotification> = emptyList(),
    val error: String = "",
)

internal data class SmsItem(
    val sender: String,
    val body: String,
    val timestampMillis: Long,
)

internal data class SmsSnapshot(
    val enabled: Boolean = false,
    val hasPermission: Boolean = false,
    val recentCount: Int = 0,
    val recentMessages: List<SmsItem> = emptyList(),
    val error: String = "",
)

internal data class ExpressItem(
    val source: String,
    val courier: String,
    val status: String, // "待取件" | "派件中" | "已发货" | "已签收" | "物流更新"
    val pickupCode: String = "",
    val summary: String,
    val timestampMillis: Long,
    val key: String = "",
    val pickedUp: Boolean = false,
)

internal data class TaobaoExpressSnapshot(
    val enabled: Boolean = false,
    val taobaoInstalled: Boolean = false,
    val pinduoduoInstalled: Boolean = false,
    val jdInstalled: Boolean = false,
    val cainiaoInstalled: Boolean = false,
    val hasNotificationPermission: Boolean = false,
    val hasSmsPermission: Boolean = false,
    val items: List<ExpressItem> = emptyList(),
    val error: String = "",
)

/**
 * 1. System Alarm & Timer Connector (Android AlarmClock Intent API)
 * Allows setting real system Clock alarms and countdown timers when explicitly enabled.
 */
internal object SystemAlarmConnector {
    sealed class Command {
        data class Alarm(val hour: Int, val minute: Int, val message: String) : Command()
        data class Timer(val seconds: Int, val message: String) : Command()
    }

    data class ExecutionOutcome(
        val handled: Boolean,
        val succeeded: Boolean = false,
        val isTimer: Boolean = false,
        val receipt: String = "",
        val needsEnableConnector: Boolean = false,
        val action: ChatAlarmAction? = null,
    )

    fun hasClockApp(context: Context): Boolean {
        val pm = context.packageManager
        val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM)
        val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER)
        return alarmIntent.resolveActivity(pm) != null || timerIntent.resolveActivity(pm) != null
    }

    fun readSnapshot(
        context: Context,
        enabled: Boolean,
        lastAction: String,
        savedAlarms: List<SavedAlarmRecord> = emptyList(),
    ): SystemAlarmSnapshot =
        SystemAlarmSnapshot(
            enabled = enabled,
            hasClockApp = hasClockApp(context),
            lastAction = if (enabled) lastAction else "",
            savedAlarms = if (enabled) savedAlarms else emptyList(),
        )

    private fun leadMinutesFromText(text: String): Int {
        val lead = ExecutionPolicy.reminderText(text)
        if (lead.isBlank() || lead == "准时提醒") return 0
        Regex("提前(\\d+)分钟").find(lead)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
        Regex("提前(\\d+)小时").find(lead)?.let { return (it.groupValues[1].toIntOrNull() ?: 0) * 60 }
        return 0
    }

    /** Pure, testable parser for Chinese natural-language alarm & countdown timer requests. */
    fun parseCommand(message: String): Command? {
        val clean = message.trim()
        if (clean.isEmpty()) return null
        if (BoundaryAuditor.hasHardVeto(clean)) return null
        if (Regex("不要|别定|别设|取消|关闭|删掉|删除|查看|有哪些|有几个|列表").containsMatchIn(clean)) return null

        // 1. Countdown Timer: "倒计时 5 分钟" / "开始一个5分钟倒计时" / "计时1小时20分" / "30秒倒计时"
        val wantsTimer = Regex("倒计时|计时器|计时").containsMatchIn(clean)
        if (wantsTimer) {
            val seconds = parseDurationSeconds(clean)
            if (seconds != null && seconds in 1..86400) {
                val label = clean
                    .replace(Regex("请|帮我|给我|开始|开启|启动|定个|定一个|设个|设一个|设置|安排|来个|弄个|的?倒计时|计时器|计时"), "")
                    .replace(Regex("\\d+\\s*(?:个小时|小时|分钟|分|秒钟|秒)|半\\s*小时"), "")
                    .replace(Regex("[，,。.！!：:\\s]+"), " ")
                    .trim()
                    .take(40)
                    .ifBlank { "个人助理倒计时" }
                return Command.Timer(seconds, label)
            }
        }

        // 2. System Alarm: "定一个今天中午12点的闹钟" / "设明天早上7:30起床闹钟" / "明天早上10点45体测你帮我安排一个闹钟，提前一些时间"
        val wantsAlarm = Regex("(?:定|设|设置|安排|加|建|调|开|来|弄|补|补设|补定|重新定|重新设).*闹钟|闹钟.*(?:定|设|安排|在|为)|叫醒我|喊我起床").containsMatchIn(clean)
        if (wantsAlarm) {
            val hm = parseHourMinute(clean)
            if (hm != null) {
                var (hour, minute) = hm
                val leadMinutes = leadMinutesFromText(clean)
                if (leadMinutes in 1 until 1440) {
                    val total = (((hour * 60 + minute) - leadMinutes) % 1440 + 1440) % 1440
                    hour = total / 60
                    minute = total % 60
                }
                val label = clean
                    .replace(Regex("提前(?:一点|一些时间|一些|点|一下|些|会儿|一会儿|\\d+个?(?:分钟|分|小时|钟头))?(?:提醒我?|叫我)?"), "")
                    .replace(Regex("请|帮我|给我|你|安排一个|安排个|定一个|定个|设一个|设个|设置一个|设置|补设|补定|重新设|重新定|加一个|来一个|的?闹钟|叫醒我|喊我起床"), "")
                    .replace(Regex("今天|明天|后天|今晚|明早|早上|早晨|清晨|上午|中午|下午|傍晚|晚上|凌晨"), "")
                    .replace(Regex("\\d{1,2}\\s*[:：点时]\\s*(?:\\d{1,2}分?|半|一刻|三刻)?"), "")
                    .replace(Regex("[的，,。.！!：:\\s]+"), " ")
                    .trim()
                    .take(40)
                    .ifBlank { "个人助理闹钟" }
                return Command.Alarm(hour, minute, label)
            }
        }
        return null
    }

    internal fun parseDurationSeconds(text: String): Int? {
        val norm = normalizeChineseDigits(text)
        var total = 0
        var matched = false
        Regex("(\\d+)\\s*(?:个小时|小时|时)").find(norm)?.let {
            total += (it.groupValues[1].toIntOrNull() ?: 0) * 3600
            matched = true
        }
        if (Regex("半\\s*(?:个)?小时").containsMatchIn(norm)) {
            total += 1800
            matched = true
        }
        Regex("(\\d+)\\s*(?:分钟|分)(?!钟?前)").find(norm)?.let {
            total += (it.groupValues[1].toIntOrNull() ?: 0) * 60
            matched = true
        }
        Regex("(\\d+)\\s*(?:秒钟|秒)").find(norm)?.let {
            total += it.groupValues[1].toIntOrNull() ?: 0
            matched = true
        }
        return if (matched && total > 0) total else null
    }

    internal fun parseHourMinute(text: String): Pair<Int, Int>? {
        val norm = normalizeChineseDigits(text)
        val isPm = Regex("下午|傍晚|晚上|今晚|夜里").containsMatchIn(norm)
        val isNoon = Regex("中午").containsMatchIn(norm)
        val isEarlyMorning = Regex("凌晨").containsMatchIn(norm)

        // Match HH:mm or HH点mm分 or HH点半 or HH点
        val match = Regex("(\\d{1,2})\\s*(?:[:：](\\d{1,2})|[点时]\\s*(半|一刻|三刻|\\d{1,2})?分?)").find(norm)
            ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val colonMin = match.groupValues[2]
        val cnMin = match.groupValues[3]
        val minute = when {
            colonMin.isNotBlank() -> colonMin.toIntOrNull() ?: return null
            cnMin == "半" -> 30
            cnMin == "一刻" -> 15
            cnMin == "三刻" -> 45
            cnMin.isNotBlank() -> cnMin.toIntOrNull() ?: return null
            else -> 0
        }
        if (minute !in 0..59) return null
        if (isPm && hour in 1..11) hour += 12
        else if (isNoon && hour in 1..4) hour += 12
        else if (isEarlyMorning && hour == 12) hour = 0
        if (hour !in 0..23) return null
        return hour to minute
    }

    private fun normalizeChineseDigits(input: String): String {
        val map = mapOf(
            "二十四" to "24", "二十三" to "23", "二十二" to "22", "二十一" to "21", "二十" to "20",
            "十九" to "19", "十八" to "18", "十七" to "17", "十六" to "16", "十五" to "15",
            "十四" to "14", "十三" to "13", "十二" to "12", "十一" to "11", "十" to "10",
            "两" to "2", "零" to "0", "一" to "1", "二" to "2", "三" to "3",
            "四" to "4", "五" to "5", "六" to "6", "七" to "7", "八" to "8", "九" to "9",
        )
        var out = input
        for ((k, v) in map) {
            out = out.replace(k, v)
        }
        return out
    }

    private fun startActivityOnMain(context: Context, intent: Intent): Boolean {
        if (intent.resolveActivity(context.packageManager) == null) return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
        val latch = CountDownLatch(1)
        var launched = false
        Handler(Looper.getMainLooper()).post {
            launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            latch.countDown()
        }
        runCatching { latch.await(1500L, TimeUnit.MILLISECONDS) }
        return launched
    }

    fun launchAlarm(context: Context, hour: Int, minute: Int, message: String, skipUi: Boolean = false): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(60))
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startActivityOnMain(context, intent)
    }

    fun launchTimer(context: Context, seconds: Int, message: String, skipUi: Boolean = false): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceIn(1, 86400))
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(60))
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startActivityOnMain(context, intent)
    }

    fun formatDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return buildString {
            if (h > 0) append("${h}小时")
            if (m > 0) append("${m}分钟")
            if (s > 0 || isEmpty()) append("${s}秒")
        }
    }

    private fun toAction(cmd: Command, needsEnable: Boolean): ChatAlarmAction = when (cmd) {
        is Command.Alarm -> ChatAlarmAction(
            hour = cmd.hour,
            minute = cmd.minute,
            label = cmd.message,
            isTimer = false,
            needsEnable = needsEnable,
        )
        is Command.Timer -> ChatAlarmAction(
            seconds = cmd.seconds,
            label = cmd.message,
            isTimer = true,
            needsEnable = needsEnable,
        )
    }

    private fun executeSingleCommand(
        context: Context,
        settings: ConnectorSettings,
        cmd: Command,
        skipUi: Boolean,
        dryRun: Boolean,
    ): ExecutionOutcome {
        val createdAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        return when (cmd) {
            is Command.Alarm -> {
                val timeStr = "%02d:%02d".format(cmd.hour, cmd.minute)
                val ok = if (dryRun) true else launchAlarm(context, cmd.hour, cmd.minute, cmd.message, skipUi = skipUi)
                val label = "设置系统闹钟 $timeStr（${cmd.message}）"
                val action = toAction(cmd, needsEnable = false)
                if (ok) {
                    settings.setLastAlarmAction("最近执行：$label")
                    settings.addSavedAlarm(
                        SavedAlarmRecord(
                            id = "alm_${UUID.randomUUID().toString().take(8)}",
                            kind = "alarm",
                            timeLabel = timeStr,
                            hour = cmd.hour,
                            minute = cmd.minute,
                            label = cmd.message,
                            createdAt = createdAt,
                        ),
                    )
                    ExecutionOutcome(handled = true, succeeded = true, isTimer = false, receipt = "已调用系统时钟：$label，并记录到「今日 → 助理闹钟」。", action = action)
                } else {
                    ExecutionOutcome(handled = true, succeeded = false, isTimer = false, receipt = "未能唤起系统时钟设置闹钟（$timeStr · ${cmd.message}；请确认手机已安装系统时钟 App 并允许跳转）。", action = action)
                }
            }
            is Command.Timer -> {
                val dur = formatDuration(cmd.seconds)
                val ok = if (dryRun) true else launchTimer(context, cmd.seconds, cmd.message, skipUi = skipUi)
                val label = "开始 $dur 倒计时（${cmd.message}）"
                val action = toAction(cmd, needsEnable = false)
                if (ok) {
                    settings.setLastAlarmAction("最近执行：$label")
                    settings.addSavedAlarm(
                        SavedAlarmRecord(
                            id = "tmr_${UUID.randomUUID().toString().take(8)}",
                            kind = "timer",
                            timeLabel = dur,
                            durationSeconds = cmd.seconds,
                            label = cmd.message,
                            createdAt = createdAt,
                        ),
                    )
                    ExecutionOutcome(handled = true, succeeded = true, isTimer = true, receipt = "已调用系统时钟：$label，并记录到「今日 → 助理闹钟」。", action = action)
                } else {
                    ExecutionOutcome(handled = true, succeeded = false, isTimer = true, receipt = "未能唤起系统时钟开始倒计时（$dur · ${cmd.message}；请确认手机已安装系统时钟 App）。", action = action)
                }
            }
        }
    }

    fun executePlannedCommands(
        context: Context,
        settings: ConnectorSettings,
        alarms: List<ChatPlanCodec.AlarmSpec>,
        timers: List<ChatPlanCodec.TimerSpec>,
        userMessage: String,
        dryRun: Boolean = false,
    ): ExecutionOutcome {
        if (BoundaryAuditor.hasHardVeto(userMessage) ||
            Regex("不要.*(?:闹钟|倒计时)|别(?:定|设|安排).*(?:闹钟|倒计时)|取消.*(?:闹钟|倒计时)|删.*(?:闹钟|倒计时)").containsMatchIn(userMessage)
        ) {
            return ExecutionOutcome(handled = false)
        }
        val commands = buildList<Command> {
            alarms.forEach { add(Command.Alarm(it.hour, it.minute, it.label)) }
            timers.forEach { add(Command.Timer(it.seconds, it.label)) }
            if (isEmpty()) {
                parseCommand(userMessage)?.let { add(it) }
            }
        }
        if (commands.isEmpty()) return ExecutionOutcome(handled = false)

        val firstAction = toAction(commands.first(), needsEnable = !settings.load().alarmClockEnabled)
        if (!settings.load().alarmClockEnabled) {
            val receipts = commands.map { cmd ->
                when (cmd) {
                    is Command.Alarm -> "系统闹钟未设置（%02d:%02d · ${cmd.message}）：尚未开启「闹钟和计时器」连接，请点击下方按钮一键开启并写入系统时钟。".format(cmd.hour, cmd.minute)
                    is Command.Timer -> "系统倒计时未启动（${formatDuration(cmd.seconds)} · ${cmd.message}）：尚未开启「闹钟和计时器」连接，请点击下方按钮一键开启并启动。"
                }
            }
            return ExecutionOutcome(
                handled = true,
                succeeded = false,
                isTimer = firstAction.isTimer,
                receipt = receipts.joinToString("\n"),
                needsEnableConnector = true,
                action = firstAction,
            )
        }

        val multi = commands.size > 1
        val outcomes = commands.map { cmd ->
            executeSingleCommand(context, settings, cmd, skipUi = multi, dryRun = dryRun)
        }
        return ExecutionOutcome(
            handled = true,
            succeeded = outcomes.any { it.succeeded },
            isTimer = outcomes.first().isTimer,
            receipt = outcomes.map { it.receipt }.filter { it.isNotBlank() }.joinToString("\n"),
            needsEnableConnector = false,
            action = outcomes.firstOrNull { it.succeeded }?.action ?: outcomes.first().action,
        )
    }

    fun tryExecuteChatCommand(
        context: Context,
        settings: ConnectorSettings,
        userMessage: String,
        dryRun: Boolean = false,
    ): ExecutionOutcome {
        if (!settings.load().alarmClockEnabled) return ExecutionOutcome(handled = false)
        val cmd = parseCommand(userMessage) ?: return ExecutionOutcome(handled = false)
        return executeSingleCommand(context, settings, cmd, skipUi = false, dryRun = dryRun)
    }
}

/**
 * 2. Contacts Connector (Read-only ContactsContract search)
 */
internal object ContactsConnector {
    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun readSnapshot(context: Context, enabled: Boolean): ContactsSnapshot {
        val granted = hasPermission(context)
        if (!enabled) return ContactsSnapshot(enabled = false, hasPermission = granted)
        if (!granted) {
            return ContactsSnapshot(enabled = true, hasPermission = false, error = "尚未授予通讯录读取权限")
        }
        return runCatching {
            val all = queryAllBasic(context, limit = 500)
            ContactsSnapshot(
                enabled = true,
                hasPermission = true,
                totalCount = all.size,
                sampleContacts = all.take(6),
            )
        }.getOrElse { e ->
            ContactsSnapshot(enabled = true, hasPermission = true, error = "读取通讯录失败：${e.message ?: "未知错误"}")
        }
    }

    fun searchForChat(context: Context, query: String): List<ContactItem> {
        if (!hasPermission(context)) return emptyList()
        val all = runCatching { queryAllBasic(context, limit = 600) }.getOrDefault(emptyList())
        if (all.isEmpty()) return emptyList()
        val keywords = extractSearchTokens(query)
        if (keywords.isEmpty()) return all.take(10)
        val matched = all.filter { c ->
            val hay = "${c.name} ${c.phone} ${c.email}".lowercase()
            keywords.any { k -> k in hay }
        }
        return if (matched.isNotEmpty()) matched.take(12) else all.take(8)
    }

    private fun extractSearchTokens(query: String): List<String> {
        val stripped = query
            .replace(Regex("帮我|给我|请|查一下|查找|找一下|找到|搜一下|搜索|看看|问一下|通讯录|联系人|联系方式|电话号码|手机号|电话|号码|邮箱|是谁|是多少|多少|里|的|有没有"), " ")
            .trim()
        val parts = stripped.split(Regex("[\\s，,。.？?！!：:、]+"))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it.length <= 24 }
        // Also support "姓X" pattern
        val surname = Regex("姓([\\u4e00-\\u9fa5])").find(query)?.groupValues?.get(1)
        return (listOfNotNull(surname) + parts).distinct()
    }

    private fun queryAllBasic(context: Context, limit: Int): List<ContactItem> {
        val map = linkedMapOf<String, ContactItem>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
        )?.use { c ->
            while (c.moveToNext() && map.size < limit) {
                val name = c.getString(0).orEmpty().trim()
                val num = c.getString(1).orEmpty().trim()
                if (name.isBlank() && num.isBlank()) continue
                val key = name.ifBlank { num }
                val existing = map[key]
                if (existing == null) {
                    map[key] = ContactItem(name = key, phone = num)
                } else if (num.isNotBlank() && num !in existing.phone) {
                    map[key] = existing.copy(phone = listOf(existing.phone, num).filter { it.isNotBlank() }.joinToString(" / "))
                }
            }
        }
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Email.ADDRESS,
            ),
            null,
            null,
            null,
        )?.use { c ->
            while (c.moveToNext() && map.size < limit + 100) {
                val name = c.getString(0).orEmpty().trim()
                val email = c.getString(1).orEmpty().trim()
                if (email.isBlank()) continue
                val key = name.ifBlank { email }
                val existing = map[key]
                if (existing == null && map.size < limit) {
                    map[key] = ContactItem(name = key, email = email)
                } else if (existing != null && email !in existing.email) {
                    map[key] = existing.copy(email = listOf(existing.email, email).filter { it.isNotBlank() }.joinToString(" / "))
                }
            }
        }
        return map.values.toList()
    }
}

/**
 * Dedicated Assistant Files Folder:
 * - Stored in app filesDir/assistant_files/ (zero storage permission needed, exposed via FileProvider)
 * - Mirrored automatically to public Download/PersonalAssistant/ via MediaStore.Downloads on Android 10+
 * - Receives files pushed from Desktop Workbench over LAN / 5G Cloud Relay
 */
internal object AssistantFilesManager {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private const val META_NAME = ".meta.json"
    const val PUBLIC_SUBFOLDER = "PersonalAssistant"

    fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "assistant_files").apply { mkdirs() }

    private fun loadMetaMap(root: File): MutableMap<String, AssistantFileMeta> {
        val f = File(root, META_NAME)
        if (!f.isFile) return mutableMapOf()
        val list = runCatching { json.decodeFromString<List<AssistantFileMeta>>(f.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        return list.associateBy { it.name }.toMutableMap()
    }

    private fun saveMetaMap(root: File, map: Map<String, AssistantFileMeta>) {
        val f = File(root, META_NAME)
        runCatching { f.writeText(json.encodeToString(map.values.toList()), Charsets.UTF_8) }
    }

    fun sanitizeName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/').replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trim()
        return (if (base.isBlank() || base.startsWith(".")) "assistant_file.txt" else base).take(120)
    }

    fun listFiles(context: Context): List<AssistantFileRecord> {
        val root = dir(context)
        val metaMap = loadMetaMap(root)
        return root.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                val meta = metaMap[f.name]
                val ext = f.extension.lowercase()
                val guessMime = meta?.mimeType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                    ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
                AssistantFileRecord(
                    name = f.name,
                    file = f,
                    sizeBytes = f.length(),
                    lastModified = f.lastModified(),
                    source = meta?.source?.ifBlank { "助理生成" } ?: "助理生成",
                    mimeType = guessMime,
                    note = meta?.note.orEmpty(),
                )
            }
            .orEmpty()
    }

    fun saveFile(
        context: Context,
        rawName: String,
        bytes: ByteArray,
        mimeType: String = "application/octet-stream",
        source: String = "助理生成",
        remoteId: String = "",
        sha256: String = "",
        note: String = "",
        mirrorToPublicDownloads: Boolean = true,
    ): AssistantFileRecord {
        val root = dir(context)
        val safeName = sanitizeName(rawName)
        val target = File(root, safeName)
        val tmp = File(root, ".${safeName}.${UUID.randomUUID().toString().take(6)}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
        val metaMap = loadMetaMap(root)
        val nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        metaMap[safeName] = AssistantFileMeta(
            name = safeName,
            source = source,
            remoteId = remoteId,
            sha256 = sha256,
            mimeType = mimeType,
            note = note,
            savedAt = nowStr,
        )
        saveMetaMap(root, metaMap)
        if (mirrorToPublicDownloads) {
            runCatching { exportToPublicDownloads(context, safeName, bytes, mimeType) }
        }
        return AssistantFileRecord(
            name = safeName,
            file = target,
            sizeBytes = target.length(),
            lastModified = target.lastModified(),
            source = source,
            mimeType = mimeType,
            note = note,
        )
    }

    private fun exportToPublicDownloads(context: Context, fileName: String, bytes: ByteArray, mimeType: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val resolver = context.applicationContext.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBFOLDER/"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
        }
    }

    suspend fun syncFromComputer(context: Context, bridge: ComputerBridge): Int {
        if (!bridge.isCloudRelayMode) return 0
        val remoteList = bridge.listRelayFiles()
        if (remoteList.isEmpty()) return 0
        val root = dir(context)
        val metaMap = loadMetaMap(root)
        val existingRemoteIds = metaMap.values.mapNotNull { it.remoteId.takeIf { id -> id.isNotBlank() } }.toSet()
        var synced = 0
        for (item in remoteList) {
            if (item.id in existingRemoteIds && File(root, sanitizeName(item.name)).isFile) continue
            val bytes = runCatching { bridge.downloadRelayFile(item.id) }.getOrNull() ?: continue
            saveFile(
                context = context,
                rawName = item.name,
                bytes = bytes,
                mimeType = item.mime,
                source = "电脑传送",
                remoteId = item.id,
                sha256 = item.sha256,
                note = item.note.ifBlank { if (item.sourceHost.isNotBlank()) "来自 ${item.sourceHost}" else "" },
                mirrorToPublicDownloads = true,
            )
            synced++
        }
        return synced
    }

    fun deleteFile(context: Context, name: String): Boolean {
        val root = dir(context)
        val safeName = sanitizeName(name)
        val f = File(root, safeName)
        val deleted = f.delete()
        val metaMap = loadMetaMap(root)
        if (metaMap.remove(safeName) != null) saveMetaMap(root, metaMap)
        return deleted
    }

    fun openWithSystemApp(context: Context, record: AssistantFileRecord): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", record.file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, record.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "打开 ${record.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    fun isPreviewableText(name: String, mimeType: String): Boolean =
        mimeType.startsWith("text/") || DocumentFormatSupport.isReadableName(name)

    /** Excerpt for the assistant folder: TXT/CSV/code plus DOCX/XLSX/PPTX/EPUB/RTF/ZIP/HTML and (with a Context) PDF. */
    fun readTextPreview(record: AssistantFileRecord, context: Context? = null): String? {
        val isPdf = record.name.endsWith(".pdf", ignoreCase = true) || record.mimeType == "application/pdf"
        if (isPdf && context == null) return null
        if (!isPdf && !isPreviewableText(record.name, record.mimeType)) return null
        if (record.sizeBytes > DocumentFormatSupport.MAX_PREVIEW_BYTES) return null
        return runCatching {
            DocumentFormatSupport.previewExcerpt(context, record.file, if (isPdf && !record.name.endsWith(".pdf", true)) record.name + ".pdf" else record.name, 12_000)
        }.getOrNull()
    }
}

/**
 * 3. Android File System Connector:
 * - Tier 1 (always ready): Dedicated Assistant Folder (filesDir/assistant_files + Download/PersonalAssistant)
 * - Tier 2 (default recent): MediaStore recent Downloads & permitted Images
 * - Tier 3 (optional 1-tap): SAF ACTION_OPEN_DOCUMENT_TREE for full Download/Documents folders
 */
internal object PhoneFilesConnector {
    fun downloadsInitialUri(): Uri =
        Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload")

    fun labelFromTreeUri(uri: Uri): String {
        val raw = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?: uri.lastPathSegment.orEmpty()
        return raw.substringAfter(':').ifBlank { raw }.ifBlank { "已授权目录" }.take(40)
    }

    fun readSnapshot(context: Context, settings: ConnectorSettings, enabled: Boolean): PhoneFilesSnapshot {
        val folders = settings.loadGrantedFolders()
        if (!enabled) return PhoneFilesSnapshot(enabled = false, folders = emptyList())
        return runCatching {
            val assistantItems = AssistantFilesManager.listFiles(context).map { rec ->
                PhoneFileItem(
                    name = rec.name,
                    folderLabel = "助理文件夹（${rec.source}）",
                    uri = Uri.fromFile(rec.file).toString(),
                    mimeType = rec.mimeType,
                    sizeBytes = rec.sizeBytes,
                    lastModified = rec.lastModified,
                )
            }
            val mediaItems = queryMediaStoreRecentFiles(context, maxItems = 30)
            val safItems = if (folders.isNotEmpty()) collectFiles(context, folders, maxFiles = 120) else emptyList()
            val merged = (assistantItems + mediaItems + safItems)
                .distinctBy { "${it.name}:${it.sizeBytes}" }
                .sortedByDescending { it.lastModified }
            PhoneFilesSnapshot(
                enabled = true,
                assistantFileCount = assistantItems.size,
                mediaRecentCount = mediaItems.size,
                folders = folders,
                recentFiles = merged.take(20),
            )
        }.getOrElse { e ->
            PhoneFilesSnapshot(enabled = true, folders = folders, error = "读取文件失败：${e.message ?: "请检查目录权限"}")
        }
    }

    fun searchForChat(context: Context, settings: ConnectorSettings, query: String): Pair<List<PhoneFileItem>, String> {
        val folders = settings.loadGrantedFolders()
        val assistantItems = AssistantFilesManager.listFiles(context).map { rec ->
            PhoneFileItem(
                name = rec.name,
                folderLabel = "助理文件夹（${rec.source}）",
                uri = Uri.fromFile(rec.file).toString(),
                mimeType = rec.mimeType,
                sizeBytes = rec.sizeBytes,
                lastModified = rec.lastModified,
            )
        }
        val mediaItems = queryMediaStoreRecentFiles(context, maxItems = 40)
        val safItems = if (folders.isNotEmpty()) runCatching { collectFiles(context, folders, maxFiles = 150) }.getOrDefault(emptyList()) else emptyList()
        val all = (assistantItems + mediaItems + safItems)
            .distinctBy { "${it.name}:${it.sizeBytes}" }
            .sortedByDescending { it.lastModified }
        if (all.isEmpty()) return emptyList<PhoneFileItem>() to ""
        val tokens = query
            .replace(Regex("帮我|给我|请|找一下|查找|搜一下|搜索|看看|手机里|手机文件|文件系统|目录|文件夹|文件|最近|有哪些|内容|整理|梳理|电脑|传过来|传送|助理|的"), " ")
            .split(Regex("[\\s，,。.？?！!：:、]+"))
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }
        val matched = if (tokens.isEmpty()) {
            all.take(15)
        } else {
            val hits = all.filter { f ->
                val hay = "${f.name} ${f.folderLabel}".lowercase()
                tokens.any { it in hay }
            }
            if (hits.isNotEmpty()) hits.take(12) else all.take(10)
        }
        val wantsExcerpt = Regex("内容|读|看|梳理|总结|摘要|里面写了").containsMatchIn(query)
        val excerpt = if (wantsExcerpt) {
            matched.filter { isReadableDocument(it) }.take(2).mapNotNull { f ->
                readDocumentExcerpt(context, f)?.let { text -> "文件「${f.name}」节选：\n$text" }
            }.joinToString("\n\n")
        } else ""
        return matched to excerpt
    }

    private fun queryMediaStoreRecentFiles(context: Context, maxItems: Int): List<PhoneFileItem> {
        val out = mutableListOf<PhoneFileItem>()
        // 1. MediaStore.Downloads (API 29+, returns app-visible downloads without extra permissions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.MIME_TYPE,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.DATE_MODIFIED,
                    MediaStore.Downloads.RELATIVE_PATH,
                )
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC",
                )?.use { c ->
                    while (c.moveToNext() && out.size < maxItems) {
                        val id = c.getLong(0)
                        val name = c.getString(1).orEmpty().trim()
                        if (name.isBlank()) continue
                        val mime = c.getString(2).orEmpty()
                        val size = c.getLong(3)
                        val modSec = c.getLong(4)
                        val rel = c.getString(5).orEmpty().trimEnd('/').ifBlank { "Download" }
                        val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        out += PhoneFileItem(
                            name = name,
                            folderLabel = rel,
                            uri = uri.toString(),
                            mimeType = mime,
                            sizeBytes = size,
                            lastModified = modSec * 1000L,
                        )
                    }
                }
            }
        }
        // 2. Recent images/screenshots if image permission is already granted
        val hasImgPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
        if (hasImgPerm && out.size < maxItems) {
            runCatching {
                val projection = arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE,
                    MediaStore.Images.Media.SIZE,
                    MediaStore.Images.Media.DATE_MODIFIED,
                )
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
                )?.use { c ->
                    var count = 0
                    while (c.moveToNext() && count < 12 && out.size < maxItems) {
                        val id = c.getLong(0)
                        val name = c.getString(1).orEmpty().trim()
                        if (name.isBlank()) continue
                        val uri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        out += PhoneFileItem(
                            name = name,
                            folderLabel = "最近相册/截图",
                            uri = uri.toString(),
                            mimeType = c.getString(2).orEmpty(),
                            sizeBytes = c.getLong(3),
                            lastModified = c.getLong(4) * 1000L,
                        )
                        count++
                    }
                }
            }
        }
        return out
    }

    private fun isReadableDocument(item: PhoneFileItem): Boolean {
        val lower = item.name.lowercase()
        if (item.sizeBytes !in 1L..DocumentFormatSupport.MAX_PREVIEW_BYTES) return false
        return item.mimeType.startsWith("text/") || lower.endsWith(".pdf") ||
            DocumentFormatSupport.isReadableName(item.name)
    }

    /** Reads a bounded excerpt of any supported document; content:// files are copied to cache first and deleted after. */
    private fun readDocumentExcerpt(context: Context, item: PhoneFileItem): String? = runCatching {
        val uri = Uri.parse(item.uri)
        val ext = item.name.substringAfterLast('.', "").lowercase().ifBlank { "txt" }
        if (uri.scheme == "file") {
            val f = File(uri.path.orEmpty())
            if (f.isFile) return@runCatching DocumentFormatSupport.previewExcerpt(context, f, item.name, 2500)
        }
        val dir = File(context.cacheDir, "phone-doc-preview").apply { mkdirs() }
        val temp = File(dir, "${UUID.randomUUID()}.$ext")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: return@runCatching null
            var written = 0L
            input.use { source ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        written += count
                        if (written > DocumentFormatSupport.MAX_PREVIEW_BYTES) return@runCatching null
                        output.write(buffer, 0, count)
                    }
                }
            }
            DocumentFormatSupport.previewExcerpt(context, temp, item.name, 2500)
        } finally { temp.delete() }
    }.getOrNull()

    private fun collectFiles(context: Context, folders: List<GrantedFolder>, maxFiles: Int): List<PhoneFileItem> {
        val out = mutableListOf<PhoneFileItem>()
        for (folder in folders) {
            if (out.size >= maxFiles) break
            val treeUri = runCatching { Uri.parse(folder.uri) }.getOrNull() ?: continue
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: continue
            traverseFolder(context, treeUri, rootDocId, folder.label, depth = 0, maxDepth = 2, maxFiles = maxFiles, out = out)
        }
        return out
    }

    private fun traverseFolder(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        folderLabel: String,
        depth: Int,
        maxDepth: Int,
        maxFiles: Int,
        out: MutableList<PhoneFileItem>,
    ) {
        if (depth > maxDepth || out.size >= maxFiles) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < maxFiles) {
                    val docId = c.getString(0).orEmpty()
                    val name = c.getString(1).orEmpty().trim()
                    val mime = c.getString(2).orEmpty()
                    val size = runCatching { c.getLong(3) }.getOrDefault(0L)
                    val modified = runCatching { c.getLong(4) }.getOrDefault(0L)
                    if (name.isBlank() || name.startsWith(".")) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < maxDepth) {
                            traverseFolder(context, treeUri, docId, "$folderLabel/$name", depth + 1, maxDepth, maxFiles, out)
                        }
                    } else {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out += PhoneFileItem(
                            name = name,
                            folderLabel = folderLabel,
                            uri = docUri.toString(),
                            mimeType = mime,
                            sizeBytes = size,
                            lastModified = modified,
                        )
                    }
                }
            }
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> ""
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }
}

/**
 * 4. Android Location Connector (Coarse city/district reference, on-demand only)
 */
internal object LocationConnector {
    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun readSnapshot(context: Context, enabled: Boolean): LocationSnapshot {
        val granted = hasPermission(context)
        if (!enabled) return LocationSnapshot(enabled = false, hasPermission = granted)
        if (!granted) {
            return LocationSnapshot(enabled = true, hasPermission = false, error = "尚未授予位置权限（仅需大致位置）")
        }
        return runCatching {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return LocationSnapshot(enabled = true, hasPermission = true, error = "未检测到系统定位服务")
            val candidates = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.PASSIVE_PROVIDER)
            }.distinct()
            var best: Location? = null
            for (provider in candidates) {
                val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
            if (best == null) {
                return LocationSnapshot(
                    enabled = true,
                    hasPermission = true,
                    error = "系统暂无最近位置缓存（请确认手机定位开关已打开，或在地图 App 刷新一次定位）",
                )
            }
            // Round coordinates to 2 decimals (~1.1km) to respect coarse-reference privacy.
            val coarseLat = kotlin.math.round(best.latitude * 100.0) / 100.0
            val coarseLon = kotlin.math.round(best.longitude * 100.0) / 100.0
            val place = reverseGeocodeCoarse(context, best.latitude, best.longitude)
                .ifBlank { "北纬 $coarseLat, 东经 $coarseLon" }
            val updated = Instant.ofEpochMilli(best.time).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
            LocationSnapshot(
                enabled = true,
                hasPermission = true,
                placeLabel = place,
                latitude = coarseLat,
                longitude = coarseLon,
                updatedAt = updated,
            )
        }.getOrElse { e ->
            LocationSnapshot(enabled = true, hasPermission = true, error = "获取位置失败：${e.message ?: "未知错误"}")
        }
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocodeCoarse(context: Context, lat: Double, lon: Double): String {
        if (!Geocoder.isPresent()) return ""
        return runCatching {
            val geocoder = Geocoder(context, Locale.CHINA)
            val list = geocoder.getFromLocation(lat, lon, 1)
            val addr = list?.firstOrNull() ?: return ""
            listOfNotNull(addr.adminArea, addr.locality, addr.subLocality)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString("")
        }.getOrDefault("")
    }
}

/**
 * 5. Notifications Connector + Opt-in NotificationListenerService
 * Captures recent non-ongoing notifications strictly when enabled; disconnects immediately wipe the ring buffer.
 */
internal object NotificationConnector {
    fun hasPermission(context: Context): Boolean {
        val enabledListeners = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val expected = ComponentName(context, PaNotificationListenerService::class.java).flattenToString()
        return enabledListeners.contains(context.packageName) || enabledListeners.contains(expected)
    }

    fun openListenerSettings(context: Context): Boolean = runCatching {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun readSnapshot(context: Context, settings: ConnectorSettings, enabled: Boolean): NotificationsSnapshot {
        val granted = hasPermission(context)
        if (!enabled) return NotificationsSnapshot(enabled = false, hasPermission = granted)
        if (!granted) {
            return NotificationsSnapshot(
                enabled = true,
                hasPermission = false,
                error = "尚未在系统设置中开启「通知使用权」",
            )
        }
        val list = settings.loadCapturedNotifications()
        return NotificationsSnapshot(
            enabled = true,
            hasPermission = true,
            recent = list.sortedByDescending { it.timestampMillis }.take(30),
        )
    }
}

class PaNotificationListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        val pkg = item.packageName.orEmpty()
        if (pkg.isBlank() || pkg == packageName || item.isOngoing) return
        val settings = ConnectorSettings(applicationContext)
        val cfg = settings.load()
        if (!cfg.notificationsEnabled && !cfg.taobaoEnabled) return
        val extras = item.notification?.extras ?: return
        val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (
            extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(android.app.Notification.EXTRA_TEXT)
            )?.toString().orEmpty().trim()
        if (title.isBlank() && text.isBlank()) return
        // Least-privilege: if general notifications are OFF, capture ONLY Taobao/express items.
        if (!cfg.notificationsEnabled && !TaobaoExpressConnector.isExpressNotification(pkg, title, text)) return
        val appName = AppUsageConnector.resolveAppLabel(packageManager, pkg)
        settings.appendCapturedNotification(
            CapturedNotification(
                packageName = pkg,
                appName = appName,
                title = title.take(80),
                text = text.take(180),
                timestampMillis = item.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
            ),
        )
    }
}

/**
 * 6. SMS Connector (Read-only Telephony.Sms.Inbox query)
 */
internal object SmsConnector {
    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    fun readSnapshot(context: Context, enabled: Boolean): SmsSnapshot {
        val granted = hasPermission(context)
        if (!enabled) return SmsSnapshot(enabled = false, hasPermission = granted)
        if (!granted) {
            return SmsSnapshot(enabled = true, hasPermission = false, error = "尚未授予短信读取权限")
        }
        return runCatching {
            val msgs = readRecentInbox(context, limit = 30)
            SmsSnapshot(
                enabled = true,
                hasPermission = true,
                recentCount = msgs.size,
                recentMessages = msgs.take(5),
            )
        }.getOrElse { e ->
            SmsSnapshot(enabled = true, hasPermission = true, error = "读取短信失败：${e.message ?: "未知错误"}")
        }
    }

    fun searchForChat(context: Context, query: String): List<SmsItem> {
        if (!hasPermission(context)) return emptyList()
        val all = runCatching { readRecentInbox(context, limit = 50) }.getOrDefault(emptyList())
        return filterByQuery(all, query)
    }

    /** Pure, testable keyword scorer for SMS retrieval (pickup codes, tickets, verification, bills). */
    internal fun filterByQuery(messages: List<SmsItem>, query: String, maxResults: Int = 12): List<SmsItem> {
        if (messages.isEmpty()) return emptyList()
        val qLower = query.lowercase()
        val domainHints = buildList {
            if (Regex("取件码|快递|菜鸟|丰巢|驿站|包裹").containsMatchIn(qLower)) addAll(listOf("取件", "驿站", "丰巢", "快递", "菜鸟", "顺丰", "京东", "包裹", "凭"))
            if (Regex("验证码|动态码").containsMatchIn(qLower)) addAll(listOf("验证码", "动态码", "校验码"))
            if (Regex("火车|高铁|12306|车票|航班|机票|登机").containsMatchIn(qLower)) addAll(listOf("12306", "检票", "车次", "航班", "登机", "值机", "座位"))
            if (Regex("银行|账单|扣款|消费|余额|还款").containsMatchIn(qLower)) addAll(listOf("银行", "支出", "消费", "余额", "账单", "还款", "入账"))
        }
        val extraTokens = query
            .replace(Regex("帮我|给我|请|查一下|找一下|查找|看看|搜一下|短信|信息|最近|有什么|有没有|里的|中|的"), " ")
            .split(Regex("[\\s，,。.？?！!：:、]+"))
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }
        val keywords = (domainHints + extraTokens).distinct()
        if (keywords.isEmpty()) return messages.take(maxResults)
        val matched = messages.filter { msg ->
            val hay = "${msg.sender} ${msg.body}".lowercase()
            keywords.any { it in hay }
        }
        return if (matched.isNotEmpty()) matched.take(maxResults) else messages.take(8)
    }

    private fun readRecentInbox(context: Context, limit: Int): List<SmsItem> {
        val out = mutableListOf<SmsItem>()
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            null,
            null,
            "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < limit) {
                val sender = c.getString(0).orEmpty().trim().ifBlank { "未知号码" }
                val body = c.getString(1).orEmpty().replace('\n', ' ').trim()
                val date = c.getLong(2)
                if (body.isBlank()) continue
                out += SmsItem(sender = sender.take(32), body = body.take(180), timestampMillis = date)
            }
        }
        return out
    }

    fun readRecentInboxPublic(context: Context, limit: Int = 50): List<SmsItem> =
        if (hasPermission(context)) runCatching { readRecentInbox(context, limit) }.getOrDefault(emptyList()) else emptyList()

    fun formatTime(millis: Long): String = runCatching {
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    }.getOrDefault("")
}

/**
 * 7. Taobao & Express Logistics Connector:
 * - Aggregates Taobao/Cainiao/courier notifications & express SMS strictly on-device (read-only)
 * - Auto-extracts pickup codes (取件码), courier names, and delivery statuses
 * - Provides 1-tap deep links to Taobao orders/logistics & Cainiao
 */
internal object TaobaoExpressConnector {
    private const val TAOBAO_PKG = "com.taobao.taobao"
    private const val PINDUODUO_PKG = "com.xunmeng.pinduoduo"
    private const val JD_PKG = "com.jingdong.app.mall"
    private const val CAINIAO_PKG = "com.cainiao.wireless"
    // Concrete shipment/delivery events only (intentionally excludes bare "发货" or bare courier names used in product ads like "48小时发货" / "顺丰包邮").
    private val STRICT_LOGISTICS_EVENT = Regex(
        "取件码|提货码|取货码|取件号|待取件|待收货|已到站|已到达|已存入|快递柜|外卖柜|驿站领取|请凭|前往.{0,12}领取|正在派送|派件中|派送中|快递员正在|已签收|本人签收|代签收|已发货|卖家已发货|商家已发货|已为您发货|已发出|已揽收|正在揽收|揽收成功|运单号|快递单号|物流更新|物流动态|物流提醒|订单发货|包裹已|快递已|快件已|您的快递|您的包裹|已入库|分拣中心|转运中心",
        RegexOption.IGNORE_CASE,
    )
    // Hard evidence of a physical parcel receipt that overrides incidental words.
    private val HARD_PARCEL_RECEIPT = Regex(
        "取件码|提货码|取货码|取件号|已到站|已存入|快递柜|外卖柜|正在派送|派件中|派送中|已签收|运单号|快递单号|卖家已发货|商家已发货|已为您发货|已揽收|正在揽收",
        RegexOption.IGNORE_CASE,
    )
    // E-commerce product recommendations, shipping-promise ad copy, and marketing spam.
    private val PROMO_OR_AD = Regex(
        "红包|现金|提现|百亿补贴|砍一刀|免费领|大促|优惠券|寄件券|领券|满减|秒杀|立减|抽奖|签到领|直播间|抢购|金币|果园|多多牧场|\\d+\\s*(?:小时|天)内?发货|极速发货|闪电发货|现货速发|包邮|退货包运费|运费险|7天无理由|折起|直降|降价|低至|券后|到手价|预售|爆款|热卖|热销|好物|种草|猜你喜欢|为你推荐|精选推荐|每日推荐|限时特惠|下单立减|加购|进店|同款|买一送一|[¥￥]\\s*\\d+",
        RegexOption.IGNORE_CASE,
    )

    fun isInstalled(context: Context, pkg: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    fun openTaobaoLogistics(context: Context): Boolean {
        val deepLink = Intent(Intent.ACTION_VIEW, Uri.parse("taobao://h5.m.taobao.com/mlapp/olist.html")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(deepLink); true }.getOrDefault(false)) return true
        val launch = context.packageManager.getLaunchIntentForPackage(TAOBAO_PKG) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(launch); true }.getOrDefault(false)
    }

    fun openPinduoduoLogistics(context: Context): Boolean {
        val deepLink = Intent(Intent.ACTION_VIEW, Uri.parse("pinduoduo://com.xunmeng.pinduoduo/orders.html")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(deepLink); true }.getOrDefault(false)) return true
        val launch = context.packageManager.getLaunchIntentForPackage(PINDUODUO_PKG) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(launch); true }.getOrDefault(false)
    }

    fun openCainiao(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(CAINIAO_PKG) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(launch); true }.getOrDefault(false)
    }

    private fun isRealLogisticsText(text: String): Boolean {
        val hasPickup = extractPickupCode(text).isNotBlank()
        val hasHardReceipt = hasPickup || HARD_PARCEL_RECEIPT.containsMatchIn(text)
        // Reject product ads / shipping promises ("48小时发货", "顺丰包邮", "猜你喜欢", "¥299", "领券") unless there is undeniable parcel receipt evidence.
        if (PROMO_OR_AD.containsMatchIn(text) && !hasHardReceipt) return false
        return hasHardReceipt || STRICT_LOGISTICS_EVENT.containsMatchIn(text)
    }

    fun isExpressNotification(pkg: String, title: String, text: String): Boolean {
        val combined = "$title $text"
        // Even dedicated courier apps (e.g. Cainiao) push coupon/promo ads; require real logistics evidence everywhere.
        return isRealLogisticsText(combined)
    }

    fun readSnapshot(context: Context, settings: ConnectorSettings, enabled: Boolean): TaobaoExpressSnapshot {
        val tbInstalled = isInstalled(context, TAOBAO_PKG)
        val pddInstalled = isInstalled(context, PINDUODUO_PKG)
        val jdInstalled = isInstalled(context, JD_PKG)
        val cnInstalled = isInstalled(context, CAINIAO_PKG)
        val hasNotif = NotificationConnector.hasPermission(context)
        val hasSms = SmsConnector.hasPermission(context)
        if (!enabled) {
            return TaobaoExpressSnapshot(
                enabled = false,
                taobaoInstalled = tbInstalled,
                pinduoduoInstalled = pddInstalled,
                jdInstalled = jdInstalled,
                cainiaoInstalled = cnInstalled,
                hasNotificationPermission = hasNotif,
                hasSmsPermission = hasSms,
            )
        }
        val notifs = if (hasNotif) settings.loadCapturedNotifications() else emptyList()
        val sms = if (hasSms) SmsConnector.readRecentInboxPublic(context, limit = 60) else emptyList()
        val pickedKeys = settings.loadPickedExpressKeys()
        val items = extractExpressUpdates(notifs, sms, pickedKeys)
        return TaobaoExpressSnapshot(
            enabled = true,
            taobaoInstalled = tbInstalled,
            pinduoduoInstalled = pddInstalled,
            jdInstalled = jdInstalled,
            cainiaoInstalled = cnInstalled,
            hasNotificationPermission = hasNotif,
            hasSmsPermission = hasSms,
            items = items,
        )
    }

    /** Pure, testable logistics & pickup-code extractor over local notifications + SMS (filters out promo spam). */
    internal fun extractExpressUpdates(
        notifications: List<CapturedNotification>,
        smsMessages: List<SmsItem>,
        pickedKeys: Set<String> = emptySet(),
    ): List<ExpressItem> {
        val out = mutableListOf<ExpressItem>()
        for (n in notifications) {
            if (!isExpressNotification(n.packageName, n.title, n.text)) continue
            val combined = listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString("：")
            val source = when (n.packageName) {
                TAOBAO_PKG -> "淘宝通知"
                PINDUODUO_PKG -> "拼多多通知"
                JD_PKG -> "京东通知"
                CAINIAO_PKG -> "菜鸟通知"
                else -> "${n.appName}通知"
            }
            out += buildItem(source, combined, n.timestampMillis, pickedKeys)
        }
        for (m in smsMessages) {
            val combined = "${m.sender} ${m.body}"
            if (!isRealLogisticsText(combined)) continue
            if (Regex("验证码|动态码|登录密码").containsMatchIn(m.body) && !Regex("取件|快递|包裹|驿站|丰巢|菜鸟").containsMatchIn(m.body)) continue
            out += buildItem("快递短信", m.body, m.timestampMillis, pickedKeys)
        }
        return out
            .sortedByDescending { it.timestampMillis }
            .distinctBy { it.key }
            .take(25)
    }

    private fun buildItem(source: String, rawText: String, ts: Long, pickedKeys: Set<String>): ExpressItem {
        val text = rawText.replace(Regex("\\s+"), " ").trim()
        val pickupCode = extractPickupCode(text)
        val courier = detectCourier(text)
        val status = when {
            pickupCode.isNotBlank() || Regex("待取件|已到站|已存入|请凭|前往.*领取|驿站领取|快递柜|外卖柜").containsMatchIn(text) -> "待取件"
            Regex("正在派送|派件中|派送中|快递员").containsMatchIn(text) -> "派件中"
            Regex("已签收|本人签收|代签收").containsMatchIn(text) -> "已签收"
            Regex("已发货|卖家已发货|商家已发货|揽收|已发出").containsMatchIn(text) -> "已发货"
            else -> "物流更新"
        }
        val summary = text.take(140)
        val key = if (pickupCode.isNotBlank()) "code:$pickupCode" else "$source:${summary.take(36)}"
        val picked = status == "已签收" || key in pickedKeys
        return ExpressItem(
            source = source,
            courier = courier,
            status = status,
            pickupCode = pickupCode,
            summary = summary,
            timestampMillis = ts,
            key = key,
            pickedUp = picked,
        )
    }

    internal fun extractPickupCode(text: String): String {
        val patterns = listOf(
            Regex("(?:取件码|提货码|取货码|取件号|凭码|凭)\\s*[:：为是]?\\s*([A-Za-z0-9]{1,4}(?:-[A-Za-z0-9]{1,5}){1,3})"),
            Regex("(?:取件码|提货码|取货码|取件号|凭码)\\s*[:：为是]?\\s*([A-Za-z0-9]{4,10})"),
            Regex("【?([0-9]{1,2}-[0-9]{1,2}-[0-9]{3,5})】?"),
        )
        for (p in patterns) {
            val hit = p.find(text)?.groupValues?.getOrNull(1)?.trim()
            if (!hit.isNullOrBlank()) return hit
        }
        return ""
    }

    private fun detectCourier(text: String): String = when {
        text.contains("菜鸟") -> "菜鸟驿站"
        text.contains("丰巢") -> "丰巢"
        text.contains("兔喜") -> "兔喜生活"
        text.contains("顺丰") -> "顺丰"
        text.contains("京东") -> "京东物流"
        text.contains("中通") -> "中通"
        text.contains("圆通") -> "圆通"
        text.contains("韵达") -> "韵达"
        text.contains("申通") -> "申通"
        text.contains("极兔") -> "极兔"
        text.contains("邮政") || text.contains("EMS", ignoreCase = true) -> "中国邮政"
        text.contains("淘宝") -> "淘宝物流"
        text.contains("拼多多") -> "拼多多物流"
        text.contains("抖音") -> "抖音商城"
        text.contains("驿站") -> "驿站"
        else -> "快递"
    }
}
