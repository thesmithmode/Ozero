package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import java.awt.Color
import java.awt.Frame
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.io.IOException
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.LocalDesktopLanguageTag

internal class DesktopTrayHost(val frame: Frame, val exit: () -> Unit) {
    fun show() {
        frame.isVisible = true
        frame.extendedState = frame.extendedState and Frame.ICONIFIED.inv()
        frame.toFront()
        frame.requestFocus()
    }
}

internal val LocalDesktopTray = staticCompositionLocalOf<DesktopTrayHost?> { null }

internal enum class DesktopPowerAction(val labelKey: String, val statusKey: String) {
    START("main_connect", "main_status_disconnected"),
    CANCEL("backup_cancel", "main_status_connecting"),
    STOP("main_disconnect", "desktop_tray_active"),
    STOP_OTHER("main_disconnect", "desktop_tray_active"),
    BUSY("desktop_tray_wait", "desktop_tray_busy"),
    UNAVAILABLE("main_connect", "desktop_tray_unavailable");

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
    var native by remember(host) { mutableStateOf<LinuxDesktopTraySession?>(null) }
    var attempted by remember(host) { mutableStateOf(false) }
    val currentAction by rememberUpdatedState(action)
    val currentActions by rememberUpdatedState(actions)
    val language = LocalDesktopLanguageTag.current
    DisposableEffect(host) {
        val session = LinuxDesktopTraySession.start()
        native = session
        attempted = true
        onDispose { session?.close() }
    }
    val session = native
    if (session != null) {
        LaunchedEffect(session) {
            try {
                while (true) {
                    val event = withContext(Dispatchers.IO) { session.readEvent() } ?: break
                    when (event) {
                        "SHOW" -> host.show()
                        "QUIT" -> host.exit()
                        "POWER\t${currentAction.name}" -> {
                            if (currentAction.enabled) currentAction.perform(currentActions)
                        }
                    }
                }
            } catch (_: IOException) {
                // Optional native tray unavailable: retain the existing desktop fallback.
            } finally {
                session.close()
                if (native === session) native = null
            }
        }
        // One writer per child: status/language updates cannot complete out of order.
        val presentations = remember(session) { MutableStateFlow(action to language) }
        SideEffect { presentations.value = action to language }
        LaunchedEffect(session) {
            try {
                presentations.collect { (presented, tag) ->
                    withContext(Dispatchers.IO) {
                        session.update(
                            presented,
                            DesktopStrings.get("desktop_tray_show", tag),
                            DesktopStrings.get(presented.labelKey, tag),
                            DesktopStrings.get("desktop_tray_quit", tag),
                            "Ozero VPN · ${DesktopStrings.get(presented.statusKey, tag)}",
                        )
                    }
                }
            } catch (_: IOException) {
                session.close()
            }
        }
    } else if (attempted) {
        AwtDesktopTray(host, action, actions)
    }
}

@Composable
private fun AwtDesktopTray(host: DesktopTrayHost, action: DesktopPowerAction, actions: DesktopHomePageActions) {
    if (!remember { SystemTray.isSupported() }) return
    val current by rememberUpdatedState { action.perform(actions) }
    val power = remember { MenuItem().apply { addActionListener { current() } } }
    val language = LocalDesktopLanguageTag.current
    val icon = remember(host, language) {
        val menu = PopupMenu().apply {
            add(MenuItem(DesktopStrings.get("desktop_tray_show", language)).apply { addActionListener { host.show() } })
            add(power)
            addSeparator()
            add(MenuItem(DesktopStrings.get("desktop_tray_quit", language)).apply { addActionListener { host.exit() } })
        }
        TrayIcon(desktopLauncherIcon(), "Ozero VPN", menu).apply {
            isImageAutoSize = true
            addActionListener { host.show() }
        }
    }
    LaunchedEffect(icon, action) {
        power.label = DesktopStrings.get(action.labelKey, language)
        power.isEnabled = action.enabled
        icon.toolTip = "Ozero VPN · ${DesktopStrings.get(action.statusKey, language)}"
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
