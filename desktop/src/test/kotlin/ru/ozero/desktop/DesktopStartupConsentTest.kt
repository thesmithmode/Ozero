package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopStartupConsentTest {
    private val observed = DesktopVpnRouteOwner("tun0", "VPN", 5)

    @Test
    fun `a confirmed Linux helper may only take over the exact owner and manager`() {
        val owner = observed.copy(handoverManager = "network-manager")
        val grant = checkNotNull(consent(owner))
        assertTrue(grant.helper)
        assertFalse(grant.karing)
        assertEquals(owner, grant.linuxIdentity)
        assertNull(consent(owner.copy(interfaceIndex = 42)))
        assertNull(consent(owner, before = setOf(observed.copy(interfaceIndex = 42))))
        assertFalse(checkNotNull(consent(owner, identityCapable = false)).helper)
    }

    @Test
    fun `Karing consent does not grant the Linux helper access and expires across registration`() {
        val confirmed = checkNotNull(consent(observed.copy(handoverManager = "karing")))
        assertFalse(confirmed.helper)
        assertNull(confirmed.linuxIdentity)
        assertTrue(confirmed.karing)
        assertEquals(observed, confirmed.expectedRoute)
        val changed = checkNotNull(consent(null, before = emptySet()))
        assertFalse(changed.helper)
        assertFalse(changed.karing)
        assertNull(changed.expectedRoute)
    }

    private fun consent(
        original: DesktopVpnRouteOwner?,
        before: Set<DesktopVpnRouteOwner> = setOf(observed),
        identityCapable: Boolean = true,
    ) = desktopStartupConsent(
        original, setOf(observed), requested = true, allowVerifiedKaring = false,
        registrationRequired = true, before, systemVpn = true, linux = true, identityCapable,
    )
}
