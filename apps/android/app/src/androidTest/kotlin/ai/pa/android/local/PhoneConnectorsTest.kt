package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

@Suppress("DEPRECATION")
class PhoneConnectorsTest : InstrumentationTestCase() {
    fun testAllConnectorsDefaultOffAndZeroSilentContext() = runBlocking {
        val real = instrumentation.targetContext
        val prefix = "r7-conn-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val mgr = PhoneConnectorsManager(isolated)
            val cfg = mgr.settings.load()
            assertFalse(cfg.calendarEnabled)
            assertFalse(cfg.calendarWriteEnabled)
            assertFalse(cfg.usageStatsEnabled)
            assertFalse(cfg.xiaomiHealthEnabled)
            // When connectors are OFF, main chat receives zero private phone data, while still knowing built-in connectors exist.
            assertEquals("", mgr.chatContextFor("今天日历有什么安排？手机用了多久？小米健康步数多少？", emptyList()))
            val manifestOff = mgr.statusSummaryPrompt()
            assertTrue(manifestOff.contains("系统日历：未开启"))
            assertTrue(manifestOff.contains("手机应用使用统计：未开启"))
            assertTrue(manifestOff.contains("小米运动健康：未开启"))
            // Turning usage stats on makes both manifest and "应用使用情况呢？" reflect it immediately.
            mgr.settings.setUsageStats(true)
            assertTrue(mgr.statusSummaryPrompt().contains("手机应用使用统计：已"))
            assertTrue(mgr.chatContextFor("应用使用情况呢？", emptyList()).contains("手机应用使用统计"))
            assertTrue(mgr.chatContextFor("目前已经连接了什么应用了？", emptyList()).contains("手机应用使用统计"))
        } finally {
            real.deleteSharedPreferences("$prefix-phone_connectors_v1")
        }
    }

    fun testCalendarTodoConflictDetectionAndUsageInsight() {
        val zone = ZoneId.systemDefault()
        val start = LocalDateTime.of(2026, 11, 26, 14, 0).atZone(zone).toInstant().toEpochMilli()
        val end = LocalDateTime.of(2026, 11, 26, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val events = listOf(
            CalendarEventItem(1L, "算法课", start, end, allDay = false, calendarName = "学习日历"),
            CalendarEventItem(2L, "全天考试周", start, end, allDay = true, calendarName = "学习日历"),
        )
        val todos = listOf(
            buildJsonObject { put("id", "t1"); put("title", "交实验报告"); put("status", "pending"); put("due_at", "2026-11-26 14:15") },
            buildJsonObject { put("id", "t2"); put("title", "已完成事项"); put("status", "done"); put("due_at", "2026-11-26 14:20") },
            buildJsonObject { put("id", "t3"); put("title", "晚上跑步"); put("status", "pending"); put("due_at", "2026-11-26 20:00") },
        )
        val conflicts = SystemCalendarConnector.detectConflicts(events, todos, zone)
        assertEquals(1, conflicts.size)
        assertEquals("t1", conflicts[0].todoId)
        assertTrue(conflicts[0].reason.contains("算法课"))

        val insight = AppUsageConnector.buildUsageInsight(
            320,
            listOf(AppUsageItem("com.example.video", "哔哩哔哩", 145), AppUsageItem("com.example.chat", "微信", 80)),
        )
        assertTrue(insight.contains("5 小时 20 分钟"))
        assertTrue(insight.contains("哔哩哔哩"))

        // Event-based foreground accumulator must stay strictly within window & close on screen off.
        val t0 = 1_700_000_000_000L
        val m = 60_000L
        val rawEvents = listOf(
            AppUsageConnector.RawUsageEvent("com.tencent.mm", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, t0 + 10 * m),
            AppUsageConnector.RawUsageEvent("com.tencent.mm", android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED, t0 + 35 * m),
            AppUsageConnector.RawUsageEvent("tv.danmaku.bili", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, t0 + 40 * m),
            AppUsageConnector.RawUsageEvent("", android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE, t0 + 60 * m),
            AppUsageConnector.RawUsageEvent("com.miui.home", android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED, t0 + 65 * m),
        )
        val fg = AppUsageConnector.computeForegroundMillis(rawEvents, t0, t0 + 120 * m)
        assertEquals(25 * m, fg["com.tencent.mm"])
        assertEquals(20 * m, fg["tv.danmaku.bili"])
        assertNull(fg["com.miui.home"])
        assertEquals("微信", AppUsageConnector.resolveAppLabel(null, "com.tencent.mm"))
        assertEquals("哔哩哔哩", AppUsageConnector.resolveAppLabel(null, "tv.danmaku.bili"))
        assertEquals("抖音", AppUsageConnector.resolveAppLabel(null, "com.ss.android.ugc.aweme"))
    }

    fun testXiaomiHealthCsvAndJsonImportAndDisconnectCleanup() = runBlocking {
        val real = instrumentation.targetContext
        val prefix = "r7-mi-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val csv = "日期,步数,睡眠分钟,心率,热量\n2026-11-25,7420,435,68,310\n2026-11-26,8650,450,64,390"
            val multiCsv = XiaomiHealthConnector.parseXiaomiHealthExportMultiDay("mi_fitness_daily.csv", csv)
            assertEquals(2, multiCsv.size)
            assertEquals("2026-11-25", multiCsv[0].date)
            assertEquals(7420, multiCsv[0].steps)
            assertEquals("2026-11-26", multiCsv[1].date)
            assertEquals(8650, multiCsv[1].steps)
            assertEquals(450, multiCsv[1].sleepMinutes)
            assertEquals(64, multiCsv[1].heartRateBpm)
            assertEquals(390, multiCsv[1].activeCalories)

            val jsonStr = """[{"date":"2026-11-25","steps":7420,"sleep_minutes":435},{"date":"2026-11-26","steps":9120,"sleep_minutes":465,"heart_rate":62,"calories":420}]"""
            val multiJson = XiaomiHealthConnector.parseXiaomiHealthExportMultiDay("xiaomi.json", jsonStr)
            assertEquals(2, multiJson.size)
            assertEquals(9120, multiJson.last().steps)

            val mgr = PhoneConnectorsManager(isolated)
            mgr.settings.setXiaomiHealth(true)
            mgr.settings.saveHealthHistory(multiJson)
            val ctx = mgr.chatContextFor("分析小米健康的近两天数据", emptyList())
            assertTrue(ctx.contains("2026-11-25"))
            assertTrue(ctx.contains("7420"))
            assertTrue(ctx.contains("2026-11-26"))
            assertTrue(ctx.contains("9120"))
            assertTrue(ctx.contains("7 小时 45 分钟"))

            // Disconnecting immediately wipes imported cache and stops chat context injection.
            mgr.settings.setXiaomiHealth(false)
            assertNull(mgr.settings.loadImportedHealth())
            assertEquals("", mgr.chatContextFor("看看我今天小米健康步数和睡眠", emptyList()))
        } finally {
            real.deleteSharedPreferences("$prefix-phone_connectors_v1")
        }
    }
}
