package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.IPHlpAPI
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Only reports unrestricted when every active physical interface has known unrestricted cost. */
internal object UrnetworkNetworkCost {
    fun unmetered(): Boolean = runCatching {
        val os = System.getProperty("os.name").orEmpty()
        when {
            os.startsWith("Linux", true) -> LinuxNetworkCost().unmetered()
            os.startsWith("Windows", true) -> WindowsNetworkCost().unmetered()
            else -> false
        }
    }.getOrDefault(false)
}

internal data class NetworkCostInterface(val name: String, val index: Int, val active: Boolean, val loopback: Boolean)

private fun activeInterfaces(): List<NetworkCostInterface> =
    NetworkInterface.getNetworkInterfaces().toList().map {
        NetworkCostInterface(it.name, it.index, it.isUp, it.isLoopback)
    }

internal class LinuxNetworkCost(
    private val interfaces: () -> List<NetworkCostInterface> = ::activeInterfaces,
    private val command: (List<String>) -> String = TimedNetworkCommands().let { runner ->
        { args -> runner.run(args) }
    },
    private val physical: (String) -> Boolean = { Files.exists(Path.of("/sys/class/net", it, "device")) },
    private val busctl: String = "/usr/bin/busctl",
) {
    fun unmetered(): Boolean {
        val devices = interfaces().filter { it.active && !it.loopback }
            .filterNot { it.name.startsWith("ozero", true) && !physical(it.name) }
        val physicalDevices = devices.filter { physical(it.name) }
        if (physicalDevices.isEmpty()) return false
        // Unknown active virtual devices can provide another egress path.
        if (physicalDevices.size != devices.size) return false
        return physicalDevices.all { device ->
            if (!device.name.matches(Regex("[A-Za-z0-9_.-]{1,15}")) ||
                device.name == "." ||
                device.name == ".."
            ) {
                return false
            }
            deviceUnmetered(device.name)
        }
    }

    private fun deviceUnmetered(device: String): Boolean {
        val deviceResponse = command(
            listOf(
                busctl, "--system", "call", "org.freedesktop.NetworkManager", "/org/freedesktop/NetworkManager",
                "org.freedesktop.NetworkManager", "GetDeviceByIpIface", "s", device,
            ),
        ).trim()
        val objectPath = Regex("o \"(/org/freedesktop/NetworkManager/Devices/[0-9]+)\"")
            .matchEntire(deviceResponse)?.groupValues?.get(1) ?: return false
        val metered = command(
            listOf(
                busctl, "--system", "get-property", "org.freedesktop.NetworkManager", objectPath,
                "org.freedesktop.NetworkManager.Device", "Metered",
            ),
        ).trim()
        return metered == "u 2" || metered == "u 4"
    }
}

/** One deadline is shared by all subprocesses of a network-cost observation. */
private class TimedNetworkCommands {
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

    fun run(command: List<String>, environment: Map<String, String> = mapOf("LC_ALL" to "C")): String {
        val remaining = deadline - System.nanoTime()
        check(remaining > 0)
        val output = Files.createTempFile("ozero-net-cost-", ".tmp")
        var process: Process? = null
        try {
            process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(output.toFile()).apply {
                    environment().clear()
                    environment().putAll(environment)
                }.start()
            val waitNanos = deadline - System.nanoTime()
            if (waitNanos <= 0 || !process.waitFor(waitNanos, TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                error("Network cost command failed or timed out")
            }
            check(Files.size(output) <= 16_384)
            val result = Files.readString(output)
            check(System.nanoTime() < deadline)
            return result
        } finally {
            process?.let {
                if (it.isAlive) {
                    runCatching { it.toHandle().descendants().forEach { child -> child.destroyForcibly() } }
                    it.destroyForcibly()
                }
            }
            Files.deleteIfExists(output)
        }
    }
}

internal data class WindowsNetworkAdapter(val name: String, val guid: List<Byte>, val physical: Boolean)

internal class WindowsNetworkCost(
    private val interfaces: () -> List<NetworkCostInterface> = ::activeInterfaces,
    private val adapter: (Int) -> WindowsNetworkAdapter? = WindowsCostNative::adapter,
    private val costs: (Set<List<Byte>>) -> Map<List<Byte>, List<Int>> = WindowsCostNative::connectionCosts,
) {
    fun unmetered(): Boolean {
        val devices = interfaces().filter { it.active && !it.loopback }
        val adapters = devices.map { adapter(it.index) ?: return false }
            .filterNot { it.name.startsWith("ozero", true) && !it.physical }
        if (adapters.isEmpty() || adapters.any { !it.physical }) return false
        val guids = adapters.map { it.guid }.toSet()
        val observed = costs(guids)
        return guids.all { guid -> observed[guid]?.let { it.isNotEmpty() && it.all { cost -> cost == 1 } } == true }
    }
}

private object WindowsCostNative {
    private val ole32 by lazy { NativeLibrary.getInstance("ole32") }
    private fun call(library: NativeLibrary, name: String, vararg args: Any?): Int =
        library.getFunction(name, Function.ALT_CONVENTION).invokeInt(args)

