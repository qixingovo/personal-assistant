package ai.pa.android.local

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Only working actions and accurate capability status, not a simulated subscription screen. */
@Composable
internal fun SettingsHome(
    m: LocalViewModel,
    back: () -> Unit,
    model: () -> Unit,
    export: () -> Unit,
    previewBackup: () -> Unit,
    onRequestNotificationPermission: () -> Unit = {},
    openConnectors: () -> Unit = {},
) {
    val context = LocalContext.current
    val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    val summary = m.reminderSummary
    val sys = summary.systemStatus
    val cfg = summary.config
    var quietStart by rememberSaveable(cfg.quietHours.start) { mutableStateOf(cfg.quietHours.start) }
    var quietEnd by rememberSaveable(cfg.quietHours.end) { mutableStateOf(cfg.quietHours.end) }
    var quietError by remember { mutableStateOf<String?>(null) }

    BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
        SettingsSection("应用与更新") {
            Text("当前版本：$version", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("更新通道：photo.qixingovo.cn · HTTPS · 手动检查", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text("仅下载包名匹配且 SHA-256 校验通过的 APK；安装前仍由系统确认。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
            TextButton(onClick = m::checkAppUpdate, enabled = !m.appUpdateBusy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
                Text(if(m.appUpdateBusy && m.appUpdateRelease == null) "正在检查…" else "检查更新 ›")
            }
            if(m.appUpdateStatus.isNotBlank()) Text(m.appUpdateStatus, style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            m.appUpdateRelease?.let { release ->
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Text("新版本 ${release.versionName}（${release.versionCode}）", style = MaterialTheme.typography.titleSmall, color = TodayPalette.Primary)
                Text("安装包 ${"%.1f".format(release.size / 1024.0 / 1024.0)} MB", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                if(release.notes.isNotBlank()) Text(release.notes, style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                if(m.appUpdateBusy && m.appUpdateProgress >= 0) {
                    LinearProgressIndicator(progress = { m.appUpdateProgress.coerceIn(0, 100) / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("${m.appUpdateProgress.coerceIn(0, 100)}%", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                }
                TextButton(onClick = m::downloadAppUpdate, enabled = !m.appUpdateBusy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
                    Text(if(m.appUpdateReady) "安装更新 ›" else "下载并安装 ›")
                }
            }
        }
        SettingsSection("模型服务") {
            Text("当前模型：${m.modelName.ifBlank { "尚未配置" }}", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("使用你配置的云端服务。额度与费用以服务商账单为准，本应用暂未统计。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            TextButton(onClick = model, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("配置模型与电脑地址 ›") }
        }
        SettingsSection("连接应用（R7）") {
            Text("已开启 ${m.connectorsSnapshot.enabledCount} / 3 个连接（系统日历 · 应用使用统计 · 小米运动健康）", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("每项连接默认关闭，独立授权、独立查看读取范围，随时一键断开。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            TextButton(onClick = openConnectors, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("管理连接应用 ›") }
        }
        SettingsSection("数据与隐私") {
            TextButton(onClick = export, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("导出 Markdown 与状态备份 ZIP ›") }
            TextButton(onClick = previewBackup, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("校验并预览备份（只读） ›") }
            Text("个人资料、记忆、待办和聊天保存在手机应用存储中，可离线查看和编辑。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("调用模型时会发送当前聊天上下文，以及相关领域资料摘要；独立任务使用自己的上下文。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text("API Key 在手机通过 Android KeyStore 加密保存。备份包含活动 Markdown 与助理状态、版本清单和校验值，排除凭据、偏好及归档原文。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text(if(restoreAcceptanceEnabled(context)) "恢复验收版：预览后可确认恢复到空白应用。已有个人数据时停止。" else "本地备份支持只读校验预览；云端快照支持空白整包恢复及先留保护快照后的确认覆盖恢复。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
        }
        CloudBackupSection(m)
        SettingsSection("通知、早晚报与安静时段") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("系统通知权限", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                StatusBadge(
                    if (sys.notificationsEnabled) "已开启" else "未开启",
                    if (sys.notificationsEnabled) TodayPalette.Success else TodayPalette.Danger,
                )
            }
            if (!sys.notificationsEnabled) {
                Text("未开启通知权限时，待办到期、定时任务与早晚报均不会弹出系统提醒。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onRequestNotificationPermission, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("开启通知权限 ›") }
                    TextButton(onClick = {
                        if (!LocalReminderScheduler.openNotificationSettings(context)) m.error = "打开系统通知设置失败"
                    }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("前往系统通知设置 ›") }
                }
            } else {
                Text(
                    "当前已排程本地提醒 ${summary.scheduledCount} 条（重启或改时区后自动重排）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.InkSecondary,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("精确闹钟", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                StatusBadge(
                    if (sys.exactAlarmsAllowed) "准点触发" else "系统省电近似触发",
                    if (sys.exactAlarmsAllowed) TodayPalette.Success else TodayPalette.Warning,
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !sys.exactAlarmsAllowed) {
                TextButton(onClick = {
                    if (!LocalReminderScheduler.openExactAlarmSettings(context)) m.error = "打开精确闹钟设置失败"
                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("允许精确闹钟权限 ›") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("应用外悬浮弹窗（悬浮窗）", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                StatusBadge(
                    if (sys.overlayAllowed) "已开启" else "未开启",
                    if (sys.overlayAllowed) TodayPalette.Success else TodayPalette.Warning,
                )
            }
            if (!sys.overlayAllowed) {
                Text(
                    "开启「悬浮窗」后，即使退到桌面或在其他 App 中，待办到点也会在屏幕顶部弹出同样的提醒卡片；也可在「待办横幅渠道设置」里打开系统横幅通知。",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Warning.text,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("后台电池优化", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                StatusBadge(
                    if (sys.ignoringBatteryOptimizations) "已无限制" else "受省电策略限制",
                    if (sys.ignoringBatteryOptimizations) TodayPalette.Success else TodayPalette.Neutral,
                )
            }
            Text(
                "荣耀 / 华为 / 小米等系统默认会关闭新装应用的「横幅通知」并限制后台自启；建议同时开启上方「悬浮窗」、在「待办横幅渠道设置」里勾选横幅通知，并将电池优化设为「无限制」。",
                style = MaterialTheme.typography.labelSmall,
                color = TodayPalette.Muted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    if (!LocalReminderScheduler.openOverlaySettings(context)) m.error = "打开悬浮窗设置失败"
                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
                    Text(if (sys.overlayAllowed) "悬浮窗设置 ›" else "开启应用外悬浮弹窗 ›")
                }
                TextButton(onClick = {
                    if (!LocalReminderScheduler.openTodoChannelSettings(context)) m.error = "打开待办通知渠道设置失败"
                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("待办横幅渠道设置 ›") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { m.sendTestNotification() }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("立即测试 ›") }
                TextButton(onClick = { m.scheduleDelayedTestNotification() }, enabled = !m.busy, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("5秒后测试（切桌面） ›") }
                TextButton(onClick = {
                    if (!LocalReminderScheduler.openBatterySettings(context)) m.error = "打开电池优化设置失败"
                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("电池优化 ›") }
            }
            HorizontalDivider(color = TodayPalette.BorderSoft)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("早晚报功能总开关", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                    Text(
                        if (cfg.briefingEnabled) "已开启：按早/晚简报时间发送本地提醒" else "已关闭：不会触发任何早晚报提醒或模型调用",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                }
                Switch(checked = cfg.briefingEnabled, onCheckedChange = { m.setBriefingEnabled(it) })
            }
            if (cfg.briefingEnabled) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("早晚报到点自动调用模型", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                        Text(
                            if (cfg.briefingAutoExecute) "已开启：到点消耗模型额度生成简报" else "默认关闭：仅发本地提醒，零模型额度消耗",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (cfg.briefingAutoExecute) TodayPalette.Warning.text else TodayPalette.Muted,
                        )
                    }
                    Switch(checked = cfg.briefingAutoExecute, onCheckedChange = { m.setBriefingAutoExecute(it) })
                }
            }
            HorizontalDivider(color = TodayPalette.BorderSoft)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("安静时段（免打扰）", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                    Text(
                        "安静时段内，定时任务与早晚报自动顺延到结束时间再提醒；手动设置的待办到期提醒不受影响。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.InkSecondary,
                    )
                }
                Switch(
                    checked = cfg.quietHours.enabled,
                    onCheckedChange = { nextEnabled ->
                        quietError = null
                        m.saveReminderConfig(cfg.copy(quietHours = cfg.quietHours.copy(enabled = nextEnabled)))
                    },
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = quietStart,
                    onValueChange = { quietStart = it; quietError = null },
                    label = { Text("开始 HH:mm") },
                    singleLine = true,
                    isError = !ReminderEngine.isValidTimeHm(quietStart),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                )
                OutlinedTextField(
                    value = quietEnd,
                    onValueChange = { quietEnd = it; quietError = null },
                    label = { Text("结束 HH:mm") },
                    singleLine = true,
                    isError = !ReminderEngine.isValidTimeHm(quietEnd),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                )
            }
            quietError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
                        .onFailure { m.error = "打开系统应用设置失败，请从手机系统设置进入" }
                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) { Text("系统应用详情 ›") }
                TextButton(
                    onClick = {
                        if (!ReminderEngine.isValidTimeHm(quietStart) || !ReminderEngine.isValidTimeHm(quietEnd)) {
                            quietError = "请输入有效的 24 小时制时间（如 23:00 和 07:00）"
                        } else {
                            quietError = null
                            m.saveReminderConfig(cfg.copy(quietHours = QuietHoursConfig(cfg.quietHours.enabled, quietStart.trim(), quietEnd.trim())))
                        }
                    },
                    enabled = !m.busy,
                ) { Text("保存安静时段") }
            }
            if (m.reminderLogs.isNotEmpty()) {
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Text("最近提醒与执行记录", style = MaterialTheme.typography.labelLarge, color = TodayPalette.InkSecondary)
                m.reminderLogs.take(5).forEach { entry ->
                    Text(
                        "${entry.timestamp} · [${entry.kind}] ${entry.title} — ${entry.outcome}" +
                            if (entry.detail.isNotBlank()) "（${entry.detail.take(60)}）" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = TodayPalette.Muted,
                    )
                }
            }
        }
        SettingsSection("工具与联网权限（DeepSeek）") {
            val perms = m.toolPermissions
            Text(
                "已注册只读工具复用当前 DeepSeek 模型 API Key；网页内容仅作只读参考，绝不自动写入记忆、待办或任务。",
                style = MaterialTheme.typography.bodySmall,
                color = TodayPalette.InkSecondary,
            )
            ToolRegistry.allDefinitions().forEach { def ->
                val enabled = when (def.permission) {
                    ToolPermission.WEB_SEARCH -> perms.webSearchEnabled
                    ToolPermission.WEB_FETCH -> perms.webFetchEnabled
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("${def.title}（超时 ${def.defaultTimeoutMs / 1000}s）", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                        Text(def.description, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { m.setToolPermission(def.permission, it) },
                    )
                }
            }
            if (m.toolAuditRecords.isNotEmpty()) {
                HorizontalDivider(color = TodayPalette.BorderSoft)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("最近工具调用记录（${m.toolAuditRecords.size}）", style = MaterialTheme.typography.labelLarge, color = TodayPalette.InkSecondary)
                    TextButton(onClick = m::clearToolAuditRecords, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("清空记录")
                    }
                }
                m.toolAuditRecords.take(6).forEach { rec ->
                    val detail = when {
                        rec.error.isNotBlank() -> rec.error.take(60)
                        rec.sourcesCount > 0 -> "命中 ${rec.sourcesCount} 个来源"
                        else -> rec.inputSummary.take(40)
                    }
                    Text(
                        "${rec.fetchedAt} · ${rec.toolTitle} [${rec.status.label}] ${rec.durationMs}ms · $detail",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (rec.status == ToolExecutionStatus.SUCCESS) TodayPalette.InkSecondary else TodayPalette.Danger.text,
                    )
                }
            }
        }
        SettingsSection("能力与连接") {
            Text("已具备：云端对话、本地记忆与待办、独立与定时任务、系统提醒与安静时段、图片/PDF/DOCX 理解与填表、多账号端到端加密云备份、DeepSeek 联网检索与网页读取。", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("电脑执行端：可选配置，任务页可手动发送及读取结果；连接状态以实际请求结果为准。手机不执行 Shell。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
            Text("系统日历、手机应用使用统计、微信/OpenClaw 通道与语音：按后续阶段 R6～R8 逐步接入。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
        }
        SettingsSection("关于个人助理") {
            Text("版本 $version · 手机本地优先", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
            Text("电脑可选，模型可在云端运行。当前为测试版本，功能状态以实际页面说明为准。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
        }
        Spacer(Modifier.height(12.dp))
    }
    if(m.appUpdatePermissionNeeded) AlertDialog(
        onDismissRequest = m::clearAppUpdatePermissionRequest,
        title = { Text("允许应用内安装更新") },
        text = { Text("首次更新需要系统授权“安装未知应用”。授权后返回本页，再次点击“下载并安装”；下载、哈希校验和系统安装确认仍会执行。") },
        confirmButton = {
            TextButton(onClick = {
                m.clearAppUpdatePermissionRequest()
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                runCatching { context.startActivity(intent) }.onFailure { m.error = "无法打开安装权限设置，请在系统应用设置中手动允许" }
            }) { Text("去授权") }
        },
        dismissButton = { TextButton(onClick = m::clearAppUpdatePermissionRequest) { Text("取消") } },
    )
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
            content()
        }
    }
}
