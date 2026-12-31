package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.createDesktopSingboxAutomaticPlan
import ru.ozero.enginesingbox.RoutedProbeResult

internal class DesktopSingboxCandidateMemoryTest : MainDesktopActionFixture() {
    @Test
    fun `a prepared order cannot restore a removed winner from the cached automatic plan`() = runBlocking {
        val memory = DesktopSingboxCandidateMemory { "A" }
        val group = autoSubscription("first.example", "winner.example")
        val winner = group.profiles.last()
        memory.scan(listOf(group.id to winner), false, { true }) { record ->
            record(mapOf(winner.id to DesktopServerProbeResult(latencyMs = 7)))
            true
        }
        val order = checkNotNull(memory.orderForStart())
        with(desktop) {
            subscriptionGroups = listOf(group)
            assertEquals(2, singboxAutomaticPlan.getOrThrow().candidateCount)
            assertEquals(winner, order(group.profiles.map { group.id to it }, false).first().second)
            subscriptionGroups = listOf(group.copy(profiles = group.profiles.take(1), serverCount = 1))
            for (plan in listOf(singboxAutomaticPlan, singboxAutomaticPlan(order))) {
                val current = plan.getOrThrow()
                assertEquals(1, current.candidateCount)
                assertFalse("winner.example" in current.profile.sourceJson)
            }
        }
    }

