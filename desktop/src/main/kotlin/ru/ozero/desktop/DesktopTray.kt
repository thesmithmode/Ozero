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
import java.awt.AWTException
import java.awt.Color
import java.awt.Frame
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.beans.PropertyChangeListener
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.LocalDesktopLanguageTag

internal class DesktopTrayHost(val frame: Frame, val exit: () -> Unit) {
    fun showMenuItem(label: String = "") = MenuItem(label).apply {
        addActionListener { this@DesktopTrayHost.show() }
    }

    fun onNativeEvent(event: String, action: DesktopPowerAction, actions: DesktopHomePageActions) =
        dispatchNativeTrayEvent(event, action, actions, ::show, exit)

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

private val desktopIconLogo by lazy {
    ImageIO.read(requireNotNull(OzeroDesktopLogo::class.java.getResource("/ozero_logo_white.png")))
}

internal fun desktopLauncherIcon(size: Int = 96): BufferedImage {
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    // The artwork already has a safe margin. Keep a small extra inset for the rounded background.
    val inset = size / 32
    val extent = size - 2 * inset
    val g = image.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(0x102539)
        g.fillRoundRect(0, 0, size, size, size / 4, size / 4)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(desktopIconLogo, inset, inset, extent, extent, null)
    } finally {
        g.dispose()
    }
    return image
}

internal val desktopWindowIcons by lazy {
    listOf(16, 24, 32, 48, 64, 96, 128).map(::desktopLauncherIcon)
}

/** Compose can later replace the AWT family with its single painter image. */
internal fun applyDesktopWindowIcons(frame: Frame): AutoCloseable {
    val active = AtomicBoolean(true)
    val applying = AtomicBoolean(false)
    fun restore() {
        if (!active.get() || !applying.compareAndSet(false, true)) return
        try {
            if (frame.iconImages != desktopWindowIcons) frame.setIconImages(desktopWindowIcons)
        } finally {
            applying.set(false)
        }
    }
    val listener = PropertyChangeListener { restore() }
    frame.addPropertyChangeListener("iconImage", listener)
    try {
        restore()
    } catch (failure: Throwable) {
        active.set(false)
        frame.removePropertyChangeListener("iconImage", listener)
        throw failure
    }
    return AutoCloseable {
        if (active.compareAndSet(true, false)) frame.removePropertyChangeListener("iconImage", listener)
    }
}

internal fun dispatchNativeTrayEvent(
    event: String,
    action: DesktopPowerAction,
    actions: DesktopHomePageActions,
    show: () -> Unit,
    exit: () -> Unit,
) {
    when (event) {
        "SHOW" -> show()
        "QUIT" -> exit()
        "POWER\t${action.name}" -> if (action.enabled) action.perform(actions)
    }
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
                    host.onNativeEvent(event, currentAction, currentActions)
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
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            LinuxAwtDesktopTray(host, action, actions)
        } else {
            AwtDesktopTray(host, action, actions)
        }
    }
}

/**
 * OpenJDK restores an already registered X11 tray icon itself when its manager returns.
 * However, when the window starts before that manager, the public AWT API has no
 * available SystemTray to listen on. Retry only the initial registration on Linux.
 */
internal class LinuxAwtTrayRegistration : AutoCloseable {
    private var closed = false
    private var active: AutoCloseable? = null

    suspend fun maintain(register: () -> AutoCloseable?) {
        while (!closed) {
            val registration = register()
            if (closed) {
                // Native tray admission can dispatch nested desktop events, including disposal.
                registration?.close()
                return
            }
            if (registration != null) {
                active = registration
                try {
                    awaitCancellation()
                } finally {
                    close()
                }
            }
            delay(2_000)
        }
    }

    override fun close() {
        closed = true
        val registration = active
        active = null
        registration?.close()
    }
}

private class AwtTrayPresentation(
    private val tray: SystemTray,
    private val icon: TrayIcon,
    private val show: MenuItem,
    private val power: MenuItem,
    private val quit: MenuItem,
) : AutoCloseable {
    fun update(action: DesktopPowerAction, language: String) {
        show.label = DesktopStrings.get("desktop_tray_show", language)
        power.label = DesktopStrings.get(action.labelKey, language)
        power.isEnabled = action.enabled
        quit.label = DesktopStrings.get("desktop_tray_quit", language)
        icon.toolTip = "Ozero VPN · ${DesktopStrings.get(action.statusKey, language)}"
    }

    override fun close() = tray.remove(icon)
}

private fun registerLinuxAwtTray(
    host: DesktopTrayHost,
    action: DesktopPowerAction,
    onPower: () -> Unit,
    language: String,
): AwtTrayPresentation? {
    if (!SystemTray.isSupported()) return null
    return try {
        val tray = SystemTray.getSystemTray()
        val show = host.showMenuItem()
        val power = MenuItem().apply { addActionListener { onPower() } }
        val quit = MenuItem().apply { addActionListener { host.exit() } }
        val menu = PopupMenu().apply {
            add(show)
            add(power)
            addSeparator()
            add(quit)
        }
        val size = tray.trayIconSize
        val image = desktopLauncherIcon(minOf(size.width, size.height).coerceIn(16, 128))
        val icon = TrayIcon(image, "Ozero VPN", menu).apply {
            isImageAutoSize = true
            addActionListener { host.show() }
        }
        val registered = AwtTrayPresentation(tray, icon, show, power, quit)
        registered.update(action, language)
        tray.add(icon)
        registered
    } catch (_: UnsupportedOperationException) {
        // A tray manager can disappear after the initial support check.
        null
    } catch (error: AWTException) {
        // Retry a missing manager, not a persistent failure of a present manager.
        // In particular, repeated native add failures must not stall the UI.
        if (SystemTray.isSupported()) throw error
        null
    }
}

@Composable
private fun LinuxAwtDesktopTray(host: DesktopTrayHost, action: DesktopPowerAction, actions: DesktopHomePageActions) {
    val currentAction by rememberUpdatedState(action)
    val currentActions by rememberUpdatedState(actions)
    val language = LocalDesktopLanguageTag.current
    val currentLanguage by rememberUpdatedState(language)
    var presentation by remember(host) { mutableStateOf<AwtTrayPresentation?>(null) }

    val registration = remember(host) { LinuxAwtTrayRegistration() }
    // Disposing the old host synchronously releases its icon before the next
    // host starts. A cancelled old coroutine cannot remove the new registration.
    DisposableEffect(registration) { onDispose { registration.close() } }
    LaunchedEffect(registration) {
        try {
            registration.maintain {
                val registered = registerLinuxAwtTray(
                    host, currentAction, { currentAction.perform(currentActions) }, currentLanguage,
                ) ?: return@maintain null
                presentation = registered
                AutoCloseable {
                    registered.close()
                    if (presentation === registered) presentation = null
                }
            }
        } catch (error: AWTException) {
            System.err.println("Ozero tray unavailable: ${error.message}")
        }
    }
    LaunchedEffect(presentation, action, language) {
        presentation?.update(action, language)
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
            add(host.showMenuItem(DesktopStrings.get("desktop_tray_show", language)))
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
