package ru.ozero.enginemasterdns

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.FileNotFoundException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class MasterDnsInputBoundaryTest {
    @Test
    fun `missing native directory never resolves relative to working directory`() {
        for (dir in listOf(null, " \t")) {
            val failure = assertFailsWith<FileNotFoundException> { MasterDnsClientWrapper(dir).binary }
            assertEquals("masterdns_native_library_dir_missing", failure.message)
        }
    }

    @Test
    fun `IPv6 resolver retains its address on malformed and out of range port`() {
        for (port in listOf("0", "65536", "bad", "")) {
            val preflight = MasterDnsPreflight { listOf(" ", "[2001:db8::1]:$port") }
            assertEquals("2001:db8::1" to 53, preflight.resolveTarget())
        }
    }

    @Test
    fun `payload probe validates both port bounds before dialing`() = runTest {
        for (port in listOf(0, 65536)) {
            val proxyError = assertFailsWith<IllegalArgumentException> {
                MasterDnsSocksPayloadProbe.probe("127.0.0.1", port)
            }
            assertEquals("socksPort out of range: $port", proxyError.message)
            val targetError = assertFailsWith<IllegalArgumentException> {
                MasterDnsSocksPayloadProbe.probe("127.0.0.1", 1080, targetPort = port)
            }
            assertEquals("targetPort out of range: $port", targetError.message)
        }
    }

    @Test
    fun `port scan skips occupied entries through last candidate`() {
        val allocator = object : MasterDnsPortAllocator(18000..18002) {
            override fun isFree(port: Int) = port == 18002
        }
        assertEquals(18002, allocator.allocate(18000))
        val empty = MasterDnsPortAllocator(IntRange.EMPTY)
        assertFailsWith<IllegalStateException> { empty.allocate(18000) }
    }

    @Test
    fun `inline preference updates preserve explicit disable across config changes`() = runTest {
        val preferences = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val store = DataStoreMasterDnsConfigStore(preferences)
        store.setEnabled(false)
        store.setConfigToml("PORT = 53")
        store.setResolvers(listOf(" 192.0.2.1 ", "", "192.0.2.2"))
        store.setServerIp("192.0.2.10")
        store.setServerPort(2222)
        val saved = store.config().first()
        assertEquals(false, saved.enabled)
        assertEquals("PORT = 53", saved.configToml)
        assertEquals(listOf("192.0.2.1", "192.0.2.2"), saved.resolvers)
        assertEquals("192.0.2.10", saved.serverIp)
        assertEquals(2222, saved.serverPort)
    }
}
