package ru.ozero.desktop.engines.urnetwork

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UrnetworkDesktopProfileContractTest {
    @Test
    fun `empty and whitespace location values normalize to no location`() {
        assertNull(UrnetworkDesktopLocation.EMPTY.normalizedOrNull())
        assertNull(UrnetworkDesktopLocation(" ", "\t", "  ").normalizedOrNull())
    }

    @Test
    fun `country codes normalize to uppercase while region and city are trimmed`() {
        assertEquals(
            UrnetworkDesktopLocation("US", "California", "San Francisco"),
            UrnetworkDesktopLocation(" us ", " California ", " San Francisco ").normalizedOrNull(),
        )
    }

    @Test
    fun `invalid country code is omitted while meaningful region and city remain`() {
        assertEquals(
            UrnetworkDesktopLocation(null, "Ontario", "Toronto"),
            UrnetworkDesktopLocation("USA", " Ontario ", " Toronto ").normalizedOrNull(),
        )
        assertEquals(
            UrnetworkDesktopLocation(null, null, "Paris"),
            UrnetworkDesktopLocation("1!", "", "Paris").normalizedOrNull(),
        )
    }

    @Test
    fun `location summary omits empty trailing components`() {
        assertEquals("??", UrnetworkDesktopLocation.EMPTY.summary())
        assertEquals("CA", UrnetworkDesktopLocation("CA").summary())
        assertEquals("CA/Quebec", UrnetworkDesktopLocation("CA", "Quebec").summary())
        assertEquals("CA/Quebec/Montreal", UrnetworkDesktopLocation("CA", "Quebec", "Montreal").summary())
    }
}
