package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.urnetwork.URNETWORK_MTU
import ru.ozero.desktop.engines.urnetwork.URNETWORK_TUN_ADDRESSES
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteInputs
import org.json.JSONArray

/** Real installed helper and JVM TUN attachment; no URnetwork SDK login, provider or external DNS. */
internal object InstalledLinuxUrnetworkPreparationSmoke {
    private const val TUN = "ozero-urnet"
    private const val IPV4 = "192.0.2.2"
    private const val IPV6 = "2001:db8::2"
    private val required = setOf("api.bringyour.com", "connect.bringyour.com")

    fun exercise(dependencies: RunDependencies) {
        // The caller has already admitted the disposable, no-default-route policy lab.
        InstalledLinuxPolicyTunSmoke.requireIsolatedLab(dependencies)
        val before = networkSnapshot(dependencies::ip)
        check(tunDescriptors().isEmpty())
        val storage = Files.createTempDirectory("ozero-installed-urnet-")
        try {
            verifyRefusalAndFailedResolution(dependencies, storage, before)
            val adapter = UrnetworkDesktopHostAdapter(
                storageDirectory = storage,
                appVersion = "installed-smoke",
                endpointResolver = { host -> if (host in required) listOf(IPV4, IPV6) else emptyList() },
            )
            val first = verifyPreparedCycle(adapter, dependencies, before, ipv6Enabled = true)
            val second = verifyPreparedCycle(adapter, dependencies, before, ipv6Enabled = false)
            check(first != second) { "URnetwork reused an earlier helper lease identity" }
            println("OZERO_INSTALLED_URNETWORK_TUN_PREPARATION_RECONNECT_OK")
        } finally {
            // No SDK session is opened and the synthetic resolver cannot write storage.
            Files.deleteIfExists(storage)
        }
    }

    private fun verifyPreparedCycle(
        adapter: UrnetworkDesktopHostAdapter,
        dependencies: RunDependencies,
        before: List<String>,
        ipv6Enabled: Boolean,
    ): String {
        val target = adapter.prepareEgressTarget(termsAccepted = true, ipv6Enabled = ipv6Enabled)
        val identity = target.use {
            requireAttached(dependencies)
            val metadata = target.metadata
            check(metadata.interfaceName == TUN && metadata.addresses == URNETWORK_TUN_ADDRESSES)
            check(metadata.mtu == URNETWORK_MTU)
            check(metadata.controlPlaneEndpoints.map { endpoint -> endpoint.hostname }.toSet() == required)
            val expected = listOf(IPV4, IPV6).take(if (ipv6Enabled) 2 else 1).map { literal ->
                val address = RouteInputs.ip(literal)
                "${address.literal}/${address.prefixBits}"
            }.toSet()
            check(metadata.bypassRoutes.toSet() == expected)
            // No provider login: missing classifier routes must be refused
            // before the native session factory can run.
            check(runCatching { target.start(emptyList()) }.exceptionOrNull() is IllegalArgumentException)
            check(target.currentState == UrnetworkDesktopEgressTarget.State.PREPARED && !target.isReady)
            if (ipv6Enabled) verifyDuplicateDenied(adapter, dependencies)
            requireAttached(dependencies)
            checkNotNull(metadata.parentHelperLeaseId)
        }
        check(target.currentState == UrnetworkDesktopEgressTarget.State.STOPPED)
        target.close()
        requireRetired(dependencies, before)
        return identity
    }

