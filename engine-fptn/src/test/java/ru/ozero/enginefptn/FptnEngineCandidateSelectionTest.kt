package ru.ozero.enginefptn

import io.mockk.every
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FptnEngineCandidateSelectionTest : FptnEngineTestFixture() {

    @Test
    fun `FptnToken readBounded stops at eof and rejects overflow`() {
        val exact = FptnToken.readBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3)), maxBytes = 3)
        val empty = FptnToken.readBounded(ByteArrayInputStream(ByteArray(0)), maxBytes = 3)
        val overflow = object : InputStream() {
            private var next = 0
            override fun read(): Int = if (next++ < 4) next else -1
        }

        assertEquals(listOf(1.toByte(), 2.toByte(), 3.toByte()), exact.toList())
        assertEquals(emptyList<Byte>(), empty.toList())
        assertEquals(true, runCatching { FptnToken.readBounded(overflow, maxBytes = 3) }.isFailure)
    }

    @Test
    fun `FptnToken readBounded treats zero read as end of stream`() {
        val zeroRead = object : InputStream() {
            override fun read(): Int = error("bulk read is used")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
        }

        val bytes = FptnToken.readBounded(zeroRead, maxBytes = 3)

        assertEquals(emptyList<Byte>(), bytes.toList())
    }

    @Test
    fun `autoSelect uses every token server as start candidates`() {
        val tokenData = tokenData(
            server("S1"),
            server("S2"),
            server("S3"),
        )

        val result = engine.selectServerCandidates(
            EngineConfig.Fptn(autoSelect = true, selectedServerName = "S2"),
            tokenData,
        )

        assertEquals(listOf("S1", "S2", "S3"), result.map { it.name })
    }

    @Test
    fun `manual selected server is the only candidate`() {
        val tokenData = tokenData(
            server("S1"),
            server("S2"),
            server("S3"),
        )

        val result = engine.selectServerCandidates(
            EngineConfig.Fptn(autoSelect = false, selectedServerName = "S2"),
            tokenData,
        )

        assertEquals(listOf("S2"), result.map { it.name })
    }

    @Test
    fun `manual missing selected server has no fallback candidates`() {
        val tokenData = tokenData(
            server("S1"),
            server("S2"),
        )

        val result = engine.selectServerCandidates(
            EngineConfig.Fptn(autoSelect = false, selectedServerName = "S9"),
            tokenData,
        )

        assertEquals(emptyList(), result)
    }

    @Test
    fun `manual mode without selected server has no candidates`() {
        val tokenData = tokenData(server("S1"))

        val result = engine.selectServerCandidates(
            EngineConfig.Fptn(autoSelect = false, selectedServerName = null),
            tokenData,
        )

        assertEquals(emptyList(), result)
        assertNull(engine.selectServer(EngineConfig.Fptn(autoSelect = false, selectedServerName = null), tokenData))
    }

    @Test
    fun `autoSelect runtime server selection uses only first token server`() {
        val tokenData = tokenData(
            server("S1"),
            server("S2"),
            server("S3"),
        )

        val result = engine.selectServer(
            EngineConfig.Fptn(autoSelect = true, selectedServerName = "S2"),
            tokenData,
        )

        assertEquals("S1", result?.name)
    }

    @Test
    fun `manual runtime server selection does not append fallback candidates`() {
        val tokenData = tokenData(
            server("S1"),
            server("S2"),
            server("S3"),
        )

        val result = engine.selectServer(
            EngineConfig.Fptn(autoSelect = false, selectedServerName = "S2"),
            tokenData,
        )

        assertEquals("S2", result?.name)
    }

    @Test
    fun `manual runtime server selection returns null for unknown selected server`() {
        val tokenData = tokenData(
            server("S1"),
            server("S2"),
        )

        val result = engine.selectServer(
            EngineConfig.Fptn(autoSelect = false, selectedServerName = "S3"),
            tokenData,
        )

        assertNull(result)
    }

    @Test
    fun `manual selected server candidate preserves full server metadata`() {
        val selected = server("S2").copy(
            host = "selected.example.com",
            port = 8443,
            md5Fingerprint = "fingerprint",
            countryCode = "fr",
        )

        val result = engine.selectServerCandidates(
            EngineConfig.Fptn(autoSelect = false, selectedServerName = "S2"),
            tokenData(server("S1"), selected),
        )

        assertEquals(listOf(selected), result)
    }

    @Test
    fun `start runtime path separates bounded auto scan from manual retries`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginefptn/FptnEngine.kt",
        ).readText()
        val startBody = source.substringAfter("override suspend fun start(")
            .substringBefore("override suspend fun attachTun(")

        assertTrue(
            startBody.contains("selectServerCandidates(fptn, tokenData)"),
            "FPTN start must select candidates before applying the chosen startup policy.",
        )
        assertTrue(
            startBody.contains("authenticateAutoSelection(") &&
                startBody.contains("authenticateManualSelection("),
            "FPTN must keep automatic scanning separate from explicit server authentication.",
        )
        assertTrue(
            source.contains("AUTO_STARTUP_AUTH_BUDGET_MS") &&
                source.contains("MANUAL_STARTUP_AUTH_BUDGET_MS") &&
                source.contains("AUTO_AUTH_CANDIDATE_TIMEOUT_S") &&
                source.contains("MANUAL_AUTH_MAX_ATTEMPTS"),
            "Each mode must have a bounded startup policy.",
        )
        assertFalse(
            source.contains("listOf(selected) + data.servers.filterNot"),
            "Manual FPTN selection must not silently append fallback candidates.",
        )
    }

    @Test
    fun `auto scan preserves every endpoint in token order`() {
        val candidates = listOf(
            server("France-1"),
            server("France-2"),
            server("France-3"),
            server("France-4"),
            server("France-5"),
            server("Estonia-1"),
        )

        val ordered = fptnAutoAuthCandidates(candidates)

        assertEquals(
            candidates.map { it.name },
            ordered.map { it.name },
        )
    }

    @Test
    fun `auto scan keeps a thirty four server token without truncation`() {
        val candidates = (1..34).map { server("S$it") }

        val ordered = fptnAutoAuthCandidates(candidates)

        assertEquals(candidates.size, ordered.size)
        assertEquals(candidates, ordered)
    }

    @Test
    fun `startup budgets allow upstream auth windows within the chain deadline`() {
        assertEquals(25_000L, startupAuthBudgetMs(autoSelect = true))
        assertEquals(20_000L, startupAuthBudgetMs(autoSelect = false))
        assertEquals(10, FptnEngine.AUTO_AUTH_CANDIDATE_TIMEOUT_S)
        assertEquals(2, FptnEngine.MANUAL_AUTH_MAX_ATTEMPTS)
    }

    @Test
    fun `startup auth failure reason remains structured for candidate failures`() {
        val reason = startupFptnFailureReason(
            failures = listOf(
                FptnEngine.FPTN_AUTH_TIMEOUT,
                FptnEngine.FPTN_AUTH_TIMEOUT,
                FptnEngine.FPTN_AUTH_TIMEOUT,
            ),
            candidateCount = 28,
        )

        assertEquals("${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_AUTH_TIMEOUT}", reason)
        assertEquals(
            FptnEngine.FPTN_TOKEN_REJECTED,
            startupFptnFailureReason(listOf(FptnEngine.FPTN_TOKEN_REJECTED), candidateCount = 28),
        )
    }

    @Test
    fun `startup failure reason prioritizes dns api timeout and empty failures`() {
        assertEquals(
            FptnEngine.FPTN_AUTH_TIMEOUT,
            startupFptnFailureReason(emptyList(), candidateCount = 1),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_DNS_FAILED}",
            startupFptnFailureReason(
                listOf(FptnEngine.FPTN_API_ERROR, FptnEngine.FPTN_DNS_FAILED),
                candidateCount = 3,
            ),
        )
        assertEquals(
            FptnEngine.FPTN_API_ERROR,
            startupFptnFailureReason(listOf(FptnEngine.FPTN_API_ERROR), candidateCount = 1),
        )
        assertEquals(
            "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: ${FptnEngine.FPTN_AUTH_TIMEOUT}",
            startupFptnFailureReason(
                listOf("unexpected", FptnEngine.FPTN_AUTH_TIMEOUT),
                candidateCount = 2,
            ),
        )
    }
}
