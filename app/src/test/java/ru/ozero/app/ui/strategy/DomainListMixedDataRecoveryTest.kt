package ru.ozero.app.ui.strategy

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class DomainListMixedDataRecoveryTest {
    @Test
    fun `backup rejects mixed domain values without changing source and accepts a deliberate replacement`() {
        val directory = Files.createTempDirectory("domain-mixed-recovery").toFile()
        try {
            val file = File(directory, "domain_lists.json")
            val store = FileDomainListStore(directory)
            val replacement = listOf(DomainList("recovered", "Recovered", listOf("safe.example")))
            val invalidValues = listOf("7", "true", "null", "[\"nested.example\"]", "{\"host\":\"nested.example\"}")

            invalidValues.forEach { invalid ->
                val source = """
                    [
                      {"id":"first","name":"First","domains":["valid.example",$invalid]},
                      {"id":"second","name":"Second","domains":["other.example"]}
                    ]
                """.trimIndent()
                file.writeText(source)

                assertFails { store.loadForBackup() }
                assertEquals(source, file.readText())

                store.save(replacement)
                assertEquals(replacement, FileDomainListStore(directory).loadForBackup())
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
