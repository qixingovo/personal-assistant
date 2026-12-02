package ai.pa.android.local

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PeriodicReviewDialog(
    store: LocalStore,
    onSavedDiary: () -> Unit,
    onDismiss: () -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reportError by rememberUpdatedState(onError)

    var selectedPeriod by rememberSaveable { mutableStateOf(ReviewPeriod.THIS_WEEK) }
    var snapshot by remember { mutableStateOf<PeriodicReviewSnapshot?>(null) }
    var loading by remember { mutableStateOf(true) }
    var aiMarkdownByPeriod by remember { mutableStateOf<Map<ReviewPeriod, String>>(emptyMap()) }
    var aiBusy by remember { mutableStateOf(false) }
    var aiError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var savedNotice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(store, selectedPeriod) {
        loading = true
        aiError = null
        savedNotice = null
        try {
            snapshot = withContext(Dispatchers.IO) {
                PeriodicReviewEngine.collectSnapshot(context, store, selectedPeriod)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportError("加载周期复盘数据失败，请重试。")
        } finally {
            loading = false
        }
    }

    fun triggerSaveDiary() {
        val snap = snapshot ?: return
        if (saving) return
        saving = true
        savedNotice = null
        val aiText = aiMarkdownByPeriod[selectedPeriod]
        scope.launch {
            try {
                val created = withContext(Dispatchers.IO) {
                    PeriodicReviewEngine.saveReviewAsDiary(store, snap, aiText)
                }
                savedNotice = "已保存为日记「${created.title}」，返回日记列表即可查看或二次编辑。"
                onSavedDiary()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reportError("保存复盘日记失败，请检查存储空间后重试。")
            } finally {
                saving = false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BackHandler { onDismiss() }
        Surface(Modifier.fillMaxSize().background(TodayPalette.pageBrush), color = Color.Transparent) {
            Scaffold(
                modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding(),
                containerColor = Color.Transparent,
                topBar = {
                    TopAppBar(
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                        title = { Text("周期复盘与洞察") },
                        navigationIcon = {
                            TextButton(onClick = onDismiss) { Text("‹ 返回") }
                        },
                        actions = {
                            TextButton(
                                enabled = snapshot != null && !saving,
                                onClick = { triggerSaveDiary() },
                            ) { Text(if (saving) "保存中" else "存为日记") }
                        },
                    )
                },
            ) { inset ->
                val snap = snapshot
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(inset),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "period_tabs") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ReviewPeriod.entries.forEach { period ->
                                    FilterChip(
                                        selected = selectedPeriod == period,
                                        onClick = { selectedPeriod = period },
                                        label = { Text(period.label) },
                                    )
                                }
                            }
                            if (snap != null) {
                                Text(
                                    "统计窗口：${snap.rangeLabel} · 本地 0 Token 即时统计",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.Muted,
                                )
                            }
                        }
                    }

                    savedNotice?.let { notice ->
                        item(key = "saved_notice") {
                            Surface(
                                color = TodayPalette.Success.container,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, TodayPalette.Success.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    notice,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TodayPalette.Success.text,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }
                    }

                    if (loading && snap == null) {
                        item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    } else if (snap != null) {
                        // 1. Todos Execution Card
                        item(key = "todos_card") {
                            Surface(
                                color = TodayPalette.CardPure,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("待办执行力", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                        Text(
                                            "已完成 ${snap.completedTodos.size} 项 · 完成率 ${snap.completionRatePercent}%",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = TodayPalette.Primary,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { (snap.completionRatePercent / 100f).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth().height(6.dp),
                                    )
                                    Text(
                                        "周期内待完成：${snap.pendingDueInPeriodCount} 项 · 当前逾期：${snap.overdueCount} 项",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (snap.overdueCount > 0) TodayPalette.Warning.text else TodayPalette.Muted,
                                    )
                                    if (snap.completedTodos.isNotEmpty()) {
                                        Text(
                                            "最近完成：${snap.completedTodos.take(6).joinToString("、")}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TodayPalette.InkSecondary,
                                        )
                                    }
                                }
                            }
                        }

                        // 2. Habits & Pomodoro Focus Card
                        item(key = "habits_card") {
                            Surface(
                                color = TodayPalette.CardPure,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("习惯与专注", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                    if (snap.totalHabits == 0 && snap.pomodoroCompletedToday == 0) {
                                        Text(
                                            "暂无习惯小组件或今日番茄专注记录，可在「今日 → 我的小组件」添加打卡或番茄钟。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TodayPalette.Muted,
                                        )
                                    } else {
                                        Text(
                                            "今日习惯打卡：${snap.checkedTodayHabits} / ${snap.totalHabits} 项 · 今日番茄钟：${snap.pomodoroCompletedToday} 次",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TodayPalette.InkSecondary,
                                        )
                                        if (snap.topHabitStreaks.isNotEmpty()) {
                                            Text(
                                                "连续打卡：${snap.topHabitStreaks.joinToString(" · ") { "${it.first} ${it.second}天" }}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TodayPalette.Success.text,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Diary & Mood Card
                        item(key = "diary_card") {
                            Surface(
                                color = TodayPalette.CardPure,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("日记与情绪轨迹", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                        StatusBadge(snap.dominantMood, TodayPalette.Running)
                                    }
                                    Text(
                                        "共记录 ${snap.diaryCount} 篇，累计约 ${snap.diaryTotalChars} 字",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TodayPalette.InkSecondary,
                                    )
                                    if (snap.diaryHighlights.isNotEmpty()) {
                                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            snap.diaryHighlights.forEach { (d, t) ->
                                                Text("• [$d] $t", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 4. Health & Sleep Card (STRICTLY gated on healthEnabled == true)
                        if (snap.healthEnabled) {
                            item(key = "health_card") {
                                Surface(
                                    color = TodayPalette.CardPure,
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("运动与睡眠概览", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                        if (snap.healthDaysCount == 0) {
                                            Text("本周期暂无同步到的健康日期数据。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                                        } else {
                                            val h = snap.avgSleepMinutes / 60
                                            val rem = snap.avgSleepMinutes % 60
                                            val sleepDesc = if (snap.avgSleepMinutes > 0) "${h} 小时 ${rem} 分钟" else "暂无睡眠记录"
                                            Text(
                                                "覆盖 ${snap.healthDaysCount} 天：日均 ${snap.avgSteps} 步 · 日均睡眠 $sleepDesc · 活跃消耗 ${snap.avgActiveCalories} 千卡",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TodayPalette.InkSecondary,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 5. On-demand AI Deep Review Card
                        item(key = "ai_review_card") {
                            val aiText = aiMarkdownByPeriod[selectedPeriod]
                            Surface(
                                color = TodayPalette.CardPure,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSubtle),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("AI 深度洞察复盘", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Ink)
                                        Button(
                                            enabled = !aiBusy,
                                            onClick = {
                                                aiBusy = true
                                                aiError = null
                                                scope.launch {
                                                    val res = PeriodicReviewEngine.generateAiDeepReview(context, snap)
                                                    aiBusy = false
                                                    res.onSuccess { md ->
                                                        aiMarkdownByPeriod = aiMarkdownByPeriod + (selectedPeriod to md)
                                                    }.onFailure { err ->
                                                        aiError = err.message ?: "生成深度复盘失败，请检查模型设置与网络。"
                                                    }
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                            shape = RoundedCornerShape(10.dp),
                                        ) {
                                            Text(
                                                when {
                                                    aiBusy -> "生成中…"
                                                    !aiText.isNullOrBlank() -> "重新生成"
                                                    else -> "✨ AI 生成深度复盘"
                                                },
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    }
                                    if (aiBusy) {
                                        LinearProgressIndicator(Modifier.fillMaxWidth())
                                    }
                                    aiError?.let { err ->
                                        Text(err, style = MaterialTheme.typography.bodySmall, color = TodayPalette.Danger.text)
                                    }
                                    if (!aiText.isNullOrBlank()) {
                                        HorizontalDivider(color = TodayPalette.BorderSoft)
                                        SelectionContainer {
                                            ReadableMarkdown(content = aiText, modifier = Modifier.fillMaxWidth())
                                        }
                                    } else if (!aiBusy) {
                                        Text(
                                            "默认零 Token 本地统计；仅点击「AI 生成深度复盘」后才发送上方汇总至云端模型。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TodayPalette.Muted,
                                        )
                                    }
                                }
                            }
                        }

                        // 6. Save Action & Read-only Memory Hygiene Notice
                        item(key = "save_and_hygiene") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = { triggerSaveDiary() },
                                    enabled = !saving,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(if (saving) "正在保存日记…" else "💾 保存为今天的新日记")
                                }
                                if (snap.memoryHygieneCount > 0) {
                                    Surface(
                                        color = TodayPalette.CardSoft,
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            "记忆体检提示（只读，不自动改动）：当前记忆库有 ${snap.memoryHygieneCount} 条可整理记忆（超期 ${snap.memoryExpiredCount} · 重复 ${snap.memoryDuplicateCount} · 冲突 ${snap.memoryConflictCount}），可前往「资料 → 记忆管理 → 记忆体检」确认整理。",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TodayPalette.InkSecondary,
                                            modifier = Modifier.padding(12.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
