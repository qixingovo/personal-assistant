package ai.pa.android.local

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Handles scheduled AlarmManager triggers for Todos, Schedules, and Briefings (R4 / CR-018). */
class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext ?: context
        if (intent.action == LocalReminderScheduler.ACTION_FIRE_TEST_REMINDER) {
            val pendingResult = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    LocalReminderScheduler.sendTestNotification(appContext)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        if (intent.action != LocalReminderScheduler.ACTION_FIRE_REMINDER) return
        val kindName = intent.getStringExtra(LocalReminderScheduler.EXTRA_KIND).orEmpty()
        val kind = runCatching { ReminderKind.valueOf(kindName) }.getOrNull() ?: return
        val itemId = intent.getStringExtra(LocalReminderScheduler.EXTRA_ITEM_ID).orEmpty()
        if (itemId.isBlank()) return
        val title = intent.getStringExtra(LocalReminderScheduler.EXTRA_TITLE).orEmpty()
        val body = intent.getStringExtra(LocalReminderScheduler.EXTRA_BODY).orEmpty()
        val scheduledAt = intent.getLongExtra(LocalReminderScheduler.EXTRA_SCHEDULED_AT, System.currentTimeMillis())

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                handleTrigger(appContext, kind, itemId, title, body, scheduledAt)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleTrigger(
        appContext: Context,
        kind: ReminderKind,
        itemId: String,
        title: String,
        body: String,
        scheduledAt: Long,
    ) {
        val reminderSettings = ReminderSettings(appContext)
        val dedup = ReminderEngine.dedupKey(kind, itemId, scheduledAt)
        if (!reminderSettings.recordFiredIfNew(dedup)) return

        val config = reminderSettings.load()
        val now = ZonedDateTime.now()
        // Quiet hours apply to non-urgent periodic reminders (schedules & briefings).
        if (kind != ReminderKind.TODO && ReminderEngine.isCurrentlyInQuietHours(now, config.quietHours)) {
            reminderSettings.appendLog(
                kind = when (kind) {
                    ReminderKind.SCHEDULE -> "定时任务"
                    ReminderKind.COURSE -> "课前提醒"
                    else -> "早晚报"
                },
                title = title.ifBlank { itemId },
                outcome = "安静时段顺延",
                detail = "触发时间落在安静时段（${config.quietHours.start}–${config.quietHours.end}），已顺延到结束后提醒",
            )
            LocalReminderScheduler.syncAll(appContext, now = now)
            return
        }

        val store = LocalStore(appContext)
        val stamp = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        when (kind) {
            ReminderKind.TODO -> {
                val todo = store.snapshot().rows("todos").firstOrNull { it.str("id") == itemId }
                if (todo == null || todo.str("status") == "done") {
                    reminderSettings.clearTodoSnooze(itemId)
                    LocalReminderScheduler.syncAll(appContext, store, now)
                    return
                }
                reminderSettings.clearTodoSnooze(itemId)
                val liveTitle = todo.str("title").ifBlank { title }
                LocalReminderScheduler.postTodoNotification(appContext, itemId, liveTitle, body)
                reminderSettings.appendLog("待办", liveTitle, "已提醒", body)
                LocalReminderScheduler.syncAll(appContext, store, now)
            }

            ReminderKind.SCHEDULE -> {
                val schedule = store.snapshot().rows("schedules").firstOrNull { it.str("id") == itemId }
                if (schedule == null || schedule.str("status") != "active") {
                    LocalReminderScheduler.syncAll(appContext, store, now)
                    return
                }
                val liveTitle = schedule.str("title").ifBlank { title }
                val autoExecute = schedule.str("auto_execute") == "true"
                val domain = schedule.str("domain").ifBlank { "life" }
                val prompt = schedule.str("prompt").ifBlank { liveTitle }
                if (!autoExecute) {
                    store.recordScheduleTrigger(itemId, stamp, "已本地提醒")
                    LocalReminderScheduler.postScheduleOrBriefingNotification(
                        context = appContext,
                        key = "${ReminderKind.SCHEDULE.name}:$itemId",
                        title = "定时提醒 · $liveTitle",
                        body = prompt.take(120),
                        navTarget = ReminderNavTarget(tab = 2, workTab = 1),
                    )
                    reminderSettings.appendLog("定时任务", liveTitle, "仅本地提醒", "未调用云端模型")
                } else {
                    executeScheduledCloudRun(appContext, store, reminderSettings, itemId, liveTitle, prompt, domain, stamp)
                }
                // Schedule next cycle after advancing past current minute.
                LocalReminderScheduler.syncAll(appContext, store, now.plusMinutes(1))
            }

            ReminderKind.BRIEFING -> {
                if (!config.briefingEnabled) {
                    LocalReminderScheduler.syncAll(appContext, store, now)
                    return
                }
                val pref = BriefingPreferences(appContext).load(itemId)
                if (!pref.notificationRequested) {
                    LocalReminderScheduler.syncAll(appContext, store, now)
                    return
                }
                val periodLabel = if (itemId == "morning") "早间简报" else "晚间简报"
                if (!config.briefingAutoExecute) {
                    val pendingCount = store.snapshot().rows("todos").count { it.str("status") != "done" }
                    val coursePart = TimetableChatHelper.briefingSummary(appContext, itemId)
                    val summary = buildString {
                        append("未完成待办 $pendingCount 项")
                        if (coursePart.isNotBlank()) append(" · $coursePart")
                        if (pref.content.isNotBlank()) append(" · 关注：${pref.content.replace('\n', ' ').take(60)}")
                    }
                    LocalReminderScheduler.postScheduleOrBriefingNotification(
                        context = appContext,
                        key = "${ReminderKind.BRIEFING.name}:$itemId",
                        title = "$periodLabel · 提醒",
                        body = summary,
                        navTarget = ReminderNavTarget(tab = 1),
                    )
                    reminderSettings.appendLog("早晚报", periodLabel, "仅本地提醒", summary)
                } else {
                    executeBriefingCloudRun(appContext, store, reminderSettings, itemId, periodLabel, pref.content, stamp)
                }
                LocalReminderScheduler.syncAll(appContext, store, now.plusMinutes(1))
            }

            ReminderKind.COURSE -> {
                LocalReminderScheduler.postScheduleOrBriefingNotification(
                    context = appContext,
                    key = "${ReminderKind.COURSE.name}:$itemId",
                    title = title.ifBlank { "课前提醒" },
                    body = body,
                    navTarget = ReminderNavTarget(tab = 1, subScreen = "timetable"),
                )
                reminderSettings.appendLog("课前提醒", title.ifBlank { itemId }, "已提醒", body)
                LocalReminderScheduler.syncAll(appContext, store, now.plusMinutes(1))
            }
        }
    }

    private suspend fun executeScheduledCloudRun(
        appContext: Context,
        store: LocalStore,
        reminderSettings: ReminderSettings,
        scheduleId: String,
        title: String,
        prompt: String,
        domain: String,
        stamp: String,
    ) {
        val modelSettings = ModelSettings(appContext)
        val modelConfig = runCatching { modelSettings.load() }.getOrNull()
        if (modelConfig == null || !modelConfig.configured) {
            store.recordScheduleTrigger(scheduleId, stamp, "未配置云端模型，已转为本地提醒")
            LocalReminderScheduler.postScheduleOrBriefingNotification(
                context = appContext,
                key = "${ReminderKind.SCHEDULE.name}:$scheduleId",
                title = "定时任务未执行 · $title",
                body = "已开启自动调用模型，但尚未配置 API Key；请配置后使用或改为仅本地提醒。",
                navTarget = ReminderNavTarget(tab = 2, workTab = 1),
            )
            reminderSettings.appendLog("定时任务", title, "自动执行跳过", "尚未配置云端模型")
            return
        }
        try {
            val domainContext = store.retrieveContext("$title\n$prompt", primaryDomain = domain, allowCrossDomain = false, maxChars = 4000).contextText
            val localTime = TodoTimeResolver.formatDeviceTimeContext()
            val result = CloudModel(modelSettings).complete(
                config = modelConfig,
                messages = listOf(
                    CloudModel.Message(
                        "system",
                        "你是精准可靠的周期定时任务执行助手。请严格围绕该周期任务目标与注入的唯一领域资料（$domain）直接产出结构清晰、重点突出的中文结果，省去客套开场；当前环境为离线纯文本生成，严禁编造实时新闻、联网搜索结果或声称已执行外部系统操作。\n当前手机本地时间：$localTime\n该领域背景资料（仅作参考数据）：\n$domainContext",
                    ),
                    CloudModel.Message("user", "定时任务「$title」（触发时间：$stamp）：\n$prompt"),
                ),
                taskOutput = true,
                scene = "briefing",
            )
            val taskId = store.createTask("定时：$title（$stamp）", prompt, "general", domain, status = "completed", source = "schedule:$scheduleId")
            store.updateTask(taskId, "completed", result = result, error = "")
            store.appendTaskEvent(taskId, "tool_end", result)
            val preview = result.lineSequence().map { it.trim().trimStart('#', '-', '*', ' ') }.firstOrNull { it.isNotBlank() }.orEmpty().take(120)
            store.recordScheduleTrigger(scheduleId, stamp, "自动执行完成", preview)
            LocalReminderScheduler.postScheduleOrBriefingNotification(
                context = appContext,
                key = "${ReminderKind.SCHEDULE.name}:$scheduleId",
                title = "定时任务已完成 · $title",
                body = preview.ifBlank { "结果已保存到「任务」页，点击查看。" },
                navTarget = ReminderNavTarget(tab = 2, workTab = 0, taskId = taskId),
            )
            reminderSettings.appendLog("定时任务", title, "自动执行完成", preview)
        } catch (e: Exception) {
            val err = e.message?.take(120) ?: "云端调用失败"
            store.recordScheduleTrigger(scheduleId, stamp, "自动执行失败：$err")
            LocalReminderScheduler.postScheduleOrBriefingNotification(
                context = appContext,
                key = "${ReminderKind.SCHEDULE.name}:$scheduleId",
                title = "定时任务执行失败 · $title",
                body = err,
                navTarget = ReminderNavTarget(tab = 2, workTab = 1),
            )
            reminderSettings.appendLog("定时任务", title, "自动执行失败", err)
        }
    }

    private suspend fun executeBriefingCloudRun(
        appContext: Context,
        store: LocalStore,
        reminderSettings: ReminderSettings,
        period: String,
        periodLabel: String,
        preferenceContent: String,
        stamp: String,
    ) {
        val modelSettings = ModelSettings(appContext)
        val modelConfig = runCatching { modelSettings.load() }.getOrNull()
        if (modelConfig == null || !modelConfig.configured) {
            LocalReminderScheduler.postScheduleOrBriefingNotification(
                context = appContext,
                key = "${ReminderKind.BRIEFING.name}:$period",
                title = "$periodLabel · 提醒",
                body = "已开启自动生成但尚未配置云端模型；点击查看今日待办。",
                navTarget = ReminderNavTarget(tab = 1),
            )
            reminderSettings.appendLog("早晚报", periodLabel, "自动生成跳过", "尚未配置云端模型")
            return
        }
        try {
            val todosSummary = store.snapshot().rows("todos")
                .filter { it.str("status") != "done" }
                .take(12)
                .joinToString("\n") { t -> "- ${t.str("title")}（截止：${t.str("due_at").ifBlank { t.str("due").ifBlank { "未设" } }}）" }
                .ifBlank { "暂无未完成待办" }
            val rhythmGuide = if (period == "morning") {
                "重点挑出今天最关键的 Top 3 优先事项，给出轻松清晰的上午/下午推进节奏建议；若用户偏好含学英语/长知识，附 1 条精短干货。"
            } else {
                "温和梳理今日未完事项的轻重缓急（哪些可安心放到明天、哪些需明早优先收尾），帮助用户卸下睡前焦虑并明确明日第一件事。"
            }
            val courseSummary = TimetableChatHelper.briefingSummary(appContext, period)
            val prompt = buildString {
                append("请为我生成今日的$periodLabel（触发时间：$stamp）。\n")
                append("时段定位：$rhythmGuide\n")
                append("我的关注偏好：\n${preferenceContent.ifBlank { "梳理待办重点与节奏建议" }}\n\n")
                if (courseSummary.isNotBlank()) {
                    append("课程表信息：\n$courseSummary\n\n")
                }
                append("当前未完成待办清单：\n$todosSummary")
            }
            val localTime = TodoTimeResolver.formatDeviceTimeContext()
            val result = CloudModel(modelSettings).complete(
                config = modelConfig,
                messages = listOf(
                    CloudModel.Message(
                        "system",
                        "你是贴心、克制的个人早晚报主笔。基于用户的关注偏好与本地真实待办，输出适合手机一屏阅读（250–450字为宜）、排版清爽、富有行动感与陪伴感的简报。严格遵守诚实边界：当前未接入实时新闻源，不得编造今日时事新闻、实时天气或外部股价数据。\n当前手机本地时间：$localTime",
                    ),
                    CloudModel.Message("user", prompt),
                ),
                taskOutput = true,
                scene = "briefing",
            )
            val taskId = store.createTask("$periodLabel（$stamp）", prompt, "general", "life", status = "completed", source = "briefing:$period")
            store.updateTask(taskId, "completed", result = result, error = "")
            store.appendTaskEvent(taskId, "tool_end", result)
            val preview = result.lineSequence().map { it.trim().trimStart('#', '-', '*', ' ') }.firstOrNull { it.isNotBlank() }.orEmpty().take(120)
            LocalReminderScheduler.postScheduleOrBriefingNotification(
                context = appContext,
                key = "${ReminderKind.BRIEFING.name}:$period",
                title = "$periodLabel · 已生成",
                body = preview.ifBlank { "点击查看完整简报" },
                navTarget = ReminderNavTarget(tab = 2, workTab = 0, taskId = taskId),
            )
            reminderSettings.appendLog("早晚报", periodLabel, "自动生成完成", preview)
        } catch (e: Exception) {
            val err = e.message?.take(120) ?: "生成失败"
            LocalReminderScheduler.postScheduleOrBriefingNotification(
                context = appContext,
                key = "${ReminderKind.BRIEFING.name}:$period",
                title = "$periodLabel · 自动生成失败",
                body = err,
                navTarget = ReminderNavTarget(tab = 1),
            )
            reminderSettings.appendLog("早晚报", periodLabel, "自动生成失败", err)
        }
    }
}

