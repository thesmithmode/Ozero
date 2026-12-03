package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.application
import androidx.compose.ui.window.exitApplication
import androidx.compose.ui.window.rememberWindowState
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalComposeUiApi::class)
internal fun runByeDpiPackageUiSmoke() {
    try {
        application {
            val failingWindowHandlerFactory = WindowExceptionHandlerFactory {
                WindowExceptionHandler(::failUiSmoke)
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
    } catch (failure: Throwable) {
        failUiSmoke(failure)
    }

    if (!Files.exists(uiSmokeResultPath(UI_SMOKE_RENDERED))) {
        failUiSmoke(IllegalStateException("The ByeDPI settings screen did not complete a Compose frame."))
    }
}

@Composable
private fun ByeDpiPackageUiSmokeContent() {
    val frameRendered = remember { AtomicBoolean(false) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(300.dp)
            .drawWithContent {
                drawContent()
                if (frameRendered.compareAndSet(false, true)) {
                    try {
                        writeUiSmokeResult(UI_SMOKE_RENDERED)
                    } catch (failure: Throwable) {
                        failUiSmoke(failure)
                    }
                }
            },
    ) {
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

private fun failUiSmoke(failure: Throwable): Nothing {
    try {
        writeUiSmokeResult(UI_SMOKE_COMPOSE_FAILED)
    } catch (resultFailure: Throwable) {
        failure.addSuppressed(resultFailure)
    }
    exitProcess(1)
}

private fun writeUiSmokeResult(result: String) {
    val resultPath = uiSmokeResultPath(result)
    Files.writeString(
        resultPath,
        result,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE,
    )
}

private fun uiSmokeResultPath(result: String): Path {
    val resultDirectory = System.getenv(UI_SMOKE_RESULT_DIRECTORY_ENV)
        ?: throw IllegalStateException("The ByeDPI package UI smoke result directory is unavailable.")
    require(result == UI_SMOKE_RENDERED || result == UI_SMOKE_COMPOSE_FAILED)
    return Path.of(resultDirectory).resolve(result)
}

private const val UI_SMOKE_RESULT_DIRECTORY_ENV = "OZERO_BYEDPI_UI_SMOKE_RESULT_DIR"
private const val UI_SMOKE_RENDERED = "rendered"
private const val UI_SMOKE_COMPOSE_FAILED = "compose-failed"
