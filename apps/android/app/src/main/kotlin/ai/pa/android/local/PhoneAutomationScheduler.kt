package ai.pa.android.local

import ai.pa.android.MainActivity
import ai.pa.android.R
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

internal data class PhoneAutomationLaunchRequest(
    val presetId: String = "",
    val triggerSource: String = "桌面快捷",
    val openDraftEditor: Boolean = false,
    val requestId: Long = System.currentTimeMillis(),
)

internal data class PendingUnlockAutomation(
    val presetId: String,
    val presetName: String,
    val triggeredAtMs: Long,
)

internal object PhoneAutomationScheduler {
    private const val PREFS_NAME = "phone_automation_sched_v1"
    private const val KEY_REGISTERED_IDS = "registered_ids"
    private const val KEY_PENDING_UNLOCK = "pending_unlock_json"
    private const val UNLOCK_TTL_MS = 6 * 3600_000L

    const val CHANNEL_AUTOMATION = "pa_phone_automation_v1"
    const val ACTION_FIRE_AUTOMATION = "ai.pa.android.local.ACTION_FIRE_PHONE_AUTOMATION"
    const val ACTION_DISMISS_AUTOMATION = "ai.pa.android.local.ACTION_DISMISS_PHONE_AUTOMATION"

    const val EXTRA_PRESET_ID = "phone_automation_preset_id"
    const val EXTRA_SCHEDULED_AT = "phone_automation_scheduled_at"
    const val EXTRA_NOTIF_ID = "phone_automation_notif_id"

    const val EXTRA_LAUNCH_PRESET_ID = "launch_phone_preset_id"
    const val EXTRA_LAUNCH_TRIGGER_SOURCE = "launch_phone_trigger_source"
    const val EXTRA_OPEN_DRAFT_EDITOR = "launch_phone_open_draft_editor"

    private val firedBuckets = ConcurrentHashMap.newKeySet<String>()

