package ai.pa.android.local

import ai.pa.android.MainActivity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Displays a native system-level floating reminder bubble over the home screen or other apps
 * when the user has granted Android's SYSTEM_ALERT_WINDOW ("悬浮窗") permission.
 * Falls back silently to the standard system notification when permission is not granted.
 */
internal object SystemOverlayReminderBubble {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeView: View? = null
    private var activeAlert: InAppReminderAlert? = null
    private var activeWindowManager: WindowManager? = null
    private var autoDismissTask: Runnable? = null

    private const val AUTO_DISMISS_MS = 30_000L

    fun canShow(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
    }

    fun show(context: Context, alert: InAppReminderAlert): Boolean {
        val appContext = context.applicationContext ?: context
        if (LocalReminderScheduler.isIsolatedTestStore(appContext)) return false
        if (!canShow(appContext)) return false
        mainHandler.post {
            showOnMain(appContext, alert)
        }
        return true
    }

    fun dismiss(alertId: String? = null) {
        mainHandler.post {
            if (alertId == null || activeAlert?.id == alertId) {
                dismissOnMain()
            }
        }
    }

    fun dismissForItem(kind: ReminderKind, itemId: String) {
        mainHandler.post {
            val current = activeAlert ?: return@post
            if (current.kind == kind && current.itemId == itemId) {
                dismissOnMain()
            }
        }
    }

    private fun showOnMain(context: Context, alert: InAppReminderAlert) {
        dismissOnMain()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val cardRoot = buildBubbleView(context, alert)
        val statusBarHeight = resolveStatusBarHeight(context)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusBarHeight + dp(context, 8)
        }
        val added = runCatching {
            wm.addView(cardRoot, params)
            true
        }.getOrDefault(false)
        if (!added) return

        activeView = cardRoot
        activeAlert = alert
        activeWindowManager = wm
        val autoDismiss = Runnable { dismissOnMain() }
        autoDismissTask = autoDismiss
        mainHandler.postDelayed(autoDismiss, AUTO_DISMISS_MS)
    }

    private fun dismissOnMain() {
        autoDismissTask?.let { mainHandler.removeCallbacks(it) }
        autoDismissTask = null
        val view = activeView
        val wm = activeWindowManager
        activeView = null
        activeAlert = null
        activeWindowManager = null
        if (view != null && wm != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun buildBubbleView(context: Context, alert: InAppReminderAlert): View {
        val outer = FrameLayout(context).apply {
            setPadding(dp(context, 12), dp(context, 4), dp(context, 12), dp(context, 8))
        }

        val cardBackground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(context, 18)
            setColor(Color.WHITE)
            setStroke(dp(context, 2), Color.parseColor("#2A6DF4"))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground
            elevation = dpF(context, 12)
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
        }

        // Header row: blue dot + badge + close button
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#2A6DF4"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 8), dp(context, 8)).apply {
                marginEnd = dp(context, 8)
            }
        }
        val badgeText = when {
            alert.isTest -> "应用外悬浮提醒自检"
            alert.kind == ReminderKind.TODO -> "待办到期提醒"
            alert.kind == ReminderKind.BRIEFING -> "早晚报提醒"
            else -> "定时任务提醒"
        }
        val badge = TextView(context).apply {
            text = badgeText
            setTextColor(Color.parseColor("#2A6DF4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = makeActionChip(
            context = context,
            label = "关闭",
            filled = false,
            textColor = Color.parseColor("#2A6DF4"),
        ) {
            dismissOnMain()
        }
        header.addView(dot)
        header.addView(badge)
        header.addView(closeBtn)
        card.addView(header)

        // Title
        val titleView = TextView(context).apply {
            text = alert.title
            setTextColor(Color.parseColor("#182230"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(context, 6), 0, dp(context, 2))
        }
        card.addView(titleView)

        // Body
        if (alert.body.isNotBlank()) {
            val bodyView = TextView(context).apply {
                text = alert.body
                setTextColor(Color.parseColor("#4B5565"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(context, 8))
            }
            card.addView(bodyView)
        }

        // Actions row
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 2), 0, 0)
        }
        if (alert.kind == ReminderKind.TODO && !alert.isTest) {
            actions.addView(
                makeActionChip(context, "完成", filled = true) {
                    LocalReminderScheduler.cancelNotification(context, alert.notificationId)
                    context.sendBroadcast(
                        Intent(context, ReminderActionReceiver::class.java).apply {
                            action = LocalReminderScheduler.ACTION_COMPLETE_TODO
                            putExtra(LocalReminderScheduler.EXTRA_ITEM_ID, alert.itemId)
                            putExtra(LocalReminderScheduler.EXTRA_TITLE, alert.title.removePrefix("待办提醒 · "))
                            putExtra(LocalReminderScheduler.EXTRA_NOTIFICATION_ID, alert.notificationId)
                        },
                    )
                    dismissOnMain()
                },
            )
            actions.addView(
                makeActionChip(context, "延后15分", filled = false) {
                    LocalReminderScheduler.cancelNotification(context, alert.notificationId)
                    context.sendBroadcast(
                        Intent(context, ReminderActionReceiver::class.java).apply {
                            action = LocalReminderScheduler.ACTION_SNOOZE_TODO
                            putExtra(LocalReminderScheduler.EXTRA_ITEM_ID, alert.itemId)
                            putExtra(LocalReminderScheduler.EXTRA_TITLE, alert.title.removePrefix("待办提醒 · "))
                            putExtra(LocalReminderScheduler.EXTRA_NOTIFICATION_ID, alert.notificationId)
                        },
                    )
                    dismissOnMain()
                },
            )
            actions.addView(
                makeActionChip(context, "查看待办", filled = false) {
                    openApp(context, alert)
                    dismissOnMain()
                },
            )
        } else {
            actions.addView(
                makeActionChip(context, "查看", filled = true) {
                    openApp(context, alert)
                    dismissOnMain()
                },
            )
            actions.addView(
                makeActionChip(context, "知道了", filled = false) {
                    dismissOnMain()
                },
            )
        }
        card.addView(actions)

        outer.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return outer
    }

    private fun makeActionChip(
        context: Context,
        label: String,
        filled: Boolean,
        textColor: Int = if (filled) Color.parseColor("#1D56C8") else Color.parseColor("#2A6DF4"),
        onClick: () -> Unit,
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, if (filled) Typeface.BOLD else Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7))
            if (filled) {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(context, 18)
                    setColor(Color.parseColor("#E7F0FF"))
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(context, 6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun openApp(context: Context, alert: InAppReminderAlert) {
        LocalReminderScheduler.cancelNotification(context, alert.notificationId)
        val launch = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(LocalReminderScheduler.EXTRA_OPEN_TAB, alert.navTarget.tab)
            putExtra(LocalReminderScheduler.EXTRA_OPEN_WORK_TAB, alert.navTarget.workTab)
            if (alert.navTarget.taskId != null) {
                putExtra(LocalReminderScheduler.EXTRA_OPEN_TASK_ID, alert.navTarget.taskId)
            }
        }
        runCatching { context.startActivity(launch) }
    }

    private fun resolveStatusBarHeight(context: Context): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else dp(context, 28)
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun dpF(context: Context, value: Int): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics)
}
