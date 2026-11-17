package ai.pa.android.ui.theme

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Today 观感色板。
 *
 * 部分色值参考 Today 欢迎页与手机号页截图；它们不代表登录后的主界面。
 * 欢迎弹窗后的背景包含遮罩，抗锯齿文字采样也不等于原始设计色值。
 * 主界面的布局、色系和图标目前仍是适配方案，证据分级见 docs/today-ui-spec.md。
 */
object PaColors {
    // 主页面暂借欢迎页截图色系；原版主页面背景待核对。
    val GradientTop = Color(0xFFBCCEE0)
    val GradientMid = Color(0xFFD7DCE3)
    val GradientBottom = Color(0xFFE6D9CD)

    // ---- 配对/登录页渐变：淡蓝 → 白（Today 登录页实测）----
    val AuthGradientTop = Color(0xFFB0CFEC)
    val AuthGradientBottom = Color(0xFFFFFFFF)

    /** 渐变不可用时的兜底色。 */
    val Canvas = Color(0xFFF0F2F4)

    /** 卡片底色：纯白（实测 #FFFFFF） */
    val Surface = Color(0xFFFFFFFF)

    /** 按下/选中底 */
    val Press = Color(0xFFEDEFF1)

    /** 主文字 #262626（实测） */
    val Ink = Color(0xFF262626)

    /** 次要文字 #7D8691（实测） */
    val Muted = Color(0xFF7D8691)

    /** 更淡的辅助文字 #999999（实测） */
    val Faint = Color(0xFF999999)

    /** 分隔线 */
    val Hairline = Color(0xFFEAECEE)

    /** 强调青蓝 #3DA9DA（实测链接色） */
    val Accent = Color(0xFF3DA9DA)
    val AccentSoft = Color(0xFFE3F3FB)
    val AccentInk = Color(0xFF1F7FA8)

    /** 深灰来自欢迎弹窗按钮区域；文字采用白色，避免把抗锯齿像素误当文字基色。 */
    val BtnPrimary = Color(0xFF484848)
    val BtnPrimaryInk = Color(0xFFFFFFFF)

    val Ok = Color(0xFF15803D)
    val OkSoft = Color(0xFFF0FDF4)
    val Danger = Color(0xFFC0392B)
    val DangerSoft = Color(0xFFFDECEA)

    /** 主页面背景渐变（纵向，三停） */
    val PageGradient: Brush = Brush.verticalGradient(
        0.0f to GradientTop,
        0.55f to GradientMid,
        1.0f to GradientBottom,
    )

    /** 配对/登录页背景渐变（纵向，淡蓝→白） */
    val AuthGradient: Brush = Brush.verticalGradient(
        0.0f to AuthGradientTop,
        0.7f to AuthGradientBottom,
    )
}

/** 圆角与间距：卡片 24dp / 控件 16dp / chip 全圆 */
object PaDimens {
    val CardRadius = 24.dp
    val ControlRadius = 16.dp
    val CardPadding = 18.dp
    val PagePadding = 16.dp
    val CardGap = 12.dp

    /** 胶囊圆角（Today 的按钮/输入框是全圆胶囊） */
    val PillRadius = 28.dp
}

object PaText {
    val CardTitle = 15.sp
    val Body = 14.sp
    val Caption = 13.sp
    val Greeting = 28.sp
    /** Today 登录页大标题字号（实测约 34sp） */
    val AuthTitle = 32.sp
    val Tab = 11.sp
}
