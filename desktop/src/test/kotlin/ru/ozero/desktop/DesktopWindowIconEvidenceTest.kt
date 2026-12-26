package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.LINUX)
internal class DesktopWindowIconEvidenceTest {
    @Test
    fun `installed EWMH artwork comparator accepts the real generated icon family`() {
        val script = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .map { it.resolve(".github/scripts/linux-deb-launch-entry.py") }
            .first { Files.isRegularFile(it) }
        val payload = JSONArray()
        for (image in desktopWindowIcons) {
            payload.put(image.width)
            payload.put(image.height)
            for (y in 0 until image.height) {
                for (x in 0 until image.width) {
                    payload.put(image.getRGB(x, y).toLong() and 0xffffffffL)
                }
            }
        }
        val program = """
            import json, runpy, sys
            check = runpy.run_path(sys.argv[1])["ozero_net_wm_icons"]
            print(json.dumps([item[0] for item in check(json.load(sys.stdin))]))
        """.trimIndent()
        val process = ProcessBuilder("/usr/bin/python3", "-I", "-B", "-c", program, script.toString())
            .redirectErrorStream(true)
            .start()
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload.toString()) }
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Artwork comparator did not finish")
            assertTrue(process.exitValue() == 0, "Artwork comparator failed")
            val sizes = JSONArray(process.inputStream.bufferedReader().use { it.readText() })
            val widths = (0 until sizes.length()).map(sizes::getInt).toSet()
            assertEquals(setOf(24, 32, 48, 64, 96, 128), widths, "Actual artwork did not match the panel sizes")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
