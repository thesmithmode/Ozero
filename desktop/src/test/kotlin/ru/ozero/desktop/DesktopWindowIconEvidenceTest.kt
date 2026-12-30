package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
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
            module = runpy.run_path(sys.argv[1])
            frames = module["net_wm_icon_frames"](json.load(sys.stdin))
            matches = module["ozero_icon_matches"](frames)
            print(json.dumps({
                "sizes": [item[0] for item in matches],
                "reference_sizes": [
                    width for width, height, pixels in frames
                    if width == height and width in module["OZERO_ICON_SHA256"]
                    and module["ozero_icon_hash"](pixels) == module["OZERO_ICON_SHA256"][width]
                ],
                "diagnostics": module["ozero_icon_diagnostic_lines"](frames),
                "hashes": module["ozero_icon_hash_lines"](frames),
                "lower_levels": [
                    [width, [sum(
                        1 for index, pixel in enumerate(pixels)
                        if height * 68 <= (index // width) * 100 < height * 90
                        and pixel >> 24 >= 240
                        and min((pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255) >= level
                    ) for level in (50, 100, 150, 200, 220)]]
                    for width, height, pixels in frames
                ],
            }))
        """.trimIndent()
        val process = ProcessBuilder("/usr/bin/python3", "-I", "-B", "-c", program, script.toString())
            .redirectErrorStream(true)
            .start()
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload.toString()) }
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Artwork comparator did not finish")
            assertTrue(process.exitValue() == 0, "Artwork comparator failed")
            val result = JSONObject(process.inputStream.bufferedReader().use { it.readText() })
            val sizes = result.getJSONArray("sizes")
            val widths = (0 until sizes.length()).map(sizes::getInt).toSet()
            val references = result.getJSONArray("reference_sizes")
            val referenceWidths = (0 until references.length()).map(references::getInt).toSet()
            val diagnostics = result.getJSONArray("diagnostics")
            val details = (0 until diagnostics.length()).joinToString("\n") { diagnostics.getString(it) }
            val hashes = result.getJSONArray("hashes")
            val fingerprints = (0 until hashes.length()).joinToString("\n") { hashes.getString(it) }
            val lowerLevels = result.getJSONArray("lower_levels")
            val brightness = (0 until lowerLevels.length()).joinToString("\n") { index ->
                val frame = lowerLevels.getJSONArray(index)
                val size = frame.getInt(0)
                val levels = frame.getJSONArray(1)
                "OZERO_ICON_LOWER width=$size height=$size levels=" +
                    (0 until levels.length()).joinToString(",") { levels.getInt(it).toString() }
            }
            assertTrue(
                widths.size >= 2 && widths.any { it >= 64 },
                "Actual artwork did not match:\n$details\n$brightness\n$fingerprints",
            )
            assertEquals(setOf(24, 32, 48, 64, 96, 128), referenceWidths, fingerprints)
            assertTrue(widths.containsAll(referenceWidths), "Reference artwork did not match:\n$details")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
