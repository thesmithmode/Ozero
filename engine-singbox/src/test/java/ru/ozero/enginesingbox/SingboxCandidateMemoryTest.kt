package ru.ozero.enginesingbox

import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals

class SingboxCandidateMemoryTest {
    private val first = ProxyProfile(id = 1, groupId = 1, name = "first", beanBlob = byteArrayOf(1), protocolType = 1)
    private val second = first.copy(id = 2, beanBlob = byteArrayOf(2))
    private var network = SingboxNetworkSnapshot("wifi", 1)
    private val memory = SingboxCandidateMemory { network }

    @Test
    fun `history only orders remaining profiles after a successful candidate leaves the catalogue`() {
        val session = memory.begin(false)
        memory.success(requireNotNull(memory.startProbe(session, second)), false, second)
        memory.cancel(session)
        assertEquals(listOf(second), memory.prioritize(listOf(first, second), 1, false))
        assertEquals(listOf(first), memory.prioritize(listOf(first), 1, false))
        assertEquals(emptyList(), memory.prioritize(emptyList(), 1, false))
    }

    @Test
    fun `a full scan retains early failures and the only successful profile beyond slot fifty`() {
        val profiles = (1..SingboxEngine.MAX_AUTO_PROFILE_SCAN).map { first.copy(id = it.toLong()) }
        val winner = profiles[50]
        for ((index, profile) in profiles.withIndex()) {
            val session = memory.begin(false)
            val probe = requireNotNull(memory.startProbe(session, profile))
            if (profile == winner) memory.success(probe, false, profile) else memory.failure(probe, false, profile)
            memory.cancel(session)
            if (index == 306) {
                assertEquals(listOf(winner), memory.prioritize(profiles.take(307), 50, false))
            }
        }
        assertEquals(listOf(winner), memory.prioritize(profiles, 50, false))
    }

    @Test
    fun `confirmed individual success is preferred before the limit`() {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        memory.success(probe, false, second)
        memory.cancel(session)
        assertEquals(listOf(second), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `reading candidates does not cancel an in flight individual probe`() {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
        memory.success(probe, false, second)
        memory.cancel(session)
        assertEquals(listOf(second), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `returning to the same network after a transition rejects an in flight result`() {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        network = SingboxNetworkSnapshot("wifi", 3)
        memory.success(probe, false, second)
        memory.cancel(session)
        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `returning with a recycled network identity does not reuse an old success`() {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        memory.success(probe, false, second)
        memory.cancel(session)
        network = SingboxNetworkSnapshot("wifi", 3)
        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `changed profile is not credited with the old success`() {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        memory.success(probe, false, second.copy(beanBlob = byteArrayOf(3)))
        memory.cancel(session)
        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `removed profile cannot retain success or failure from an in flight probe`() {
        for (successful in listOf(true, false)) {
            if (!successful) {
                val previous = memory.begin(false)
                val known = requireNotNull(memory.startProbe(previous, second))
                memory.success(known, false, second)
                memory.cancel(previous)
            }
            val session = memory.begin(false)
            val probe = requireNotNull(memory.startProbe(session, second))
            if (successful) memory.success(probe, false, null) else memory.failure(probe, false, null)
            memory.cancel(session)
            val expected = if (successful) first else second
            assertEquals(listOf(expected), memory.prioritize(listOf(first, second), 1, false))
        }
    }

    @Test
    fun `ambiguous network cannot prioritize a remembered server`() {
        val session = memory.begin(false)
        val probe = requireNotNull(memory.startProbe(session, second))
        memory.success(probe, false, second)
        memory.cancel(session)
        network = SingboxNetworkSnapshot(null, 2)
        assertEquals(listOf(first), memory.prioritize(listOf(first, second), 1, false))
    }

    @Test
    fun `network change while reading candidates falls back to original order`() {
        var calls = 0
        val changingMemory = SingboxCandidateMemory {
            calls++
            SingboxNetworkSnapshot("wifi", if (calls < 4) 1 else 2)
        }
        val session = changingMemory.begin(false)
        val probe = requireNotNull(changingMemory.startProbe(session, second))
        changingMemory.success(probe, false, second)
        changingMemory.cancel(session)
        assertEquals(listOf(first), changingMemory.prioritize(listOf(first, second), 1, false))
    }
}
