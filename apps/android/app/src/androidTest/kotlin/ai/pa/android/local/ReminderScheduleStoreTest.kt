package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

@Suppress("DEPRECATION")
class ReminderScheduleStoreTest : InstrumentationTestCase() {
    private lateinit var root: File
    private lateinit var context: Context

    override fun setUp() {
        super.setUp()
        val app = instrumentation.targetContext
        root = File(app.cacheDir, "reminder-store-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("${root.name}-$name", mode)
        }
    }

    override fun tearDown() {
        try {
            val app = instrumentation.targetContext
            listOf("reminder_settings", "briefing_preferences").forEach {
                app.deleteSharedPreferences("${root.name}-$it")
            }
            root.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testScheduleActivationAutoExecuteToggleAndBackupRoundTrip() {
        val store = LocalStore(context)
        val id = store.createSchedule(
            title = "每日晚间复盘",
            schedule = "每天 21:00",
            prompt = "梳理今日完成的重点事项",
            domain = "life",
            status = "active",
            autoExecute = false,
        )
        val created = store.snapshot().rows("schedules").single()
        assertEquals("active", created.str("status"))
        assertEquals("false", created.str("auto_execute"))

        store.updateSchedule(id, status = "paused", autoExecute = true)
        val updated = store.snapshot().rows("schedules").single()
        assertEquals("paused", updated.str("status"))
        assertEquals("true", updated.str("auto_execute"))

        store.recordScheduleTrigger(id, "2026-11-22 21:00", "自动执行完成", "今日共完成 3 项任务")
        val logged = store.snapshot().rows("schedules").single()
        assertEquals("2026-11-22 21:00", logged.str("last_triggered_at"))
        assertEquals("自动执行完成", logged.str("last_outcome"))
        assertEquals("今日共完成 3 项任务", logged.str("last_result_preview"))

        // StateValidator + BackupArchive must validate active/paused + auto_execute cleanly.
        val zipBytes = ByteArrayOutputStream().also {
            BackupArchive.write(it, store.exportFiles(), "0.5.29")
        }.toByteArray()
        val preview = BackupArchive.preview(zipBytes.inputStream())
        assertEquals(0, preview.planInspection?.blockedPending)
    }

    fun testBriefingMasterSwitchAndQuietHoursInSyncPlanning() {
        val store = LocalStore(context)
        val now = ZonedDateTime.of(2026, 11, 22, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
        BriefingPreferences(context).save("morning", BriefingPreference("关注行业新闻", true, "06:30"))
        BriefingPreferences(context).save("evening", BriefingPreference("晚间复盘", true, "23:30"))
        val scheduleId = store.createSchedule("晚间总结", "每天 23:15", "总结今日事项", "life", status = "active", autoExecute = false)
        val todoId = store.addTodo("提交周报", "今天下午5点", dueAt = "2026-11-22 17:00", reminderText = "提前30分钟")

        val settings = ReminderSettings(context)
        // Default: briefingEnabled = false -> no briefing candidate plans!
        val offSummary = LocalReminderScheduler.syncAll(context, store, now = now, scheduleSystemAlarms = false)
        assertFalse(offSummary.config.briefingEnabled)
        assertFalse(offSummary.candidatePlans.containsKey("BRIEFING:morning"))
        assertFalse(offSummary.candidatePlans.containsKey("BRIEFING:evening"))
        assertTrue(offSummary.candidatePlans.containsKey("SCHEDULE:$scheduleId"))
        assertTrue(offSummary.candidatePlans.containsKey("TODO:$todoId"))
        assertEquals("2026-11-22 16:30", offSummary.candidatePlans["TODO:$todoId"]?.triggerLabel)

        // Turn ON briefing master switch + quiet hours (23:00-07:00)
        settings.save(
            ReminderConfig(
                briefingEnabled = true,
                briefingAutoExecute = false,
                quietHours = QuietHoursConfig(enabled = true, start = "23:00", end = "07:00"),
            ),
        )
        val onSummary = LocalReminderScheduler.syncAll(context, store, now = now, scheduleSystemAlarms = false)
        assertTrue(onSummary.config.briefingEnabled)
        val morningPlan = onSummary.candidatePlans["BRIEFING:morning"]!!
        val eveningPlan = onSummary.candidatePlans["BRIEFING:evening"]!!
        val schedulePlan = onSummary.candidatePlans["SCHEDULE:$scheduleId"]!!
        assertTrue(morningPlan.deferredByQuietHours)
        assertTrue(eveningPlan.deferredByQuietHours)
        assertTrue(schedulePlan.deferredByQuietHours)
        assertEquals("2026-11-23 07:00（安静时段顺延）", morningPlan.triggerLabel)
        assertEquals("2026-11-23 07:00（安静时段顺延）", eveningPlan.triggerLabel)
        assertEquals("2026-11-23 07:00（安静时段顺延）", schedulePlan.triggerLabel)
        assertFalse(morningPlan.autoExecute)
    }

    fun testPendingTimeDoesNotScheduleUntilLeadIsProvided() {
        val store = LocalStore(context)
        val now = ZonedDateTime.of(2026, 11, 22, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
        val id = store.addTodo("两天后做选择器", "两天后", reminderStatus = "pending_time", dueAt = "2026-11-24 10:00")
        val legacyId = store.addTodo("旧版聊天倒计时", "两天后", source = "user: 两天后提醒我", operationId = "legacy:todo:0", reminderStatus = "not_scheduled", dueAt = "2026-11-24")
        val waiting = LocalReminderScheduler.syncAll(context, store, now = now, scheduleSystemAlarms = false)
        assertFalse(waiting.candidatePlans.containsKey("TODO:$id"))
        assertFalse(waiting.candidatePlans.containsKey("TODO:$legacyId"))
        assertTrue(waiting.unscheduledReasons["TODO:$id"]!!.contains("待补充提醒"))
        assertTrue(waiting.unscheduledReasons["TODO:$legacyId"]!!.contains("待补充提醒"))

        store.updateTodoReminder(id, "提前1天")
        store.updateTodoReminder(legacyId, "提前1天")
        val planned = LocalReminderScheduler.syncAll(context, store, now = now, scheduleSystemAlarms = false)
        assertEquals("2026-11-23 10:00", planned.candidatePlans["TODO:$id"]?.triggerLabel)
        assertEquals("2026-11-23 09:00（默认）", planned.candidatePlans["TODO:$legacyId"]?.triggerLabel)
    }

    fun testReminderSettingsDedupAndLogs() {
        val settings = ReminderSettings(context)
        assertTrue(settings.recordFiredIfNew("TODO:abc:12345"))
        assertFalse(settings.recordFiredIfNew("TODO:abc:12345"))
        assertTrue(settings.hasFired("TODO:abc:12345"))

        settings.appendLog("待办", "提交周报", "已提醒", "提前30分钟")
        val logs = settings.recentLogs()
        assertEquals(1, logs.size)
        assertEquals("待办", logs.single().kind)
        assertEquals("提交周报", logs.single().title)
        assertEquals("已提醒", logs.single().outcome)
    }

    fun testForegroundReminderBusAndHighImportanceChannels() {
        InAppReminderBus.dismiss()
        assertNull(InAppReminderBus.current.value)

        val alert = InAppReminderAlert(
            id = "TODO:t1:1",
            kind = ReminderKind.TODO,
            itemId = "t1",
            title = "待办提醒 · 10分钟后打比赛",
            body = "截止：2026-11-22 17:10",
            navTarget = ReminderNavTarget(tab = 1),
            notificationId = 50001,
        )
        InAppReminderBus.emit(alert)
        assertEquals(alert, InAppReminderBus.current.value)

        // Dismissing another item must not clear current alert
        InAppReminderBus.dismissForItem(ReminderKind.TODO, "other")
        assertEquals(alert, InAppReminderBus.current.value)

        // Dismissing matching item clears current alert
        InAppReminderBus.dismissForItem(ReminderKind.TODO, "t1")
        assertNull(InAppReminderBus.current.value)

        // Foreground state toggle + isolated test store never spawns real system overlays
        val prevFg = InAppReminderBus.isAppForeground()
        try {
            InAppReminderBus.setAppForeground(true)
            assertTrue(InAppReminderBus.isAppForeground())
            InAppReminderBus.setAppForeground(false)
            assertFalse(InAppReminderBus.isAppForeground())
            assertFalse(SystemOverlayReminderBubble.show(context, alert))
        } finally {
            InAppReminderBus.setAppForeground(prevFg)
        }

        // Ensure v2 heads-up channels use IMPORTANCE_HIGH on Android O+
        assertTrue(LocalReminderScheduler.CHANNEL_TODO.endsWith("_v2"))
        assertTrue(LocalReminderScheduler.CHANNEL_SCHEDULE.endsWith("_v2"))
        val realApp = instrumentation.targetContext.applicationContext
        LocalReminderScheduler.ensureChannels(realApp)
        val status = LocalReminderScheduler.inspectSystemStatus(realApp)
        assertTrue(status.todoChannelHighImportance)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val nm = realApp.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val todoCh = nm.getNotificationChannel(LocalReminderScheduler.CHANNEL_TODO)
            val schedCh = nm.getNotificationChannel(LocalReminderScheduler.CHANNEL_SCHEDULE)
            assertNotNull(todoCh)
            assertNotNull(schedCh)
            assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, todoCh.importance)
            assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, schedCh.importance)
        }
    }
}