    @Test
    fun `evidence refresh keeps fresh results but interface and native route changes invalidate them`() = runBlocking {
        var now = 0L
        var fingerprint = listOf("eth0")
        val memory = DesktopSingboxCandidateMemory(clock = { now }) { "A" }
        val group = autoSubscription("first.example", "second.example")
        val candidates = group.profiles.map { group.id to it }
        suspend fun scan(result: DesktopServerProbeResult) {
            memory.scan(candidates.takeLast(1), false, { true }) { record ->
                record(mapOf(group.profiles.last().id to result))
                true
            }
        }
        val success = DesktopServerProbeResult(latencyMs = 7)
        val pulses = flow {
            emit(false)
            now = 599_000_000_000L
            scan(success)
            now = 600_000_000_000L
            emit(false)
            assertEquals(candidates.reversed(), checkNotNull(memory.orderForStart())(candidates, false))
            fingerprint = listOf("wlan0")
            emit(false)
            assertNull(memory.orderForStart())
            now = 1_199_000_000_000L
            scan(DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT))
            now = 1_200_000_000_000L
            emit(false)
            assertEquals(candidates.take(1), checkNotNull(memory.orderForStart())(candidates, false))
            scan(success)
            assertEquals(candidates.reversed(), checkNotNull(memory.orderForStart())(candidates, false))
            emit(true)
            assertNull(memory.orderForStart())
        }
        var rechecks = 0
        DesktopVpnNetworkChanges.policyChanges(pulses, { now }) { fingerprint }.drop(1).collect { event ->
            memory.onPolicyEvent(event)
            rechecks++
        }
        assertEquals(4, rechecks)
    }

    @Test
    fun `local IO retains priority until a routed timeout confirms failure`() = runBlocking {
        val memory = DesktopSingboxCandidateMemory { "A" }
        val group = autoSubscription("first.example", "second.example")
        val candidates = group.profiles.map { group.id to it }
        suspend fun scan(result: DesktopServerProbeResult) {
            memory.scan(candidates.takeLast(1), false, { true }) { record ->
                record(mapOf(group.profiles.last().id to result))
                true
            }
        }
        scan(DesktopServerProbeResult(latencyMs = 7))
        assertEquals(candidates.reversed(), checkNotNull(memory.orderForStart())(candidates, false))
        scan(DesktopServerProbeResult(reason = RoutedProbeResult.Reason.IO))
        assertEquals(candidates.reversed(), checkNotNull(memory.orderForStart())(candidates, false))
        scan(DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT))
        assertEquals(candidates.take(1), checkNotNull(memory.orderForStart())(candidates, false))
    }

    @Test
    fun `cleanup failure discards partial successes and network events invalidate prepared ordering`() = runBlocking {
        val memory = DesktopSingboxCandidateMemory { "A" }
        val group = autoSubscription("first.example", "second.example")
        val candidates = group.profiles.map { group.id to it }
        val success = mapOf(group.profiles.last().id to DesktopServerProbeResult(latencyMs = 7))
        val failure = runCatching {
            memory.scan(candidates, false, { true }) { record ->
                record(success)
                error("cleanup")
            }
        }
        assertEquals("cleanup", failure.exceptionOrNull()?.message)
        assertNull(memory.orderForStart())
        memory.scan(candidates, false, { true }) { record ->
            record(success)
            true
        }
        val order = checkNotNull(memory.orderForStart())
        assertEquals(candidates.reversed(), order(candidates, false))
        memory.networkChanged()
        assertEquals(candidates, order(candidates, false))
    }

    @Test
    fun `only completed stable routed probes affect eligible URLTest slots at build time`() = runBlocking {
        var now = 0L
        var network: String? = "A"
        val memory = DesktopSingboxCandidateMemory(clock = { now }) {
            assertFalse(SwingUtilities.isEventDispatchThread())
            network
        }
        val first = autoSubscription(*(1..50).map { "node$it.example" }.toTypedArray())
        val last = autoSubscription("late.example", order = 1)
        val profile = last.profiles.single()
        val targets = listOf(last.id to profile)
        suspend fun scan(completed: Boolean = true, current: Boolean = true, during: () -> Unit = {}) {
            memory.scan(targets, false, { current }) { record ->
                record(mapOf(profile.id to DesktopServerProbeResult(latencyMs = 7)))
                during()
                completed
            }
        }
        suspend fun firstHost(ipv6: Boolean = false, groupId: String? = null): String {
            val plan = createDesktopSingboxAutomaticPlan(
                listOf(first, last), emptyList(), ipv6, groupId, order = memory.orderForStart(),
            )
            val outbounds = JSONObject(plan.profile.sourceJson).getJSONArray("outbounds")
            assertEquals("urltest", outbounds.getJSONObject(0).getString("type"))
            return outbounds.getJSONObject(1).getString("server")
        }
        scan(completed = false)
        scan(current = false)
        assertEquals("node1.example", firstHost())
        scan { memory.networkChanged() }
        assertEquals("node1.example", firstHost())
        scan { network = "B" }
        network = "A"
        assertEquals("node1.example", firstHost())
        scan()
        assertEquals("late.example", firstHost())
        with(desktop) {
            subscriptionGroups = listOf(first, last.copy(profiles = listOf(profile.copy(name = "🇩🇪 Germany"))))
            userPreferences = userPreferences.copy(singboxAutoSelect = true, ipv6Enabled = false)
            val attempt = DesktopEngineSwitch.Cancellation("SINGBOX")
            fun server() = JSONObject(resolveConfiguredSingbox(attempt = attempt).getOrThrow().sourceJson)
                .getJSONArray("outbounds").getJSONObject(1).getString("server")
            singboxProbeResults = mapOf(profile.id to DesktopServerProbeResult(latencyMs = 1))
            assertEquals("node1.example", server())
            attempt.singboxCandidateOrder = memory.orderForStart()
            assertEquals("late.example", server())
            userPreferences = userPreferences.copy(singboxExcludedCountriesByGroup = mapOf(last.id to setOf("DE")))
            assertEquals("node1.example", server())
            userPreferences = userPreferences.copy(singboxExcludedCountriesByGroup = emptyMap())
            attempt.singboxCandidateOrder = null
            assertEquals("node1.example", server())
        }
        assertEquals("node1.example", firstHost(ipv6 = true))
        assertEquals("node1.example", firstHost(groupId = first.id))
        network = null
        assertEquals("node1.example", firstHost())
        network = "A"
        val order = memory.orderForStart()
        val replaced = autoSubscription("replaced.example")
        val changed = listOf(first.id to first.profiles.first(), last.id to replaced.profiles.single())
        assertEquals(changed, checkNotNull(order)(changed, false))
        now = 600_000_000_000L
        val candidates = listOf(first.id to first.profiles.first()) + targets
        assertEquals(candidates, checkNotNull(order)(candidates, false))
        memory.scan(candidates, false, { true }) { record ->
            val timeout = DesktopServerProbeResult(reason = RoutedProbeResult.Reason.TIMEOUT)
            record(mapOf(candidates.first().second.id to timeout))
            true
        }
        assertEquals("node2.example", firstHost())
        memory.networkChanged()
        assertEquals("node1.example", firstHost())
    }
}
