package ai.pa.android.local

import ai.pa.android.R
import android.graphics.BitmapFactory
import android.test.InstrumentationTestCase
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

@Suppress("DEPRECATION")
class TimetableWidgetsTest : InstrumentationTestCase() {

    private fun sampleConfig(courseCountToday: Int = 2, dayOfWeek: Int = 1): TimetableConfig {
        val slots = listOf(
            TimetableSectionSlot(1, "08:00", "08:45"),
            TimetableSectionSlot(2, "08:55", "09:40"),
            TimetableSectionSlot(3, "10:00", "10:45"),
            TimetableSectionSlot(4, "10:55", "11:40"),
            TimetableSectionSlot(5, "14:00", "14:45"),
            TimetableSectionSlot(6, "14:55", "15:40"),
            TimetableSectionSlot(7, "16:00", "16:45"),
            TimetableSectionSlot(8, "16:55", "17:40"),
            TimetableSectionSlot(9, "19:00", "19:45"),
            TimetableSectionSlot(10, "19:55", "20:40"),
            TimetableSectionSlot(11, "20:50", "21:35"),
            TimetableSectionSlot(12, "21:40", "22:25"),
        )
        val courses = (0 until courseCountToday).map { idx ->
            val startNode = (idx * 2 + 1).coerceAtMost(11)
            TimetableCourseEntry(
                id = "c_$idx",
                name = "课程${idx + 1}·计算机科学基础",
                room = "教A-${201 + idx}",
                teacher = "张老师",
                dayOfWeek = dayOfWeek,
                startNode = startNode,
                step = 2,
                startWeek = 1,
                endWeek = 16,
                weekType = 0,
            )
        }
        return TimetableConfig(
            termName = "2026秋季学期",
            startDate = "2026-08-31",
            maxWeek = 16,
            maxNodes = 12,
            showWeekend = false,
            timeSlots = slots,
            courses = courses,
            widgetTheme = "light",
        )
    }

    fun testComputeWidgetBitmapSizePreservesAspectAndRespectsPixelCap() {
        val (liveW, liveH) = TimetableWidgets.computeWidgetBitmapSize(
            minWidthDp = 330,
            maxHeightDp = 340,
            density = 3.0f,
            defaultWdp = 330,
            defaultHdp = 340,
            maxPixels = TimetableWidgets.MAX_LIVE_BITMAP_PIXELS,
        )
        assertTrue(liveW >= 240 && liveH >= 140)
        assertTrue(liveW * liveH <= TimetableWidgets.MAX_LIVE_BITMAP_PIXELS.toInt() + 1500)
        val ratio = liveW.toFloat() / liveH.toFloat()
        assertTrue("Expected near-square ratio, got $ratio", ratio in 0.90f..1.05f)

        val (prevW, prevH) = TimetableWidgets.computeWidgetBitmapSize(
            minWidthDp = 0,
            maxHeightDp = 0,
            density = 2.75f,
            defaultWdp = 320,
            defaultHdp = 175,
            maxPixels = TimetableWidgets.MAX_PREVIEW_BITMAP_PIXELS,
        )
        assertTrue(prevW * prevH <= TimetableWidgets.MAX_PREVIEW_BITMAP_PIXELS.toInt() + 1500)
        assertTrue(prevW > prevH)
    }

