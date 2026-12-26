package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.engines.singbox.REGION_PROBE_BLOCK
import ru.ozero.desktop.engines.singbox.REGION_PROBE_HOST
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.IOException
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

internal sealed interface LinuxPolicyProbeResult {
    data class Verified(val info: DesktopIpInfo) : LinuxPolicyProbeResult {
        override fun toString(): String = "Verified"
    }

    data class Failed(val message: String, val reason: Reason? = null) : LinuxPolicyProbeResult

    enum class Reason(val code: String) {
        DNS("dns"),
        TLS("tls"),
        HTTP("http"),
        NETWORK("network"),
        TIMEOUT("timeout"),
        MIXED("mixed"),
        CHECKER("checker"),
        CHECKER_CA("checker_ca"),
        PROCESS_TIMEOUT("process_timeout"),
        ROUTE("route"),
    }
    enum class UnavailableKind {
        CHECKER_UNAVAILABLE,
        TUNNEL_TRAFFIC_CONFIRMED,
        PROBE_ENDPOINTS_UNREACHABLE,
        REGIONAL_RULE_AMBIGUOUS,
    }

    data class Unavailable(
        val message: String,
        val kind: UnavailableKind = UnavailableKind.CHECKER_UNAVAILABLE,
        val reason: Reason? = null,
    ) : LinuxPolicyProbeResult
}

