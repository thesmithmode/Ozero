package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import java.awt.Color
import java.awt.Frame
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

internal class DesktopTrayHost(val frame: Frame, val exit: () -> Unit) {
    fun show() {
        frame.isVisible = true
        frame.extendedState = frame.extendedState and Frame.ICONIFIED.inv()
        frame.toFront()
        frame.requestFocus()
    }
}

internal val LocalDesktopTray = staticCompositionLocalOf<DesktopTrayHost?> { null }

internal enum class DesktopPowerAction(val label: String, val status: String) {
    START("Подключить", "Отключено"),
    CANCEL("Отменить", "Подключение"),
    STOP("Отключить", "Активный сеанс"),
    STOP_OTHER("Отключить", "Активный сеанс"),
    BUSY("Подождите…", "Выполняется операция"),
    UNAVAILABLE("Подключить", "Недоступно");

    val enabled: Boolean get() = this != BUSY && this != UNAVAILABLE

    fun perform(actions: DesktopHomePageActions, start: () -> Unit = actions.onConnect) {
        when (this) {
            START -> start()
            STOP -> actions.onDisconnect()
            STOP_OTHER -> actions.onDisconnectOther()
            CANCEL -> actions.onCancelConnect()
            BUSY, UNAVAILABLE -> Unit
        }
    }
}

internal fun desktopPowerAction(
    idle: Boolean,
    otherActive: Boolean,
    pending: Boolean,
    cancel: Boolean,
    canStart: Boolean,
): DesktopPowerAction = when {
    cancel -> DesktopPowerAction.CANCEL
    pending -> DesktopPowerAction.BUSY
    !idle -> DesktopPowerAction.STOP
    otherActive -> DesktopPowerAction.STOP_OTHER
    canStart -> DesktopPowerAction.START
    else -> DesktopPowerAction.UNAVAILABLE
}

internal fun desktopLauncherIcon(): BufferedImage {
    val logo = ImageIO.read(requireNotNull(OzeroDesktopLogo::class.java.getResource("/ozero_logo_white.png")))
    val image = BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    try {
        g.color = Color(0x102539)
        g.fillRoundRect(0, 0, 96, 96, 24, 24)
        g.drawImage(logo, 8, 8, 80, 80, null)
    } finally {
        g.dispose()
    }
    return image
}

@Composable
internal fun DesktopTray(host: DesktopTrayHost, action: DesktopPowerAction, actions: DesktopHomePageActions) {
    if (!remember { SystemTray.isSupported() }) return
    val current by rememberUpdatedState { action.perform(actions) }
    val power = remember { MenuItem().apply { addActionListener { current() } } }
    val icon = remember(host) {
        val menu = PopupMenu().apply {
            add(MenuItem("Показать").apply { addActionListener { host.show() } })
            add(power)
            addSeparator()
            add(MenuItem("Выход").apply { addActionListener { host.exit() } })
        }
        TrayIcon(desktopLauncherIcon(), "Ozero VPN", menu).apply {
            isImageAutoSize = true
            addActionListener { host.show() }
        }
    }
    LaunchedEffect(icon, action) {
        power.label = action.label
        power.isEnabled = action.enabled
        icon.toolTip = "Ozero VPN · ${action.status}"
    }
    DisposableEffect(icon) {
        val tray = SystemTray.getSystemTray()
        val installed = try {
            tray.add(icon)
            true
        } catch (error: java.awt.AWTException) {
            System.err.println("Ozero tray unavailable: ${error.message}")
            false
        }
        onDispose { if (installed) tray.remove(icon) }
    }
}
