package ai.pa.android.local

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** #7 Today Live Widgets (Countdown / Habit Tracker / Pomodoro / Quick Prompt). */
@Serializable
internal data class LiveWidgetItem(
    val id: String,
    val type: String, // "countdown" | "habit" | "pomodoro" | "quick_prompt"
    val title: String,
    val targetDate: String = "",     // yyyy-MM-dd for countdown
    val prompt: String = "",         // for quick_prompt
    val streak: Int = 0,             // for habit
    val lastCheckedDate: String = "", // yyyy-MM-dd for habit
    val focusMinutes: Int = 25,      // for pomodoro
    val completedToday: Int = 0,     // for pomodoro
    val completedDate: String = "",  // yyyy-MM-dd for pomodoro
)

internal class LiveWidgetStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<LiveWidgetItem> {
        val raw = prefs.getString(KEY_WIDGETS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<LiveWidgetItem>>(raw) }.getOrDefault(emptyList())
    }

    fun save(items: List<LiveWidgetItem>) {
        prefs.edit().putString(KEY_WIDGETS, json.encodeToString(items.take(12))).apply()
    }

    fun add(item: LiveWidgetItem): List<LiveWidgetItem> {
        val next = load() + item
        save(next)
        return next
    }

    fun remove(id: String): List<LiveWidgetItem> {
        val next = load().filterNot { it.id == id }
        save(next)
        return next
    }

    fun moveUp(id: String): List<LiveWidgetItem> {
        val list = load().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx > 0) {
            val tmp = list[idx - 1]
            list[idx - 1] = list[idx]
            list[idx] = tmp
            save(list)
        }
        return list
    }

    fun toggleHabitToday(id: String, today: LocalDate = LocalDate.now()): List<LiveWidgetItem> {
        val todayStr = today.toString()
        val yesterdayStr = today.minusDays(1).toString()
        val next = load().map { w ->
            if (w.id != id || w.type != "habit") w
            else if (w.lastCheckedDate == todayStr) {
                w.copy(lastCheckedDate = "", streak = (w.streak - 1).coerceAtLeast(0))
            } else {
                val nextStreak = if (w.lastCheckedDate == yesterdayStr) w.streak + 1 else 1
                w.copy(lastCheckedDate = todayStr, streak = nextStreak)
            }
        }
        save(next)
        return next
    }

    fun recordPomodoroDone(id: String, today: LocalDate = LocalDate.now()): List<LiveWidgetItem> {
        val todayStr = today.toString()
        val next = load().map { w ->
            if (w.id != id || w.type != "pomodoro") w
            else {
                val base = if (w.completedDate == todayStr) w.completedToday else 0
                w.copy(completedToday = base + 1, completedDate = todayStr)
            }
        }
        save(next)
        return next
    }

    companion object {
        private const val PREFS_NAME = "today_live_widgets_v1"
        private const val KEY_WIDGETS = "widgets_json"

        fun countdownDays(targetDate: String, today: LocalDate = LocalDate.now()): Long? =
            runCatching { ChronoUnit.DAYS.between(today, LocalDate.parse(targetDate.trim())) }.getOrNull()
    }
}

