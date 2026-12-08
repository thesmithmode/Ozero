package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.net.URI
import ru.ozero.desktop.OzeroDesktopPalette

@Composable
internal fun DesktopAboutScreen(
    modifier: Modifier = Modifier,
    canOpenLinks: Boolean = Desktop.isDesktopSupported() &&
        runCatching { Desktop.getDesktop().isSupported(Desktop.Action.BROWSE) }.getOrDefault(false),
    openLink: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    appVersionName: String = desktopAppVersionName(),
) {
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
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Ozero VPN",
                    style = MaterialTheme.typography.titleLarge,
                    color = OzeroDesktopPalette.Aqua,
                )
                Text(
                    text = "Версия $appVersionName",
                    style = MaterialTheme.typography.titleMedium,
                    color = OzeroDesktopPalette.Text,
                )
                Text(
                    text = "Desktop-клиент для Windows и Linux.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = OzeroDesktopPalette.Text,
                )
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
        }
        Button(
            onClick = {
                runCatching {
                    openLink(URI(PROJECT_URL))
                }
            },
            enabled = canOpenLinks,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = linkButtonColors,
            border = if (canOpenLinks) null else BorderStroke(1.dp, buttonColors.disabledBorderColor),
        ) {
            Text("Открыть страницу проекта")
        }
        Button(
            onClick = {
                runCatching {
                    openLink(URI(TELEGRAM_URL))
                }
            },
            enabled = canOpenLinks,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = linkButtonColors,
            border = if (canOpenLinks) null else BorderStroke(1.dp, buttonColors.disabledBorderColor),
        ) {
            Text("Канал Ozero в Telegram")
        }
        Button(
            onClick = {
                runCatching {
                    openLink(URI(RELEASES_URL))
                }
            },
            enabled = canOpenLinks,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = linkButtonColors,
            border = if (canOpenLinks) null else BorderStroke(1.dp, buttonColors.disabledBorderColor),
        ) {
            Text("Версии и обновления")
        }
        Text(
            text = "Новые версии нужно проверять и устанавливать вручную. " +
                "Приложение не проверяет и не устанавливает обновления автоматически; " +
                "установщик для ПК может отсутствовать в последнем релизе.",
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        if (!canOpenLinks) {
            Text(
                text = "Система не позволяет открывать ссылки из Ozero.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
    }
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
private const val TELEGRAM_URL = "https://t.me/vpn_ozero"
