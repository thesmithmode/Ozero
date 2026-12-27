package ru.ozero.app.ui.settings.engines.singbox

import androidx.compose.ui.graphics.Color

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ru.ozero.app.ui.settings.engines.singboxLatencyColor

class SingboxLatencyColorTest {
    @Test
    fun `latency outside the scale clamps to the endpoint colors`() {
        assertEquals(Color(0xFF00A651), singboxLatencyColor(Int.MIN_VALUE))
        assertEquals(Color(0xFF050505), singboxLatencyColor(Int.MAX_VALUE))
    }

    @Test
    fun `latency color moves from green to black as latency grows`() {
        val fast = singboxLatencyColor(50)
        val mid = singboxLatencyColor(750)
        val slow = singboxLatencyColor(1_500)
        val deadSlow = singboxLatencyColor(2_500)

        assertTrue(fast.green > fast.red)
        assertTrue(mid.red > 0.5f && mid.green > 0.5f)
        assertTrue(slow.red > slow.green)
        assertTrue(deadSlow.red < slow.red && deadSlow.green < slow.green)
    }
}
