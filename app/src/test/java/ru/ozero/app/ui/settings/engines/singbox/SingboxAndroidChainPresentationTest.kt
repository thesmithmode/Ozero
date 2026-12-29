package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.singboxChainPresentation
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals

class SingboxAndroidChainPresentationTest {
    @Test
    fun `missing saved step remains visible without profile metadata`() {
        val result = singboxChainPresentation(emptyList<ProxyProfile>(), { it.id }, null, listOf(42L))
            .withEligibleAndroidAdditions()
        assertEquals(listOf(42L), result.chain.map { it.id })
        assertEquals(listOf(null), result.chain.map { it.profile })
        assertEquals(false, result.canReorder)
    }

    @Test
    fun `manual profiles stay in existing chain but are not offered for addition`() {
        fun profile(id: Long, protocol: Int) = ProxyProfile(
            id = id, groupId = 1, name = "profile $id", beanBlob = byteArrayOf(), protocolType = protocol,
        )
        val selected = profile(1, 0)
        val ordinary = profile(2, 0)
        val local = profile(3, PersistedProtocol.LOCAL_PROXY.id)
        val enterprise = profile(4, PersistedProtocol.ENTERPRISE_VPN.id)
        val existing = profile(5, PersistedProtocol.LOCAL_PROXY.id)
        val profiles = listOf(selected, ordinary, local, enterprise, existing)

        val shared = singboxChainPresentation(profiles, { it.id }, selected.id, listOf(existing.id))
        val result = shared.withEligibleAndroidAdditions()

        assertEquals(listOf(ordinary), result.addable)
        assertEquals(listOf(existing), result.chain.map { it.profile })
        assertEquals(shared.canReorder, result.canReorder)
        assertEquals(listOf(selected, ordinary, local, enterprise, existing), profiles)
    }
}
