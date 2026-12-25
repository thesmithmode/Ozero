package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

internal class LocalStrategyMetadataStrictReadTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `explicit portable active built-in pin and nullable title values survive strict reopening`() {
        val domain = DomainList("fixture", "Local list", listOf("example.invalid"), isActive = false, isBuiltIn = true)
        val saved = SavedStrategy("fixture", "fixture-metadata", null, isPinned = true, addedAt = 1)
        FileDomainListStore(directory.toFile()).save(listOf(domain))
        FileSavedStrategyStore(directory.toFile()).save(listOf(saved))
        assertEquals(listOf(domain), FileDomainListStore(directory.toFile()).loadForBackup())
        assertEquals(listOf(saved), FileSavedStrategyStore(directory.toFile()).loadForBackup())
        // Explicit JSON null is also a valid absent title in a legacy readable file.
        val legacy = """[{"id":"fixture","command":"fixture-metadata","name":null,"isPinned":true,"addedAt":1}]"""
        Files.write(directory.resolve("saved_strategies.json"), legacy.toByteArray(Charsets.UTF_8))
        assertEquals(listOf(saved), FileSavedStrategyStore(directory.toFile()).loadForBackup())
    }

    @ParameterizedTest
    @ValueSource(strings = ["domain-active", "domain-builtin", "saved-pin", "domain-object", "saved-object"])
    fun `well formed JSON with malformed user choice types or collection shape is not an empty backup`(fault: String) {
        val domainFile = directory.resolve("domain_lists.json")
        val savedFile = directory.resolve("saved_strategies.json")
        val (file, raw, read) = when (fault) {
            "domain-active" -> Triple(
                domainFile,
                """[{"id":"fixture","name":"Local list","domains":["example.invalid"],"isActive":"false"}]""",
                { FileDomainListStore(directory.toFile()).loadForBackup() },
            )
            "domain-builtin" -> Triple(
                domainFile,
                """[{"id":"fixture","name":"Local list","domains":["example.invalid"],"isBuiltIn":1}]""",
                { FileDomainListStore(directory.toFile()).loadForBackup() },
            )
            "saved-pin" -> Triple(
                savedFile,
                """[{"id":"fixture","command":"fixture-metadata","isPinned":"true"}]""",
                { FileSavedStrategyStore(directory.toFile()).loadForBackup() },
            )
            "domain-object" -> Triple(
                domainFile, """{"records":[]}""",
                { FileDomainListStore(directory.toFile()).loadForBackup() },
            )
            else -> Triple(
                savedFile, """{"records":[]}""",
                { FileSavedStrategyStore(directory.toFile()).loadForBackup() },
            )
        }
        Files.write(file, raw.toByteArray(Charsets.UTF_8))
        val before = Files.readAllBytes(file)
        val expected = if (fault.endsWith("-object")) IOException::class.java else IllegalArgumentException::class.java
        assertThrows(expected) { read() }
        assertArrayEquals(before, Files.readAllBytes(file))
    }

    @ParameterizedTest
    @ValueSource(strings = ["---------", "r--------"])
    fun `unreachable existing metadata cannot become an empty selected export`(permissions: String) {
        val parent = Files.createDirectory(directory.resolve("held"))
        val domainFile = parent.resolve("domain_lists.json")
        val savedFile = parent.resolve("saved_strategies.json")
        val domains = listOf(DomainList("fixture", "Local list", listOf("example.invalid")))
        val saved = listOf(SavedStrategy("fixture", "fixture-metadata", addedAt = 1))
        val domainStore = FileDomainListStore(parent.toFile())
        val savedStore = FileSavedStrategyStore(parent.toFile())
        domainStore.save(domains)
        savedStore.save(saved)
        val beforeDomains = Files.readAllBytes(domainFile)
        val beforeSaved = Files.readAllBytes(savedFile)
        assumeTrue(Files.getFileAttributeView(parent, PosixFileAttributeView::class.java) != null)
        val previous = Files.getPosixFilePermissions(parent)
        try {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString(permissions))
            assumeFalse(domainFile.toFile().exists(), "requires ordinary search permission")
            assumeFalse(savedFile.toFile().exists(), "requires ordinary search permission")
            val entries = parent.toFile().list()?.toSet()
            if (permissions.startsWith("r")) {
                val expected = setOf(domainFile.fileName.toString(), savedFile.fileName.toString())
                assumeTrue(entries?.containsAll(expected) == true)
            } else {
                assumeTrue(entries == null)
            }
            assertThrows(IOException::class.java) { domainStore.loadForBackup() }
            assertThrows(IOException::class.java) { savedStore.loadForBackup() }
        } finally {
            Files.setPosixFilePermissions(parent, previous)
        }
        assertArrayEquals(beforeDomains, Files.readAllBytes(domainFile))
        assertArrayEquals(beforeSaved, Files.readAllBytes(savedFile))
        assertEquals(domains, domainStore.loadForBackup())
        assertEquals(saved, savedStore.loadForBackup())
    }
}
