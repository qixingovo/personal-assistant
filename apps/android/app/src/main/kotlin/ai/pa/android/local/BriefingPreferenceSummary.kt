package ai.pa.android.local

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun BriefingPreferenceSummary(version: Int, edit: () -> Unit) {
    val context = LocalContext.current
    val preferences = remember(context) { BriefingPreferences(context) }
    val values = remember(version) { listOf("morning" to preferences.load("morning"), "evening" to preferences.load("evening")) }
    Surface(color = Color.White.copy(alpha = .72f), shape = RoundedCornerShape(26.dp), modifier = Modifier.fillMaxWidth().clickable(onClick = edit)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("早晚报 · 内容偏好", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            values.forEach { (period, value) ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if(period == "morning") "早间简报" else "晚间简报", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(value.content.ifBlank { "尚未填写关注内容和呈现偏好" }, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(if(value.notificationRequested) "通知意向：${value.time.ifBlank { "时间待填写" }} · 尚未调度" else "通知意向未开启 · 尚未调度", style = MaterialTheme.typography.labelSmall)
                }
            }
            Text("自动生成与系统通知尚未接通。点击此卡或右上角编辑。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
