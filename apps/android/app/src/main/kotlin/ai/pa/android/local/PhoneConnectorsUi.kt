package ai.pa.android.local

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ConnectorsHubScreen(
    m: LocalViewModel,
    back: () -> Unit,
    onRequestCalendarPermission: (Boolean) -> Unit,
    onRequestActivityPermission: () -> Unit,
    onRequestHealthConnectPermission: () -> Unit,
    onImportXiaomiHealthFile: () -> Unit,
) {
    val context = LocalContext.current
    val snap = m.connectorsSnapshot
    var showWriteDialog by remember { mutableStateOf(false) }
    var writeTitle by remember { mutableStateOf("") }
    var writeMinutesLater by remember { mutableStateOf("60") }

    LaunchedEffect(Unit) { m.refreshConnectors() }
    BackHandler(onBack = back)

    if (showWriteDialog) {
        AlertDialog(
            onDismissRequest = { showWriteDialog = false },
            title = { Text("确认写入系统日历") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将写入你的手机默认可写日历账户，仅在你点确认后执行。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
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
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("连接应用", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = { m.refreshConnectors() }, enabled = !m.busy) { Text("刷新") }
        }

        Surface(
            color = TodayPalette.CardSoft,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "已开启 ${snap.enabledCount} / 3 个连接 · 所有连接默认关闭、仅本机按需读取；随时可单项关闭并立即停止采集。",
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

        // 1. System Calendar Card
        val cal = snap.calendar
        ConnectorCard(
            title = "1. 系统日历",
            badgeText = when {
                !cal.enabled -> "未开启"
                !cal.hasReadPermission -> "待授权"
                else -> "已连接 · ${cal.accountCount} 个账户"
            },
            badgeTone = when {
                !cal.enabled -> TodayPalette.Neutral
                !cal.hasReadPermission -> TodayPalette.Warning
                else -> TodayPalette.Success
            },
            scopeText = "读取范围：今日及未来 7 天日程（支持重复事件与时区），用于「今日」合并展示与待办冲突提醒。",
            enabled = cal.enabled,
            onToggle = { on ->
                m.setCalendarConnector(on)
                if (on && !cal.hasReadPermission) onRequestCalendarPermission(false)
            },
        ) {
            if (cal.enabled) {
                if (!cal.hasReadPermission) {
                    TextButton(onClick = { onRequestCalendarPermission(false) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("授予系统日历读取权限 ›")
                    }
                } else {
                    Text(
                        "今日日程 ${cal.todayEvents.size} 条 · 未来 7 天共 ${cal.upcomingEvents.size} 条" +
                            if (cal.conflicts.isNotEmpty()) " · 发现 ${cal.conflicts.size} 处时间冲突" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Ink,
                    )
                    cal.todayEvents.take(4).forEach { ev ->
                        Text(
                            "· ${ev.timeLabel()}  ${ev.title}",
                            style = MaterialTheme.typography.labelMedium,
                            color = TodayPalette.InkSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    cal.conflicts.take(2).forEach { c ->
                        Text("⚠ ${c.reason}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Warning.text)
                    }
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("允许经确认写入系统日历", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                            Text("默认只读；开启后也只在你点确认时写入", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                        }
                        Switch(
                            checked = cal.writeEnabled,
                            onCheckedChange = { allow ->
                                m.setCalendarConnector(true, writeEnabled = allow)
                                if (allow && !cal.hasWritePermission) onRequestCalendarPermission(true)
                            },
                        )
                    }
                    if (cal.writeEnabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!cal.hasWritePermission) {
                                TextButton(onClick = { onRequestCalendarPermission(true) }) { Text("授予写入权限 ›") }
                            } else {
                                TextButton(onClick = { showWriteDialog = true }) { Text("＋ 写入日程到系统日历") }
                            }
                        }
                    }
                }
                if (cal.error.isNotBlank()) Text(cal.error, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text)
            }
        }

        // 2. App Usage Stats Card
        val usage = snap.usage
        ConnectorCard(
            title = "2. 手机应用使用统计",
            badgeText = when {
                !usage.enabled -> "未开启"
                !usage.hasPermission -> "待授权"
                else -> "已连接"
            },
            badgeTone = when {
                !usage.enabled -> TodayPalette.Neutral
                !usage.hasPermission -> TodayPalette.Warning
                else -> TodayPalette.Success
            },
            scopeText = "读取范围：仅在手机本地汇总今日各 App 前台使用时长，不默认上传使用明细。",
            enabled = usage.enabled,
            onToggle = { on ->
                m.setUsageStatsConnector(on)
                if (on && !usage.hasPermission) AppUsageConnector.openUsageSettings(context)
            },
        ) {
            if (usage.enabled) {
                if (!usage.hasPermission) {
                    TextButton(onClick = { AppUsageConnector.openUsageSettings(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("前往系统设置开启「使用情况访问权限」 ›")
                    }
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
            }
        }

        // 3. Xiaomi Health / Mi Fitness Card
        val mi = snap.xiaomiHealth
        ConnectorCard(
            title = "3. 小米运动健康",
            badgeText = when {
                !mi.enabled -> "未开启"
                mi.metrics != null -> "已读到数据"
                mi.miHealthInstalled -> "已检测到 App"
                else -> "本地模式"
            },
            badgeTone = when {
                !mi.enabled -> TodayPalette.Neutral
                mi.metrics != null -> TodayPalette.Success
                else -> TodayPalette.Warning
            },
            scopeText = "读取范围：今日步数、睡眠时长、心率与运动消耗。支持 Android 健康连接自动同步、本机计步传感器，以及小米健康导出文件（CSV/JSON）导入。",
            enabled = mi.enabled,
            onToggle = { on -> m.setXiaomiHealthConnector(on) },
        ) {
            if (mi.enabled) {
                val metrics = mi.metrics
                if (metrics != null) {
                    val summary = listOfNotNull(
                        if (metrics.steps > 0) "步数 ${metrics.steps} 步" else null,
                        if (metrics.sleepMinutes > 0) "睡眠 ${AppUsageConnector.formatMinutes(metrics.sleepMinutes)}" else null,
                        if (metrics.heartRateBpm > 0) "心率 ${metrics.heartRateBpm} bpm" else null,
                        if (metrics.activeCalories > 0) "热量 ${metrics.activeCalories} kcal" else null,
                    ).joinToString(" · ")
                    Text("${metrics.date}：$summary", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Primary)
                }
                if (mi.note.isNotBlank()) {
                    Text(mi.note, style = MaterialTheme.typography.labelSmall, color = TodayPalette.InkSecondary)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (Build.VERSION.SDK_INT >= 34 && mi.healthConnectAvailable && !mi.hasHealthConnectPermission) {
                        TextButton(onClick = onRequestHealthConnectPermission, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text("授权健康连接 ›")
                        }
                    } else if (mi.healthConnectAvailable) {
                        TextButton(onClick = { XiaomiHealthConnector.openHealthConnectSettings(context) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text("健康连接设置")
                        }
                    }
                    if (!mi.hasActivityPermission) {
                        TextButton(onClick = onRequestActivityPermission, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text("开启本机计步 ›")
                        }
                    }
                    if (mi.miHealthInstalled) {
                        TextButton(onClick = { XiaomiHealthConnector.openXiaomiHealthApp(context) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                            Text("打开小米健康")
                        }
                    }
                    TextButton(onClick = onImportXiaomiHealthFile, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("导入导出数据 (CSV/JSON)")
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectorCard(
    title: String,
    badgeText: String,
    badgeTone: StatusTone,
    scopeText: String,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, if (enabled) TodayPalette.Primary.copy(alpha = 0.28f) else TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                    StatusBadge(badgeText, badgeTone)
                }
                Switch(checked = enabled, onCheckedChange = onToggle)
            }
            Text(scopeText, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
            body()
        }
    }
}

/** Compact Today-tab card surfacing connected calendar events, conflicts, app usage & Xiaomi Health signals. */
@Composable
internal fun TodayConnectorsCard(
    snapshot: PhoneConnectorsSnapshot,
    onOpenConnectors: () -> Unit,
) {
    if (snapshot.enabledCount == 0) return
    val cal = snapshot.calendar
    val usage = snapshot.usage
    val mi = snapshot.xiaomiHealth
    val hasCalEvents = cal.enabled && cal.hasReadPermission && cal.todayEvents.isNotEmpty()
    val hasConflicts = cal.enabled && cal.conflicts.isNotEmpty()
    val hasUsage = usage.enabled && usage.hasPermission && usage.totalMinutes > 0
    val hasHealth = mi.enabled && mi.metrics != null
    if (!hasCalEvents && !hasConflicts && !hasUsage && !hasHealth) return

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
