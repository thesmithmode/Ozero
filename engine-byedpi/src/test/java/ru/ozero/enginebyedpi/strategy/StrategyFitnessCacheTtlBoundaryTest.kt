package ru.ozero.enginebyedpi.strategy

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StrategyFitnessCacheTtlBoundaryTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `entry stays valid at the TTL boundary and expires one millisecond later`() {
        var now = 1_000L
        val cache = StrategyFitnessCache(
            file = File(tempDir, "fitness.json"),
            ttlMs = 5L,
            nowMs = { now },
        )
        cache.put("-K -s1", 0.75)

        now += 5L
        assertEquals(0.75, cache.get("-K -s1"))

        now += 1L
        assertNull(cache.get("-K -s1"))
        assertEquals(0, cache.size())
    }
}
