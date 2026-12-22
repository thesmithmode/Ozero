package ru.ozero.enginescore

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.OperaServerAddress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineInputBoundaryTest {
    @Test
    fun `gfVPN decoding handles missing malformed and valid values`() {
        assertEquals(GfVpnOptions.DEFAULT, GfVpnOptions.decode(null))
        assertEquals(GfVpnOptions.DEFAULT, GfVpnOptions.decode("auto||bad|0||true|true|false"))
        assertEquals(GfVpnOptions.DEFAULT, GfVpnOptions.decode("auto||0|0||true|bad|false"))
        assertFailsWith<IllegalArgumentException> { GfVpnOptions(maxConcurrentAttempts = 11) }
        val normal = GfVpnOptions(simultaneousConnections = 4, maxConcurrentAttempts = 10)
        assertEquals(normal, normal.effective())
        assertFalse(normal.managedConcurrency)
    }

    @Test
    fun `too many tokens are rejected even when followed by whitespace`() {
        val tokens = List(ByeDpiArgs.MAX_TOKENS + 1) { "arg" }.joinToString(" ")
        assertFailsWith<IllegalArgumentException> { ByeDpiArgs.tokens("$tokens ") }
        assertFalse(ByeDpiArgs.validate("$tokens "))
        assertEquals(listOf("one", "two"), ByeDpiArgs.tokens("one  two "))
    }

    @Test
    fun `address parsing rejects a syntactically valid out of range port`() {
        assertNull(OperaServerAddress.parse("proxy.example,1.2.3.4:65536"))
        assertTrue(OperaServerAddress.isValid("proxy.example,1.2.3.4:65535"))
    }

    @Test
    fun `device matching independently accepts each supported hint`() {
        assertTrue(RomCompat.isNubiaRedMagic(manufacturer = "NUBIA", model = "other"))
        assertTrue(RomCompat.isNubiaRedMagic(manufacturer = "ZTE", model = "other"))
        assertTrue(RomCompat.isNubiaRedMagic(manufacturer = "other", model = "REDMAGIC"))
        assertTrue(RomCompat.isNubiaRedMagic(manufacturer = "other", model = "NX7"))
        assertFalse(RomCompat.isNubiaRedMagic(manufacturer = "", model = ""))
    }
}
