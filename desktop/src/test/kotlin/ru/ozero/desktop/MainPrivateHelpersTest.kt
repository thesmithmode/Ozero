package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.vpn.core.DesktopVpnController

class MainPrivateHelpersTest {
    @Test
    fun `traffic session phase maps every controller state`() {
        val cases = mapOf(
            DesktopVpnController.State.ACTIVE_UNVERIFIED to DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.VERIFIED to DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.STOPPING to DesktopTrafficSessionPhase.STOPPING,
            DesktopVpnController.State.STOPPED to DesktopTrafficSessionPhase.STOPPED,
            DesktopVpnController.State.FAILED to DesktopTrafficSessionPhase.FAILED,
            DesktopVpnController.State.STARTING to DesktopTrafficSessionPhase.STARTING,
        )

        cases.forEach { (state, expected) ->
            assertEquals(expected, invokeMainHelper("trafficSessionPhase", state))
        }
    }

    @Test
    fun `MasterDNS helper strips only a single numeric port suffix`() {
        val cases = mapOf(
            "resolver.example:443" to "resolver.example",
            "resolver.example:tls" to "resolver.example:tls",
            "resolver.example:443:extra" to "resolver.example:443:extra",
            "[2001:db8::1]:443" to "[2001:db8::1]:443",
            "resolver.example:" to "resolver.example",
        )

        cases.forEach { (input, expected) ->
            assertEquals(expected, invokeMainHelper("masterDnsResolverHost", input))
        }
    }

    private fun invokeMainHelper(name: String, argument: Any): Any? {
        val owner = Class.forName("ru.ozero.desktop.MainKt")
        val method = owner.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return method.invoke(null, argument)
    }
}
