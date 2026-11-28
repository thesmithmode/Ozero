package ru.ozero.engineopera

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class OperaProxyServerCatalogTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `server listing discards credential preamble and sorts successful latency first`() = runTest {
        val binary = File(temp, "opera-list").apply {
            writeText(
                """#!/bin/sh
                |echo 'Proxy login: do-not-store'
                |echo 'Proxy password: do-not-store-either'
                |echo 'country_code,country_name,host,ip_address,port,speed_ms,speed_status'
                |echo 'EU,Europe,eu1.sec-tunnel.com,192.0.2.2,443,110,ok'
                |echo 'EU,Europe,eu2.sec-tunnel.com,192.0.2.1,443,,timeout'
                |echo 'EU,Europe,eu3.sec-tunnel.com,192.0.2.3,443,42,ok'
                |echo 'EU,Europe,eu4.sec-tunnel.com,192.0.2.3,443,55,ok'
                """.trimMargin(),
            )
            check(setExecutable(true))
        }
        val catalog = SubprocessOperaProxyServerCatalog(binary, File(temp, "catalog"))

        val servers = catalog.list(OperaRegion.EU)

        assertEquals(
            listOf("eu3.sec-tunnel.com", "eu4.sec-tunnel.com", "eu1.sec-tunnel.com", "eu2.sec-tunnel.com"),
            servers.map { it.host },
        )
        assertEquals(listOf(42L, 55L, 110L, null), servers.map { it.latencyMs })
        assertEquals("192.0.2.3:443", servers.first().address)
    }
}
