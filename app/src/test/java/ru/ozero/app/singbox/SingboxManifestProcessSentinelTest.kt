package ru.ozero.app.singbox

import org.junit.jupiter.api.Test
import ru.ozero.app.OzeroProcessKind
import ru.ozero.app.classifyOzeroProcessName
import java.io.File
import kotlin.test.assertTrue

class SingboxManifestProcessSentinelTest {

    @Test
    fun `should app manifest declare SingboxEngineService in engine_singbox process`() {
        val root = locateRepoRoot()
        val manifest = File(root, "app/src/main/AndroidManifest.xml")
        assertTrue(manifest.isFile, "app/src/main/AndroidManifest.xml must exist")
        val content = manifest.readText()

        assertTrue(
            content.contains("SingboxEngineService"),
            "AndroidManifest.xml must declare SingboxEngineService",
        )
        assertTrue(
            content.contains(":engine_singbox"),
            "SingboxEngineService must run in :engine_singbox process",
        )
        assertTrue(
            content.contains("android:exported=\"false\""),
            "SingboxEngineService must not be exported",
        )
    }

    @Test
    fun `should probe service use a separate engine process`() {
        val root = locateRepoRoot()
        val manifest = File(root, "app/src/main/AndroidManifest.xml").readText()
        val service = File(
            root,
            "singbox-process/src/main/java/ru/ozero/singboxprocess/SingboxProbeEngineService.kt",
        ).readText()

        assertTrue(manifest.contains("ru.ozero.singboxprocess.SingboxProbeEngineService"))
        assertTrue(manifest.contains("android:process=\":engine_singbox_probe\""))
        assertTrue(service.contains("runtimeDirectory: String = \"singbox-probe\""))
    }

    @Test
    fun `should SingboxEngineService be declared in app manifest not in singbox-process manifest`() {
        val root = locateRepoRoot()
        val appManifest = File(root, "app/src/main/AndroidManifest.xml")
        val processManifest = File(root, "singbox-process/src/main/AndroidManifest.xml")

        assertTrue(appManifest.readText().contains("SingboxEngineService"))

        if (processManifest.isFile) {
            val processContent = processManifest.readText()
            val noSingboxService = !processContent.contains("SingboxEngineService")
            val emptyOrServiceless = processContent.trim().let { t ->
                t == "<?xml version=\"1.0\" encoding=\"utf-8\"?><manifest/>" ||
                    t.contains("<manifest/>") ||
                    !t.contains("<service")
            }
            assertTrue(
                noSingboxService || emptyOrServiceless,
                "SingboxEngineService should only be in app manifest, not singbox-process",
            )
        }
    }

    @Test
    fun `should engine_singbox process name match guard in OzeroApp`() {
        assertTrue(
            classifyOzeroProcessName("ru.ozero.app:engine_singbox") == OzeroProcessKind.ISOLATED_ENGINE,
            "the production process policy must isolate the manifest's :engine_singbox service process",
        )
    }

    private fun locateRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("repo root not found")
    }
}
