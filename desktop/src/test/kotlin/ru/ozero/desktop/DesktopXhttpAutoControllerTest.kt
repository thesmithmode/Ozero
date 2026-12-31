package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.singboxfmt.V2RayFmt

internal abstract class DesktopXhttpAutoControllerFixture : MainDesktopActionFixture() {
    protected val priority = listOf("SINGBOX", "WARP", "FPTN", "URNETWORK")

    override fun createWarpConnection() = DesktopWarpConnection(
        startupOutcomeProvider = { _, _ -> error("WARP is unavailable") },
        egressStartupOutcomeProvider = { _, _ -> error("WARP is unavailable") },
    )

    override fun createUrnetworkConnection() = UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "desktop-test"),
        prepareTarget = { error("Auto must stop before starting URnetwork") },
    )

    protected fun configureAuto(): String {
        saveLocalFptnToken()
        val group = cachedSource("Chain")
        val wrapper = group.profiles.first()
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val xhttp = DesktopSubscriptionProfile.importedXhttp(group.id, "XHTTP", bean)
        with(desktop) {
            physicalNetwork = { listOf("fixture-network") }
            subscriptionGroups = listOf(group.copy(profiles = listOf(wrapper, xhttp)))
            userPreferences = userPreferences.copy(
                lastEngineId = "singbox", manualEngineId = null, languageTag = "ru",
                selectedServerId = "sb-${xhttp.id}", singboxSelectionId = "sb-${xhttp.id}",
                singboxAutoSelect = false, singboxChainProfileIds = listOf(wrapper.id),
                desktopProxyChainEnabled = false, engineAutoPriority = priority,
            )
            assertTrue(desktopSelectionAvailable("SINGBOX"))
            assertEquals(
                DesktopStrings.getExact("desktop_start_chain_invalid", "ru"),
                karingStartupSetupFailure("SINGBOX"),
            )
            assertFalse(desktopSelectionAvailable("WARP"))
            assertTrue(desktopSelectionAvailable("FPTN"))
            assumeTrue(desktopSelectionAvailable("URNETWORK"))
        }
        return xhttp.id
    }

    protected fun attemptLog(): List<String> {
        awaitUi {
            desktopLogStore.readRecent().any {
                it.contains("[${desktopEngineLogLabel("SINGBOX")}]") && "outcome=failed" in it
            }
        }
        runBlocking { desktop.diagnosticQueue.awaitPending() }
        return desktop.desktopLogStore.readRecent()
    }

    protected fun assertAttempts(log: List<String>) {
        val attempts = log.filter { "connect phase=PREPARING outcome=begin" in it }
        assertEquals(2, attempts.size)
        assertTrue(attempts[0].contains("[${desktopEngineLogLabel("SINGBOX")}]"))
        assertTrue(attempts[1].contains("[${desktopEngineLogLabel("FPTN")}]"))
        assertTrue(
            log.any {
                it.contains("[${desktopEngineLogLabel("SINGBOX")}]") &&
                    "connect phase=STARTING outcome=failed code=START_FAILED cleanup=true" in it
            },
        )
    }
}

internal class DesktopXhttpAutoSuccessTest : DesktopXhttpAutoControllerFixture() {
    private val events = CopyOnWriteArrayList<String>()

    override fun createFptnConnection() = offlineFptn(home, events)

    override fun createPolicyRuntime(store: DesktopRoutingPolicyStore) =
        DesktopPolicyRuntime(store) { desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events) }

    @Test
    fun `auto advances after rejected xhttp chain and stops at first successful engine`() {
        val xhttpId = configureAuto()
        with(desktop) {
            policyProbe = DesktopPolicyProbe {
                LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.2", "Test", "DE", null))
            }
            val clientField = DesktopIpInfoProvider::class.java.getDeclaredField("client")
            clientField.isAccessible = true
            clientField.set(
                desktopIpInfoProvider,
                OkHttpClient.Builder().addInterceptor {
                    throw IOException("Network lookup forbidden in offline test")
                }.build(),
            )

            SwingUtilities.invokeAndWait { connectDesktopEngine() }
            awaitUi { !autoConnectPending && policyRuntime.snapshot().state == DesktopVpnController.State.VERIFIED }
            assertEquals("fptn", policyRuntime.snapshot().engineId)
            assertNull(profileError)
            assertNull(userPreferences.manualEngineId)
            assertEquals(priority, userPreferences.engineAutoPriority)
            assertEquals("sb-$xhttpId", userPreferences.singboxSelectionId)
            assertEquals(1, events.count { it == "process:start" })
            assertAttempts(attemptLog())
            SwingUtilities.invokeAndWait { disconnectHomeOther() }
            awaitUi {
                policyRuntime.snapshot().state == DesktopVpnController.State.STOPPED &&
                    policyRuntime.currentPolicySession == null
            }
            assertNull(policyRuntime.currentPolicySession)
            assertAttempts(attemptLog())
        }
    }
}

internal class DesktopXhttpAutoCancellationTest : DesktopXhttpAutoControllerFixture() {
    private val resolutionEntered = CountDownLatch(1)
    private val resolutionRelease = CountDownLatch(1)

    override fun createFptnConnection() = FptnDesktopConnection(resolveServerIpv4 = {
        resolutionEntered.countDown()
        resolutionRelease.await(5, TimeUnit.SECONDS)
        throw IOException("controlled offline resolver")
    })

    @Test
    fun `cancelling the next attempt after xhttp failure stops the auto pass`() {
        configureAuto()
        with(desktop) {
            try {
                SwingUtilities.invokeAndWait { connectDesktopEngine() }
                assertTrue(resolutionEntered.await(5, TimeUnit.SECONDS))
                assertTrue(autoConnectPending)
                assertTrue(autoConnectCoordinator.cancel())
            } finally {
                resolutionRelease.countDown()
            }
            awaitUi { !autoConnectPending }
            assertNull(policyRuntime.currentPolicySession)
            assertNull(activeEngineId)
            assertNull(profileError)
            assertNull(userPreferences.manualEngineId)
            assertEquals(priority, userPreferences.engineAutoPriority)
            assertAttempts(attemptLog())
        }
    }
}
