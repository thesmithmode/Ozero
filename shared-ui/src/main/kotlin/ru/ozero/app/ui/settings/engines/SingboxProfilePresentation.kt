package ru.ozero.app.ui.settings.engines

import androidx.compose.ui.graphics.Color

private const val MAX_SINGBOX_PROFILE_DISPLAY_NAME_CHARS = 512
private const val MAX_SINGBOX_PROFILE_DISPLAY_PARTS = 8

internal data class SingboxProfileDisplay(
    val title: String,
    val subtitle: String,
)

internal fun String.toSingboxProfileDisplay(): SingboxProfileDisplay {
    val boundedName = take(MAX_SINGBOX_PROFILE_DISPLAY_NAME_CHARS)
    val parts = boundedName.split("|", limit = MAX_SINGBOX_PROFILE_DISPLAY_PARTS)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    if (parts.size < 2) return SingboxProfileDisplay(boundedName.trim(), "")
    val sniPart = parts.firstOrNull { it.contains("SNI:", ignoreCase = true) }
    val host = sniPart
        ?.substringAfter("SNI:", "")
        ?.replace("✅", "")
        ?.trim()
        .orEmpty()
    val title = host.ifEmpty { parts.first() }
    val subtitle = parts
        .filterNot { it == sniPart }
        .joinToString(" · ")
    return SingboxProfileDisplay(title, subtitle)
}

internal fun singboxCurrentServer(name: String, template: String): String = template.replace("%s", name)

internal fun singboxLatencyText(latencyMs: Long): String = "$latencyMs ms"

internal fun singboxLatencyColor(latencyMs: Int): Color {
    val points = listOf(
        0f to Color(0xFF00A651),
        100f to Color(0xFF00A651),
        500f to Color(0xFFB7D500),
        1_000f to Color(0xFFFFD600),
        2_000f to Color(0xFFD50000),
        3_000f to Color(0xFF050505),
    )
    val value = latencyMs.coerceAtLeast(0).toFloat()
    val upperIndex = points.indexOfFirst { it.first >= value }.takeIf { it >= 0 } ?: points.lastIndex
    if (upperIndex == 0) return points.first().second
    val lower = points[upperIndex - 1]
    val upper = points[upperIndex]
    val fraction = ((value - lower.first) / (upper.first - lower.first)).coerceIn(0f, 1f)
    return lerpColor(lower.second, upper.second, fraction)
}

private fun lerpColor(start: Color, end: Color, fraction: Float): Color = Color(
    red = start.red + (end.red - start.red) * fraction,
    green = start.green + (end.green - start.green) * fraction,
    blue = start.blue + (end.blue - start.blue) * fraction,
    alpha = start.alpha + (end.alpha - start.alpha) * fraction,
)
