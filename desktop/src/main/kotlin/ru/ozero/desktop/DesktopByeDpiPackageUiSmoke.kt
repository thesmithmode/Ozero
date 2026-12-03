package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.application
import androidx.compose.ui.window.exitApplication
import androidx.compose.ui.window.rememberWindowState
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalComposeUiApi::class)
internal fun runByeDpiPackageUiSmoke() = application {
    val failingWindowHandlerFactory = WindowExceptionHandlerFactory {
        WindowExceptionHandler { failure -> throw failure }
    }
    CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides failingWindowHandlerFactory) {
        Window(
            onCloseRequest = ::exitApplication,
            title = "Ozero ByeDPI Nested Scroll Smoke",
            state = rememberWindowState(size = DpSize(540.dp, 340.dp)),
        ) {
            OzeroDesktopTheme {
                ByeDpiPackageUiSmokeContent()
            }
        }
    }
}

@Composable
private fun ByeDpiPackageUiSmokeContent() {
    Box(Modifier.fillMaxWidth().height(300.dp)) {
        ByeDpiDesktopSettingsScreen(
            modifier = Modifier.fillMaxSize(),
            available = true,
            unavailableReason = "",
            anotherSessionActive = false,
            state = DesktopVpnController.State.STOPPED,
            failure = null,
            operationPending = false,
            settings = DesktopByeDpiSettings(),
            settingsError = null,
            settingsEditable = true,
            onSaveSettings = {},
            onConnect = {},
            onDisconnect = {},
        )
    }
}
