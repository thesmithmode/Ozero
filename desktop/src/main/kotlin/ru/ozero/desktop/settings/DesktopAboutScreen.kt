package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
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
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Версия $appVersionName", style = MaterialTheme.typography.titleMedium)
        TelegramChannelLink(canOpenLinks) { runCatching { openLink(URI(TELEGRAM_URL)) } }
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

@Composable
private fun TelegramChannelLink(enabled: Boolean, onClick: () -> Unit) {
    val brand = Color(0xFF2AABEE)
    val plane = remember {
        PathParser().parsePathString(
            "M9.78,18.65l0.28,-4.23l7.68,-6.92c0.34,-0.31 -0.07,-0.46 -0.52,-0.19L7.74,13.3 " +
                "3.64,12c-0.88,-0.25 -0.89,-0.86 0.2,-1.3l15.97,-6.16c0.73,-0.33 1.43,0.18 1.15,1.3" +
                "l-2.72,12.81c-0.19,0.91 -0.74,1.13 -1.5,0.71L12.6,16.3l-1.99,1.93c-0.23,0.23 -0.42,0.42 -0.83,0.42z",
        ).toPath()
    }
    Row(
        modifier =
        Modifier
            .testTag("about_telegram")
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Canvas(Modifier.size(40.dp)) {
            drawCircle(if (enabled) brand else Color.Gray)
            val factor = 22.dp.toPx() / 24f
            translate(9.dp.toPx(), 9.dp.toPx()) {
                scale(factor, pivot = Offset.Zero) { drawPath(plane, Color.White) }
            }
        }
        Text(
            "Telegram-канал Ozero",
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) brand else OzeroDesktopPalette.Text2,
            textDecoration = TextDecoration.Underline,
        )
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
