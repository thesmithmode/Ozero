package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.TunnelController
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingImportWriteRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun confirmedImportThatFailsKeepsEnteredPolicyForAnExplicitRetry() {
        val session = openImport()
        try {
            session.submit()
            compose.runOnIdle { session.finishFailure() }
            compose.runOnIdle {
                assertEquals(false, session.vm.routingPolicy.value.saving)
                assertEquals(false, session.vm.routingPolicy.value.lastWrite?.error.isNullOrBlank())
                assertEquals(RoutingConfig(), RoutingConfigCodec.fromJson(requireNotNull(session.settings.routingJson)))
                session.settings.failRoutingWrite = false
            }
            compose.onNode(hasSetTextAction() and hasText(session.entered)).performScrollTo().assertExists()
            compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(1, session.settings.routingWrites.size) }
            compose.onNodeWithText("Заменить").performClick()
            compose.runOnIdle {
                assertEquals(
                    listOf(session.next, session.next),
                    session.settings.routingWrites.map {
                        RoutingConfigCodec.fromJson(requireNotNull(it))
                    }
                )
                assertEquals(session.next, RoutingConfigCodec.fromJson(requireNotNull(session.settings.routingJson)))
            }
            compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
        } finally {
            compose.runOnIdle { session.vm.viewModelScope.cancel() }
        }
    }

    @Test
    fun lockingEditingWhileImportIsPendingDiscardsTheInputEvenIfTheWriteLaterFails() {
        val session = openImport()
        try {
            session.submit()
            compose.runOnIdle { session.controller.onProbing() }
            compose.onNodeWithText("Вставьте JSON правил").assertDoesNotExist()
            compose.waitForIdle()
            compose.runOnIdle { session.finishFailure() }
            compose.runOnIdle { session.controller.reset() }
            compose.onNodeWithText("Импорт").performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText(session.entered)).assertDoesNotExist()
            compose.onNodeWithText("Проверить импорт").performScrollTo().assertIsNotEnabled()
            compose.runOnIdle { assertEquals(1, session.settings.routingWrites.size) }
        } finally {
            compose.runOnIdle { session.vm.viewModelScope.cancel() }
        }
    }

    private fun openImport(): Session {
        val settings = SplitTunnelTestSettings().apply { emitRoutingJson(RoutingConfigCodec.toJson(RoutingConfig())) }
        val controller = TunnelController()
        val vm = compose.runOnUiThread {
            SplitTunnelViewModel(SplitTunnelTestApps(emptyList()), SplitTunnelTestRuleDao(), settings, controller)
        }
        compose.setContent { OzeroTheme { SplitTunnelScreen(onBack = {}, viewModel = vm) } }
        compose.onNodeWithText("Правила маршрутизации и DNS").performClick()
        return Session(settings, controller, vm)
    }

    private inner class Session(
        val settings: SplitTunnelTestSettings,
        val controller: TunnelController,
        val vm: SplitTunnelViewModel,
    ) {
        val next = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val entered = " " + RoutingConfigCodec.toJson(next)
        private val write = CompletableDeferred<Unit>()

        fun submit() {
            compose.onNodeWithText("Импорт").performScrollTo().performClick()
            compose.onNodeWithText("Вставьте JSON правил").performScrollTo().performTextReplacement(entered)
            compose.onNodeWithText("Проверить импорт").performScrollTo().performClick()
            compose.runOnIdle {
                settings.routingGate = write
                settings.failRoutingWrite = true
            }
            compose.onNodeWithText("Заменить").performClick()
            compose.runOnIdle {
                assertEquals(
                    listOf(next),
                    settings.routingWrites.map {
                        RoutingConfigCodec.fromJson(requireNotNull(it))
                    }
                )
                assertEquals(RoutingConfig(), vm.routingPolicy.value.config)
            }
        }

        fun finishFailure() {
            write.complete(Unit)
            settings.routingGate = null
        }
    }
}
