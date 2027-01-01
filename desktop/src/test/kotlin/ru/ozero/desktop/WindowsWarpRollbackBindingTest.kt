package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpIniBuilder

class WindowsWarpRollbackBindingTest {
    @Test
    fun `only the complete normalized rollback profile with its exact enrolled identity is admitted`() {
        val plan = WindowsWarpRollbackSmokePlan
        val parsed = WarpConfParser.parse(plan.profile).getOrThrow()
        val config = WarpConfParser.parse(WarpIniBuilder.build(parsed)).getOrThrow()
        val binding = WindowsWarpSmokeIdentity(config.privateKey, config.peerPublicKey).commitment()
        val other = WindowsWarpSmokeIdentity.fresh()
        val tunnel = "ozero123456789"
        assertNotNull(plan.boundPlan(config, tunnel, false, false, binding))
        assertNull(plan.boundPlan(config, tunnel, false, false, null))
        assertNull(plan.boundPlan(config, tunnel, false, false, other.commitment()))
        assertNull(plan.boundPlan(config.copy(privateKey = other.privateKey), tunnel, false, false, binding))
        assertNull(plan.boundPlan(config.copy(peerPublicKey = other.peerPublicKey), tunnel, false, false, binding))
        assertNull(plan.boundPlan(config.copy(dnsServers = listOf("192.0.2.54")), tunnel, false, false, binding))
        assertNull(plan.boundPlan(config.copy(allowedIps = listOf("0.0.0.0/0")), tunnel, false, false, binding))
        assertNull(plan.boundPlan(config, tunnel, true, false, binding))
        assertNull(plan.boundPlan(config, tunnel, false, true, binding))
    }
}
