package ai.pa.android.local

import ai.pa.android.R
import android.graphics.BitmapFactory
import android.test.InstrumentationTestCase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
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

    private fun todoRow(
        id: String,
        title: String,
        dueAt: String = "",
        due: String = "",
        status: String = "pending",
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("title", title)
        put("due_at", dueAt)
        put("due", due)
        put("status", status)
    }

    fun testTodoPlannerBucketsTimedAllDayOverdueAndUndated() {
        val raw = listOf(
            todoRow("t_done", "已完成任务", dueAt = "2026-09-07 15:00", status = "done"),
            todoRow("t_timed_late", "提交实验报告", dueAt = "2026-09-07 18:30"),
            todoRow("t_timed_early", "教务网选课", dueAt = "2026-09-07 09:50"),
            todoRow("t_allday", "取快递", dueAt = "2026-09-07"),
            todoRow("t_overdue_day", "补签实验课", dueAt = "2026-09-05"),
            todoRow("t_overdue_time", "早间晨会", dueAt = "2026-09-07 08:15"),
            todoRow("t_undated", "整理高数笔记"),
        )
        val today = LocalDate.of(2026, 9, 7)
        val nowTime = LocalTime.of(9, 0)
        val parsed = TimetableTodoPlanner.parsePendingTodos(raw, today, nowTime)

        assertEquals(6, parsed.size)
        val weekDates = (1..7).map { today.plusDays((it - 1).toLong()) }.toSet()
        val plan = TimetableTodoPlanner.planForDayAndWeek(parsed, today, weekDates)

        assertEquals(listOf("t_timed_early", "t_timed_late"), plan.timedForDate.map { it.id })
        assertEquals(listOf("t_allday"), plan.allDayForDate.map { it.id })
        assertEquals(listOf("t_overdue_day", "t_overdue_time"), plan.overdue.map { it.id })
        assertEquals(listOf("t_undated"), plan.undated.map { it.id })
        assertFalse(plan.calendarEligible.any { it.id == "t_undated" })
        assertEquals(5, plan.calendarEligible.size)
        assertTrue(plan.weekDated[today].orEmpty().any { it.id == "t_overdue_day" })
    }

    fun testTodoCalendarDescriptionAndRefreshScheduleIncludeTimedTodos() {
        val zone = ZoneId.of("Asia/Shanghai")
        val emptyCourses = sampleConfig(courseCountToday = 0)
        val raw = listOf(
            todoRow("t1", "组会汇报", dueAt = "2026-09-07 14:30"),
        )
        val now = ZonedDateTime.of(2026, 9, 7, 13, 50, 0, 0, zone)
        val nextMillis = TimetableWidgets.computeNextWidgetRefreshAtMillis(emptyCourses, now, raw)
        assertNotNull(nextMillis)
        // 40 minutes before 14:30 -> 10-min countdown step tick at 14:00
        assertEquals(ZonedDateTime.of(2026, 9, 7, 14, 0, 0, 0, zone).toInstant().toEpochMilli(), nextMillis)

        val item = TimetableTodoPlanner.parsePendingTodos(raw, LocalDate.of(2026, 9, 7), LocalTime.of(13, 50), zone).first()
        val desc = TimetableCalendarSync.buildTodoCalendarEventDescription(item)
        assertTrue(desc.contains("14:30"))
        assertTrue(desc.contains(TimetableCalendarSync.TODO_SYNC_MARKER))
    }

    fun testOngoingNotificationInterleavesCoursesAndTodos() {
        val cfg = sampleConfig(courseCountToday = 2, dayOfWeek = 1)
        val raw = listOf(
            todoRow("t1", "交作业", dueAt = "2026-09-07 09:50"),
            todoRow("t2", "补交问卷", dueAt = "2026-09-06"),
            todoRow("t3", "买电池"),
        )
        val content = TimetableOngoingNotification.buildNotificationContent(
            cfg,
            LocalDateTime.of(2026, 9, 7, 7, 45),
            rawTodos = raw,
        )
        assertTrue(content.summaryText.contains("3项待办"))
        assertTrue(content.expandedText.contains("08:00-09:40"))
        assertTrue(content.expandedText.contains("[待办 09:50] 交作业"))
        assertTrue(content.expandedText.contains("[逾期 9/6] 补交问卷"))
        assertTrue(content.expandedText.contains("[待办] 买电池"))

        // Course-free Tuesday with timed todo should highlight todo directly
        val tuesday = TimetableOngoingNotification.buildNotificationContent(
            cfg,
            LocalDateTime.of(2026, 9, 8, 9, 0),
            rawTodos = listOf(todoRow("t4", "看牙医", dueAt = "2026-09-08 14:00")),
        )
        assertTrue(tuesday.title.contains("待办(1)：看牙医"))
        assertTrue(tuesday.expandedText.contains("[待办 14:00] 看牙医"))
    }

    fun testRenderTodayAndWeekBitmapsWithTodos() {
        val base = sampleConfig(courseCountToday = 2, dayOfWeek = 1)
        val raw = listOf(
            todoRow("t1", "提交报告", dueAt = "2026-09-07 12:30"),
            todoRow("t2", "实验室签字", dueAt = "2026-09-06"),
            todoRow("t3", "晚间复习", dueAt = "2026-09-09 19:00"),
            todoRow("t4", "借书还书"),
        )
        val now = LocalDateTime.of(2026, 9, 7, 8, 20)
        val today = LocalDate.of(2026, 9, 7)

        for (theme in listOf("light", "dark", "glass")) {
            val themed = base.copy(widgetTheme = theme)
            val todayBmp = TimetableWidgets.renderTodayBitmap(themed, 820, 460, now, rawTodos = raw)
            assertEquals(820, todayBmp.width)
            assertEquals(460, todayBmp.height)
            todayBmp.recycle()

            val weekBmp = TimetableWidgets.renderWeekBitmap(themed, 640, 650, today, rawTodos = raw)
            assertEquals(640, weekBmp.width)
            assertEquals(650, weekBmp.height)
            weekBmp.recycle()
        }
    }

    fun testOngoingNotificationLiveCountdownBeforeAndDuringClassAndTodo() {
        val zone = ZoneId.of("Asia/Shanghai")
        val cfg = sampleConfig(courseCountToday = 2, dayOfWeek = 1)
        val raw = listOf(todoRow("t1", "买牛奶", dueAt = "2026-09-07 14:00"))

        // Before first class at 07:45 -> target 08:00 ("距上课")
        val before = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 7, 45),
            rawTodos = raw,
            zone = zone,
        )
        assertEquals("距上课", before.countdownLabel)
        assertEquals(ZonedDateTime.of(2026, 9, 7, 8, 0, 0, 0, zone).toInstant().toEpochMilli(), before.countdownTargetMillis)
        assertEquals("t1", before.quickCompleteTodoId)

        // During first class at 08:30 -> target 09:40 ("距下课")
        val during = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 8, 30),
            rawTodos = raw,
            zone = zone,
        )
        assertEquals("距下课", during.countdownLabel)
        assertEquals(ZonedDateTime.of(2026, 9, 7, 9, 40, 0, 0, zone).toInstant().toEpochMilli(), during.countdownTargetMillis)

        // Course-free Tuesday with timed todo at 14:00 -> target 14:00 ("距待办")
        val tuesdayTodo = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 8, 12, 0),
            rawTodos = listOf(todoRow("t2", "实验室开会", dueAt = "2026-09-08 14:00")),
            zone = zone,
        )
        assertEquals("距待办", tuesdayTodo.countdownLabel)
        assertEquals(ZonedDateTime.of(2026, 9, 8, 14, 0, 0, 0, zone).toInstant().toEpochMilli(), tuesdayTodo.countdownTargetMillis)

        // With countdown disabled -> null
        val disabled = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 7, 45),
            rawTodos = raw,
            displayConfig = OngoingDisplayConfig(showLiveCountdown = false),
            zone = zone,
        )
        assertNull(disabled.countdownTargetMillis)
        assertEquals("", disabled.countdownLabel)
    }

    fun testOngoingNotificationDisplayModesAndInboxStyle() {
        val cfg = sampleConfig(courseCountToday = 2, dayOfWeek = 1)
        val raw = listOf(
            todoRow("t1", "交作业", dueAt = "2026-09-07 09:50"),
            todoRow("t2", "整理资料"),
        )

        val coursesOnly = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 7, 45),
            rawTodos = raw,
            displayConfig = OngoingDisplayConfig(displayMode = "courses_only"),
        )
        assertNull(coursesOnly.quickCompleteTodoId)
        assertFalse(coursesOnly.expandedText.contains("交作业"))
        assertTrue(coursesOnly.inboxLines.size == 2)

        val todosOnly = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 7, 45),
            rawTodos = raw,
            displayConfig = OngoingDisplayConfig(displayMode = "todos_only"),
        )
        assertEquals("t1", todosOnly.quickCompleteTodoId)
        assertFalse(todosOnly.expandedText.contains("08:00-09:40"))
        assertTrue(todosOnly.title.contains("待办(2)：交作业"))
        assertEquals(2, todosOnly.inboxLines.size)

        val hideUndated = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 7, 45),
            rawTodos = listOf(todoRow("t_u", "长期无期限")),
            displayConfig = OngoingDisplayConfig(showUndatedTodos = false),
        )
        assertNull(hideUndated.quickCompleteTodoId)
        assertFalse(hideUndated.expandedText.contains("长期无期限"))

        val hideDetails = TimetableOngoingNotification.buildNotificationContent(
            config = cfg,
            now = LocalDateTime.of(2026, 9, 7, 7, 45),
            displayConfig = OngoingDisplayConfig(showRoomAndTeacher = false),
        )
        assertFalse(hideDetails.expandedText.contains("教A-201"))
        assertFalse(hideDetails.expandedText.contains("张老师"))
    }
}
