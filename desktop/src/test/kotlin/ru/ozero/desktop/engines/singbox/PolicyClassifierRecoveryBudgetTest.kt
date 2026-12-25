package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PolicyClassifierRecoveryBudgetTest {
    private fun at(ms: Long) = PolicyTime(ms * 1_000_000L, ms)

    private fun observe(budget: PolicyClassifierRecoveryBudget, from: Long, duration: Long) {
        var elapsed = 0L
        while (elapsed < duration) {
            budget.observeHealthy(at(from + elapsed).nano, true)
            elapsed += 5_000
        }
        budget.observeHealthy(at(from + duration).nano, true)
    }

    private fun exhausted(): PolicyClassifierRecoveryBudget = PolicyClassifierRecoveryBudget().apply {
        for (time in listOf(0L, 2_000L, 7_000L)) {
            assertTrue(claim(at(time)))
            finish(at(time))
        }
    }

    @Test
    fun `three immediate attempts remain bounded with existing backoffs`() {
        val budget = PolicyClassifierRecoveryBudget()
        assertTrue(budget.claim(at(0)))
        assertFalse(budget.claim(at(10_000)))
        budget.finish(at(10_000))
        assertFalse(budget.claim(at(11_999)))
        assertTrue(budget.claim(at(12_000)))
        budget.finish(at(12_000))
        assertFalse(budget.claim(at(16_999)))
        assertTrue(budget.claim(at(17_000)))
        budget.finish(at(17_000))
        assertFalse(budget.claim(at(36_000)))
    }

    @Test
    fun `a distinct verified episode rearms even the exhausted budget`() {
        val before = exhausted()
        observe(before, 20_000, 59_999)
        assertFalse(before.claim(at(79_999)))

        val ready = exhausted()
        observe(ready, 20_000, 60_000)
        assertTrue(ready.claim(at(80_000)))
        ready.finish(at(80_000))
        assertFalse(ready.claim(at(80_001)))
    }

    @Test
    fun `separate stable recoveries never accumulate a lifetime cap`() {
        val budget = PolicyClassifierRecoveryBudget()
        repeat(4) { index ->
            val start = index * 65_000L
            assertTrue(budget.claim(at(start)))
            budget.finish(at(start))
            observe(budget, start + 1_000, 60_000)
        }
    }

    @Test
    fun `network proof loss and discontinuous monitoring cannot rearm the budget`() {
        val network = exhausted()
        observe(network, 20_000, 40_000)
        network.invalidateHealth()
        observe(network, 61_000, 50_000)
        assertFalse(network.claim(at(111_000)))

        val failedProof = exhausted()
        observe(failedProof, 20_000, 40_000)
        failedProof.observeHealthy(at(60_001).nano, false)
        observe(failedProof, 61_000, 50_000)
        assertFalse(failedProof.claim(at(111_000)))

        val suspended = exhausted()
        suspended.observeHealthy(at(20_000).nano, true)
        suspended.observeHealthy(at(80_000).nano, true)
        assertFalse(suspended.claim(PolicyTime(at(80_000).nano, Long.MAX_VALUE / 2)))
        observe(suspended, 81_000, 60_000)
        assertTrue(suspended.claim(at(141_000)))
    }

    @Test
    fun `pending recovery and explicit reset keep ownership and health state distinct`() {
        val budget = PolicyClassifierRecoveryBudget()
        assertTrue(budget.claim(at(0)))
        observe(budget, 1_000, 60_000)
        assertFalse(budget.claim(at(61_000)))
        budget.finish(at(61_000))
        assertFalse(budget.claim(at(61_001)))
        budget.reset()
        assertFalse(budget.inFlight)
        assertTrue(budget.claim(at(61_001)))
    }
}
