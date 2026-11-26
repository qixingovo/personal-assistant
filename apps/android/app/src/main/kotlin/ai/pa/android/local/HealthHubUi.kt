package ai.pa.android.local

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.util.UUID

/** #12 Dedicated Health Hub & Trend Reports (with manual health notes + Canvas trend bars). */
@Serializable
internal data class HealthManualNote(
    val id: String,
    val date: String,
    val weightKg: String = "",
    val mood: String = "",
    val note: String = "",
)

internal class HealthNotesStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<HealthManualNote> {
        val raw = prefs.getString(KEY_NOTES, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<HealthManualNote>>(raw) }.getOrDefault(emptyList())
    }

    fun add(weightKg: String, mood: String, note: String): List<HealthManualNote> {
        val item = HealthManualNote(
            id = "hn_${UUID.randomUUID().toString().take(8)}",
            date = LocalDate.now().toString(),
            weightKg = weightKg.trim().take(12),
            mood = mood.trim().take(20),
            note = note.trim().take(200),
        )
        val next = (listOf(item) + load()).take(30)
        prefs.edit().putString(KEY_NOTES, json.encodeToString(next)).apply()
        return next
    }

    fun remove(id: String): List<HealthManualNote> {
        val next = load().filterNot { it.id == id }
        prefs.edit().putString(KEY_NOTES, json.encodeToString(next)).apply()
        return next
    }

    companion object {
        private const val PREFS_NAME = "health_hub_notes_v1"
        private const val KEY_NOTES = "notes_json"
    }
}

@Composable
internal fun HealthHubScreen(
    snapshot: XiaomiHealthSnapshot,
    notes: List<HealthManualNote>,
    onAddNote: (String, String, String) -> Unit,
    onDeleteNote: (String) -> Unit,
    onImportFile: () -> Unit,
    onAskAiWeeklyReport: (String) -> Unit,
    onBack: () -> Unit,
) {
    var showLogDialog by remember { mutableStateOf(false) }
    var weight by remember { mutableStateOf("") }
    var mood by remember { mutableStateOf("状态良好") }
    var noteText by remember { mutableStateOf("") }

    BackHandler(onBack = onBack)
    if (showLogDialog) {
        AlertDialog(
            onDismissRequest = { showLogDialog = false },
            title = { Text("记录今日健康笔记") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = weight, onValueChange = { weight = it }, label = { Text("体重（kg，可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = mood, onValueChange = { mood = it }, label = { Text("精力 / 心情") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = noteText, onValueChange = { noteText = it }, label = { Text("运动 / 睡眠感受") }, minLines = 2, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (weight.isNotBlank() || mood.isNotBlank() || noteText.isNotBlank()) {
                            onAddNote(weight, mood, noteText)
                            weight = ""; noteText = ""; showLogDialog = false
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showLogDialog = false }) { Text("取消") } },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("‹ 返回") }
                Text("健康中心", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink, modifier = Modifier.padding(start = 4.dp))
            }
            TextButton(onClick = { showLogDialog = true }) { Text("＋记一笔") }
        }

        // Latest summary strip
        val m = snapshot.metrics
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("最近概览${m?.date?.let { " · $it" }.orEmpty()}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    HealthMetricTile("步数", m?.steps?.takeIf { it > 0 }?.toString() ?: "—", Modifier.weight(1f))
                    HealthMetricTile("睡眠", m?.sleepMinutes?.takeIf { it > 0 }?.let { AppUsageConnector.formatMinutes(it) } ?: "—", Modifier.weight(1f))
                    HealthMetricTile("心率", m?.heartRateBpm?.takeIf { it > 0 }?.let { "${it} bpm" } ?: "—", Modifier.weight(1f))
                }
                if (snapshot.note.isNotBlank()) {
                    Text(snapshot.note, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            val daysSummary = snapshot.recentDays.joinToString("\n") { d ->
                                "- ${d.date}：步数 ${d.steps}，睡眠 ${d.sleepMinutes} 分钟，心率 ${d.heartRateBpm}"
                            }.ifBlank { "暂无自动同步数据" }
                            val notesSummary = notes.take(5).joinToString("\n") { n ->
                                "- ${n.date} ${if (n.weightKg.isNotBlank()) "体重 ${n.weightKg}kg " else ""}${n.mood} ${n.note}"
                            }
                            onAskAiWeeklyReport(
                                "请结合我最近的运动睡眠指标与手工记录，生成一份结构简明的「近期健康趋势简报」（按 1. 步数与作息趋势观察 2. 身体状态关联解读 3. 本周 3 条低门槛改善微习惯 输出，仅基于真实数据，不做医疗诊断）：\n$daysSummary" +
                                    if (notesSummary.isNotBlank()) "\n手工健康笔记：\n$notesSummary" else "",
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("生成 AI 健康周报", style = MaterialTheme.typography.labelMedium) }
                    TextButton(onClick = onImportFile) { Text("导入 CSV/JSON", style = MaterialTheme.typography.labelMedium) }
                }
            }
        }

        // 7-day trend bar chart
        if (snapshot.recentDays.isNotEmpty()) {
            Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("近 ${snapshot.recentDays.size} 天步数趋势", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                    val days = snapshot.recentDays.takeLast(7)
                    val maxSteps = (days.maxOfOrNull { it.steps } ?: 1).coerceAtLeast(1000)
                    Canvas(Modifier.fillMaxWidth().height(92.dp)) {
                        val gap = 10.dp.toPx()
                        val barW = ((size.width - gap * (days.size + 1)) / days.size.coerceAtLeast(1)).coerceAtLeast(8f)
                        days.forEachIndexed { idx, d ->
                            val frac = (d.steps.toFloat() / maxSteps.toFloat()).coerceIn(0.06f, 1f)
                            val h = size.height * frac
                            val x = gap + idx * (barW + gap)
                            drawRoundRect(
                                color = Color(0xFFEA7A36),
                                topLeft = Offset(x, size.height - h),
                                size = Size(barW, h),
                                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
                        days.forEach { d ->
                            Text(d.date.takeLast(5), style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                        }
                    }
                }
            }
        }

        // Manual Health Notes
        Surface(color = TodayPalette.CardPure, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, TodayPalette.BorderSubtle), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("健康笔记（${notes.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                if (notes.isEmpty()) {
                    Text("点右上角「＋记一笔」记录体重、运动或睡眠感受，用于生成更精准的 AI 健康周报。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                } else {
                    notes.take(10).forEach { n ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    listOf(n.date, n.weightKg.takeIf { it.isNotBlank() }?.let { "${it}kg" }, n.mood).filterNotNull().filter { it.isNotBlank() }.joinToString(" · "),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TodayPalette.Ink,
                                )
                                if (n.note.isNotBlank()) {
                                    Text(n.note, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            TextButton(onClick = { onDeleteNote(n.id) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                                Text("×", color = TodayPalette.Muted)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HealthMetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = TodayPalette.Primary)
        Text(label, style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
    }
}
