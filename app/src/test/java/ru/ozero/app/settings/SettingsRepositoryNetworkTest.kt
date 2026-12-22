package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.File
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsRepositoryNetworkTest {
    @TempDir
    lateinit var tmpDir: File

    private lateinit var scope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var repository: SettingsRepository

    @BeforeEach
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tmpDir, "settings.preferences_pb") },
        )
        repository = SettingsRepositoryImpl(
            dataStore,
            object : AutoStartGateway {
                override fun setAutoStart(enabled: Boolean) = Unit
            },
        )
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `customDnsServers default empty list`() = runTest {
        assertTrue(repository.settings.first().customDnsServers.isEmpty())
    }

    @Test
    fun `setCustomDnsServers persists list`() = runTest {
        repository.setCustomDnsServers(listOf("8.8.8.8", "1.1.1.1"))
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), repository.settings.first().customDnsServers)
    }

    @Test
    fun `setCustomDnsServers empty list очищает`() = runTest {
        repository.setCustomDnsServers(listOf("8.8.8.8"))
        repository.setCustomDnsServers(emptyList())
        assertTrue(repository.settings.first().customDnsServers.isEmpty())
    }

    @Test
    fun `setCustomDnsServers trims и фильтрует blank entries`() = runTest {
        repository.setCustomDnsServers(listOf("  8.8.8.8  ", "", "   ", "1.1.1.1"))
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), repository.settings.first().customDnsServers)
    }

    @Test
    fun `setCustomDnsServers filters invalid addresses and accepts ipv6`() = runTest {
        repository.setCustomDnsServers(listOf("256.1.1.1", "2001:4860:4860::8888", "bad,entry"))

        assertEquals(listOf("2001:4860:4860::8888"), repository.settings.first().customDnsServers)
    }

    @ParameterizedTest
    @MethodSource("customDnsInputCases")
    fun `custom DNS input matrix trims and validates every entry`(
        input: List<String>,
        expected: String?,
    ) = runTest {
        repository.setCustomDnsServers(input)

        assertEquals(expected, dataStore.data.first()[SettingsKeys.CUSTOM_DNS_SERVERS])
        assertEquals(
            expected?.split(",") ?: SettingsModel.DEFAULT_CUSTOM_DNS_SERVERS,
            repository.settings.first().customDnsServers,
        )
    }

    @ParameterizedTest
    @MethodSource("hostsInputCases")
    fun `hosts input matrix trims and enforces hostname length and characters`(
        input: List<String>,
        expected: String?,
    ) = runTest {
        repository.setHosts(input)

        assertEquals(expected, dataStore.data.first()[SettingsKeys.HOSTS_LIST])
        assertEquals(
            expected?.split(",") ?: SettingsModel.DEFAULT_HOSTS,
            repository.settings.first().hosts,
        )
    }

    @Test
    fun `Opera setter validation leaves prior preferences intact`() = runTest {
        repository.setOperaRegion("AS")
        repository.setOperaSelection("random")
        repository.setOperaServerAddress("edge.example,192.0.2.2:443")

        listOf("eu", "NA", "", " AS ").forEach { invalidRegion ->
            assertFailsWith<IllegalArgumentException> { repository.setOperaRegion(invalidRegion) }
        }
        listOf("Random", "slowest", "", " random ").forEach { invalidSelection ->
            assertFailsWith<IllegalArgumentException> { repository.setOperaSelection(invalidSelection) }
        }
        listOf("", "invalid host", "host,", "example.com,999.0.0.1:443").forEach { invalidAddress ->
            assertFailsWith<IllegalArgumentException> { repository.setOperaServerAddress(invalidAddress) }
        }

        val persisted = repository.settings.first()
        assertEquals("AS", persisted.operaRegion)
        assertEquals("random", persisted.operaSelection)
        assertEquals("edge.example,192.0.2.2:443", persisted.operaServerAddress)
    }

    @Test
    fun `customDnsServers from DataStore validates raw CSV before emitting`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] =
                " 8.8.8.8 , 999.999.999.999 , bad host , 2001:4860:4860::8888 "
        }

        assertEquals(
            listOf("8.8.8.8", "2001:4860:4860::8888"),
            repository.settings.first().customDnsServers,
        )
    }

    @Test
    fun `setCustomDnsServers removes key when all entries invalid`() = runTest {
        repository.setCustomDnsServers(listOf("8.8.8.8"))
        repository.setCustomDnsServers(listOf("256.256.256.256", "bad,entry"))

        assertTrue(repository.settings.first().customDnsServers.isEmpty())
    }

    @Test
    fun `hosts mode and hosts round trip with validation`() = runTest {
        repository.setHostsMode(HostsMode.BLACKLIST)
        repository.setHosts(listOf(" example.com ", "bad host", "127.0.0.1:5353", ""))

        val current = repository.settings.first()
        assertEquals(HostsMode.BLACKLIST, current.hostsMode)
        assertEquals(listOf("example.com", "127.0.0.1:5353"), current.hosts)
    }

    @Test
    fun `hosts from DataStore validates raw CSV before emitting`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.HOSTS_LIST] = " example.com , bad host , 127.0.0.1:5353 , "
        }

        assertEquals(
            listOf("example.com", "127.0.0.1:5353"),
            repository.settings.first().hosts,
        )
    }

    @Test
    fun `unknown hosts mode falls back to default and invalid hosts clear list`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.HOSTS_MODE] = "UNKNOWN"
            prefs[SettingsKeys.HOSTS_LIST] = "one.test, two.test"
        }
        assertEquals(HostsMode.DISABLED, repository.settings.first().hostsMode)

        repository.setHosts(listOf("bad host", "also bad"))
        assertTrue(repository.settings.first().hosts.isEmpty())
    }

    @Test
    fun `urnetwork country code normalizes valid values and clears invalid values`() = runTest {
        repository.setUrnetworkCountryCode(" us ")
        assertEquals("US", repository.settings.first().urnetworkCountryCode)

        repository.setUrnetworkCountryCode("usa")
        assertNull(repository.settings.first().urnetworkCountryCode)

        repository.setUrnetworkCountryCode("de")
        repository.setUrnetworkCountryCode(null)
        assertNull(repository.settings.first().urnetworkCountryCode)
    }

    @Test
    fun `urnetwork country code from DataStore is normalized and invalid raw value is ignored`() = runTest {
        dataStore.edit { prefs ->
            prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] = " br "
        }
        assertEquals("BR", repository.settings.first().urnetworkCountryCode)

        dataStore.edit { prefs ->
            prefs[SettingsKeys.URNETWORK_COUNTRY_CODE] = "brazil"
        }
        assertNull(repository.settings.first().urnetworkCountryCode)
    }

    companion object {
        @JvmStatic
        fun customDnsInputCases(): Stream<Arguments> = Stream.of(
            Arguments.of(listOf("  0.0.0.0 ", "255.255.255.255"), "0.0.0.0,255.255.255.255"),
            Arguments.of(listOf(" 2001:db8::1 ", "fe80::abcd"), "2001:db8::1,fe80::abcd"),
            Arguments.of(listOf("1.2.3.4", "256.1.1.1", "1.2.3", "bad:xyz", "a,b", " "), "1.2.3.4"),
            Arguments.of(listOf(" ", "256.256.256.256", "garbage"), null),
            Arguments.of(emptyList<String>(), null),
        )

        @JvmStatic
        fun hostsInputCases(): Stream<Arguments> = Stream.of(
            Arguments.of(
                listOf(" vpn.example ", "node_1:443", "-edge.example-"),
                "vpn.example,node_1:443,-edge.example-",
            ),
            Arguments.of(listOf("a".repeat(253)), "a".repeat(253)),
            Arguments.of(listOf("a".repeat(254), "bad host", "bad/host", " "), null),
            Arguments.of(listOf("good.example", "bad host", "other.example"), "good.example,other.example"),
            Arguments.of(emptyList<String>(), null),
        )
    }
}
