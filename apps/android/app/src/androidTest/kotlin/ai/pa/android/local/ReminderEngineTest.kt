package ai.pa.android.local

import android.test.InstrumentationTestCase
import java.time.ZoneId
import java.time.ZonedDateTime

@Suppress("DEPRECATION")
class ReminderEngineTest : InstrumentationTestCase() {
    private val zone = ZoneId.of("Asia/Shanghai")
    // 2026-11-22 is Sunday
    private val baseNow = ZonedDateTime.of(2026, 11, 22, 10, 0, 0, 0, zone)

    fun testTodoLeadTimeAndSnoozeComputation() {
        val exact = ReminderEngine.computeTodoTrigger("2026-11-22 14:30", "今天下午2点半", "提前30分钟", baseNow)
        assertNotNull(exact.triggerAt)
        assertEquals("2026-11-22 14:00", ReminderEngine.formatTriggerLabel(exact.triggerAt!!))
        assertFalse(exact.usedDefaultTime)

        val oneHour = ReminderEngine.computeTodoTrigger("2026-11-23 09:00", "明天9点", "提前 1 小时", baseNow)
        assertEquals("2026-11-23 08:00", ReminderEngine.formatTriggerLabel(oneHour.triggerAt!!))

        val dateOnlyDefault = ReminderEngine.computeTodoTrigger("2026-11-23", "明天", "", baseNow)
        assertEquals("2026-11-23 09:00", ReminderEngine.formatTriggerLabel(dateOnlyDefault.triggerAt!!))
        assertTrue(dateOnlyDefault.usedDefaultTime)

        val dateOnlyExplicitClock = ReminderEngine.computeTodoTrigger("2026-11-23", "明天", "08:15", baseNow)
        assertEquals("2026-11-23 08:15", ReminderEngine.formatTriggerLabel(dateOnlyExplicitClock.triggerAt!!))
        assertFalse(dateOnlyExplicitClock.usedDefaultTime)

        val past = ReminderEngine.computeTodoTrigger("2026-11-22 09:00", "今天9点", "", baseNow)
        assertNull(past.triggerAt)
        assertTrue(past.reasonIfUnscheduled.contains("已过"))

        val snoozeTarget = baseNow.plusMinutes(15).toInstant().toEpochMilli()
        val snoozed = ReminderEngine.computeTodoTrigger("2026-11-22 09:00", "今天9点", "", baseNow, snoozeTarget)
        assertNotNull(snoozed.triggerAt)
        assertEquals("2026-11-22 10:15", ReminderEngine.formatTriggerLabel(snoozed.triggerAt!!))

        // Legacy relative-duration todo without due_at anchors to created_at (never endlessly rolls forward)
        val createdTwoMinsBefore = baseNow.minusMinutes(5).toInstant().toString()
        val legacyExpired = ReminderEngine.computeTodoTrigger("", "两分钟后", "", baseNow, null, createdTwoMinsBefore)
        assertNull(legacyExpired.triggerAt)
        assertTrue(legacyExpired.reasonIfUnscheduled.contains("已过"))

        val createdJustNow = baseNow.toInstant().toString()
        val legacyActive = ReminderEngine.computeTodoTrigger("", "两分钟后", "", baseNow, null, createdJustNow)
        assertNotNull(legacyActive.triggerAt)
        assertEquals("2026-11-22 10:02", ReminderEngine.formatTriggerLabel(legacyActive.triggerAt!!))
    }

    fun testScheduleCadencesDailyWeeklyMonthlyAndInterval() {
        val noQuiet = QuietHoursConfig(enabled = false)

        val dailyLaterToday = ReminderEngine.computeNextScheduleTrigger("每天 21:30", baseNow, noQuiet)
        assertEquals("2026-11-22 21:30", ReminderEngine.formatTriggerLabel(dailyLaterToday.first!!))
        assertFalse(dailyLaterToday.second)

        val dailyTomorrow = ReminderEngine.computeNextScheduleTrigger("每天上午 9:00", baseNow, noQuiet)
        assertEquals("2026-11-23 09:00", ReminderEngine.formatTriggerLabel(dailyTomorrow.first!!))

        val weeklyMonday = ReminderEngine.computeNextScheduleTrigger("每周一 08:30", baseNow, noQuiet)
        assertEquals("2026-11-23 08:30", ReminderEngine.formatTriggerLabel(weeklyMonday.first!!))

        val monthly = ReminderEngine.computeNextScheduleTrigger("每月15号 10:00", baseNow, noQuiet)
        assertEquals("2026-12-15 10:00", ReminderEngine.formatTriggerLabel(monthly.first!!))

        val interval = ReminderEngine.computeNextScheduleTrigger("每 30 分钟", baseNow, noQuiet)
        assertEquals("2026-11-22 10:30", ReminderEngine.formatTriggerLabel(interval.first!!))
    }

    fun testQuietHoursDeferralOvernightAndDaytime() {
        val overnight = QuietHoursConfig(enabled = true, start = "23:00", end = "07:00")

        // 23:30 inside overnight quiet hours -> deferred to next day 07:00
        val lateNight = ReminderEngine.computeNextScheduleTrigger("每天 23:30", baseNow, overnight)
        assertEquals("2026-11-23 07:00", ReminderEngine.formatTriggerLabel(lateNight.first!!))
        assertTrue(lateNight.second)

        // 06:30 inside overnight quiet hours -> deferred to same day 07:00
        val earlyMorning = ReminderEngine.computeNextBriefingTrigger("06:30", baseNow, overnight)
        assertEquals("2026-11-23 07:00", ReminderEngine.formatTriggerLabel(earlyMorning.first!!))
        assertTrue(earlyMorning.second)

        // 08:00 outside overnight quiet hours -> kept at 08:00
        val normalMorning = ReminderEngine.computeNextBriefingTrigger("08:00", baseNow, overnight)
        assertEquals("2026-11-23 08:00", ReminderEngine.formatTriggerLabel(normalMorning.first!!))
        assertFalse(normalMorning.second)

        // Same-day quiet range: 12:00-14:00
        val middayQuiet = QuietHoursConfig(enabled = true, start = "12:00", end = "14:00")
        val noonSchedule = ReminderEngine.computeNextScheduleTrigger("每天 12:30", baseNow, middayQuiet)
        assertEquals("2026-11-22 14:00", ReminderEngine.formatTriggerLabel(noonSchedule.first!!))
        assertTrue(noonSchedule.second)
    }

    fun testDedupKeyBucketsByMinute() {
        val t1 = ZonedDateTime.of(2026, 11, 22, 14, 0, 5, 0, zone).toInstant().toEpochMilli()
        val t2 = ZonedDateTime.of(2026, 11, 22, 14, 0, 45, 0, zone).toInstant().toEpochMilli()
        val t3 = ZonedDateTime.of(2026, 11, 22, 14, 1, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(
            ReminderEngine.dedupKey(ReminderKind.TODO, "t1", t1),
            ReminderEngine.dedupKey(ReminderKind.TODO, "t1", t2),
        )
        assertFalse(
            ReminderEngine.dedupKey(ReminderKind.TODO, "t1", t1) ==
                ReminderEngine.dedupKey(ReminderKind.TODO, "t1", t3),
        )
    }
}
