package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRuleSetStorePreparationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `startup preparation fetches and validates only enabled missing remote lists`() {
        val requested = mutableListOf<String>()
        val selected = RemoteRuleSet("region-geoip-ca", "https://rules.example/ca.srs", RuleSetKind.IP)
        val disabled = RemoteRuleSet("region-geoip-us", "https://rules.example/us.srs", RuleSetKind.IP)
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-ca", "Canada", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(remoteRuleSets = listOf(selected)),
                ),
                RoutingGroup(
                    "region-us", "United States", false, RoutingGroupAction.Auto,
                    RoutingGroupSources(remoteRuleSets = listOf(disabled)),
                ),
            ),
        )
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null,
            fetcher = { url, _ ->
                requested += url
                "SRSvalidated".toByteArray()
            },
            validatorFactory = { RuleSetValidator {} },
        )

        store.prepare(config)

        assertEquals(listOf(selected.url), requested)
        assertTrue(store.remotePath(selected) != null)
        assertNull(store.remotePath(disabled))
    }

    @Test
    fun `startup preparation fails closed and can retry after cancellation or network failure`() {
        val selected = RemoteRuleSet("region-geoip-ca", "https://rules.example/ca.srs", RuleSetKind.IP)
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-ca", "Canada", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(remoteRuleSets = listOf(selected)),
                ),
            ),
        )
        var fail = true
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null,
            fetcher = { _, _ ->
                if (fail) throw IOException("fixture network failure")
                "SRSvalidated".toByteArray()
            },
            validatorFactory = { RuleSetValidator {} },
        )

        assertThrows(IOException::class.java) { store.prepare(config) }
        assertNull(store.remotePath(selected))
        Thread.currentThread().interrupt()
        try {
            assertThrows(IOException::class.java) { store.prepare(config) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        fail = false
        store.prepare(config)
        assertTrue(store.remotePath(selected) != null)
    }

    @Test
    fun `startup waits for an in progress refresh and uses its validated file`() {
        val selected = RemoteRuleSet("region-geoip-ca", "https://rules.example/ca.srs", RuleSetKind.IP)
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-ca", "Canada", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(remoteRuleSets = listOf(selected)),
                ),
            ),
        )
        val fetching = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val startupWaiting = CountDownLatch(1)
        val clockCalls = AtomicInteger()
        val requests = AtomicInteger()
        val validations = AtomicInteger()
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null,
            fetcher = { _, _ ->
                requests.incrementAndGet()
                fetching.countDown()
                check(releaseFetch.await(5, TimeUnit.SECONDS))
                "SRSvalidated".toByteArray()
            },
            validatorFactory = { RuleSetValidator { validations.incrementAndGet() } },
            monotonicNanos = {
                if (clockCalls.incrementAndGet() == 2) startupWaiting.countDown()
                System.nanoTime()
            },
        )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val refresh = executor.submit { store.updateMissingRemote(listOf(selected)) }
            assertTrue(fetching.await(5, TimeUnit.SECONDS))
            val startup = executor.submit { store.prepare(config) }
            assertTrue(startupWaiting.await(5, TimeUnit.SECONDS))
            releaseFetch.countDown()
            refresh.get(5, TimeUnit.SECONDS)
            startup.get(5, TimeUnit.SECONDS)
            assertEquals(1, requests.get())
            assertEquals(1, validations.get())
            assertTrue(store.remotePath(selected) != null)
            assertNull(store.lastUpdate())
        } finally {
            releaseFetch.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `startup preparation observes its total deadline and keeps successfully fetched progress`() {
        val first = RemoteRuleSet("region-geoip-ca", "https://rules.example/ca.srs", RuleSetKind.IP)
        val second = RemoteRuleSet("custom-next", "https://rules.example/next.srs", RuleSetKind.IP)
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-ca", "Canada", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(remoteRuleSets = listOf(first, second)),
                ),
            ),
        )
        val requested = mutableListOf<String>()
        val validationBudgets = mutableListOf<Long>()
        var elapsedNanos = 0L
        val fetcher = object : RuleSetFetcher {
            override fun fetch(url: String, maxBytes: Int): ByteArray = error("timeout overload expected")

            override fun fetchWithTimeout(url: String, maxBytes: Int, timeoutMillis: Long): ByteArray {
                requested += url
                elapsedNanos += if (url == first.url) 1_000_000L else 5_000_000L
                return "SRSvalidated".toByteArray()
            }
        }
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null,
            fetcher = fetcher,
            validatorFactory = {
                object : RuleSetValidator {
                    override fun validate(path: Path) = Unit

                    override fun validateWithTimeout(path: Path, timeoutMillis: Long) {
                        validationBudgets += timeoutMillis
                    }
                }
            },
            startupPrepareBudgetMillis = 5,
            monotonicNanos = { elapsedNanos },
        )

        assertThrows(IOException::class.java) { store.prepare(config) }

        assertEquals(listOf(first.url, second.url), requested)
        assertEquals(listOf(4L), validationBudgets)
        assertTrue(store.remotePath(first) != null)
        assertNull(store.remotePath(second))
    }
}
