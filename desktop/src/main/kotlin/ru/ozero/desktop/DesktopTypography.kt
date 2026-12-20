package ru.ozero.desktop

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font

private val roboto = FontFamily(
    Font("fonts/Roboto-Regular.ttf", FontWeight.Normal),
    Font("fonts/Roboto-Medium.ttf", FontWeight.Medium),
    Font("fonts/Roboto-Bold.ttf", FontWeight.Bold),
)

internal val desktopTypography = with(Typography()) {
    Typography(
        displayLarge = displayLarge.copy(fontFamily = roboto),
        displayMedium = displayMedium.copy(fontFamily = roboto),
        displaySmall = displaySmall.copy(fontFamily = roboto),
        headlineLarge = headlineLarge.copy(fontFamily = roboto),
        headlineMedium = headlineMedium.copy(fontFamily = roboto),
        headlineSmall = headlineSmall.copy(fontFamily = roboto),
        titleLarge = titleLarge.copy(fontFamily = roboto),
        titleMedium = titleMedium.copy(fontFamily = roboto),
        titleSmall = titleSmall.copy(fontFamily = roboto),
        bodyLarge = bodyLarge.copy(fontFamily = roboto),
        bodyMedium = bodyMedium.copy(fontFamily = roboto),
        bodySmall = bodySmall.copy(fontFamily = roboto),
        labelLarge = labelLarge.copy(fontFamily = roboto),
        labelMedium = labelMedium.copy(fontFamily = roboto),
        labelSmall = labelSmall.copy(fontFamily = roboto),
    )
}
