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
internal fun BriefingPreferenceSummary(version: Int, edit: () -> Unit) {
    val context = LocalContext.current
    val preferences = remember(context) { BriefingPreferences(context) }
    val values = remember(version) { listOf("morning" to preferences.load("morning"), "evening" to preferences.load("evening")) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val configuredCount = values.count { it.second.content.isNotBlank() || it.second.notificationRequested }

    Surface(
        color = TodayPalette.CardPure.copy(alpha = 0.94f),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("早晚报 · 内容偏好", style = MaterialTheme.typography.titleMedium, color = TodayPalette.Ink)
                    if (!expanded) {
                        Text(
                            if (configuredCount > 0) "已填写 $configuredCount 项偏好 · 点击展开阅读" else "尚未填写 · 点击展开或编辑",
                            style = MaterialTheme.typography.bodySmall,
                            color = TodayPalette.Muted,
                        )
                    }
                }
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
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    values.forEach { (period, value) ->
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
                                    if (value.notificationRequested) "通知意向：${value.time.ifBlank { "时间待填写" }} · 尚未调度" else "通知意向未开启 · 尚未调度",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.Muted,
                                )
                            }
                        }
                    }
                    Text("自动生成与系统通知尚未接通。点右上角「编辑」修改偏好。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                }
            }
        }
    }
}
