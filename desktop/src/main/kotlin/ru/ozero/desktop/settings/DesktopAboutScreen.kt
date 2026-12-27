package ru.ozero.desktop.settings

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import java.awt.Desktop
import java.net.URI
import ru.ozero.app.ui.about.SharedAboutScreen
import ru.ozero.app.ui.about.TELEGRAM_URL
import ru.ozero.desktop.LocalWindowsNetworkServiceHelp
import ru.ozero.desktop.OZERO_RELEASES_URL
import ru.ozero.desktop.OzeroDesktopPalette

@Composable
internal fun DesktopAboutScreen(
    modifier: Modifier = Modifier,
    canOpenLinks: Boolean = desktopCanBrowse(),
    openLink: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    appVersionName: String = desktopAppVersionName(),
    isWindows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
    onBack: () -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    var linkOpenFailed by remember { mutableStateOf(false) }
    var releasesOpenFailed by remember { mutableStateOf(false) }
    SharedAboutScreen(
        title = desktopString("about_title"),
        onBack = onBack,
        version = desktopString("about_version", appVersionName),
        channel = desktopString("about_telegram_channel"),
        modifier = modifier,
        enabled = canOpenLinks,
        openChannel = { linkOpenFailed = runCatching { openLink(URI(TELEGRAM_URL)) }.isFailure },
        onVersionClick = { expanded = !expanded },
    ) {
        if (isWindows) {
            val openServiceHelp = LocalWindowsNetworkServiceHelp.current
            val label = if (LocalDesktopLanguageTag.current == "ru") {
                "Сетевая служба Windows"
            } else {
                "Windows network service"
            }
            TextButton(onClick = openServiceHelp) { Text(label) }
        }
        if (canOpenLinks && linkOpenFailed) {
            Text(
                text = desktopString("desktop_about_link_error"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        if (expanded) {
            DesktopBuildDetails()
            TextButton(
                enabled = canOpenLinks,
                onClick = { releasesOpenFailed = runCatching { openLink(URI(OZERO_RELEASES_URL)) }.isFailure },
            ) { Text(OZERO_RELEASES_URL) }
            if (releasesOpenFailed) {
                SelectionContainer {
                    Text(OZERO_RELEASES_URL, color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (!canOpenLinks) {
            Text(
                text = "Система не позволяет открывать ссылки из Ozero.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
    }
}

@Composable
private fun DesktopBuildDetails() {
    val osName = System.getProperty("os.name", "Unknown")
    val architecture = System.getProperty("os.arch", "Unknown")
    val javaVersion = Runtime.version().toString()
    Text(
        text = "Система: $osName ($architecture)",
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
    )
    Text(
        text = "Java runtime: $javaVersion",
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
    )
}

internal fun desktopAppVersionName(): String =
    sequenceOf(
        System.getProperty("jpackage.app-version"),
        DesktopAboutBuildInfo::class.java.`package`.implementationVersion,
        "0.1.0",
    ).firstOrNull { !it.isNullOrBlank() }.orEmpty()

private object DesktopAboutBuildInfo

internal fun desktopCanBrowse(): Boolean = runCatching {
    Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
}.getOrDefault(false)