internal class LinuxPolicyTunReadiness(
    private val launch: (List<String>) -> Process = ::startLinuxPolicyProbe,
    private val timeoutMillis: Long = 20_000L,
    private val probeProgram: () -> String? = { LINUX_POLICY_PROBE },
    private val deviceIdentity: () -> Pair<String, Int>? = ::policyDeviceIdentity,
    private val inspectDns: (String) -> JSONObject = { LinuxHelperSessionBroker.dnsInspection.inspect(it, 3_000) },
) {
    suspend fun verify(
        policy: DesktopRoutingPolicy,
        engineId: String,
        dnsServerAddress: String = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
    ): LinuxPolicyProbeResult {
        val endpoints = HOSTS.filter { policy.allowsProbe(it, engineId) }
        if (endpoints.isEmpty()) {
            val blockedByRegion = policy.rules.any { it.id == REGION_PROBE_BLOCK }
            val reason = if (blockedByRegion) {
                "Региональное правило может направить проверку напрямую. В разделе «Маршрутизация» " +
                    "добавьте выше него правило для домена $REGION_PROBE_HOST с действием «Текущий движок»."
            } else {
                "Правила маршрутизации не позволяют проверить доступ в интернет."
            }
            val kind = if (blockedByRegion) {
                LinuxPolicyProbeResult.UnavailableKind.REGIONAL_RULE_AMBIGUOUS
            } else {
                LinuxPolicyProbeResult.UnavailableKind.CHECKER_UNAVAILABLE
            }
            return LinuxPolicyProbeResult.Unavailable(reason, kind)
        }
        val program = probeProgram() ?: return unavailable(LinuxPolicyProbeResult.Reason.CHECKER)
        return withTimeoutOrNull(timeoutMillis) {
            runInterruptible(Dispatchers.IO) {
                try {
                    val receipt = dnsReceipt(dnsServerAddress)
                    val command = listOf(
                        "/usr/bin/python3", "-I", "-S", "-B", "-c", program,
                        RoutePlan.SINGBOX_LINUX_INTERFACE,
                        RoutePlan.SINGBOX_TUN_ADDRESSES.first().substringBefore('/'),
                        SingboxPolicyTunConfig.FAKEIP_INET4_RANGE,
                        dnsServerAddress,
                    ) + listOfNotNull(receipt?.argument) + endpoints
                    execute(command, receipt, dnsServerAddress)
                } catch (_: IOException) {
                    unavailable(LinuxPolicyProbeResult.Reason.CHECKER)
                } catch (_: SecurityException) {
                    unavailable(LinuxPolicyProbeResult.Reason.CHECKER)
                } catch (_: JSONException) {
                    unavailable(LinuxPolicyProbeResult.Reason.CHECKER)
                }
            }
        } ?: unavailable(LinuxPolicyProbeResult.Reason.PROCESS_TIMEOUT)
    }

    private fun execute(command: List<String>, receipt: DnsReceipt?, resolver: String): LinuxPolicyProbeResult {
        val process = launch(command)
        try {
            process.outputStream.close()
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                return unavailable(LinuxPolicyProbeResult.Reason.PROCESS_TIMEOUT)
            }
            if (process.exitValue() != 0) return unavailable(LinuxPolicyProbeResult.Reason.CHECKER)
            val bytes = process.inputStream.readNBytes(MAX_BYTES + 1)
            if (bytes.size > MAX_BYTES) return unavailable(LinuxPolicyProbeResult.Reason.CHECKER)
            val response = JSONObject(bytes.toString(Charsets.UTF_8))
            return when (response.getString("status")) {
                "ok" -> verified(response)
                "nft-ok" -> {
                    val after = if (receipt != null) dnsReceipt(resolver) else null
                    if (receipt != null && after != null && receipt.value.similar(after.value)) {
                        verified(response)
                    } else {
                        unverifiedDns()
                    }
                }
                "route" -> LinuxPolicyProbeResult.Failed(
                    "Системный маршрут не проходит через туннель Ozero.", LinuxPolicyProbeResult.Reason.ROUTE,
                )
                "dns" -> LinuxPolicyProbeResult.Failed(
                    "Системный DNS не работает через туннель Ozero.", LinuxPolicyProbeResult.Reason.DNS,
                )
                "egress" -> unverifiedDns()
                "endpoints" -> LinuxPolicyProbeResult.Unavailable(
                    "Проверочные HTTPS-серверы недоступны через этот движок.",
                    LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
                    probeReason(response),
                )
                else -> unavailable(probeReason(response))
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    private fun unavailable(reason: LinuxPolicyProbeResult.Reason) = LinuxPolicyProbeResult.Unavailable(
        "Не удалось подтвердить доступ в интернет через туннель.", reason = reason,
    )

    private fun probeReason(response: JSONObject): LinuxPolicyProbeResult.Reason =
        LinuxPolicyProbeResult.Reason.entries.firstOrNull {
            it.code == response.optString("reason") && it !in KOTLIN_ONLY_REASONS
        } ?: LinuxPolicyProbeResult.Reason.CHECKER

    private fun verified(response: JSONObject) = LinuxPolicyProbeResult.Verified(
        DesktopIpInfo(
            ip = response.getString("ip"),
            country = response.optString("country").ifBlank { null },
            countryCode = response.optString("countryCode").ifBlank { null },
            city = response.optString("city").ifBlank { null },
        ),
    )

    private fun unverifiedDns() = LinuxPolicyProbeResult.Unavailable(
        "Трафик через туннель подтверждён. Системный DNS не удалось проверить.",
        LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED,
        LinuxPolicyProbeResult.Reason.DNS,
    )

    private fun dnsReceipt(resolver: String): DnsReceipt? {
        return try {
            val (id, index) = deviceIdentity() ?: return null
            val value = inspectDns(id)
            val keys = setOf(
                "leaseId", "routeId", "classifierId", "ifIndex", "pid", "startTicks", "resolver",
                "guardFingerprint", "guardHandle", "configFingerprint", "nssFingerprint", "parentFingerprint",
            )
            check(value.keys().asSequence().toSet() == keys)
            check(value.getString("leaseId") == id && value.getInt("ifIndex") == index && index > 0)
            check(value.getString("resolver") == resolver)
            for (key in listOf("routeId", "classifierId")) {
                val text = value.getString(key)
                check(UUID.fromString(text).toString() == text)
            }
            for (key in listOf("guardFingerprint", "configFingerprint", "parentFingerprint")) {
                check(value.getString(key).matches(Regex("[a-f0-9]{64}")))
            }
            check(value.getString("nssFingerprint").let { it == "none" || it.matches(Regex("[a-f0-9]{64}")) })
            check(value.getLong("pid") > 0 && value.getLong("startTicks") >= 0 && value.getLong("guardHandle") > 0)
            DnsReceipt(
                JSONObject(value.toString()),
                "--static-proof=$id:$index:${value.getString("configFingerprint")}",
            )
        } catch (failure: Exception) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            null
        }
    }

    private class DnsReceipt(val value: JSONObject, val argument: String)

    private companion object {
        val HOSTS = listOf("ipapi.co", "ifconfig.co", "www.cloudflare.com", "api.ipify.org")
        const val MAX_BYTES = 4096
        val KOTLIN_ONLY_REASONS = setOf(
            LinuxPolicyProbeResult.Reason.PROCESS_TIMEOUT, LinuxPolicyProbeResult.Reason.ROUTE,
        )
    }
}

private fun policyDeviceIdentity(): Pair<String, Int>? {
    val name = RoutePlan.SINGBOX_LINUX_INTERFACE
    val alias = Files.readString(Path.of("/sys/class/net", name, "ifalias")).trim()
    val id = alias.removePrefix("Ozero sing-box ")
    if (alias != "Ozero sing-box $id" || UUID.fromString(id).toString() != id) return null
    val index = NetworkInterface.getByName(name)?.index ?: return null
    return id to index
}

private fun startLinuxPolicyProbe(command: List<String>): Process =
    ProcessBuilder(command).apply {
        redirectError(ProcessBuilder.Redirect.DISCARD)
        environment().clear()
        environment()["PATH"] = "/usr/sbin:/usr/bin"
        environment()["LC_ALL"] = "C"
    }.start()

internal fun DesktopRoutingPolicy.allowsProbe(host: String, engineId: String): Boolean {
    if (defaultAction != DesktopRoutingAction.ENGINE || defaultEngineId != null && defaultEngineId != engineId) {
        return false
    }
    return rules.none { rule ->
        rule.enabled &&
            (rule.action != DesktopRoutingAction.ENGINE || rule.engineId != null && rule.engineId != engineId) &&
            rule.couldMatch(host)
    }
}

private fun DesktopRoutingRule.couldMatch(host: String): Boolean {
    val domain = host in domains
    val suffix = domainSuffixes.any { host == it || host.endsWith(".$it") }
    val processSelector = processNames.isNotEmpty() || processPaths.isNotEmpty()
    val destination = domain || suffix || ipCidrs.isNotEmpty()
    return when (matchMode) {
        DesktopRoutingMatchMode.ALL -> destination || domains.isEmpty() && domainSuffixes.isEmpty()
        DesktopRoutingMatchMode.ANY -> destination || processSelector
    }
}
