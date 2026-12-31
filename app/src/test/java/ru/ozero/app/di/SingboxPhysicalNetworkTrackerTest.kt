package ru.ozero.app.di

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import ru.ozero.enginesingbox.SingboxCandidateMemory
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SingboxPhysicalNetworkTrackerTest {
    private val manager = mockk<ConnectivityManager>()
    private val requests = mutableListOf<NetworkRequest>()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val callback get() = callbacks.single()
    private val wifi = ShadowNetwork.newInstance(1)
    private val mobile = ShadowNetwork.newInstance(2)
    private val networks = mutableMapOf(wifi to capabilities())
    private val first = ProxyProfile(id = 1, groupId = 1, name = "first", protocolType = 1, beanBlob = byteArrayOf(1))
    private val second = first.copy(id = 2, beanBlob = byteArrayOf(2))
    private val tracker by lazy { SingboxPhysicalNetworkTracker(manager) }
    private val memory by lazy { SingboxCandidateMemory({ 0L }, tracker::snapshot) }

    init {
        every { manager.registerNetworkCallback(capture(requests), capture(callbacks)) } returns Unit
        every { manager.allNetworks } answers { networks.keys.toTypedArray() }
        every { manager.getNetworkCapabilities(any()) } answers { networks[firstArg<Network>()] }
    }

    @Test
    fun providedCandidateMemoryUsesPhysicalNetworkChangesToInvalidateAnEarlierWinner() {
        val context = mockk<Context>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
        val provided = SingboxModule.provideSingboxCandidateMemory(context)
        val session = provided.begin(false)
        val observation = requireNotNull(provided.startProbe(session, second))
        provided.success(observation, false, second)
        provided.cancel(session)
        assertEquals(listOf(second), provided.prioritize(listOf(first, second), 1, false))
        assertEquals(1, requests.size)

        networks.remove(wifi)
        callback.onLost(wifi)
        networks[mobile] = capabilities()
        callback.onAvailable(mobile)
        callback.onCapabilitiesChanged(mobile, networks.getValue(mobile))
        assertEquals(listOf(first), provided.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun providedCandidateMemoryWithoutConnectivityServiceKeepsTheOrdinaryCandidateOrder() {
        val context = mockk<Context>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns null
        val provided = SingboxModule.provideSingboxCandidateMemory(context)
        val session = provided.begin(false)

        assertNull(provided.startProbe(session, second))
        provided.cancel(session)
        assertEquals(listOf(first), provided.prioritize(listOf(first, second), 1, false))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun repeatedAvailabilityAndUnrelatedCapabilityChangesPreserveTheWinner() {
        val initial = tracker.snapshot()
        assertEquals(wifi, initial.network)
        finishProbeAfter {
            callback.onAvailable(wifi)
            callback.onCapabilitiesChanged(wifi, capabilities())
        }
        val changed = capabilities()
        shadowOf(changed).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        networks[wifi] = changed
        callback.onCapabilitiesChanged(wifi, changed)
        callback.onCapabilitiesChanged(wifi, changed)

        assertEquals(initial, tracker.snapshot())
        assertEquals(second, preferred())
        assertTrue(requests.single().hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        assertTrue(requests.single().hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
    }

    @Test
    fun losingAndRegainingValidationBetweenSnapshotsInvalidatesTheWinner() {
        finishProbeAfter {}
        assertEquals(second, preferred())
        callback.onCapabilitiesChanged(wifi, capabilities(validated = false))
        callback.onCapabilitiesChanged(wifi, capabilities())

        assertEquals(wifi, tracker.snapshot().network)
        assertEquals(first, preferred())
    }

    @Test
    fun returningToTheOriginalNetworkCannotCreditAnOldProbe() {
        finishProbeAfter {
            callback.onLost(wifi)
            callback.onAvailable(mobile)
            callback.onCapabilitiesChanged(mobile, capabilities())
            callback.onLost(mobile)
            callback.onAvailable(wifi)
            callback.onCapabilitiesChanged(wifi, capabilities())
        }

        assertEquals(wifi, tracker.snapshot().network)
        assertEquals(first, preferred())
    }

    @Test
    fun aNetworkMarkedValidWithoutInternetDoesNotInvalidateThePhysicalWinner() {
        finishProbeAfter {}
        val firstNetwork = tracker.snapshot()
        assertEquals(wifi, firstNetwork.network)
        assertEquals(second, preferred())

        // Android can mark a local network validated when Internet probing is not required.
        val localOnly = capabilities()
        shadowOf(localOnly).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        assertTrue(localOnly.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        networks[mobile] = localOnly
        assertEquals(firstNetwork, tracker.snapshot())
        assertEquals(second, preferred())

        val eligible = capabilities()
        networks[mobile] = eligible
        callback.onAvailable(mobile)
        callback.onCapabilitiesChanged(mobile, eligible)
        val twoNetworks = tracker.snapshot()
        assertNull(twoNetworks.network)
        assertTrue(twoNetworks.generation > firstNetwork.generation)
        assertEquals(first, preferred())
    }

    @Test
    fun anAmbiguousSnapshotBreaksContinuityEvenBeforeCallbacksArrive() {
        finishProbeAfter {
            networks[mobile] = capabilities()
            assertNull(tracker.snapshot().network)
            networks.remove(mobile)
        }
        assertEquals(first, preferred())
    }

    @Test
    fun failedObservationCannotRestoreAnEarlierSuccess() {
        finishProbeAfter {}
        every { manager.allNetworks } throws SecurityException("unavailable")
        assertNull(tracker.snapshot().network)
        every { manager.allNetworks } returns arrayOf(wifi)

        assertEquals(first, preferred())
    }

    @Test
    fun incompleteCapabilitiesCannotMakeAnotherNetworkLookUnique() {
        finishProbeAfter {
            networks[mobile] = capabilities()
            every { manager.getNetworkCapabilities(mobile) } returns null
            assertNull(tracker.snapshot().network)
            networks.remove(mobile)
        }
        assertEquals(first, preferred())
    }

    @Test
    fun refusedCallbackRegistrationDisablesMemoryWithoutPolling() {
        every {
            manager.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
        } throws SecurityException("denied")

        assertNull(tracker.snapshot().network)
        assertNull(tracker.snapshot().network)
        verify(exactly = 0) { manager.allNetworks }
        verify(exactly = 1) {
            manager.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
        }
    }

    @Test
    fun aValidatedVpnNeitherCompetesWithNorReplacesThePhysicalNetwork() {
        val initial = tracker.snapshot()
        val vpn = ShadowNetwork.newInstance(3)
        val caps = capabilities(vpn = true)
        networks[vpn] = caps
        callback.onCapabilitiesChanged(vpn, caps)
        assertEquals(initial, tracker.snapshot())

        networks.remove(wifi)
        assertNull(tracker.snapshot().network)
    }

    @Test
    fun aTransitionDuringEnumerationRejectsTheInconsistentSnapshot() {
        val initial = tracker.snapshot()
        every { manager.getNetworkCapabilities(wifi) } answers {
            callback.onLost(wifi)
            networks[wifi]
        }
        val raced = tracker.snapshot()

        assertNull(raced.network)
        assertTrue(raced.generation > initial.generation)
    }

    private fun finishProbeAfter(change: () -> Unit) {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        change()
        memory.success(probe, false, second)
        memory.cancel(session)
    }

    private fun preferred() = memory.prioritize(listOf(first, second), 1, false).single()

    private fun capabilities(validated: Boolean = true, vpn: Boolean = false): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { caps ->
            shadowOf(caps).apply {
                addTransportType(if (vpn) NetworkCapabilities.TRANSPORT_VPN else NetworkCapabilities.TRANSPORT_WIFI)
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                if (!vpn) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (validated) addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }
}
