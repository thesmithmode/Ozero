package ru.ozero.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.util.stream.Stream
import kotlin.test.assertTrue

class OzeroAppProcessIsolationTest {

    @Test
    fun legacyCmdlineIgnoresArgumentsButKeepsAnUnterminatedProcessName() {
        val engine = "ru.ozero.app:engine_singbox_probe"
        val main = "ru.ozero.app"
        assertEquals(engine, processNameFromCmdline(engine.toByteArray()))
        assertEquals(main, processNameFromCmdline("$main\u0000$engine\u0000".toByteArray()))
        assertEquals("", processNameFromCmdline(byteArrayOf()))
        assertEquals("", processNameFromCmdline("\u0000$engine".toByteArray()))
    }

    @ParameterizedTest
    @MethodSource("processCases")
    internal fun `process suffix matrix selects the matching application startup policy`(
        processName: String?,
        expected: OzeroProcessKind,
    ) {
        val actual = classifyOzeroProcessName(processName)
        assertEquals(expected, actual, "process name=$processName")
        assertEquals(expected.nativeLibrary, actual.nativeLibrary, "native library for $processName")
        assertEquals(
            expected.initializeMainServices,
            actual.initializeMainServices,
            "main service startup for $processName",
        )
        assertEquals(expected.dumpExitReasons, actual.dumpExitReasons, "exit diagnostics for $processName")
    }

    @Test
    fun `Opera TUN process maps to isolated startup and matches manifest process`() {
        assertEquals(
            OzeroProcessKind.ISOLATED_ENGINE,
            classifyOzeroProcessName("ru.ozero.app:engine_opera_tun"),
        )
        assertManifestProcess("ru.ozero.singboxprocess.OperaTunService", ":engine_opera_tun")
    }

    @Test
    fun `Singbox probe process maps to isolated startup and matches manifest process`() {
        assertEquals(
            OzeroProcessKind.ISOLATED_ENGINE,
            classifyOzeroProcessName("ru.ozero.app:engine_singbox_probe"),
        )
        assertManifestProcess("ru.ozero.singboxprocess.SingboxProbeEngineService", ":engine_singbox_probe")
    }

    private fun assertManifestProcess(serviceName: String, processName: String) {
        val manifest = File(
            locateRepoRoot(),
            "app/src/main/AndroidManifest.xml",
        ).readText()
        assertTrue(manifest.contains(serviceName))
        assertTrue(manifest.contains("android:process=\"$processName\""))
    }

    companion object {
        @JvmStatic
        fun processCases(): Stream<Arguments> = Stream.of(
            Arguments.of("ru.ozero.app", OzeroProcessKind.MAIN),
            Arguments.of("ru.ozero.app:engine_warp", OzeroProcessKind.WARP_ENGINE),
            Arguments.of("ru.ozero.app:engine_singbox", OzeroProcessKind.ISOLATED_ENGINE),
            Arguments.of("ru.ozero.app:engine_singbox_probe", OzeroProcessKind.ISOLATED_ENGINE),
            Arguments.of("ru.ozero.app:engine_opera_tun", OzeroProcessKind.ISOLATED_ENGINE),
            Arguments.of("ru.ozero.app:engine_gfvpn", OzeroProcessKind.ISOLATED_ENGINE),
            Arguments.of("ru.ozero.app:engine_warp_probe", OzeroProcessKind.MAIN),
            Arguments.of("ru.ozero.app:engine_singbox_extra", OzeroProcessKind.MAIN),
            Arguments.of("ru.ozero.app:ENGINE_WARP", OzeroProcessKind.MAIN),
            Arguments.of("", OzeroProcessKind.MAIN),
            Arguments.of(null, OzeroProcessKind.MAIN),
        )
    }

    private fun locateRepoRoot(): File {
        var directory = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(directory, "settings.gradle.kts").isFile) return directory
            directory = directory.parentFile ?: return@repeat
        }
        error("repo root not found")
    }
}
