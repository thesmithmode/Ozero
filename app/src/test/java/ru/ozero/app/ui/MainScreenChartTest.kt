package ru.ozero.app.ui

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MainScreenChartTest {

    private val vmSource by lazy {
        val f = File(System.getProperty("user.dir") ?: ".", "src/main/java/ru/ozero/app/ui/MainViewModel.kt")
        assertTrue(f.exists(), "MainViewModel.kt не найден: $f")
        f.readText()
    }

    private val screenSource by lazy {
        val f = File(System.getProperty("user.dir") ?: ".", "src/main/java/ru/ozero/app/ui/MainScreen.kt")
        assertTrue(f.exists(), "MainScreen.kt не найден: $f")
        f.readText()
    }

    private val chartUtilsSource by lazy {
        val f = File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/components/ChartUtils.kt",
        )
        assertTrue(f.exists(), "ChartUtils.kt не найден: $f")
        f.readText()
    }

    @Test
    fun `MAX_SPEED_HISTORY_POINTS не меньше 3600 — держит 1ч при 1 тике в секунду`() {
        val regex = Regex("MAX_SPEED_HISTORY_POINTS\\s*=\\s*(\\d[\\d_]*)L?")
        val m = regex.find(vmSource) ?: error("MAX_SPEED_HISTORY_POINTS не найден")
        val value = m.groupValues[1].replace("_", "").toLong()
        assertTrue(value >= 3_600L, "Ожидалось >= 3600, fact=$value")
    }

    @Test
    fun `shared timeframes retain the Android chart windows and bucket sizes`() {
        val periods = ru.ozero.app.ui.components.TrafficTimeframe.entries
        assertEquals(listOf("M1", "M5", "M30", "H1"), periods.map { it.name })
        assertEquals(
            listOf(60 to 60, 300 to 30, 1_800 to 30, 3_600 to 60),
            periods.map { it.seconds to it.buckets },
        )
        assertEquals(
            listOf("chart_tf_1min", "chart_tf_5min", "chart_tf_30min", "chart_tf_1h"),
            periods.map { it.labelKey },
        )
    }

    @Test
    fun `displayHistory использует time-aligned buckets без position-based padding`() {
        val shared = File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/components/HomeTrafficCard.kt",
        ).readText()
        val block = shared.substringAfter("val selected = state.timeframe")
            .substringBefore("TrafficCard(")
        val adapter = File(
            System.getProperty("user.dir") ?: ".", "src/main/java/ru/ozero/app/ui/SpeedSample.kt",
        ).readText()
        val buckets = File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/components/TrafficSamples.kt",
        ).readText()
        val status = File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/components/HomeStatus.kt",
        ).readText()
        assertTrue(screenSource.contains("traffic = homeTrafficModel(stats, speedHistory)"))
        assertTrue(
            screenSource.contains("samples = speedHistory.map { HomeTrafficSample(it.tsMs, it.rxBps, it.txBps) }"),
        )
        assertTrue(status.contains("if (traffic != null) HomeTrafficCard(traffic, compact"))
        assertTrue(shared.contains("rememberHomeTrafficState(model.sessionStartMs, model.elapsedClock)"))
        assertTrue(adapter.contains("bucketizeTrafficSamples("))
        assertTrue(buckets.contains("samples.maxOfOrNull(timestamp)"))
        assertTrue(buckets.contains("Math.floorDiv(timestamp(sample) - firstBucketStart, bucketMs)"))
        assertTrue(
            block.contains("bucketizeTrafficSamples(") &&
                block.contains("model.samples, selected.seconds * 1_000L, selected.buckets") &&
                block.contains("HomeTrafficSample::timestampMs, HomeTrafficSample::rxBps, HomeTrafficSample::txBps"),
            "displayHistory обязан вызывать bucketizeTrafficSamples — time-anchored buckets " +
                "избавляют от деформации формы при сдвиге окна",
        )
        assertTrue(
            !block.contains("List(n - slice.size)"),
            "position-based padding нулями запрещён — bucketizeTimeAligned сам заполняет пустые buckets",
        )
        assertTrue(
            !block.contains(".takeLast("),
            "takeLast по индексу запрещён — bucketizeTimeAligned фильтрует по timestamp",
        )
    }

    @Test
    fun `MainScreen opens expert controls without switching modes`() {
        assertTrue(screenSource.contains("ExpertMainContent("))
        assertTrue(!screenSource.contains("mode_switch"))
        assertTrue(!screenSource.contains("SimpleMainContent"))
    }

    @Test
    fun `LiveTrafficChart проходит через реальные точки без занижения пиков`() {
        val chartBody = File(
            System.getProperty("user.dir") ?: ".",
            "../shared-ui/src/main/kotlin/ru/ozero/app/ui/components/TrafficCard.kt",
        ).readText().substringAfter("private fun LiveTrafficChart")
        assertTrue(
            chartBody.contains("addPolyline"),
            "LiveTrafficChart обязан проводить линию через реальные точки графика",
        )
        assertTrue(
            !chartBody.contains("addSmooth"),
            "LiveTrafficChart не должен использовать сглаживание, которое занижает пики",
        )
    }

    @Test
    fun `addPolyline не использует quadratic bezier`() {
        val polylineBody = chartUtilsSource.substringAfter("fun Path.addPolyline")
        assertTrue(
            !polylineBody.contains("quadraticBezierTo") && !polylineBody.contains("quadraticTo"),
            "addPolyline не должен сглаживать точки и занижать реальные пики",
        )
    }

    @Test
    fun `buckets use latest timestamp and average both directions across gaps`() {
        val samples = listOf(
            SpeedSample(10_000L, 4f, 8f),
            SpeedSample(6_999L, 99f, 99f),
            SpeedSample(8_000L, 2f, 4f),
            SpeedSample(7_000L, 1f, 2f),
            SpeedSample(8_500L, 4f, 8f),
        )
        assertEquals(
            listOf(1f to 2f, 3f to 6f, 0f to 0f, 4f to 8f),
            bucketizeTimeAligned(samples, windowMs = 4_000L, bucketCount = 4),
        )
    }

    @Test
    fun `chartNiceMax содержит 1-2-2_5-5 гранулярные уровни`() {
        assertTrue(chartUtilsSource.contains("2f"), "2x уровень отсутствует")
        assertTrue(chartUtilsSource.contains("2.5f"), "2.5x уровень отсутствует")
        assertTrue(chartUtilsSource.contains("5f"), "5x уровень отсутствует")
        assertTrue(chartUtilsSource.contains("20f"), "20x уровень отсутствует")
        assertTrue(chartUtilsSource.contains("500f"), "500x уровень отсутствует")
    }

    @Test
    fun `chartNiceMax сохраняет sub-megabyte уровни`() {
        val max = ru.ozero.app.ui.components.chartNiceMax(900f * 1_024f)
        assertTrue(max < 1_048_576f, "900KiB/s не должен прыгать на 1MiB ceiling")
    }

    @Test
    fun `chartAxisLabels строит частую круглую шкалу сверху вниз`() {
        val labels = ru.ozero.app.ui.components.chartAxisLabels(25f, 5)
        assertEquals(listOf(25L, 20L, 15L, 10L, 5L, 0L), labels)
        assertEquals(
            listOf(26L, 20L, 15L, 10L, 5L, 0L),
            ru.ozero.app.ui.components.chartAxisLabels(25.5f, 5),
        )
    }

    @Test
    fun `SPEED_SAMPLE_INTERVAL_MS не менее 1000 — граф не обновляется чаще раза в секунду`() {
        val regex = Regex("SPEED_SAMPLE_INTERVAL_MS\\s*=\\s*(\\d[\\d_]*)L?")
        val m = regex.find(vmSource) ?: error("SPEED_SAMPLE_INTERVAL_MS не найден в MainViewModel")
        val value = m.groupValues[1].replace("_", "").toLong()
        assertTrue(value >= 1_000L, "Ожидалось >= 1000, fact=$value")
    }

    @Test
    fun `bucketizeTimeAligned — пустой список возвращает N пустых buckets`() {
        val result = bucketizeTimeAligned(emptyList(), windowMs = 10_000L, bucketCount = 10)
        assertEquals(10, result.size)
        for (i in 0..9) assertEquals(0f to 0f, result[i])
    }

    @Test
    fun `bucketizeTimeAligned — bucketCount=0 возвращает пустой список`() {
        val s = listOf(SpeedSample(1_000L, 1f, 1f))
        assertEquals(emptyList(), bucketizeTimeAligned(s, windowMs = 10_000L, bucketCount = 0))
    }

    @Test
    fun `bucketizeTimeAligned — bucketMs ноль (window меньше bucketCount) возвращает пустой список`() {
        val s = listOf(SpeedSample(1_000L, 1f, 1f))
        assertEquals(emptyList(), bucketizeTimeAligned(s, windowMs = 5L, bucketCount = 10))
    }

    @Test
    fun `bucketizeTimeAligned — все samples в одном bucket дают среднее`() {
        val bucketMs = 10_000L
        val grid = (1_700_000_000_000L / bucketMs) * bucketMs
        val samples = (0..9).map { i -> SpeedSample(grid + i * 1_000L, i.toFloat(), 0f) }
        val result = bucketizeTimeAligned(samples, windowMs = 10_000L, bucketCount = 1)
        assertEquals(1, result.size)
        val expected = (0..9).sumOf { it.toDouble() }.toFloat() / 10
        assertEquals(expected, result[0].first)
    }

    @Test
    fun `bucketizeTimeAligned — 300 секундных samples в 30 buckets по 10s — корректные средние`() {
        val bucketMs = 10_000L
        val grid = (1_700_000_000_000L / bucketMs) * bucketMs
        val samples = (0..299).map { i -> SpeedSample(grid + i * 1_000L, i.toFloat(), 0f) }
        val result = bucketizeTimeAligned(samples, windowMs = 300_000L, bucketCount = 30)
        assertEquals(30, result.size)
        val firstBucketAvg = (0..9).sumOf { it.toDouble() }.toFloat() / 10
        assertEquals(firstBucketAvg, result[0].first, "bucket[0] = avg первых 10 секунд")
        val lastBucketAvg = (290..299).sumOf { it.toDouble() }.toFloat() / 10
        assertEquals(lastBucketAvg, result[29].first, "bucket[29] = avg последних 10 секунд")
    }

    @Test
    fun `bucketizeTimeAligned — sentinel — история неизменна при sample внутри текущего bucket`() {
        val bucketMs = 10_000L
        val grid = (1_700_000_000_000L / bucketMs) * bucketMs
        val samples0 = (0..299).map { i -> SpeedSample(grid + i * 1_000L, i.toFloat(), 0f) }
        val tf0 = bucketizeTimeAligned(samples0, windowMs = 300_000L, bucketCount = 30)
        val sampleInsideLastBucket = SpeedSample(grid + 299_500L, 999f, 0f)
        val tf1 = bucketizeTimeAligned(samples0 + sampleInsideLastBucket, windowMs = 300_000L, bucketCount = 30)
        for (i in 0..28) {
            assertEquals(
                tf0[i],
                tf1[i],
                "bucket $i деформировался — buckets обязаны быть anchored к wall clock, " +
                    "новый sample внутри текущего bucket не должен менять историю",
            )
        }
    }

    @Test
    fun `bucketizeTimeAligned — sentinel — grid сдвигается на 1 bucket при пересечении границы`() {
        val bucketMs = 10_000L
        val grid = (1_700_000_000_000L / bucketMs) * bucketMs
        val samplesA = (0..299).map { i -> SpeedSample(grid + i * 1_000L, i.toFloat(), 0f) }
        val tfA = bucketizeTimeAligned(samplesA, windowMs = 300_000L, bucketCount = 30)
        val newBucketSample = SpeedSample(grid + 300_000L, 999f, 0f)
        val tfB = bucketizeTimeAligned(samplesA + newBucketSample, windowMs = 300_000L, bucketCount = 30)
        for (i in 0..28) {
            assertEquals(
                tfA[i + 1],
                tfB[i],
                "bucket B[$i] обязан равняться A[${i + 1}] — окно сдвинулось ровно на 1 bucket",
            )
        }
    }

    @Test
    fun `bucketizeTimeAligned — sentinel — M1 (60 buckets, 1s each) сдвигается каждую секунду`() {
        val bucketMs = 1_000L
        val grid = (1_700_000_000_000L / bucketMs) * bucketMs
        val samplesA = (0..59).map { i -> SpeedSample(grid + i * 1_000L, i.toFloat(), 0f) }
        val tfA = bucketizeTimeAligned(samplesA, windowMs = 60_000L, bucketCount = 60)
        val newSample = SpeedSample(grid + 60_000L, 999f, 0f)
        val tfB = bucketizeTimeAligned(samplesA + newSample, windowMs = 60_000L, bucketCount = 60)
        for (i in 0..58) {
            assertEquals(tfA[i + 1], tfB[i], "M1 bucket[$i] обязан сдвигаться каждую секунду")
        }
        assertEquals(999f, tfB[59].first, "rightmost bucket — новый sample")
    }

    @Test
    fun `bucketizeTimeAligned — старые samples вне окна игнорируются`() {
        val bucketMs = 10_000L
        val grid = (1_700_000_000_000L / bucketMs) * bucketMs
        val samples = listOf(
            SpeedSample(grid - 500_000L, 100f, 0f),
            SpeedSample(grid + 0L, 1f, 0f),
            SpeedSample(grid + 290_000L, 2f, 0f),
        )
        val result = bucketizeTimeAligned(samples, windowMs = 300_000L, bucketCount = 30)
        assertEquals(30, result.size)
        assertEquals(1f, result[0].first)
        assertEquals(2f, result[29].first)
    }

    @Test
    fun `chartNiceMax uses 30 GiB ceiling for a 28_5 GiB peak`() {
        val gib = 1_073_741_824f

        val max = ru.ozero.app.ui.components.chartNiceMax(28.5f * gib)
        assertTrue(max >= 28.5f * gib)
        assertTrue(max <= 28.5f * gib * 1.05f)
    }
}
