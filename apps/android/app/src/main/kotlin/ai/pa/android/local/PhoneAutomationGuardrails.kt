package ai.pa.android.local

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

internal class PhoneGuardrailPrefs(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isPopupSkipEnabled(): Boolean = prefs.getBoolean(KEY_POPUP_SKIP, true)
    fun setPopupSkipEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_POPUP_SKIP, enabled).apply()
    }

    fun isTouchVisualEnabled(): Boolean = prefs.getBoolean(KEY_TOUCH_VISUAL, true)
    fun setTouchVisualEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TOUCH_VISUAL, enabled).apply()
    }

    fun isVolumeStopEnabled(): Boolean = prefs.getBoolean(KEY_VOLUME_STOP, true)
    fun setVolumeStopEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOLUME_STOP, enabled).apply()
    }

    fun isAppFenceEnabled(): Boolean = prefs.getBoolean(KEY_APP_FENCE, true)
    fun setAppFenceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_APP_FENCE, enabled).apply()
    }

    fun customBlockedPackages(): Set<String> =
        prefs.getStringSet(KEY_CUSTOM_BLOCKED, emptySet())?.toSet().orEmpty()

    fun addCustomBlocked(pkg: String) {
        val clean = pkg.trim()
        if (clean.isBlank()) return
        val nextBlocked = customBlockedPackages().toMutableSet().apply { add(clean) }
        val nextAllowed = allowedOverridePackages().toMutableSet().apply { remove(clean) }
        prefs.edit()
            .putStringSet(KEY_CUSTOM_BLOCKED, nextBlocked)
            .putStringSet(KEY_ALLOWED_OVERRIDES, nextAllowed)
            .apply()
    }

    fun removeCustomBlocked(pkg: String) {
        val clean = pkg.trim()
        if (clean.isBlank()) return
        val nextBlocked = customBlockedPackages().toMutableSet().apply { remove(clean) }
        prefs.edit().putStringSet(KEY_CUSTOM_BLOCKED, nextBlocked).apply()
    }

    fun allowedOverridePackages(): Set<String> =
        prefs.getStringSet(KEY_ALLOWED_OVERRIDES, emptySet())?.toSet().orEmpty()

    fun addAllowedOverride(pkg: String) {
        val clean = pkg.trim()
        if (clean.isBlank()) return
        val nextAllowed = allowedOverridePackages().toMutableSet().apply { add(clean) }
        val nextBlocked = customBlockedPackages().toMutableSet().apply { remove(clean) }
        prefs.edit()
            .putStringSet(KEY_ALLOWED_OVERRIDES, nextAllowed)
            .putStringSet(KEY_CUSTOM_BLOCKED, nextBlocked)
            .apply()
    }

    fun removeAllowedOverride(pkg: String) {
        val clean = pkg.trim()
        if (clean.isBlank()) return
        val nextAllowed = allowedOverridePackages().toMutableSet().apply { remove(clean) }
        prefs.edit().putStringSet(KEY_ALLOWED_OVERRIDES, nextAllowed).apply()
    }

    fun resetAppFenceDefaults() {
        prefs.edit()
            .remove(KEY_CUSTOM_BLOCKED)
            .remove(KEY_ALLOWED_OVERRIDES)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "phone_guardrails_v1"
        private const val KEY_POPUP_SKIP = "popup_skip_enabled"
        private const val KEY_TOUCH_VISUAL = "touch_visual_enabled"
        private const val KEY_VOLUME_STOP = "volume_stop_enabled"
        private const val KEY_APP_FENCE = "app_fence_enabled"
        private const val KEY_CUSTOM_BLOCKED = "custom_blocked_packages"
        private const val KEY_ALLOWED_OVERRIDES = "allowed_override_packages"
    }
}

