package ru.ozero.app

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dagger.hilt.android.internal.lifecycle.DefaultViewModelFactories
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers
import ru.ozero.app.logging.LogcatReader
import ru.ozero.app.settings.UserFlagsRepository
import ru.ozero.app.ui.MainViewModel
import ru.ozero.app.ui.launcher.VpnIntentLauncher
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidEntryLifecycleTest {
    class PlatformTile : OzeroQuickTile() {
        override fun onCreate() = Unit
    }

    @Implements(TileService::class)
    class LateTileShadow : ShadowService() {
        var attached: Tile? = null

        @Implementation
        fun getQsTile(): Tile? = attached
    }

    @Test
    @Config(shadows = [LateTileShadow::class])
    fun tileSurvivesLateAttachmentAndReleasesListenerOnDestruction() {
        val states = MutableStateFlow<TunnelState>(TunnelState.Idle)
        val service = Robolectric.buildService(PlatformTile::class.java).create()
        val tile = service.get()
        tile.tunnelController = mockk<TunnelController> { every { state } returns states }
        val app = shadowOf(tile.application)
        tile.onStopListening()
        tile.onStartListening()
        tile.onClick()
        assertEquals(OzeroVpnService.ACTION_START, app.nextStartedService.action)
        val platform = mockk<Tile>(relaxed = true)
        Shadow.extract<LateTileShadow>(tile).attached = platform
        states.value = TunnelState.Connected(EngineId.WARP, 1080)
        shadowOf(Looper.getMainLooper()).idle()
        verify { platform.state = Tile.STATE_ACTIVE }
        tile.onClick()
        assertEquals(OzeroVpnService.ACTION_STOP, app.nextStartedService.action)
        verify { platform.state = Tile.STATE_INACTIVE }
        verify(exactly = 2) { platform.updateTile() }
        assertEquals(1, states.subscriptionCount.value)
        service.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, states.subscriptionCount.value)
        assertNull(app.nextStartedService)
    }

    @Test
    fun failedReaderDoesNotPreventVpnDenialAndRetryOrBatteryResult() = withActivity(true) { activity, vm, launcher ->
        val permission = ReflectionHelpers.getField<ActivityResultLauncher<Intent>>(launcher, "vpnPermissionLauncher")
        val shadow = shadowOf(activity)
        permission.launch(Intent("fixture.vpn.denied"))
        shadow.receiveResult(shadow.nextStartedActivity, Activity.RESULT_CANCELED, Intent())
        verify { vm.onVpnPermissionDenied() }
        assertNull(shadowOf(activity.application).nextStartedService)
        permission.launch(Intent("fixture.vpn.retry"))
        shadow.receiveResult(shadow.nextStartedActivity, Activity.RESULT_OK, Intent())
        verify(exactly = 1) { vm.onVpnPermissionGranted() }
        assertEquals(OzeroVpnService.ACTION_START, shadowOf(activity.application).nextStartedService.action)
        shadowOf(Looper.getMainLooper()).idle()
        val prompt = shadow.nextStartedActivity
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, prompt.action)
        assertEquals(activity.packageName, prompt.data?.schemeSpecificPart)
        shadow.receiveResult(prompt, Activity.RESULT_CANCELED, Intent())
        coVerify(exactly = 1) { activity.userFlags.markBatteryPromptShown() }
        assertNull(shadow.nextStartedActivity)
    }

    @Test
    fun notificationRefusalStillStartsProxyAndSkipsSeenBatteryPrompt() = withActivity(false) { activity, vm, launcher ->
        every { vm.state } returns MutableStateFlow(TunnelState.Idle)
        every { vm.trafficMode } returns MutableStateFlow(TrafficMode.PROXY)
        shadowOf(activity.application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        launcher.onConnectClick()
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", shadowOf(activity).nextStartedActivity.action)
        assertEquals(listOf(android.Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
        )
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { vm.onConnectClick() }
        verify(exactly = 1) { vm.onVpnPermissionGranted() }
        assertEquals(OzeroVpnService.ACTION_START, shadowOf(activity.application).nextStartedService.action)
        coVerify(exactly = 0) { activity.userFlags.markBatteryPromptShown() }
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun withActivity(
        readerFails: Boolean,
        check: (MainActivity, MainViewModel, VpnIntentLauncher) -> Unit,
    ) {
        val model = mockk<MainViewModel>(relaxed = true)
        val factory = viewModelFactory { initializer { model } }
        val reader = mockk<LogcatReader>(relaxUnitFun = true)
        if (readerFails) every { reader.start() } throws IllegalStateException()
        val flags = mockk<UserFlagsRepository>(relaxUnitFun = true)
        coEvery { flags.isOnboardingCompleted() } coAnswers { awaitCancellation() }
        coEvery { flags.isBatteryPromptShown() } returns !readerFails
        mockkStatic(DefaultViewModelFactories::class)
        try {
            every { DefaultViewModelFactories.getActivityFactory(any(), any()) } returns factory
            val controller = Robolectric.buildActivity(MainActivity::class.java)
            val activity = controller.get()
            ReflectionHelpers.setField(activity, "injected", true)
            activity.userFlags = flags
            activity.logcatReader = reader
            controller.setup()
            try {
                verify(exactly = 1) { reader.start() }
                check(activity, model, ReflectionHelpers.getField(activity, "vpnIntentLauncher"))
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            unmockkStatic(DefaultViewModelFactories::class)
        }
    }
}