    fun testComputeNextWidgetRefreshAtMillisTransitions() {
        val zone = ZoneId.of("Asia/Shanghai")
        val empty = sampleConfig(courseCountToday = 0)
        assertNull(TimetableWidgets.computeNextWidgetRefreshAtMillis(empty, ZonedDateTime.of(2026, 9, 7, 7, 0, 0, 0, zone)))

        // 2026-09-07 is Monday (dayOfWeek = 1)
        val cfg = sampleConfig(courseCountToday = 2, dayOfWeek = 1)

        // Before first class at 07:30 -> step tick (07:40) or class start (08:00)
        val morning = ZonedDateTime.of(2026, 9, 7, 7, 30, 0, 0, zone)
        val morningNext = TimetableWidgets.computeNextWidgetRefreshAtMillis(cfg, morning)
        assertNotNull(morningNext)
        assertEquals(ZonedDateTime.of(2026, 9, 7, 7, 40, 0, 0, zone).toInstant().toEpochMilli(), morningNext)

        // During first class at 08:20 -> class end (09:40)
        val during = ZonedDateTime.of(2026, 9, 7, 8, 20, 0, 0, zone)
        val duringNext = TimetableWidgets.computeNextWidgetRefreshAtMillis(cfg, during)
        assertEquals(ZonedDateTime.of(2026, 9, 7, 9, 40, 0, 0, zone).toInstant().toEpochMilli(), duringNext)

        // After all classes at 21:00 -> next day 00:01
        val night = ZonedDateTime.of(2026, 9, 7, 21, 0, 0, 0, zone)
        val nightNext = TimetableWidgets.computeNextWidgetRefreshAtMillis(cfg, night)
        assertEquals(ZonedDateTime.of(2026, 9, 8, 0, 1, 0, 0, zone).toInstant().toEpochMilli(), nightNext)
    }

    fun testRenderTodayAndWeekBitmapsWithOverflowAndThemes() {
        val base = sampleConfig(courseCountToday = 6, dayOfWeek = 1)
        val now = LocalDateTime.of(2026, 9, 7, 7, 50)
        val todayDate = LocalDate.of(2026, 9, 7)

        for (theme in listOf("light", "dark", "glass")) {
            val themed = base.copy(widgetTheme = theme)
            val todayBmp = TimetableWidgets.renderTodayBitmap(themed, 820, 460, now)
            assertEquals(820, todayBmp.width)
            assertEquals(460, todayBmp.height)
            todayBmp.recycle()

            val weekBmp = TimetableWidgets.renderWeekBitmap(themed, 640, 650, todayDate)
            assertEquals(640, weekBmp.width)
            assertEquals(650, weekBmp.height)
            weekBmp.recycle()

            val inAppToday = TimetableWidgets.renderInAppPreviewBitmap(themed, weekMode = false)
            assertTrue(inAppToday.width > 0 && inAppToday.height > 0)
            inAppToday.recycle()
        }
    }

    fun testPlacementStatusAndPreviewRemoteViewsDoNotCrash() {
        val ctx = instrumentation.targetContext
        val status = TimetableWidgets.placementStatus(ctx)
        assertTrue(status.todayCount >= 0 && status.weekCount >= 0)

        val cfg = sampleConfig(courseCountToday = 3, dayOfWeek = 1)
        val todayRv = TimetableWidgets.buildPreviewRemoteViews(ctx, cfg, weekMode = false)
        assertNotNull(todayRv)
        val weekRv = TimetableWidgets.buildPreviewRemoteViews(ctx, cfg, weekMode = true)
        assertNotNull(weekRv)
    }

