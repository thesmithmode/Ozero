package ru.ozero.desktop.engines.warp

import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpAutoConfigLifecycleTest {
    @Test
    fun `fast valid mirror cancels slower in-flight mirror`() = runTest {
        val calls = mutableListOf<String>()
        var slowMirrorCancelled = false
        val transport = DesktopWarpRegistrationTransport { url, _, _ ->
            calls += url
            if (url == SLOW_MIRROR) {
                try {
                    awaitCancellation()
                } finally {
                    slowMirrorCancelled = true
                }
            }
            Result.success(VALID_CONFIG)
        }
        val progress = mutableListOf<String>()
        val auto = auto(
            transport,
            mirrors = listOf(SLOW_MIRROR, FAST_MIRROR),
            concurrency = 2,
        )

        val result = auto.register(progress::add)

        assertTrue(result.isSuccess)
        assertEquals(setOf(SLOW_MIRROR, FAST_MIRROR), calls.toSet())
        assertEquals(listOf("1/2"), progress)
        assertTrue(slowMirrorCancelled)
        assertEquals(VALID_CONFIG, result.getOrThrow().rawIni)
    }

    @Test
    fun `total registration budget cancels a mirror that exceeds the budget`() = runTest {
        var cancelled = false
        val transport = DesktopWarpRegistrationTransport { _, _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val auto = auto(
            transport,
            mirrors = listOf(SLOW_MIRROR),
            totalBudgetMs = 10,
            perMirrorTimeoutMs = 1_000,
        )

        val result = auto.register()

        assertFalse(result.isSuccess)
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("total time budget"))
        assertTrue(cancelled)
    }

    @Test
    fun `successful registration cooldown blocks requests until its deadline`() = runTest {
        var now = 1_000L
        var calls = 0
        val transport = DesktopWarpRegistrationTransport { _, _, _ ->
            calls++
            Result.success(VALID_CONFIG)
        }
        val auto = auto(transport, mirrors = listOf(FAST_MIRROR), nowMs = { now })

        assertTrue(auto.register().isSuccess)
        val remaining = auto.remainingCooldownMs()
        assertTrue(remaining > 0)
        assertTrue(auto.register().isFailure)
        assertEquals(1, calls)

        now += DesktopWarpAutoConfig.COOLDOWN_MS
        assertEquals(0, auto.remainingCooldownMs())
        assertTrue(auto.register().isSuccess)
        assertEquals(2, calls)
    }

    @Test
    fun `mirror timeout frees the slot and the next valid profile alone activates cooldown`() = runTest {
        val calls = mutableListOf<String>()
        val transport = DesktopWarpRegistrationTransport { url, _, _ ->
            calls += url
            if (url == SLOW_MIRROR) awaitCancellation()
            Result.success(VALID_CONFIG)
        }
        val single = auto(transport, listOf(SLOW_MIRROR), perMirrorTimeoutMs = 100)
        assertEquals("WARP mirror request timed out", single.register().exceptionOrNull()?.message)
        assertEquals(0L, single.remainingCooldownMs())

        val fallback = auto(transport, listOf(SLOW_MIRROR, FAST_MIRROR), perMirrorTimeoutMs = 100)
        val progress = mutableListOf<String>()
        assertEquals(VALID_CONFIG, fallback.register(progress::add).getOrThrow().rawIni)
        assertEquals(listOf("1/2", "2/2"), progress)
        assertEquals(listOf(SLOW_MIRROR, SLOW_MIRROR, FAST_MIRROR), calls)
        assertEquals(DesktopWarpAutoConfig.COOLDOWN_MS, fallback.remainingCooldownMs())
    }

    private fun auto(
        transport: DesktopWarpRegistrationTransport,
        mirrors: List<String>,
        concurrency: Int = 1,
        totalBudgetMs: Long = 2_000,
        perMirrorTimeoutMs: Long = 1_000,
        nowMs: () -> Long = { 1_000L },
    ) = DesktopWarpAutoConfig(
        transport = transport,
        mirrors = mirrors,
        concurrency = concurrency,
        totalBudgetMs = totalBudgetMs,
        perMirrorTimeoutMs = perMirrorTimeoutMs,
        nowMs = nowMs,
    )

    private companion object {
        const val SLOW_MIRROR = "https://slow.example/api/warp"
        const val FAST_MIRROR = "https://fast.example/api/warp"
        val VALID_CONFIG = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
            DNS = 1.1.1.1, 2606:4700:4700::1111
            MTU = 1280

            [Peer]
            PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = engage.cloudflareclient.com:4500
            PersistentKeepalive = 25
        """.trimIndent()
    }
}
