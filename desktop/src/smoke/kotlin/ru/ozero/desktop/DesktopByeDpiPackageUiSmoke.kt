package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.window.rememberWindowState
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun runByeDpiPackageUiSmoke() = ByeDpiPackageUiSmoke().run()

internal class ByeDpiPackageUiSmoke(
    private val resultDirectory: String? = System.getenv(UI_SMOKE_RESULT_DIRECTORY_ENV),
    private val exitFailure: (Throwable) -> Nothing = { exitProcess(1) },
) {
    private val frameRendered = AtomicBoolean()

    @OptIn(ExperimentalComposeUiApi::class)
    fun run() {
        try {
            application(exitProcessOnExit = false) {
                val failingWindowHandlerFactory = WindowExceptionHandlerFactory {
                    WindowExceptionHandler(::failUiSmoke)
                }
                CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides failingWindowHandlerFactory) {
                    Window(
                        onCloseRequest = { exitApplication() },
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

        verifyRendered()
    }

    fun verifyRendered() {
        if (!frameRendered.get() || !Files.isRegularFile(uiSmokeResultPath(UI_SMOKE_RENDERED))) {
            failUiSmoke(IllegalStateException("The ByeDPI settings screen did not complete a Compose frame."))
        }
    }

    @Composable
    fun ByeDpiPackageUiSmokeContent() {
        Box(
            Modifier
                .fillMaxWidth()
                .height(300.dp)
                .drawWithContent {
                    drawContent()
                    recordFrame()
                },
        ) {
            ByeDpiDesktopSettingsScreen(
                modifier = Modifier.fillMaxSize(),
                available = true,
                unavailableReason = "",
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

    fun recordFrame() {
        if (!frameRendered.compareAndSet(false, true)) return
        try {
            writeFreshProfileConfig()
            writeUiSmokeResult(UI_SMOKE_RENDERED)
        } catch (failure: Throwable) {
            failUiSmoke(failure)
        }
    }

    private fun writeFreshProfileConfig() {
        val directory = Path.of(requireNotNull(resultDirectory))
        val profile = directory.resolve("fresh-byedpi-settings.json")
        check(!Files.exists(profile)) { "The ByeDPI smoke profile must be new." }
        val settings = DesktopByeDpiSettingsStore(profile).load()
        check(settings.useUiMode && !Files.exists(profile))
        Files.writeString(
            directory.resolve("fresh-byedpi-runtime.json"),
            settings.runtimeConfig(),
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
    }

    private fun failUiSmoke(failure: Throwable): Nothing {
        try {
            writeUiSmokeResult(UI_SMOKE_COMPOSE_FAILED)
        } catch (resultFailure: Throwable) {
            failure.addSuppressed(resultFailure)
        }
        exitFailure(failure)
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

    fun uiSmokeResultPath(result: String): Path {
        val directory = resultDirectory?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("The ByeDPI package UI smoke result directory is unavailable.")
        require(result == UI_SMOKE_RENDERED || result == UI_SMOKE_COMPOSE_FAILED)
        return Path.of(directory).resolve(result)
    }
}

private const val UI_SMOKE_RESULT_DIRECTORY_ENV = "OZERO_BYEDPI_UI_SMOKE_RESULT_DIR"
private const val UI_SMOKE_RENDERED = "rendered"
private const val UI_SMOKE_COMPOSE_FAILED = "compose-failed"
