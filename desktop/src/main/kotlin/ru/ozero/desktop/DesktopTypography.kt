package ru.ozero.desktop

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.FontRasterizationSettings
import androidx.compose.ui.text.FontSmoothing
import androidx.compose.ui.text.PlatformParagraphStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font

private val roboto = FontFamily(
    Font("fonts/Roboto-Regular.ttf", FontWeight.Normal),
    Font("fonts/Roboto-Medium.ttf", FontWeight.Medium),
    // At 600 Android's Minikin keeps the first equally close face in fonts.xml (500).
    // Compose's font list otherwise searches upward and selects Bold (700).
    Font("fonts/Roboto-Medium.ttf", FontWeight.SemiBold),
    Font("fonts/Roboto-Bold.ttf", FontWeight.Bold),
)

internal val desktopCountryFlags = FontFamily(Font("fonts/OzeroCountryFlags.ttf"))
internal val desktopMonospace = FontFamily(Font("fonts/DroidSansMono.ttf"))

// Android's compact sans-serif fallbacks for scripts absent from Roboto.
internal val desktopLanguageNameFonts = mapOf(
    "ar" to FontFamily(Font("fonts/NotoNaskhArabicUI-Regular.ttf")),
    "hi" to FontFamily(Font("fonts/NotoSansDevanagariUI-Regular.ttf")),
)

@OptIn(ExperimentalTextApi::class)
private val androidTextStyle = PlatformTextStyle(
    spanStyle = null,
    paragraphStyle = PlatformParagraphStyle(
        FontRasterizationSettings(
            smoothing = FontSmoothing.AntiAlias,
            // FreeType's normal hinting changes Roboto advances before Skia rounds them to pixels.
            hinting = FontRasterizationSettings.PlatformDefault.hinting,
            subpixelPositioning = false,
            autoHintingForced = false,
        ),
    ),
)

private fun TextStyle.withAndroidRendering() = copy(fontFamily = roboto, platformStyle = androidTextStyle)

internal val desktopTypography = with(Typography()) {
    Typography(
        displayLarge = displayLarge.withAndroidRendering(),
        displayMedium = displayMedium.withAndroidRendering(),
        displaySmall = displaySmall.withAndroidRendering(),
        headlineLarge = headlineLarge.withAndroidRendering(),
        headlineMedium = headlineMedium.withAndroidRendering(),
        headlineSmall = headlineSmall.withAndroidRendering(),
        titleLarge = titleLarge.withAndroidRendering(),
        titleMedium = titleMedium.withAndroidRendering(),
        titleSmall = titleSmall.withAndroidRendering(),
        bodyLarge = bodyLarge.withAndroidRendering(),
        bodyMedium = bodyMedium.withAndroidRendering(),
        bodySmall = bodySmall.withAndroidRendering(),
        labelLarge = labelLarge.withAndroidRendering(),
        labelMedium = labelMedium.withAndroidRendering(),
        labelSmall = labelSmall.withAndroidRendering(),
    )
}