@Composable
internal fun TodayLiveWidgetsSection(
    widgets: List<LiveWidgetItem>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onToggleHabit: (String) -> Unit,
    onPomodoroComplete: (String) -> Unit,
    onRunQuickPrompt: (String) -> Unit,
    onManage: () -> Unit,
) {
    if (widgets.isEmpty()) return
    val todayStr = remember { LocalDate.now().toString() }
    Surface(
        color = TodayPalette.CardPure,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onToggleExpanded),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("我的小组件（${widgets.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                Spacer(Modifier.weight(1f))
                Text(if (expanded) "收起 ▴" else "展开 ▾", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    widgets.forEach { w ->
                        when (w.type) {
                            "countdown" -> {
                                val days = LiveWidgetStore.countdownDays(w.targetDate)
                                val badge = when {
                                    days == null -> w.targetDate
                                    days > 0L -> "还有 $days 天"
                                    days == 0L -> "就是今天"
                                    else -> "已过 ${-days} 天"
                                }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("⏳ ${w.title}", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Surface(color = TodayPalette.Primary.copy(alpha = 0.11f), shape = RoundedCornerShape(6.dp)) {
                                        Text(badge, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Primary, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                    }
                                }
                            }
                            "habit" -> {
                                val checked = w.lastCheckedDate == todayStr
                                Row(
                                    Modifier.fillMaxWidth().clickable { onToggleHabit(w.id) },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = if (checked) Color(0xFF28965A) else Color.Transparent,
                                        border = BorderStroke(1.5.dp, if (checked) Color(0xFF28965A) else TodayPalette.Primary.copy(alpha = 0.55f)),
                                        modifier = Modifier.size(18.dp),
                                    ) {
                                        if (checked) Box(contentAlignment = Alignment.Center) {
                                            Icon(Icons.Default.Check, contentDescription = "已打卡", tint = Color.White, modifier = Modifier.size(12.dp))
                                        }
                                    }
                                    Text(w.title, style = MaterialTheme.typography.bodySmall, color = if (checked) TodayPalette.Muted else TodayPalette.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (w.streak > 0) "连续 ${w.streak} 天" else "未打卡", style = MaterialTheme.typography.labelSmall, color = if (checked) Color(0xFF28965A) else TodayPalette.Muted)
                                }
                            }
                            "pomodoro" -> {
                                PomodoroWidgetRow(widget = w, todayStr = todayStr, onDone = { onPomodoroComplete(w.id) })
                            }
                            "quick_prompt" -> {
                                Row(
                                    Modifier.fillMaxWidth().clickable { onRunQuickPrompt(w.prompt.ifBlank { w.title }) },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("⚡ ${w.title}", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("去提问 ›", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary)
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Text("管理小组件 ›", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Primary, modifier = Modifier.clickable(onClick = onManage))
                    }
                }
            }
        }
    }
}

@Composable
private fun PomodoroWidgetRow(widget: LiveWidgetItem, todayStr: String, onDone: () -> Unit) {
    val totalSec = (widget.focusMinutes.coerceIn(1, 90)) * 60
    var running by remember(widget.id) { mutableStateOf(false) }
    var remain by remember(widget.id) { mutableIntStateOf(totalSec) }
    LaunchedEffect(running) {
        while (running && remain > 0) {
            delay(1_000L)
            remain--
            if (remain == 0) {
                running = false
                remain = totalSec
                onDone()
            }
        }
    }
    val mm = remain / 60
    val ss = remain % 60
    val todayCount = if (widget.completedDate == todayStr) widget.completedToday else 0
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("🍅 ${widget.title}", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("%02d:%02d".format(mm, ss), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = TodayPalette.Primary)
        if (todayCount > 0) Text("今日×$todayCount", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
        TextButton(
            onClick = { running = !running },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            modifier = Modifier.height(28.dp),
        ) { Text(if (running) "暂停" else "开始", style = MaterialTheme.typography.labelSmall) }
    }
}

@Composable
internal fun LiveWidgetManagerDialog(
    widgets: List<LiveWidgetItem>,
    onAdd: (LiveWidgetItem) -> Unit,
    onMoveUp: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var addingType by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var extra by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("今日页小组件") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("从模板添加自定义小组件到「今日」页：", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistChip(onClick = { addingType = "countdown"; title = "重要倒数日"; extra = LocalDate.now().plusDays(30).toString() }, label = { Text("＋倒数日") })
                    AssistChip(onClick = { addingType = "habit"; title = "每日阅读 30 分钟"; extra = "" }, label = { Text("＋习惯打卡") })
                    AssistChip(onClick = { addingType = "pomodoro"; title = "专注番茄钟"; extra = "25" }, label = { Text("＋番茄钟") })
                    AssistChip(onClick = { addingType = "quick_prompt"; title = "帮我复盘今天"; extra = "结合我的待办和日程帮我做个简短复盘" }, label = { Text("＋快捷指令") })
                }
                addingType?.let { type ->
                    Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            when (type) {
                                "countdown" -> OutlinedTextField(value = extra, onValueChange = { extra = it }, label = { Text("目标日期 (yyyy-MM-dd)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                "pomodoro" -> OutlinedTextField(value = extra, onValueChange = { extra = it.filter(Char::isDigit) }, label = { Text("专注分钟数") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                "quick_prompt" -> OutlinedTextField(value = extra, onValueChange = { extra = it }, label = { Text("点击后发送给助理的问题") }, modifier = Modifier.fillMaxWidth())
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { addingType = null }) { Text("取消") }
                                TextButton(
                                    onClick = {
                                        if (title.isNotBlank()) {
                                            onAdd(
                                                LiveWidgetItem(
                                                    id = "lw_${UUID.randomUUID().toString().take(8)}",
                                                    type = type,
                                                    title = title.trim(),
                                                    targetDate = if (type == "countdown") extra.trim() else "",
                                                    focusMinutes = if (type == "pomodoro") extra.toIntOrNull()?.coerceIn(1, 90) ?: 25 else 25,
                                                    prompt = if (type == "quick_prompt") extra.trim() else "",
                                                ),
                                            )
                                            addingType = null
                                        }
                                    },
                                ) { Text("添加") }
                            }
                        }
                    }
                }
                if (widgets.isNotEmpty()) {
                    HorizontalDivider(color = TodayPalette.BorderSoft)
                    Text("已添加（${widgets.size}）", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink)
                    widgets.forEachIndexed { idx, w ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(w.title, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (idx > 0) {
                                TextButton(onClick = { onMoveUp(w.id) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("上移", style = MaterialTheme.typography.labelSmall) }
                            }
                            TextButton(onClick = { onRemove(w.id) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("删", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Danger.text) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

/** #10 Built-in Routine Automation Templates for Work -> Schedules. */
internal data class RoutineTemplate(
    val id: String,
    val title: String,
    val schedule: String,
    val domain: String,
    val prompt: String,
    val autoExecute: Boolean = false,
)

internal object RoutineTemplateCatalog {
    val templates = listOf(
        RoutineTemplate("rt_evening_review", "每晚待办轻复盘", "每天 21:30", "life", "梳理今日未完成待办，区分可顺延项与明日最优先的 Top 3 行动，帮我轻松收尾今天", autoExecute = false),
        RoutineTemplate("rt_morning_brief", "晨间日程与快递巡检", "每天 08:30", "life", "提醒我核对今日日历课表/会议、待取驿站快递与出门准备事项", autoExecute = false),
        RoutineTemplate("rt_weekly_report", "每周学习与工作周报", "每周日 20:00", "learning", "结合本周完成的待办、项目进展与学习记录，提炼一份结构清晰的周复盘与下周重点", autoExecute = false),
        RoutineTemplate("rt_project_sync", "周中项目进度巡检", "每周三 18:00", "projects", "检查本周项目关键里程碑、待验证代码与潜在延期风险", autoExecute = false),
        RoutineTemplate("rt_hydrate", "午间补水与肩颈放松", "每天 12:00", "life", "提醒起身喝杯温水、远眺并活动肩颈 5 分钟", autoExecute = false),
        RoutineTemplate("rt_monthly_goal", "月初目标与账单核对", "每月1日 09:00", "life", "回顾上月核心目标达成度，核对月度订阅/账单并锚定本月最关键的 3 个目标", autoExecute = false),
    )
}

@Composable
internal fun RoutineTemplatesDialog(
    onPick: (RoutineTemplate) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("定时自动化模板库") },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("一键套用常用周期模板（默认仅本地通知提醒，零额度消耗）：", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                RoutineTemplateCatalog.templates.forEach { tpl ->
                    Surface(
                        color = TodayPalette.CardSoft,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                        modifier = Modifier.fillMaxWidth().clickable { onPick(tpl) },
                    ) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(tpl.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = TodayPalette.Ink)
                                Text("${tpl.schedule} · ${tpl.prompt}", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Text("添加", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Primary, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
