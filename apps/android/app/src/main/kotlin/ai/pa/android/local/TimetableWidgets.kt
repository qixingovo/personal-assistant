package ai.pa.android.local

import ai.pa.android.R
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object TimetableWidgetPinBus {
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    @Volatile
    var lastPinnedWeekMode: Boolean? = null
        private set

    fun notifyPinned(weekMode: Boolean) {
        lastPinnedWeekMode = weekMode
        _version.value = System.currentTimeMillis()
    }

    fun notifyInventoryChanged() {
        _version.value = System.currentTimeMillis()
    }
}

class TimetableWidgetPinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TimetableWidgets.ACTION_WIDGET_PINNED) return
        val weekMode = intent.getBooleanExtra(TimetableWidgets.EXTRA_PIN_WEEK_MODE, false)
        TimetableWidgetPinBus.notifyPinned(weekMode)
        TimetableWidgets.refreshAll(context)
    }
}

class TimetableTodayWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        TimetableWidgets.updateTodayWidgets(context, appWidgetManager, appWidgetIds)
        TimetableWidgets.scheduleNextAutoRefresh(context)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        TimetableWidgets.updateTodayWidgets(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        TimetableWidgetPinBus.notifyInventoryChanged()
        TimetableWidgets.scheduleNextAutoRefresh(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        TimetableWidgetPinBus.notifyInventoryChanged()
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        TimetableWidgetPinBus.notifyInventoryChanged()
        if (TimetableWidgets.placementStatus(context).totalCount == 0 && !TimetableDesktopPrefs.isOngoingEnabled(context)) {
            TimetableWidgets.cancelAutoRefresh(context)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == TimetableWidgets.ACTION_REFRESH_WIDGET ||
            intent.action == TimetableWidgets.ACTION_AUTO_REFRESH_WIDGET
        ) {
            TimetableWidgets.refreshAll(context)
        }
    }
}

class TimetableWeekWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        TimetableWidgets.updateWeekWidgets(context, appWidgetManager, appWidgetIds)
        TimetableWidgets.scheduleNextAutoRefresh(context)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        TimetableWidgets.updateWeekWidgets(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        TimetableWidgetPinBus.notifyInventoryChanged()
        TimetableWidgets.scheduleNextAutoRefresh(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        TimetableWidgetPinBus.notifyInventoryChanged()
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        TimetableWidgetPinBus.notifyInventoryChanged()
        if (TimetableWidgets.placementStatus(context).totalCount == 0 && !TimetableDesktopPrefs.isOngoingEnabled(context)) {
            TimetableWidgets.cancelAutoRefresh(context)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == TimetableWidgets.ACTION_REFRESH_WIDGET ||
            intent.action == TimetableWidgets.ACTION_AUTO_REFRESH_WIDGET
        ) {
            TimetableWidgets.refreshAll(context)
        }
    }
}

internal object TimetableWidgets {
    const val ACTION_REFRESH_WIDGET = "ai.pa.android.local.ACTION_REFRESH_TIMETABLE_WIDGET"
    const val ACTION_AUTO_REFRESH_WIDGET = "ai.pa.android.local.ACTION_AUTO_REFRESH_TIMETABLE_WIDGET"
    const val ACTION_WIDGET_PINNED = "ai.pa.android.local.ACTION_TIMETABLE_WIDGET_PINNED"
    const val EXTRA_PIN_WEEK_MODE = "extra_pin_week_mode"

    internal const val MAX_LIVE_BITMAP_PIXELS = 420_000f
    internal const val MAX_PREVIEW_BITMAP_PIXELS = 170_000f
    private const val AUTO_REFRESH_REQ_CODE = 46_010

    data class WidgetPlacementStatus(
        val todayCount: Int,
        val weekCount: Int,
        val pinSupported: Boolean,
    ) {
        val totalCount: Int get() = todayCount + weekCount
        fun countFor(weekMode: Boolean): Int = if (weekMode) weekCount else todayCount
    }

    data class PinRequestResult(
        val accepted: Boolean,
        val beforeCount: Int,
        val message: String,
        val needsManualGuide: Boolean,
    )

    private data class WidgetPalette(
        val bgColor: Int,
        val borderColor: Int,
        val titleColor: Int,
        val subColor: Int,
        val rowBgColor: Int,
        val accentBgColor: Int,
        val dividerColor: Int,
        val highlightColBg: Int,
        val todayHeaderColor: Int,
        val cardCourseAlpha: Int,
    )

    private fun paletteFor(theme: String): WidgetPalette = when (theme) {
        "dark" -> WidgetPalette(
            bgColor = Color.parseColor("#EC161E2B"),
            borderColor = Color.parseColor("#44526B88"),
            titleColor = Color.parseColor("#F8FAFC"),
            subColor = Color.parseColor("#CBD5E1"),
            rowBgColor = Color.parseColor("#223044"),
            accentBgColor = Color.parseColor("#253F63"),
            dividerColor = Color.parseColor("#2C3E57"),
            highlightColBg = Color.parseColor("#1D304D"),
            todayHeaderColor = Color.parseColor("#60A5FA"),
            cardCourseAlpha = 230,
        )
        "glass" -> WidgetPalette(
            bgColor = Color.parseColor("#C2FFFFFF"),
            borderColor = Color.parseColor("#99FFFFFF"),
            titleColor = Color.parseColor("#141E2B"),
            subColor = Color.parseColor("#3B4758"),
            rowBgColor = Color.parseColor("#B2FFFFFF"),
            accentBgColor = Color.parseColor("#D6E7FAFE"),
            dividerColor = Color.parseColor("#558096AE"),
            highlightColBg = Color.parseColor("#78FFFFFF"),
            todayHeaderColor = Color.parseColor("#1D4ED8"),
            cardCourseAlpha = 222,
        )
        else -> WidgetPalette(
            bgColor = Color.parseColor("#FAFCFF"),
            borderColor = Color.parseColor("#D5E1F0"),
            titleColor = Color.parseColor("#1A2636"),
            subColor = Color.parseColor("#4E6278"),
            rowBgColor = Color.parseColor("#F2F6FC"),
            accentBgColor = Color.parseColor("#E1EEFC"),
            dividerColor = Color.parseColor("#E2EBF5"),
            highlightColBg = Color.parseColor("#EDF4FD"),
            todayHeaderColor = Color.parseColor("#2563EB"),
            cardCourseAlpha = 240,
        )
    }

