package ru.ozero.enginesingbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.TuicBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxEngineAutoSelectTest : SingboxEngineSelectionFixture() {

    @Test
    fun `confirmed profile beyond the auto limit is included`() = kotlinx.coroutines.test.runTest {
        val profiles = (1L..51L).map { makeProfile(it, 1L, "server-$it.example", 443) }
        val memory = SingboxCandidateMemory { SingboxNetworkSnapshot("wifi", 1) }
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, profiles.last()))
        memory.success(probe, false, profiles.last())
        memory.cancel(session)
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = fakeDataStore(mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)),
            profileDao = fakeProfileDao(mapOf(1L to profiles)),
            proxyChainDao = fakeProxyChainDao(),
            candidateMemory = memory,
        )

        val config = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
        assertEquals(51L, config.autoSelectProfileIds.first())
        assertEquals(50, config.autoSelectProfileIds.size)

        val retry = memory.begin(false)
        memory.failure(requireNotNull(memory.startProbe(retry, profiles.last())), false, profiles.last())
        memory.cancel(retry)
        val next = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
        assertEquals((1L..50L).toList(), next.autoSelectProfileIds)
    }

    @Test
    fun `automatic selection retries changing runtime inputs but accepts metadata edits`() =
        kotlinx.coroutines.test.runTest {
            val first = makeProfile(1L, 1L, "one.example", 443)
            val second = makeProfile(2L, 1L, "two.example", 443)
            val stable = listOf(first, second)
            val before = listOf(
                listOf(first),
                stable.reversed(),
                listOf(first.copy(protocolType = SingboxEngine.PROTOCOL_TROJAN), second),
                listOf(first, second.copy(beanBlob = makeVlessBlob("old.example"))),
                stable.map { it.copy(name = "Renamed", beanBlob = it.beanBlob.copyOf()) },
            )
            for ((index, initial) in before.withIndex()) {
                var reads = 0
                val dao = object : ProxyProfileDao by fakeProfileDao(emptyMap()) {
                    override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> = flow {
                        emit(if (reads++ == 0) initial else stable)
                    }
                }
                val prefs = mutablePreferencesOf(
                    selectedProfileKey to SingboxEngine.SELECTED_AUTO,
                    dnsServersKey to emptySet<String>(),
                )
                val engine = SingboxEngine(
                    context = mockk(relaxed = true),
                    dataStore = fakeDataStore(prefs),
                    profileDao = dao,
                    proxyChainDao = fakeProxyChainDao(listOf(6L)),
                )
                val config = assertIs<EngineConfig.Singbox>(engine.buildProxyConfigAwaitingStorage(null))
                assertEquals(if (index == before.lastIndex) 2 else 4, reads)
                assertEquals(listOf(1L, 2L), config.autoSelectProfileIds)
                assertTrue(config.autoSelectBeanBlobs[0].contentEquals(first.beanBlob))
                assertTrue(config.autoSelectBeanBlobs[1].contentEquals(second.beanBlob))
                assertTrue(config.proxyMode)
                assertTrue(config.chainProfileIds.isEmpty())
                assertEquals(EngineConfig.Singbox.DEFAULT_DNS_SERVERS, config.dnsServers)
            }
        }

    @Test
    fun `chain reorder retries snapshot and a deleted wrapper retains its new position`() =
        kotlinx.coroutines.test.runTest {
            val selected = makeProfile(1L, 1L, "one.example", 443)
            val wrapper = makeProfile(2L, 1L, "two.example", 443)
            var reads = 0
            val chain = object : ProxyChainDao by fakeProxyChainDao() {
                override suspend fun getAll(): List<ProxyChainStep> {
                    val ids = if (reads++ == 0) listOf(2L, 3L) else listOf(3L, 1L, 2L)
                    return ids.mapIndexed { index, id -> ProxyChainStep(profileId = id, userOrder = index) }
                }
            }
            val engine = SingboxEngine(
                context = mockk(relaxed = true),
                dataStore = fakeDataStore(mutablePreferencesOf(selectedProfileKey to selected.id)),
                profileDao = fakeProfileDao(mapOf(1L to listOf(selected, wrapper))),
                proxyChainDao = chain,
            )
            val config = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
            assertEquals(4, reads)
            assertEquals(listOf(3L, 2L), config.chainProfileIds)
            assertEquals(setOf(3L), config.missingChainProfileIds)
            assertTrue(config.chainBeanBlobs.first().isEmpty())
            assertTrue(config.chainBeanBlobs.last().contentEquals(wrapper.beanBlob))
        }

    @Test
    fun `pinned selection rejects replacement under the same row id before reconciliation`() =
        kotlinx.coroutines.test.runTest {
            val selected = makeProfile(42L, 1L, "original.example.com", 443)
            val prefs = mutablePreferencesOf(
                selectedProfileKey to selected.id,
                beanKey to selected.beanBlob,
                SINGBOX_PINNED_PROFILE_KEY to selected.id,
                SINGBOX_PIN_IDENTITY_KEY to requireNotNull(selected.singboxPinIdentity()),
            )
            val replacement = makeProfile(42L, 1L, "other.example.com", 443)
            val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(replacement)))
            assertNull(engine.buildManualConfigAwaitingStorage(null))
        }

    @Test
    fun `a pin blocks another selection and automatic selection even when preferences disagree`() =
        kotlinx.coroutines.test.runTest {
            val pinned = makeProfile(42L, 1L, "pinned.example", 443)
            val other = makeProfile(43L, 1L, "other.example", 443)
            for (selection in listOf(other.id, SingboxEngine.SELECTED_AUTO)) {
                val prefs = mutablePreferencesOf(
                    selectedProfileKey to selection,
                    SINGBOX_PINNED_PROFILE_KEY to pinned.id,
                    SINGBOX_PIN_IDENTITY_KEY to requireNotNull(pinned.singboxPinIdentity()),
                )
                val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(pinned, other)))
                assertNull(engine.buildManualConfigAwaitingStorage(null))
            }
        }

    @Test
    fun `standalone restored modern profiles use their persisted protocol ids`() = kotlinx.coroutines.test.runTest {
        val tuic = TuicBean().apply { uuid = "12345678-1234-1234-1234-123456789abc" }
        val cases = listOf(
            PersistedProtocol.HYSTERIA2 to Hysteria2Bean(),
            PersistedProtocol.TUIC to tuic,
            PersistedProtocol.ANYTLS to AnyTlsBean(),
        )
        for ((protocol, bean) in cases) {
            bean.serverAddress = "server.example"
            bean.serverPort = 443
            bean.password = "fixture"
            val engine = buildEngine(mutablePreferencesOf(beanKey to KryoSerializer.serialize(bean)))
            val config = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))
            assertEquals(protocol.id, config.protocolType)
            assertNull(config.profileId)
        }
    }

    @Test
    fun `first manual config reads selected profile from storage snapshot`() = kotlinx.coroutines.test.runTest {
        val selected = makeProfile(42L, 1L, "cold.example.com", 443)
        val prefs = mutablePreferencesOf(beanKey to selected.beanBlob, selectedProfileKey to selected.id)
        val dataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                emit(prefs)
            }

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                transform(prefs)
        }
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = dataStore,
            profileDao = fakeProfileDao(mapOf(1L to listOf(selected))),
            proxyChainDao = fakeProxyChainDao(),
        )
        val result = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))

        assertTrue(result.beanBlob.contentEquals(selected.beanBlob))
        assertEquals(selected.protocolType, result.protocolType)
    }

    @Test
    fun `rapid profile and DNS changes build from latest storage snapshot`() = kotlinx.coroutines.test.runTest {
        val first = makeProfile(41L, 1L, "first.example.com", 443)
        val second = makeProfile(42L, 1L, "second.example.com", 443)
        val third = makeProfile(43L, 1L, "third.example.com", 443)
        val dataStore = fakeDataStore(
            mutablePreferencesOf(selectedProfileKey to first.id, dnsServersKey to setOf("1.1.1.1")),
        )
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = dataStore,
            profileDao = fakeProfileDao(mapOf(1L to listOf(first, second, third))),
            proxyChainDao = fakeProxyChainDao(listOf(first.id)),
        )

        dataStore.updateData {
            mutablePreferencesOf(selectedProfileKey to second.id, dnsServersKey to setOf("8.8.8.8"))
        }
        dataStore.updateData {
            mutablePreferencesOf(selectedProfileKey to third.id, dnsServersKey to setOf("9.9.9.9"))
        }
        val result = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))

        assertTrue(result.beanBlob.contentEquals(third.beanBlob))
        assertEquals(listOf("9.9.9.9"), result.dnsServers)
        assertEquals(listOf(first.id), result.chainProfileIds)
    }

    @Test
    fun `manual storage config preserves declared chain beyond auto limit in order`() =
        kotlinx.coroutines.test.runTest {
            val selected = makeProfile(1L, 1L, "selected.example.com", 443)
            val wrappers = (2L..52L).map { id -> makeProfile(id, 1L, "wrapper-$id.example.com", 443) }
            val engine = buildEngine(
                prefs = mutablePreferencesOf(selectedProfileKey to selected.id),
                profilesByGroup = mapOf(1L to listOf(selected) + wrappers),
                chainProfileIds = wrappers.map { it.id },
            )

            val result = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))

            assertEquals(wrappers.map { it.id }, result.chainProfileIds)
            assertEquals(wrappers.size, result.chainBeanBlobs.size)
            assertTrue(result.missingChainProfileIds.isEmpty())
        }

    @Test
    fun `manual storage config retains missing declared chain profile`() = kotlinx.coroutines.test.runTest {
        val selected = makeProfile(1L, 1L, "selected.example.com", 443)
        val present = makeProfile(2L, 1L, "present.example.com", 443)
        val engine = buildEngine(
            prefs = mutablePreferencesOf(selectedProfileKey to selected.id),
            profilesByGroup = mapOf(1L to listOf(selected, present)),
            chainProfileIds = listOf(present.id, 99L),
        )

        val result = assertIs<EngineConfig.Singbox>(engine.buildManualConfigAwaitingStorage(null))

        assertEquals(listOf(present.id, 99L), result.chainProfileIds)
        assertEquals(setOf(99L), result.missingChainProfileIds)
        assertTrue(result.chainBeanBlobs[0].contentEquals(present.beanBlob))
        assertTrue(result.chainBeanBlobs[1].isEmpty())
    }

    @Test
    fun `manual config rejects snapshot mutated on every convergence attempt`() = kotlinx.coroutines.test.runTest {
        val first = makeProfile(1L, 1L, "first.example.com", 443)
        val second = makeProfile(2L, 1L, "second.example.com", 443)
        var readCount = 0
        val dataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences>
                get() = flow {
                    val selectedId = if (readCount++ % 2 == 0) first.id else second.id
                    emit(mutablePreferencesOf(selectedProfileKey to selectedId))
                }

            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(mutablePreferencesOf(selectedProfileKey to first.id))
        }
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = dataStore,
            profileDao = fakeProfileDao(mapOf(1L to listOf(first, second))),
            proxyChainDao = fakeProxyChainDao(),
        )

        val result = engine.buildManualConfigAwaitingStorage(null)

        assertNull(result)
    }

    @Test
    fun `buildManualConfig passes singbox DNS settings`() {
        val selected = makeProfile(42L, 1L, "proxy.example.com", 443)
        val prefs = mutablePreferencesOf(
            beanKey to selected.beanBlob,
            selectedProfileKey to 42L,
            dnsServersKey to setOf("9.9.9.9", "149.112.112.112"),
        )
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(selected)))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(setOf("9.9.9.9", "149.112.112.112"), result.dnsServers.toSet())
    }

    @Test
    fun `tunSpec filters cached IPv6 DNS after IPv6 disabled config build`() = kotlinx.coroutines.test.runTest {
        val selected = makeProfile(42L, 1L, "proxy.example.com", 443)
        val prefs = mutablePreferencesOf(
            beanKey to selected.beanBlob,
            selectedProfileKey to 42L,
            dnsServersKey to setOf("8.8.8.8", "2001:4860:4860::8888"),
        )
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(selected)))
        awaitInit()

        engine.buildManualConfig(SettingsModel(ipv6Enabled = false))
        val disabled = engine.tunSpec()
        engine.buildManualConfig(SettingsModel(ipv6Enabled = true))
        val enabled = engine.tunSpec()

        assertEquals(listOf("172.19.0.2"), disabled.dnsServers)
        assertEquals(setOf("172.19.0.2", "fdfe:dcba:9876::2"), enabled.dnsServers.toSet())
    }

    @Test
    fun `should return null when auto mode active and cache empty`() {
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs)
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNull(result)
    }

    @Test
    fun `should return Singbox config with autoSelectBeanBlobs when auto mode with profiles`() {
        val profiles = listOf(
            makeProfile(1L, 1L, "server1.example.com", 443),
            makeProfile(2L, 1L, "server2.example.com", 444),
        )
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(
            prefs = prefs,
            profilesByGroup = mapOf(1L to profiles),
        )
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(SingboxEngine.PROTOCOL_AUTO_SELECT, result.protocolType)
        assertTrue(result.autoSelectBeanBlobs.isNotEmpty())
        assertEquals(2, result.autoSelectBeanBlobs.size)
    }

    @Test
    fun `should return single-profile config when manual profile selected`() {
        val selected = makeProfile(42L, 1L, "proxy.example.com", 443)
        val prefs = mutablePreferencesOf(beanKey to selected.beanBlob, selectedProfileKey to 42L)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(selected)))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertTrue(result.autoSelectBeanBlobs.isEmpty())
    }

    @Test
    fun `manual profile config includes chain wrapper blobs`() {
        val selected = makeProfile(42L, 1L, "eu.example.com", 443)
        val wrapper = makeProfile(7L, 1L, "ru.example.com", 443)
        val prefs = mutablePreferencesOf(beanKey to selected.beanBlob, selectedProfileKey to selected.id)
        val engine = buildEngine(
            prefs = prefs,
            profilesByGroup = mapOf(1L to listOf(wrapper, selected)),
            chainProfileIds = listOf(wrapper.id, selected.id),
        )
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(1, result.chainBeanBlobs.size)
    }

    @Test
    fun `manual profile config reads chain wrappers before chain cache emits`() {
        val selected = makeProfile(42L, 1L, "eu.example.com", 443)
        val wrapper = makeProfile(7L, 1L, "ru.example.com", 443)
        val prefs = mutablePreferencesOf(beanKey to selected.beanBlob, selectedProfileKey to selected.id)
        val chainDao = object : ProxyChainDao {
            override fun getAllFlow(): Flow<List<ProxyChainStep>> = emptyFlow()
            override suspend fun getAll(): List<ProxyChainStep> = listOf(
                ProxyChainStep(profileId = wrapper.id, userOrder = 0),
                ProxyChainStep(profileId = selected.id, userOrder = 1),
            )
            override fun getEditorStepsFlow(): Nothing = error("No editor")
            override suspend fun deleteUnusedReferences() = Unit
            override suspend fun deleteSteps() = Unit
            override suspend fun deleteStepsByProfileIds(profileIds: Set<Long>) = Unit
            override suspend fun insertAll(steps: List<ProxyChainStep>) = Unit
            override suspend fun replace(profileIds: List<Long>) = Unit
        }
        val engine = SingboxEngine(
            context = mockk(relaxed = true),
            dataStore = fakeDataStore(prefs),
            profileDao = fakeProfileDao(mapOf(1L to listOf(wrapper, selected))),
            proxyChainDao = chainDao,
        )
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(1, result.chainBeanBlobs.size)
        assertTrue(result.chainBeanBlobs.single().contentEquals(wrapper.beanBlob))
    }

    @Test
    fun `manual profile config prefers selected row blob over stale datastore blob`() {
        val selected = makeProfile(42L, 1L, "eu.example.com", 443)
        val stale = makeVlessBlob("stale.example.com", 8443)
        val prefs = mutablePreferencesOf(beanKey to stale, selectedProfileKey to selected.id)
        val engine = buildEngine(
            prefs = prefs,
            profilesByGroup = mapOf(1L to listOf(selected)),
        )
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertTrue(result.beanBlob.contentEquals(selected.beanBlob))
        assertTrue(!result.beanBlob.contentEquals(stale))
    }

    @Test
    fun `manual profile config rejects stale datastore blob when selected row was removed`() {
        val stale = makeVlessBlob("removed.example.com", 8443)
        val prefs = mutablePreferencesOf(beanKey to stale, selectedProfileKey to 42L)
        val engine = buildEngine(prefs = prefs)
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNull(result)
    }

    @Test
    fun `should return null when no blob and no auto mode`() {
        val engine = buildEngine()
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNull(result)
    }
}

