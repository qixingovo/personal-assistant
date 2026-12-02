package ai.pa.android.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID

internal enum class ReviewPeriod(val code: String, val label: String) {
    THIS_WEEK("this_week", "本周"),
    LAST_7_DAYS("last_7_days", "近 7 天"),
    THIS_MONTH("this_month", "本月"),
}

internal data class PeriodicReviewSnapshot(
    val period: ReviewPeriod,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val rangeLabel: String,
    val completedTodos: List<String>,
    val pendingDueInPeriodCount: Int,
    val overdueCount: Int,
    val completionRatePercent: Int,
    val totalHabits: Int,
    val checkedTodayHabits: Int,
    val topHabitStreaks: List<Pair<String, Int>>,
    val pomodoroCompletedToday: Int,
    val diaryCount: Int,
    val diaryTotalChars: Int,
    val diaryHighlights: List<Pair<LocalDate, String>>,
    val diaryExcerptsForAi: List<String>,
    val moodCounts: Map<String, Int>,
    val dominantMood: String,
    val healthEnabled: Boolean,
    val healthDaysCount: Int,
    val avgSteps: Int,
    val avgSleepMinutes: Int,
    val avgActiveCalories: Int,
    val memoryHygieneCount: Int,
    val memoryExpiredCount: Int,
    val memoryDuplicateCount: Int,
    val memoryConflictCount: Int,
)

internal object PeriodicReviewEngine {
    private val POSITIVE_MOOD_RE = Regex("开心|高兴|快乐|满足|充实|顺利|棒|喜欢|惊喜|期待|感恩|轻松|治愈|进步|突破|成就")
    private val CALM_FOCUS_RE = Regex("平静|专注|淡定|日常|稳步|认真|思考|复盘|整理|安稳")
    private val TIRED_STRESS_RE = Regex("累|疲惫|压力|熬夜|困|忙|赶|头疼|加班|崩|烦")
    private val LOW_ANXIOUS_RE = Regex("焦虑|难过|沮丧|迷茫|后悔|烦躁|失落|糟糕|低落|生气|抑郁")