    fun placementStatus(context: Context): WidgetPlacementStatus {
        val appContext = context.applicationContext ?: context
        val mgr = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull()
            ?: return WidgetPlacementStatus(0, 0, false)
        val todayIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(appContext, TimetableTodayWidgetProvider::class.java))
        }.getOrDefault(IntArray(0))
        val weekIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(appContext, TimetableWeekWidgetProvider::class.java))
        }.getOrDefault(IntArray(0))
        val pinSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            runCatching { mgr.isRequestPinAppWidgetSupported }.getOrDefault(false)
        return WidgetPlacementStatus(
            todayCount = todayIds.size,
            weekCount = weekIds.size,
            pinSupported = pinSupported,
        )
    }

    fun refreshAll(context: Context, preloadedTodos: List<JsonObject>? = null) {
        val appContext = context.applicationContext ?: context
        val todos = preloadedTodos ?: TimetableTodoPlanner.loadPendingTodos(appContext)
        val mgr = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull()
        if (mgr != null) {
            val todayIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appContext, TimetableTodayWidgetProvider::class.java))
            }.getOrDefault(IntArray(0))
            if (todayIds.isNotEmpty()) {
                updateTodayWidgets(appContext, mgr, todayIds, todos)
            }
            val weekIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appContext, TimetableWeekWidgetProvider::class.java))
            }.getOrDefault(IntArray(0))
            if (weekIds.isNotEmpty()) {
                updateWeekWidgets(appContext, mgr, weekIds, todos)
            }
        }
        runCatching { TimetableOngoingNotification.syncIfEnabled(appContext, todos) }
        scheduleNextAutoRefresh(appContext, todos)
    }

    fun requestPinWidget(context: Context, weekMode: Boolean): PinRequestResult {
        val appContext = context.applicationContext ?: context
        val label = if (weekMode) "本周课表" else "今日课表"
        val status = placementStatus(appContext)
        val beforeCount = status.countFor(weekMode)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return PinRequestResult(
                accepted = false,
                beforeCount = beforeCount,
                message = "当前系统版本不支持应用内一键固定，请在手机桌面长按空白处添加「$label」小组件。",
                needsManualGuide = true,
            )
        }
        val mgr = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull()
            ?: return PinRequestResult(
                accepted = false,
                beforeCount = beforeCount,
                message = "无法访问系统桌面小组件服务，请从桌面长按手动添加「$label」。",
                needsManualGuide = true,
            )
        if (!mgr.isRequestPinAppWidgetSupported) {
            return PinRequestResult(
                accepted = false,
                beforeCount = beforeCount,
                message = "当前桌面启动器不支持应用内一键添加，请按引导在桌面手动添加「$label」。",
                needsManualGuide = true,
            )
        }

        val provider = ComponentName(
            appContext,
            if (weekMode) TimetableWeekWidgetProvider::class.java else TimetableTodayWidgetProvider::class.java,
        )
        val config = TimetableStore(appContext).load()
        val todos = TimetableTodoPlanner.loadPendingTodos(appContext)
        val previewRv = buildPreviewRemoteViews(appContext, config, weekMode, rawTodos = todos)
        val extras = Bundle().apply {
            putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, previewRv)
        }
        val callbackIntent = Intent(appContext, TimetableWidgetPinReceiver::class.java).apply {
            action = ACTION_WIDGET_PINNED
            putExtra(EXTRA_PIN_WEEK_MODE, weekMode)
        }
        val successCallback = PendingIntent.getBroadcast(
            appContext,
            if (weekMode) 45_002 else 45_001,
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val accepted = runCatching {
            mgr.requestPinAppWidget(provider, extras, successCallback)
        }.getOrDefault(false)

        return if (accepted) {
            PinRequestResult(
                accepted = true,
                beforeCount = beforeCount,
                message = "已向桌面发起添加「$label」请求，请在系统弹窗确认；若未弹出，请开启「桌面快捷方式」权限或手动添加。",
                needsManualGuide = false,
            )
        } else {
            PinRequestResult(
                accepted = false,
                beforeCount = beforeCount,
                message = "桌面拒绝或拦截了一键固定请求，请检查「桌面快捷方式」权限或按引导手动添加。",
                needsManualGuide = true,
            )
        }
    }

    fun isVivoFamily(): Boolean {
        val m = Build.MANUFACTURER.orEmpty().lowercase()
        val b = Build.BRAND.orEmpty().lowercase()
        return m.contains("vivo") || m.contains("iqoo") || b.contains("vivo") || b.contains("iqoo")
    }

    fun openDesktopShortcutPermissionSettings(context: Context): Pair<Boolean, String> {
        val pm = context.packageManager
        val isXiaomiFamily = Build.MANUFACTURER.orEmpty().lowercase().let {
            it.contains("xiaomi") || it.contains("redmi") || it.contains("poco")
        }
        if (isXiaomiFamily) {
            val miuiPermIntent = Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (miuiPermIntent.resolveActivity(pm) != null && runCatching { context.startActivity(miuiPermIntent) }.isSuccess) {
                return true to "已打开系统权限编辑页，请找到「桌面快捷方式 / 在桌面创建快捷方式」并设为「始终允许」。"
            }
        }
        val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (runCatching { context.startActivity(detailsIntent) }.isSuccess) {
            if (isVivoFamily()) {
                true to "vivo 手机请检查权限管理中的「桌面快捷方式」；如 OriginOS 仍隐藏未上架应用小组件，推荐直接使用课表页的「同步到系统日历（配合 vivo 官方日程原子组件）」或「通知栏/锁屏常驻课表」。"
            } else {
                true to "已打开「个人助理」应用详情页，请进入「权限管理 / 其他权限」开启「桌面快捷方式 → 始终允许」。"
            }
        } else {
            false to "无法自动打开系统设置，请手动在系统设置 → 应用管理 → 个人助理 → 权限管理中开启「桌面快捷方式」。"
        }
    }

    internal fun buildPreviewRemoteViews(
        context: Context,
        config: TimetableConfig,
        weekMode: Boolean,
        rawTodos: List<JsonObject> = emptyList(),
    ): RemoteViews {
        val layoutId = if (weekMode) R.layout.widget_timetable_week else R.layout.widget_timetable_today
        val density = context.resources.displayMetrics.density
        val (w, h) = if (weekMode) {
            computeWidgetBitmapSize(300, 300, density, 300, 300, MAX_PREVIEW_BITMAP_PIXELS)
        } else {
            computeWidgetBitmapSize(320, 175, density, 320, 175, MAX_PREVIEW_BITMAP_PIXELS)
        }
        val bmp = if (weekMode) {
            renderWeekBitmap(config, w, h, rawTodos = rawTodos)
        } else {
            renderTodayBitmap(config, w, h, rawTodos = rawTodos)
        }
        return RemoteViews(context.packageName, layoutId).apply {
            setViewVisibility(R.id.widget_placeholder, View.GONE)
            setImageViewBitmap(R.id.widget_image, bmp)
        }
    }

    internal fun renderInAppPreviewBitmap(
        config: TimetableConfig,
        weekMode: Boolean,
        density: Float = 2.4f,
        rawTodos: List<JsonObject> = emptyList(),
    ): Bitmap {
        val (w, h) = if (weekMode) {
            computeWidgetBitmapSize(320, 310, density, 320, 310, MAX_PREVIEW_BITMAP_PIXELS)
        } else {
            computeWidgetBitmapSize(340, 185, density, 340, 185, MAX_PREVIEW_BITMAP_PIXELS)
        }
        return if (weekMode) {
            renderWeekBitmap(config, w, h, rawTodos = rawTodos)
        } else {
            renderTodayBitmap(config, w, h, rawTodos = rawTodos)
        }
    }

    fun updateTodayWidgets(
        context: Context,
        mgr: AppWidgetManager,
        ids: IntArray,
        preloadedTodos: List<JsonObject>? = null,
    ) {
        val config = TimetableStore(context).load()
        val todos = preloadedTodos ?: TimetableTodoPlanner.loadPendingTodos(context)
        val density = context.resources.displayMetrics.density
        for (id in ids) {
            val opts = mgr.getAppWidgetOptions(id)
            updateSingleWidgetWithFallback(
                context = context,
                mgr = mgr,
                id = id,
                layoutId = R.layout.widget_timetable_today,
                reqBase = 41_000,
                refreshBase = 42_000,
            ) { maxPixels ->
                val (w, h) = resolveBitmapSize(opts, density, defaultWdp = 330, defaultHdp = 175, maxPixels = maxPixels)
                renderTodayBitmap(config, w, h, rawTodos = todos)
            }
        }
    }

    fun updateWeekWidgets(
        context: Context,
        mgr: AppWidgetManager,
        ids: IntArray,
        preloadedTodos: List<JsonObject>? = null,
    ) {
        val config = TimetableStore(context).load()
        val todos = preloadedTodos ?: TimetableTodoPlanner.loadPendingTodos(context)
        val density = context.resources.displayMetrics.density
        for (id in ids) {
            val opts = mgr.getAppWidgetOptions(id)
            updateSingleWidgetWithFallback(
                context = context,
                mgr = mgr,
                id = id,
                layoutId = R.layout.widget_timetable_week,
                reqBase = 43_000,
                refreshBase = 44_000,
            ) { maxPixels ->
                val (w, h) = resolveBitmapSize(opts, density, defaultWdp = 330, defaultHdp = 340, maxPixels = maxPixels)
                renderWeekBitmap(config, w, h, rawTodos = todos)
            }
        }
    }

    private fun updateSingleWidgetWithFallback(
        context: Context,
        mgr: AppWidgetManager,
        id: Int,
        layoutId: Int,
        reqBase: Int,
        refreshBase: Int,
        bitmapFactory: (Float) -> Bitmap,
    ) {
        fun buildRv(maxPixels: Float): RemoteViews {
            val bmp = bitmapFactory(maxPixels)
            return RemoteViews(context.packageName, layoutId).apply {
                setViewVisibility(R.id.widget_placeholder, View.GONE)
                setImageViewBitmap(R.id.widget_image, bmp)
                setOnClickPendingIntent(R.id.widget_image, openTimetablePendingIntent(context, reqBase + id))
                setOnClickPendingIntent(R.id.widget_refresh_btn, refreshPendingIntent(context, refreshBase + id))
            }
        }

        val liveAttempt = runCatching {
            mgr.updateAppWidget(id, buildRv(MAX_LIVE_BITMAP_PIXELS))
        }
        if (liveAttempt.isFailure) {
            runCatching {
                mgr.updateAppWidget(id, buildRv(MAX_PREVIEW_BITMAP_PIXELS))
            }
        }
    }

    private fun openTimetablePendingIntent(context: Context, reqCode: Int): PendingIntent {
        val intent = LocalReminderScheduler.buildLaunchIntent(
            context,
            ReminderNavTarget(tab = 1, subScreen = "timetable"),
        )
        return PendingIntent.getActivity(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun refreshPendingIntent(context: Context, reqCode: Int): PendingIntent {
        val intent = Intent(ACTION_REFRESH_WIDGET).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun computeNextWidgetRefreshAtMillis(
        config: TimetableConfig,
        now: ZonedDateTime = ZonedDateTime.now(),
        rawTodos: List<JsonObject> = emptyList(),
    ): Long? {
        val today = now.toLocalDate()
        val parsedTodos = TimetableTodoPlanner.parsePendingTodos(rawTodos, today, now.toLocalTime(), now.zone)
        if (config.courses.isEmpty() && parsedTodos.isEmpty()) return null
        val minFuture = now.plusSeconds(15)
        val candidates = mutableListOf<ZonedDateTime>()

        val todaySessions = TimetableCalculator.sessionsForDate(config, today)
        for (session in todaySessions) {
            val startAt = today.atTime(session.startTime).atZone(now.zone)
            val endAt = today.atTime(session.endTime).atZone(now.zone)
            if (startAt.isAfter(minFuture)) {
                candidates += startAt
                val minsToStart = ChronoUnit.MINUTES.between(now, startAt)
                if (minsToStart in 11L..65L) {
                    val stepTick = now.plusMinutes(10).withSecond(0).withNano(0)
                    if (stepTick.isAfter(minFuture) && stepTick.isBefore(startAt)) {
                        candidates += stepTick
                    }
                }
            }
            if (endAt.isAfter(minFuture)) {
                candidates += endAt
            }
        }

        for (todo in parsedTodos) {
            if (todo.bucket == TodoBucket.TIMED && todo.dueDate == today && todo.dueTime != null) {
                val dueAt = today.atTime(todo.dueTime).atZone(now.zone)
                if (dueAt.isAfter(minFuture)) {
                    candidates += dueAt
                    val minsToDue = ChronoUnit.MINUTES.between(now, dueAt)
                    if (minsToDue in 11L..65L) {
                        val stepTick = now.plusMinutes(10).withSecond(0).withNano(0)
                        if (stepTick.isAfter(minFuture) && stepTick.isBefore(dueAt)) {
                            candidates += stepTick
                        }
                    }
                }
            }
        }

        // Always include next-day midnight rollover so day-of-week & tomorrow preview flip cleanly
        val midnightRoll = today.plusDays(1).atTime(0, 1).atZone(now.zone)
        if (midnightRoll.isAfter(minFuture)) {
            candidates += midnightRoll
        }

        return candidates.minOfOrNull { it.toInstant().toEpochMilli() }
    }

    fun scheduleNextAutoRefresh(context: Context, preloadedTodos: List<JsonObject>? = null) {
        val appContext = context.applicationContext ?: context
        val alarmManager = runCatching { appContext.getSystemService(AlarmManager::class.java) }.getOrNull() ?: return
        val status = placementStatus(appContext)
        val ongoingEnabled = TimetableDesktopPrefs.isOngoingEnabled(appContext)
        if (status.totalCount == 0 && !ongoingEnabled) {
            cancelAutoRefresh(appContext)
            return
        }
        val config = TimetableStore(appContext).load()
        val todos = preloadedTodos ?: TimetableTodoPlanner.loadPendingTodos(appContext)
        val triggerAt = computeNextWidgetRefreshAtMillis(config, rawTodos = todos)
        if (triggerAt == null) {
            cancelAutoRefresh(appContext)
            return
        }
        val pi = autoRefreshPendingIntent(appContext)
        runCatching {
            val exactOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (exactOk) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pi)
            }
        }
    }

    fun cancelAutoRefresh(context: Context) {
        val appContext = context.applicationContext ?: context
        val alarmManager = runCatching { appContext.getSystemService(AlarmManager::class.java) }.getOrNull() ?: return
        runCatching { alarmManager.cancel(autoRefreshPendingIntent(appContext)) }
    }

    private fun autoRefreshPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, TimetableTodayWidgetProvider::class.java).apply {
            action = ACTION_AUTO_REFRESH_WIDGET
        }
        return PendingIntent.getBroadcast(
            context,
            AUTO_REFRESH_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun resolveBitmapSize(
        options: Bundle?,
        density: Float,
        defaultWdp: Int,
        defaultHdp: Int,
        maxPixels: Float,
    ): Pair<Int, Int> {
        val minWdp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
        val maxHdp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0
        return computeWidgetBitmapSize(minWdp, maxHdp, density, defaultWdp, defaultHdp, maxPixels)
    }

    internal fun computeWidgetBitmapSize(
        minWidthDp: Int,
        maxHeightDp: Int,
        density: Float,
        defaultWdp: Int,
        defaultHdp: Int,
        maxPixels: Float = MAX_LIVE_BITMAP_PIXELS,
    ): Pair<Int, Int> {
        val dpW = if (minWidthDp > 60) minWidthDp else defaultWdp
        val dpH = if (maxHeightDp > 60) maxHeightDp else defaultHdp
        val scaleDensity = density.coerceIn(1.5f, 3.0f)
        var w = (dpW * scaleDensity).roundToInt().coerceIn(260, 1080)
        var h = (dpH * scaleDensity).roundToInt().coerceIn(150, 1080)
        val pixels = w.toFloat() * h.toFloat()
        if (pixels > maxPixels && maxPixels > 0f) {
            val scale = sqrt(maxPixels / pixels)
            w = (w * scale).roundToInt().coerceAtLeast(240)
            h = (h * scale).roundToInt().coerceAtLeast(140)
        }
        return w to h
    }

    private data class TodayWidgetRow(
        val sortTime: LocalTime,
        val orderBucket: Int,
        val title: String,
        val rightLabel: String,
        val accentColor: Int,
        val isHighlighted: Boolean,
        val tag: String? = null,
        val tagColor: Int = Color.parseColor("#F59E0B"),
    )

    internal fun renderTodayBitmap(
        config: TimetableConfig,
        w: Int,
        h: Int,
        now: LocalDateTime = LocalDateTime.now(),
        rawTodos: List<JsonObject> = emptyList(),
    ): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pal = paletteFor(config.widgetTheme)
        val pad = min(w, h) * 0.055f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.bgColor }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (min(w, h) * 0.008f).coerceIn(1.5f, 3f)
            color = pal.borderColor
        }
        val radius = (min(w, h) * 0.09f).coerceIn(18f, 36f)
        val outer = RectF(1.5f, 1.5f, w - 1.5f, h - 1.5f)
        canvas.drawRoundRect(outer, radius, radius, bgPaint)
        canvas.drawRoundRect(outer, radius, radius, borderPaint)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.titleColor
            textSize = (h * 0.078f).coerceIn(15f, 34f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.subColor
            textSize = (h * 0.058f).coerceIn(12f, 24f)
        }

        val today = now.toLocalDate()
        val week = TimetableCalculator.currentWeekNumber(config, today)
        val todaySessions = TimetableCalculator.sessionsForDate(config, today)
        val (highlightSession, isOngoing) = TimetableCalculator.nextOrOngoingSession(config, now)
        val tomorrow = today.plusDays(1)
        val tomorrowSessions = TimetableCalculator.sessionsForDate(config, tomorrow)

        val parsedTodos = TimetableTodoPlanner.parsePendingTodos(rawTodos, today, now.toLocalTime())
        val todoPlan = TimetableTodoPlanner.planForDayAndWeek(parsedTodos, today)
        val showTomorrowPreview = todaySessions.isNotEmpty() && highlightSession == null && todoPlan.todayRelevantCount == 0
        val displayDate = if (showTomorrowPreview) tomorrow else today
        val displaySessions = if (showTomorrowPreview) tomorrowSessions else todaySessions
        val headerPrefix = when {
            showTomorrowPreview -> "明日预告"
            config.courses.isEmpty() && todoPlan.totalPendingCount > 0 -> "今日待办"
            else -> "今日日程"
        }

        val todoSuffix = if (!showTomorrowPreview && todoPlan.totalPendingCount > 0) " · ${todoPlan.totalPendingCount}待办" else ""
        var headerRight = "↻"
        if (config.courses.isNotEmpty() || todoPlan.totalPendingCount > 0) {
            val statusLabel = when {
                highlightSession != null && isOngoing -> "上课中$todoSuffix"
                highlightSession != null -> {
                    val mins = ChronoUnit.MINUTES.between(now.toLocalTime(), highlightSession.startTime).coerceAtLeast(0L)
                    val base = if (mins < 60L) "${mins}分后" else "${mins / 60}小时后"
                    "$base$todoSuffix"
                }
                showTomorrowPreview -> "明日${tomorrowSessions.size}节"
                todoPlan.totalPendingCount > 0 -> "待办${todoPlan.totalPendingCount}项"
                else -> "今日无课"
            }
            headerRight = "$statusLabel  ↻"
        }

        val topY = pad + titlePaint.textSize
        val headerRightPaint = TextPaint(subPaint).apply {
            color = pal.todayHeaderColor
            typeface = Typeface.DEFAULT_BOLD
        }
        val rWidth = headerRightPaint.measureText(headerRight)
        val headerLeftText = TextUtils.ellipsize(
            "$headerPrefix · ${weekdayLabelCn(displayDate.dayOfWeek.value)} 第${week}周",
            titlePaint,
            (w - pad * 2.4f - rWidth).coerceAtLeast(80f),
            TextUtils.TruncateAt.END,
        ).toString()
        canvas.drawText(headerLeftText, pad, topY, titlePaint)
        canvas.drawText(headerRight, w - pad - rWidth, topY, headerRightPaint)

        var y = topY + h * 0.055f
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.dividerColor
            strokeWidth = (h * 0.005f).coerceIn(1f, 2.5f)
        }
        canvas.drawLine(pad, y, w - pad, y, linePaint)
        y += h * 0.045f

        if (config.courses.isEmpty() && todoPlan.totalPendingCount == 0) {
            canvas.drawText("尚未导入课表或待办，点击进入设置", pad, y + subPaint.textSize * 1.4f, subPaint)
            return bmp
        }

        val rows = mutableListOf<TodayWidgetRow>()
        val orderedSessions = if (!showTomorrowPreview && highlightSession != null) {
            val idx = displaySessions.indexOfFirst { it.entry.id == highlightSession.entry.id }
            if (idx > 0) displaySessions.drop(idx) else displaySessions
        } else displaySessions

        for (s in orderedSessions) {
            val isHi = !showTomorrowPreview && highlightSession?.entry?.id == s.entry.id
            val dotColor = runCatching { Color.parseColor(pickCourseColorHex(s.entry.name, s.entry.colorHex)) }
                .getOrDefault(pal.todayHeaderColor)
            val roomText = if (s.entry.room.isNotBlank()) " · ${s.entry.room}" else ""
            rows += TodayWidgetRow(
                sortTime = s.startTime,
                orderBucket = 0,
                title = s.entry.name + roomText,
                rightLabel = "${s.startLabel}-${s.endLabel}",
                accentColor = dotColor,
                isHighlighted = isHi,
                tag = null,
            )
        }

        if (!showTomorrowPreview) {
            val amberColor = Color.parseColor("#F59E0B")
            val roseColor = Color.parseColor("#EF4444")
            val tealColor = Color.parseColor("#0EA5E9")
            for (t in todoPlan.timedForDate) {
                rows += TodayWidgetRow(
                    sortTime = t.dueTime ?: LocalTime.MAX,
                    orderBucket = 0,
                    title = t.title,
                    rightLabel = t.dueLabel,
                    accentColor = amberColor,
                    isHighlighted = false,
                    tag = "待办",
                    tagColor = amberColor,
                )
            }
            for (t in todoPlan.overdue) {
                rows += TodayWidgetRow(
                    sortTime = t.dueTime ?: LocalTime.MIN,
                    orderBucket = 1,
                    title = t.title,
                    rightLabel = t.dueLabel,
                    accentColor = roseColor,
                    isHighlighted = false,
                    tag = "逾期",
                    tagColor = roseColor,
                )
            }
            for (t in todoPlan.allDayForDate) {
                rows += TodayWidgetRow(
                    sortTime = LocalTime.MAX,
                    orderBucket = 2,
                    title = t.title,
                    rightLabel = t.dueLabel,
                    accentColor = amberColor,
                    isHighlighted = false,
                    tag = "待办",
                    tagColor = amberColor,
                )
            }
            for (t in todoPlan.undated) {
                rows += TodayWidgetRow(
                    sortTime = LocalTime.MAX,
                    orderBucket = 3,
                    title = t.title,
                    rightLabel = t.dueLabel,
                    accentColor = tealColor,
                    isHighlighted = false,
                    tag = "待办",
                    tagColor = tealColor,
                )
            }
        }

        if (rows.isEmpty()) {
            canvas.drawText("今日全天无课无待办，点击查看整周课表", pad, y + subPaint.textSize * 1.4f, subPaint)
            return bmp
        }

        val sortedRows = rows.sortedWith(compareBy<TodayWidgetRow> { it.orderBucket }.thenBy { it.sortTime })
        val hasOverflow = sortedRows.size > 4
        val maxRows = if (hasOverflow) 3 else sortedRows.size
        val footerReserve = if (hasOverflow) h * 0.11f else 0f
        val availH = (h - y - pad - footerReserve).coerceAtLeast(40f)
        val rowGap = h * 0.032f
        val rowH = ((availH - rowGap * (maxRows - 1).coerceAtLeast(0)) / maxRows.coerceAtLeast(1))
            .coerceIn(26f, h * 0.25f)
        val rowRadius = (rowH * 0.24f).coerceIn(8f, 18f)

        val rowTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.titleColor
            textSize = (rowH * 0.42f).coerceIn(12f, 28f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val rowTimePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (rowH * 0.35f).coerceIn(10f, 24f)
        }
        val rowTagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (rowH * 0.28f).coerceIn(9f, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }

        for (i in 0 until maxRows) {
            val item = sortedRows[i]
            val rect = RectF(pad, y, w - pad, y + rowH)
            val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (item.isHighlighted) pal.accentBgColor else pal.rowBgColor
            }
            canvas.drawRoundRect(rect, rowRadius, rowRadius, cardPaint)

            val barW = (w * 0.011f).coerceIn(4f, 8f)
            val barInset = (rowH * 0.16f).coerceIn(5f, 10f)
            val barRect = RectF(rect.left + barInset * 0.8f, rect.top + barInset, rect.left + barInset * 0.8f + barW, rect.bottom - barInset)
            canvas.drawRoundRect(barRect, barW * 0.5f, barW * 0.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = item.accentColor })

            rowTimePaint.color = if (item.isHighlighted) pal.todayHeaderColor else if (item.tag == "逾期") item.tagColor else pal.subColor
            rowTimePaint.typeface = if (item.isHighlighted || item.tag == "逾期") Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val timeW = rowTimePaint.measureText(item.rightLabel)
            val fm = rowTitlePaint.fontMetrics
            val textBaseY = rect.centerY() - (fm.ascent + fm.descent) / 2f

            var leftX = barRect.right + (w * 0.020f).coerceIn(8f, 16f)
            if (item.tag != null) {
                val tagTextW = rowTagPaint.measureText(item.tag)
                val tagPadH = (w * 0.012f).coerceIn(6f, 12f)
                val tagW = tagTextW + tagPadH * 2f
                val tagH = (rowH * 0.54f).coerceIn(16f, 34f)
                val tagTop = rect.centerY() - tagH / 2f
                val tagRect = RectF(leftX, tagTop, leftX + tagW, tagTop + tagH)
                canvas.drawRoundRect(tagRect, tagH * 0.35f, tagH * 0.35f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = item.tagColor })
                val tagFm = rowTagPaint.fontMetrics
                val tagBaseY = tagRect.centerY() - (tagFm.ascent + tagFm.descent) / 2f
                canvas.drawText(item.tag, tagRect.left + tagPadH, tagBaseY, rowTagPaint)
                leftX = tagRect.right + (w * 0.016f).coerceIn(6f, 12f)
            }

            val rightMargin = (w * 0.025f).coerceIn(10f, 18f)
            val maxCourseW = (rect.right - rightMargin - timeW - leftX - 12f).coerceAtLeast(50f)
            val titleText = TextUtils.ellipsize(item.title, rowTitlePaint, maxCourseW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(titleText, leftX, textBaseY, rowTitlePaint)

            val timeFm = rowTimePaint.fontMetrics
            val timeBaseY = rect.centerY() - (timeFm.ascent + timeFm.descent) / 2f
            canvas.drawText(item.rightLabel, rect.right - rightMargin - timeW, timeBaseY, rowTimePaint)
            y += rowH + rowGap
        }

        if (hasOverflow) {
            val overflowCount = sortedRows.size - maxRows
            val footerPaint = TextPaint(subPaint).apply {
                color = pal.todayHeaderColor
                textSize = (h * 0.052f).coerceIn(11f, 21f)
            }
            val footerText = "还有 $overflowCount 项安排，点击查看全部 ›"
            val fW = footerPaint.measureText(footerText)
            canvas.drawText(footerText, (w - fW) / 2f, h - pad * 0.55f, footerPaint)
        }

        return bmp
    }

    private fun mapTimeToSectionNode(config: TimetableConfig, time: LocalTime, maxNodes: Int): Int {
        val slots = config.timeSlots.ifEmpty { defaultTimetableTimeSlots() }
        var bestNode = 1
        var bestDiff = Long.MAX_VALUE
        for (slot in slots) {
            val n = slot.node.coerceIn(1, maxNodes)
            val start = TimetableCalculator.parseFlexibleTime(slot.startTime) ?: continue
            val diff = abs(ChronoUnit.MINUTES.between(start, time))
            if (diff < bestDiff) {
                bestDiff = diff
                bestNode = n
            }
        }
        return bestNode.coerceIn(1, maxNodes)
    }

    internal fun renderWeekBitmap(
        config: TimetableConfig,
        w: Int,
        h: Int,
        today: LocalDate = LocalDate.now(),
        rawTodos: List<JsonObject> = emptyList(),
    ): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pal = paletteFor(config.widgetTheme)
        val pad = min(w, h) * 0.036f

        val radius = (min(w, h) * 0.06f).coerceIn(18f, 36f)
        val outer = RectF(1.5f, 1.5f, w - 1.5f, h - 1.5f)
        canvas.drawRoundRect(outer, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.bgColor })
        canvas.drawRoundRect(outer, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (min(w, h) * 0.006f).coerceIn(1.5f, 3f)
            color = pal.borderColor
        })

        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.titleColor
            textSize = (h * 0.044f).coerceIn(13f, 28f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.subColor
            textSize = (h * 0.030f).coerceIn(9f, 20f)
        }

        val week = TimetableCalculator.currentWeekNumber(config, today)
        val days = if (config.showWeekend) 7 else 5
        val weekDates = (1..days).map { TimetableCalculator.dateFor(config, week, it) }
        val parsedTodos = TimetableTodoPlanner.parsePendingTodos(rawTodos, today)
        val todoPlan = TimetableTodoPlanner.planForDayAndWeek(parsedTodos, today, weekDates.toSet())
        val weekTodoCount = todoPlan.weekDated.values.sumOf { it.size }
        val hasFooter = weekTodoCount > 0 || todoPlan.undated.isNotEmpty()

        val topBase = pad + headerPaint.textSize
        val titleStr = TextUtils.ellipsize(
            "${config.termName} · 第${week}周",
            headerPaint,
            (w - pad * 3.8f).coerceAtLeast(80f),
            TextUtils.TruncateAt.END,
        ).toString()
        canvas.drawText(titleStr, pad, topBase, headerPaint)
        val refreshText = "↻"
        val refreshPaint = TextPaint(headerPaint).apply { color = pal.todayHeaderColor }
        canvas.drawText(refreshText, w - pad - refreshPaint.measureText(refreshText), topBase, refreshPaint)

        if (config.courses.isEmpty() && todoPlan.totalPendingCount == 0) {
            canvas.drawText("尚未导入课程表或待办，点击进入导入", pad, h * 0.5f, smallPaint)
            return bmp
        }

        val nodes = config.maxNodes.coerceIn(8, 14)
        val gridTop = topBase + h * 0.025f
        val dayHeaderH = h * 0.072f
        val footerH = if (hasFooter) h * 0.062f else 0f
        val timeColW = w * 0.078f
        val gridW = w - pad * 2 - timeColW
        val colW = gridW / days.toFloat()
        val bodyTop = gridTop + dayHeaderH
        val bodyH = (h - bodyTop - pad - footerH).coerceAtLeast(80f)
        val rowH = bodyH / nodes.toFloat()

        // Day headers & today column highlight
        val todayDow = today.dayOfWeek.value
        val amberBadgeColor = Color.parseColor("#F59E0B")
        val roseBadgeColor = Color.parseColor("#EF4444")
        for (d in 1..days) {
            val cx = timeColW + pad + (d - 1) * colW
            val dDate = weekDates[d - 1]
            val isToday = dDate == today || d == todayDow
            if (isToday) {
                canvas.drawRoundRect(
                    RectF(cx + 1f, gridTop, cx + colW - 1f, h - pad - footerH),
                    8f,
                    8f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.highlightColBg },
                )
            }
            val dLabel = weekdayLabelCn(d).replace("周", "")
            val dateNum = "${dDate.monthValue}/${dDate.dayOfMonth}"
            smallPaint.color = if (isToday) pal.todayHeaderColor else pal.titleColor
            smallPaint.typeface = if (isToday) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            canvas.drawText(dLabel, cx + (colW - smallPaint.measureText(dLabel)) / 2f, gridTop + smallPaint.textSize + 2f, smallPaint)

            val dayTodos = todoPlan.weekDated[dDate].orEmpty()
            val dateSuffix = if (dayTodos.isNotEmpty()) " ·${dayTodos.size}待" else ""
            smallPaint.color = when {
                dayTodos.any { it.isOverdue } -> roseBadgeColor
                dayTodos.isNotEmpty() -> amberBadgeColor
                isToday -> pal.todayHeaderColor
                else -> pal.subColor
            }
            smallPaint.typeface = if (dayTodos.isNotEmpty()) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val dateText = TextUtils.ellipsize(dateNum + dateSuffix, smallPaint, (colW - 4f).coerceAtLeast(24f), TextUtils.TruncateAt.END).toString()
            canvas.drawText(dateText, cx + (colW - smallPaint.measureText(dateText)) / 2f, gridTop + dayHeaderH - 4f, smallPaint)
        }

        // Section numbers & faint grid dividers
        val gridLinePaint = Paint().apply {
            color = pal.dividerColor
            strokeWidth = (h * 0.002f).coerceIn(1f, 2f)
        }
        smallPaint.typeface = Typeface.DEFAULT
        for (n in 1..nodes) {
            val ry = bodyTop + (n - 1) * rowH
            canvas.drawLine(pad + timeColW, ry, w - pad, ry, gridLinePaint)
            val nStr = n.toString()
            smallPaint.color = pal.subColor
            canvas.drawText(nStr, pad + (timeColW - smallPaint.measureText(nStr)) / 2f, ry + rowH * 0.65f, smallPaint)
        }

        // Draw current week courses
        val courseTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (colW * 0.20f).coerceIn(9f, 20f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val courseRoomPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EBF5FF")
            textSize = (colW * 0.165f).coerceIn(7.5f, 16f)
        }

        for (c in config.courses) {
            if (c.dayOfWeek !in 1..days) continue
            if (!c.matchesWeek(week)) continue
            val sNode = c.startNode.coerceIn(1, nodes)
            val eNode = c.endNode.coerceIn(sNode, nodes)
            val left = pad + timeColW + (c.dayOfWeek - 1) * colW + 2f
            val right = left + colW - 4f
            val top = bodyTop + (sNode - 1) * rowH + 1.5f
            val bottom = bodyTop + eNode * rowH - 1.5f
            val rect = RectF(left, top, right, bottom)
            val baseColor = runCatching { Color.parseColor(pickCourseColorHex(c.name, c.colorHex)) }
                .getOrDefault(Color.parseColor("#3B82F6"))
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = baseColor
                alpha = pal.cardCourseAlpha
            }
            val blockRadius = (colW * 0.12f).coerceIn(6f, 12f)
            canvas.drawRoundRect(rect, blockRadius, blockRadius, boxPaint)

            val padX = (colW * 0.06f).coerceIn(3f, 6f)
            val innerW = (rect.width() - padX * 2f).coerceAtLeast(10f)
            val name = c.name
            val line1End = courseTitlePaint.breakText(name, true, innerW, null).coerceAtLeast(1)
            val l1 = name.substring(0, line1End)
            val lineH = courseTitlePaint.textSize * 1.12f
            canvas.drawText(l1, rect.left + padX, rect.top + courseTitlePaint.textSize + 2f, courseTitlePaint)
            if (line1End < name.length && rect.height() > lineH * 2.15f) {
                val rem = TextUtils.ellipsize(name.substring(line1End), courseTitlePaint, innerW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(rem, rect.left + padX, rect.top + courseTitlePaint.textSize + lineH + 2f, courseTitlePaint)
            }
            if (c.room.isNotBlank() && rect.height() > lineH * 2.95f) {
                val rStr = TextUtils.ellipsize(c.room, courseRoomPaint, innerW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(rStr, rect.left + padX, rect.bottom - 5f, courseRoomPaint)
            }
        }

        // Overlay timed/dated todos onto week columns
        val todoPillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (colW * 0.175f).coerceIn(8f, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val todoOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.WHITE
        }
        for (d in 1..days) {
            val dDate = weekDates[d - 1]
            val dayTodos = todoPlan.weekDated[dDate].orEmpty()
            var unpositionedOffset = 0
            for (t in dayTodos) {
                val targetNode = if (t.dueTime != null) {
                    mapTimeToSectionNode(config, t.dueTime, nodes)
                } else {
                    (1 + unpositionedOffset++).coerceIn(1, nodes)
                }
                val left = pad + timeColW + (d - 1) * colW + 3f
                val right = left + colW - 6f
                val slotTop = bodyTop + (targetNode - 1) * rowH + 2f
                val pillH = rowH.coerceAtMost(todoPillPaint.textSize * 1.75f).coerceAtLeast(14f)
                val rect = RectF(left, slotTop, right, slotTop + pillH)
                val pillColor = if (t.isOverdue) roseBadgeColor else amberBadgeColor
                canvas.drawRoundRect(rect, 6f, 6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pillColor })
                canvas.drawRoundRect(rect, 6f, 6f, todoOutlinePaint)
                val padX = (colW * 0.05f).coerceIn(2f, 5f)
                val label = TextUtils.ellipsize("待·${t.title}", todoPillPaint, (rect.width() - padX * 2f).coerceAtLeast(10f), TextUtils.TruncateAt.END).toString()
                val fm = todoPillPaint.fontMetrics
                val baseY = rect.centerY() - (fm.ascent + fm.descent) / 2f
                canvas.drawText(label, rect.left + padX, baseY, todoPillPaint)
            }
        }

        if (hasFooter) {
            val summary = buildString {
                if (weekTodoCount > 0) append("本周待办 ${weekTodoCount} 项")
                if (todoPlan.overdue.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("含 ${todoPlan.overdue.size} 逾期")
                }
                if (todoPlan.undated.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("无期限 ${todoPlan.undated.size} 项")
                }
            }
            val footerPaint = TextPaint(smallPaint).apply {
                color = if (todoPlan.overdue.isNotEmpty()) roseBadgeColor else pal.todayHeaderColor
                typeface = Typeface.DEFAULT_BOLD
            }
            val fText = TextUtils.ellipsize(summary, footerPaint, (w - pad * 2f).coerceAtLeast(60f), TextUtils.TruncateAt.END).toString()
            canvas.drawText(fText, pad, h - pad * 0.6f, footerPaint)
        }

        return bmp
    }
}
