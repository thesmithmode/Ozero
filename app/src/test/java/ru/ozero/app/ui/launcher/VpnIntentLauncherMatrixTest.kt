package ru.ozero.app.ui.launcher

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.ContextCompat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.MainViewModel
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VpnIntentLauncherMatrixTest {
    @Before
    fun mockAndroidStaticEntryPoints() {
        mockkStatic(ContextCompat::class)
        mockkStatic(VpnService::class)
    }

    @After
    fun unmockAndroidStaticEntryPoints() {
        unmockkStatic(ContextCompat::class)
        unmockkStatic(VpnService::class)
    }

    @Test
    @Config(sdk = [28])
    fun proxyStartBeforeAndroidThirteenSkipsNotificationPermission() {
        val fixture = fixture(TunnelState.Idle, TrafficMode.PROXY)

        fixture.launcher.onConnectClick()

        verify(exactly = 0) { fixture.notificationLauncher.launch(any()) }
        verify(exactly = 0) { VpnService.prepare(fixture.activity) }
        verify(exactly = 1) { fixture.viewModel.onVpnPermissionGranted() }
        verifyServiceStart(fixture, true)
        assertEquals(1, fixture.startedCount.get())
    }

    @Test
    fun `idle and failed state permission matrix routes notification TUN and proxy paths`() {
        listOf(TunnelState.Idle, TunnelState.Failed(EngineId.WARP, "failed"))
            .forEach { state ->
                permissionCases().forEach { case ->
                    assertPermissionCase(state, case)
                }
            }
    }

    private fun permissionCases(): List<PermissionCase> = buildList {
        for (mode in TrafficMode.entries) {
            for (notificationGranted in listOf(false, true)) {
                if (mode == TrafficMode.TUN) {
                    add(
                        PermissionCase(
                            mode,
                            notificationGranted,
                            preparedIntent = true,
                            permissionResult = Activity.RESULT_OK,
                        ),
                    )
                    add(
                        PermissionCase(
                            mode,
                            notificationGranted,
                            preparedIntent = true,
                            permissionResult = Activity.RESULT_CANCELED,
                        ),
                    )
                    add(PermissionCase(mode, notificationGranted, preparedIntent = false, permissionResult = null))
                } else {
                    add(PermissionCase(mode, notificationGranted, preparedIntent = true, permissionResult = null))
                }
            }
        }
    }

    private fun assertPermissionCase(state: TunnelState, case: PermissionCase) {
        val fixture = fixture(state, case.mode)
        configurePermissionCase(fixture, case)
        launchAfterNotificationPermission(fixture, case)
        verifyTrafficModePermissionPath(fixture, case)
        verifyPermissionOutcome(fixture, case)
    }

    private fun configurePermissionCase(fixture: Fixture, case: PermissionCase) {
        every {
            ContextCompat.checkSelfPermission(fixture.activity, Manifest.permission.POST_NOTIFICATIONS)
        } returns if (case.notificationGranted) {
            PackageManager.PERMISSION_GRANTED
        } else {
            PackageManager.PERMISSION_DENIED
        }
        every { VpnService.prepare(fixture.activity) } returns
            if (case.preparedIntent) Intent("vpn.permission") else null
    }

    private fun launchAfterNotificationPermission(fixture: Fixture, case: PermissionCase) {
        fixture.launcher.onConnectClick()
        if (!case.notificationGranted) {
            verify { fixture.notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            verify(exactly = 0) { fixture.viewModel.onConnectClick() }
            fixture.launcher.onNotificationPermissionResult()
        }
        verify(exactly = 1) { fixture.viewModel.onConnectClick() }
    }

    private fun verifyTrafficModePermissionPath(fixture: Fixture, case: PermissionCase) {
        if (case.mode == TrafficMode.TUN) {
            verify(exactly = 1) { VpnService.prepare(fixture.activity) }
            verifyTunPermissionResult(fixture, case)
        } else {
            verify(exactly = 0) { VpnService.prepare(fixture.activity) }
            verify(exactly = 0) { fixture.vpnPermissionLauncher.launch(any()) }
        }
    }

    private fun verifyTunPermissionResult(fixture: Fixture, case: PermissionCase) {
        if (case.preparedIntent) {
            verify { fixture.vpnPermissionLauncher.launch(match { it.action == "vpn.permission" }) }
            fixture.launcher.onVpnPermissionResult(checkNotNull(case.permissionResult))
        } else {
            verify(exactly = 0) { fixture.vpnPermissionLauncher.launch(any()) }
        }
    }

    private fun verifyPermissionOutcome(fixture: Fixture, case: PermissionCase) {
        val shouldStart = case.mode == TrafficMode.PROXY ||
            !case.preparedIntent ||
            case.permissionResult == Activity.RESULT_OK
        val expectedCalls = if (shouldStart) 1 else 0
        verify(exactly = expectedCalls) { fixture.viewModel.onVpnPermissionGranted() }
        verifyDeniedOutcome(fixture, case, shouldStart)
        verifyServiceStart(fixture, shouldStart)
        assertEquals(expectedCalls, fixture.startedCount.get())
    }

    private fun verifyDeniedOutcome(fixture: Fixture, case: PermissionCase, shouldStart: Boolean) {
        val expectedDenials = if (case.mode == TrafficMode.TUN && case.preparedIntent && !shouldStart) 1 else 0
        verify(exactly = expectedDenials) { fixture.viewModel.onVpnPermissionDenied() }
    }

    private fun verifyServiceStart(fixture: Fixture, shouldStart: Boolean) {
        val expectedCalls = if (shouldStart) 1 else 0
        verify(exactly = expectedCalls) {
            ContextCompat.startForegroundService(
                fixture.activity,
                match { it.action == OzeroVpnService.ACTION_START },
            )
        }
    }

    @Test
    fun `connected probing connecting and disconnecting states request stop`() {
        val states = listOf(
            TunnelState.Connected(EngineId.WARP, 1080),
            TunnelState.Probing(EngineId.WARP),
            TunnelState.Connecting(EngineId.WARP),
            TunnelState.Disconnecting,
        )
        states.forEach { state ->
            val fixture = fixture(state, TrafficMode.TUN)
            fixture.launcher.onConnectClick()

            verify { fixture.activity.startService(match { it.action == OzeroVpnService.ACTION_STOP }) }
            verify(exactly = if (state is TunnelState.Connected) 1 else 0) {
                fixture.viewModel.onConnectClick()
            }
            verify(exactly = 0) { fixture.vpnPermissionLauncher.launch(any()) }
            verify(exactly = 0) { fixture.notificationLauncher.launch(any()) }
        }
    }

    @Test
    fun `VPN result allow and deny start service only on grant`() {
        listOf(Activity.RESULT_OK, Activity.RESULT_CANCELED).forEach { result ->
            val fixture = fixture(TunnelState.Idle, TrafficMode.TUN)
            fixture.launcher.onVpnPermissionResult(result)
            val granted = result == Activity.RESULT_OK
            verify(exactly = if (granted) 1 else 0) { fixture.viewModel.onVpnPermissionGranted() }
            verify(exactly = if (granted) 0 else 1) { fixture.viewModel.onVpnPermissionDenied() }
            verify(exactly = if (granted) 1 else 0) {
                ContextCompat.startForegroundService(
                    fixture.activity,
                    match { it.action == OzeroVpnService.ACTION_START },
                )
            }
            assertEquals(if (granted) 1 else 0, fixture.startedCount.get())
        }
    }

    private fun fixture(state: TunnelState, mode: TrafficMode): Fixture {
        val activity = mockk<ComponentActivity>(relaxed = true)
        every { activity.packageName } returns "ru.ozero.app"
        val viewModel = mockk<MainViewModel>(relaxed = true)
        every { viewModel.state } returns MutableStateFlow(state)
        every { viewModel.trafficMode } returns MutableStateFlow(mode)
        val vpnPermissionLauncher = mockk<ActivityResultLauncher<Intent>>(relaxed = true)
        val notificationLauncher = mockk<ActivityResultLauncher<String>>(relaxed = true)
        every { ContextCompat.startForegroundService(activity, any()) } just Runs
        val started = AtomicInteger()
        return Fixture(
            activity = activity,
            viewModel = viewModel,
            vpnPermissionLauncher = vpnPermissionLauncher,
            notificationLauncher = notificationLauncher,
            launcher = VpnIntentLauncher(
                activity = activity,
                viewModel = viewModel,
                vpnPermissionLauncher = vpnPermissionLauncher,
                notificationPermissionLauncher = notificationLauncher,
                onStarted = { started.incrementAndGet() },
            ),
            startedCount = started,
        )
    }

    private data class PermissionCase(
        val mode: TrafficMode,
        val notificationGranted: Boolean,
        val preparedIntent: Boolean,
        val permissionResult: Int?,
    )

    private data class Fixture(
        val activity: ComponentActivity,
        val viewModel: MainViewModel,
        val vpnPermissionLauncher: ActivityResultLauncher<Intent>,
        val notificationLauncher: ActivityResultLauncher<String>,
        val launcher: VpnIntentLauncher,
        val startedCount: AtomicInteger,
    )
}