    fun computeNextTrigger(
        schedule: PhoneAutomationSchedule?,
        now: ZonedDateTime,
        quietHours: QuietHoursConfig,
    ): Pair<ZonedDateTime, Boolean>? {
        if (schedule == null || !schedule.enabled) return null
        val targetTime = ReminderEngine.parseTimeHm(schedule.timeHm) ?: return null
        val allowedDays = schedule.daysOfWeek.filter { it in 1..7 }.toSet()

        for (offset in 0L..7L) {
            val date = now.toLocalDate().plusDays(offset)
            if (allowedDays.isNotEmpty() && date.dayOfWeek.value !in allowedDays) continue
            val candidate = date.atTime(targetTime).atZone(now.zone)
            if (!candidate.isAfter(now)) continue
            if (!schedule.respectQuietHours) {
                return candidate to false
            }
            val (adjusted, deferred) = ReminderEngine.applyQuietHours(candidate, quietHours)
            if (adjusted.isAfter(now)) {
                return adjusted to deferred
            }
        }
        return null
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            CHANNEL_AUTOMATION,
            "手机自动化定时执行",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "自动化脚本定时到达提示；锁屏期间等待用户点击立即执行或跳过。"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 180L, 120L, 180L)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            if (soundUri != null) setSound(soundUri, audioAttrs)
        }
        nm.createNotificationChannel(channel)
    }

    fun syncAll(
        context: Context,
        now: ZonedDateTime = ZonedDateTime.now(),
        scheduleSystemAlarms: Boolean = !LocalReminderScheduler.isIsolatedTestStore(context),
    ): Int {
        val appCtx = context.applicationContext ?: context
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val alarmManager = if (scheduleSystemAlarms) {
            appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        } else null

        // Cancel previously registered alarms
        val oldRaw = prefs.getString(KEY_REGISTERED_IDS, null).orEmpty()
        val oldIds = runCatching {
            (Json.parseToJsonElement(oldRaw) as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
        }.getOrDefault(emptyList())
        if (alarmManager != null) {
            oldIds.forEach { id ->
                alarmManager.cancel(buildFirePendingIntent(appCtx, id, 0L))
            }
        }

        val presets = PhoneAgentPresetStore(appCtx).listAll().filter { it.schedule?.enabled == true }
        val quietHours = runCatching { ReminderSettings(appCtx).load().quietHours }.getOrDefault(QuietHoursConfig())
        val activeIds = mutableListOf<String>()

        for (preset in presets) {
            val next = computeNextTrigger(preset.schedule, now, quietHours) ?: continue
            val triggerAtMs = next.first.toInstant().toEpochMilli()
            activeIds += preset.id
            if (alarmManager != null) {
                val pi = buildFirePendingIntent(appCtx, preset.id, triggerAtMs)
                val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    runCatching { alarmManager.canScheduleExactAlarms() }.getOrDefault(false)
                if (exactAllowed) {
                    runCatching { alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) }
                        .onFailure {
                            runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) }
                        }
                } else {
                    runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) }
                }
            }
        }

        prefs.edit().putString(
            KEY_REGISTERED_IDS,
            buildJsonArray { activeIds.forEach { add(JsonPrimitive(it)) } }.toString(),
        ).apply()
        return activeIds.size
    }

    fun isScreenUnlockedAndInteractive(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = pm?.isInteractive ?: false
        val locked = km?.isKeyguardLocked ?: true
        return interactive && !locked
    }

    fun recordFiredIfNew(presetId: String, scheduledAtMs: Long): Boolean {
        val bucket = "$presetId:${scheduledAtMs / 60_000L}"
        return firedBuckets.add(bucket)
    }

    fun enqueuePendingUnlock(context: Context, item: PendingUnlockAutomation) {
        val appCtx = context.applicationContext ?: context
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = buildJsonObject {
            put("presetId", item.presetId)
            put("presetName", item.presetName)
            put("triggeredAtMs", item.triggeredAtMs)
        }
        prefs.edit().putString(KEY_PENDING_UNLOCK, obj.toString()).apply()
    }

    fun peekFreshPendingUnlock(context: Context, nowMs: Long = System.currentTimeMillis()): PendingUnlockAutomation? {
        val appCtx = context.applicationContext ?: context
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_UNLOCK, null).orEmpty()
        if (raw.isBlank()) return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val presetId = (obj["presetId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val presetName = (obj["presetName"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val ts = (obj["triggeredAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (presetId.isBlank() || ts <= 0L || (nowMs - ts) > UNLOCK_TTL_MS) {
            prefs.edit().remove(KEY_PENDING_UNLOCK).apply()
            return null
        }
        return PendingUnlockAutomation(presetId = presetId, presetName = presetName, triggeredAtMs = ts)
    }

    fun clearPendingUnlock(context: Context, presetId: String? = null) {
        val appCtx = context.applicationContext ?: context
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (presetId == null) {
            prefs.edit().remove(KEY_PENDING_UNLOCK).apply()
            return
        }
        val cur = peekFreshPendingUnlock(appCtx)
        if (cur == null || cur.presetId == presetId) {
            prefs.edit().remove(KEY_PENDING_UNLOCK).apply()
        }
    }

    fun notificationIdFor(presetId: String): Int =
        30_000 + (presetId.hashCode() and 0x7FFF)

    fun postDeferredAutomationNotification(
        context: Context,
        preset: PhoneAgentPreset,
        reason: String,
    ) {
        val appCtx = context.applicationContext ?: context
        if (!LocalReminderScheduler.inspectSystemStatus(appCtx).notificationsEnabled) return
        ensureChannel(appCtx)
        val notifId = notificationIdFor(preset.id)
        val runIntent = PendingIntent.getActivity(
            appCtx,
            notifId,
            Intent(appCtx, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_LAUNCH_PRESET_ID, preset.id)
                putExtra(EXTRA_LAUNCH_TRIGGER_SOURCE, "定时通知")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissIntent = PendingIntent.getBroadcast(
            appCtx,
            notifId + 1000,
            Intent(appCtx, PhoneAutomationReceiver::class.java).apply {
                action = ACTION_DISMISS_AUTOMATION
                putExtra(EXTRA_PRESET_ID, preset.id)
                putExtra(EXTRA_NOTIF_ID, notifId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = "定时自动化待执行 · ${preset.name}"
        val body = "$reason；点击「立即执行」运行脚本。"
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val notification = NotificationCompat.Builder(appCtx, CHANNEL_AUTOMATION)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setSound(soundUri)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(runIntent)
            .addAction(0, "立即执行", runIntent)
            .addAction(0, "跳过本次", dismissIntent)
            .build()
        runCatching { NotificationManagerCompat.from(appCtx).notify(notifId, notification) }
    }

    fun requestPinPresetShortcut(context: Context, preset: PhoneAgentPreset): Result<Boolean> = runCatching {
        val appCtx = context.applicationContext ?: context
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(appCtx)) {
            error("当前桌面启动器不支持固定快捷方式，请从桌面小组件/应用列表长按添加或检查系统权限。")
        }
        val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(EXTRA_LAUNCH_PRESET_ID, preset.id)
            putExtra(EXTRA_LAUNCH_TRIGGER_SOURCE, "桌面快捷")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val icon = IconCompat.createWithResource(appCtx, R.mipmap.ic_launcher)
        val shortcut = ShortcutInfoCompat.Builder(appCtx, "pa_auto_${preset.id}")
            .setShortLabel(preset.name.take(14))
            .setLongLabel("运行脚本：${preset.name}")
            .setIcon(icon)
            .setIntent(launchIntent)
            .build()
        ShortcutManagerCompat.requestPinShortcut(appCtx, shortcut, null)
    }

    fun extractLaunchRequest(intent: Intent?): PhoneAutomationLaunchRequest? {
        if (intent == null) return null
        val presetId = intent.getStringExtra(EXTRA_LAUNCH_PRESET_ID).orEmpty().trim()
        val openDraft = intent.getBooleanExtra(EXTRA_OPEN_DRAFT_EDITOR, false)
        if (presetId.isBlank() && !openDraft) return null
        val source = intent.getStringExtra(EXTRA_LAUNCH_TRIGGER_SOURCE).orEmpty().ifBlank { "桌面快捷" }
        intent.removeExtra(EXTRA_LAUNCH_PRESET_ID)
        intent.removeExtra(EXTRA_LAUNCH_TRIGGER_SOURCE)
        intent.removeExtra(EXTRA_OPEN_DRAFT_EDITOR)
        return PhoneAutomationLaunchRequest(
            presetId = presetId,
            triggerSource = source,
            openDraftEditor = openDraft,
        )
    }

    private fun buildFirePendingIntent(context: Context, presetId: String, scheduledAtMs: Long): PendingIntent {
        val reqCode = 40_000 + (presetId.hashCode() and 0x7FFF)
        val intent = Intent(context, PhoneAutomationReceiver::class.java).apply {
            action = ACTION_FIRE_AUTOMATION
            putExtra(EXTRA_PRESET_ID, presetId)
            putExtra(EXTRA_SCHEDULED_AT, scheduledAtMs)
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class PhoneAutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext ?: context
        val action = intent.action ?: return
        val presetId = intent.getStringExtra(PhoneAutomationScheduler.EXTRA_PRESET_ID).orEmpty()
        if (presetId.isBlank()) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (action) {
                    PhoneAutomationScheduler.ACTION_DISMISS_AUTOMATION -> {
                        val notifId = intent.getIntExtra(PhoneAutomationScheduler.EXTRA_NOTIF_ID, -1)
                        if (notifId > 0) LocalReminderScheduler.cancelNotification(appCtx, notifId)
                        PhoneAutomationScheduler.clearPendingUnlock(appCtx, presetId)
                        PhoneAgentBus.update { cur ->
                            if (cur.pendingUnlockPrompt?.presetId == presetId) cur.copy(pendingUnlockPrompt = null) else cur
                        }
                        PhoneAgentPresetStore(appCtx).recordPresetRun(
                            presetId,
                            PhoneAutomationRunRecord(
                                timestampMs = System.currentTimeMillis(),
                                ok = false,
                                summary = "已跳过本次定时触发",
                                durationMs = 0L,
                                triggerSource = "定时",
                            ),
                        )
                    }

                    PhoneAutomationScheduler.ACTION_FIRE_AUTOMATION -> {
                        val scheduledAtMs = intent.getLongExtra(
                            PhoneAutomationScheduler.EXTRA_SCHEDULED_AT,
                            System.currentTimeMillis(),
                        )
                        if (!PhoneAutomationScheduler.recordFiredIfNew(presetId, scheduledAtMs)) return@launch

                        val now = ZonedDateTime.now()
                        PhoneAutomationScheduler.syncAll(appCtx, now.plusMinutes(1))

                        val store = PhoneAgentPresetStore(appCtx)
                        val preset = store.findByNameOrId(presetId) ?: return@launch
                        val sched = preset.schedule ?: return@launch
                        if (!sched.enabled) return@launch

                        val reminderSettings = ReminderSettings(appCtx)
                        val quietHours = reminderSettings.load().quietHours
                        if (sched.respectQuietHours && ReminderEngine.isCurrentlyInQuietHours(now, quietHours)) {
                            reminderSettings.appendLog(
                                kind = "手机自动化",
                                title = preset.name,
                                outcome = "安静时段顺延",
                                detail = "触发时间落在安静时段（${quietHours.start}–${quietHours.end}），已顺延至下一周期",
                            )
                            return@launch
                        }

                        val ready = PhoneAutomationScheduler.isScreenUnlockedAndInteractive(appCtx) &&
                            AccessibilityAgentPrefs(appCtx).isEnabled() &&
                            ScreenPerceptionBridge.currentService() != null &&
                            Settings.canDrawOverlays(appCtx)

                        if (ready) {
                            PhoneAgentEngine.startScheduledCountdown(appCtx, preset)
                            reminderSettings.appendLog("手机自动化", preset.name, "定时倒计时已弹出", "3秒后自动执行")
                        } else {
                            val reason = when {
                                !PhoneAutomationScheduler.isScreenUnlockedAndInteractive(appCtx) -> "手机处于锁屏或息屏状态"
                                !AccessibilityAgentPrefs(appCtx).isEnabled() || ScreenPerceptionBridge.currentService() == null -> "无障碍服务暂未连接"
                                else -> "悬浮窗权限未就绪"
                            }
                            PhoneAutomationScheduler.enqueuePendingUnlock(
                                appCtx,
                                PendingUnlockAutomation(
                                    presetId = preset.id,
                                    presetName = preset.name,
                                    triggeredAtMs = System.currentTimeMillis(),
                                ),
                            )
                            PhoneAutomationScheduler.postDeferredAutomationNotification(appCtx, preset, reason)
                            reminderSettings.appendLog("手机自动化", preset.name, "待解锁执行", reason)
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