    fun computeDateRange(period: ReviewPeriod, today: LocalDate): Pair<LocalDate, LocalDate> = when (period) {
        ReviewPeriod.THIS_WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) to today
        ReviewPeriod.LAST_7_DAYS -> today.minusDays(6) to today
        ReviewPeriod.THIS_MONTH -> today.withDayOfMonth(1) to today
    }

    fun classifyDiaryMood(text: String): String {
        if (text.isBlank()) return "平静记录"
        val pos = POSITIVE_MOOD_RE.findAll(text).count()
        val calm = CALM_FOCUS_RE.findAll(text).count()
        val tired = TIRED_STRESS_RE.findAll(text).count()
        val low = LOW_ANXIOUS_RE.findAll(text).count()
        val best = listOf(
            "积极充实" to pos,
            "低落焦虑" to low,
            "疲惫压力" to tired,
            "平静专注" to calm,
        ).maxByOrNull { it.second }
        return if (best != null && best.second > 0) best.first else "平静记录"
    }

    fun buildLocalSnapshot(
        snapshotJson: JsonObject,
        diaries: List<DiaryEntry>,
        widgets: List<LiveWidgetItem>,
        healthEnabled: Boolean,
        healthHistory: List<HealthDayMetrics>,
        hygieneReport: MemoryHygieneReport,
        period: ReviewPeriod,
        today: LocalDate = LocalDate.now(),
    ): PeriodicReviewSnapshot {
        val (startDate, endDate) = computeDateRange(period, today)
        val rangeLabel = "$startDate ~ $endDate"
        val zone = ZoneId.systemDefault()

        fun parseLocalDate(raw: String): LocalDate? {
            val clean = raw.trim()
            if (clean.isBlank()) return null
            MemoryHygieneEngine.parseIsoInstant(clean)?.let { inst ->
                return inst.atZone(zone).toLocalDate()
            }
            return runCatching { LocalDate.parse(clean.take(10)) }.getOrNull()
        }

        val completedTodos = mutableListOf<String>()
        var pendingDueInPeriodCount = 0
        var overdueCount = 0
        for (todo in snapshotJson.rows("todos")) {
            val title = todo.str("title").trim()
            if (title.isBlank()) continue
            val status = todo.str("status")
            if (status == "done") {
                val doneDate = parseLocalDate(
                    todo.str("completed_at").ifBlank { todo.str("updated_at").ifBlank { todo.str("created_at") } },
                )
                if (doneDate != null && !doneDate.isBefore(startDate) && !doneDate.isAfter(endDate)) {
                    completedTodos += title
                }
            } else {
                val dueDate = parseLocalDate(todo.str("due_at").ifBlank { todo.str("due") })
                if (dueDate != null) {
                    if (!dueDate.isBefore(startDate) && !dueDate.isAfter(endDate)) {
                        pendingDueInPeriodCount++
                    }
                    if (dueDate.isBefore(today)) {
                        overdueCount++
                    }
                }
            }
        }
        val denom = completedTodos.size + pendingDueInPeriodCount
        val completionRate = if (denom == 0) 0 else ((completedTodos.size * 100f) / denom).toInt().coerceIn(0, 100)

        val todayStr = today.toString()
        val habits = widgets.filter { it.type == "habit" }
        val checkedTodayHabits = habits.count { it.lastCheckedDate == todayStr }
        val topHabitStreaks = habits.sortedByDescending { it.streak }.take(4).map { it.title to it.streak }
        val pomodoroToday = widgets
            .filter { it.type == "pomodoro" && it.completedDate == todayStr }
            .sumOf { it.completedToday }

        val inRangeDiaries = diaries
            .filter { !it.date.isBefore(startDate) && !it.date.isAfter(endDate) }
            .sortedByDescending { it.date }
        val totalChars = inRangeDiaries.sumOf { it.title.length + it.body.length }
        val highlights = inRangeDiaries.take(6).map { it.date to it.title }
        val excerpts = inRangeDiaries.take(8).map { d ->
            val snippet = sanitizeUtf16(d.body.replace('\r', ' ').replace('\n', ' ').trim(), 200)
            "[${d.date}] 《${d.title}》：$snippet"
        }
        val moodMap = LinkedHashMap<String, Int>()
        for (d in inRangeDiaries) {
            val m = classifyDiaryMood("${d.title}\n${d.body}")
            moodMap[m] = (moodMap[m] ?: 0) + 1
        }
        val dominantMood = moodMap.entries.maxByOrNull { it.value }?.key ?: "暂无记录"

        var healthDays = 0
        var avgSteps = 0
        var avgSleep = 0
        var avgCalories = 0
        if (healthEnabled && healthHistory.isNotEmpty()) {
            val matchedHealth = healthHistory.filter { day ->
                val d = parseLocalDate(day.date)
                d != null && !d.isBefore(startDate) && !d.isAfter(endDate)
            }
            healthDays = matchedHealth.size
            if (matchedHealth.isNotEmpty()) {
                val stepVals = matchedHealth.map { it.steps }.filter { it > 0 }
                val sleepVals = matchedHealth.map { it.sleepMinutes }.filter { it > 0 }
                val calVals = matchedHealth.map { it.activeCalories }.filter { it > 0 }
                avgSteps = if (stepVals.isEmpty()) 0 else stepVals.average().toInt()
                avgSleep = if (sleepVals.isEmpty()) 0 else sleepVals.average().toInt()
                avgCalories = if (calVals.isEmpty()) 0 else calVals.average().toInt()
            }
        }

        return PeriodicReviewSnapshot(
            period = period,
            startDate = startDate,
            endDate = endDate,
            rangeLabel = rangeLabel,
            completedTodos = completedTodos,
            pendingDueInPeriodCount = pendingDueInPeriodCount,
            overdueCount = overdueCount,
            completionRatePercent = completionRate,
            totalHabits = habits.size,
            checkedTodayHabits = checkedTodayHabits,
            topHabitStreaks = topHabitStreaks,
            pomodoroCompletedToday = pomodoroToday,
            diaryCount = inRangeDiaries.size,
            diaryTotalChars = totalChars,
            diaryHighlights = highlights,
            diaryExcerptsForAi = excerpts,
            moodCounts = moodMap,
            dominantMood = dominantMood,
            healthEnabled = healthEnabled,
            healthDaysCount = healthDays,
            avgSteps = avgSteps,
            avgSleepMinutes = avgSleep,
            avgActiveCalories = avgCalories,
            memoryHygieneCount = hygieneReport.totalCount,
            memoryExpiredCount = hygieneReport.expiredTemporary.size,
            memoryDuplicateCount = hygieneReport.duplicates.size,
            memoryConflictCount = hygieneReport.conflicts.size,
        )
    }

    fun collectSnapshot(
        context: Context,
        store: LocalStore,
        period: ReviewPeriod,
        today: LocalDate = LocalDate.now(),
    ): PeriodicReviewSnapshot {
        val snap = store.snapshot()
        val diaries = diaryEntries(store)
        val widgets = LiveWidgetStore(context).load()
        val connSettings = ConnectorSettings(context)
        val healthEnabled = connSettings.load().xiaomiHealthEnabled
        val healthHistory = if (healthEnabled) connSettings.loadHealthHistory() else emptyList()
        val hygienePrefs = MemoryHygienePrefs(context)
        val hygieneReport = MemoryHygieneEngine.audit(
            activeMemories = snap.rows("active_memories"),
            thresholdDays = hygienePrefs.getThresholdDays(),
            ignoredIds = hygienePrefs.ignoredIds(),
        )
        return buildLocalSnapshot(
            snapshotJson = snap,
            diaries = diaries,
            widgets = widgets,
            healthEnabled = healthEnabled,
            healthHistory = healthHistory,
            hygieneReport = hygieneReport,
            period = period,
            today = today,
        )
    }

    fun formatDiaryTitle(snap: PeriodicReviewSnapshot): String = when (snap.period) {
        ReviewPeriod.THIS_WEEK -> "周复盘 · ${snap.startDate} ~ ${snap.endDate}"
        ReviewPeriod.LAST_7_DAYS -> "近7天复盘 · ${snap.startDate} ~ ${snap.endDate}"
        ReviewPeriod.THIS_MONTH -> "月复盘 · ${snap.endDate.year}年${snap.endDate.monthValue}月"
    }

    fun formatLocalMarkdown(snap: PeriodicReviewSnapshot): String = buildString {
        append("## 本地数据统计（${snap.rangeLabel}）\n\n")
        append("- **待办执行**：已完成 ${snap.completedTodos.size} 项")
        if (snap.completedTodos.isNotEmpty() || snap.pendingDueInPeriodCount > 0) {
            append("，周期内待办完成率 ${snap.completionRatePercent}%")
        }
        if (snap.overdueCount > 0) {
            append("，当前逾期未完成 ${snap.overdueCount} 项")
        }
        append("\n")
        if (snap.completedTodos.isNotEmpty()) {
            append("  - 已完成：${snap.completedTodos.take(10).joinToString("、")}\n")
        }
        if (snap.totalHabits > 0 || snap.pomodoroCompletedToday > 0) {
            append("- **习惯与专注**：今日已打卡 ${snap.checkedTodayHabits}/${snap.totalHabits} 项")
            if (snap.pomodoroCompletedToday > 0) append("，今日完成 ${snap.pomodoroCompletedToday} 个番茄钟")
            append("\n")
            if (snap.topHabitStreaks.isNotEmpty()) {
                append("  - 连续天数：${snap.topHabitStreaks.joinToString("、") { "${it.first}（${it.second} 天）" }}\n")
            }
        }
        append("- **日记记录**：共 ${snap.diaryCount} 篇（约 ${snap.diaryTotalChars} 字），主要情绪基调「${snap.dominantMood}」\n")
        if (snap.diaryHighlights.isNotEmpty()) {
            snap.diaryHighlights.forEach { (d, t) ->
                append("  - [$d] $t\n")
            }
        }
        if (snap.healthEnabled && snap.healthDaysCount > 0) {
            val sleepHours = snap.avgSleepMinutes / 60
            val sleepRem = snap.avgSleepMinutes % 60
            append("- **运动与睡眠**（${snap.healthDaysCount} 天数据）：日均 ${snap.avgSteps} 步")
            if (snap.avgSleepMinutes > 0) append("，日均睡眠 ${sleepHours} 小时 ${sleepRem} 分钟")
            if (snap.avgActiveCalories > 0) append("，日均活跃消耗 ${snap.avgActiveCalories} 千卡")
            append("\n")
        }
    }.trim()

    suspend fun generateAiDeepReview(
        context: Context,
        snap: PeriodicReviewSnapshot,
    ): Result<String> = runCatching {
        val appCtx = context.applicationContext ?: context
        val settings = ModelSettings(appCtx)
        val config = runCatching { settings.load() }.getOrNull()
        require(config != null && config.configured) { "尚未配置云端模型 API Key，请先在「设置 → 模型服务」完成配置。" }

        val digest = buildString {
            append("统计窗口：${snap.period.label}（${snap.rangeLabel}）\n")
            append("待办情况：本周期完成 ${snap.completedTodos.size} 项；周期内仍待办 ${snap.pendingDueInPeriodCount} 项；完成率 ${snap.completionRatePercent}%；当前逾期 ${snap.overdueCount} 项。\n")
            if (snap.completedTodos.isNotEmpty()) {
                append("已完成待办列表：").append(snap.completedTodos.take(15).joinToString("；")).append("\n")
            }
            if (snap.totalHabits > 0) {
                append("习惯打卡（共 ${snap.totalHabits} 项，今日已打 ${snap.checkedTodayHabits}）：")
                    .append(snap.topHabitStreaks.joinToString("；") { "${it.first}=连续${it.second}天" })
                    .append("\n")
            }
            append("日记记录：共 ${snap.diaryCount} 篇，累计约 ${snap.diaryTotalChars} 字，情绪分布=${snap.moodCounts}。\n")
            if (snap.diaryExcerptsForAi.isNotEmpty()) {
                append("近期日记摘要：\n").append(snap.diaryExcerptsForAi.joinToString("\n")).append("\n")
            }
            if (snap.healthEnabled && snap.healthDaysCount > 0) {
                append("小米运动健康（已授权，共 ${snap.healthDaysCount} 天）：日均步数 ${snap.avgSteps}，日均睡眠 ${snap.avgSleepMinutes} 分钟，活跃热量 ${snap.avgActiveCalories} 千卡。\n")
            }
        }

        withContext(Dispatchers.IO) {
            CloudModel(settings).complete(
                config = config,
                messages = listOf(
                    CloudModel.Message("system", REVIEW_SYSTEM_PROMPT),
                    CloudModel.Message("user", digest),
                ),
                jsonObject = false,
                scene = "periodic_review",
            ).trim()
        }
    }

    fun saveReviewAsDiary(
        store: LocalStore,
        snap: PeriodicReviewSnapshot,
        aiReviewMarkdown: String?,
        today: LocalDate = LocalDate.now(),
    ): DiaryEntry {
        val title = formatDiaryTitle(snap)
        val cleanAi = aiReviewMarkdown?.trim().orEmpty()
        val body = buildString {
            append(formatLocalMarkdown(snap))
            if (cleanAi.isNotBlank()) {
                append("\n\n## AI 深度复盘\n\n")
                append(cleanAi)
            }
        }.trim()
        val path = "life/diary/$today/review-${UUID.randomUUID().toString().take(8)}.md"
        val markdown = "# $title\n\n$body"
        val saved = store.saveFile(path, markdown, null)
        return DiaryEntry(
            path = path,
            date = today,
            title = title,
            body = body,
            revision = saved.str("revision"),
        )
    }

    private const val REVIEW_SYSTEM_PROMPT = """你是一位理性、温和、务实的个人助理，正在为用户撰写手机本地数据的周期复盘。
严格基于用户提供的客观统计与日记摘要输出中文 Markdown 复盘，严禁捏造未提供的待办、步数、睡眠或日记细节（数据较少时坦诚说明并聚焦现有事实）。
请用以下四个小节组织回答（简明有力、总字数约 350–650 字）：
### 一、周期亮点与正向积累
### 二、执行节奏与潜在盲点
### 三、情绪状态与精力作息观察
### 四、下周期 2–3 条具体微调建议"""
}
