package ru.ozero.desktop.engines.gfvpn

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.ImportedXhttpProfileCodec
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxsubscription.parser.RawShareLinksParser

class XhttpSyntheticDistributionTest {
    @Test
    fun `distribution survives shared import and xray configuration`(reporter: TestReporter, @TempDir temp: Path) {
        assertAll(
            listOf(Triple("CP-005", 27, 22), Triple("CP-024", 251, 69)).map { (group, total, xhttp) ->
                Executable {
                    val source = fixture(group, total, xhttp)
                    var observations: List<XhttpGroupProfile>? = null
                    val accepted = mutableSetOf<String>()
                    val batch = XhttpBatchStatus()
                    try {
                        val parsed = RawShareLinksParser.parseSubscription(source.joinToString("\n"))
                        val beans = parsed.filterIsInstance<VLESSBean>()
                            .filter { it.type in setOf("xhttp", "splithttp") }
                        val observed = beans.map { bean ->
                            XhttpGroupProfile(
                                ImportedXhttpProfileCodec.identity(ImportedXhttpProfileCodec.encode(bean)),
                                bean.serverAddress,
                                bean.serverPort,
                            )
                        }
                        observations = observed
                        assertAll(
                            listOf(
                                Executable { assertEquals(total, parsed.size) },
                                Executable { assertEquals(xhttp, beans.size) },
                                Executable {
                                    val endpoints = observed.map { it.address to it.port }.toSet().size
                                    assertEquals(if (group == "CP-005") 2 else 67, endpoints)
                                },
                                Executable { assertEquals(xhttp, observed.map { it.identity }.toSet().size) },
                                Executable {
                                    val auto = beans.count { it.splithttpMode == "auto" }
                                    assertEquals(if (group == "CP-005") 12 else 0, auto)
                                },
                                Executable {
                                    val withExtra = beans.count { it.splithttpExtra.isNotEmpty() }
                                    assertEquals(if (group == "CP-005") 0 else 13, withExtra)
                                },
                            ) + beans.map { bean ->
                                Executable {
                                    ImportedXhttpXrayConfig.build(bean, 12345, SocksCredentials("u", "p"))
                                }
                            },
                        )
                        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
                            System.getenv("GITHUB_ACTIONS") == "true"
                        ) {
                            batch.check { validateBatch(group, beans, temp) }
                            accepted += observed.map { it.identity }
                        }
                    } finally {
                        val report = XhttpGroupReport(total, observations, accepted, accepted, emptySet(), emptySet())
                        reporter.publishEntry(group, "synthetic scope=xhttp $report")
                        println(report.diagnostic(group))
                        println(batch.diagnostic(group))
                    }
                }
            },
        )
    }

    private fun validateBatch(group: String, beans: List<VLESSBean>, temp: Path) {
        val binary = requireNotNull(GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray"))
        val configs = beans.map { JSONObject(ImportedXhttpXrayConfig.build(it, 12345, SocksCredentials("u", "p"))) }
        val outbounds = JSONArray()
        configs.forEachIndexed { index, config ->
            outbounds.put(config.getJSONArray("outbounds").getJSONObject(0).put("tag", "proxy-$index"))
        }
        val config = temp.resolve("$group.json")
        val log = temp.resolve("$group.log")
        Files.writeString(config, configs.first().put("outbounds", outbounds).toString())
        val process = ProcessBuilder(binary.toString(), "run", "-test", "-c", config.toString())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
            error("Xray validation timed out")
        }
        assertEquals(0, process.exitValue(), Files.readString(log))
    }

    private fun fixture(group: String, total: Int, xhttp: Int): List<String> {
        val id = "12345678-1234-1234-1234-123456789abc"
        return List(total) { index ->
            if (index >= xhttp) {
                "vless://$id@127.0.0.1:${20000 + index}?security=tls#ordinary$index"
            } else {
                val port = 10000 + if (group == "CP-005") index % 2 else index % 67
                val mode = if (group == "CP-005" && index < 12) "auto" else "stream-one"
                val extra = if (group == "CP-024" && index < 13) "&extra=%7B%22noSSEHeader%22%3Atrue%7D" else ""
                "vless://$id@127.0.0.1:$port?type=xhttp&security=tls&mode=$mode&path=%2F$index$extra#node$index"
            }
        }
    }
}
