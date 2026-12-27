package ru.ozero.app.vpn

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SingboxRuntimeFingerprintTest {

    @Test
    fun `manual fingerprint ignores labels but detects credential changes without retaining the password`() {
        fun endpoint(label: String, secret: String) = profile(
            2,
            KryoSerializer.serialize(
                EnterpriseVpnBean().apply {
                    protocol = "ikev2"
                    serverAddress = "192.0.2.1"
                    serverPort = 500
                    serverName = "vpn.example.org"
                    username = "user"
                    password = secret
                    name = label
                },
            ),
        ).copy(protocolType = PersistedProtocol.ENTERPRISE_VPN.id)
        val first = endpoint("work", "private-password").runtimeBeanPayload()
        assertEquals(first, endpoint("work renamed", "private-password").runtimeBeanPayload())
        assertNotEquals(first, endpoint("work", "new-password").runtimeBeanPayload())
        assertEquals(32, first.size)
    }

    @Test
    fun `manual endpoint never participates in automatic restarts`() {
        val enterprise = profile(
            2,
            KryoSerializer.serialize(
                EnterpriseVpnBean().apply {
                    protocol = "ikev2"
                    serverAddress = "192.0.2.1"
                    serverPort = 500
                    serverName = "vpn.example.org"
                    username = "user"
                    password = "password"
                },
            ),
        ).copy(protocolType = PersistedProtocol.ENTERPRISE_VPN.id)
        val ordinary = profile(1, validBlob(1))
        val selected = prefs(selected = SingboxEngine.SELECTED_AUTO)
        val initial = singboxRuntimeFingerprint(selected, listOf(ordinary), emptyList())
        val updated = singboxRuntimeFingerprint(selected, listOf(ordinary, enterprise), emptyList())
        assertEquals(initial, updated)
        assertEquals(
            enterprise.id,
            singboxRuntimeFingerprint(
                prefs(selected = enterprise.id), listOf(enterprise), emptyList(),
            ).selectedProfile?.id,
        )
    }

    @Test
    fun `manual endpoints do not fill the automatic fingerprint scan window`() {
        val selected = androidx.datastore.preferences.core.longPreferencesKey("singbox_selected_profile_id")
        val group = androidx.datastore.preferences.core.longPreferencesKey("singbox_auto_group_id")
        val manual = (1L..2000L).map {
            profile(it, byteArrayOf(1)).copy(groupId = 7, protocolType = PersistedProtocol.LOCAL_PROXY.id)
        }
        val ordinary = profile(2001, validBlob(2001)).copy(groupId = 7)
        val all = manual + ordinary
        for (settings in listOf(
            mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO),
            mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO, group to 7L),
        )) {
            val fingerprint = singboxRuntimeFingerprint(settings, all, emptyList())
            assertEquals(listOf(ordinary.id), fingerprint.autoSelectProfiles.map { it.id })
        }
    }

    @Test
    fun `manual only group does not change automatic fingerprint country policy`() {
        val selected = androidx.datastore.preferences.core.longPreferencesKey("singbox_selected_profile_id")
        val excluded = stringSetPreferencesKey("singbox_auto_excluded_countries_7")
        val settings = mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO, excluded to setOf("DE"))
        val ordinary = profile(1, validBlob(1)).copy(groupId = 8)
        val manual = profile(2, byteArrayOf(1)).copy(groupId = 7, protocolType = PersistedProtocol.LOCAL_PROXY.id)
        assertEquals(
            singboxRuntimeFingerprint(settings, listOf(ordinary), emptyList()),
            singboxRuntimeFingerprint(settings, listOf(ordinary, manual), emptyList()),
        )
    }

    @Test
    fun `automatic group and country policy participate in fingerprint`() {
        val selected = androidx.datastore.preferences.core.longPreferencesKey("singbox_selected_profile_id")
        val group = androidx.datastore.preferences.core.longPreferencesKey("singbox_auto_group_id")
        val excluded = stringSetPreferencesKey("singbox_auto_excluded_countries_7")
        val first = profile(1, validBlob(1), name = "🇩🇪 Germany").copy(groupId = 7)
        val second = profile(2, validBlob(2), name = "🇫🇷 France").copy(groupId = 7)
        val other = profile(3, validBlob(3), name = "🇳🇱 Netherlands").copy(groupId = 8)
        val base = mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO, group to 7L)
        val filtered = mutablePreferencesOf(
            selected to SingboxEngine.SELECTED_AUTO,
            group to 7L,
            excluded to setOf("DE"),
        )
        val before = singboxRuntimeFingerprint(base, listOf(first, second, other), emptyList())
        val after = singboxRuntimeFingerprint(filtered, listOf(first, second, other), emptyList())
        assertEquals(listOf(1L, 2L), before.autoSelectProfiles.map { it.id })
        assertEquals(listOf(2L), after.autoSelectProfiles.map { it.id })
        assertNotEquals(before, after)
    }

    @Test
    fun `global auto fingerprints exclusions per group before the scan limit`() {
        val selected = androidx.datastore.preferences.core.longPreferencesKey("singbox_selected_profile_id")
        val excluded = stringSetPreferencesKey("singbox_auto_excluded_countries_7")
        val blocked = (1L..2000L).map { profile(it, validBlob(it), name = "DE-01").copy(groupId = 7) }
        val allowed = profile(2001, validBlob(2001), name = "DE-02").copy(groupId = 8)
        val all = blocked + allowed
        val before = singboxRuntimeFingerprint(
            mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO),
            all,
            emptyList(),
        )
        val after = singboxRuntimeFingerprint(
            mutablePreferencesOf(selected to SingboxEngine.SELECTED_AUTO, excluded to setOf("DE")),
            all, emptyList(), autoProfiles = blocked,
        )
        assertEquals(listOf(2001L), after.autoSelectProfiles.map { it.id })
        assertNotEquals(before, after)
    }

    @Test
    fun `selected auto fingerprints bounded stable runtime candidate payloads`() {
        val prefs = prefs(selected = SingboxEngine.SELECTED_AUTO)
        val profiles = (1L..80L).map { id ->
            profile(id, validBlob(id)).copy(
                userOrder = id.toInt(),
                latencyMs = if (id == 70L) 10 else -1,
            )
        }

        val fingerprint = singboxRuntimeFingerprint(prefs, profiles, emptyList(), ipv6Enabled = true)

        val expectedIds = (1L..50L).toList()
        assertEquals(
            SingboxRuntimeFingerprint(
                selectedProfileId = SingboxEngine.SELECTED_AUTO,
                selectedProfile = null,
                autoSelectProfiles = expectedIds.map { id -> profile(id, validBlob(id)).toPayload() },
                chainProfiles = emptyList(),
                dnsServers = emptyList(),
                ipv6Enabled = true,
            ),
            fingerprint,
        )
    }

    @Test
    fun `selected profile fingerprints full payload and active chain`() {
        val prefs = prefs(selected = 10L)
        val profiles = listOf(
            profile(10, byteArrayOf(9, 9)),
            profile(20, byteArrayOf(7, 7)),
        )
        val chainSteps = listOf(chainStep(20, 0), chainStep(10, 1))

        assertEquals(
            SingboxRuntimeFingerprint(
                selectedProfileId = 10L,
                selectedProfile = profiles[0].toPayload(),
                autoSelectProfiles = emptyList(),
                chainProfiles = listOf(RuntimeChainPayload(20L, profiles[1].toPayload())),
                dnsServers = emptyList(),
                ipv6Enabled = false,
            ),
            singboxRuntimeFingerprint(prefs, profiles, chainSteps),
        )
    }

    @Test
    fun `selected profile fingerprint remains fail closed when selected row is absent`() {
        val prefs = prefs(selected = 10L, bean = byteArrayOf(5, 5))

        assertEquals(
            SingboxRuntimeFingerprint(10L, null, emptyList(), emptyList(), emptyList(), false),
            singboxRuntimeFingerprint(prefs, listOf(profile(20, byteArrayOf(7, 7))), emptyList()),
        )
    }

    @Test
    fun `selected profile fingerprint resolves selected and chain rows outside supplied window`() = runTest {
        val prefs = prefs(selected = 10L)
        val supplied = listOf(profile(20, byteArrayOf(7, 7)))
        val selected = profile(10, byteArrayOf(9, 9))
        val chained = profile(30, byteArrayOf(3, 3))

        assertEquals(
            SingboxRuntimeFingerprint(
                selectedProfileId = 10L,
                selectedProfile = selected.toPayload(),
                autoSelectProfiles = emptyList(),
                chainProfiles = listOf(RuntimeChainPayload(30L, chained.toPayload())),
                dnsServers = emptyList(),
                ipv6Enabled = false,
            ),
            singboxRuntimeFingerprint(
                prefs = prefs,
                profiles = supplied,
                chainSteps = listOf(chainStep(30, 0)),
                resolveProfileById = { id -> if (id == 10L) selected else chained },
            ),
        )
    }

    @Test
    fun `fingerprint includes sorted dns and ipv6 without UI cache fields`() {
        val prefs = prefs(selected = 10L, dnsServers = setOf("8.8.8.8", "1.1.1.1"))
        val initial = profile(10, byteArrayOf(9, 9), name = "Original", latency = 11)
        val cachedUiChange = initial.copy(name = "Renamed", latencyMs = 999, probeError = "timeout")

        assertEquals(
            singboxRuntimeFingerprint(prefs, listOf(initial), emptyList(), ipv6Enabled = true),
            singboxRuntimeFingerprint(prefs, listOf(cachedUiChange), emptyList(), ipv6Enabled = true),
        )
        assertEquals(
            listOf("1.1.1.1", "8.8.8.8"),
            singboxRuntimeFingerprint(prefs, listOf(initial), emptyList(), ipv6Enabled = true).dnsServers,
        )
    }

    @Test
    fun `fingerprint distinguishes full payloads with equal byte array hash`() {
        val prefs = prefs(selected = 10L)
        val first = profile(10, byteArrayOf(1, 0))
        val second = profile(10, byteArrayOf(0, 31))

        assertEquals(first.beanBlob.contentHashCode(), second.beanBlob.contentHashCode())
        assertNotEquals(
            singboxRuntimeFingerprint(prefs, listOf(first), emptyList()),
            singboxRuntimeFingerprint(prefs, listOf(second), emptyList()),
        )
    }

    @Test
    fun `fingerprint ignores display name stored inside bean payload`() {
        val prefs = prefs(selected = 10L)

        assertEquals(
            singboxRuntimeFingerprint(prefs, listOf(profile(10, validBean("Original"))), emptyList()),
            singboxRuntimeFingerprint(prefs, listOf(profile(10, validBean("Renamed"))), emptyList()),
        )
    }

    @Test
    fun `fingerprint changes when outbound server changes`() {
        val prefs = prefs(selected = 10L)
        val first = validBean("Server")
        val second = KryoSerializer.serialize(
            KryoSerializer.deserialize<VLESSBean>(first).apply {
                serverAddress = "replacement.example.com"
            },
        )

        assertNotEquals(
            singboxRuntimeFingerprint(prefs, listOf(profile(10, first)), emptyList()),
            singboxRuntimeFingerprint(prefs, listOf(profile(10, second)), emptyList()),
        )
    }

    @Test
    fun `legacy bean keeps chain order and resolves each missing row once`() = runTest {
        val known = profile(10, byteArrayOf(1))
        val missing = profile(20, byteArrayOf(2))
        val lookups = mutableListOf<Long>()
        val bean = byteArrayOf(8, 9)

        val fingerprint = singboxRuntimeFingerprint(
            prefs = prefs(bean = bean),
            profiles = listOf(known),
            chainSteps = listOf(chainStep(20, 0), chainStep(10, 1), chainStep(20, 2)),
            resolveProfileById = { id ->
                lookups.add(id)
                missing
            },
        )

        assertEquals(listOf(20L), lookups)
        assertEquals(RuntimeProfilePayload(null, null, bean.toList()), fingerprint?.selectedProfile)
        assertEquals(
            listOf(
                RuntimeChainPayload(20, missing.toPayload()),
                RuntimeChainPayload(10, known.toPayload()),
                RuntimeChainPayload(20, missing.toPayload()),
            ),
            fingerprint?.chainProfiles,
        )
    }

    @Test
    fun `missing selection cannot fall back to legacy bean or resolve itself again as a chain step`() = runTest {
        val lookups = mutableListOf<Long>()

        val fingerprint = singboxRuntimeFingerprint(
            prefs = prefs(selected = 10, bean = byteArrayOf(8)),
            profiles = emptyList(),
            chainSteps = listOf(chainStep(10, 0)),
            resolveProfileById = { id ->
                lookups.add(id)
                null
            },
        )

        assertNull(fingerprint)
        assertEquals(listOf(10L), lookups)
    }

    @Test
    fun `missing pinned selection publishes a fingerprint without replacement`() = runTest {
        val selected = prefs(selected = 10, bean = byteArrayOf(8)).toMutablePreferences().apply {
            this[ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY] = 10L
        }
        val fingerprint = singboxRuntimeFingerprint(
            prefs = selected, profiles = emptyList(), chainSteps = emptyList(), resolveProfileById = { null },
        )
        assertEquals(10L, fingerprint?.selectedProfileId)
        assertNull(fingerprint?.selectedProfile)
    }

    @Test
    fun `missing pinned selection still publishes when a chain member also disappears`() = runTest {
        val selected = prefs(selected = 10, bean = byteArrayOf(8)).toMutablePreferences().apply {
            this[ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY] = 10L
        }
        val fingerprint = singboxRuntimeFingerprint(
            prefs = selected, profiles = emptyList(), chainSteps = listOf(chainStep(20, 0)),
            resolveProfileById = { null },
        )
        assertNotNull(fingerprint)
        assertNull(fingerprint?.selectedProfile)
    }

    @Test
    fun `unresolved chain prevents publishing a partial fingerprint even without a selection`() = runTest {
        val fingerprint = singboxRuntimeFingerprint(
            prefs = prefs(),
            profiles = emptyList(),
            chainSteps = listOf(chainStep(10, 0)),
            resolveProfileById = { null },
        )

        assertNull(fingerprint)
    }

    @Test
    fun `auto selection ignores manual chain and excludes corrupt candidates from separate window`() = runTest {
        val candidate = profile(20, validBlob(20))

        val fingerprint = singboxRuntimeFingerprint(
            prefs = prefs(selected = SingboxEngine.SELECTED_AUTO),
            profiles = listOf(profile(10, validBlob(10))),
            chainSteps = listOf(chainStep(30, 0)),
            autoProfiles = listOf(profile(40, byteArrayOf(1)), candidate),
            resolveProfileById = { error("unexpected profile lookup") },
        )

        assertEquals(listOf(candidate.toPayload()), fingerprint?.autoSelectProfiles)
        assertEquals(emptyList(), fingerprint?.chainProfiles)
    }

    @Test
    fun `supplied selection and chain do not require repository lookups`() = runTest {
        val selected = profile(10, byteArrayOf(1))
        val chained = profile(20, byteArrayOf(2))
        val preferences = prefs(selected = 10)
        val steps = listOf(chainStep(10, 0), chainStep(20, 1))

        val fingerprint = singboxRuntimeFingerprint(
            prefs = preferences,
            profiles = listOf(selected, chained),
            chainSteps = steps,
            resolveProfileById = { error("unexpected profile lookup") },
        )

        assertEquals(
            singboxRuntimeFingerprint(preferences, listOf(selected, chained), steps),
            fingerprint,
        )
        assertEquals(listOf(RuntimeChainPayload(20, chained.toPayload())), fingerprint?.chainProfiles)
    }

    @Test
    fun `legacy selection with supplied chain retains its bean without lookups`() = runTest {
        val chained = profile(20, byteArrayOf(2))
        val bean = byteArrayOf(8, 9)
        val fingerprint = singboxRuntimeFingerprint(
            prefs = prefs(bean = bean),
            profiles = listOf(chained),
            chainSteps = listOf(chainStep(20, 0)),
            resolveProfileById = { error("unexpected profile lookup") },
        )

        assertEquals(RuntimeProfilePayload(null, null, bean.toList()), fingerprint?.selectedProfile)
        assertEquals(listOf(RuntimeChainPayload(20, chained.toPayload())), fingerprint?.chainProfiles)
    }

    private fun prefs(
        selected: Long? = null,
        bean: ByteArray? = null,
        dnsServers: Set<String>? = null,
    ): Preferences {
        val preferences = mutablePreferencesOf()
        if (selected != null) preferences[SingboxProbeService.SELECTED_PROFILE_KEY] = selected
        if (bean != null) preferences[SingboxProbeService.BEAN_KEY] = bean
        if (dnsServers != null) preferences[stringSetPreferencesKey("singbox_dns_servers")] = dnsServers
        return preferences
    }

    private fun profile(
        id: Long,
        blob: ByteArray,
        name: String = "P$id",
        latency: Int = -1,
    ) = ProxyProfile(
        id = id,
        groupId = 1L,
        name = name,
        beanBlob = blob,
        protocolType = 0,
        userOrder = id.toInt(),
        latencyMs = latency,
    )

    private fun ProxyProfile.toPayload() = RuntimeProfilePayload(id, protocolType, runtimeBeanPayload())

    private fun validBlob(id: Long): ByteArray = KryoSerializer.serialize(
        VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-${id.toString().padStart(12, '0')}"
            serverAddress = "s$id.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

    private fun validBean(name: String): ByteArray = KryoSerializer.serialize(
        VLESSBean().apply {
            this.name = name
            uuid = "12345678-1234-1234-1234-123456789012"
            serverAddress = "server.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

    private fun chainStep(profileId: Long, userOrder: Int) = ProxyChainStep(
        id = 0L,
        profileId = profileId,
        userOrder = userOrder,
    )
}