internal object PhoneAppSafetyFence {
    val BUILT_IN_PROTECTED_PACKAGES: Map<String, String> = mapOf(
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.unionpay" to "云闪付",
        "cn.gov.pbc.dcep" to "数字人民币",
        "com.icbc" to "中国工商银行",
        "com.chinamworld.main" to "中国建设银行",
        "com.android.bankabc" to "中国农业银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "cmb.pb" to "招商银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "com.yitong.mbank.psbc" to "邮储银行",
        "com.pingan.paces.ccms" to "平安口袋银行",
        "com.spdbccc.app" to "浦发银行",
        "com.cib.cibmb" to "兴业银行",
        "com.ecitic.bank.mobile" to "中信银行",
        "com.huawei.wallet" to "华为钱包",
        "com.mipay.wallet" to "小米钱包",
        "com.finshell.wallet" to "OPPO/一加钱包",
        "com.vivo.wallet" to "vivo钱包",
        "com.android.settings" to "系统设置",
    )

    val SAFE_HEURISTIC_EXEMPT_PACKAGES: Set<String> = setOf(
        "com.tencent.mm",
        "com.ss.android.ugc.aweme",
        "com.taobao.taobao",
        "com.jingdong.app.mall",
        "com.xunmeng.pinduoduo",
        "com.sankuai.meituan",
        "com.cainiao.wireless",
        "com.xingin.xhs",
        "tv.danmaku.bili",
    )

    private val FINANCE_PKG_RE = Regex(
        "(?:bank|wallet|alipay|unionpay|cmbchina|icbc|ccb|abchina|boc|citic|spdb|pingan|broker|stock|fund|securities|dcep|mipay)",
        RegexOption.IGNORE_CASE,
    )
    private val FINANCE_NAME_RE = Regex("(?:银行|钱包|支付宝|云闪付|数字人民币|证券|期货|基金|理财|信贷|借呗|花呗|微粒贷)")

    private val LAUNCH_ALIASES = mapOf(
        "wechat" to "微信",
        "weixin" to "微信",
        "taobao" to "淘宝",
        "alipay" to "支付宝",
        "settings" to "设置",
        "bilibili" to "哔哩哔哩",
        "douyin" to "抖音",
        "xiaohongshu" to "小红书",
        "meituan" to "美团",
        "calendar" to "日历",
        "cainiao" to "菜鸟",
        "菜鸟裹裹" to "菜鸟",
        "amap" to "高德地图",
        "高德" to "高德地图",
        "百度地图" to "百度地图",
        "jd" to "京东",
        "京东" to "京东",
        "pinduoduo" to "拼多多",
        "携程" to "携程旅行",
        "饿了么" to "饿了么",
        "qq" to "QQ",
        "dingtalk" to "钉钉",
        "钉钉" to "钉钉",
        "feishu" to "飞书",
        "飞书" to "飞书",
        "企业微信" to "企业微信",
        "网易云" to "网易云音乐",
        "qq音乐" to "QQ音乐",
        "zhihu" to "知乎",
        "weibo" to "微博",
        "豆瓣" to "豆瓣",
        "闲鱼" to "闲鱼",
        "浏览器" to "浏览器",
        "相册" to "相册",
        "时钟" to "时钟",
    )

    data class FenceVerdict(
        val blocked: Boolean,
        val packageName: String,
        val appLabel: String,
        val reason: String,
    )

    fun evaluate(
        packageName: String,
        appLabel: String,
        fenceEnabled: Boolean,
        customBlocked: Set<String>,
        allowedOverrides: Set<String>,
        sessionAllowed: Set<String> = emptySet(),
    ): FenceVerdict {
        val pkg = packageName.trim()
        val label = appLabel.trim().ifBlank { BUILT_IN_PROTECTED_PACKAGES[pkg].orEmpty() }.ifBlank { pkg }
        if (!fenceEnabled || pkg.isBlank() || pkg in sessionAllowed) {
            return FenceVerdict(blocked = false, packageName = pkg, appLabel = label, reason = "")
        }
        if (pkg in customBlocked) {
            return FenceVerdict(blocked = true, packageName = pkg, appLabel = label, reason = "已加入自定义安全围栏")
        }
        if (pkg in allowedOverrides) {
            return FenceVerdict(blocked = false, packageName = pkg, appLabel = label, reason = "")
        }
        BUILT_IN_PROTECTED_PACKAGES[pkg]?.let { protectedLabel ->
            return FenceVerdict(
                blocked = true,
                packageName = pkg,
                appLabel = appLabel.trim().ifBlank { protectedLabel },
                reason = "内置金融/支付/系统安全保护（$protectedLabel）",
            )
        }
        if (pkg !in SAFE_HEURISTIC_EXEMPT_PACKAGES &&
            (FINANCE_PKG_RE.containsMatchIn(pkg) || FINANCE_NAME_RE.containsMatchIn(label))
        ) {
            return FenceVerdict(
                blocked = true,
                packageName = pkg,
                appLabel = label,
                reason = "识别为金融/支付/钱包类敏感应用",
            )
        }
        return FenceVerdict(blocked = false, packageName = pkg, appLabel = label, reason = "")
    }

