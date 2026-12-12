package ru.ozero.app.di

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginemasterdns.MasterDnsClientState
import ru.ozero.enginemasterdns.MasterDnsRuntimeConfig
import ru.ozero.enginescore.EngineConfig
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MasterDnsServiceRecoveryTest {
    @TempDir
    lateinit var files: File

    private fun service(info: ApplicationInfo) = MasterDnsModule.provideMasterDnsClientService(
        mockk<Context> {
            every { applicationInfo } returns info
            every { filesDir } returns files
        },
    )

    @Test
    fun retryAfterMissingLibraryDirectoryRewritesPrivateConfigAndReturnsToIdle() = runBlocking {
        val info = ApplicationInfo()
        val client = service(info)
        val runtime = MasterDnsRuntimeConfig(
            configToml = "LISTEN_IP = \"0.0.0.0\"\nLISTEN_PORT = 9",
            resolvers = listOf("192.0.2.1"),
            socksPort = 2080,
        )
        suspend fun expectFailure(config: MasterDnsRuntimeConfig, message: String) {
            assertEquals(MasterDnsClientState.Idle, client.state.value)
            try {
                client.start(config)
                val failure = withTimeout(5_000) { client.state.first { it is MasterDnsClientState.Error } }
                assertEquals(MasterDnsClientState.Error(message), failure)
            } finally {
                client.stop()
            }
            assertEquals(MasterDnsClientState.Idle, client.state.value)
        }

        expectFailure(runtime, "masterdns_native_library_dir_missing")
        info.nativeLibraryDir = files.resolve("empty-native-dir").absolutePath
        expectFailure(runtime.copy(socksPort = 2081, resolvers = emptyList()), "masterdns_binary_missing")

        val lines = files.resolve("masterdns/client_config.toml").readLines()
        assertEquals(
            listOf("LISTEN_IP = \"127.0.0.1\"", "LISTEN_PORT = 2081"),
            lines.filter { it.startsWith("LISTEN_") }
        )
        assertTrue(files.resolve("masterdns/client_resolvers.txt").readText().isEmpty())
    }

    @Test
    fun restoredConfigurationFeedsEngineAfterResolverCacheLoads() = runBlocking {
        val prefs = preferencesOf(
            stringPreferencesKey("masterdns.toml") to "  server = '192.0.2.1'  ",
            stringPreferencesKey("masterdns.resolvers") to "192.0.2.2\n\n 192.0.2.3 ",
        )
        val dataStore = mockk<DataStore<Preferences>> { every { data } returns flowOf(prefs) }
        val store = MasterDnsModule.provideMasterDnsConfigStore(dataStore)
        val cache = MasterDnsModule.provideMasterDnsResolversCache(store)
        val engine = MasterDnsModule.provideMasterDnsEngine(service(ApplicationInfo()), cache)
        withTimeout(5_000) {
            while (!cache.enabledSnapshot() || cache.configTomlSnapshot().isEmpty() || cache.snapshot().isEmpty()) {
                yield()
            }
        }
        val restored = assertIs<EngineConfig.MasterDns>(engine.buildManualConfig(null))
        assertEquals("server = '192.0.2.1'", restored.configToml)
        assertEquals(listOf("192.0.2.2", "192.0.2.3"), restored.resolvers)
    }
}
