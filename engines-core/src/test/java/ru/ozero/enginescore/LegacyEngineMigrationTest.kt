package ru.ozero.enginescore

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.LegacyEngineMigration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyEngineMigrationTest {
    @Test
    fun `removed identifier is matched as a whole after trimming`() {
        assertTrue(LegacyEngineMigration.isRemoved("  masterDNS  "))
        assertTrue(LegacyEngineMigration.isRemoved("MASTERDNS"))
        assertFalse(LegacyEngineMigration.isRemoved(null))
        assertFalse(LegacyEngineMigration.isRemoved(""))
        assertFalse(LegacyEngineMigration.isRemoved("MASTERDNS_EXTRA"))
        assertFalse(LegacyEngineMigration.isRemoved("SINGBOX"))
    }

    @Test
    fun `priority migration preserves surviving entries and removes every legacy selection`() {
        assertEquals("WARP, SINGBOX", LegacyEngineMigration.cleanPriority("WARP,masterdns, SINGBOX, MASTERDNS"))
        assertEquals(" WARP ", LegacyEngineMigration.cleanPriority("MASTERDNS, WARP ,masterdns"))
        assertNull(LegacyEngineMigration.cleanPriority("MASTERDNS, masterdns "))
        assertNull(LegacyEngineMigration.cleanPriority("MASTERDNS, "))
    }

    @Test
    fun `unmodified priorities retain their original representation`() {
        for (priority in listOf("", "WARP, SINGBOX", "UNKNOWN,,WARP", "MASTERDNS_EXTRA")) {
            assertEquals(priority, LegacyEngineMigration.cleanPriority(priority))
        }
    }
}
