package ru.ozero.singboxsubscription

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.UNAVAILABLE_CHAIN_PROTOCOL
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubscriptionChainRefreshTest {
    private val dao = mockk<ProxyProfileDao>()
    private var members = emptyList<ProxyProfile>()
    private var replacement = emptyList<ProxyProfile>()

    init {
        coEvery { dao.getChainMembersForRefresh(1L) } answers { members }
        coEvery { dao.replaceForGroup(1L, any()) } answers { replacement = secondArg() }
    }

    @Test
    fun `missing server retains chain reference and returns under its original id`() = runBlocking {
        val original = profile(42, "First")
        members = listOf(original)

        dao.replaceSubscriptionProfiles(1L, emptyList())
        val placeholder = replacement.single()
        assertEquals(42L, placeholder.id)
        assertEquals(UNAVAILABLE_CHAIN_PROTOCOL, placeholder.protocolType)
        assertEquals("First", placeholder.name)
        assertTrue(placeholder.beanBlob.isNotEmpty())

        members = listOf(placeholder)
        dao.replaceSubscriptionProfiles(1L, listOf(profile(0, "Renamed")))
        val restored = replacement.single()
        assertEquals(42L, restored.id)
        assertEquals("Renamed", restored.name)
        assertEquals(RawUpdater.PROTOCOL_VLESS, restored.protocolType)
        assertEquals(-1, restored.latencyMs)
        assertEquals(null, restored.probeError)
        assertEquals(0L, restored.lastProbeAt)
    }

    @Test
    fun `renaming a chain member keeps its id while changing transport preserves a placeholder`() = runBlocking {
        members = listOf(profile(42, "First"))
        val renamed = profile(42, "Renamed")
        dao.replaceSubscriptionProfiles(1L, listOf(renamed))
        assertEquals(listOf(renamed), replacement)

        val changed = profile(42, "Changed", transport = "ws")
        dao.replaceSubscriptionProfiles(1L, listOf(changed))
        assertEquals(2, replacement.size)
        val fresh = replacement.single { it.protocolType == RawUpdater.PROTOCOL_VLESS }
        assertEquals(0L, fresh.id)
        assertEquals(-1, fresh.latencyMs)
        assertEquals(null, fresh.probeError)
        assertEquals(0L, fresh.lastProbeAt)
        assertEquals(42L, replacement.single { it.protocolType == UNAVAILABLE_CHAIN_PROTOCOL }.id)
    }

    @Test
    fun `ambiguous matching placeholders are retained instead of guessing an identity`() = runBlocking {
        members = listOf(profile(42, "First"), profile(43, "Second"))
        dao.replaceSubscriptionProfiles(1L, emptyList())
        val missing = replacement
        assertEquals(setOf(42L, 43L), missing.map { it.id }.toSet())
        assertContentEquals(missing[0].beanBlob, missing[1].beanBlob)

        members = missing
        dao.replaceSubscriptionProfiles(1L, listOf(profile(0, "Returned")))
        assertEquals(setOf(0L, 42L, 43L), replacement.map { it.id }.toSet())
        assertEquals(2, replacement.count { it.protocolType == UNAVAILABLE_CHAIN_PROTOCOL })
    }

    @Test
    fun `corrupt and sensitive missing member labels do not expose profile data`() = runBlocking {
        val corrupt = profile(42, "Bad").copy(beanBlob = byteArrayOf(1, 2, 3))
        val sensitive = profile(43, "node.example")
        members = listOf(corrupt, sensitive)
        dao.replaceSubscriptionProfiles(1L, emptyList())

        val missing = replacement.associateBy { it.id }
        assertEquals("", missing.getValue(42).name)
        assertTrue(missing.getValue(42).beanBlob.isEmpty())
        assertEquals("", missing.getValue(43).name)
        assertEquals(UNAVAILABLE_CHAIN_PROTOCOL, missing.getValue(43).protocolType)
    }

    private fun profile(id: Long, name: String, transport: String = "tcp"): ProxyProfile {
        val bean = VLESSBean().apply {
            this.name = name
            serverAddress = "node.example"
            serverPort = 443
            uuid = "aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa"
            type = transport
            initializeDefaultValues()
        }
        return ProxyProfile(
            id = id, groupId = 1L, name = name, beanBlob = KryoSerializer.serialize(bean),
            protocolType = RawUpdater.PROTOCOL_VLESS, latencyMs = 37, probeError = "old", lastProbeAt = 123,
        )
    }
}
