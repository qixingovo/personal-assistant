package ai.pa.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.data.PaClient
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaDimens
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** 当前后端只提供计划卡，此页明确展示计划，不冒充原版任务数据。 */
@Composable
fun TasksScreen(client: PaClient) {
    var steps by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(client) {
        try {
            val latestPlan = client.fetchTodayBatches().flatMap { it.cards }
                .firstOrNull { it.widgetId == "plan.steps" }
            steps = latestPlan?.data?.get("steps")?.jsonArray?.mapNotNull {
                it.jsonObject["title"]?.jsonPrimitive?.contentOrNull
            } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "计划加载失败"
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PaDimens.PagePadding)) {
        Column(Modifier.fillMaxWidth().background(PaColors.Surface, RoundedCornerShape(PaDimens.CardRadius)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("当前计划", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
            Text("来自今日计划卡；任务管理功能尚未接入。", fontSize = 12.sp, color = PaColors.Muted)
            when {
                error != null -> Text(error!!, color = PaColors.Danger, fontSize = 13.sp)
                steps == null -> Text("正在加载…", color = PaColors.Muted, fontSize = 13.sp)
                steps!!.isEmpty() -> Text("暂无计划", color = PaColors.Muted, fontSize = 13.sp)
                else -> steps!!.forEachIndexed { index, title ->
                    Text("${index + 1}  $title", fontSize = 14.sp, color = PaColors.Ink)
                }
            }
        }
    }
}

/** 保留连接应用入口；此资料布局是 PA 适配页，非已核对的原版资料页。 */
@Composable
fun ProfileScreen() {
    var showConnectors by remember { mutableStateOf(false) }
    if (showConnectors) {
        Column(Modifier.fillMaxSize()) {
            Text("‹ 返回 Spark", modifier = Modifier.clickable { showConnectors = false }.padding(horizontal = 20.dp, vertical = 12.dp), color = PaColors.Ink, fontSize = 14.sp)
            ConnectorsScreen()
        }
    } else {
        Column(Modifier.fillMaxSize().padding(PaDimens.PagePadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.fillMaxWidth().background(PaColors.Surface, RoundedCornerShape(PaDimens.CardRadius)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("PA", fontSize = 24.sp, fontWeight = FontWeight.Medium, color = PaColors.Ink)
                Text("你的个人助理", fontSize = 14.sp, color = PaColors.Muted)
            }
            Row(Modifier.fillMaxWidth().background(PaColors.Surface, RoundedCornerShape(PaDimens.CardRadius)).clickable { showConnectors = true }.padding(20.dp)) {
                Text("连接应用", color = PaColors.Ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text("›", color = PaColors.Muted, fontSize = 18.sp)
            }
        }
    }
}
