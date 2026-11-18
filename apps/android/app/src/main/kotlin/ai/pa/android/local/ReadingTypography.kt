package ai.pa.android.local

import ai.pa.android.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class StatusTone(
    val text: Color,
    val container: Color,
    val border: Color,
    val dot: Color,
)

internal object TodayPalette {
    val BgTop = Color(0xFFD9E8F6)
    val BgMid = Color(0xFFEDF3F9)
    val BgBottom = Color(0xFFF6F3EE)
    val pageBrush = Brush.verticalGradient(listOf(BgTop, BgMid, BgBottom))

    val Paper = Color(0xFFF4F7FB)
    val CardPure = Color(0xFFFFFFFF)
    val CardSoft = Color(0xFFF8FAFD)
    val UserBubble = Color(0xFFDFEEFC)
    val NoticeSurface = Color(0xFFF1F6FB)
    val CodeSurface = Color(0xFFF2F6FA)
    val CodeInlineSurface = Color(0xFFEEF3F8)

    val BorderSubtle = Color(0xFFE1EAF3)
    val BorderSoft = Color(0xFFE4ECF4)
    val BorderInput = Color(0xFFDFE8F1)
    val BorderCode = Color(0xFFDCE6F0)
    val DockBorder = Color(0xFFE3ECF5)
    val SegmentTrack = Color(0xFFE4EEF7)

    val Ink = Color(0xFF1F2D3D)
    val InkSecondary = Color(0xFF4A5B6E)
    val Muted = Color(0xFF6E7F91)
    val Primary = Color(0xFF366A9A)
    val PrimaryContainer = Color(0xFFE3EFFB)

    val Success = StatusTone(
        text = Color(0xFF1E6B4B),
        container = Color(0xFFE6F5EE),
        border = Color(0xFFBFE5D3),
        dot = Color(0xFF288760),
    )
    val Running = StatusTone(
        text = Color(0xFF2B5F8F),
        container = Color(0xFFE5F0FA),
        border = Color(0xFFBDD8F2),
        dot = Color(0xFF366A9A),
    )
    val Warning = StatusTone(
        text = Color(0xFF945D14),
        container = Color(0xFFFDF3E3),
        border = Color(0xFFF3D8AE),
        dot = Color(0xFFC27B1D),
    )
    val Danger = StatusTone(
        text = Color(0xFFB83232),
        container = Color(0xFFFCEBEB),
        border = Color(0xFFF2C4C4),
        dot = Color(0xFFC83E3E),
    )
    val Neutral = StatusTone(
        text = InkSecondary,
        container = Color(0xFFF0F4F8),
        border = Color(0xFFDCE5EF),
        dot = Muted,
    )

    fun statusTone(status: String): StatusTone = when (status) {
        "completed", "done" -> Success
        "running", "queued" -> Running
        "waiting_computer", "interrupted", "draft", "pending" -> Warning
        "failed" -> Danger
        "idle" -> StatusTone(
            text = Primary,
            container = PrimaryContainer,
            border = BorderSubtle,
            dot = Color(0xFF2E8B63),
        )
        else -> Neutral
    }

    fun noticeTone(title: String): StatusTone = when {
        "已完成" in title || "完成" in title -> Success
        "失败" in title || "待重试" in title || "未运行" in title -> Danger
        "等待电脑" in title || "已停止" in title || "已中断" in title -> Warning
        "已创建" in title || "执行中" in title || "排队" in title -> Running
        else -> Neutral
    }
}

@Composable
internal fun StatusBadge(
    text: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = tone.container,
        shape = RoundedCornerShape(100.dp),
        border = BorderStroke(1.dp, tone.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.size(6.dp).background(tone.dot, CircleShape))
            Text(
                text = text,
                color = tone.text,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Bundled SIL-OFL Chinese sans; independent of vendor decorative system fonts. */
@OptIn(ExperimentalTextApi::class)
internal val readingFont = FontFamily(
    Font(R.font.noto_sans_sc, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.noto_sans_sc, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(R.font.noto_sans_sc, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
    Font(R.font.noto_sans_sc, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
)

internal val readingTypography = Typography().let { base ->
    base.copy(
        displayLarge = base.displayLarge.copy(fontFamily = readingFont),
        displayMedium = base.displayMedium.copy(fontFamily = readingFont),
        displaySmall = base.displaySmall.copy(fontFamily = readingFont),
        headlineLarge = base.headlineLarge.copy(fontFamily = readingFont),
        headlineMedium = base.headlineMedium.copy(fontFamily = readingFont, fontSize = 23.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold),
        headlineSmall = base.headlineSmall.copy(fontFamily = readingFont, fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleLarge = base.titleLarge.copy(fontFamily = readingFont, fontSize = 19.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontFamily = readingFont, fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.copy(fontFamily = readingFont, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
        bodyLarge = base.bodyLarge.copy(fontFamily = readingFont, fontSize = 16.sp, lineHeight = 26.sp, letterSpacing = 0.sp),
        bodyMedium = base.bodyMedium.copy(fontFamily = readingFont, fontSize = 14.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        bodySmall = base.bodySmall.copy(fontFamily = readingFont, fontSize = 12.sp, lineHeight = 18.sp),
        labelLarge = base.labelLarge.copy(fontFamily = readingFont, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
        labelMedium = base.labelMedium.copy(fontFamily = readingFont, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
        labelSmall = base.labelSmall.copy(fontFamily = readingFont, fontSize = 12.sp, lineHeight = 17.sp),
    )
}

internal val todayColorScheme = lightColorScheme(
    primary = TodayPalette.Primary,
    onPrimary = Color.White,
    primaryContainer = TodayPalette.PrimaryContainer,
    onPrimaryContainer = TodayPalette.Ink,
    secondary = TodayPalette.Primary,
    onSecondary = Color.White,
    secondaryContainer = TodayPalette.PrimaryContainer,
    onSecondaryContainer = TodayPalette.Ink,
    background = TodayPalette.Paper,
    onBackground = TodayPalette.Ink,
    surface = TodayPalette.CardPure,
    onSurface = TodayPalette.Ink,
    surfaceVariant = TodayPalette.CardSoft,
    onSurfaceVariant = TodayPalette.Muted,
    outline = TodayPalette.BorderSubtle,
    outlineVariant = TodayPalette.BorderSoft,
    error = TodayPalette.Danger.text,
    onError = Color.White,
    errorContainer = TodayPalette.Danger.container,
    onErrorContainer = TodayPalette.Danger.text,
)
