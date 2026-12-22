package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopRegistrationHandoverConsentTest {
    private val first = DesktopVpnRouteOwner("tun0", "tun0", 7)
    private val replacement = DesktopVpnRouteOwner("tun0", "tun0", 8)

    @Test
    fun `delayed registration keeps consent only for the same known owner`() {
        val before = setOf(first)
        assertTrue(desktopConsentAfterRegistration(true, true, before, before))
        assertFalse(desktopConsentAfterRegistration(false, true, before, before))
        assertFalse(desktopConsentAfterRegistration(true, true, before, setOf(replacement)))
        assertFalse(desktopConsentAfterRegistration(true, true, before, emptySet()))
        assertFalse(desktopConsentAfterRegistration(true, true, emptySet(), before))
        assertFalse(desktopConsentAfterRegistration(true, true, emptySet(), emptySet()))
        assertFalse(desktopConsentAfterRegistration(true, true, null, before))
        assertFalse(desktopConsentAfterRegistration(true, true, before, null))
        val unknownIndex = setOf(first.copy(interfaceIndex = null))
        assertFalse(desktopConsentAfterRegistration(true, true, unknownIndex, unknownIndex))
        assertTrue(desktopConsentAfterRegistration(true, false, null, null))
        assertFalse(desktopConsentAfterRegistration(false, false, null, null))
    }

    @Test
    fun `successful consent handover does not hide a returning owner`() {
        val old = setOf(first)
        assertEquals(old, desktopTakeoverBaselineAfterStart(old, false))
        val baseline = desktopTakeoverBaselineAfterStart(old, true)
        assertTrue(baseline.isEmpty())
        val detector = DesktopVpnTakeoverDetector(baseline)
        assertNull(detector.observe(old))
        assertEquals(first, detector.observe(old))
    }
}