    fun evaluate(
        context: Context,
        packageName: String,
        appLabel: String,
        sessionAllowed: Set<String> = emptySet(),
    ): FenceVerdict {
        val prefs = PhoneGuardrailPrefs(context)
        return evaluate(
            packageName = packageName,
            appLabel = appLabel,
            fenceEnabled = prefs.isAppFenceEnabled(),
            customBlocked = prefs.customBlockedPackages(),
            allowedOverrides = prefs.allowedOverridePackages(),
            sessionAllowed = sessionAllowed,
        )
    }

    fun resolveLaunchTarget(context: Context, rawAppName: String): Pair<String, String>? {
        val query = rawAppName.trim().lowercase()
        if (query.isBlank()) return null
        val normalized = LAUNCH_ALIASES[query] ?: query
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_ALL) }.getOrDefault(emptyList())
        val match = resolved.firstOrNull { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty().trim().lowercase()
            label == normalized || label == query
        } ?: resolved.firstOrNull { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty().trim().lowercase()
            label.contains(normalized) || (normalized.contains(label) && label.length >= 2)
        } ?: return null
        val pkg = match.activityInfo.packageName.orEmpty()
        val label = match.loadLabel(pm)?.toString().orEmpty().ifBlank { rawAppName }
        return if (pkg.isNotBlank()) pkg to label else null
    }
}

internal object PhonePopupGuard {
    data class PopupSkipCandidate(
        val node: CapturedUiNode,
        val reason: String,
    )

    private val DANGEROUS_CONTEXT_RE = Regex(
        "隐私政策|隐私协议|用户协议|服务协议|权限申请|始终允许|仅在使用.{0,6}允许|授权登录|一键登录|开通会员|连续包月|自动续费|立即支付|确认支付|确认付款|去付款|购买|提交订单|确认订单|转账|绑定银行卡|输入密码|支付密码|人脸识别|图形验证|滑块验证|验证码|安全验证",
        RegexOption.IGNORE_CASE,
    )
    private val QUIZ_SCREEN_RE = Regex("^(?:下一题|上一题|交卷|提交试卷|答题卡)$")
    private val SPLASH_SKIP_RE = Regex(
        "^(?:跳过|跳过广告|广告\\s*[|｜·]?\\s*跳过|\\d{1,2}\\s*[s秒]?\\s*跳过|跳过\\s*[\\(（]?\\d{1,2}\\s*[s秒]?[\\)）]?|关闭广告)$",
        RegexOption.IGNORE_CASE,
    )

    private data class ModalRule(
        val contextRegex: Regex,
        val buttonRegex: Regex,
        val reason: String,
    )

    private val MODAL_RULES = listOf(
        ModalRule(
            contextRegex = Regex("发现新版本|版本更新|立即更新|升级到|立即升级"),
            buttonRegex = Regex("^(?:暂不更新|以后再说|下次再说|暂不升级|忽略|稍后再说)$"),
            reason = "版本更新提示",
        ),
        ModalRule(
            contextRegex = Regex("青少年模式|未成年人模式|守护模式"),
            buttonRegex = Regex("^(?:我知道了|知道了|暂不开启|暂不设置|以后再说)$"),
            reason = "青少年模式提示",
        ),
        ModalRule(
            contextRegex = Regex("开启通知|打开通知|开启消息推送|给个好评|去评分|开启定位推荐"),
            buttonRegex = Regex("^(?:暂不开启|以后再说|下次再说|残忍拒绝|暂不需要|不了)$"),
            reason = "推广/通知引导",
        ),
    )