abstract class SingboxEngineSelectionFixture {

    protected val beanKey = byteArrayPreferencesKey("singbox_vless_bean")
    protected val selectedProfileKey = longPreferencesKey("singbox_selected_profile_id")
    protected val dnsServersKey = stringSetPreferencesKey("singbox_dns_servers")

    protected fun makeVlessBlob(host: String = "proxy.example.com", port: Int = 443): ByteArray {
        val bean = VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = host
            serverPort = port
            type = "tcp"
            security = "none"
        }
        return KryoSerializer.serialize(bean)
    }

    protected fun makeVmessBlob(): ByteArray = KryoSerializer.serialize(
        VMessBean().apply {
            uuid = "vmess-id"
            serverAddress = "vmess.example.com"
            serverPort = 443
            type = "tcp"
        },
    )

    protected fun makeTrojanBlob(): ByteArray = KryoSerializer.serialize(
        TrojanBean().apply {
            password = "secret"
            serverAddress = "trojan.example.com"
            serverPort = 443
            type = "tcp"
        },
    )

    protected fun makeShadowsocksBlob(): ByteArray = KryoSerializer.serialize(
        ShadowsocksBean().apply {
            method = "aes-128-gcm"
            password = "secret"
            serverAddress = "ss.example.com"
            serverPort = 8388
        },
    )

    protected fun makeProfile(id: Long, groupId: Long, host: String, port: Int): ProxyProfile =
        ProxyProfile(
            id = id,
            groupId = groupId,
            name = "Server $host",
            beanBlob = makeVlessBlob(host, port),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
        )

    protected fun fakeDataStore(prefs: Preferences = mutablePreferencesOf()): DataStore<Preferences> {
        val flow = MutableStateFlow(prefs)
        return object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                val updated = transform(flow.value)
                flow.value = updated
                return updated
            }
        }
    }

    protected fun fakeProfileDao(profilesByGroup: Map<Long, List<ProxyProfile>>): ProxyProfileDao =
        object : ProxyProfileDao {
            private val allProfiles = profilesByGroup.values.flatten()
            override fun getAllFlow(): Flow<List<ProxyProfile>> = MutableStateFlow(allProfiles)
            override fun getAllLimitedFlow(limit: Int): Flow<List<ProxyProfile>> =
                MutableStateFlow(allProfiles.take(limit))
            override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> =
                MutableStateFlow(allProfiles.sortedByAutoPriority().take(limit))
            override fun getByGroupIdFlow(groupId: Long): Flow<List<ProxyProfile>> =
                MutableStateFlow(profilesByGroup[groupId] ?: emptyList())
            override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int): Flow<List<ProxyProfile>> =
                MutableStateFlow((profilesByGroup[groupId] ?: emptyList()).take(limit))
            override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> =
                profilesByGroup[groupId] ?: emptyList()
            override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> =
                profilesByGroup[groupId]?.take(limit) ?: emptyList()
            override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
                profilesByGroup[groupId]?.sortedByAutoPriority()?.take(limit) ?: emptyList()
            override suspend fun getChainMembersForRefresh(groupId: Long) = emptyList<ProxyProfile>()
            override suspend fun getById(id: Long): ProxyProfile? = allProfiles.find { it.id == id }
            override fun getByIdFlow(id: Long): Flow<ProxyProfile?> =
                MutableStateFlow(allProfiles.find { it.id == id })
            override suspend fun insert(profile: ProxyProfile): Long = profile.id
            override suspend fun insertAll(profiles: List<ProxyProfile>) {}
            override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
                profiles.map { it.id.takeIf { id -> id != 0L } ?: 1L }
            override suspend fun deleteByGroupId(groupId: Long) {}
            override suspend fun getIdsByGroupId(groupId: Long): List<Long> =
                profilesByGroup[groupId]?.map { it.id } ?: emptyList()
            override suspend fun deleteByIds(ids: List<Long>) {}
            override suspend fun updateProbeResult(id: Long, latency: Int, probeError: String?, lastProbeAt: Long) {}
            override suspend fun updateProbeResultIfCurrent(
                id: Long,
                protocolType: Int,
                beanBlob: ByteArray,
                latency: Int,
                probeError: String?,
                lastProbeAt: Long,
            ): Int = 0
            override suspend fun countByGroupId(groupId: Long): Int =
                profilesByGroup[groupId]?.size ?: 0
            override suspend fun update(profile: ProxyProfile) {}
            override suspend fun delete(profile: ProxyProfile) {}

            private fun List<ProxyProfile>.sortedByAutoPriority(): List<ProxyProfile> =
                sortedWith(
                    compareBy<ProxyProfile> {
                        when {
                            it.latencyMs >= 0 -> 0
                            it.latencyMs == -1 -> 1
                            else -> 2
                        }
                    }
                        .thenBy { if (it.latencyMs >= 0) it.latencyMs else it.userOrder }
                        .thenBy { it.groupId }
                        .thenBy { it.userOrder }
                        .thenBy { it.id },
                )
        }

    protected fun fakeProxyChainDao(profileIds: List<Long> = emptyList()): ProxyChainDao =
        object : ProxyChainDao {
            private val flow = MutableStateFlow(
                profileIds.mapIndexed { index, id -> ProxyChainStep(profileId = id, userOrder = index) },
            )

            override fun getAllFlow(): Flow<List<ProxyChainStep>> = flow
            override suspend fun getAll(): List<ProxyChainStep> = flow.value
            override fun getEditorStepsFlow(): Nothing = error("No editor")
            override suspend fun deleteUnusedReferences() = Unit
            override suspend fun deleteSteps() {
                flow.value = emptyList()
            }

            override suspend fun deleteStepsByProfileIds(profileIds: Set<Long>) {
                flow.value = flow.value.filterNot { it.profileId in profileIds }
            }

            override suspend fun insertAll(steps: List<ProxyChainStep>) {
                flow.value = steps
            }

            override suspend fun replace(profileIds: List<Long>) {
                flow.value = profileIds.mapIndexed { index, id ->
                    ProxyChainStep(profileId = id, userOrder = index)
                }
            }
        }

    protected fun buildEngine(
        prefs: Preferences = mutablePreferencesOf(),
        profilesByGroup: Map<Long, List<ProxyProfile>> = emptyMap(),
        chainProfileIds: List<Long> = emptyList(),
    ): SingboxEngine = SingboxEngine(
        context = mockk(relaxed = true),
        dataStore = fakeDataStore(prefs),
        profileDao = fakeProfileDao(profilesByGroup),
        proxyChainDao = fakeProxyChainDao(chainProfileIds),
    )

    protected fun awaitInit() = Thread.sleep(300)
}

