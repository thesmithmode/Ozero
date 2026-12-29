package ru.ozero.app.di

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.engineopera.OperaProxyCommand
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpSdkBridge
import ru.ozero.singboxroom.SingboxDatabase
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EngineProviderRecoveryTest {
    @TempDir lateinit var root: File
    private val context = mockk<Context>()

    @Test
    fun warpReadsLiveIpv6PreferenceAndFallsBackOnStorageFailureWithoutRegistration() = runBlocking {
        every { context.dataDir } returns root
        every { context.getSharedPreferences("warp_mirror_ranks", Context.MODE_PRIVATE) } returns mockk()
        val config = WarpConfig(
            privateKey = "test",
            peerPublicKey = "peer",
            peerEndpoint = "192.0.2.1:2408",
            interfaceAddressV4 = "192.0.2.10/32",
            interfaceAddressV6 = "2001:db8::7/128",
            dnsServers = listOf("192.0.2.11", "2001:db8::1"),
        )
        val store = mockk<WarpConfigSlotStore>()
        every { store.activeSlot() } returns flowOf(WarpConfigSlot(name = "local", config = config))
        val settings = mockk<SettingsRepository>()
        every { settings.settings } returns flowOf(SettingsModel(ipv6Enabled = true))
        val bridge = mockk<WarpSdkBridge>(relaxUnitFun = true)
        every { bridge.isStopConfirmed() } returns true
        val ranker = WarpModule.provideMirrorRanker(context)
        val auto = WarpModule.provideWarpAutoConfig(WarpModule.provideWarpHttpClient(), ranker)
        val warp = WarpModule.provideWarpEngineDirect(
            context, auto, store, bridge, settings, WarpModule.provideWarpEndpointProber(),
        )
        assertSame(warp, WarpModule.provideEngineWarp(warp))
        assertIs<StartResult.Success>(warp.start(EngineConfig.Warp))
        assertEquals("2001:db8::7", warp.tunSpec()?.ipv6Address)
        assertEquals(config.dnsServers, warp.tunSpec()?.dnsServers)
        every { settings.settings } returns flow { throw IOException("unavailable") }
        assertEquals("fd00::1", warp.tunSpec()?.ipv6Address)
        assertEquals(listOf("192.0.2.11"), warp.tunSpec()?.dnsServers)
        warp.stop()
        assertTrue(warp.isStoppedForRetry())

        coEvery { bridge.startProxy(any(), any(), any(), any(), any()) } returns WarpSdkBridge.ProxyResult.Success
        assertEquals(StartResult.Success(1081), warp.start(EngineConfig.WarpProxy(1081)))
        coVerify(exactly = 1) { bridge.startProxy(any(), any(), root.absolutePath, 1081, any()) }
        warp.stop()
        assertTrue(warp.isStoppedForRetry())
        assertTrue(WarpModule.provideWarpConfFileImporter().import(" ".byteInputStream()).isFailure)
    }

    @Test
    fun absentOperaBinaryDisablesManualAndProxyModesBeforeInvokingCatalogProcess() = runBlocking {
        every { context.applicationInfo } returns ApplicationInfo().apply { nativeLibraryDir = root.absolutePath }
        every { context.cacheDir } returns root
        val engine = OperaModule.provideOperaEngine(context)
        assertEquals(EngineId.OPERA, engine.id)
        assertNull(engine.buildManualConfig(SettingsModel()))
        assertNull(engine.buildProxyConfig(SettingsModel()))
        val catalog = OperaModule.provideOperaProxyServerCatalog(context)
        val unavailable = assertFailsWith<IllegalStateException> { catalog.list(OperaRegion.EU) }
        assertEquals("Opera binary unavailable", unavailable.message)
        assertFalseDirectoryCreated()
    }

    @Test
    fun operaRequiresAnExecutableFileAndRechecksPermissionsBetweenConfigurationRequests() {
        every { context.applicationInfo } returns ApplicationInfo().apply { nativeLibraryDir = root.absolutePath }
        every { context.cacheDir } returns root
        val engine = OperaModule.provideOperaEngine(context)
        val binary = File(root, OperaProxyCommand.BINARY_NAME)
        assertTrue(binary.createNewFile())
        assertTrue(binary.setExecutable(false, false))

        assertNull(engine.buildManualConfig(SettingsModel()))
        assertTrue(binary.setExecutable(true))

        val manual = assertIs<EngineConfig.Opera>(engine.buildManualConfig(SettingsModel()))
        val proxy = assertIs<EngineConfig.Opera>(engine.buildProxyConfig(SettingsModel()))
        assertEquals(false, manual.proxyMode)
        assertEquals(true, proxy.proxyMode)
    }

    private fun assertFalseDirectoryCreated() {
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun singboxDaosRemainBoundToTheInjectedDatabaseInstance() {
        val db = mockk<SingboxDatabase>()
        every { db.proxyChainDao() } returns mockk()
        every { db.proxyProfileDao() } returns mockk()
        every { db.subscriptionGroupDao() } returns mockk()
        assertSame(db.proxyChainDao(), SingboxModule.provideProxyChainDao(db))
        assertTrue(SingboxModule.provideProxyProfileDao(db) is ProtectedProxyProfileDao)
        assertTrue(SingboxModule.provideSubscriptionGroupDao(db) is ProtectedSubscriptionGroupDao)
    }
}
