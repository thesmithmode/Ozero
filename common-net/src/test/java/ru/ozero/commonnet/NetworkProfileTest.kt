package ru.ozero.commonnet

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class NetworkProfileTest {

    @Test
    fun `NONE has stable id transport and null label`() {
        assertEquals("none", NetworkProfile.NONE_ID)
        assertEquals("none", NetworkProfile.NONE.id)
        assertEquals(NetworkProfile.Transport.NONE, NetworkProfile.NONE.transport)
        assertNull(NetworkProfile.NONE.label)
        assertEquals(NetworkProfile("none", NetworkProfile.Transport.NONE), NetworkProfile.NONE)
    }

    @Test
    fun `every transport preserves all fields through construction copy and components`() {
        NetworkProfile.Transport.entries.forEachIndexed { index, transport ->
            val id = "network-$index"
            val label = "Label $index"
            val profile = NetworkProfile(id, transport, label)
            val equivalent = NetworkProfile(id, transport, label)

            assertEquals(equivalent, profile, "transport=$transport")
            assertEquals(equivalent.hashCode(), profile.hashCode(), "transport=$transport")
            assertEquals(id, profile.component1(), "transport=$transport")
            assertEquals(transport, profile.component2(), "transport=$transport")
            assertEquals(label, profile.component3(), "transport=$transport")
            assertEquals(profile, profile.copy(), "transport=$transport")
            assertEquals(NetworkProfile(id, transport, null), profile.copy(label = null))
        }
    }

    @Test
    fun `equality detects changes to each field`() {
        val base = NetworkProfile("id", NetworkProfile.Transport.WIFI, "Home")
        assertNotEquals(base, base.copy(id = "other"))
        assertNotEquals(base, base.copy(transport = NetworkProfile.Transport.MOBILE))
        assertNotEquals(base, base.copy(label = "Work"))
        val nullValue: Any? = null
        assertFalse(base.equals(nullValue))
        assertFalse(base.equals("id"))
    }

    @Test
    fun `empty id and label and null label remain distinct supported values`() {
        val empty = NetworkProfile("", NetworkProfile.Transport.OTHER, "")
        val nullLabel = NetworkProfile("", NetworkProfile.Transport.OTHER)

        assertEquals("", empty.id)
        assertEquals("", empty.label)
        assertNull(nullLabel.label)
        assertNotEquals(empty, nullLabel)
        assertEquals(empty, empty.copy(id = "", label = ""))
    }

    @Test
    fun `transport enum exposes all expected values`() {
        assertEquals(
            listOf("WIFI", "MOBILE", "ETHERNET", "VPN", "OTHER", "NONE"),
            NetworkProfile.Transport.entries.map { it.name },
        )
    }
}
