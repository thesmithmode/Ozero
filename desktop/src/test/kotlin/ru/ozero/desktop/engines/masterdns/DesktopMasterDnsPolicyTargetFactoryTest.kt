package ru.ozero.desktop.engines.masterdns

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopMasterDnsPolicyTargetFactoryTest {
    @Test
    fun `factory is omitted when MasterDNS is not required`() {
        assertNull(factory(neededEngineIds = setOf("warp")))
    }

    @Test
    fun `factory is omitted when profile lacks startup settings`() {
        assertNull(factory(configToml = ""))
        assertNull(factory(resolvers = emptyList()))
    }

    @Test
    fun `factory declares the configured MasterDNS target`() {
        val targetFactory = factory()

        assertEquals("masterdns", targetFactory?.engineId)
    }

    private fun factory(
        neededEngineIds: Set<String> = setOf("masterdns"),
        configToml: String = "ENCRYPTION_KEY = \"test\"",
        resolvers: List<String> = listOf("1.1.1.1"),
    ) = createMasterDnsPolicyTargetFactory(
        neededEngineIds = neededEngineIds,
        configToml = configToml,
        resolvers = resolvers,
        upstreamHosts = resolvers,
    )
}
