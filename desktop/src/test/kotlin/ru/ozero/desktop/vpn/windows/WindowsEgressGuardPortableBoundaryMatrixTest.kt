package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardPortableBoundaryMatrixTest {
    @Test
    fun `recovery marker requires a filter and replaces only the final filter`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.attachRecoveryMarker(emptyList(), "payload")
        }
        assertEquals("Windows WFP guard needs a filter for recovery metadata", failure.message)
        val first = WindowsWfpConditions.buildUnderlayFlowPermit(7, underlayFlow(), 0x1234)
        val last = first.copy(key = java.util.UUID.randomUUID())
        val marked = WindowsEgressGuard.attachRecoveryMarker(listOf(first, last), "payload")
        assertEquals(first, marked.first())
        assertEquals(
            last.copy(key = marked.last().key, descriptionOverride = marked.last().descriptionOverride),
            marked.last(),
        )
        assertEquals(WindowsEgressGuard.MARKER_FILTER_KEY, marked.last().key.toString())
    }

    @Test
    fun `public guard operations fail closed away from Windows and without an installed lease`() {
        val originalOsName = System.getProperty("os.name")
        assertThrows(WindowsEgressGuardException::class.java) { WindowsEgressGuard.underlayInterfaceIndex() }
        try {
            System.setProperty("os.name", "Plan 9")

            assertThrows(IllegalArgumentException::class.java) {
                WindowsEgressGuard.acquire(
                    tunnelInterfaceIndex = 7,
                    ownedRoutes = emptyList(),
                    bypassEndpoints = listOf(
                        WindowsEgressGuard.BypassEndpoint("8.8.8.8", 12, hardwareInterface = true),
                    ),
                    recoverRoute = {},
                )
            }
            assertThrows(IllegalArgumentException::class.java) { WindowsEgressGuard.recoverOrphanedLease {} }

            assertThrows(WindowsEgressGuardException::class.java) {
                WindowsEgressGuard.permitUnderlayFlow(underlayFlow())
            }
            assertThrows(WindowsEgressGuardException::class.java) {
                WindowsEgressGuard.permitWarpTelegramFlow(
                    WindowsEgressGuard.WarpTelegramFlow(
                        interfaceName = "ozero0",
                        interfaceIndex = 12,
                        localAddress = "192.168.10.20",
                        localPort = 50_001,
                        remoteAddress = "149.154.175.50",
                        remotePort = 443,
                    ),
                )
            }
            assertThrows(WindowsEgressGuardException::class.java) { WindowsEgressGuard.underlayInterfaceIndex() }
            assertThrows(IllegalArgumentException::class.java) {
                WindowsWfpTestSupport.installDifferentialBlockForTest("149.154.175.50")
            }
            assertThrows(IllegalArgumentException::class.java) {
                WindowsWfpTestSupport.permitUnderlayFlowForTest(underlayFlow())
            }
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }

    @Test
    fun `marker filter carries recovery payload and filter marshaler covers empty and populated conditions`() {
        val original = WindowsWfpConditions.buildUnderlayFlowPermit(
            tunnelInterfaceIndex = 7,
            flow = underlayFlow(),
            interfaceLuid = 0x1234,
        )
        val marker = WindowsEgressGuard.attachRecoveryMarker(listOf(original), "recovery-payload").single()
        assertEquals(original.copy(key = marker.key, descriptionOverride = marker.descriptionOverride), marker)
        assertEquals(WindowsEgressGuard.MARKER_FILTER_KEY, marker.key.toString())
        assertTrue(marker.descriptionOverride.orEmpty().startsWith(WindowsEgressGuard.RECOVERY_PREFIX))
        assertTrue(marker.descriptionOverride.orEmpty().endsWith("recovery-payload"))
        assertEquals(0, marker.flags and 0x20)
        assertTrue(marker.conditions.isNotEmpty())

        val emptyStructure = WindowsEgressGuard.filterStructureForTest(
            marker.copy(conditions = emptyList()),
            filterProvider = null,
            filterSubLayer = WindowsWfpNative.Guid.from("11111111-2222-4333-8444-555555555555"),
        ).first
        assertNull(emptyStructure.providerKey)
        assertEquals(0, emptyStructure.numFilterConditions)
        assertNull(emptyStructure.filterCondition)
        assertEquals(marker.flags, emptyStructure.flags)
        assertEquals(marker.key, emptyStructure.filterKey.asUuid())

        val permit = WindowsWfpConditions.buildUnderlayFlowPermit(
            tunnelInterfaceIndex = 7,
            flow = underlayFlow(),
            interfaceLuid = 0x1234,
        )
        val (populatedStructure, retained) = WindowsEgressGuard.filterStructureForTest(permit)
        assertNotNull(populatedStructure.providerKey)
        assertEquals(permit.conditions.size, populatedStructure.numFilterConditions)
        assertNotNull(populatedStructure.filterCondition)
        assertTrue(retained.isNotEmpty())
        permit.conditions.flatMap { it.retained }.forEach { nativeMemory ->
            assertTrue(retained.any { it === nativeMemory })
        }
        assertTrue(retained.any { it === permit.layer })
        assertTrue(retained.any { it is Array<*> && it.size == permit.conditions.size })
        assertEquals(permit.flags, populatedStructure.flags)
        assertFalse(retained.isEmpty())
    }

    private fun underlayFlow() = WindowsEgressGuard.UnderlayFlow(
        interfaceIndex = 12,
        localAddress = "192.168.10.20",
        localPort = 51_234,
        remoteAddress = "149.154.175.50",
        remotePort = 443,
    )
}