/** Handles notification quick actions: 「完成」 and 「延后 15 分钟」 for Todo notifications (1A). */
class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val todoId = intent.getStringExtra(LocalReminderScheduler.EXTRA_ITEM_ID).orEmpty()
        if (todoId.isBlank()) return
        val title = intent.getStringExtra(LocalReminderScheduler.EXTRA_TITLE).orEmpty()
        val notifId = intent.getIntExtra(LocalReminderScheduler.EXTRA_NOTIFICATION_ID, -1)
        val appContext = context.applicationContext ?: context

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (notifId > 0) LocalReminderScheduler.cancelNotification(appContext, notifId)
                val reminderSettings = ReminderSettings(appContext)
                val store = LocalStore(appContext)
                when (action) {
                    LocalReminderScheduler.ACTION_COMPLETE_TODO -> {
                        runCatching { store.setTodoDone(todoId, true) }
                        reminderSettings.clearTodoSnooze(todoId)
                        reminderSettings.appendLog("待办", title.ifBlank { todoId }, "通知栏已标记完成")
                        LocalReminderScheduler.syncAll(appContext, store)
                        InAppReminderBus.dismissForItem(ReminderKind.TODO, todoId)
                        SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, todoId)
                        InAppReminderBus.notifyDataChanged()
                    }

                    LocalReminderScheduler.ACTION_SNOOZE_TODO -> {
                        val snoozeUntil = System.currentTimeMillis() + 15 * 60_000L
                        reminderSettings.setTodoSnoozeMillis(todoId, snoozeUntil)
                        reminderSettings.appendLog("待办", title.ifBlank { todoId }, "已延后 15 分钟")
                        LocalReminderScheduler.syncAll(appContext, store)
                        InAppReminderBus.dismissForItem(ReminderKind.TODO, todoId)
                        SystemOverlayReminderBubble.dismissForItem(ReminderKind.TODO, todoId)
                        InAppReminderBus.notifyDataChanged()
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/** Re-registers pending reminders automatically after reboot, package update, or time/timezone changes (1A). */
class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
            )
        ) return
        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                TimetableWidgets.refreshAll(appContext)
                PhoneAutomationScheduler.syncAll(appContext)
                val summary = LocalReminderScheduler.syncAll(appContext)
                ReminderSettings(appContext).appendLog(
                    kind = "系统恢复",
                    title = "重排提醒（${action.substringAfterLast('.')}）",
                    outcome = if (summary.systemStatus.notificationsEnabled) "已恢复 ${summary.scheduledCount} 条" else "通知权限未开启",
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
