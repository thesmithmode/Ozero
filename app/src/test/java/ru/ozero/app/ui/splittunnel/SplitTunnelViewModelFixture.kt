package ru.ozero.app.ui.splittunnel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.commonvpn.TunnelController

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class SplitTunnelViewModelFixture {
    private val dispatcher = StandardTestDispatcher()
    protected lateinit var apps: SplitTunnelTestApps
    protected lateinit var dao: SplitTunnelTestRuleDao
    protected lateinit var settings: SplitTunnelTestSettings
    protected lateinit var tunnelController: TunnelController
    protected lateinit var viewModel: SplitTunnelViewModel

    protected val sample = listOf(
        InstalledApp("com.user.foo", "Foo", isSystem = false),
        InstalledApp("com.user.bar", "Bar", isSystem = false),
        InstalledApp("com.android.system", "System", isSystem = true),
    )

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        apps = SplitTunnelTestApps(sample)
        dao = SplitTunnelTestRuleDao()
        settings = SplitTunnelTestSettings()
        tunnelController = TunnelController()
        viewModel = SplitTunnelViewModel(apps, dao, settings, tunnelController)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }
}
