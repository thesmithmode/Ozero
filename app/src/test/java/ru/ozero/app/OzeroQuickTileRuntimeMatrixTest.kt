package ru.ozero.app

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.service.quicksettings.Tile
import kotlinx.coroutines.flow.MutableStateFlow
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class OzeroQuickTileRuntimeMatrixTest {

    @Test
    fun `click matrix starts only when tunnel is idle or failed`() {
        val state = MutableStateFlow<TunnelState>(TunnelState.Idle)
        val controller = mockk<TunnelController>()
        every { controller.state } returns state
        val service = Robolectric.buildService(TestQuickTile::class.java).create()
        val tile = service.get().apply {
            tunnelController = controller
        }

        val cases = listOf(
            TunnelState.Idle to (true to OzeroVpnService.ACTION_START),
            TunnelState.Failed(EngineId.WARP, "failed") to (true to OzeroVpnService.ACTION_START),
            TunnelState.Connected(EngineId.WARP, 1080) to (false to OzeroVpnService.ACTION_STOP),
            TunnelState.Connecting(EngineId.WARP) to (false to OzeroVpnService.ACTION_STOP),
            TunnelState.Probing(EngineId.WARP) to (false to OzeroVpnService.ACTION_STOP),
        )
        cases.forEach { (tunnelState, expected) ->
            state.value = tunnelState
            tile.onClick()
            val dispatch = tile.dispatched.last()
            assertEquals(expected.first, dispatch.foreground, "$tunnelState foreground dispatch")
            assertEquals(expected.second, dispatch.intent.action, "$tunnelState service action")
            assertEquals(OzeroVpnService::class.java.name, dispatch.intent.component?.className)
        }
    }

    @Test
    fun `listening maps state flow to tile active and inactive then stops collecting`() {
        val state = MutableStateFlow<TunnelState>(TunnelState.Idle)
        val controller = mockk<TunnelController>()
        every { controller.state } returns state
        val service = Robolectric.buildService(TestQuickTile::class.java).create()
        val tile = service.get().apply {
            tunnelController = controller
        }

        tile.onStartListening()
        idleMainLooper()
        assertEquals(Tile.STATE_INACTIVE, tile.tileStates.last())

        val mappingCases = listOf(
            TunnelState.Connected(EngineId.WARP, 1080) to Tile.STATE_ACTIVE,
            TunnelState.Idle to Tile.STATE_INACTIVE,
            TunnelState.Failed(EngineId.WARP, "failed") to Tile.STATE_INACTIVE,
            TunnelState.Connecting(EngineId.WARP) to Tile.STATE_INACTIVE,
            TunnelState.Probing(EngineId.WARP) to Tile.STATE_INACTIVE,
            TunnelState.Disconnecting to Tile.STATE_INACTIVE,
        )
        mappingCases.forEach { (tunnelState, expectedTileState) ->
            state.value = tunnelState
            idleMainLooper()
            assertEquals(expectedTileState, tile.tileStates.last(), "mapping for $tunnelState")
        }

        tile.onStopListening()
        val updateCountAfterStop = tile.tileStates.size
        state.value = TunnelState.Connected(EngineId.WARP, 1080)
        idleMainLooper()
        assertEquals(updateCountAfterStop, tile.tileStates.size, "onStopListening must cancel the state collector")

        tile.onStartListening()
        idleMainLooper()
        assertEquals(Tile.STATE_ACTIVE, tile.tileStates.last())
        service.destroy()
        val updateCountAfterDestroy = tile.tileStates.size
        state.value = TunnelState.Idle
        idleMainLooper()
        assertEquals(updateCountAfterDestroy, tile.tileStates.size, "onDestroy must cancel the service scope")
    }

    private fun idleMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    private class TestQuickTile : OzeroQuickTile() {
        val dispatched = mutableListOf<Dispatch>()
        val tileStates = mutableListOf<Int>()

        override fun onCreate() {
            // Avoid production Hilt injection; this service test supplies the controller explicitly.
        }

        override fun dispatchServiceIntent(intent: Intent, foreground: Boolean) {
            dispatched += Dispatch(intent, foreground)
        }

        override fun updateTile(state: Int) {
            tileStates += state
        }
    }

    private data class Dispatch(val intent: Intent, val foreground: Boolean)
}
