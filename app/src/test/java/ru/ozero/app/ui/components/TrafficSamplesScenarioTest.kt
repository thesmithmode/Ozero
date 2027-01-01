package ru.ozero.app.ui.components

import org.junit.Test
import kotlin.test.assertEquals

class TrafficSamplesScenarioTest {
    private data class Sample(val time: Long, val rx: Float, val tx: Float)

    private fun buckets(samples: List<Sample>, window: Long = 40L, count: Int = 4) =
        bucketizeTrafficSamples(samples, window, count, Sample::time, Sample::rx, Sample::tx)

    @Test
    fun oldSamplesAreExcludedAndSamplesInTheSameBucketAreAveraged() {
        val samples = listOf(
            Sample(0, 100f, 100f), Sample(11, 2f, 4f), Sample(19, 4f, 8f),
            Sample(31, 8f, 12f), Sample(40, 10f, 14f),
        )
        assertEquals(listOf(3f to 6f, 0f to 0f, 8f to 12f, 10f to 14f), buckets(samples))
        assertEquals(List(4) { 0f to 0f }, buckets(emptyList()))
        assertEquals(emptyList(), buckets(samples, count = 0))
        assertEquals(emptyList(), buckets(samples, window = 3L))
    }
}