class SingboxEngineAutoCandidatesTest : SingboxEngineSelectionFixture() {
    @Test
    fun `group auto passes only allowed profiles through the configured upstream`() = kotlinx.coroutines.test.runTest {
        val blocked = makeProfile(1L, 1L, "blocked.example", 443).copy(name = "DE-01")
        val first = makeProfile(2L, 1L, "first.example", 443).copy(name = "FR-01")
        val second = makeProfile(3L, 1L, "second.example", 443).copy(name = "GB-01")
        val other = makeProfile(4L, 2L, "other.example", 443)
        val prefs = mutablePreferencesOf(
            selectedProfileKey to SingboxEngine.SELECTED_AUTO,
            SINGBOX_AUTO_GROUP_KEY to 1L,
            singboxExcludedCountriesKey(1L) to setOf("DE"),
        )
        val engine = buildEngine(prefs, mapOf(1L to listOf(blocked, first, second), 2L to listOf(other)))

        val config = assertIs<EngineConfig.Singbox>(engine.buildProxyConfigAwaitingStorage(null))
        assertEquals(setOf(first.id, second.id), config.autoSelectProfileIds.toSet())
        val json = assertIs<ProxyConfigResult.Success>(
            buildProxyRuntimeConfig(config, 1080, ConfigBuilder.Upstream("127.0.0.1", 1081)),
        ).json
        val root = org.json.JSONObject(json)
        val outbounds = root.getJSONArray("outbounds")
        val entries = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
        val proxies = entries.filter { it.optString("server") in setOf("first.example", "second.example") }
        assertEquals(setOf("first.example", "second.example"), proxies.map { it.getString("server") }.toSet())
        assertTrue(proxies.all { it.optString("detour") == "upstream" })
        val urltest = entries.single { it.optString("type") == "urltest" }
        assertEquals(urltest.getString("tag"), root.getJSONObject("route").getString("final"))
        val members = urltest.getJSONArray("outbounds")
        assertEquals(
            proxies.map { it.getString("tag") }.toSet(),
            (0 until members.length()).map { members.getString(it) }.toSet(),
        )
        assertTrue(entries.none { it.optString("server") in setOf("blocked.example", "other.example") })
        val upstream = entries.single { it.optString("tag") == "upstream" }
        assertEquals("socks", upstream.getString("type"))
        assertEquals("127.0.0.1", upstream.getString("server"))
        assertEquals(1081, upstream.getInt("server_port"))
    }

