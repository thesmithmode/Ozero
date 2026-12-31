package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

internal abstract class MainDesktopActionFixture : MainOrchestrationFixture() {
    protected open val capabilities = ByeDpiDesktopCapabilities(false, false, false, "Offline ByeDPI")

    protected open fun createWarpConnection() = DesktopWarpConnection()

    protected open fun createFptnConnection() = FptnDesktopConnection()

    protected open fun createPolicyRuntime(store: DesktopRoutingPolicyStore) = DesktopPolicyRuntime(store)

    protected open fun createGfVpnController(store: DesktopGfVpnSettingsStore) = DesktopGfVpnController(store)

    protected open fun createSubscriptionClient() = DesktopSubscriptionClient()

    protected open fun createUrnetworkConnection() =
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "desktop-test"))

    private val state = lazy {
        val policy = desktopPolicyTestStore()
        DesktopAppState(
            SingboxDesktopConnection(),
            createWarpConnection(),
            LinuxDesktopVpnRuntime(),
            createFptnConnection(),
            DesktopTrafficStatsStore(),
            DesktopAutoConnectCoordinator(),
            createUrnetworkConnection(),
            createPolicyRuntime(policy),
            policy,
            DesktopLogStore(),
            DesktopAppNavigationState(),
            initialOnboarding = true,
            setup = DesktopAppSetup(
                byeDpiCapabilities = capabilities,
                factories = DesktopAppFactories(
                    gfVpnController = ::createGfVpnController,
                    subscriptionClient = ::createSubscriptionClient,
                ),
            ),
        ).apply {
            takeoverRouteSnapshot = { emptySet() }
            karingHandover = offlineKaringHandover()
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = false)
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        }
    }

    protected val desktop by state

    protected fun awaitUi(condition: DesktopAppState.() -> Boolean) {
        runBlocking {
            withTimeout(10_000) {
                while (!withContext(Dispatchers.Main) { desktop.condition() }) delay(10)
            }
        }
    }

    @AfterEach
    fun closeDesktopActions() {
        if (!state.isInitialized()) return
        with(desktop) {
            runBlocking { coroutineScope.coroutineContext.job.cancelAndJoin() }
            autoConnectCoordinator.close()
            policyRuntime.stopAndClose()
            connection.stopAndClose()
            warpConnection.stopAndClose()
            byeDpiRuntime.close()
            fptnConnection.stopAndClose()
            urNetworkConnection.stopAndClose()
        }
    }
}