    fun testExpandSemesterSessionsFiltersPastDaysAndRespectsOddEvenWeeks() {
        val base = sampleConfig(courseCountToday = 0)
        // startDate = 2026-08-31 (Monday of Week 1)
        // Odd week course on Monday (weeks 1..4) and Even week course on Wednesday (weeks 1..4)
        val monOdd = TimetableCourseEntry(
            id = "odd_mon",
            name = "高等数学",
            room = "A201",
            teacher = "李老师",
            dayOfWeek = 1,
            startNode = 1,
            step = 2,
            startWeek = 1,
            endWeek = 4,
            weekType = 1, // odd
        )
        val wedEven = TimetableCourseEntry(
            id = "even_wed",
            name = "大学物理",
            room = "B305",
            dayOfWeek = 3,
            startNode = 3,
            step = 2,
            startWeek = 1,
            endWeek = 4,
            weekType = 2, // even
        )
        val cfg = base.copy(maxWeek = 4, courses = listOf(monOdd, wedEven))

        // fromDate = 2026-09-09 (Wednesday of Week 2)
        val fromDate = LocalDate.of(2026, 9, 9)
        val sessions = TimetableCalendarSync.expandSemesterSessions(cfg, fromDate)

        // Expected: Week 2 Wed (2026-09-09), Week 3 Mon (2026-09-14), Week 4 Wed (2026-09-23)
        assertEquals(3, sessions.size)
        assertEquals(LocalDate.of(2026, 9, 9), sessions[0].date)
        assertEquals("大学物理", sessions[0].entry.name)
        assertEquals(LocalDate.of(2026, 9, 14), sessions[1].date)
        assertEquals("高等数学", sessions[1].entry.name)
        assertEquals(LocalDate.of(2026, 9, 23), sessions[2].date)
        assertEquals("大学物理", sessions[2].entry.name)
    }

    fun testBuildCalendarEventDescriptionIncludesSyncMarker() {
        val cfg = sampleConfig(courseCountToday = 1, dayOfWeek = 1)
        val date = LocalDate.of(2026, 9, 7)
        val session = TimetableCalculator.sessionsForDate(cfg, date).first()
        val desc = TimetableCalendarSync.buildCalendarEventDescription(session, "2026秋季学期")
        assertTrue(desc.contains("第2周"))
        assertTrue(desc.contains("第1-2节"))
        assertTrue(desc.contains("教师：张老师"))
        assertTrue(desc.contains("2026秋季学期"))
        assertTrue(desc.contains(TimetableCalendarSync.SYNC_MARKER))
    }

    fun testBuildOngoingNotificationContentAllStates() {
        val empty = sampleConfig(courseCountToday = 0)
        val emptyContent = TimetableOngoingNotification.buildNotificationContent(empty, LocalDateTime.of(2026, 9, 7, 8, 0))
        assertTrue(emptyContent.title.contains("尚未导入"))

        // Monday 2026-09-07 has 2 classes (08:00-09:40, 10:00-11:40)
        val cfg = sampleConfig(courseCountToday = 2, dayOfWeek = 1)
        val upcoming = TimetableOngoingNotification.buildNotificationContent(cfg, LocalDateTime.of(2026, 9, 7, 7, 45))
        assertTrue(upcoming.title.contains("15分后"))
        assertTrue(upcoming.expandedText.contains("08:00-09:40"))
        assertTrue(upcoming.expandedText.contains("10:00-11:40"))

        val ongoing = TimetableOngoingNotification.buildNotificationContent(cfg, LocalDateTime.of(2026, 9, 7, 8, 30))
        assertTrue(ongoing.title.contains("上课中"))

        val afterLast = TimetableOngoingNotification.buildNotificationContent(cfg, LocalDateTime.of(2026, 9, 7, 20, 0))
        assertTrue(afterLast.title.contains("明日预告"))

        // Tuesday 2026-09-08 has no classes
        val freeDay = TimetableOngoingNotification.buildNotificationContent(cfg, LocalDateTime.of(2026, 9, 8, 9, 0))
        assertTrue(freeDay.title.contains("今日无课"))
    }

    fun testPreviewDrawablesLoadAsBitmaps() {
        val res = instrumentation.targetContext.resources
        val todayBmp = BitmapFactory.decodeResource(res, R.drawable.widget_preview_timetable_today)
        assertNotNull(todayBmp)
        assertTrue(todayBmp.width >= 320 && todayBmp.height >= 160)
        todayBmp.recycle()

        val weekBmp = BitmapFactory.decodeResource(res, R.drawable.widget_preview_timetable_week)
        assertNotNull(weekBmp)
        assertTrue(weekBmp.width >= 320 && weekBmp.height >= 320)
        weekBmp.recycle()
    }
}
