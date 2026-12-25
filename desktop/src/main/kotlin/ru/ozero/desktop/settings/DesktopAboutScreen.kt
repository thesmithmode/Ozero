package ru.ozero.desktop.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.about.AboutContent
import ru.ozero.app.ui.about.TELEGRAM_URL
import ru.ozero.desktop.OzeroDesktopPalette
import java.awt.Desktop
import java.net.URI

@Composable
internal fun DesktopAboutScreen(
    modifier: Modifier = Modifier,
    canOpenLinks: Boolean = desktopCanBrowse(),
    openLink: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    appVersionName: String = desktopAppVersionName(),
) {
    var expanded by remember { mutableStateOf(false) }
    var linkOpenFailed by remember { mutableStateOf(false) }
    AboutContent(
        version = desktopString("about_version", appVersionName),
        channel = desktopString("about_telegram_channel"),
        modifier = modifier,
        enabled = canOpenLinks,
        openChannel = { linkOpenFailed = runCatching { openLink(URI(TELEGRAM_URL)) }.isFailure },
        onVersionClick = { expanded = !expanded },
    ) {
        if (canOpenLinks && linkOpenFailed) {
            Text(
                text = desktopString("desktop_about_link_error"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        if (expanded) DesktopBuildDetails()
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
    Text("Ozero VPN", style = MaterialTheme.typography.titleMedium)
    Text("Desktop-клиент для Windows и Linux.", style = MaterialTheme.typography.bodyMedium)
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
    Text(
        text = "Новые версии нужно проверять и устанавливать вручную. " +
            "Приложение не проверяет и не устанавливает обновления автоматически; " +
            "установщик для ПК может отсутствовать в последнем релизе.",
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
