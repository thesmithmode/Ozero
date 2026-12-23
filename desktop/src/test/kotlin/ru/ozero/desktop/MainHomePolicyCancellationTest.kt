package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
internal class MainHomePolicyCancellationTest : MainAppContentFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["OPERA", "MASQUE", "GFVPN"])
    fun `Home cancels only the engine started from settings`(engine: String) {
        content(configure = {
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                state = DesktopVpnController.State.STARTING, operationPending = true, engineId = engine.lowercase(),
            )
        }) { state ->
            val active = checkNotNull(state.engineSwitch.registerCancellation(engine))
            val unrelated = checkNotNull(state.engineSwitch.registerCancellation("SINGBOX"))
            try {
                click(onNodeWithContentDescription("Отменить подключение"))
                assertTrue(active.isCancelled)
                assertFalse(unrelated.isCancelled)
            } finally {
                state.engineSwitch.releaseCancellation(active)
                state.engineSwitch.releaseCancellation(unrelated)
            }
        }
    }

    @Test
    fun `unidentified policy never cancels an unrelated registered singbox attempt`() {
        content(configure = {
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                state = DesktopVpnController.State.STARTING, operationPending = true, engineId = null,
            )
        }) { state ->
            val unrelated = checkNotNull(state.engineSwitch.registerCancellation("SINGBOX"))
            try {
                click(onNodeWithContentDescription("Отменить подключение"))
                assertFalse(unrelated.isCancelled)
            } finally {
                state.engineSwitch.releaseCancellation(unrelated)
            }
        }
    }
}
