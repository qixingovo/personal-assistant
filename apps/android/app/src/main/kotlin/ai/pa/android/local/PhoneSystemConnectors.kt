package ai.pa.android.local

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class SystemAlarmSnapshot(
    val enabled: Boolean = false,
    val hasClockApp: Boolean = false,
    val lastAction: String = "",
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
        val isTimer: Boolean = false,
        val receipt: String = "",
    )

    fun hasClockApp(context: Context): Boolean {
        val pm = context.packageManager
        val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM)
        val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER)
        return alarmIntent.resolveActivity(pm) != null || timerIntent.resolveActivity(pm) != null
    }

    fun readSnapshot(context: Context, enabled: Boolean, lastAction: String): SystemAlarmSnapshot =
        SystemAlarmSnapshot(
            enabled = enabled,
            hasClockApp = hasClockApp(context),
            lastAction = if (enabled) lastAction else "",
        )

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
                    .replace(Regex("请|帮我|给我|开始|开启|启动|定个|定一个|设个|设一个|设置|来个|弄个|的?倒计时|计时器|计时"), "")
                    .replace(Regex("\\d+\\s*(?:个小时|小时|分钟|分|秒钟|秒)|半\\s*小时"), "")
                    .replace(Regex("[，,。.！!：:\\s]+"), " ")
                    .trim()
                    .take(40)
                    .ifBlank { "个人助理倒计时" }
                return Command.Timer(seconds, label)
            }
        }

        // 2. System Alarm: "定一个今天中午12点的闹钟" / "设明天早上7:30起床闹钟" / "早上7点半叫醒我"
        val wantsAlarm = Regex("(?:定|设|设置|加|建|调|开|来|弄).*闹钟|闹钟.*(?:定|设|在|为)|叫醒我|喊我起床").containsMatchIn(clean)
        if (wantsAlarm) {
            val hm = parseHourMinute(clean)
            if (hm != null) {
                val (hour, minute) = hm
                val label = clean
                    .replace(Regex("请|帮我|给我|定一个|定个|设一个|设个|设置一个|设置|加一个|来一个|的?闹钟|叫醒我|喊我起床"), "")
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

    fun launchAlarm(context: Context, hour: Int, minute: Int, message: String, skipUi: Boolean = true): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(60))
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchTimer(context: Context, seconds: Int, message: String, skipUi: Boolean = true): Boolean {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceIn(1, 86400))
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(60))
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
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

    fun tryExecuteChatCommand(
        context: Context,
        settings: ConnectorSettings,
        userMessage: String,
        dryRun: Boolean = false,
    ): ExecutionOutcome {
        if (!settings.load().alarmClockEnabled) return ExecutionOutcome(handled = false)
        val cmd = parseCommand(userMessage) ?: return ExecutionOutcome(handled = false)
        return when (cmd) {
            is Command.Alarm -> {
                val timeStr = "%02d:%02d".format(cmd.hour, cmd.minute)
                val ok = if (dryRun) true else launchAlarm(context, cmd.hour, cmd.minute, cmd.message, skipUi = true)
                val label = "设置系统闹钟 $timeStr（${cmd.message}）"
                if (ok) {
                    settings.setLastAlarmAction("最近执行：$label")
                    ExecutionOutcome(handled = true, isTimer = false, receipt = "已调用系统时钟：$label。")
                } else {
                    ExecutionOutcome(handled = true, isTimer = false, receipt = "未能唤起系统时钟设置闹钟（请确认手机已安装系统时钟 App）。")
                }
            }
            is Command.Timer -> {
                val dur = formatDuration(cmd.seconds)
                val ok = if (dryRun) true else launchTimer(context, cmd.seconds, cmd.message, skipUi = true)
                val label = "开始 $dur 倒计时（${cmd.message}）"
                if (ok) {
                    settings.setLastAlarmAction("最近执行：$label")
                    ExecutionOutcome(handled = true, isTimer = true, receipt = "已调用系统时钟：$label。")
                } else {
                    ExecutionOutcome(handled = true, isTimer = true, receipt = "未能唤起系统时钟开始倒计时（请确认手机已安装系统时钟 App）。")
                }
            }
        }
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
 * 3. Android File System Connector (SAF ACTION_OPEN_DOCUMENT_TREE, read-only user-selected folders)
 */
internal object PhoneFilesConnector {
    fun labelFromTreeUri(uri: Uri): String {
        val raw = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?: uri.lastPathSegment.orEmpty()
        return raw.substringAfter(':').ifBlank { raw }.ifBlank { "已授权目录" }.take(40)
    }

    fun readSnapshot(context: Context, settings: ConnectorSettings, enabled: Boolean): PhoneFilesSnapshot {
        val folders = settings.loadGrantedFolders()
        if (!enabled) return PhoneFilesSnapshot(enabled = false, folders = emptyList())
        if (folders.isEmpty()) {
            return PhoneFilesSnapshot(enabled = true, folders = emptyList())
        }
        return runCatching {
            val all = collectFiles(context, folders, maxFiles = 120)
            PhoneFilesSnapshot(
                enabled = true,
                folders = folders,
                recentFiles = all.sortedByDescending { it.lastModified }.take(12),
            )
        }.getOrElse { e ->
            PhoneFilesSnapshot(enabled = true, folders = folders, error = "读取授权目录失败：${e.message ?: "权限可能已失效，请重新授权目录"}")
        }
    }

    fun searchForChat(context: Context, settings: ConnectorSettings, query: String): Pair<List<PhoneFileItem>, String> {
        val folders = settings.loadGrantedFolders()
        if (folders.isEmpty()) return emptyList<PhoneFileItem>() to ""
        val all = runCatching { collectFiles(context, folders, maxFiles = 150) }.getOrDefault(emptyList())
        if (all.isEmpty()) return emptyList<PhoneFileItem>() to ""
        val tokens = query
            .replace(Regex("帮我|给我|请|找一下|查找|搜一下|搜索|看看|手机里|手机文件|文件系统|目录|文件夹|文件|最近|有哪些|内容|整理|梳理|的"), " ")
            .split(Regex("[\\s，,。.？?！!：:、]+"))
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }
        val matched = if (tokens.isEmpty()) {
            all.sortedByDescending { it.lastModified }.take(15)
        } else {
            val hits = all.filter { f ->
                val hay = "${f.name} ${f.folderLabel}".lowercase()
                tokens.any { it in hay }
            }
            if (hits.isNotEmpty()) hits.sortedByDescending { it.lastModified }.take(12)
            else all.sortedByDescending { it.lastModified }.take(10)
        }
        // If user explicitly asks to inspect/summarize and top match is a small plain-text file, include a bounded excerpt.
        val wantsExcerpt = Regex("内容|读|看|梳理|总结|摘要|里面写了").containsMatchIn(query)
        val excerpt = if (wantsExcerpt) {
            matched.firstOrNull { isReadableTextFile(it) }?.let { f ->
                readTextExcerpt(context, Uri.parse(f.uri))?.let { text ->
                    "文件「${f.name}」节选：\n$text"
                }
            }.orEmpty()
        } else ""
        return matched to excerpt
    }

    private fun isReadableTextFile(item: PhoneFileItem): Boolean {
        val lower = item.name.lowercase()
        return item.sizeBytes in 1L..512_000L && (
            item.mimeType.startsWith("text/") ||
                lower.endsWith(".txt") || lower.endsWith(".md") ||
                lower.endsWith(".csv") || lower.endsWith(".json") || lower.endsWith(".log")
            )
    }

    private fun readTextExcerpt(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            val buf = CharArray(1500)
            val n = reader.read(buf)
            if (n > 0) String(buf, 0, n).trim() else null
        }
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
        if (!settings.load().notificationsEnabled) return
        val extras = item.notification?.extras ?: return
        val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (
            extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(android.app.Notification.EXTRA_TEXT)
            )?.toString().orEmpty().trim()
        if (title.isBlank() && text.isBlank()) return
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

    fun formatTime(millis: Long): String = runCatching {
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    }.getOrDefault("")
}
