package ai.pa.android.local

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Compact, action-first Settings screen: working controls up front, diagnostics collapsed. */
@Composable
internal fun SettingsHome(
    m: LocalViewModel,
    back: () -> Unit,
    model: () -> Unit,
    export: () -> Unit,
    previewBackup: () -> Unit,
    onRequestNotificationPermission: () -> Unit = {},
    openConnectors: () -> Unit = {},
    openAgentProfile: () -> Unit = {},
    openSkills: () -> Unit = {},
    openMcp: () -> Unit = {},
    openHealthHub: () -> Unit = {},
    openAccessibility: () -> Unit = {},
    openApiUsage: () -> Unit = {},
    openTimetable: () -> Unit = {},
) {
    val context = LocalContext.current
    val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    val apiUsageVersion by ApiUsageBus.version.collectAsState()
    val apiUsageSubtitle = remember(apiUsageVersion) { ApiUsageStore(context).compactSettingsSubtitle() }
    val timetableVersion by TimetableBus.version.collectAsState()
    val timetableSubtitle = remember(timetableVersion) { TimetableStore(context).compactSubtitle() }
    val summary = m.reminderSummary
    val sys = summary.systemStatus
    val cfg = summary.config
    var quietStart by rememberSaveable(cfg.quietHours.start) { mutableStateOf(cfg.quietHours.start) }
    var quietEnd by rememberSaveable(cfg.quietHours.end) { mutableStateOf(cfg.quietHours.end) }
    var quietError by remember { mutableStateOf<String?>(null) }
    var showReminderAdvanced by rememberSaveable { mutableStateOf(false) }
    var showAuditLogs by rememberSaveable { mutableStateOf(false) }

    BackHandler(onBack = back)
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
            Text("设置", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 6.dp))
        }

        m.reminderMessage?.let { msg ->
            Surface(
                color = TodayPalette.Success.container,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, TodayPalette.Success.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TodayPalette.Success.text)
                    TextButton(onClick = { m.reminderMessage = null }) { Text("知道了") }
                }
            }
        }

        // 1. Core entries: Model + Phone Connectors
        SettingsSection("核心配置") {
            SettingsActionRow(
                title = "模型与电脑连接",
                subtitle = m.modelName.ifBlank { "尚未配置 API Key" },
                onClick = model,
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)
            SettingsActionRow(
                title = "API 用量与余额",
                subtitle = apiUsageSubtitle,
                onClick = openApiUsage,
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)
            SettingsActionRow(
                title = "连接应用",
                subtitle = "已开启 ${m.connectorsSnapshot.enabledCount} / ${PhoneConnectorsSnapshot.TOTAL_CONNECTORS}（闹钟 · 日历 · 淘宝快递 · 短信等）",
                onClick = openConnectors,
            )
        }

        // 1.5 Extensions & Personalization (0.13.0 Today feature pack)
        SettingsSection("扩展与个性化") {
            val enabledSkillsCount = m.skills.count { it.enabled }
            val enabledMcpCount = m.mcpServers.count { it.enabled }
            SettingsActionRow(
                title = "技能中心",
                subtitle = "已启用 $enabledSkillsCount / ${m.skills.size} 项（内置技能 · 自定义 · GitHub 导入）",
                onClick = openSkills,
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)
            SettingsActionRow(
                title = "远程 MCP 服务器",
                subtitle = if (enabledMcpCount > 0) "已启用 $enabledMcpCount 个远程工具端点" else "接入外部 Streamable HTTP MCP 工具",
                onClick = openMcp,
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)
            SettingsActionRow(
                title = "健康中心与趋势报告",
                subtitle = "7日步数趋势图 · 手动健康笔记 · AI 周报",
                onClick = openHealthHub,
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)
            SettingsActionRow(
                title = "无障碍屏幕感知与悬浮窗操控",
                subtitle = "默认关闭 · 悬浮窗直连助理控制手机操作",
                onClick = openAccessibility,
            )
            HorizontalDivider(color = TodayPalette.BorderSoft)
            SettingsActionRow(
                title = "课程表与桌面组件",
                subtitle = timetableSubtitle,
                onClick = openTimetable,
            )
        }

        // 2. Account & Cloud Backup
        CloudBackupSection(m)

        // 3. Reminders, Briefing & Quiet Hours (diagnostics collapsed)
        SettingsSection("提醒与早晚报") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("系统通知", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                if (sys.notificationsEnabled) {
                    StatusBadge("已开启 · ${summary.scheduledCount} 条排程", TodayPalette.Success)
                } else {
                    TextButton(onClick = onRequestNotificationPermission, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("去开启 ›", color = TodayPalette.Danger.text)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("早晚报提醒", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                Switch(checked = cfg.briefingEnabled, onCheckedChange = { m.setBriefingEnabled(it) })
            }
            if (cfg.briefingEnabled) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("早晚报自动调用模型", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    Switch(checked = cfg.briefingAutoExecute, onCheckedChange = { m.setBriefingAutoExecute(it) })
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("安静时段", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                Switch(
                    checked = cfg.quietHours.enabled,
                    onCheckedChange = { nextEnabled ->
                        quietError = null
                        m.saveReminderConfig(cfg.copy(quietHours = cfg.quietHours.copy(enabled = nextEnabled)))
                    },
                )
            }
            if (cfg.quietHours.enabled) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = quietStart,
                        onValueChange = { quietStart = it; quietError = null },
                        label = { Text("开始") },
                        singleLine = true,
                        isError = !ReminderEngine.isValidTimeHm(quietStart),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    )
                    OutlinedTextField(
                        value = quietEnd,
                        onValueChange = { quietEnd = it; quietError = null },
                        label = { Text("结束") },
                        singleLine = true,
                        isError = !ReminderEngine.isValidTimeHm(quietEnd),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    )
                    TextButton(
                        onClick = {
                            if (!ReminderEngine.isValidTimeHm(quietStart) || !ReminderEngine.isValidTimeHm(quietEnd)) {
                                quietError = "请输入 24 小时制时间（如 23:00）"
                            } else {
                                quietError = null
                                m.saveReminderConfig(cfg.copy(quietHours = QuietHoursConfig(true, quietStart.trim(), quietEnd.trim())))
                            }
                        },
                        enabled = !m.busy,
                    ) { Text("保存") }
                }
                quietError?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text) }
            }

            HorizontalDivider(color = TodayPalette.BorderSoft)
            Row(
                Modifier.fillMaxWidth().clickable { showReminderAdvanced = !showReminderAdvanced }.padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("悬浮窗、权限与测试", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted)
                Text(if (showReminderAdvanced) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary)
            }
            if (showReminderAdvanced) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("精确闹钟", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    StatusBadge(if (sys.exactAlarmsAllowed) "已开启" else "受限", if (sys.exactAlarmsAllowed) TodayPalette.Success else TodayPalette.Warning)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("悬浮弹窗", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    StatusBadge(if (sys.overlayAllowed) "已开启" else "未开启", if (sys.overlayAllowed) TodayPalette.Success else TodayPalette.Warning)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("电池无限制", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                    StatusBadge(if (sys.ignoringBatteryOptimizations) "已无限制" else "省电限制", if (sys.ignoringBatteryOptimizations) TodayPalette.Success else TodayPalette.Neutral)
                }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !sys.exactAlarmsAllowed) {
                        TextButton(onClick = { LocalReminderScheduler.openExactAlarmSettings(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("精确闹钟") }
                    }
                    TextButton(onClick = { LocalReminderScheduler.openOverlaySettings(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("悬浮窗") }
                    TextButton(onClick = { LocalReminderScheduler.openTodoChannelSettings(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("横幅渠道") }
                    TextButton(onClick = { LocalReminderScheduler.openBatterySettings(context) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("电池优化") }
                    TextButton(onClick = { m.sendTestNotification() }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("测试通知") }
                    TextButton(onClick = { m.scheduleDelayedTestNotification() }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("5秒测试") }
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
                    }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("应用详情") }
                }
                if (m.reminderLogs.isNotEmpty()) {
                    m.reminderLogs.take(4).forEach { entry ->
                        Text("${entry.timestamp} · ${entry.title}（${entry.outcome}）", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                }
            }
        }

        // 4. Web tools (Firecrawl) & Audit log (collapsed)
        SettingsSection("联网与审计") {
            val perms = m.toolPermissions
            var showFirecrawlCfg by rememberSaveable { mutableStateOf(false) }
            var fcBaseUrl by rememberSaveable(perms.firecrawl.baseUrl) { mutableStateOf(perms.firecrawl.baseUrl) }
            var fcKey by remember { mutableStateOf("") }
            var fcClearKey by remember { mutableStateOf(false) }
            var fcFallback by rememberSaveable(perms.firecrawl.fallbackDeepSeek) { mutableStateOf(perms.firecrawl.fallbackDeepSeek) }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("网页检索（Firecrawl）", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                Switch(checked = perms.webSearchEnabled, onCheckedChange = { m.setToolPermission(ToolPermission.WEB_SEARCH, it) })
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("网页读取（Firecrawl）", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                Switch(checked = perms.webFetchEnabled, onCheckedChange = { m.setToolPermission(ToolPermission.WEB_FETCH, it) })
            }
            HorizontalDivider(color = TodayPalette.BorderSoft)
            Row(
                Modifier.fillMaxWidth().clickable { showFirecrawlCfg = !showFirecrawlCfg }.padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Firecrawl 搜索配置", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink)
                    Text(
                        if (perms.firecrawl.hasKey) "已加密保存 API Key · ${perms.firecrawl.baseUrl}" else "未填 Key（可填 Key 或自建地址）",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                }
                Text(if (showFirecrawlCfg) "收起" else "配置", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary)
            }
            if (showFirecrawlCfg) {
                OutlinedTextField(
                    value = fcBaseUrl,
                    onValueChange = { fcBaseUrl = it },
                    label = { Text("Firecrawl API 地址") },
                    placeholder = { Text("https://api.firecrawl.dev") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = fcKey,
                    onValueChange = { fcKey = it },
                    label = { Text("Firecrawl API Key") },
                    placeholder = { Text(if (perms.firecrawl.hasKey) "留空保留已加密凭据" else "fc-...（自建无鉴权可留空）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = fcClearKey, onCheckedChange = { fcClearKey = it })
                    Text("清除已保存的 Firecrawl Key", style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = fcFallback, onCheckedChange = { fcFallback = it })
                    Text("未配 Firecrawl Key 时自动回退 DeepSeek 联网", style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            m.saveFirecrawlSettings(fcBaseUrl, fcKey, fcClearKey, fcFallback)
                            fcKey = ""
                            fcClearKey = false
                        },
                        enabled = !m.busy && !m.firecrawlTesting,
                        shape = RoundedCornerShape(100.dp),
                    ) {
                        Text("保存配置")
                    }
                    OutlinedButton(
                        onClick = {
                            m.testFirecrawlSettings(fcBaseUrl, fcKey, fcClearKey, fcFallback)
                            if (fcKey.isNotBlank() || fcClearKey) {
                                fcKey = ""
                                fcClearKey = false
                            }
                        },
                        enabled = !m.busy && !m.firecrawlTesting,
                        shape = RoundedCornerShape(100.dp),
                    ) {
                        Text(if (m.firecrawlTesting) "测试中…" else "测试连接")
                    }
                }
            }
            if (m.firecrawlTestStatus.isNotBlank()) {
                Text(
                    m.firecrawlTestStatus,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        m.firecrawlTestStatus.startsWith("❌") -> TodayPalette.Danger.text
                        m.firecrawlTestStatus.startsWith("✅") -> TodayPalette.Primary
                        else -> TodayPalette.Muted
                    },
                )
            }
            if (m.toolAuditRecords.isNotEmpty()) {
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(
                    Modifier.fillMaxWidth().clickable { showAuditLogs = !showAuditLogs }.padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("工具与边界审计记录（${m.toolAuditRecords.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Muted)
                    Text(if (showAuditLogs) "收起" else "展开", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary)
                }
                if (showAuditLogs) {
                    m.toolAuditRecords.take(6).forEach { rec ->
                        val detail = rec.error.ifBlank { if (rec.sourcesCount > 0) "命中 ${rec.sourcesCount} 来源" else rec.inputSummary.take(48) }
                        Text(
                            "${rec.toolTitle} [${rec.status.label}] · $detail",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (rec.status == ToolExecutionStatus.SUCCESS) TodayPalette.InkSecondary else TodayPalette.Danger.text,
                        )
                    }
                    TextButton(onClick = m::clearToolAuditRecords, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                        Text("清空记录", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        // 5. Local Backup & Version Update
        SettingsSection("备份与更新") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = export, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("导出本地备份 ›") }
                TextButton(onClick = previewBackup, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("校验备份 ›") }
            }
            HorizontalDivider(color = TodayPalette.BorderSoft)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("版本 $version", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                TextButton(onClick = m::checkAppUpdate, enabled = !m.appUpdateBusy, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                    Text(if (m.appUpdateBusy && m.appUpdateRelease == null) "检查中…" else "检查更新 ›")
                }
            }
            if (m.appUpdateStatus.isNotBlank()) {
                Text(m.appUpdateStatus, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
            }
            m.appUpdateRelease?.let { release ->
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Text("新版本 ${release.versionName}（${"%.1f".format(release.size / 1024.0 / 1024.0)} MB）", style = MaterialTheme.typography.titleSmall, color = TodayPalette.Primary)
                if (release.notes.isNotBlank()) Text(release.notes, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                if (m.appUpdateBusy && m.appUpdateProgress >= 0) {
                    LinearProgressIndicator(progress = { m.appUpdateProgress.coerceIn(0, 100) / 100f }, modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = m::downloadAppUpdate, enabled = !m.appUpdateBusy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
                    Text(if (m.appUpdateReady) "立即安装 ›" else "下载并安装 ›")
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }

    if (m.appUpdatePermissionNeeded) AlertDialog(
        onDismissRequest = m::clearAppUpdatePermissionRequest,
        title = { Text("允许安装更新") },
        text = { Text("首次应用内更新需开启「安装未知应用」权限，开启后返回再点安装即可。") },
        confirmButton = {
            TextButton(onClick = {
                m.clearAppUpdatePermissionRequest()
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                runCatching { context.startActivity(intent) }.onFailure { m.error = "无法打开安装权限设置" }
            }) { Text("去开启") }
        },
        dismissButton = { TextButton(onClick = m::clearAppUpdatePermissionRequest) { Text("取消") } },
    )
}

@Composable
private fun SettingsActionRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        }
        Text("›", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Muted)
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = TodayPalette.Primary)
            content()
        }
    }
}
