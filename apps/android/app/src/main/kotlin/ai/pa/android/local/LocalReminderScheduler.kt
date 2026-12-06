package ai.pa.android.local

import ai.pa.android.MainActivity
import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean

internal data class ReminderSystemStatus(
    val notificationsEnabled: Boolean = false,
    val exactAlarmsAllowed: Boolean = true,
    val ignoringBatteryOptimizations: Boolean = false,
    val overlayAllowed: Boolean = false,
    val todoChannelHighImportance: Boolean = true,
)

internal data class ReminderSyncSummary(
    val systemStatus: ReminderSystemStatus = ReminderSystemStatus(),
    val config: ReminderConfig = ReminderConfig(),
    val scheduledPlans: Map<String, TriggerPlan> = emptyMap(),
    val candidatePlans: Map<String, TriggerPlan> = emptyMap(),
    val unscheduledReasons: Map<String, String> = emptyMap(),
) {
    val scheduledCount: Int get() = scheduledPlans.size
    val blockedCount: Int get() = if (systemStatus.notificationsEnabled) 0 else candidatePlans.size
}

internal data class ReminderNavTarget(
    val tab: Int,
    val workTab: Int = 0,
    val taskId: String? = null,
    val subScreen: String? = null,
)

internal data class InAppReminderAlert(
    val id: String,
    val kind: ReminderKind,
    val itemId: String,
    val title: String,
    val body: String,
    val navTarget: ReminderNavTarget,
    val notificationId: Int,
    val isTest: Boolean = false,
    val createdAtMillis: Long = System.currentTimeMillis(),
)

/**
 * In-process bus so foreground sessions always display a floating reminder bubble immediately
 * when an alarm fires (even on ROMs that suppress system heads-up banners while the app is open),
 * while background triggers dispatch to SystemOverlayReminderBubble + system heads-up notification.
 */
internal object InAppReminderBus {
    private val foreground = AtomicBoolean(false)
    private val _current = MutableStateFlow<InAppReminderAlert?>(null)
    val current: StateFlow<InAppReminderAlert?> = _current.asStateFlow()

    private val _refreshEvents = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    val refreshEvents: SharedFlow<Long> = _refreshEvents.asSharedFlow()

    fun setAppForeground(inForeground: Boolean) {
        foreground.set(inForeground)
    }

    fun isAppForeground(): Boolean = foreground.get()

    fun emit(alert: InAppReminderAlert) {
        _current.value = alert
        _refreshEvents.tryEmit(alert.createdAtMillis)
    }

    fun notifyDataChanged() {
        _refreshEvents.tryEmit(System.currentTimeMillis())
    }

    fun dismiss(alertId: String? = null) {
        if (alertId == null || _current.value?.id == alertId) {
            _current.value = null
        }
    }

    fun dismissForItem(kind: ReminderKind, itemId: String) {
        val active = _current.value ?: return
        if (active.kind == kind && active.itemId == itemId) {
            _current.value = null
        }
    }
}

/**
 * Native Android AlarmManager + NotificationManager coordinator for R4 (CR-018: 1A / 2A / 3A).
 * Always inspects real OS permission state and never claims a reminder is scheduled when blocked.
 */
internal object LocalReminderScheduler {
    private const val LEGACY_CHANNEL_TODO = "pa_todo_reminders"
    private const val LEGACY_CHANNEL_SCHEDULE = "pa_scheduled_reminders"

    // V2 channel IDs force Android & OEM ROMs to adopt IMPORTANCE_HIGH + sound + vibration heads-up settings.
    const val CHANNEL_TODO = "pa_todo_reminders_v2"
    const val CHANNEL_SCHEDULE = "pa_scheduled_reminders_v2"

    const val ACTION_FIRE_REMINDER = "ai.pa.android.local.ACTION_FIRE_REMINDER"
    const val ACTION_FIRE_TEST_REMINDER = "ai.pa.android.local.ACTION_FIRE_TEST_REMINDER"
    const val ACTION_COMPLETE_TODO = "ai.pa.android.local.ACTION_COMPLETE_TODO"
    const val ACTION_SNOOZE_TODO = "ai.pa.android.local.ACTION_SNOOZE_TODO"

