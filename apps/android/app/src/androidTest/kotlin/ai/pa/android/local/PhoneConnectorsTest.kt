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
            val mCsv = XiaomiHealthConnector.parseXiaomiHealthExport("mi_fitness_daily.csv", csv)
            assertEquals("2026-11-26", mCsv.date)
            assertEquals(8650, mCsv.steps)
            assertEquals(450, mCsv.sleepMinutes)
            assertEquals(64, mCsv.heartRateBpm)
            assertEquals(390, mCsv.activeCalories)

            val jsonStr = """[{"date":"2026-11-26","steps":9120,"sleep_minutes":465,"heart_rate":62,"calories":420}]"""
            val mJson = XiaomiHealthConnector.parseXiaomiHealthExport("xiaomi.json", jsonStr)
            assertEquals(9120, mJson.steps)
            assertEquals(465, mJson.sleepMinutes)

            val mgr = PhoneConnectorsManager(isolated)
            mgr.settings.setXiaomiHealth(true)
            mgr.settings.saveImportedHealth(mJson)
            val ctx = mgr.chatContextFor("看看我今天小米健康步数和睡眠", emptyList())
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
