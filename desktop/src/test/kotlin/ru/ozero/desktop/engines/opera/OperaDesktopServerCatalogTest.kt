package ru.ozero.desktop.engines.opera

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaDesktopServerCatalogTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `listing accepts only validated endpoints from fixture csv`() = runBlocking {
        val catalog = catalog("valid")

        val rows = catalog.list(OperaDesktopRegion.EU)

        assertEquals(listOf("eu1.example", "eu2.example"), rows.map { it.host })
        assertEquals(listOf("192.0.2.1:443", "192.0.2.2:8443"), rows.map { it.address })
    }

    @Test
    fun `catalog output row limit rejects oversized local fixture`() {
        val catalog = catalog("too-many")

        assertThrows(IOException::class.java) { runBlocking { catalog.list(OperaDesktopRegion.EU) } }
    }

    @Test
    fun `listing timeout kills fixture process before returning`() {
        var launched: Process? = null
        val catalog = catalog("sleep", timeoutMs = 100L) { builder ->
            startFixture(builder, "sleep").also { launched = it }
        }

        assertThrows(IllegalStateException::class.java) { runBlocking { catalog.list(OperaDesktopRegion.EU) } }
        assertFalse(requireNotNull(launched).isAlive)
    }

    private fun catalog(
        scenario: String,
        timeoutMs: Long = 5_000L,
        launcher: ((ProcessBuilder) -> Process)? = null,
    ): OperaDesktopServerCatalog {
        val binary = File(temp, "fake-opera").apply { writeText("fixture") }
        val root = File(temp, "catalog")
        return OperaDesktopServerCatalog(
            binary = binary,
            workDir = root,
            timeoutMs = timeoutMs,
            processLauncher = launcher ?: { builder -> startFixture(builder, scenario) },
        )
    }

    private fun startFixture(builder: ProcessBuilder, scenario: String): Process {
        val javaName = if (System.getProperty("os.name").contains("windows", ignoreCase = true)) "java.exe" else "java"
        val java = File(System.getProperty("java.home"), "bin/$javaName")
        return ProcessBuilder(
            java.absolutePath,
            "-cp",
            System.getProperty("java.class.path"),
            OperaCatalogFixtureProcess::class.java.name,
            scenario,
        ).directory(builder.directory()).redirectErrorStream(true).start()
    }
}

object OperaCatalogFixtureProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.single()) {
            "valid" -> {
                println("catalog ready")
                println("country_code,country_name,host,ip_address,port,speed_ms")
                println("EU,Europe,eu2.example,192.0.2.2,8443,")
                println("EU,Europe,bad.example,999.0.0.1,443,")
                println("EU,Europe,invalid.example,192.0.2.3,70000,")
                println("EU,Europe,bad/host,192.0.2.4,443,")
                println("EU,Europe,eu1.example,192.0.2.1,443,")
                println("EU,Europe,eu1.example,192.0.2.1,443,")
            }
            "too-many" -> {
                println("country_code,country_name,host,ip_address,port")
                repeat(2_001) { index -> println("EU,Europe,server$index.example,192.0.2.1,443") }
            }
            "sleep" -> Thread.sleep(TimeUnit.SECONDS.toMillis(10))
        }
    }
}
