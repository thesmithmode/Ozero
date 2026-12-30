package ru.ozero.enginescore

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ByeDpiPortableBackupTest {
    private val saved = ByeDpiSavedStrategy("00000000-0000-0000-0000-000000000001", "Example", "-F -s2", false, 1)

    @Test
    fun `portable commands and saved strategies retain the desktop contract`() {
        assertEquals(listOf("-F", "-s2"), ByeDpiPortableArguments.parseSavedCommand(saved.args))
        assertEquals(listOf(saved), ByeDpiSavedStrategies.decode(ByeDpiSavedStrategies.encode(listOf(saved))))
        assertThrows(IllegalArgumentException::class.java) {
            ByeDpiSavedStrategies.validate(listOf(saved.copy(args = "--daemon")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ByeDpiSavedStrategies.validate(listOf(saved, saved.copy(args = "-s3")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ByeDpiSavedStrategies.decode(JSONArray().put(JSONObject().put("id", saved.id)))
        }
    }

    @Test
    fun `invalid strategy fields and duplicate commands are rejected`() {
        val invalid = listOf(
            saved.copy(id = "invalid"),
            saved.copy(name = " padded"),
            saved.copy(name = "x".repeat(81)),
            saved.copy(name = "bad\nname"),
            saved.copy(addedAtMillis = 0),
            saved.copy(args = " -s2"),
        )
        invalid.forEach { entry ->
            assertThrows(IllegalArgumentException::class.java) { ByeDpiSavedStrategies.validate(listOf(entry)) }
        }
        val duplicateCommand = saved.copy(id = "00000000-0000-0000-0000-000000000002")
        assertThrows(IllegalArgumentException::class.java) {
            ByeDpiSavedStrategies.validate(listOf(saved, duplicateCommand))
        }
        val entries = (1..ByeDpiSavedStrategies.MAX_ENTRIES + 1).map { index ->
            saved.copy(id = "00000000-0000-0000-0000-${index.toString().padStart(12, '0')}", args = "-s$index")
        }
        ByeDpiSavedStrategies.validate(entries.dropLast(1))
        assertThrows(IllegalArgumentException::class.java) { ByeDpiSavedStrategies.validate(entries) }
    }

    @Test
    fun `invalid strategy JSON shape and timestamp are rejected`() {
        val row = ByeDpiSavedStrategies.encode(listOf(saved)).getJSONObject(0)
        row.put("extra", true)
        assertThrows(IllegalArgumentException::class.java) {
            ByeDpiSavedStrategies.decode(JSONArray().put(row))
        }
        row.remove("extra")
        row.put("addedAt", 1.5)
        assertThrows(IllegalArgumentException::class.java) {
            ByeDpiSavedStrategies.decode(JSONArray().put(row))
        }
        val entries = (1..ByeDpiSavedStrategies.MAX_ENTRIES + 1).map { index ->
            saved.copy(id = "00000000-0000-0000-0000-${index.toString().padStart(12, '0')}", args = "-s$index")
        }
        val validRows = ByeDpiSavedStrategies.encode(entries.dropLast(1))
        val extraRow = ByeDpiSavedStrategies.encode(entries.takeLast(1)).getJSONObject(0)
        assertThrows(IllegalArgumentException::class.java) { ByeDpiSavedStrategies.decode(validRows.put(extraRow)) }
    }
}
