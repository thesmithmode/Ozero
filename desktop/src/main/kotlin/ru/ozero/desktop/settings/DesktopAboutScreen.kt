package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
    AboutContent(
        version = desktopString("about_version", appVersionName),
        channel = desktopString("about_telegram_channel"),
        modifier = modifier,
        enabled = canOpenLinks,
        openChannel = { runCatching { openLink(URI(TELEGRAM_URL)) } },
        onVersionClick = { expanded = !expanded },
    ) {
        if (expanded) DesktopBuildDetails(canOpenLinks, openLink)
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
private fun DesktopBuildDetails(canOpenLinks: Boolean, openLink: (URI) -> Unit) {
    val buttonColors = desktopAboutLinkButtonColorPolicy(OzeroDesktopPalette)
    val linkButtonColors = ButtonDefaults.buttonColors(
        containerColor = buttonColors.containerColor,
        contentColor = buttonColors.contentColor,
        disabledContainerColor = buttonColors.disabledContainerColor,
        disabledContentColor = buttonColors.disabledContentColor,
    )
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
    for ((label, url) in PROJECT_LINKS) {
        Button(
            onClick = { runCatching { openLink(url) } },
            enabled = canOpenLinks,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = linkButtonColors,
            border = if (canOpenLinks) null else BorderStroke(1.dp, buttonColors.disabledBorderColor),
        ) {
            Text(label)
        }
    }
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

private const val PROJECT_URL = "https://github.com/thesmithmode/Ozero"
private const val RELEASES_URL = "https://github.com/thesmithmode/Ozero/releases"

private val PROJECT_LINKS = listOf(
    "Открыть страницу проекта" to URI(PROJECT_URL),
    "Версии и обновления" to URI(RELEASES_URL),
)

internal fun desktopCanBrowse(): Boolean = runCatching {
    Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)
}.getOrDefault(false)
