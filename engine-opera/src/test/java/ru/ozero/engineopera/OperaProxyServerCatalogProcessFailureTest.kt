package ru.ozero.engineopera

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class OperaProxyServerCatalogProcessFailureTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `catalog rejects unavailable binary and unusable working directory`() = runTest {
        val missing = File(temp, "missing")
        assertTrue(
            runCatching {
                SubprocessOperaProxyServerCatalog(missing, File(temp, "catalog-missing")).list(OperaRegion.EU)
            }
                .exceptionOrNull() is IllegalStateException,
        )

        val binary = script("exit 0")
        val notDirectory = File(temp, "not-a-directory").apply { writeText("file") }
        assertTrue(
            runCatching { SubprocessOperaProxyServerCatalog(binary, notDirectory).list(OperaRegion.EU) }
                .exceptionOrNull() is IllegalStateException,
        )
    }

    @Test
    fun `catalog removes invocation directory when process launch fails`() = runTest {
        val binary = File(temp, "bad-interpreter").apply {
            writeText("#!/missing/interpreter\nexit 0\n")
            check(setExecutable(true))
        }
        val workDir = File(temp, "catalog-launch")

        val error = runCatching { SubprocessOperaProxyServerCatalog(binary, workDir).list(OperaRegion.EU) }
            .exceptionOrNull()
        assertTrue(error is IOException)

        assertEquals(emptyList<String>(), workDir.list()?.toList())
    }

    @Test
    fun `catalog reports nonzero exit and times out while cleaning invocation directory`() = runTest {
        val nonzero = script(
            "echo 'country_code,country_name,host,ip_address,port,speed_ms,speed_status'\n" +
                "echo 'EU,Europe,eu1.sec-tunnel.com,192.0.2.1,443,25,ok'\n" +
                "exit 7",
        )
        val nonzeroWorkDir = File(temp, "catalog-nonzero")
        val exitError = runCatching {
            SubprocessOperaProxyServerCatalog(nonzero, nonzeroWorkDir).list(OperaRegion.EU)
        }.exceptionOrNull()
        assertTrue(exitError is IOException)
        assertEquals(emptyList<String>(), nonzeroWorkDir.list()?.toList())

        val slow = script("sleep 10")
        val timeoutWorkDir = File(temp, "catalog-timeout")
        val timeoutError = runCatching {
            SubprocessOperaProxyServerCatalog(slow, timeoutWorkDir, timeoutMs = 30).list(OperaRegion.EU)
        }.exceptionOrNull()
        assertTrue(timeoutError is IOException)
        assertEquals(emptyList<String>(), timeoutWorkDir.list()?.toList())
    }

    private fun script(body: String): File = File(temp, "catalog-${System.nanoTime()}").apply {
        writeText("#!/bin/sh\n$body\n")
        check(setExecutable(true))
    }

    @Test
    fun `non executable binary fails before creating a catalog directory`() = runTest {
        val binary = File(temp, "non-executable").apply { writeText("data") }
        val work = File(temp, "catalog")

        val failure = runCatching { SubprocessOperaProxyServerCatalog(binary, work).list(OperaRegion.EU) }

        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        assertTrue(!work.exists())
    }
}
