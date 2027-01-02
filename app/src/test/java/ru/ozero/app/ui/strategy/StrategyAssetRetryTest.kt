package ru.ozero.app.ui.strategy

import android.content.Context
import android.content.res.AssetManager
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.app.di.AutoStrategyPickerFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StrategyAssetRetryTest {
    private class TrackedInput(
        text: String,
        private val failRead: Boolean = false,
        private val failClose: Boolean = false,
    ) : ByteArrayInputStream(text.toByteArray()) {
        var closed = false
        override fun read(): Int {
            if (failRead) throw IOException("read failed")
            return super.read()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (failRead) throw IOException("read failed")
            return super.read(buffer, offset, length)
        }
        override fun close() {
            closed = true
            if (failClose) throw IOException("close failed")
            super.close()
        }
    }

    @Test
    fun sourceClosesFailedReadAndCloseStreamsAndCanRetry() {
        for (failRead in listOf(true, false)) {
            val first = TrackedInput(" first.example \n")
            val failed = TrackedInput("ignored.example", failRead = failRead, failClose = !failRead)
            val retry = TrackedInput(" retry.example \n")
            val streams = ArrayDeque(listOf(first, failed, retry))
            val assets = mockk<AssetManager>()
            every { assets.open("proxytest_general.sites") } answers { streams.removeFirst() }
            val context = mockk<Context>()
            every { context.assets } returns assets
            val source = AssetStrategyAssetSource(context)

            assertEquals(listOf("first.example"), source.loadSites())
            assertThrows(IOException::class.java) { source.loadSites() }
            assertEquals(listOf("retry.example"), source.loadSites())
            assertTrue(first.closed && failed.closed && retry.closed)
        }
    }

    @Test
    fun pickerClosesBothInputsWhenSitesFailAndReopensThemOnRetry() {
        for (failRead in listOf(true, false)) {
            val strategies = listOf(TrackedInput("-K\n"), TrackedInput("-S\n"))
            val sites = listOf(
                TrackedInput("ignored.example", failRead = failRead, failClose = !failRead),
                TrackedInput("retry.example\n"),
            )
            val strategyQueue = ArrayDeque(strategies)
            val siteQueue = ArrayDeque(sites)
            val assets = mockk<AssetManager>()
            every { assets.open("byedpi_strategies.list") } answers { strategyQueue.removeFirst() }
            every { assets.open("byedpi_test_sites.list") } answers { siteQueue.removeFirst() }
            val context = mockk<Context>()
            every { context.assets } returns assets
            val factory = AutoStrategyPickerFactory(context, mockk())

            assertThrows(IOException::class.java) { factory.create() }
            factory.create()
            assertTrue(strategies.all { it.closed })
            assertTrue(sites.all { it.closed })
            assertTrue(strategyQueue.isEmpty() && siteQueue.isEmpty())
        }
    }
}
