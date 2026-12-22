package ru.ozero.enginescore

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EngineConfigRoutingEqualityTest {
    @Test
    fun `routing and bridge settings participate in singbox identity`() {
        val original = EngineConfig.Singbox(
            beanBlob = byteArrayOf(1, 2),
            protocolType = 3,
            autoSelectBeanBlobs = listOf(byteArrayOf(4)),
            chainBeanBlobs = listOf(byteArrayOf(5)),
            routingConfigJson = """{"version":1}""",
            localSocksBridge = true,
        )
        val same = original.copy(
            beanBlob = byteArrayOf(1, 2),
            autoSelectBeanBlobs = listOf(byteArrayOf(4)),
            chainBeanBlobs = listOf(byteArrayOf(5)),
        )
        assertTrue(original == original)
        assertNotEquals<EngineConfig?>(original, null)
        assertFalse(original.equals(EngineConfig.Warp))
        assertEquals(original, same)
        assertEquals(original.hashCode(), same.hashCode())

        val changed = listOf(
            original.copy(routingConfigJson = null),
            original.copy(routingConfigJson = """{"version":2}"""),
            original.copy(localSocksBridge = false),
            original.copy(autoSelectBeanBlobs = listOf(byteArrayOf(9))),
            original.copy(chainBeanBlobs = listOf(byteArrayOf(9))),
        )
        changed.forEach { assertNotEquals(original, it) }
    }
}