    @Test
    fun `global auto excludes country only in its group before scan limit`() = kotlinx.coroutines.test.runTest {
        val blocked = (1L..2000L).map { makeProfile(it, 1L, "blocked$it.example", 443).copy(name = "DE-01") }
        val allowed = makeProfile(2001L, 2L, "allowed.example", 443).copy(name = "DE-02")
        val prefs = mutablePreferencesOf(
            selectedProfileKey to SingboxEngine.SELECTED_AUTO,
            singboxExcludedCountriesKey(1L) to setOf("DE"),
        )
        val engine = buildEngine(prefs, mapOf(1L to blocked, 2L to listOf(allowed)))
        val config = assertIs<EngineConfig.Singbox>(engine.buildProxyConfigAwaitingStorage(null))
        assertEquals(listOf(2001L), config.autoSelectProfileIds)
    }

    @Test
    fun `group auto excludes manual profiles before scan limit`() = kotlinx.coroutines.test.runTest {
        val manual = (1L..2000L).map {
            makeProfile(it, 1L, "unused.example", 443).copy(protocolType = PersistedProtocol.LOCAL_PROXY.id)
        }
        val allowed = makeProfile(2001L, 1L, "allowed.example", 443)
        val prefs = mutablePreferencesOf(
            selectedProfileKey to SingboxEngine.SELECTED_AUTO,
            SINGBOX_AUTO_GROUP_KEY to 1L,
        )
        val engine = buildEngine(prefs, mapOf(1L to manual + allowed))
        val config = assertIs<EngineConfig.Singbox>(engine.buildProxyConfigAwaitingStorage(null))
        assertEquals(listOf(allowed.id), config.autoSelectProfileIds)
    }

