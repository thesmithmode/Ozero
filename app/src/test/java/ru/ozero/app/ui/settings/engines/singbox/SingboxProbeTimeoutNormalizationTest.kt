package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SingboxProbeTimeoutNormalizationTest {
    @Test
    fun `timeout uses default and clamps values to supported range`() {
        val unsetTimeout: Int? = null
        assertEquals(
            SingboxProbeService.DEFAULT_PROBE_TIMEOUT_MS,
            unsetTimeout.normalizedSingboxProbeTimeoutMs(),
        )
        assertEquals(
            SingboxProbeService.MIN_PROBE_TIMEOUT_MS,
            (SingboxProbeService.MIN_PROBE_TIMEOUT_MS - 1).normalizedSingboxProbeTimeoutMs(),
        )
        assertEquals(
            4_000,
            4_000.normalizedSingboxProbeTimeoutMs(),
        )
        assertEquals(
            SingboxProbeService.MAX_PROBE_TIMEOUT_MS,
            (SingboxProbeService.MAX_PROBE_TIMEOUT_MS + 1).normalizedSingboxProbeTimeoutMs(),
        )
    }
}
