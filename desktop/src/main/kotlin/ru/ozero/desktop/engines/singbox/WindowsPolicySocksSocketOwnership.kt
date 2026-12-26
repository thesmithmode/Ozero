package ru.ozero.desktop.engines.singbox

import com.sun.jna.FunctionMapper
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.ptr.IntByReference
import java.net.Socket

/** Proves both halves of the exact established loopback socket before SOCKS credentials are sent. */
internal object WindowsPolicySocksSocketOwnership {
    private data class Connection(
        val state: Int,
        val localAddress: Int,
        val localPort: Int,
        val remoteAddress: Int,
        val remotePort: Int,
        val ownerPid: Long,
    )

    private interface IpHelperApi : StdCallLibrary {
        fun getExtendedTcpTable(
            table: Pointer?,
            size: IntByReference,
            order: Int,
            family: Int,
            tableClass: Int,
            reserved: Int,
        ): Int
        fun getExtendedUdpTable(
            table: Pointer?,
            size: IntByReference,
            order: Int,
            family: Int,
            tableClass: Int,
            reserved: Int,
        ): Int
    }

    private val api: IpHelperApi by lazy {
        val mapper = FunctionMapper { _, method ->
            when (method.name) {
                "getExtendedTcpTable" -> "GetExtendedTcpTable"
                "getExtendedUdpTable" -> "GetExtendedUdpTable"
                else -> method.name
            }
        }
        Native.load("iphlpapi", IpHelperApi::class.java, mapOf(Library.OPTION_FUNCTION_MAPPER to mapper))
    }

    fun isOwned(socket: Socket, expectedServerPid: Long): Boolean {
        if (!socket.isConnected || socket.isClosed || socket.inetAddress?.isLoopbackAddress != true) return false
        return isOwnedPair(socket.localPort, ProcessHandle.current().pid(), socket.port, expectedServerPid)
    }

    /** A loopback UDP sender must be the sole owner of its port, including wildcard bindings. */
    internal fun ownsUdpPort(port: Int, expectedPid: Long): Boolean {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return false
        if (port !in 1..65_535 || expectedPid <= 0) return false
        if (!ProcessHandle.of(expectedPid).map { it.isAlive }.orElse(false)) return false
        return readUdpOwners(port) == listOf(expectedPid)
    }

    private fun readUdpOwners(port: Int): List<Long>? = runCatching {
        val size = IntByReference(0)
        var result = api.getExtendedUdpTable(null, size, 0, AF_INET, UDP_OWNER_PID, 0)
        if (result != ERROR_INSUFFICIENT_BUFFER) return@runCatching null
        repeat(MAX_TABLE_ATTEMPTS) {
            val byteCount = size.value
            if (byteCount !in MIN_TABLE_BYTES..MAX_TABLE_BYTES) return@runCatching null
            Memory(byteCount.toLong()).use { table ->
                result = api.getExtendedUdpTable(table, size, 0, AF_INET, UDP_OWNER_PID, 0)
                if (result == ERROR_INSUFFICIENT_BUFFER) return@repeat
                if (result != NO_ERROR) return@runCatching null
                val count = table.getInt(0)
                if (count < 0 || count > (byteCount - TABLE_HEADER_BYTES) / UDP_ROW_BYTES) {
                    return@runCatching null
                }
                val owners = mutableListOf<Long>()
                repeat(count) { index ->
                    val offset = TABLE_HEADER_BYTES + index.toLong() * UDP_ROW_BYTES
                    val address = table.getInt(offset)
                    val localPort = networkPort(table.getInt(offset + 4))
                    if (localPort == port && (address == 0 || address == LOOPBACK_ADDRESS)) {
                        owners += Integer.toUnsignedLong(table.getInt(offset + 8))
                    }
                }
                return@runCatching owners
            }
        }
        null
    }.getOrNull()

    /** Verifies reciprocal established loopback rows for two specific live processes. */
    internal fun isOwnedPair(clientPort: Int, clientPid: Long, serverPort: Int, expectedServerPid: Long): Boolean {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return false
        if (clientPid <= 0 || expectedServerPid <= 0) return false
        if (!ProcessHandle.of(clientPid).map { it.isAlive }.orElse(false) ||
            !ProcessHandle.of(expectedServerPid).map { it.isAlive }.orElse(false)
        ) return false
        if (clientPort !in 1..65_535 || serverPort !in 1..65_535) return false
        val connections = readConnections() ?: return false
        val loopback = LOOPBACK_ADDRESS
        val client = connections.singleOrNull {
            it.state == TCP_ESTABLISHED &&
                it.localAddress == loopback &&
                it.localPort == clientPort &&
                it.remoteAddress == loopback &&
                it.remotePort == serverPort &&
                it.ownerPid == clientPid
        }
        val server = connections.singleOrNull {
            it.state == TCP_ESTABLISHED &&
                it.localAddress == loopback &&
                it.localPort == serverPort &&
                it.remoteAddress == loopback &&
                it.remotePort == clientPort &&
                it.ownerPid == expectedServerPid
        }
        return client != null && server != null
    }

    private fun readConnections(): List<Connection>? = runCatching {
        val size = IntByReference(0)
        var result = api.getExtendedTcpTable(null, size, 0, AF_INET, OWNER_PID_CONNECTIONS, 0)
        if (result != ERROR_INSUFFICIENT_BUFFER) return@runCatching null
        repeat(MAX_TABLE_ATTEMPTS) {
            val byteCount = size.value
            if (byteCount !in MIN_TABLE_BYTES..MAX_TABLE_BYTES) return@runCatching null
            Memory(byteCount.toLong()).use { table ->
                result = api.getExtendedTcpTable(table, size, 0, AF_INET, OWNER_PID_CONNECTIONS, 0)
                if (result == ERROR_INSUFFICIENT_BUFFER) return@repeat
                if (result != NO_ERROR) return@runCatching null
                val count = table.getInt(0)
                if (count < 0 || count > (byteCount - TABLE_HEADER_BYTES) / TCP_ROW_BYTES) {
                    return@runCatching null
                }
                return@runCatching List(count) { index ->
                    val offset = TABLE_HEADER_BYTES + index.toLong() * TCP_ROW_BYTES
                    Connection(
                        state = table.getInt(offset),
                        localAddress = table.getInt(offset + 4),
                        localPort = networkPort(table.getInt(offset + 8)),
                        remoteAddress = table.getInt(offset + 12),
                        remotePort = networkPort(table.getInt(offset + 16)),
                        ownerPid = Integer.toUnsignedLong(table.getInt(offset + 20)),
                    )
                }
            }
        }
        null
    }.getOrNull()

    private fun networkPort(value: Int): Int =
        java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(value.toShort()))

    private const val AF_INET = 2
    private const val OWNER_PID_CONNECTIONS = 4
    private const val UDP_OWNER_PID = 1
    private const val ERROR_INSUFFICIENT_BUFFER = 122
    private const val NO_ERROR = 0
    private const val TCP_ESTABLISHED = 5
    private const val LOOPBACK_ADDRESS = 0x0100007f
    private const val TABLE_HEADER_BYTES = 4
    private const val TCP_ROW_BYTES = 24
    private const val UDP_ROW_BYTES = 12
    private const val MIN_TABLE_BYTES = TABLE_HEADER_BYTES
    private const val MAX_TABLE_BYTES = 8 * 1024 * 1024
    private const val MAX_TABLE_ATTEMPTS = 3
}
