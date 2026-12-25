package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopBackupRecoveryJournal
import ru.ozero.desktop.DesktopBackupStoreKey
import ru.ozero.desktop.DesktopBackupStoreTransaction
import ru.ozero.desktop.DesktopBackupStoreWriteException
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RuleSetFetcher
import ru.ozero.desktop.vpn.routing.RuleSetValidator
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

internal class DesktopRoutingBackupBoundaryTest {
    @TempDir
    lateinit var root: Path

    private val original = RemoteRuleSet("same", "https://original.example/list.srs", RuleSetKind.DOMAIN)
    private val replacement = original.copy(url = "https://replacement.example/list.srs")

    private fun config(remote: RemoteRuleSet) = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "g", "Remote", true, RoutingGroupAction.Block,
                RoutingGroupSources(remoteRuleSets = listOf(remote))
            )
        ),
    )

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an updater waits for the complete commit and never fetches a rolled-back URL`(success: Boolean) {
        val policy = DesktopRoutingPolicyStore(root.resolve("policies/routing.json"))
        val boundary = DesktopRoutingBackupBoundary(policy)
        policy.saveConfig(config(original))
        val fetched = java.util.concurrent.CopyOnWriteArrayList<String>()
        val cache = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"), null,
            RuleSetFetcher { url, _ ->
                fetched += url
                "SRS-$url".toByteArray()
            },
            { RuleSetValidator {} }
        )
        cache.updateMissingRemote(listOf(original))
        assertNotNull(cache.remotePath(original))
        fetched.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readerStarted = CountDownLatch(1)
        val restore = CompletableFuture.supplyAsync {
            runCatching {
                boundary.restore {
                    DesktopBackupStoreTransaction.runDurable(DesktopBackupRecoveryJournal(root.resolve("journal"))) {
                        replace(DesktopBackupStoreKey.ROUTING, policy::snapshot, policy::restoreSnapshot) {
                            policy.saveConfig(config(replacement))
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            if (!success) throw IOException("Synthetic later write failure")
                        }
                    }
                }
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val refresh = CompletableFuture.supplyAsync {
                readerStarted.countDown()
                val committed = checkNotNull(boundary.committedConfig())
                DesktopRuleSetScheduler.runMissing(cache, committed, mutableSetOf())
            }
            assertTrue(readerStarted.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { refresh.get(100, TimeUnit.MILLISECONDS) }
            assertTrue(fetched.isEmpty())
            release.countDown()
            val result = restore.get(5, TimeUnit.SECONDS)
            refresh.get(5, TimeUnit.SECONDS)
            assertEquals(success, result.isSuccess)
            if (success) {
                assertEquals(listOf(replacement.url), fetched)
                assertNotNull(cache.remotePath(replacement))
            } else {
                assertTrue(result.exceptionOrNull() is DesktopBackupStoreWriteException)
                assertTrue(fetched.isEmpty())
                assertNotNull(cache.remotePath(original))
                assertNull(cache.remotePath(replacement))
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `incomplete rollback prevents refresh from a mixed configuration until startup recovery`() {
        val policy = DesktopRoutingPolicyStore(root.resolve("policies/routing.json"))
        val boundary = DesktopRoutingBackupBoundary(policy)
        policy.saveConfig(config(original))
        assertThrows(DesktopBackupRollbackException::class.java) {
            boundary.restore {
                policy.saveConfig(config(replacement))
                throw DesktopBackupRollbackException(IOException("Synthetic incomplete rollback"), 1)
            }
        }
        assertNull(boundary.committedConfig())
        assertThrows(DesktopBackupRollbackException::class.java) { boundary.restore { error("Must remain blocked") } }
        policy.saveConfig(config(original)) // represent the new application's recovery, before background effects
        assertEquals(config(original), DesktopRoutingBackupBoundary(policy).committedConfig())
    }
}