    @Test
    fun `should aggregate profiles from multiple groups in auto mode`() {
        val profiles1 = listOf(makeProfile(1L, 1L, "s1.example.com", 443))
        val profiles2 = listOf(
            makeProfile(2L, 2L, "s2.example.com", 444),
            makeProfile(3L, 2L, "s3.example.com", 445),
        )
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(
            prefs = prefs,
            profilesByGroup = mapOf(1L to profiles1, 2L to profiles2),
        )
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(3, result.autoSelectBeanBlobs.size)
    }

    @Test
    fun `auto mode passes at most fifty prioritized profiles to engine config`() {
        val profiles = (1L..80L).map { id ->
            makeProfile(id, 1L, "s$id.example.com", 443).copy(
                userOrder = id.toInt(),
                latencyMs = if (id == 70L) 10 else -1,
            )
        }
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to profiles))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(50, result.autoSelectBeanBlobs.size)
        assertEquals(50, result.autoSelectProfileIds.size)
        assertTrue(result.autoSelectBeanBlobs.first().contentEquals(profiles[69].beanBlob))
        assertTrue(result.autoSelectBeanBlobs.any { it.contentEquals(profiles.first().beanBlob) })
    }

    @Test
    fun `auto mode scans no more than configured window and passes fifty profiles`() {
        val profiles = (1L..2_100L).map { id ->
            makeProfile(id, 1L, "s$id.example.com", 443).copy(
                userOrder = id.toInt(),
                latencyMs = if (id == 2_100L) 7 else -1,
            )
        }
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to profiles))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(50, result.autoSelectBeanBlobs.size)
        assertEquals(50, result.autoSelectProfileIds.size)
        assertTrue(result.autoSelectBeanBlobs.first().contentEquals(profiles.last().beanBlob))
    }

    @Test
    fun `auto mode skips unsupported candidates before engine config`() {
        val profiles = listOf(
            makeProfile(1L, 1L, "localhost", 443),
            makeProfile(2L, 1L, "127.0.0.1", 443),
            makeProfile(3L, 1L, "remote.example.com", 443),
        )
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to profiles))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(1, result.autoSelectBeanBlobs.size)
        assertEquals(listOf(3L), result.autoSelectProfileIds)
    }

    @Test
    fun `auto mode skips invalid ports before engine config`() {
        val profiles = listOf(
            makeProfile(1L, 1L, "bad.example.com", 4_449_499),
            makeProfile(2L, 1L, "remote.example.com", 443),
        )
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to profiles))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(1, result.autoSelectBeanBlobs.size)
        assertEquals(listOf(2L), result.autoSelectProfileIds)
    }

    @Test
    fun `auto mode skips oversized blobs before engine config`() {
        val validProfile = makeProfile(1L, 1L, "remote.example.com", 443)
        val oversizedProfile = validProfile.copy(
            id = 2L,
            beanBlob = ByteArray(65 * 1024) { 1 },
            latencyMs = 1,
        )
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(oversizedProfile, validProfile)))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(1, result.autoSelectBeanBlobs.size)
        assertEquals(listOf(validProfile.id), result.autoSelectProfileIds)
    }

    @Test
    fun `auto mode keeps fifty valid candidates after one hundred invalid inputs`() {
        val invalidProfiles = (1L..100L).map { id -> makeProfile(id, 1L, "localhost", 443) }
        val validProfiles = (101L..150L).map { id -> makeProfile(id, 1L, "s$id.example.com", 443) }
        val prefs = mutablePreferencesOf(selectedProfileKey to SingboxEngine.SELECTED_AUTO)
        val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to invalidProfiles + validProfiles))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNotNull(result)
        assertTrue(result is EngineConfig.Singbox)
        assertEquals(validProfiles.map { it.id }, result.autoSelectProfileIds)
        assertEquals(50, result.autoSelectBeanBlobs.size)
        result.autoSelectProfileIds.zip(result.autoSelectBeanBlobs).forEach { (id, blob) ->
            assertTrue(blob.contentEquals(validProfiles.first { it.id == id }.beanBlob))
        }
    }
}

