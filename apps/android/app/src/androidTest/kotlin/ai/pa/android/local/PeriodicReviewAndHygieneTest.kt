package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

@Suppress("DEPRECATION")
class PeriodicReviewAndHygieneTest : InstrumentationTestCase() {

    private fun memRow(
        path: String,
        text: String,
        category: String,
        createdAt: String,
    ): JsonObject = buildJsonObject {
        put("id", "$path::$text")
        put("path", path)
        put("text", text)
        put("memory_category", category)
        put("created_at", createdAt)
    }

    fun testMemoryHygieneExpiredDuplicateAndConflictDetection() {
        val real = instrumentation.targetContext
        val prefix = "r21-hyg-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val prefs = MemoryHygienePrefs(isolated)
            assertEquals(14, prefs.getThresholdDays())
            prefs.setThresholdDays(30)
            assertEquals(30, prefs.getThresholdDays())
            prefs.setThresholdDays(7)
            assertEquals(7, prefs.getThresholdDays())

            val now = Instant.parse("2026-12-01T10:00:00Z")
            val daysAgo = { d: Long -> now.minus(d, ChronoUnit.DAYS).toString() }

            val rows = listOf(
                memRow("life/notes.md", "这周准备数据结构期末考试", "temporary", daysAgo(20)),
                memRow("life/notes.md", "这几天临时出差杭州", "temporary", daysAgo(5)),
                memRow("profile.md", "平时习惯每天早上7点半起床", "preference", daysAgo(10)),
                memRow("life/routine.md", "我平时习惯每天早上7点半起床", "preference", daysAgo(3)),
                memRow("profile.md", "喜欢喝冰美式咖啡", "preference", daysAgo(25)),
                memRow("life/health.md", "最近戒掉咖啡了，不再喝咖啡", "preference", daysAgo(2)),
            )

            // With 14d threshold: 20d temp expires, 5d temp does not; duplicate keeps newer life/routine.md; conflict detects 咖啡 polarity
            val report14 = MemoryHygieneEngine.audit(rows, thresholdDays = 14, now = now)
            assertEquals(1, report14.expiredTemporary.size)
            assertEquals("这周准备数据结构期末考试", report14.expiredTemporary[0].cleanText)
            assertEquals(1, report14.duplicates.size)
            assertEquals("profile.md", report14.duplicates[0].path)
            assertEquals("life/routine.md", report14.duplicates[0].counterpartPath)
            assertTrue(report14.conflicts.any { it.cleanText.contains("喜欢喝冰美式咖啡") && it.counterpartCleanText.contains("咖啡") })

            // With 30d threshold: 20d temp is not flagged
            val report30 = MemoryHygieneEngine.audit(rows, thresholdDays = 30, now = now)
            assertEquals(0, report30.expiredTemporary.size)

            // Ignoring an id removes it from subsequent audit
            val dupId = report14.duplicates.first().id
            prefs.ignore(dupId)
            val afterIgnore = MemoryHygieneEngine.audit(rows, thresholdDays = 14, now = now, ignoredIds = prefs.ignoredIds())
            assertEquals(0, afterIgnore.duplicates.size)
            prefs.clearIgnored()
            assertTrue(prefs.ignoredIds().isEmpty())
        } finally {
            real.deleteSharedPreferences("$prefix-memory_hygiene_v1")
        }
    }

    fun testPeriodicReviewLocalSnapshotAndHealthPrivacyGate() {
        val today = LocalDate.of(2026, 12, 2) // Wednesday; THIS_WEEK starts Mon 2026-11-30
        val snapshotJson = buildJsonObject {
            put(
                "todos",
                buildJsonArray {
                    add(buildJsonObject {
                        put("id", "t1"); put("title", "写完算法作业"); put("status", "done"); put("completed_at", "2026-12-01T14:00:00Z")
                    })
                    add(buildJsonObject {
                        put("id", "t2"); put("title", "整理英语单词"); put("status", "done"); put("completed_at", "2026-11-28T10:00:00Z")
                    })
                    add(buildJsonObject {
                        put("id", "t3"); put("title", "预约体检"); put("status", "pending"); put("due_at", "2026-12-02")
                    })
                    add(buildJsonObject {
                        put("id", "t4"); put("title", "交水电费"); put("status", "pending"); put("due_at", "2026-11-29")
                    })
                },
            )
        }
        val diaries = listOf(
            DiaryEntry("life/diary/2026-12-01/a.md", LocalDate.of(2026, 12, 1), "周二推进顺利", "今天做完了很多题，很开心也很满足。", "r1"),
            DiaryEntry("life/diary/2026-11-29/b.md", LocalDate.of(2026, 11, 29), "上周日记录", "比较充实。", "r2"),
        )
        val widgets = listOf(
            LiveWidgetItem(id = "h1", type = "habit", title = "早起", streak = 6, lastCheckedDate = today.toString()),
            LiveWidgetItem(id = "p1", type = "pomodoro", title = "专注", focusMinutes = 25, completedToday = 3, completedDate = today.toString()),
        )
        val healthHistory = listOf(
            HealthDayMetrics(date = "2026-11-30", steps = 7000, sleepMinutes = 420, activeCalories = 300),
            HealthDayMetrics(date = "2026-12-01", steps = 9000, sleepMinutes = 480, activeCalories = 400),
        )
        val emptyHygiene = MemoryHygieneReport(14, emptyList(), emptyList(), emptyList())

        // Health OFF: zero health metrics leaked into snapshot or markdown
        val weekOff = PeriodicReviewEngine.buildLocalSnapshot(
            snapshotJson = snapshotJson,
            diaries = diaries,
            widgets = widgets,
            healthEnabled = false,
            healthHistory = healthHistory,
            hygieneReport = emptyHygiene,
            period = ReviewPeriod.THIS_WEEK,
            today = today,
        )
        assertEquals(listOf("写完算法作业"), weekOff.completedTodos)
        assertEquals(1, weekOff.pendingDueInPeriodCount)
        assertEquals(1, weekOff.overdueCount)
        assertEquals(50, weekOff.completionRatePercent)
        assertEquals(1, weekOff.diaryCount)
        assertEquals("积极充实", weekOff.dominantMood)
        assertEquals(1, weekOff.checkedTodayHabits)
        assertEquals(3, weekOff.pomodoroCompletedToday)
        assertFalse(weekOff.healthEnabled)
        assertEquals(0, weekOff.avgSteps)
        assertEquals(0, weekOff.avgSleepMinutes)
        assertFalse(PeriodicReviewEngine.formatLocalMarkdown(weekOff).contains("步"))

        // Health ON + LAST_7_DAYS includes both health days and both diaries
        val last7On = PeriodicReviewEngine.buildLocalSnapshot(
            snapshotJson = snapshotJson,
            diaries = diaries,
            widgets = widgets,
            healthEnabled = true,
            healthHistory = healthHistory,
            hygieneReport = emptyHygiene,
            period = ReviewPeriod.LAST_7_DAYS,
            today = today,
        )
        assertEquals(2, last7On.diaryCount)
        assertEquals(2, last7On.completedTodos.size)
        assertTrue(last7On.healthEnabled)
        assertEquals(2, last7On.healthDaysCount)
        assertEquals(8000, last7On.avgSteps)
        assertEquals(450, last7On.avgSleepMinutes)
        assertEquals(350, last7On.avgActiveCalories)
        assertTrue(PeriodicReviewEngine.formatLocalMarkdown(last7On).contains("8000 步"))
    }

    fun testSaveReviewAsDiaryAndRoundTripRead() {
        val real = instrumentation.targetContext
        val tempRoot = File(real.cacheDir, "r21-diary-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = tempRoot
        }
        try {
            val store = LocalStore(isolated)
            val today = LocalDate.of(2026, 12, 2)
            val snap = PeriodicReviewEngine.buildLocalSnapshot(
                snapshotJson = JsonObject(mapOf("todos" to JsonArray(emptyList()))),
                diaries = emptyList(),
                widgets = emptyList(),
                healthEnabled = false,
                healthHistory = emptyList(),
                hygieneReport = MemoryHygieneReport(14, emptyList(), emptyList(), emptyList()),
                period = ReviewPeriod.THIS_WEEK,
                today = today,
            )
            val saved = PeriodicReviewEngine.saveReviewAsDiary(
                store = store,
                snap = snap,
                aiReviewMarkdown = "### 一、周期亮点\n坚持记录并保持良好节奏。",
                today = today,
            )
            assertTrue(saved.path.startsWith("life/diary/2026-12-02/review-"))
            val allDiaries = diaryEntries(store)
            assertEquals(1, allDiaries.size)
            assertEquals(PeriodicReviewEngine.formatDiaryTitle(snap), allDiaries[0].title)
            assertTrue(allDiaries[0].body.contains("## AI 深度复盘"))
            assertTrue(allDiaries[0].body.contains("坚持记录并保持良好节奏"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
