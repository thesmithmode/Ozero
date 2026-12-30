package ru.ozero.enginesingbox

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SingboxEngineStartTest {

    @Test
    fun `start throws when config type is not singbox`() = runTest {
        val engine = buildEngine()

        val thrown = kotlin.runCatching { engine.start(EngineConfig.ByeDpi(), Upstream.None) }.exceptionOrNull()

        assertTrue(thrown is IllegalArgumentException)
        assertTrue(thrown.message.orEmpty().contains("EngineConfig.Singbox"))
    }

    @Test
    fun `start fails before binding when selected blob is invalid`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(beanBlob = byteArrayOf(1, 2, 3), protocolType = SingboxEngine.PROTOCOL_VLESS),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("config failed: DECODE_FAILED", failure.reason)
    }

    @Test
    fun `failed replacement before native start preserves active runtime owner`() = runTest {
        val engine = buildEngine()
        val process = mockk<ISingboxEngineProcess>()
        every { process.stopAndWait(42L, 3_000L) } returns true
        engine.setPrivateField("proxy", process)
        engine.setPrivateField("runtimeOwnerId", 42L)

        val result = engine.start(
            EngineConfig.Singbox(beanBlob = byteArrayOf(1, 2, 3), protocolType = SingboxEngine.PROTOCOL_VLESS),
            Upstream.None,
        )
        engine.stop()

        assertIs<StartResult.Failure>(result)
        verify(exactly = 1) { process.stopAndWait(42L, 3_000L) }
    }

    @Test
    fun `start fails before binding when auto select blobs are invalid`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = ByteArray(0),
                protocolType = SingboxEngine.PROTOCOL_AUTO_SELECT,
                autoSelectBeanBlobs = listOf(byteArrayOf(1), byteArrayOf(2)),
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("config failed: NO_SUPPORTED_AUTO_PROFILE", failure.reason)
    }

    @Test
    fun `auto select diagnostics preserve profile id and exact rejection`() {
        val invalid = VLESSBean().apply {
            serverAddress = "invalid.example"
            serverPort = 0
            uuid = "00000000-0000-0000-0000-000000000001"
        }

        val result = buildPendingConfig(
            EngineConfig.Singbox(
                beanBlob = ByteArray(0),
                protocolType = SingboxEngine.PROTOCOL_AUTO_SELECT,
                autoSelectBeanBlobs = listOf(KryoSerializer.serialize(invalid)),
                autoSelectProfileIds = listOf(42L),
            ),
            probeSocksPort = 39000,
        )

        val failure = assertIs<BuildConfigResult.Failure>(result).inputFailures.single()
        assertEquals(42L, failure.profileId)
        assertEquals(ProfileInputStage.VALIDATION, failure.stage)
        assertEquals(BeanSupportError.INVALID_PORT, failure.reason)
    }

    @Test
    fun `valid auto candidate remains while rejected candidate is diagnosed`() {
        val result = buildPendingConfig(
            EngineConfig.Singbox(
                beanBlob = ByteArray(0),
                protocolType = SingboxEngine.PROTOCOL_AUTO_SELECT,
                autoSelectBeanBlobs = listOf(byteArrayOf(1), makeVlessBlob()),
                autoSelectProfileIds = listOf(10L, 11L),
            ),
            probeSocksPort = 39000,
        )

        val success = assertIs<BuildConfigResult.Success>(result)
        assertTrue(success.json.contains("proxy-0"))
        assertEquals(10L, success.inputFailures.single().profileId)
        assertEquals(ProfileInputStage.DESERIALIZATION, success.inputFailures.single().stage)
    }

    @Test
    fun `missing declared chain profile is retained as typed failure`() {
        val config = EngineConfig.Singbox(
            beanBlob = makeVlessBlob("selected.example"),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            chainProfileIds = listOf(99L),
            missingChainProfileIds = setOf(99L),
        )
        val result = assertIs<BuildConfigResult.Failure>(buildPendingConfig(config, 39000))

        assertEquals(listOf(99L), config.chainProfileIds)
        assertEquals(99L, result.inputFailures.single().profileId)
        assertEquals(ProfileInputStage.MISSING_PROFILE, result.inputFailures.single().stage)
    }

    @Test
    fun `declared chain longer than auto limit is not silently truncated`() {
        val wrapperIds = (2L..52L).toList()
        val config = EngineConfig.Singbox(
            beanBlob = makeVlessBlob("selected.example"),
            protocolType = SingboxEngine.PROTOCOL_VLESS,
            chainProfileIds = wrapperIds,
            missingChainProfileIds = wrapperIds.toSet(),
        )
        val result = assertIs<BuildConfigResult.Failure>(buildPendingConfig(config, 39000))

        assertEquals(wrapperIds, config.chainProfileIds)
        assertEquals(wrapperIds.size, result.inputFailures.size)
        assertEquals(52L, result.inputFailures.last().profileId)
    }

    @Test
    fun `unsupported selected profile returns exact support error`() = runTest {
        val engine = buildEngine()
        val bean = VLESSBean().apply {
            serverAddress = "invalid.example"
            serverPort = 0
            uuid = "00000000-0000-0000-0000-000000000001"
        }

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = KryoSerializer.serialize(bean),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("profile rejected: INVALID_PORT", failure.reason)
    }

    @Test
    fun `invalid chain wrapper rejects the entire declared chain`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = makeVlessBlob(),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                chainBeanBlobs = listOf(byteArrayOf(1, 2, 3)),
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("config failed: UNSUPPORTED_PROFILE", failure.reason)
    }

    @Test
    fun `start rejects non socks upstream before binding`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(beanBlob = byteArrayOf(1, 2, 3), protocolType = SingboxEngine.PROTOCOL_VLESS),
            Upstream.Http("127.0.0.1", 8080),
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("requires Socks5"))
    }

    @Test
    fun `start builds direct tun config before failing unavailable service binding`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(beanBlob = makeVlessBlob(), protocolType = SingboxEngine.PROTOCOL_VLESS),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("bindService failed"))
        assertEquals(null, engine.privateField("pendingConfig"))
        assertEquals(0, engine.privateIntField("pendingSocksPort"))
    }

    @Test
    fun `start builds proxy mode config before failing unavailable service binding`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = makeVlessBlob(),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                proxyMode = true,
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("bindService failed"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `start builds socks chain config before failing unavailable service binding`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(beanBlob = makeVlessBlob(), protocolType = SingboxEngine.PROTOCOL_VLESS),
            Upstream.Socks5("127.0.0.1", 1080),
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("bindService failed"))
        assertEquals(0, engine.privateIntField("activeSocksPort"))
    }

    @Test
    fun `start builds auto select config before failing unavailable service binding`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = ByteArray(0),
                protocolType = SingboxEngine.PROTOCOL_AUTO_SELECT,
                autoSelectBeanBlobs = listOf(makeVlessBlob("one.example.com"), makeVlessBlob("two.example.com")),
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertTrue(failure.reason.contains("bindService failed"))
        assertEquals(null, engine.privateField("pendingConfig"))
        assertEquals(0, engine.privateIntField("pendingSocksPort"))
    }

    @Test
    fun `start proxy mode clears stale tun auto select flag before awaitReady`() = runTest {
        val engine = buildEngine()
        engine.setPrivateField("activeTunAutoSelect", true)

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = makeVlessBlob(),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                proxyMode = true,
            ),
            Upstream.None,
        )

        assertIs<StartResult.Failure>(result)
        assertEquals(false, engine.privateBooleanField("activeTunAutoSelect"))
    }

    @Test
    fun `start proxy mode fails before binding when selected blob is invalid`() = runTest {
        val engine = buildEngine()

        val result = engine.start(
            EngineConfig.Singbox(
                beanBlob = byteArrayOf(1, 2, 3),
                protocolType = SingboxEngine.PROTOCOL_VLESS,
                proxyMode = true,
            ),
            Upstream.None,
        )

        val failure = assertIs<StartResult.Failure>(result)
        assertEquals("chain recovery failed: DECODE_FAILED", failure.reason)
    }

    @Test
    fun `manual unsupported profile is rejected instead of replaced by cached auto profiles`() {
        val source = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxEngine.kt",
        ).readText()

        val configs = File(
            System.getProperty("user.dir") ?: ".",
            "src/main/java/ru/ozero/enginesingbox/SingboxRuntimeConfig.kt",
        ).readText()
        assertTrue(source.contains("buildPendingConfig(config, probePort)"))
        assertTrue(configs.contains("internal fun buildPendingConfig"))
        val chainBlock = source.substringAfter("private suspend fun startProxyMode")
            .substringBefore("bindOrFail()?.let")

        assertTrue(chainBlock.contains("buildProxyRuntimeConfig(config, port, upstream)"))
        assertFalse(source.contains("build fallback auto config"))
        assertFalse(configs.contains("build fallback auto config"))
        assertFalse(configs.contains("chain fallback auto config"))
        assertFalse(chainBlock.contains("chain fallback auto config"))
    }
}
