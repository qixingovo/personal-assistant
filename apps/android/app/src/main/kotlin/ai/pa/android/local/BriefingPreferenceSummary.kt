package ai.pa.android.local

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Persists Today-tab section expand/collapse states across launches. */
internal class TodayFoldPrefs(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isExpanded(key: String, defaultExpanded: Boolean): Boolean =
        prefs.getBoolean(key, defaultExpanded)

    fun setExpanded(key: String, expanded: Boolean) {
        prefs.edit().putBoolean(key, expanded).apply()
    }

    companion object {
        private const val PREFS_NAME = "today_fold_prefs_v1"
        const val KEY_EXPRESS = "express_expanded"
        const val KEY_BRIEFING = "briefing_expanded"
        const val KEY_TODOS = "todos_expanded"
        const val KEY_ALARMS = "alarms_expanded"
        const val KEY_WIDGETS = "widgets_expanded"
        const val KEY_INTERACTIVE_CARDS = "interactive_cards_expanded"
        const val KEY_DONE_TODOS = "done_todos_expanded"
    }
}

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
    val foldPrefs = remember(context) { TodayFoldPrefs(context) }
    val values = remember(version) { listOf("morning" to preferences.load("morning"), "evening" to preferences.load("evening")) }
    var expanded by remember(foldPrefs) { mutableStateOf(foldPrefs.isExpanded(TodayFoldPrefs.KEY_BRIEFING, defaultExpanded = false)) }
    val enabled = summary.config.briefingEnabled
    val autoExecute = summary.config.briefingAutoExecute
    val scheduledBriefings = listOf("morning", "evening").count { summary.scheduledPlans.containsKey("${ReminderKind.BRIEFING.name}:$it") }

    val statusText = when {
        !enabled -> "已关闭"
        scheduledBriefings > 0 -> "已开启 · ${scheduledBriefings}时段"
        !summary.systemStatus.notificationsEnabled -> "通知未开"
        else -> "已开启"
    }

    Surface(
        color = TodayPalette.CardPure.copy(alpha = 0.94f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth().clickable {
            expanded = !expanded
            foldPrefs.setExpanded(TodayFoldPrefs.KEY_BRIEFING, expanded)
        },
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "早晚报",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = TodayPalette.Ink,
                )
                Text(
                    statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (enabled) TodayPalette.Success.text else TodayPalette.Muted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (expanded) "收起 ▴" else "展开 ▾",
                    style = MaterialTheme.typography.labelSmall,
                    color = TodayPalette.Muted,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("开启早晚报", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                        Switch(checked = enabled, onCheckedChange = onToggleEnabled)
                    }
                    if (enabled) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("到点自动生成简报", style = MaterialTheme.typography.bodySmall, color = TodayPalette.InkSecondary)
                            Switch(checked = autoExecute, onCheckedChange = onToggleAutoExecute)
                        }
                    }
                    values.forEach { (period, value) ->
                        val label = if (period == "morning") "早报" else "晚报"
                        val timePart = value.time.ifBlank { "未设时间" }
                        val topicPart = value.content.ifBlank { "未填偏好" }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary, fontWeight = FontWeight.Medium)
                            Text(timePart, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                            Text(
                                topicPart,
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.InkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(
                            onClick = edit,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(30.dp),
                        ) {
                            Text("编辑偏好与时间 ›", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary)
                        }
                    }
                }
            }
        }
    }
}
