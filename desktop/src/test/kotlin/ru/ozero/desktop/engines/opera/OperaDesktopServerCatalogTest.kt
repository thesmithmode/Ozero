package ru.ozero.desktop.engines.opera

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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
    fun `listing preserves escaped quotes and commas in quoted csv fields`() = runBlocking {
        val rows = catalog("quoted").list(OperaDesktopRegion.EU)

        assertEquals(1, rows.size)
        assertEquals("Europe, \"West\"", rows.single().countryName)
        assertEquals("eu.example", rows.single().host)
    }

    @Test
    fun `listing ignores malformed quoted rows and keeps valid rows`() = runBlocking {
        val rows = catalog("malformed-quoted-row").list(OperaDesktopRegion.EU)

        assertEquals(listOf("eu.example", "eu2.example"), rows.map { it.host })
    }

    @Test
    fun `listing without a CSV header returns an empty result`() = runBlocking {
        assertTrue(catalog("no-header").list(OperaDesktopRegion.EU).isEmpty())
    }

    @Test
    fun `nonzero listing process exit removes invocation directory`() {
        val catalog = catalog("exit-failure")

        assertThrows(IllegalStateException::class.java) { runBlocking { catalog.list(OperaDesktopRegion.EU) } }

        assertTrue(File(temp, "catalog").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `launch failure removes invocation directory`() {
        val catalog = catalog("valid") { throw IOException("fixture launch failed") }

        assertThrows(IOException::class.java) { runBlocking { catalog.list(OperaDesktopRegion.EU) } }

        assertTrue(File(temp, "catalog").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `overlong output line stops process and removes invocation directory`() {
        val catalog = catalog("overlong")

        assertThrows(IOException::class.java) { runBlocking { catalog.list(OperaDesktopRegion.EU) } }

        assertTrue(File(temp, "catalog").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `total output byte limit stops process even when individual lines are short`() {
        var launched: Process? = null
        val catalog = catalog("too-many-bytes") { builder ->
            startFixture(builder, "too-many-bytes").also { launched = it }
        }

        assertThrows(IOException::class.java) { runBlocking { catalog.list(OperaDesktopRegion.EU) } }

        assertFalse(requireNotNull(launched).isAlive)
        assertTrue(File(temp, "catalog").listFiles().orEmpty().isEmpty())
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
            "quoted" -> {
                println("country_code,country_name,host,ip_address,port")
                println("EU,\"Europe, \"\"West\"\"\",eu.example,192.0.2.8,443")
            }
            "malformed-quoted-row" -> {
                println("country_code,country_name,host,ip_address,port")
                println("EU,Europe,eu2.example,192.0.2.2,443")
                println("EU,\"unterminated,eu-bad.example,192.0.2.4,443")
                println("EU,Europe,eu.example,192.0.2.8,443")
            }
            "no-header" -> println("Opera runtime startup message")
            "too-many-bytes" -> System.out.write("x\n".repeat(1_100_000).toByteArray())
            "exit-failure" -> {
                println("country_code,country_name,host,ip_address,port")
                println("EU,Europe,eu.example,192.0.2.8,443")
                kotlin.system.exitProcess(2)
            }
            "overlong" -> {
                println("country_code,country_name,host,ip_address,port")
                repeat(16_385) { print('x') }
                println()
                Thread.sleep(TimeUnit.SECONDS.toMillis(10))
            }
            "sleep" -> Thread.sleep(TimeUnit.SECONDS.toMillis(10))
        }
    }
}
