package ru.ozero.commonnet

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class IpInfoTest {

    @Test
    fun `all fields participate in equality hash copy and components`() {
        val info = IpInfo("203.0.113.7", "Exampleland", "EX", "Example City", 42L)
        val equivalent = IpInfo("203.0.113.7", "Exampleland", "EX", "Example City", 42L)

        assertEquals(equivalent, info)
        assertEquals(equivalent.hashCode(), info.hashCode())
        assertEquals("203.0.113.7", info.component1())
        assertEquals("Exampleland", info.component2())
        assertEquals("EX", info.component3())
        assertEquals("Example City", info.component4())
        assertEquals(42L, info.component5())
        assertEquals(info, info.copy())
    }

    @Test
    fun `equality detects changes to every field`() {
        val base = IpInfo("1.2.3.4", "A", "AA", "Town", 10L)

        assertNotEquals(base, base.copy(ip = "1.2.3.5"))
        assertNotEquals(base, base.copy(country = "B"))
        assertNotEquals(base, base.copy(countryCode = "BB"))
        assertNotEquals(base, base.copy(city = "Other"))
        assertNotEquals(base, base.copy(fetchedAtMs = 11L))
        val nullValue: Any? = null
        assertFalse(base.equals(nullValue))
        assertFalse(base.equals("1.2.3.4"))
    }

    @Test
    fun `nullable fields support null and empty values distinctly`() {
        val allNull = IpInfo("", null, null, null, 0L)
        val emptyFields = IpInfo("", "", "", "", 0L)

        assertEquals("", allNull.ip)
        assertNull(allNull.country)
        assertNull(allNull.countryCode)
        assertNull(allNull.city)
        assertEquals(emptyFields, allNull.copy(country = "", countryCode = "", city = ""))
        assertNotEquals(allNull, emptyFields)
        assertEquals(allNull, allNull.copy(ip = "", fetchedAtMs = 0L))
    }
}
