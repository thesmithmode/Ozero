package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class MainGfVpnHandoverRefreshTest : MainDesktopActionFixture() {
    private val entered = CountDownLatch(1)

    override fun createGfVpnController(store: DesktopGfVpnSettingsStore) = DesktopGfVpnController(
        store = store,
        catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { _, _ ->
                entered.countDown()
                CountDownLatch(1).await()
                error("Cancelled refresh must not finish")
            },
        ),
        runtime = {
            GfVpnV2Runtime(
                resourceOpener = { ByteArrayInputStream(byteArrayOf(1)) },
                createWorkspace = { error("Preparation must not stage an engine") },
                osName = "Linux",
                architecture = "amd64",
            )
        },
    )

    @Test
    fun `cancellation interrupts first pack load without saving it or dispatching handover`() = runBlocking {
        with(desktop) {
            val original = GfVpnV2Settings(subscriptionUrls = listOf("https://warp-gen.cyb-portal.org/CP-001"))
            gfVpnSettings = original
            val owner = requireNotNull(engineSwitch.registerCancellation("GFVPN"))
            gfVpnStartOwner = owner
            gfVpnStartInputs = gfVpnAttemptInputs()
            val result = async(Dispatchers.Default) { prepareGfVpnHandoverRefresh(owner) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            cancelGfVpnStart(owner)
            assertEquals(DesktopEngineStartOutcome.Cancelled, result.await())
            assertEquals(original, gfVpnSettings)
            assertEquals(null, gfVpnPreHandoverRefresh)
            engineSwitch.releaseCancellation(owner)
            gfVpnStartOwner = null
        }
    }
}