    private fun verifyRefusalAndFailedResolution(
        dependencies: RunDependencies,
        storage: Path,
        before: List<String>,
    ) {
        val expected = IOException("controlled resolver failure after TUN attachment")
        val resolverInvoked = AtomicBoolean(false)
        val resolved = AtomicBoolean(false)
        val verifyLock = Any()
        val adapter = UrnetworkDesktopHostAdapter(
            storageDirectory = storage,
            appVersion = "installed-smoke",
            endpointResolver = { host ->
                resolverInvoked.set(true)
                if (host in required) {
                    synchronized(verifyLock) {
                        if (!resolved.get()) {
                            requireAttached(dependencies)
                            resolved.set(true)
                        }
                    }
                    throw expected
                }
                emptyList()
            },
        )
        val denied = runCatching { adapter.prepareEgressTarget(termsAccepted = false) }
        denied.getOrNull()?.use { error("URnetwork prepared a tunnel before accepting terms") }
        check(denied.exceptionOrNull() is IllegalArgumentException && !resolverInvoked.get())
        requireRetired(dependencies, before)
        val failed = runCatching { adapter.prepareEgressTarget(termsAccepted = true) }
        failed.getOrNull()?.use { error("URnetwork ignored the controlled resolver failure") }
        val failure = failed.exceptionOrNull()
        check(
            resolved.get() &&
                failure is RouteConfigurationException &&
                failure.message == "Could not resolve an explicit upstream hostname" &&
                failure.cause === expected,
        ) { "URnetwork lost the original post-attachment startup failure" }
        requireRetired(dependencies, before)
        println("OZERO_INSTALLED_URNETWORK_TUN_FAILED_PREPARATION_CLEANUP_OK")
    }

    private fun verifyDuplicateDenied(adapter: UrnetworkDesktopHostAdapter, dependencies: RunDependencies) {
        val duplicate = runCatching { adapter.prepareEgressTarget(termsAccepted = true) }
        duplicate.getOrNull()?.use { error("URnetwork admitted a duplicate live TUN lease") }
        check(duplicate.exceptionOrNull() is RouteConfigurationException)
        requireAttached(dependencies)
    }

    private fun requireAttached(dependencies: RunDependencies) {
        val result = dependencies.ip("-j", "address", "show", "dev", TUN)
        check(result.exitCode == 0)
        val links = JSONArray(result.stdout)
        check(links.length() == 1)
        val link = links.getJSONObject(0)
        check(link.getString("ifname") == TUN && link.getInt("ifindex") > 0 && link.getInt("mtu") == URNETWORK_MTU)
        val addresses = link.getJSONArray("addr_info")
        val global = (0 until addresses.length()).map(addresses::getJSONObject).filter {
            it.getString("scope") == "global"
        }.map { address ->
            val literal = RouteInputs.ip(address.getString("local")).literal
            "$literal/${address.getInt("prefixlen")}"
        }.toSet()
        val expected = URNETWORK_TUN_ADDRESSES.map { value ->
            val literal = RouteInputs.ip(value.substringBefore('/')).literal
            "$literal/${value.substringAfter('/')}"
        }.toSet()
        check(global == expected) { "The installed URnetwork TUN has unexpected kernel addresses" }
        val descriptor = checkNotNull(tunDescriptors().singleOrNull()) { "Expected one installed JVM TUN descriptor" }
        val fields = Files.readAllLines(Path.of("/proc/self/fdinfo", descriptor.fileName.toString()))
        check(fields.any { it.startsWith("iff:") && it.substringAfter(':').trim() == TUN }) {
            "The installed JVM did not attach the actual URnetwork TUN"
        }
    }

    // Linux tun_chr_show_fdinfo exposes the interface attached to this actual
    // descriptor (including the Jammy 5.15 and Noble 6.8 kernel releases).
    private fun tunDescriptors(): List<Path> = Files.list(Path.of("/proc/self/fd")).use { files ->
        files.filter { path ->
            runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() == "/dev/net/tun"
        }.toList()
    }

    private fun requireRetired(dependencies: RunDependencies, before: List<String>) {
        check(dependencies.ip("link", "show", "dev", TUN).exitCode != 0) { "URnetwork TUN survived cleanup" }
        check(tunDescriptors().isEmpty()) { "URnetwork JVM descriptor survived cleanup" }
        check(networkSnapshot(dependencies::ip) == before) { "URnetwork did not restore the lab network" }
    }
}