    fun findHarmlessDismissTarget(dump: StructuredScreenDump): PopupSkipCandidate? {
        if (dump.nodes.isEmpty()) return null
        val allText = dump.nodes.joinToString("\n") { it.displayLabel() }
        if (DANGEROUS_CONTEXT_RE.containsMatchIn(allText)) return null
        if (dump.nodes.any { QUIZ_SCREEN_RE.matches(it.text.trim()) }) return null

        val nonEditable = dump.nodes.filterNot { it.editable }
        val splashMatch = nonEditable
            .filter { n ->
                val l = n.text.trim().ifBlank { n.desc.trim() }
                l.length in 1..16 && SPLASH_SKIP_RE.matches(l)
            }
            .sortedByDescending { it.clickable }
            .firstOrNull()
        if (splashMatch != null) {
            return PopupSkipCandidate(node = splashMatch, reason = "开屏广告")
        }

        for (rule in MODAL_RULES) {
            if (!rule.contextRegex.containsMatchIn(allText)) continue
            val match = nonEditable
                .filter { n ->
                    val l = n.text.trim().ifBlank { n.desc.trim() }
                    l.length in 1..12 && rule.buttonRegex.matches(l)
                }
                .sortedByDescending { it.clickable }
                .firstOrNull()
            if (match != null) {
                return PopupSkipCandidate(node = match, reason = rule.reason)
            }
        }
        return null
    }
}

internal class VolumeDoublePressDetector(private val windowMs: Long = 800L) {
    private var lastDownAtMs: Long = 0L

    @Synchronized
    fun onVolumeDownPressed(nowMs: Long): Boolean {
        val prev = lastDownAtMs
        return if (prev > 0L && (nowMs - prev) in 40L..windowMs) {
            lastDownAtMs = 0L
            true
        } else {
            lastDownAtMs = nowMs
            false
        }
    }

    @Synchronized
    fun reset() {
        lastDownAtMs = 0L
    }
}