class SingboxEngineManualProtocolTest : SingboxEngineSelectionFixture() {

    @Test
    fun `buildManualConfig maps protocol type from selected bean class`() {
        val cases = listOf(
            makeVlessBlob() to SingboxEngine.PROTOCOL_VLESS,
            makeVmessBlob() to SingboxEngine.PROTOCOL_VMESS,
            makeTrojanBlob() to SingboxEngine.PROTOCOL_TROJAN,
            makeShadowsocksBlob() to SingboxEngine.PROTOCOL_SHADOWSOCKS,
        )

        cases.forEachIndexed { index, (blob, expectedType) ->
            val prefs = mutablePreferencesOf(beanKey to blob, selectedProfileKey to (index + 10L))
            val profile = ProxyProfile(
                id = index + 10L,
                groupId = 1L,
                name = "case-$index",
                beanBlob = blob,
                protocolType = expectedType,
            )
            val engine = buildEngine(prefs = prefs, profilesByGroup = mapOf(1L to listOf(profile)))
            awaitInit()

            val result = engine.buildManualConfig(null)

            assertNotNull(result)
            assertTrue(result is EngineConfig.Singbox)
            assertEquals(expectedType, result.protocolType)
        }
    }

    @Test
    fun `buildManualConfig rejects invalid blob`() {
        val invalid = byteArrayOf(1, 2, 3)
        val prefs = mutablePreferencesOf(beanKey to invalid)
        val engine = buildEngine(prefs = prefs)
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertNull(result)
    }

    @Test
    fun `manual config recovers legacy saved bean when no profile is selected`() {
        val savedBean = makeVlessBlob("legacy.example.com", 9443)
        val engine = buildEngine(prefs = mutablePreferencesOf(beanKey to savedBean))
        awaitInit()

        val result = engine.buildManualConfig(null)

        assertIs<EngineConfig.Singbox>(result)
        assertEquals(SingboxEngine.PROTOCOL_VLESS, result.protocolType)
        assertNull(result.profileId)
        assertTrue(result.beanBlob.contentEquals(savedBean))
    }

    @Test
    fun `buildProxyConfig mirrors manual config with proxy mode enabled`() {
        val blob = makeVlessBlob()
        val prefs = mutablePreferencesOf(beanKey to blob)
        val engine = buildEngine(prefs = prefs)
        awaitInit()

        val result = engine.buildProxyConfig(null)

        assertNotNull(result)
        val singbox = result as EngineConfig.Singbox
        assertTrue(singbox.proxyMode)
        assertTrue(singbox.beanBlob.contentEquals(blob))
    }
}
