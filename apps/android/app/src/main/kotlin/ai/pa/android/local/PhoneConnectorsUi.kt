package ai.pa.android.local

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class ConnectorIconKind {
    ALARM, USAGE, CALENDAR, CONTACTS, FILES, LOCATION, NOTIFICATIONS, SMS, HEALTH
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectorsHubScreen(
    m: LocalViewModel,
    back: () -> Unit,
    onRequestCalendarPermission: (Boolean) -> Unit,
    onRequestContactsPermission: () -> Unit,
    onPickFolder: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onRequestSmsPermission: () -> Unit,
    onRequestActivityPermission: () -> Unit,
    onRequestHealthConnectPermission: () -> Unit,
    onImportXiaomiHealthFile: () -> Unit,
) {
    val context = LocalContext.current
    val snap = m.connectorsSnapshot
    var expandedId by remember { mutableStateOf<String?>(null) }
    var showWriteDialog by remember { mutableStateOf(false) }
    var writeTitle by remember { mutableStateOf("") }
    var writeMinutesLater by remember { mutableStateOf("60") }

    LaunchedEffect(Unit) { m.refreshConnectors() }
    BackHandler(onBack = back)

    if (showWriteDialog) {
        AlertDialog(
            onDismissRequest = { showWriteDialog = false },
            title = { Text("确认写入安卓日历") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将写入手机默认可写日历账户，仅在你点确认后执行。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    OutlinedTextField(
                        value = writeTitle,
                        onValueChange = { writeTitle = it },
                        label = { Text("日程标题") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    )
                    OutlinedTextField(
                        value = writeMinutesLater,
                        onValueChange = { writeMinutesLater = it.filter { ch -> ch.isDigit() } },
                        label = { Text("距现在多少分钟后开始（默认 60）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val mins = writeMinutesLater.toLongOrNull()?.coerceIn(1L, 10_080L) ?: 60L
                        val start = System.currentTimeMillis() + mins * 60_000L
                        m.writeCalendarEvent(writeTitle.trim(), start, start + 60 * 60_000L)
                        writeTitle = ""
                        showWriteDialog = false
                    },
                    enabled = writeTitle.isNotBlank() && !m.busy,
                ) { Text("确认写入") }
            },
            dismissButton = { TextButton(onClick = { showWriteDialog = false }) { Text("取消") } },
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("连接应用", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = { m.refreshConnectors() }, enabled = !m.busy) { Text("刷新") }
        }

        Text(
            "当前 Android 可用 · 已开启 ${snap.enabledCount} / ${PhoneConnectorsSnapshot.TOTAL_CONNECTORS}",
            style = MaterialTheme.typography.labelLarge,
            color = TodayPalette.Muted,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        m.connectorMessage?.let { msg ->
            Surface(
                color = TodayPalette.Success.container,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, TodayPalette.Success.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Success.text)
                    TextButton(onClick = { m.connectorMessage = null }) { Text("知道了") }
                }
            }
        }

        // 1. 闹钟和计时器
        val alarm = snap.alarmClock
        ConnectorRowCard(
            id = "alarm",
            title = "闹钟和计时器",
            subtitle = when {
                !alarm.enabled -> "设置闹钟，开始倒计时"
                alarm.lastAction.isNotBlank() -> alarm.lastAction
                else -> "已开启 · 可在对话直接设系统闹钟与倒计时"
            },
            subtitleWarning = false,
            iconKind = ConnectorIconKind.ALARM,
            enabled = alarm.enabled,
            expanded = expandedId == "alarm",
            onExpandToggle = { expandedId = if (expandedId == "alarm") null else "alarm" },
            onActionClick = {
                val next = !alarm.enabled
                m.setAlarmClockConnector(next)
                if (next) expandedId = "alarm"
            },
        ) {
            Text(
                "开启后，在对话说「定一个明天7点的闹钟」或「开始5分钟倒计时」会直接调用手机系统时钟执行。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.InkSecondary,
            )
            if (alarm.enabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            val ok = SystemAlarmConnector.launchTimer(context, 60, "测试倒计时", skipUi = false)
                            m.connectorMessage = if (ok) "已打开系统时钟 1 分钟倒计时。" else "未找到系统时钟应用。"
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) { Text("测试 1 分钟倒计时 ›") }
                    TextButton(
                        onClick = { m.setAlarmClockConnector(false); expandedId = null },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) { Text("断开", color = TodayPalette.Danger.text) }
                }
            }
        }

        // 2. 安卓使用时间
        val usage = snap.usage
        ConnectorRowCard(
            id = "usage",
            title = "安卓使用时间",
            subtitle = when {
                !usage.enabled -> "分析时间花在哪些应用上"
                !usage.hasPermission -> "待授权 · 点击授予使用情况访问权限"
                usage.totalMinutes > 0 -> "今日累计 ${AppUsageConnector.formatMinutes(usage.totalMinutes)}"
                else -> "已连接 · 仅本机汇总"
            },
            subtitleWarning = usage.enabled && !usage.hasPermission,
            iconKind = ConnectorIconKind.USAGE,
            enabled = usage.enabled,
            expanded = expandedId == "usage",
            onExpandToggle = { expandedId = if (expandedId == "usage") null else "usage" },
            onActionClick = {
                val next = !usage.enabled
                m.setUsageStatsConnector(next)
                if (next) {
                    expandedId = "usage"
                    if (!usage.hasPermission) AppUsageConnector.openUsageSettings(context)
                }
            },
        ) {
            if (!usage.hasPermission) {
                TextButton(
                    onClick = { AppUsageConnector.openUsageSettings(context) },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) { Text("前往系统设置开启「使用情况访问权限」 ›") }
            } else {
                Text(usage.insight, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                usage.topApps.take(5).forEach { app ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(app.appName, style = MaterialTheme.typography.labelMedium, color = TodayPalette.InkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(AppUsageConnector.formatMinutes(app.minutes), style = MaterialTheme.typography.labelMedium, color = TodayPalette.Muted)
                    }
                }
            }
            if (usage.error.isNotBlank()) Text(usage.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            if (usage.enabled) {
                TextButton(onClick = { m.setUsageStatsConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("断开连接", color = TodayPalette.Danger.text)
                }
            }
        }

        // 3. 安卓日历
        val cal = snap.calendar
        ConnectorRowCard(
            id = "calendar",
            title = "安卓日历",
            subtitle = when {
                !cal.enabled -> "查询日程，安排时间"
                !cal.hasReadPermission -> "待授权 · 点击授予系统日历读取权限"
                else -> "今日 ${cal.todayEvents.size} 条 · 未来 7 天共 ${cal.upcomingEvents.size} 条"
            },
            subtitleWarning = cal.enabled && !cal.hasReadPermission,
            iconKind = ConnectorIconKind.CALENDAR,
            enabled = cal.enabled,
            expanded = expandedId == "calendar",
            onExpandToggle = { expandedId = if (expandedId == "calendar") null else "calendar" },
            onActionClick = {
                val next = !cal.enabled
                m.setCalendarConnector(next)
                if (next) {
                    expandedId = "calendar"
                    if (!cal.hasReadPermission) onRequestCalendarPermission(false)
                }
            },
        ) {
            if (!cal.hasReadPermission) {
                TextButton(onClick = { onRequestCalendarPermission(false) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("授予系统日历读取权限 ›")
                }
            } else {
                cal.todayEvents.take(4).forEach { ev ->
                    Text("· ${ev.timeLabel()}  ${ev.title}", style = MaterialTheme.typography.labelMedium, color = TodayPalette.InkSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                cal.conflicts.take(2).forEach { c ->
                    Text("⚠ ${c.reason}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Warning.text)
                }
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("允许经确认写入系统日历", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                    Switch(
                        checked = cal.writeEnabled,
                        onCheckedChange = { allow ->
                            m.setCalendarConnector(true, writeEnabled = allow)
                            if (allow && !cal.hasWritePermission) onRequestCalendarPermission(true)
                        },
                    )
                }
                if (cal.writeEnabled) {
                    if (!cal.hasWritePermission) {
                        TextButton(onClick = { onRequestCalendarPermission(true) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("授予写入权限 ›") }
                    } else {
                        TextButton(onClick = { showWriteDialog = true }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("＋ 写入日程到系统日历") }
                    }
                }
            }
            if (cal.error.isNotBlank()) Text(cal.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            if (cal.enabled) {
                TextButton(onClick = { m.setCalendarConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("断开连接", color = TodayPalette.Danger.text)
                }
            }
        }

        // 4. 通讯录
        val contacts = snap.contacts
        ConnectorRowCard(
            id = "contacts",
            title = "通讯录",
            subtitle = when {
                !contacts.enabled -> "找到联系人和联系方式"
                !contacts.hasPermission -> "待授权 · 点击授予通讯录读取权限"
                else -> "已连接 · 共 ${contacts.totalCount} 位联系人（只读）"
            },
            subtitleWarning = contacts.enabled && !contacts.hasPermission,
            iconKind = ConnectorIconKind.CONTACTS,
            enabled = contacts.enabled,
            expanded = expandedId == "contacts",
            onExpandToggle = { expandedId = if (expandedId == "contacts") null else "contacts" },
            onActionClick = {
                val next = !contacts.enabled
                m.setContactsConnector(next)
                if (next) {
                    expandedId = "contacts"
                    if (!contacts.hasPermission) onRequestContactsPermission()
                }
            },
        ) {
            if (!contacts.hasPermission) {
                TextButton(onClick = onRequestContactsPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("授予通讯录读取权限 ›")
                }
            } else {
                Text("仅在你询问某位联系人电话或邮箱时按需只读检索，绝不修改通讯录。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                contacts.sampleContacts.take(3).forEach { c ->
                    val detail = c.phone.ifBlank { c.email }
                    Text("· ${c.name}${if (detail.isNotBlank()) "  $detail" else ""}", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (contacts.error.isNotBlank()) Text(contacts.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            if (contacts.enabled) {
                TextButton(onClick = { m.setContactsConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("断开连接", color = TodayPalette.Danger.text)
                }
            }
        }

        // 5. 安卓文件系统
        val files = snap.files
        ConnectorRowCard(
            id = "files",
            title = "安卓文件系统",
            subtitle = when {
                !files.enabled -> "查找手机文件，梳理内容"
                files.folders.isEmpty() -> "待选择目录 · 点击授权手机文件夹"
                else -> "已授权 ${files.folders.size} 个目录 · 索引 ${files.recentFiles.size}+ 个文件"
            },
            subtitleWarning = files.enabled && files.folders.isEmpty(),
            iconKind = ConnectorIconKind.FILES,
            enabled = files.enabled,
            expanded = expandedId == "files",
            onExpandToggle = { expandedId = if (expandedId == "files") null else "files" },
            onActionClick = {
                val next = !files.enabled
                m.setFilesConnector(next)
                if (next) {
                    expandedId = "files"
                    if (files.folders.isEmpty()) onPickFolder()
                }
            },
        ) {
            Text("采用系统目录授权（SAF），仅读取你主动选中的文件夹（如 Download / Documents），只读不改写。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
            files.folders.forEach { folder ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("📁 ${folder.label}", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButton(onClick = { m.removeGrantedFolder(folder.uri) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("移除", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                }
            }
            files.recentFiles.take(3).forEach { f ->
                Text("· ${f.name}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (files.error.isNotBlank()) Text(files.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onPickFolder, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("＋ 选择授权目录 ›")
                }
                if (files.enabled) {
                    TextButton(onClick = { m.setFilesConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("断开并释放权限", color = TodayPalette.Danger.text)
                    }
                }
            }
        }

        // 6. 安卓位置
        val loc = snap.location
        ConnectorRowCard(
            id = "location",
            title = "安卓位置",
            subtitle = when {
                !loc.enabled -> "获取当前位置，作为参考"
                !loc.hasPermission -> "待授权 · 点击授予大致位置权限"
                loc.placeLabel.isNotBlank() -> "当前参考：${loc.placeLabel}"
                else -> "已授权 · 暂无缓存位置"
            },
            subtitleWarning = loc.enabled && !loc.hasPermission,
            iconKind = ConnectorIconKind.LOCATION,
            enabled = loc.enabled,
            expanded = expandedId == "location",
            onExpandToggle = { expandedId = if (expandedId == "location") null else "location" },
            onActionClick = {
                val next = !loc.enabled
                m.setLocationConnector(next)
                if (next) {
                    expandedId = "location"
                    if (!loc.hasPermission) onRequestLocationPermission()
                }
            },
        ) {
            if (!loc.hasPermission) {
                TextButton(onClick = onRequestLocationPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("授予大致位置权限 ›")
                }
            } else {
                Text(
                    if (loc.placeLabel.isNotBlank()) "当前大致位置：${loc.placeLabel}（更新于 ${loc.updatedAt}，仅城市/区域参考，不做后台持续定位）"
                    else loc.error.ifBlank { "按需获取城市/区域位置参考。" },
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.InkSecondary,
                )
            }
            if (loc.enabled) {
                TextButton(onClick = { m.setLocationConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("断开连接", color = TodayPalette.Danger.text)
                }
            }
        }

        // 7. 通知
        val notifs = snap.notifications
        ConnectorRowCard(
            id = "notifications",
            title = "通知",
            subtitle = when {
                !notifs.enabled -> "查看通知，梳理重要信息"
                !notifs.hasPermission -> "待授权 · 点击开启系统「通知使用权」"
                else -> "已连接 · 已缓存近期 ${notifs.recent.size} 条通知"
            },
            subtitleWarning = notifs.enabled && !notifs.hasPermission,
            iconKind = ConnectorIconKind.NOTIFICATIONS,
            enabled = notifs.enabled,
            expanded = expandedId == "notifications",
            onExpandToggle = { expandedId = if (expandedId == "notifications") null else "notifications" },
            onActionClick = {
                val next = !notifs.enabled
                m.setNotificationsConnector(next)
                if (next) {
                    expandedId = "notifications"
                    if (!notifs.hasPermission) NotificationConnector.openListenerSettings(context)
                }
            },
        ) {
            if (!notifs.hasPermission) {
                TextButton(
                    onClick = { NotificationConnector.openListenerSettings(context) },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) { Text("前往系统设置开启「通知使用权」 ›") }
            } else {
                Text("仅在开启期间于手机本地保留最近 40 条非持续性通知，断开后立即清空。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                notifs.recent.take(3).forEach { n ->
                    val summary = listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString("：")
                    Text("· ${n.appName}：$summary", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (notifs.recent.isNotEmpty()) {
                        TextButton(onClick = m::clearCapturedNotifications, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                            Text("清空缓存")
                        }
                    }
                    TextButton(onClick = { m.setNotificationsConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("断开连接", color = TodayPalette.Danger.text)
                    }
                }
            }
        }

        // 8. 短信
        val sms = snap.sms
        ConnectorRowCard(
            id = "sms",
            title = "短信",
            subtitle = when {
                !sms.enabled -> "从短信中找到所需信息"
                !sms.hasPermission -> "待授权 · 点击授予短信读取权限"
                else -> "已连接 · 可检索取件码、车票与通知短信"
            },
            subtitleWarning = sms.enabled && !sms.hasPermission,
            iconKind = ConnectorIconKind.SMS,
            enabled = sms.enabled,
            expanded = expandedId == "sms",
            onExpandToggle = { expandedId = if (expandedId == "sms") null else "sms" },
            onActionClick = {
                val next = !sms.enabled
                m.setSmsConnector(next)
                if (next) {
                    expandedId = "sms"
                    if (!sms.hasPermission) onRequestSmsPermission()
                }
            },
        ) {
            if (!sms.hasPermission) {
                TextButton(onClick = onRequestSmsPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("授予短信读取权限 ›")
                }
            } else {
                Text("仅在你主动询问取件码、火车票/航班或短信内容时按需只读检索（最近 50 条收件箱）。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                sms.recentMessages.take(2).forEach { msg ->
                    Text("· ${msg.sender}：${msg.body}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (sms.error.isNotBlank()) Text(sms.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            if (sms.enabled) {
                TextButton(onClick = { m.setSmsConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("断开连接", color = TodayPalette.Danger.text)
                }
            }
        }

        // 9. 小米运动健康
        val mi = snap.xiaomiHealth
        ConnectorRowCard(
            id = "mi_health",
            title = "小米运动健康",
            subtitle = when {
                !mi.enabled -> "步数、睡眠与导出数据导入"
                mi.metrics != null -> "${mi.metrics.date} · 步数 ${mi.metrics.steps}"
                else -> "已开启 · 支持计步传感器与 CSV/JSON 导入"
            },
            subtitleWarning = false,
            iconKind = ConnectorIconKind.HEALTH,
            enabled = mi.enabled,
            expanded = expandedId == "mi_health",
            onExpandToggle = { expandedId = if (expandedId == "mi_health") null else "mi_health" },
            onActionClick = {
                val next = !mi.enabled
                m.setXiaomiHealthConnector(next)
                if (next) expandedId = "mi_health"
            },
        ) {
            if (mi.note.isNotBlank()) {
                Text(mi.note, style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (Build.VERSION.SDK_INT >= 34 && mi.healthConnectAvailable && !mi.hasHealthConnectPermission) {
                    TextButton(onClick = onRequestHealthConnectPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("授权健康连接 ›") }
                }
                if (!mi.hasActivityPermission) {
                    TextButton(onClick = onRequestActivityPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("开启计步 ›") }
                }
                TextButton(onClick = onImportXiaomiHealthFile, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("导入 CSV/JSON") }
                if (mi.enabled) {
                    TextButton(onClick = { m.setXiaomiHealthConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("断开", color = TodayPalette.Danger.text)
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ConnectorRowCard(
    id: String,
    title: String,
    subtitle: String,
    subtitleWarning: Boolean,
    iconKind: ConnectorIconKind,
    enabled: Boolean,
    expanded: Boolean,
    onExpandToggle: () -> Unit,
    onActionClick: () -> Unit,
    details: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, if (enabled) TodayPalette.Primary.copy(alpha = 0.22f) else TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onExpandToggle)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConnectorIconBadge(iconKind)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        color = TodayPalette.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (subtitleWarning) TodayPalette.Warning.text else TodayPalette.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    onClick = onActionClick,
                    shape = CircleShape,
                    color = if (enabled) Color(0xFFE6F6EC) else Color(0xFFF0F2F6),
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (enabled) Icons.Default.Check else Icons.Default.Add,
                            contentDescription = if (enabled) "已连接 $title" else "连接 $title",
                            tint = if (enabled) Color(0xFF28965A) else TodayPalette.Ink,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    details()
                }
            }
        }
    }
}

@Composable
private fun ConnectorIconBadge(kind: ConnectorIconKind) {
    val (topColor, bottomColor) = when (kind) {
        ConnectorIconKind.ALARM -> Color(0xFFDE7166) to Color(0xFFB5413A)
        ConnectorIconKind.USAGE -> Color(0xFF8174D8) to Color(0xFF5648B2)
        ConnectorIconKind.CALENDAR -> Color(0xFFE66D63) to Color(0xFFB93A34)
        ConnectorIconKind.CONTACTS -> Color(0xFF6ABCC5) to Color(0xFF3E8E9B)
        ConnectorIconKind.FILES -> Color(0xFFD5A96A) to Color(0xFFAA7B3B)
        ConnectorIconKind.LOCATION -> Color(0xFF6BA1DF) to Color(0xFF3D74BA)
        ConnectorIconKind.NOTIFICATIONS -> Color(0xFF8A7DD8) to Color(0xFF5D50B0)
        ConnectorIconKind.SMS -> Color(0xFF69C193) to Color(0xFF3B9266)
        ConnectorIconKind.HEALTH -> Color(0xFFF29A52) to Color(0xFFD66A25)
    }
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Brush.verticalGradient(listOf(topColor, bottomColor))),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val w = size.width
            val h = size.height
            val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            val white = Color.White
            when (kind) {
                ConnectorIconKind.ALARM -> {
                    drawCircle(white, radius = w * 0.34f, center = Offset(w * 0.5f, h * 0.55f), style = stroke)
                    drawLine(white, Offset(w * 0.5f, h * 0.55f), Offset(w * 0.5f, h * 0.36f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                    drawLine(white, Offset(w * 0.5f, h * 0.55f), Offset(w * 0.64f, h * 0.62f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                    drawLine(white, Offset(w * 0.18f, h * 0.25f), Offset(w * 0.32f, h * 0.14f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                    drawLine(white, Offset(w * 0.82f, h * 0.25f), Offset(w * 0.68f, h * 0.14f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
                ConnectorIconKind.USAGE -> {
                    drawRoundRect(white, topLeft = Offset(w * 0.12f, h * 0.18f), size = Size(w * 0.76f, h * 0.64f), cornerRadius = CornerRadius(w * 0.14f), style = stroke)
                    drawLine(white, Offset(w * 0.12f, h * 0.38f), Offset(w * 0.88f, h * 0.38f), strokeWidth = stroke.width)
                    drawCircle(white, radius = w * 0.045f, center = Offset(w * 0.28f, h * 0.28f))
                    drawCircle(white, radius = w * 0.045f, center = Offset(w * 0.42f, h * 0.28f))
                }
                ConnectorIconKind.CALENDAR -> {
                    drawRoundRect(white, topLeft = Offset(w * 0.14f, h * 0.20f), size = Size(w * 0.72f, h * 0.66f), cornerRadius = CornerRadius(w * 0.12f), style = stroke)
                    drawLine(white, Offset(w * 0.14f, h * 0.42f), Offset(w * 0.86f, h * 0.42f), strokeWidth = stroke.width)
                    drawLine(white, Offset(w * 0.34f, h * 0.10f), Offset(w * 0.34f, h * 0.26f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                    drawLine(white, Offset(w * 0.66f, h * 0.10f), Offset(w * 0.66f, h * 0.26f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
                ConnectorIconKind.CONTACTS -> {
                    drawRoundRect(white, topLeft = Offset(w * 0.18f, h * 0.14f), size = Size(w * 0.66f, h * 0.72f), cornerRadius = CornerRadius(w * 0.10f), style = stroke)
                    drawCircle(white, radius = w * 0.12f, center = Offset(w * 0.51f, h * 0.40f), style = stroke)
                    drawArc(white, startAngle = 200f, sweepAngle = 140f, useCenter = false, topLeft = Offset(w * 0.32f, h * 0.56f), size = Size(w * 0.38f, h * 0.24f), style = stroke)
                }
                ConnectorIconKind.FILES -> {
                    val p = Path().apply {
                        moveTo(w * 0.12f, h * 0.24f)
                        lineTo(w * 0.42f, h * 0.24f)
                        lineTo(w * 0.52f, h * 0.34f)
                        lineTo(w * 0.88f, h * 0.34f)
                        lineTo(w * 0.88f, h * 0.78f)
                        lineTo(w * 0.12f, h * 0.78f)
                        close()
                    }
                    drawPath(p, white, style = stroke)
                }
                ConnectorIconKind.LOCATION -> {
                    val p = Path().apply {
                        moveTo(w * 0.50f, h * 0.88f)
                        cubicTo(w * 0.22f, h * 0.62f, w * 0.18f, h * 0.46f, w * 0.18f, h * 0.38f)
                        cubicTo(w * 0.18f, h * 0.20f, w * 0.32f, h * 0.10f, w * 0.50f, h * 0.10f)
                        cubicTo(w * 0.68f, h * 0.10f, w * 0.82f, h * 0.20f, w * 0.82f, h * 0.38f)
                        cubicTo(w * 0.82f, h * 0.46f, w * 0.78f, h * 0.62f, w * 0.50f, h * 0.88f)
                    }
                    drawPath(p, white, style = stroke)
                    drawCircle(white, radius = w * 0.11f, center = Offset(w * 0.50f, h * 0.38f), style = stroke)
                }
                ConnectorIconKind.NOTIFICATIONS -> {
                    val p = Path().apply {
                        moveTo(w * 0.24f, h * 0.68f)
                        lineTo(w * 0.28f, h * 0.42f)
                        cubicTo(w * 0.28f, h * 0.24f, w * 0.38f, h * 0.16f, w * 0.50f, h * 0.16f)
                        cubicTo(w * 0.62f, h * 0.16f, w * 0.72f, h * 0.24f, w * 0.72f, h * 0.42f)
                        lineTo(w * 0.76f, h * 0.68f)
                        close()
                    }
                    drawPath(p, white, style = stroke)
                    drawLine(white, Offset(w * 0.42f, h * 0.82f), Offset(w * 0.58f, h * 0.82f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
                ConnectorIconKind.SMS -> {
                    drawRoundRect(white, topLeft = Offset(w * 0.14f, h * 0.18f), size = Size(w * 0.72f, h * 0.56f), cornerRadius = CornerRadius(w * 0.14f), style = stroke)
                    drawLine(white, Offset(w * 0.30f, h * 0.40f), Offset(w * 0.70f, h * 0.40f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                    drawLine(white, Offset(w * 0.30f, h * 0.55f), Offset(w * 0.56f, h * 0.55f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
                ConnectorIconKind.HEALTH -> {
                    val p = Path().apply {
                        moveTo(w * 0.12f, h * 0.54f)
                        lineTo(w * 0.30f, h * 0.54f)
                        lineTo(w * 0.42f, h * 0.26f)
                        lineTo(w * 0.58f, h * 0.78f)
                        lineTo(w * 0.70f, h * 0.54f)
                        lineTo(w * 0.88f, h * 0.54f)
                    }
                    drawPath(p, white, style = stroke)
                }
            }
        }
    }
}

/** Compact Today-tab card surfacing connected calendar events, conflicts, app usage, location & Xiaomi Health signals. */
@Composable
internal fun TodayConnectorsCard(
    snapshot: PhoneConnectorsSnapshot,
    onOpenConnectors: () -> Unit,
) {
    if (snapshot.enabledCount == 0) return
    val cal = snapshot.calendar
    val usage = snapshot.usage
    val loc = snapshot.location
    val mi = snapshot.xiaomiHealth
    val hasCalEvents = cal.enabled && cal.hasReadPermission && cal.todayEvents.isNotEmpty()
    val hasConflicts = cal.enabled && cal.conflicts.isNotEmpty()
    val hasUsage = usage.enabled && usage.hasPermission && usage.totalMinutes > 0
    val hasLoc = loc.enabled && loc.hasPermission && loc.placeLabel.isNotBlank()
    val hasHealth = mi.enabled && mi.metrics != null
    if (!hasCalEvents && !hasConflicts && !hasUsage && !hasLoc && !hasHealth) return

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenConnectors),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("今日连接信号", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Primary, fontWeight = FontWeight.SemiBold)
                Text("管理 ›", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
            }
            if (hasCalEvents) {
                cal.todayEvents.take(3).forEach { ev ->
                    Text(
                        "📅 ${ev.timeLabel()}  ${ev.title}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasConflicts) {
                cal.conflicts.take(2).forEach { c ->
                    Text("⚠ ${c.reason}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Warning.text)
                }
            }
            val pills = buildList {
                if (hasLoc) add(loc.placeLabel)
                if (hasHealth) {
                    val m = mi.metrics!!
                    if (m.steps > 0) add("步数 ${m.steps}")
                    if (m.sleepMinutes > 0) add("睡眠 ${AppUsageConnector.formatMinutes(m.sleepMinutes)}")
                    if (m.heartRateBpm > 0) add("心率 ${m.heartRateBpm}")
                }
                if (hasUsage) add("手机使用 ${AppUsageConnector.formatMinutes(usage.totalMinutes)}")
            }
            if (pills.isNotEmpty()) {
                Text(pills.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = TodayPalette.InkSecondary)
            }
        }
    }
}