    fun adapter(index: Int): WindowsNetworkAdapter? {
        if (index <= 0) return null
        val row = IPHlpAPI.MIB_IF_ROW2().apply { InterfaceIndex = index }
        if (IPHlpAPI.INSTANCE.GetIfEntry2(row) != 0) return null
        row.read()
        if (row.InterfaceIndex != index) return null
        return WindowsNetworkAdapter(
            Native.toString(row.Alias), row.InterfaceGuid.pointer.getByteArray(0, 16).toList(),
            row.InterfaceAndOperStatusFlags.toInt() and 1 != 0,
        )
    }

    fun connectionCosts(physicalGuids: Set<List<Byte>>): Map<List<Byte>, List<Int>> {
        val init = call(ole32, "CoInitializeEx", null, 0)
        val uninitialize = init == 0 || init == 1
        check(uninitialize || init == -2147417850)
        try {
            val result = PointerByReference()
            check(
                call(
                    ole32, "CoCreateInstance", guid("dcb00c01-570f-4a9b-8d69-199fdba5723b"), null, 23,
                    guid("dcb00000-570f-4a9b-8d69-199fdba5723b"), result,
                ) == 0,
            )
            val manager = requireNotNull(result.value)
            try {
                val enumeratorRef = PointerByReference()
                check(method(manager, 9).invokeInt(arrayOf(manager, enumeratorRef)) == 0)
                val enumerator = requireNotNull(enumeratorRef.value)
                try {
                    return collectCosts(enumerator, physicalGuids)
                } finally {
                    release(enumerator)
                }
            } finally {
                release(manager)
            }
        } finally {
            if (uninitialize) ole32.getFunction("CoUninitialize", Function.ALT_CONVENTION).invokeVoid(emptyArray())
        }
    }

    private fun collectCosts(enumerator: Pointer, physicalGuids: Set<List<Byte>>): Map<List<Byte>, List<Int>> {
        val costs = mutableMapOf<List<Byte>, MutableList<Int>>()
        repeat(1024) {
            val connectionRef = PointerByReference()
            val fetched = IntByReference()
            val hr = method(enumerator, 8).invokeInt(arrayOf(enumerator, 1, connectionRef, fetched))
            if (hr == 1 && fetched.value == 0) return costs
            check(hr == 0 && fetched.value == 1)
            val connection = requireNotNull(connectionRef.value)
            try {
                val connected = Memory(2).apply { clear() }
                check(method(connection, 9).invokeInt(arrayOf(connection, connected)) == 0)
                if (connected.getShort(0).toInt() == 0) return@repeat
                val adapter = Memory(16).apply { clear() }
                check(method(connection, 12).invokeInt(arrayOf(connection, adapter)) == 0)
                val key = adapter.getByteArray(0, 16).toList()
                if (key !in physicalGuids) return@repeat
                val costRef = PointerByReference()
                check(
                    method(connection, 0).invokeInt(
                        arrayOf(connection, guid("dcb0000a-570f-4a9b-8d69-199fdba5723b"), costRef),
                    ) == 0,
                )
                val costInterface = requireNotNull(costRef.value)
                try {
                    val cost = IntByReference()
                    check(method(costInterface, 3).invokeInt(arrayOf(costInterface, cost)) == 0)
                    costs.getOrPut(key) { mutableListOf() }.add(cost.value)
                } finally {
                    release(costInterface)
                }
            } finally {
                release(connection)
            }
        }
        error("Too many network connections")
    }

    private fun release(instance: Pointer) {
        method(instance, 2).invokeInt(arrayOf(instance))
    }

    private fun method(instance: Pointer, index: Int): Function = Function.getFunction(
        instance.getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION,
    )

    private fun guid(value: String): Memory {
        val uuid = UUID.fromString(value)
        val high = uuid.mostSignificantBits
        val low = uuid.leastSignificantBits
        return Memory(16).apply {
            setInt(0, (high ushr 32).toInt())
            setShort(4, (high ushr 16).toShort())
            setShort(6, high.toShort())
            for (i in 0..7) setByte(8L + i, (low ushr (56 - 8 * i)).toByte())
        }
    }
}
