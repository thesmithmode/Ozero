package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import ru.ozero.shared.routingui.RuleSetCatalog

class DesktopRuleSetStorePreparationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `refresh leaves all catalog files unchanged until downloads finish`() {
        val entries = RuleSetCatalog.bundled.take(2)
        assertEquals(2, entries.size)
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        entries.forEach { Files.writeString(directory.resolve(it.cacheFileName), "SRSold") }
        val fetching = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { url, _ ->
                if (url == entries[1].url) {
                    fetching.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                "SRSnew".toByteArray()
            }, validatorFactory = { RuleSetValidator {} },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val refresh = executor.submit { store.update(RoutingConfig()) }
            assertTrue(fetching.await(5, TimeUnit.SECONDS))
            entries.forEach { assertEquals("SRSold", Files.readString(directory.resolve(it.cacheFileName))) }
            release.countDown()
            refresh.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `startup uses valid catalog cache while refresh is downloading`() {
        val entry = RuleSetCatalog.bundled.first()
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "catalog", "Catalog", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = listOf(entry.id)),
                ),
            ),
        )
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        Files.writeString(directory.resolve(entry.cacheFileName), "SRSold")
        val fetching = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null }, startupPrepareBudgetMillis = 50,
            fetcher = { _, _ ->
                fetching.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                "SRSnew".toByteArray()
            },
            validatorFactory = { RuleSetValidator {} },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val refresh = executor.submit { store.update(config) }
            assertTrue(fetching.await(5, TimeUnit.SECONDS))
            store.prepare(config)
            assertEquals("SRSold", Files.readString(Path.of(checkNotNull(store.catalogPath(entry)))))
            release.countDown()
            refresh.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `catalog preparation observes cache wait budget during refresh`() {
        val entry = RuleSetCatalog.bundled.first()
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "catalog", "Catalog", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = listOf(entry.id)),
                ),
            ),
        )
        val fetching = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null, resourceReader = { null },
            startupPrepareBudgetMillis = 50,
            fetcher = { _, _ ->
                fetching.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                "SRSfixture".toByteArray()
            },
            validatorFactory = { RuleSetValidator {} },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val refresh = executor.submit { store.update(config) }
            assertTrue(fetching.await(5, TimeUnit.SECONDS))
            store.prepare(RoutingConfig())
            val failure = assertThrows(IOException::class.java) { store.prepare(config) }
            assertTrue(failure.message.orEmpty().contains("busy"))
            release.countDown()
            refresh.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `catalog preparation preserves interruption while cache is busy`() {
        val entry = RuleSetCatalog.bundled.first()
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "catalog", "Catalog", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = listOf(entry.id)),
                ),
            ),
        )
        val fetching = CountDownLatch(1)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val startupThread = AtomicReference<Thread>()
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ ->
                fetching.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                "SRSfixture".toByteArray()
            },
            validatorFactory = { RuleSetValidator {} },
        )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val refresh = executor.submit { store.update(config) }
            assertTrue(fetching.await(5, TimeUnit.SECONDS))
            val startup = executor.submit<Boolean> {
                startupThread.set(Thread.currentThread())
                started.countDown()
                val failure = assertThrows(IOException::class.java) { store.prepare(config) }
                failure.message.orEmpty().contains("cancelled") && Thread.currentThread().isInterrupted
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            startupThread.get().interrupt()
            assertTrue(startup.get(2, TimeUnit.SECONDS))
            release.countDown()
            refresh.get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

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
    fun `startup retains validated downloads when deadline expires during publication`() {
        val entries = RuleSetCatalog.bundled.take(2)
        assertEquals(2, entries.size)
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "catalog", "Catalog", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = entries.map { it.id }),
                ),
            ),
        )
        var elapsedNanos = 0L
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSvalidated".toByteArray() },
            validatorFactory = { RuleSetValidator {} },
            startupPrepareBudgetMillis = 5,
            monotonicNanos = { elapsedNanos },
            ruleSetMove = { source, target ->
                moveRuleSetFile(source, target)
                if (target.fileName.toString() == entries.first().cacheFileName) elapsedNanos = 5_000_000L
            },
        )

        assertThrows(IOException::class.java) { store.prepare(config) }
        assertTrue(store.catalogPath(entries.first()) != null)
        assertTrue(store.catalogPath(entries[1]) != null)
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
