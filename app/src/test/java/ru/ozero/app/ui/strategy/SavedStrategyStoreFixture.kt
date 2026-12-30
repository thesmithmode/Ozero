package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files

abstract class SavedStrategyStoreFixture {
    protected lateinit var tempDir: File
    protected lateinit var store: FileSavedStrategyStore

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("saved_strategy_test").toFile()
        store = FileSavedStrategyStore(tempDir)
    }

    @AfterEach
    fun tearDown() {
        tempDir.deleteRecursively()
    }
}
