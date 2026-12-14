package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopWarpTransportTest {
    @Test
    fun `transports map to the two separate engines and only a manual WARP follows the toggle`() {
        assertEquals(DesktopEngineOption.WARP, DesktopWarpTransport.WIREGUARD.engine)
        assertEquals(DesktopEngineOption.MASQUE, DesktopWarpTransport.MASQUE.engine)
        assertEquals(DesktopWarpTransport.MASQUE, DesktopWarpTransport.ofEngine("MASQUE"))
        assertEquals(DesktopWarpTransport.WIREGUARD, DesktopWarpTransport.ofEngine("WARP"))
        assertNull(DesktopWarpTransport.ofEngine("FPTN"))
        assertNull(DesktopWarpTransport.ofEngine(null))
        assertEquals("MASQUE", desktopWarpTransportManualEngine("WARP", DesktopWarpTransport.MASQUE))
        assertEquals("WARP", desktopWarpTransportManualEngine("MASQUE", DesktopWarpTransport.WIREGUARD))
        assertEquals("FPTN", desktopWarpTransportManualEngine("FPTN", DesktopWarpTransport.MASQUE))
        assertNull(desktopWarpTransportManualEngine(null, DesktopWarpTransport.MASQUE))
    }

    @Test
    fun `toggle shows both transports and reports only a change`() = runComposeUiTest {
        val selected = mutableStateOf(DesktopWarpTransport.WIREGUARD)
        val calls = mutableListOf<DesktopWarpTransport>()
        setContent {
            OzeroDesktopTheme {
                DesktopWarpTransportToggle(selected.value, onSelect = {
                    calls += it
                    selected.value = it
                })
            }
        }
        onNodeWithText(DESKTOP_WARP_TRANSPORT_HINT).assertExists()
        onNodeWithText("WireGuard / AmneziaWG").assertExists()
        onNodeWithTag("warp_transport_wireguard").assertIsSelected().performClick()
        onNodeWithTag("warp_transport_masque").assertIsNotSelected().performClick()
        onNodeWithTag("warp_transport_masque").assertIsSelected()
        runOnIdle { assertEquals(listOf(DesktopWarpTransport.MASQUE), calls) }
    }
}