    const val EXTRA_KIND = "reminder_kind"
    const val EXTRA_ITEM_ID = "reminder_item_id"
    const val EXTRA_TITLE = "reminder_title"
    const val EXTRA_BODY = "reminder_body"
    const val EXTRA_SCHEDULED_AT = "reminder_scheduled_at"
    const val EXTRA_AUTO_EXECUTE = "reminder_auto_execute"
    const val EXTRA_DOMAIN = "reminder_domain"
    const val EXTRA_PROMPT = "reminder_prompt"
    const val EXTRA_NOTIFICATION_ID = "reminder_notification_id"

    const val EXTRA_OPEN_TAB = "open_tab"
    const val EXTRA_OPEN_WORK_TAB = "open_work_tab"
    const val EXTRA_OPEN_TASK_ID = "open_task_id"
    const val EXTRA_OPEN_SUBSCREEN = "open_subscreen"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_TODO) }
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_SCHEDULE) }
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val todoChannel = NotificationChannel(
            CHANNEL_TODO,
            "待办到期提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "待办事项到期与延后提醒，开启横幅弹窗并支持直接完成或延后 15 分钟。"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 220L, 140L, 220L)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            if (soundUri != null) setSound(soundUri, audioAttrs)
        }
        val scheduleChannel = NotificationChannel(
            CHANNEL_SCHEDULE,
            "定时任务与早晚报提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "定时任务、早晚报及可选自动执行结果横幅提醒。"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 180L, 120L, 180L)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            if (soundUri != null) setSound(soundUri, audioAttrs)
        }
        manager.createNotificationChannel(todoChannel)
        manager.createNotificationChannel(scheduleChannel)
    }

    fun inspectSystemStatus(context: Context): ReminderSystemStatus {
        val managerEnabled = runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(false)
        val runtimeGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val exactAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { alarmManager?.canScheduleExactAlarms() == true }.getOrDefault(false)
        } else {
            true
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = runCatching { power?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
        val overlayAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        val todoChannelHighImportance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = runCatching { nm?.getNotificationChannel(CHANNEL_TODO) }.getOrNull()
            ch == null || ch.importance >= NotificationManager.IMPORTANCE_HIGH
        } else {
            true
        }
        return ReminderSystemStatus(
            notificationsEnabled = managerEnabled && runtimeGranted,
            exactAlarmsAllowed = exactAllowed,
            ignoringBatteryOptimizations = ignoringBattery,
            overlayAllowed = overlayAllowed,
            todoChannelHighImportance = todoChannelHighImportance,
        )
    }

    fun isIsolatedTestStore(context: Context): Boolean =
        runCatching { context.filesDir.canonicalPath.contains("/cache/") }.getOrDefault(false)

    /**
     * Reconciles all pending todos, active schedules, and (if master-enabled) briefings
     * against Android AlarmManager. Returns truthful live scheduling summary.
     */
    fun syncAll(
        context: Context,
        store: LocalStore = LocalStore(context),
        now: ZonedDateTime = ZonedDateTime.now(),
        scheduleSystemAlarms: Boolean = !isIsolatedTestStore(context),
        preloadedSnapshot: JsonObject? = null,
    ): ReminderSyncSummary {
        val appContext = context.applicationContext ?: context
        val status = inspectSystemStatus(appContext)
        val reminderSettings = ReminderSettings(appContext)
        val config = reminderSettings.load()
        val snapshot = preloadedSnapshot ?: store.snapshot()
        val candidates = linkedMapOf<String, TriggerPlan>()
        val reasons = linkedMapOf<String, String>()

        // 1. Pending Todos (1A)
        val todos = snapshot.rows("todos").filter { it.str("status") != "done" }
        for (todo in todos) {
            val id = todo.str("id")
            val title = todo.str("title")
            val dueRaw = todo.str("due")
            val dueAt = todo.str("due_at")
            val reminderText = todo.str("reminder_text")
            val key = "${ReminderKind.TODO.name}:$id"
            val legacyChatCountdown = todo.str("reminder_status") == "not_scheduled" &&
                todo.str("source").startsWith("user:") && TodoTimeResolver.isRelativeDuration(dueRaw)
            if (reminderText.isBlank() && (todo.str("reminder_status") == "pending_time" || legacyChatCountdown)) {
                reasons[key] = "待补充提醒提前量或时间，当前提醒未生效"
                continue
            }
            val snooze = reminderSettings.getTodoSnoozeMillis(id)
            val resolved = ReminderEngine.computeTodoTrigger(dueAt, dueRaw, reminderText, now, snooze, todo.str("created_at"))
            val triggerAt = resolved.triggerAt
            if (triggerAt == null) {
                reasons[key] = resolved.reasonIfUnscheduled
                continue
            }
            val triggerMillis = triggerAt.toInstant().toEpochMilli()
            val dedup = ReminderEngine.dedupKey(ReminderKind.TODO, id, triggerMillis)
            if (reminderSettings.hasFired(dedup)) {
                reasons[key] = "本次提醒已触发"
                continue
            }
            val label = ReminderEngine.formatTriggerLabel(triggerAt) + if (resolved.usedDefaultTime) "（默认）" else ""
            val body = buildString {
                if (dueAt.isNotBlank()) append("截止：$dueAt")
                else if (dueRaw.isNotBlank()) append("时间：$dueRaw")
                if (reminderText.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(reminderText)
                }
                if (isEmpty()) append("待办事项到期提醒")
            }
            candidates[key] = TriggerPlan(
                kind = ReminderKind.TODO,
                itemId = id,
                title = title,
                body = body,
                triggerAtMillis = triggerMillis,
                triggerLabel = label,
            )
        }

        // 2. Active Schedules (2A + 3A quiet hours)
        val schedules = snapshot.rows("schedules").filter { it.str("status") == "active" }
        for (schedule in schedules) {
            val id = schedule.str("id")
            val title = schedule.str("title")
            val cadence = schedule.str("schedule")
            val prompt = schedule.str("prompt")
            val domain = schedule.str("domain").ifBlank { "life" }
            val autoExec = schedule.str("auto_execute") == "true"
            val key = "${ReminderKind.SCHEDULE.name}:$id"
            val (triggerAt, deferred) = ReminderEngine.computeNextScheduleTrigger(cadence, now, config.quietHours)
            if (triggerAt == null) {
                reasons[key] = "周期「$cadence」暂无法自动解析，请使用如「每天 09:00」「每周一 09:00」"
                continue
            }
            val label = ReminderEngine.formatTriggerLabel(triggerAt) + if (deferred) "（安静时段顺延）" else ""
            candidates[key] = TriggerPlan(
                kind = ReminderKind.SCHEDULE,
                itemId = id,
                title = title,
                body = "周期：$cadence" + if (autoExec) " · 到点自动调用模型" else " · 仅本地提醒",
                triggerAtMillis = triggerAt.toInstant().toEpochMilli(),
                triggerLabel = label,
                deferredByQuietHours = deferred,
                autoExecute = autoExec,
                domain = domain,
                prompt = prompt,
            )
        }

        // 3. Morning / Evening Briefings (2A with independent master switch + 3A quiet hours)
        if (config.briefingEnabled) {
            val briefingPrefs = BriefingPreferences(appContext)
            for (period in listOf("morning", "evening")) {
                val pref = briefingPrefs.load(period)
                val key = "${ReminderKind.BRIEFING.name}:$period"
                if (!pref.notificationRequested) {
                    reasons[key] = "该时段提醒未勾选"
                    continue
                }
                if (pref.time.isBlank()) {
                    reasons[key] = "时间待填写（HH:mm）"
                    continue
                }
                val (triggerAt, deferred) = ReminderEngine.computeNextBriefingTrigger(pref.time, now, config.quietHours)
                if (triggerAt == null) {
                    reasons[key] = "时间格式无效"
                    continue
                }
                val periodTitle = if (period == "morning") "早间简报提醒" else "晚间简报提醒"
                val label = ReminderEngine.formatTriggerLabel(triggerAt) + if (deferred) "（安静时段顺延）" else ""
                candidates[key] = TriggerPlan(
                    kind = ReminderKind.BRIEFING,
                    itemId = period,
                    title = periodTitle,
                    body = pref.content.ifBlank { "查看今日待办与关注内容" }.take(120),
                    triggerAtMillis = triggerAt.toInstant().toEpochMilli(),
                    triggerLabel = label,
                    deferredByQuietHours = deferred,
                    autoExecute = config.briefingAutoExecute,
                    domain = "life",
                    prompt = pref.content,
                )
            }
        } else {
            reasons["${ReminderKind.BRIEFING.name}:morning"] = "早晚报总开关已关闭"
            reasons["${ReminderKind.BRIEFING.name}:evening"] = "早晚报总开关已关闭"
        }

        // 4. Pre-class Timetable Reminder (opt-in, default off)
        val timetableConfig = runCatching { TimetableStore(appContext).load() }.getOrNull()
        if (timetableConfig != null && timetableConfig.preClassReminderEnabled) {
            TimetableCalculator.findNextClassTrigger(timetableConfig, now, config.quietHours)?.let { classPlan ->
                candidates[classPlan.registryKey] = classPlan
            }
        }

        val scheduled = linkedMapOf<String, TriggerPlan>()
        if (scheduleSystemAlarms) {
            ensureChannels(appContext)
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val previousKeys = reminderSettings.registeredAlarmKeys()
            val toKeep = if (status.notificationsEnabled) candidates.keys else emptySet()
            for (staleKey in previousKeys - toKeep) {
                if (alarmManager != null) cancelAlarmByKey(appContext, alarmManager, staleKey)
            }
            if (status.notificationsEnabled && alarmManager != null) {
                for ((key, plan) in candidates) {
                    schedulePlanAlarm(appContext, alarmManager, plan, status.exactAlarmsAllowed)
                    scheduled[key] = plan
                }
                reminderSettings.saveRegisteredAlarmKeys(scheduled.keys)
            } else {
                reminderSettings.saveRegisteredAlarmKeys(emptyList())
            }
            runCatching {
                TimetableDesktopSyncCoordinator.onTodosChanged(appContext, snapshot.rows("todos"))
            }
        } else if (status.notificationsEnabled) {
            scheduled.putAll(candidates)
        }

        return ReminderSyncSummary(
            systemStatus = status,
            config = config,
            scheduledPlans = scheduled,
            candidatePlans = candidates,
            unscheduledReasons = reasons,
        )
    }

    private fun dispatchVisualBubble(appContext: Context, alert: InAppReminderAlert) {
        if (InAppReminderBus.isAppForeground()) {
            InAppReminderBus.emit(alert)
        } else {
            InAppReminderBus.notifyDataChanged()
            SystemOverlayReminderBubble.show(appContext, alert)
        }
    }

    fun sendTestNotification(context: Context): Result<String> {
        val appContext = context.applicationContext ?: context
        val status = inspectSystemStatus(appContext)
        if (!status.notificationsEnabled) {
            return Result.failure(IllegalStateException("系统通知权限未开启，无法发送测试通知；请先授权或前往系统设置开启。"))
        }
        ensureChannels(appContext)
        val openIntent = buildLaunchPendingIntent(appContext, ReminderNavTarget(tab = 1), 90001)
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val testTitle = "个人助理 · 通知通道正常"
        val testBody = "本地提醒已触发。若离开应用时未弹出顶部横幅，请开启「应用外悬浮弹窗」或在「待办横幅渠道设置」中开启横幅通知。"
        val notification = NotificationCompat.Builder(appContext, CHANNEL_TODO)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(testTitle)
            .setContentText(testBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(testBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(soundUri)
            .setVibrate(longArrayOf(0L, 220L, 140L, 220L))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(false)
            .setTicker(testTitle)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        return runCatching {
            NotificationManagerCompat.from(appContext).notify(90001, notification)
            dispatchVisualBubble(
                appContext,
                InAppReminderAlert(
                    id = "TEST:${System.currentTimeMillis()}",
                    kind = ReminderKind.TODO,
                    itemId = "test",
                    title = testTitle,
                    body = testBody,
                    navTarget = ReminderNavTarget(tab = 1),
                    notificationId = 90001,
                    isTest = true,
                ),
            )
            ReminderSettings(appContext).appendLog("测试", "通知通道自检", "已发送", "本地通知与弹窗自检已触发")
            if (status.overlayAllowed) {
                "已发送测试通知；应用内与应用外均支持悬浮气泡弹出。"
            } else {
                "已发送测试通知；如需离开应用后在桌面也弹出悬浮提醒卡片，请点击下方「开启应用外悬浮弹窗」。"
            }
        }
    }

    fun scheduleDelayedTestNotification(context: Context, delaySeconds: Int = 5): Result<String> {
        val appContext = context.applicationContext ?: context
        val status = inspectSystemStatus(appContext)
        if (!status.notificationsEnabled) {
            return Result.failure(IllegalStateException("系统通知权限未开启，无法安排后台测试；请先开启通知权限。"))
        }
        ensureChannels(appContext)
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return Result.failure(IllegalStateException("无法获取系统闹钟服务"))
        val triggerAt = System.currentTimeMillis() + delaySeconds.coerceIn(3, 30) * 1000L
        val pi = PendingIntent.getBroadcast(
            appContext,
            90005,
            Intent(appContext, ReminderAlarmReceiver::class.java).apply {
                action = ACTION_FIRE_TEST_REMINDER
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return runCatching {
            if (status.exactAlarmsAllowed) {
                val showIntent = buildLaunchPendingIntent(appContext, ReminderNavTarget(tab = 1), 90006)
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showIntent), pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            "已安排 ${delaySeconds} 秒后触发测试提醒，请立刻按 Home 切回手机桌面查看应用外弹窗效果。"
        }
    }

    fun postTodoNotification(context: Context, todoId: String, title: String, body: String) {
        val appContext = context.applicationContext ?: context
        val displayTitle = "待办提醒 · $title"
        val displayBody = body.ifBlank { "这项待办时间到了" }
        val notifId = notificationIdFor("${ReminderKind.TODO.name}:$todoId")
        dispatchVisualBubble(
            appContext,
            InAppReminderAlert(
                id = "${ReminderKind.TODO.name}:$todoId:${System.currentTimeMillis()}",
                kind = ReminderKind.TODO,
                itemId = todoId,
                title = displayTitle,
                body = displayBody,
                navTarget = ReminderNavTarget(tab = 1),
                notificationId = notifId,
            ),
        )
        if (!inspectSystemStatus(appContext).notificationsEnabled) return
        ensureChannels(appContext)
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val contentIntent = buildLaunchPendingIntent(appContext, ReminderNavTarget(tab = 1), notifId)
        val completeIntent = PendingIntent.getBroadcast(
            appContext,
            requestCodeFor("COMPLETE:$todoId"),
            Intent(appContext, ReminderActionReceiver::class.java).apply {
                action = ACTION_COMPLETE_TODO
                putExtra(EXTRA_ITEM_ID, todoId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_NOTIFICATION_ID, notifId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val snoozeIntent = PendingIntent.getBroadcast(
            appContext,
            requestCodeFor("SNOOZE:$todoId"),
            Intent(appContext, ReminderActionReceiver::class.java).apply {
                action = ACTION_SNOOZE_TODO
                putExtra(EXTRA_ITEM_ID, todoId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_NOTIFICATION_ID, notifId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_TODO)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(displayTitle)
            .setContentText(displayBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(displayBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(soundUri)
            .setVibrate(longArrayOf(0L, 220L, 140L, 220L))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(false)
            .setTicker(displayTitle)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .addAction(0, "完成", completeIntent)
            .addAction(0, "延后 15 分钟", snoozeIntent)
            .build()
        runCatching { NotificationManagerCompat.from(appContext).notify(notifId, notification) }
    }

    fun postScheduleOrBriefingNotification(
        context: Context,
        key: String,
        title: String,
        body: String,
        navTarget: ReminderNavTarget,
    ) {
        val appContext = context.applicationContext ?: context
        val notifId = notificationIdFor(key)
        val kind = when {
            key.startsWith("${ReminderKind.BRIEFING.name}:") -> ReminderKind.BRIEFING
            key.startsWith("${ReminderKind.COURSE.name}:") -> ReminderKind.COURSE
            else -> ReminderKind.SCHEDULE
        }
        val itemId = key.substringAfter(':', key)
        dispatchVisualBubble(
            appContext,
            InAppReminderAlert(
                id = "$key:${System.currentTimeMillis()}",
                kind = kind,
                itemId = itemId,
                title = title,
                body = body,
                navTarget = navTarget,
                notificationId = notifId,
            ),
        )
        if (!inspectSystemStatus(appContext).notificationsEnabled) return
        ensureChannels(appContext)
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val contentIntent = buildLaunchPendingIntent(appContext, navTarget, notifId)
        val notification = NotificationCompat.Builder(appContext, CHANNEL_SCHEDULE)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(soundUri)
            .setVibrate(longArrayOf(0L, 180L, 120L, 180L))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(false)
            .setTicker(title)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        runCatching { NotificationManagerCompat.from(appContext).notify(notifId, notification) }
    }

    fun cancelNotification(context: Context, notifId: Int) {
        runCatching { NotificationManagerCompat.from(context.applicationContext ?: context).cancel(notifId) }
    }

    fun openNotificationSettings(context: Context): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }
        return runCatching { context.startActivity(intent); true }
            .recoverCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                true
            }.getOrDefault(false)
    }

    fun openTodoChannelSettings(context: Context): Boolean {
        ensureChannels(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_TODO)
            }
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
        }
        return openNotificationSettings(context)
    }

    fun openOverlaySettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
        }
        return runCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            true
        }.getOrDefault(false)
    }

    fun openExactAlarmSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
            if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return true
        }
        return runCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            true
        }.getOrDefault(false)
    }

    fun openBatterySettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        return runCatching { context.startActivity(intent); true }
            .recoverCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                true
            }.getOrDefault(false)
    }

    fun extractNavTarget(intent: Intent?): ReminderNavTarget? {
        if (intent == null || !intent.hasExtra(EXTRA_OPEN_TAB)) return null
        val tab = intent.getIntExtra(EXTRA_OPEN_TAB, -1)
        if (tab !in 0..4) return null
        val workTab = intent.getIntExtra(EXTRA_OPEN_WORK_TAB, 0).coerceIn(0, 1)
        val taskId = intent.getStringExtra(EXTRA_OPEN_TASK_ID)?.takeIf { it.isNotBlank() }
        val subScreen = intent.getStringExtra(EXTRA_OPEN_SUBSCREEN)?.takeIf { it.isNotBlank() }
        return ReminderNavTarget(tab = tab, workTab = workTab, taskId = taskId, subScreen = subScreen)
    }

    internal fun buildLaunchIntent(context: Context, target: ReminderNavTarget): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, target.tab)
            putExtra(EXTRA_OPEN_WORK_TAB, target.workTab)
            if (target.taskId != null) putExtra(EXTRA_OPEN_TASK_ID, target.taskId)
            if (target.subScreen != null) putExtra(EXTRA_OPEN_SUBSCREEN, target.subScreen)
        }

    private fun buildLaunchPendingIntent(context: Context, target: ReminderNavTarget, requestCode: Int): PendingIntent {
        val intent = buildLaunchIntent(context, target)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun schedulePlanAlarm(context: Context, alarmManager: AlarmManager, plan: TriggerPlan, exactAllowed: Boolean) {
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_KIND, plan.kind.name)
            putExtra(EXTRA_ITEM_ID, plan.itemId)
            putExtra(EXTRA_TITLE, plan.title)
            putExtra(EXTRA_BODY, plan.body)
            putExtra(EXTRA_SCHEDULED_AT, plan.triggerAtMillis)
            putExtra(EXTRA_AUTO_EXECUTE, plan.autoExecute)
            putExtra(EXTRA_DOMAIN, plan.domain)
            putExtra(EXTRA_PROMPT, plan.prompt)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCodeFor(plan.registryKey),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            if (exactAllowed && plan.kind == ReminderKind.TODO) {
                // setAlarmClock is exempt from Doze & OEM background alarm batching so Todo reminders fire on time outside the app.
                val showIntent = buildLaunchPendingIntent(context, ReminderNavTarget(tab = 1), requestCodeFor("SHOW:${plan.registryKey}"))
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(plan.triggerAtMillis, showIntent), pi)
            } else if (exactAllowed) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.triggerAtMillis, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.triggerAtMillis, pi)
            }
        } catch (_: SecurityException) {
            runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.triggerAtMillis, pi) }
        }
    }

    private fun cancelAlarmByKey(context: Context, alarmManager: AlarmManager, key: String) {
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply { action = ACTION_FIRE_REMINDER }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCodeFor(key),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (pi != null) {
            runCatching { alarmManager.cancel(pi) }
            runCatching { pi.cancel() }
        }
    }

    private fun requestCodeFor(key: String): Int = (key.hashCode() and 0x0FFF_FFFF) + 10_000
    private fun notificationIdFor(key: String): Int = (key.hashCode() and 0x0FFF_FFFF) + 50_000
}
