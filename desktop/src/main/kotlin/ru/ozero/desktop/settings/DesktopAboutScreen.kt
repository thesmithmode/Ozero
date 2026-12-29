package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import java.awt.Desktop
import java.net.URI
import ru.ozero.app.ui.about.SharedAboutScreen
import ru.ozero.app.ui.about.TELEGRAM_URL

@Composable
internal fun DesktopAboutScreen(
    modifier: Modifier = Modifier,
    openLink: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    appVersionName: String = desktopAppVersionName(),
    onBack: () -> Unit = {},
) {
    SharedAboutScreen(
        title = desktopString("about_title"),
        onBack = onBack,
        backDescription = desktopString("settings_back"),
        version = desktopString("about_version", appVersionName),
        channel = desktopString("about_telegram_channel"),
        modifier = modifier,
        openChannel = { runCatching { openLink(URI(TELEGRAM_URL)) } },
    )
}

internal fun desktopAppVersionName(): String =
    sequenceOf(
        System.getProperty("jpackage.app-version"),
        DesktopAboutBuildInfo::class.java.`package`.implementationVersion,
        "0.1.0",
    ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

private object DesktopAboutBuildInfo