internal class PhoneTouchHighlightOverlay(private val service: PaAccessibilityService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentView: HighlightCanvasView? = null
    private var currentAnimator: ValueAnimator? = null

    fun showTap(px: Float, py: Float, label: String = "", isLongPress: Boolean = false) {
        if (!canShow()) return
        runOnMain {
            clearInternal()
            val dm = service.resources.displayMetrics
            if (px <= 0f || py <= 0f || px > dm.widthPixels || py > dm.heightPixels) return@runOnMain
            val view = HighlightCanvasView(
                context = service,
                mode = if (isLongPress) HighlightMode.LONG_PRESS else HighlightMode.TAP,
                startX = px,
                startY = py,
                endX = px,
                endY = py,
                label = sanitizeUtf16(label.trim(), 16),
            )
            attachAndAnimate(view, durationMs = if (isLongPress) 760L else 560L)
        }
    }

    fun showSwipe(sx: Float, sy: Float, ex: Float, ey: Float, label: String = "") {
        if (!canShow()) return
        runOnMain {
            clearInternal()
            val view = HighlightCanvasView(
                context = service,
                mode = HighlightMode.SWIPE,
                startX = sx,
                startY = sy,
                endX = ex,
                endY = ey,
                label = sanitizeUtf16(label.trim(), 16),
            )
            attachAndAnimate(view, durationMs = 640L)
        }
    }

    fun clearImmediate() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearInternal()
        } else {
            mainHandler.post { clearInternal() }
        }
    }

    private fun canShow(): Boolean =
        PhoneGuardrailPrefs(service).isTouchVisualEnabled() && Settings.canDrawOverlays(service)

    private fun attachAndAnimate(view: HighlightCanvasView, durationMs: Long) {
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        val added = runCatching { wm.addView(view, lp); true }.getOrDefault(false)
        if (!added) return
        currentView = view
        currentAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                view.progress = anim.animatedValue as Float
                view.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (currentView === view) clearInternal()
                }

                override fun onAnimationCancel(animation: Animator) {
                    if (currentView === view) clearInternal()
                }
            })
            start()
        }
    }

    private fun clearInternal() {
        val anim = currentAnimator
        currentAnimator = null
        anim?.cancel()
        val view = currentView
        currentView = null
        if (view != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private enum class HighlightMode { TAP, LONG_PRESS, SWIPE }

    private class HighlightCanvasView(
        context: Context,
        private val mode: HighlightMode,
        private val startX: Float,
        private val startY: Float,
        private val endX: Float,
        private val endY: Float,
        private val label: String,
    ) : View(context) {
        var progress: Float = 0f

        private fun dp(v: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v,
            resources.displayMetrics,
        )

        private val baseColor = when (mode) {
            HighlightMode.LONG_PRESS -> Color.parseColor("#F79009")
            HighlightMode.SWIPE -> Color.parseColor("#12B76A")
            HighlightMode.TAP -> Color.parseColor("#1F6FEB")
        }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#CC182230")
        }
        private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(11.5f)
            isFakeBoldText = true
        }
        private val pillRect = RectF()
        private val arrowPath = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val alphaScale = (1f - (progress * 0.85f)).coerceIn(0.15f, 1f)
            val aStroke = (alphaScale * 235).toInt().coerceIn(0, 255)
            val aFill = (alphaScale * 65).toInt().coerceIn(0, 255)

            if (mode == HighlightMode.SWIPE) {
                val curX = startX + (endX - startX) * progress
                val curY = startY + (endY - startY) * progress
                strokePaint.color = baseColor
                strokePaint.alpha = aStroke
                strokePaint.strokeWidth = dp(4.5f)
                canvas.drawLine(startX, startY, curX, curY, strokePaint)

                fillPaint.color = baseColor
                fillPaint.alpha = aStroke
                canvas.drawCircle(startX, startY, dp(6f), fillPaint)
                canvas.drawCircle(curX, curY, dp(7f), fillPaint)

                // Arrowhead at current tip
                val angle = atan2((endY - startY).toDouble(), (endX - startX).toDouble())
                val arrowLen = dp(13f)
                arrowPath.reset()
                arrowPath.moveTo(curX, curY)
                arrowPath.lineTo(
                    (curX - arrowLen * cos(angle - 0.5)).toFloat(),
                    (curY - arrowLen * sin(angle - 0.5)).toFloat(),
                )
                arrowPath.moveTo(curX, curY)
                arrowPath.lineTo(
                    (curX - arrowLen * cos(angle + 0.5)).toFloat(),
                    (curY - arrowLen * sin(angle + 0.5)).toFloat(),
                )
                canvas.drawPath(arrowPath, strokePaint)

                if (label.isNotBlank()) {
                    drawLabelPill(canvas, (startX + curX) * 0.5f, minOf(startY, curY) - dp(20f), alphaScale)
                }
            } else {
                val minR = dp(12f)
                val maxR = dp(if (mode == HighlightMode.LONG_PRESS) 42f else 34f)
                val radius = minR + (maxR - minR) * progress

                fillPaint.color = baseColor
                fillPaint.alpha = aFill
                canvas.drawCircle(startX, startY, radius, fillPaint)

                strokePaint.color = baseColor
                strokePaint.alpha = aStroke
                strokePaint.strokeWidth = dp(3.5f)
                canvas.drawCircle(startX, startY, radius, strokePaint)

                fillPaint.alpha = aStroke
                canvas.drawCircle(startX, startY, dp(5.5f), fillPaint)

                if (label.isNotBlank()) {
                    drawLabelPill(canvas, startX, startY - maxR - dp(14f), alphaScale)
                }
            }
        }

        private fun drawLabelPill(canvas: Canvas, cx: Float, bottomY: Float, alphaScale: Float) {
            val textW = pillTextPaint.measureText(label)
            val padX = dp(8f)
            val pillH = dp(22f)
            val pillW = textW + padX * 2f
            val left = (cx - pillW / 2f).coerceIn(dp(8f), (width - pillW - dp(8f)).coerceAtLeast(dp(8f)))
            val top = (bottomY - pillH).coerceAtLeast(dp(28f))
            pillRect.set(left, top, left + pillW, top + pillH)
            pillBgPaint.alpha = (alphaScale * 215).toInt().coerceIn(0, 255)
            pillTextPaint.alpha = (alphaScale * 255).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(pillRect, dp(11f), dp(11f), pillBgPaint)
            val baseline = pillRect.centerY() - (pillTextPaint.descent() + pillTextPaint.ascent()) / 2f
            canvas.drawText(label, pillRect.left + padX, baseline, pillTextPaint)
        }
    }
}
