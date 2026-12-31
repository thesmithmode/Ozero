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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubscriptionChainRefreshEdgeCasesTest {
    private val dao = mockk<ProxyProfileDao>()
    private var members = emptyList<ProxyProfile>()
    private var replacement = emptyList<ProxyProfile>()

    init {
        coEvery { dao.getChainMembersForRefresh(1L) } answers { members }
        coEvery { dao.replaceForGroup(1L, any()) } answers { replacement = secondArg() }
    }

    @Test
    fun `only one duplicate incoming profile can reclaim a missing chain id`() = runBlocking {
        members = listOf(profile(42, "First"))
        dao.replaceSubscriptionProfiles(1L, emptyList())
        members = replacement

        dao.replaceSubscriptionProfiles(1L, listOf(profile(0, "One"), profile(0, "Two")))

        assertEquals(listOf(42L, 0L), replacement.map { it.id })
        assertEquals(listOf("One", "Two"), replacement.map { it.name })
        assertEquals(-1, replacement.first().latencyMs)
        assertEquals(null, replacement.first().probeError)
        assertEquals(0L, replacement.first().lastProbeAt)
        assertTrue(replacement.none { it.protocolType == UNAVAILABLE_CHAIN_PROTOCOL })
    }

    @Test
    fun `unreadable incoming profile cannot reclaim a missing chain id`() = runBlocking {
        members = listOf(profile(42, "First"))
        val unreadable = profile(0, "Incoming").copy(beanBlob = byteArrayOf(1, 2, 3))

        dao.replaceSubscriptionProfiles(1L, listOf(unreadable))

        assertEquals(unreadable, replacement.first())
        assertEquals(42L, replacement.last().id)
        assertEquals(UNAVAILABLE_CHAIN_PROTOCOL, replacement.last().protocolType)
        assertTrue(replacement.last().beanBlob.isNotEmpty())
    }

    @Test
    fun `unreadable chain member retains its reference when an incoming profile reuses its id`() = runBlocking {
        members = listOf(profile(42, "First").copy(beanBlob = byteArrayOf(1, 2, 3)))

        dao.replaceSubscriptionProfiles(1L, listOf(profile(42, "Incoming")))

        assertEquals(0L, replacement.first().id)
        assertEquals(-1, replacement.first().latencyMs)
        val missing = replacement.last()
        assertEquals(42L, missing.id)
        assertEquals(UNAVAILABLE_CHAIN_PROTOCOL, missing.protocolType)
        assertTrue(missing.beanBlob.isEmpty())

        members = listOf(missing)
        dao.replaceSubscriptionProfiles(1L, emptyList())
        assertEquals(listOf(missing), replacement)
    }

    @Test
    fun `retained chain member cannot claim another missing member's identity`() = runBlocking {
        val retained = profile(42, "Retained")
        members = listOf(retained, profile(43, "Missing"))

        dao.replaceSubscriptionProfiles(1L, listOf(retained))

        assertEquals(retained, replacement.first())
        assertEquals(43L, replacement.last().id)
        assertEquals(UNAVAILABLE_CHAIN_PROTOCOL, replacement.last().protocolType)
    }

    @Test
    fun `label containing a configuration field is removed even when its format is valid`() = runBlocking {
        members = listOf(profile(42, "Node", address = "node"), profile(43, "Москва"))

        dao.replaceSubscriptionProfiles(1L, emptyList())

        assertEquals("", replacement.single { it.id == 42L }.name)
        assertEquals("Москва", replacement.single { it.id == 43L }.name)
    }

    @Test
    fun `invalid endpoint fields and malformed labels are not displayed on unavailable steps`() = runBlocking {
        members = listOf(
            profile(42, "https://example.invalid"),
            profile(43, "Invalid port", port = 65_536),
            profile(44, "Missing host", address = ""),
        )

        dao.replaceSubscriptionProfiles(1L, emptyList())

        assertEquals(listOf(42L, 43L, 44L), replacement.map { it.id })
        assertTrue(replacement.all { it.name.isEmpty() && it.protocolType == UNAVAILABLE_CHAIN_PROTOCOL })
    }

    @Test
    fun `a previously unreadable placeholder never supplies an identity`() {
        val placeholder = profile(42, "Node").copy(
            protocolType = UNAVAILABLE_CHAIN_PROTOCOL,
            beanBlob = byteArrayOf(),
        )

        assertEquals(null, placeholder.chainIdentity())
    }

    private fun profile(
        id: Long,
        name: String,
        address: String = "node.example",
        port: Int = 443,
    ): ProxyProfile {
        val bean = VLESSBean().apply {
            this.name = name
            serverAddress = address
            serverPort = port
            uuid = "aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa"
            type = "tcp"
            initializeDefaultValues()
        }
        return ProxyProfile(
            id = id, groupId = 1L, name = name, beanBlob = KryoSerializer.serialize(bean),
            protocolType = RawUpdater.PROTOCOL_VLESS, latencyMs = 37, probeError = "old", lastProbeAt = 123,
        )
    }
}
