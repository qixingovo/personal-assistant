package ai.pa.android.local

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun BriefingPreferenceSummary(
    version: Int,
    edit: () -> Unit,
    summary: ReminderSyncSummary = ReminderSyncSummary(),
    onToggleEnabled: (Boolean) -> Unit = {},
    onToggleAutoExecute: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val preferences = remember(context) { BriefingPreferences(context) }
    val values = remember(version) { listOf("morning" to preferences.load("morning"), "evening" to preferences.load("evening")) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val enabled = summary.config.briefingEnabled
    val autoExecute = summary.config.briefingAutoExecute
    val configuredCount = values.count { it.second.content.isNotBlank() || it.second.notificationRequested }
    val scheduledBriefings = listOf("morning", "evening").count { summary.scheduledPlans.containsKey("${ReminderKind.BRIEFING.name}:$it") }

    Surface(
        color = TodayPalette.CardPure.copy(alpha = 0.94f),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "早晚报 · 内容偏好",
                    style = MaterialTheme.typography.titleMedium,
                    color = TodayPalette.Ink,
                    modifier = Modifier.weight(1f),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        if (expanded) "收起 ⌃" else "展开 ⌄",
                        style = MaterialTheme.typography.labelLarge,
                        color = TodayPalette.InkSecondary,
                    )
                    TextButton(
                        onClick = edit,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("编辑", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Primary)
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusBadge(
                    if (enabled) "已开启" else "已关闭",
                    if (enabled) TodayPalette.Success else TodayPalette.Neutral,
                )
                val subtitle = when {
                    !enabled -> if (expanded) "早晚报总开关已关闭" else "点击展开可开启"
                    scheduledBriefings > 0 -> if (expanded) "已排程 $scheduledBriefings 个时段" else "已排程 $scheduledBriefings 个时段 · 点击展开阅读"
                    !summary.systemStatus.notificationsEnabled -> "系统通知权限未开启"
                    configuredCount > 0 -> if (expanded) "已填写 $configuredCount 项偏好" else "已填写 $configuredCount 项偏好 · 点击展开阅读"
                    else -> "时间待填写 · 点编辑设置"
                }
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = TodayPalette.Muted,
                    modifier = Modifier.weight(1f),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        color = TodayPalette.CardSoft,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("开启早晚报功能", style = MaterialTheme.typography.labelLarge, color = TodayPalette.Ink, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (enabled) "已开启；关闭后不触发任何早晚报提醒或模型调用。" else "当前已关闭；需要时打开即可按设定时间提醒。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.Muted,
                                    )
                                }
                                Switch(checked = enabled, onCheckedChange = onToggleEnabled)
                            }
                            if (enabled) {
                                HorizontalDivider(color = TodayPalette.BorderSoft)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("到点自动调用模型生成简报", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink)
                                        Text(
                                            if (autoExecute) "已开启：到点自动消耗模型额度生成并保存到任务页。" else "默认关闭：仅发本地提醒，零模型额度消耗。",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (autoExecute) TodayPalette.Warning.text else TodayPalette.Muted,
                                        )
                                    }
                                    Switch(checked = autoExecute, onCheckedChange = onToggleAutoExecute)
                                }
                            }
                        }
                    }
                    values.forEach { (period, value) ->
                        val key = "${ReminderKind.BRIEFING.name}:$period"
                        val plan = summary.scheduledPlans[key]
                        val candidate = summary.candidatePlans[key]
                        val reason = summary.unscheduledReasons[key]
                        val statusLine = when {
                            !enabled -> "早晚报总开关已关闭 · 不会触发提醒"
                            plan != null -> "已排程本地提醒：${plan.triggerLabel}"
                            candidate != null && !summary.systemStatus.notificationsEnabled -> "计划 ${candidate.triggerLabel} · 系统通知权限未开启"
                            !value.notificationRequested -> "该时段提醒未勾选"
                            value.time.isBlank() -> "时间待填写（点右上角「编辑」填 HH:mm）"
                            else -> reason ?: "暂未排程"
                        }
                        Surface(
                            color = TodayPalette.CardSoft,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    if (period == "morning") "早间简报" else "晚间简报",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TodayPalette.Primary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    value.content.ifBlank { "尚未填写关注内容和呈现偏好" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (value.content.isBlank()) TodayPalette.InkSecondary else TodayPalette.Ink,
                                )
                                Text(
                                    statusLine,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (plan != null) TodayPalette.Success.text else TodayPalette.Muted,
                                )
                            }
                        }
                    }
                    Text(
                        "点右上角「编辑」修改早晚报内容偏好与时间；安静时段可在「设置 → 通知与提醒」配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = TodayPalette.Muted,
                    )
                }
            }
        }
    }
}
