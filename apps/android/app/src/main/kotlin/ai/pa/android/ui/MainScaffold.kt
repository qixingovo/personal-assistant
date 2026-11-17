package ai.pa.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.R
import ai.pa.android.data.PaClient
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaText

// 原版 ul9.java 的默认枚举顺序；lx.java 提供标签、资源名与尺寸。
enum class PaTab(val label: String, val icon: Int?) {
    Chat("聊天", R.drawable.ic_appica_message_circle),
    Today("今天", R.drawable.ic_appica_calendar_event),
    Tasks("任务", R.drawable.ic_appica_list_details),
    Memory("记忆", R.drawable.ic_appica_sparkles),
    Profile("Spark", null),
}

@Composable
fun MainScaffold(client: PaClient) {
    var tab by rememberSaveable { mutableStateOf(PaTab.Today) }
    // 背景由根节点统一绘制；登录后原版背景仍待实机核对。
    Column(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
            Text("你好", fontSize = PaText.Greeting, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
            Text(tab.label, fontSize = 13.sp, color = PaColors.Muted)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                PaTab.Today -> TodayScreen(client)
                PaTab.Chat -> ChatScreen(client)
                PaTab.Tasks -> TasksScreen(client)
                PaTab.Memory -> MemoryScreen(client)
                PaTab.Profile -> ProfileScreen()
            }
        }
        BottomNav(tab) { tab = it }
    }
}

@Composable
private fun BottomNav(current: PaTab, onSelect: (PaTab) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PaTab.entries.forEach { tab ->
            val active = current == tab
            // lx.a/b: 黑色的 80% / 40% 透明度，非暖灰替代色。
            val tint = Color.Black.copy(alpha = if (active) 0.8f else 0.4f)
            Column(
                modifier = Modifier.weight(1f)
                    .selectable(active, role = Role.Tab, onClick = { onSelect(tab) })
                    .padding(top = 6.dp, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(Modifier.size(width = 64.dp, height = 32.dp), contentAlignment = Alignment.Center) {
                    if (tab.icon != null) {
                        Icon(painterResource(tab.icon), contentDescription = null, tint = tint, modifier = Modifier.size(28.dp))
                    } else {
                        // 原版使用助理头像；PA 无该账号头像，以本地字母头像占位。
                        Box(Modifier.size(24.dp).background(Color.White.copy(alpha = 0.8f), CircleShape), contentAlignment = Alignment.Center) {
                            Text("PA", fontSize = 9.sp, fontWeight = FontWeight.Medium, color = tint)
                        }
                    }
                }
                Text(tab.label, fontSize = 12.sp, lineHeight = 16.sp, color = tint)
            }
        }
    }
}
