package ai.pa.android.local

import ai.pa.android.R
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.min
import kotlin.math.sqrt

class TimetableTodayWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        TimetableWidgets.updateTodayWidgets(context, appWidgetManager, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        TimetableWidgets.updateTodayWidgets(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == TimetableWidgets.ACTION_REFRESH_WIDGET) {
            TimetableWidgets.refreshAll(context)
        }
    }
}

class TimetableWeekWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        TimetableWidgets.updateWeekWidgets(context, appWidgetManager, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        TimetableWidgets.updateWeekWidgets(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == TimetableWidgets.ACTION_REFRESH_WIDGET) {
            TimetableWidgets.refreshAll(context)
        }
    }
}

internal object TimetableWidgets {
    const val ACTION_REFRESH_WIDGET = "ai.pa.android.local.ACTION_REFRESH_TIMETABLE_WIDGET"
    private const val MAX_BITMAP_PIXELS = 175_000f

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
            bgColor = Color.parseColor("#EA161E2B"),
            borderColor = Color.parseColor("#33445C78"),
            titleColor = Color.parseColor("#F1F5F9"),
            subColor = Color.parseColor("#94A3B8"),
            rowBgColor = Color.parseColor("#1F2A3B"),
            accentBgColor = Color.parseColor("#243B59"),
            dividerColor = Color.parseColor("#263549"),
            highlightColBg = Color.parseColor("#1C2C45"),
            todayHeaderColor = Color.parseColor("#60A5FA"),
            cardCourseAlpha = 220,
        )
        "glass" -> WidgetPalette(
            bgColor = Color.parseColor("#A8FFFFFF"),
            borderColor = Color.parseColor("#88FFFFFF"),
            titleColor = Color.parseColor("#182230"),
            subColor = Color.parseColor("#475467"),
            rowBgColor = Color.parseColor("#8CFFFFFF"),
            accentBgColor = Color.parseColor("#CBE3EFFB"),
            dividerColor = Color.parseColor("#448096AE"),
            highlightColBg = Color.parseColor("#55FFFFFF"),
            todayHeaderColor = Color.parseColor("#1F6FEB"),
            cardCourseAlpha = 212,
        )
        else -> WidgetPalette(
            bgColor = Color.parseColor("#FAFCFF"),
            borderColor = Color.parseColor("#DCE6F2"),
            titleColor = Color.parseColor("#1F2D3D"),
            subColor = Color.parseColor("#5C6F84"),
            rowBgColor = Color.parseColor("#F3F7FC"),
            accentBgColor = Color.parseColor("#E3EFFB"),
            dividerColor = Color.parseColor("#E4ECF4"),
            highlightColBg = Color.parseColor("#EEF5FD"),
            todayHeaderColor = Color.parseColor("#2563EB"),
            cardCourseAlpha = 235,
        )
    }

    fun refreshAll(context: Context) {
        val appContext = context.applicationContext ?: context
        val mgr = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull() ?: return
        val todayIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(appContext, TimetableTodayWidgetProvider::class.java))
        }.getOrDefault(IntArray(0))
        if (todayIds.isNotEmpty()) {
            updateTodayWidgets(appContext, mgr, todayIds)
        }
        val weekIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(appContext, TimetableWeekWidgetProvider::class.java))
        }.getOrDefault(IntArray(0))
        if (weekIds.isNotEmpty()) {
            updateWeekWidgets(appContext, mgr, weekIds)
        }
    }

    fun requestPinWidget(context: Context, weekMode: Boolean): Pair<Boolean, String> {
        val appContext = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false to "当前系统版本不支持应用内一键固定，请在手机桌面双指捏合添加「${if (weekMode) "本周课表" else "今日课表"}」小组件。"
        }
        val mgr = runCatching { AppWidgetManager.getInstance(appContext) }.getOrNull()
            ?: return false to "无法访问系统桌面小组件服务。"
        if (!mgr.isRequestPinAppWidgetSupported) {
            return false to "当前桌面启动器不支持应用内一键添加，请长按桌面空白处选择「小组件 → 个人助理 → ${if (weekMode) "本周课表" else "今日课表"}」。"
        }
        val provider = ComponentName(
            appContext,
            if (weekMode) TimetableWeekWidgetProvider::class.java else TimetableTodayWidgetProvider::class.java,
        )
        val ok = runCatching { mgr.requestPinAppWidget(provider, null, null) }.getOrDefault(false)
        return if (ok) {
            true to "已向桌面发起添加「${if (weekMode) "本周课表" else "今日课表"}」请求，请在系统弹窗确认放置。"
        } else {
            false to "桌面未响应一键固定请求，请长按桌面空白处手动添加小组件。"
        }
    }

    fun updateTodayWidgets(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        val config = TimetableStore(context).load()
        for (id in ids) {
            val (w, h) = resolveBitmapSize(mgr.getAppWidgetOptions(id), defaultW = 460, defaultH = 250)
            val bmp = renderTodayBitmap(config, w, h)
            val rv = RemoteViews(context.packageName, R.layout.widget_timetable_today).apply {
                setImageViewBitmap(R.id.widget_image, bmp)
                setOnClickPendingIntent(R.id.widget_image, openTimetablePendingIntent(context, 41001 + id))
                setOnClickPendingIntent(R.id.widget_refresh_btn, refreshPendingIntent(context, 42001 + id))
            }
            runCatching { mgr.updateAppWidget(id, rv) }
        }
    }

    fun updateWeekWidgets(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        val config = TimetableStore(context).load()
        for (id in ids) {
            val (w, h) = resolveBitmapSize(mgr.getAppWidgetOptions(id), defaultW = 410, defaultH = 420)
            val bmp = renderWeekBitmap(config, w, h)
            val rv = RemoteViews(context.packageName, R.layout.widget_timetable_week).apply {
                setImageViewBitmap(R.id.widget_image, bmp)
                setOnClickPendingIntent(R.id.widget_image, openTimetablePendingIntent(context, 43001 + id))
                setOnClickPendingIntent(R.id.widget_refresh_btn, refreshPendingIntent(context, 44001 + id))
            }
            runCatching { mgr.updateAppWidget(id, rv) }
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

    private fun resolveBitmapSize(options: Bundle?, defaultW: Int, defaultH: Int): Pair<Int, Int> {
        val dpW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)?.takeIf { it > 60 } ?: defaultW
        val dpH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)?.takeIf { it > 60 } ?: defaultH
        var w = (dpW * 1.45f).toInt().coerceIn(260, 560)
        var h = (dpH * 1.45f).toInt().coerceIn(160, 560)
        val pixels = w.toFloat() * h.toFloat()
        if (pixels > MAX_BITMAP_PIXELS) {
            val scale = sqrt(MAX_BITMAP_PIXELS / pixels)
            w = (w * scale).toInt().coerceAtLeast(220)
            h = (h * scale).toInt().coerceAtLeast(140)
        }
        return w to h
    }

    private fun renderTodayBitmap(
        config: TimetableConfig,
        w: Int,
        h: Int,
        now: LocalDateTime = LocalDateTime.now(),
    ): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pal = paletteFor(config.widgetTheme)
        val pad = min(w, h) * 0.055f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.bgColor }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = pal.borderColor
        }
        val outer = RectF(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(outer, 24f, 24f, bgPaint)
        canvas.drawRoundRect(outer, 24f, 24f, borderPaint)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.titleColor
            textSize = (h * 0.072f).coerceIn(14f, 22f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.subColor
            textSize = (h * 0.056f).coerceIn(11f, 16f)
        }

        val today = now.toLocalDate()
        val week = TimetableCalculator.currentWeekNumber(config, today)
        val todaySessions = TimetableCalculator.sessionsForDate(config, today)
        val (highlightSession, isOngoing) = TimetableCalculator.nextOrOngoingSession(config, now)
        val tomorrow = today.plusDays(1)
        val tomorrowSessions = TimetableCalculator.sessionsForDate(config, tomorrow)

        val showTomorrowPreview = todaySessions.isNotEmpty() && highlightSession == null
        val displayDate = if (showTomorrowPreview) tomorrow else today
        val displayList = if (showTomorrowPreview) tomorrowSessions else todaySessions
        val headerPrefix = if (showTomorrowPreview) "明日预告" else "今日课程"

        var headerRight = "↻"
        if (config.courses.isNotEmpty()) {
            val statusLabel = when {
                highlightSession != null && isOngoing -> "上课中"
                highlightSession != null -> {
                    val mins = ChronoUnit.MINUTES.between(now.toLocalTime(), highlightSession.startTime).coerceAtLeast(0L)
                    if (mins < 60L) "${mins}分后" else "${mins / 60}小时后"
                }
                showTomorrowPreview -> "明日${tomorrowSessions.size}节"
                else -> "今日无课"
            }
            headerRight = "$statusLabel  ↻"
        }

        val topY = pad + titlePaint.textSize
        canvas.drawText("$headerPrefix · ${weekdayLabelCn(displayDate.dayOfWeek.value)} 第${week}周", pad, topY, titlePaint)
        val rWidth = subPaint.measureText(headerRight)
        canvas.drawText(headerRight, w - pad - rWidth, topY, subPaint.apply { color = pal.todayHeaderColor })
        subPaint.color = pal.subColor

        var y = topY + h * 0.055f
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.dividerColor; strokeWidth = 1.5f }
        canvas.drawLine(pad, y, w - pad, y, linePaint)
        y += h * 0.045f

        if (config.courses.isEmpty()) {
            canvas.drawText("尚未导入课程表，点击导入 WakeUp / .ics", pad, y + subPaint.textSize * 1.4f, subPaint)
            return bmp
        }

        if (displayList.isEmpty()) {
            canvas.drawText("今日全天无课，可点击查看整周课表", pad, y + subPaint.textSize * 1.4f, subPaint)
            return bmp
        }

        // Order so ongoing/next appears near top if long day
        val orderedList = if (!showTomorrowPreview && highlightSession != null) {
            val idx = displayList.indexOfFirst { it.entry.id == highlightSession.entry.id }
            if (idx > 0) displayList.drop(idx) else displayList
        } else displayList

        val availH = h - y - pad
        val maxRows = orderedList.size.coerceAtMost(4)
        val rowGap = h * 0.032f
        val rowH = ((availH - rowGap * (maxRows - 1).coerceAtLeast(0)) / maxRows.coerceAtLeast(1))
            .coerceIn(28f, h * 0.24f)

        for (i in 0 until maxRows) {
            val s = orderedList[i]
            val isHi = !showTomorrowPreview && highlightSession?.entry?.id == s.entry.id
            val rect = RectF(pad, y, w - pad, y + rowH)
            val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (isHi) pal.accentBgColor else pal.rowBgColor
            }
            canvas.drawRoundRect(rect, 12f, 12f, cardPaint)

            val dotColor = runCatching { Color.parseColor(pickCourseColorHex(s.entry.name, s.entry.colorHex)) }
                .getOrDefault(pal.todayHeaderColor)
            val barRect = RectF(rect.left + 4f, rect.top + 6f, rect.left + 9f, rect.bottom - 6f)
            canvas.drawRoundRect(barRect, 3f, 3f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dotColor })

            val timeText = "${s.startLabel}-${s.endLabel}"
            val timeW = subPaint.measureText(timeText)
            val textBaseY = rect.centerY() + (titlePaint.textSize * 0.34f)

            val roomText = if (s.entry.room.isNotBlank()) " · ${s.entry.room}" else ""
            val maxCourseW = (rect.width() - timeW - 30f).coerceAtLeast(60f)
            val courseLabel = TextUtils.ellipsize(s.entry.name + roomText, titlePaint, maxCourseW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(courseLabel, rect.left + 16f, textBaseY, titlePaint.apply {
                textSize = (rowH * 0.42f).coerceIn(12f, 18f)
            })
            canvas.drawText(timeText, rect.right - 10f - timeW, textBaseY, subPaint.apply {
                color = if (isHi) pal.todayHeaderColor else pal.subColor
                textSize = (rowH * 0.35f).coerceIn(10f, 15f)
            })
            y += rowH + rowGap
        }
        return bmp
    }

    private fun renderWeekBitmap(
        config: TimetableConfig,
        w: Int,
        h: Int,
        today: LocalDate = LocalDate.now(),
    ): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pal = paletteFor(config.widgetTheme)
        val pad = min(w, h) * 0.036f

        val outer = RectF(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(outer, 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.bgColor })
        canvas.drawRoundRect(outer, 24f, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = pal.borderColor
        })

        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.titleColor
            textSize = (h * 0.044f).coerceIn(12f, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.subColor
            textSize = (h * 0.031f).coerceIn(8.5f, 13f)
        }

        val week = TimetableCalculator.currentWeekNumber(config, today)
        val topBase = pad + headerPaint.textSize
        val titleStr = TextUtils.ellipsize("${config.termName} · 第${week}周", headerPaint, w - pad * 3.5f, TextUtils.TruncateAt.END).toString()
        canvas.drawText(titleStr, pad, topBase, headerPaint)
        val refreshText = "↻"
        canvas.drawText(refreshText, w - pad - headerPaint.measureText(refreshText), topBase, headerPaint.apply { color = pal.todayHeaderColor })
        headerPaint.color = pal.titleColor

        if (config.courses.isEmpty()) {
            canvas.drawText("尚未导入课程表，点击进入导入", pad, h * 0.5f, smallPaint)
            return bmp
        }

        val days = if (config.showWeekend) 7 else 5
        val nodes = config.maxNodes.coerceIn(8, 14)
        val gridTop = topBase + h * 0.025f
        val dayHeaderH = h * 0.072f
        val timeColW = w * 0.078f
        val gridW = w - pad * 2 - timeColW
        val colW = gridW / days.toFloat()
        val bodyTop = gridTop + dayHeaderH
        val bodyH = h - bodyTop - pad
        val rowH = bodyH / nodes.toFloat()

        // Day headers & today column highlight
        val todayDow = today.dayOfWeek.value
        for (d in 1..days) {
            val cx = timeColW + pad + (d - 1) * colW
            val isToday = d == todayDow
            if (isToday) {
                canvas.drawRoundRect(
                    RectF(cx + 1f, gridTop, cx + colW - 1f, h - pad),
                    8f,
                    8f,
                    Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pal.highlightColBg },
                )
            }
            val dDate = TimetableCalculator.dateFor(config, week, d)
            val dLabel = weekdayLabelCn(d).replace("周", "")
            val dateNum = "${dDate.monthValue}/${dDate.dayOfMonth}"
            smallPaint.color = if (isToday) pal.todayHeaderColor else pal.titleColor
            smallPaint.typeface = if (isToday) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            canvas.drawText(dLabel, cx + (colW - smallPaint.measureText(dLabel)) / 2f, gridTop + smallPaint.textSize + 2f, smallPaint)
            smallPaint.color = if (isToday) pal.todayHeaderColor else pal.subColor
            smallPaint.typeface = Typeface.DEFAULT
            canvas.drawText(dateNum, cx + (colW - smallPaint.measureText(dateNum)) / 2f, gridTop + dayHeaderH - 4f, smallPaint)
        }

        // Section numbers & faint grid dividers
        val gridLinePaint = Paint().apply { color = pal.dividerColor; strokeWidth = 1f }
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
            textSize = (colW * 0.20f).coerceIn(8f, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val courseRoomPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EBF5FF")
            textSize = (colW * 0.17f).coerceIn(7f, 10.5f)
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
            canvas.drawRoundRect(rect, 7f, 7f, boxPaint)

            val innerW = (rect.width() - 5f).coerceAtLeast(10f)
            val name = c.name
            val line1End = courseTitlePaint.breakText(name, true, innerW, null).coerceAtLeast(1)
            val l1 = name.substring(0, line1End)
            canvas.drawText(l1, rect.left + 2.5f, rect.top + courseTitlePaint.textSize + 2f, courseTitlePaint)
            if (line1End < name.length && rect.height() > courseTitlePaint.textSize * 2.5f) {
                val rem = TextUtils.ellipsize(name.substring(line1End), courseTitlePaint, innerW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(rem, rect.left + 2.5f, rect.top + courseTitlePaint.textSize * 2.05f + 2f, courseTitlePaint)
            }
            if (c.room.isNotBlank() && rect.height() > courseTitlePaint.textSize * 3.1f) {
                val rStr = TextUtils.ellipsize(c.room, courseRoomPaint, innerW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(rStr, rect.left + 2.5f, rect.bottom - 4f, courseRoomPaint)
            }
        }
        return bmp
    }
}
