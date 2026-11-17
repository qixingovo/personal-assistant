package ai.pa.android.local

import ai.pa.android.R
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.unit.sp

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
        headlineMedium = base.headlineMedium.copy(fontFamily = readingFont),
        headlineSmall = base.headlineSmall.copy(fontFamily = readingFont),
        titleLarge = base.titleLarge.copy(fontFamily = readingFont, fontSize = 20.sp, lineHeight = 29.sp),
        titleMedium = base.titleMedium.copy(fontFamily = readingFont, fontSize = 16.sp, lineHeight = 24.sp),
        titleSmall = base.titleSmall.copy(fontFamily = readingFont),
        bodyLarge = base.bodyLarge.copy(fontFamily = readingFont, fontSize = 16.sp, lineHeight = 26.sp, letterSpacing = 0.sp),
        bodyMedium = base.bodyMedium.copy(fontFamily = readingFont, fontSize = 14.sp, lineHeight = 22.sp, letterSpacing = 0.sp),
        bodySmall = base.bodySmall.copy(fontFamily = readingFont, fontSize = 12.sp, lineHeight = 19.sp),
        labelLarge = base.labelLarge.copy(fontFamily = readingFont),
        labelMedium = base.labelMedium.copy(fontFamily = readingFont),
        labelSmall = base.labelSmall.copy(fontFamily = readingFont),
    )
}
