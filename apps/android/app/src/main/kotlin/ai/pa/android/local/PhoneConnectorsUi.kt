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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class ConnectorIconKind {
    ALARM, USAGE, CALENDAR, CONTACTS, FILES, LOCATION, NOTIFICATIONS, SMS, TAOBAO, NETEASE_MAIL, WEIXIN, HEALTH
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectorsHubScreen(
    m: LocalViewModel,
    back: () -> Unit,
    onRequestCalendarPermission: (Boolean) -> Unit,
    onRequestContactsPermission: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenAssistantFiles: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onRequestSmsPermission: () -> Unit,
    onRequestActivityPermission: () -> Unit,
    onRequestHealthConnectPermission: () -> Unit,
    onImportXiaomiHealthFile: () -> Unit,
    onOpenHealthHub: () -> Unit = {},
) {
    val context = LocalContext.current
    val snap = m.connectorsSnapshot
    var expandedId by remember { mutableStateOf<String?>(null) }
    var showWriteDialog by remember { mutableStateOf(false) }
    var writeTitle by remember { mutableStateOf("") }
    var writeMinutesLater by remember { mutableStateOf("60") }
    var showNeteaseDialog by remember { mutableStateOf(false) }
    var neteaseEmail by remember(snap.neteaseMail.email) { mutableStateOf(snap.neteaseMail.email) }
    var neteaseAuthCode by remember { mutableStateOf("") }
    var weixinVerifyCode by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { m.refreshConnectors() }
    BackHandler(onBack = back)

    m.weixinQrSession?.let { qr ->
        AlertDialog(
            onDismissRequest = { m.cancelWeixinQrDialog() },
            title = { Text("微信扫码绑定 ClawBot") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        color = Color.White,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                    ) {
                        Canvas(modifier = Modifier.padding(10.dp).size(200.dp)) {
                            val rows = qr.qrMatrix
                            val count = rows.size
                            if (count > 0) {
                                val quiet = 2
                                val total = count + quiet * 2
                                val cell = size.width / total.toFloat()
                                drawRect(Color.White)
                                for (r in 0 until count) {
                                    val row = rows[r]
                                    for (c in 0 until row.length) {
                                        if (row[c] == '1') {
                                            drawRect(
                                                color = Color(0xFF111827),
                                                topLeft = Offset((c + quiet) * cell, (r + quiet) * cell),
                                                size = Size(cell + 0.5f, cell + 0.5f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Text(
                        m.weixinQrHint.ifBlank { qr.message },
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                    )
                    Text(
                        "提示：可用微信「扫一扫」扫描此码，也可直接截屏后在微信「扫一扫 → 相册」识别，或在电脑工作台点「💬 微信 ClawBot」扫码。",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                    if (m.weixinNeedVerifyCode) {
                        OutlinedTextField(
                            value = weixinVerifyCode,
                            onValueChange = { weixinVerifyCode = it },
                            label = { Text("输入微信显示的验证码") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        )
                    }
                }
            },
            confirmButton = {
                if (m.weixinNeedVerifyCode) {
                    TextButton(
                        onClick = {
                            m.submitWeixinVerifyCode(weixinVerifyCode)
                            weixinVerifyCode = ""
                        },
                        enabled = weixinVerifyCode.isNotBlank() && !m.weixinBusy,
                    ) { Text("提交验证码") }
                } else {
                    TextButton(onClick = { m.startWeixinQrLogin() }, enabled = !m.weixinBusy) {
                        Text("刷新二维码")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { m.cancelWeixinQrDialog() }) { Text("关闭") }
            },
        )
    }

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

    if (showNeteaseDialog) {
        AlertDialog(
            onDismissRequest = { if (!m.neteaseMailBusy) showNeteaseDialog = false },
            title = { Text("连接网易邮箱（只读 IMAP）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "支持 @163.com / @126.com / @yeah.net。请先在网易邮箱网页版「设置 → POP3/SMTP/IMAP」开启 IMAP 服务并生成授权码（不要填网页登录密码）。授权码经硬件 Keystore 加密存储，仅只读不改未读状态。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                    OutlinedTextField(
                        value = neteaseEmail,
                        onValueChange = { neteaseEmail = it },
                        label = { Text("网易邮箱地址（如 name@163.com）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    )
                    OutlinedTextField(
                        value = neteaseAuthCode,
                        onValueChange = { neteaseAuthCode = it },
                        label = { Text("IMAP 授权码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        m.connectNeteaseMail(neteaseEmail, neteaseAuthCode) { ok ->
                            if (ok) {
                                neteaseAuthCode = ""
                                showNeteaseDialog = false
                                expandedId = "netease_mail"
                            }
                        }
                    },
                    enabled = neteaseEmail.isNotBlank() && neteaseAuthCode.isNotBlank() && !m.neteaseMailBusy,
                ) { Text(if (m.neteaseMailBusy) "连接中…" else "测试连接并开启") }
            },
            dismissButton = {
                TextButton(onClick = { showNeteaseDialog = false }, enabled = !m.neteaseMailBusy) { Text("取消") }
            },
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
                alarm.savedAlarms.isNotEmpty() -> "已记录 ${alarm.savedAlarms.size} 个助理闹钟/倒计时 · 可在今日页查看"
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
                "开启后，在对话说「定一个明天7点的闹钟」或「开始5分钟倒计时」会直接调用系统时钟，并同步显示在「今日 → 助理闹钟」。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.InkSecondary,
            )
            if (alarm.savedAlarms.isNotEmpty()) {
                alarm.savedAlarms.take(5).forEach { rec ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "${if (rec.kind == "timer") "⏱" else "⏰"} ${rec.timeLabel}  ${rec.label}",
                            style = MaterialTheme.typography.labelMedium,
                            color = TodayPalette.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { m.retriggerSavedAlarm(rec) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                            Text("重设", style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(onClick = { m.removeSavedAlarm(rec.id) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                            Text("移除", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                        }
                    }
                }
            }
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
                !files.enabled -> "默认访问最近文件与助理文件夹，支持电脑传送"
                else -> "助理文件夹 ${files.assistantFileCount} 个 · 最近文件 ${files.recentFiles.size} 个" +
                    if (files.folders.isNotEmpty()) " · 已授权 ${files.folders.size} 目录" else ""
            },
            subtitleWarning = false,
            iconKind = ConnectorIconKind.FILES,
            enabled = files.enabled,
            expanded = expandedId == "files",
            onExpandToggle = { expandedId = if (expandedId == "files") null else "files" },
            onActionClick = {
                val next = !files.enabled
                m.setFilesConnector(next)
                if (next) expandedId = "files"
            },
        ) {
            Text(
                "开启后默认可检索「助理文件夹（含电脑端传来的文件）」与系统最近文件；也可一键授权手机 Download 目录以读取全部第三方下载。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.InkSecondary,
            )
            files.folders.forEach { folder ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("📁 ${folder.label}", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    TextButton(onClick = { m.removeGrantedFolder(folder.uri) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("移除", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                }
            }
            files.recentFiles.take(4).forEach { f ->
                Text("· ${f.name}（${f.folderLabel}）", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (files.error.isNotBlank()) Text(files.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(onClick = onOpenAssistantFiles, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("打开助理文件夹 ›")
                }
                TextButton(onClick = { m.syncAssistantFilesFromComputer() }, enabled = !m.syncingAssistantFiles, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text(if (m.syncingAssistantFiles) "同步中…" else "同步电脑文件")
                }
                TextButton(onClick = onPickFolder, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("＋ 授权 Download / 目录 ›")
                }
                if (files.enabled) {
                    TextButton(onClick = { m.setFilesConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("断开", color = TodayPalette.Danger.text)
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

        // 9. 淘宝 / 拼多多 / 快递
        val tb = snap.taobao
        val tbPending = tb.items.filter { !it.pickedUp && it.status == "待取件" }
        val tbActive = tb.items.filter { !it.pickedUp }
        val tbNeedsPerm = tb.enabled && !tb.hasNotificationPermission && !tb.hasSmsPermission
        ConnectorRowCard(
            id = "taobao",
            title = "淘宝 / 拼多多 / 快递",
            subtitle = when {
                !tb.enabled -> "聚合淘宝、拼多多、京东与菜鸟物流，支持待办式勾选已取"
                tbNeedsPerm -> "待授权 · 授予通知使用权或短信权限即可查快递"
                tbPending.isNotEmpty() -> "待取件 ${tbPending.size} 个 · 最新 ${tbPending.first().pickupCode.ifBlank { tbPending.first().courier }}"
                tbActive.isNotEmpty() -> "在途快递 ${tbActive.size} 条"
                else -> "已连接 · 自动汇总快递并在今日页待办式展示（已过滤广告）"
            },
            subtitleWarning = tbNeedsPerm,
            iconKind = ConnectorIconKind.TAOBAO,
            enabled = tb.enabled,
            expanded = expandedId == "taobao",
            onExpandToggle = { expandedId = if (expandedId == "taobao") null else "taobao" },
            onActionClick = {
                val next = !tb.enabled
                m.setTaobaoConnector(next)
                if (next) expandedId = "taobao"
            },
        ) {
            Text(
                "本机只读聚合淘宝、拼多多、京东、菜鸟推送与快递短信，自动过滤红包/促销广告，只保留发货、派件与取件码。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.InkSecondary,
            )
            tb.items.take(4).forEach { item ->
                val code = if (item.pickupCode.isNotBlank()) " [${item.pickupCode}]" else ""
                Text(
                    "📦 ${item.status} · ${item.courier}$code  ${item.summary}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.status == "待取件") TodayPalette.Primary else TodayPalette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (!tb.hasSmsPermission) {
                    TextButton(onClick = onRequestSmsPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("授权短信（读取件码） ›")
                    }
                }
                if (!tb.hasNotificationPermission) {
                    TextButton(onClick = { NotificationConnector.openListenerSettings(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("开启通知使用权（读电商推送） ›")
                    }
                }
                if (tb.taobaoInstalled) {
                    TextButton(onClick = { TaobaoExpressConnector.openTaobaoLogistics(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("打开淘宝 ›")
                    }
                }
                if (tb.pinduoduoInstalled) {
                    TextButton(onClick = { TaobaoExpressConnector.openPinduoduoLogistics(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("打开拼多多 ›")
                    }
                }
                if (tb.cainiaoInstalled) {
                    TextButton(onClick = { TaobaoExpressConnector.openCainiao(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("打开菜鸟 ›")
                    }
                }
                if (tb.enabled) {
                    TextButton(onClick = { m.setTaobaoConnector(false); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("断开", color = TodayPalette.Danger.text)
                    }
                }
            }
        }

        // 10. 网易邮箱（163 / 126 / yeah.net）
        val mail = snap.neteaseMail
        ConnectorRowCard(
            id = "netease_mail",
            title = "网易邮箱",
            subtitle = when {
                !mail.enabled -> "查找邮件，梳理重点（163 / 126 / yeah.net）"
                !mail.configured -> "待配置 · 点击填写邮箱与 IMAP 授权码"
                mail.unreadCount > 0 -> "${mail.email} · 最近 ${mail.recentMails.size} 封（未读 ${mail.unreadCount}）"
                else -> "${mail.email} · 已同步 ${mail.recentMails.size} 封"
            },
            subtitleWarning = mail.enabled && !mail.configured,
            iconKind = ConnectorIconKind.NETEASE_MAIL,
            enabled = mail.enabled,
            expanded = expandedId == "netease_mail",
            onExpandToggle = { expandedId = if (expandedId == "netease_mail") null else "netease_mail" },
            onActionClick = {
                if (mail.enabled) {
                    m.disconnectNeteaseMail()
                    expandedId = null
                } else {
                    showNeteaseDialog = true
                }
            },
        ) {
            Text(
                "通过官方 TLS IMAP（端口 993，只读 EXAMINE）拉取收件箱主题与正文摘要，绝不修改、不删除邮件，不改变未读状态。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.InkSecondary,
            )
            mail.recentMails.take(4).forEach { item ->
                val dot = if (item.unseen) "● " else "· "
                Text(
                    "$dot${item.subject} — ${item.from}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.unseen) TodayPalette.Ink else TodayPalette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (mail.configured) {
                    TextButton(onClick = m::syncNeteaseMail, enabled = !m.neteaseMailBusy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text(if (m.neteaseMailBusy) "同步中…" else "立即同步邮件")
                    }
                }
                TextButton(onClick = { showNeteaseDialog = true }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text(if (mail.configured) "修改授权码" else "配置邮箱与授权码 ›")
                }
                if (mail.enabled) {
                    TextButton(onClick = { m.disconnectNeteaseMail(); expandedId = null }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("断开并清除凭据", color = TodayPalette.Danger.text)
                    }
                }
            }
        }

        // 11. 微信（官方 OpenClaw ClawBot）
        val wx = snap.weixin
        ConnectorRowCard(
            id = "weixin",
            title = "微信（官方 ClawBot）",
            subtitle = when {
                !wx.cloudSignedIn -> "需先登录云账号 · 支持 24×7 微信对话与远程派任务"
                !wx.connected -> "微信扫码绑定腾讯官方 ClawBot 机器人"
                wx.online && wx.llmConfigured -> "云端 24×7 在线 · AI 对话已就绪（${wx.llmModel}）"
                wx.online -> "云端 24×7 在线 · 点击同步本机模型开启 AI 对话"
                else -> "已绑定 · ${wx.botId.ifBlank { "等待云端重连" }}"
            },
            subtitleWarning = wx.connected && (!wx.online || !wx.llmConfigured),
            iconKind = ConnectorIconKind.WEIXIN,
            enabled = wx.enabled,
            expanded = expandedId == "weixin",
            onExpandToggle = { expandedId = if (expandedId == "weixin") null else "weixin" },
            onActionClick = {
                if (wx.connected) {
                    expandedId = "weixin"
                } else {
                    m.startWeixinQrLogin()
                }
            },
        ) {
            Text(
                "接入腾讯官方 OpenClaw 微信 iLink 接口（ClawBot），由云端 24×7 保持在线。绑定后在微信内支持直接 AI 对话，以及 /电脑 <需求>（派发本机任务并自动回传结果）、/存文件 <名称> <内容>（存入手机助理文件夹）、/状态。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.InkSecondary,
            )
            if (wx.lastError.isNotBlank()) {
                Text("网关提示：${wx.lastError}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Warning.text)
            }
            if (wx.recentMessages.isNotEmpty()) {
                wx.recentMessages.takeLast(4).reversed().forEach { msg ->
                    val prefix = if (msg.direction == "in") "微信来信" else "助理回复"
                    Text(
                        "· $prefix：${msg.text}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (msg.direction == "in") TodayPalette.Ink else TodayPalette.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(
                    onClick = { m.startWeixinQrLogin() },
                    enabled = !m.weixinBusy,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(if (m.weixinBusy) "处理中…" else if (wx.connected) "重新扫码绑定 ›" else "微信扫码绑定 ›")
                }
                if (wx.connected) {
                    TextButton(
                        onClick = { m.syncWeixinLlmFromLocalModel() },
                        enabled = !m.weixinBusy,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text(if (wx.llmConfigured) "更新云端 AI 模型" else "同步本机 AI 模型（开启 24×7 对话）")
                    }
                    TextButton(
                        onClick = { m.disconnectWeixin(); expandedId = null },
                        enabled = !m.weixinBusy,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text("解绑微信", color = TodayPalette.Danger.text)
                    }
                }
            }
        }

        // 12. 小米运动健康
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
            if (mi.recentDays.size > 1) {
                mi.recentDays.takeLast(4).reversed().forEach { day ->
                    val parts = listOfNotNull(
                        if (day.steps > 0) "步数 ${day.steps}" else null,
                        if (day.sleepMinutes > 0) "睡眠 ${AppUsageConnector.formatMinutes(day.sleepMinutes)}" else null,
                        if (day.heartRateBpm > 0) "心率 ${day.heartRateBpm}" else null,
                    ).joinToString(" · ")
                    Text("· ${day.date}  $parts", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (Build.VERSION.SDK_INT >= 34 && mi.healthConnectAvailable) {
                    if (!XiaomiHealthConnector.hasAllHealthConnectPermissions(context)) {
                        TextButton(onClick = onRequestHealthConnectPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                            Text(if (mi.hasHealthConnectPermission) "补全健康连接权限 ›" else "授权健康连接 ›")
                        }
                    } else {
                        TextButton(
                            onClick = { XiaomiHealthConnector.openHealthConnectSettings(context) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        ) { Text("管理健康连接 ›") }
                    }
                }
                if (!mi.hasActivityPermission) {
                    TextButton(onClick = onRequestActivityPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("开启计步 ›") }
                }
                TextButton(onClick = onOpenHealthHub, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("健康中心 ›") }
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
        ConnectorIconKind.TAOBAO -> Color(0xFFFF8833) to Color(0xFFE64A19)
        ConnectorIconKind.NETEASE_MAIL -> Color(0xFFEF473A) to Color(0xFFCB2D3E)
        ConnectorIconKind.WEIXIN -> Color(0xFF07C160) to Color(0xFF059E4E)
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
                ConnectorIconKind.TAOBAO -> {
                    // Parcel box icon
                    drawRoundRect(white, topLeft = Offset(w * 0.16f, h * 0.24f), size = Size(w * 0.68f, h * 0.60f), cornerRadius = CornerRadius(w * 0.10f), style = stroke)
                    drawLine(white, Offset(w * 0.16f, h * 0.44f), Offset(w * 0.84f, h * 0.44f), strokeWidth = stroke.width)
                    drawLine(white, Offset(w * 0.50f, h * 0.24f), Offset(w * 0.50f, h * 0.56f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
                ConnectorIconKind.NETEASE_MAIL -> {
                    // Envelope icon
                    drawRoundRect(white, topLeft = Offset(w * 0.12f, h * 0.22f), size = Size(w * 0.76f, h * 0.56f), cornerRadius = CornerRadius(w * 0.12f), style = stroke)
                    val flap = Path().apply {
                        moveTo(w * 0.16f, h * 0.28f)
                        lineTo(w * 0.50f, h * 0.54f)
                        lineTo(w * 0.84f, h * 0.28f)
                    }
                    drawPath(flap, white, style = stroke)
                }
                ConnectorIconKind.WEIXIN -> {
                    // Dual chat bubbles icon
                    drawOval(white, topLeft = Offset(w * 0.10f, h * 0.16f), size = Size(w * 0.56f, h * 0.46f), style = stroke)
                    drawCircle(white, radius = w * 0.045f, center = Offset(w * 0.29f, h * 0.37f))
                    drawCircle(white, radius = w * 0.045f, center = Offset(w * 0.46f, h * 0.37f))
                    drawOval(white, topLeft = Offset(w * 0.36f, h * 0.42f), size = Size(w * 0.54f, h * 0.42f), style = stroke)
                    drawCircle(white, radius = w * 0.04f, center = Offset(w * 0.55f, h * 0.62f))
                    drawCircle(white, radius = w * 0.04f, center = Offset(w * 0.71f, h * 0.62f))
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
    val mail = snapshot.neteaseMail
    val mi = snapshot.xiaomiHealth
    val hasUnreadMail = mail.enabled && mail.configured && mail.unreadCount > 0
    val hasCalEvents = cal.enabled && cal.hasReadPermission && cal.todayEvents.isNotEmpty()
    val hasConflicts = cal.enabled && cal.conflicts.isNotEmpty()
    val hasUsage = usage.enabled && usage.hasPermission && usage.totalMinutes > 0
    val hasLoc = loc.enabled && loc.hasPermission && loc.placeLabel.isNotBlank()
    val hasHealth = mi.enabled && mi.metrics != null
    if (!hasCalEvents && !hasConflicts && !hasUsage && !hasLoc && !hasUnreadMail && !hasHealth) return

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
                if (hasUnreadMail) add("网易邮箱未读 ${mail.unreadCount} 封")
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

/** Compact collapsible Todo-style Today-tab card for Express / Parcels (collapsed by default, state persisted). */
@Composable
internal fun TodayExpressCard(
    items: List<ExpressItem>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onTogglePicked: (String, Boolean) -> Unit,
    onOpenConnectors: () -> Unit,
) {
    if (items.isEmpty()) return
    val active = items.filter { !it.pickedUp }
    val done = items.filter { it.pickedUp }
    var showDone by remember { mutableStateOf(false) }

    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (active.isNotEmpty()) "待取快递（${active.size}）" else "快递已取完",
                    style = MaterialTheme.typography.titleSmall,
                    color = TodayPalette.Ink,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!expanded && active.isNotEmpty()) {
                    val first = active.first()
                    val preview = first.pickupCode.ifBlank { first.courier }
                    Surface(
                        color = TodayPalette.Primary.copy(alpha = 0.10f),
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            preview,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = TodayPalette.Primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    if (expanded) "收起 ▴" else "展开 ▾",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    if (active.isEmpty()) {
                        Text("暂无待取快递", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    } else {
                        active.take(8).forEach { item ->
                            ExpressTodoRow(item = item, onToggle = { onTogglePicked(item.key, true) })
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        if (done.isNotEmpty()) {
                            Text(
                                "已取（${done.size}）${if (showDone) " ▴" else " ▾"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.Muted,
                                modifier = Modifier.clickable { showDone = !showDone },
                            )
                        } else {
                            Spacer(Modifier.width(1.dp))
                        }
                        Text(
                            "管理 ›",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Primary,
                            modifier = Modifier.clickable(onClick = onOpenConnectors),
                        )
                    }
                    AnimatedVisibility(visible = showDone && done.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            done.take(8).forEach { item ->
                                ExpressTodoRow(item = item, onToggle = { onTogglePicked(item.key, false) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpressTodoRow(
    item: ExpressItem,
    onToggle: () -> Unit,
) {
    val checked = item.pickedUp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = if (checked) Color(0xFF28965A) else Color.Transparent,
            border = BorderStroke(1.5.dp, if (checked) Color(0xFF28965A) else TodayPalette.Primary.copy(alpha = 0.55f)),
            modifier = Modifier.size(19.dp),
        ) {
            if (checked) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "已取件",
                        tint = Color.White,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
        if (item.pickupCode.isNotBlank()) {
            Surface(
                color = if (checked) TodayPalette.CardSoft else TodayPalette.Primary.copy(alpha = 0.12f),
                shape = RoundedCornerShape(6.dp),
            ) {
                Text(
                    item.pickupCode,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (checked) TodayPalette.Muted else TodayPalette.Primary,
                    textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            Text(
                item.courier,
                style = MaterialTheme.typography.bodySmall,
                color = if (checked) TodayPalette.Muted else TodayPalette.Ink,
                textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Surface(
                color = TodayPalette.CardSoft,
                shape = RoundedCornerShape(6.dp),
            ) {
                Text(
                    item.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.InkSecondary,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            Text(
                "${item.courier} · ${item.summary}",
                style = MaterialTheme.typography.bodySmall,
                color = if (checked) TodayPalette.Muted else TodayPalette.Ink,
                textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            SmsConnector.formatTime(item.timestampMillis),
            style = MaterialTheme.typography.labelSmall,
            color = TodayPalette.Muted,
        )
    }
}

/** Compact collapsible Today-tab card displaying alarms & timers created via the assistant. */
@Composable
internal fun TodayAlarmsCard(
    alarms: List<SavedAlarmRecord>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onRetrigger: (SavedAlarmRecord) -> Unit,
    onRemove: (String) -> Unit,
    onOpenConnectors: () -> Unit,
) {
    if (alarms.isEmpty()) return
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggleExpanded),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "助理闹钟（${alarms.size}）",
                    style = MaterialTheme.typography.titleSmall,
                    color = TodayPalette.Ink,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!expanded) {
                    Text(
                        alarms.first().timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Primary,
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    if (expanded) "收起 ▴" else "展开 ▾",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    alarms.take(5).forEach { rec ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                rec.timeLabel,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = TodayPalette.Ink,
                            )
                            Text(
                                rec.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = TodayPalette.InkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { onRetrigger(rec) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp),
                            ) { Text("时钟", style = MaterialTheme.typography.labelSmall) }
                            TextButton(
                                onClick = { onRemove(rec.id) },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp),
                            ) { Text("×", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Muted) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Text(
                            "管理 ›",
                            style = MaterialTheme.typography.labelSmall,
                            color = TodayPalette.Primary,
                            modifier = Modifier.clickable(onClick = onOpenConnectors),
                        )
                    }
                }
            }
        }
    }
}

/** Dedicated Assistant Files Folder screen (stores assistant-generated & PC-transferred files). */
@Composable
internal fun AssistantFilesScreen(
    m: LocalViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var previewFile by remember { mutableStateOf<Pair<AssistantFileRecord, String>?>(null) }

    LaunchedEffect(Unit) {
        m.refreshAssistantFiles()
        m.syncAssistantFilesFromComputer(silentIfEmpty = true)
    }
    BackHandler(onBack = onBack)

    previewFile?.let { (rec, text) ->
        AlertDialog(
            onDismissRequest = { previewFile = null },
            title = { Text(rec.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    Text(text.ifBlank { "（空文件）" }, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    AssistantFilesManager.openWithSystemApp(context, rec)
                    previewFile = null
                }) { Text("用其他应用打开") }
            },
            dismissButton = { TextButton(onClick = { previewFile = null }) { Text("关闭") } },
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
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 资料") }
                Text("助理文件夹", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = { m.syncAssistantFilesFromComputer(silentIfEmpty = false) }, enabled = !m.syncingAssistantFiles) {
                Text(if (m.syncingAssistantFiles) "同步中…" else "从电脑同步")
            }
        }

        Surface(
            color = TodayPalette.CardSoft,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "存放助理生成及电脑端传送的文件（同时自动镜像至手机 Download/${AssistantFilesManager.PUBLIC_SUBFOLDER}，可在系统文件管理查看）。在电脑端工作台点击「↗ 传文件到手机」即可跨 5G 发送。",
                style = MaterialTheme.typography.bodySmall,
                color = TodayPalette.InkSecondary,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }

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

        if (m.assistantFiles.isEmpty()) {
            Surface(
                color = TodayPalette.CardPure,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "文件夹还是空的。可在电脑端桌面工作台点「↗ 传文件到手机」，然后点右上角「从电脑同步」。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TodayPalette.Muted,
                    modifier = Modifier.padding(18.dp),
                )
            }
        } else {
            m.assistantFiles.forEach { rec ->
                Surface(
                    color = TodayPalette.CardPure,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                    modifier = Modifier.fillMaxWidth().clickable {
                        val txt = AssistantFilesManager.readTextPreview(rec, context)
                        if (txt != null) previewFile = rec to txt
                        else if (!AssistantFilesManager.openWithSystemApp(context, rec)) {
                            m.connectorMessage = "手机上没有可打开该类型文件的应用。"
                        }
                    },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(rec.name, style = MaterialTheme.typography.titleSmall, color = TodayPalette.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sizeStr = PhoneFilesConnector.formatSize(rec.sizeBytes)
                            val timeStr = SmsConnector.formatTime(rec.lastModified)
                            Text(
                                listOf(rec.source, sizeStr, timeStr, rec.note).filter { it.isNotBlank() }.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.Muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(
                            onClick = {
                                if (!AssistantFilesManager.openWithSystemApp(context, rec)) {
                                    m.connectorMessage = "未找到可打开该文件的系统应用。"
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) { Text("打开", style = MaterialTheme.typography.labelSmall) }
                        TextButton(
                            onClick = { m.deleteAssistantFile(rec.name) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        ) { Text("删", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text) }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}
