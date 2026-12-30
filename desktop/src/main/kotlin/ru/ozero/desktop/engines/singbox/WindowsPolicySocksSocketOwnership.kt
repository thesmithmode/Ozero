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
        return isOwnedPair(clientPort, clientPid, serverPort, expectedServerPid, allowHalfClosed = false)
    }

    internal fun isOwnedPairContinuing(clientPort: Int, clientPid: Long, serverPort: Int, serverPid: Long): Boolean =
        isOwnedPair(clientPort, clientPid, serverPort, serverPid, allowHalfClosed = true)

    private fun isOwnedPair(
        clientPort: Int,
        clientPid: Long,
        serverPort: Int,
        expectedServerPid: Long,
        allowHalfClosed: Boolean,
    ): Boolean {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return false
        if (clientPid <= 0 || expectedServerPid <= 0) return false
        if (
            !ProcessHandle.of(clientPid).map { it.isAlive }.orElse(false) ||
            !ProcessHandle.of(expectedServerPid).map { it.isAlive }.orElse(false)
        ) {
            return false
        }
        if (clientPort !in 1..65_535 || serverPort !in 1..65_535) return false
        return readMatchingPair(clientPort, clientPid, serverPort, expectedServerPid, allowHalfClosed)
    }

    private fun readMatchingPair(
        clientPort: Int, clientPid: Long, serverPort: Int, serverPid: Long, allowHalfClosed: Boolean,
    ): Boolean = runCatching {
        val size = IntByReference(0)
        var result = api.getExtendedTcpTable(null, size, 0, AF_INET, OWNER_PID_CONNECTIONS, 0)
        if (result != ERROR_INSUFFICIENT_BUFFER) return@runCatching false
        repeat(MAX_TABLE_ATTEMPTS) {
            val byteCount = size.value
            if (byteCount !in MIN_TABLE_BYTES..MAX_TABLE_BYTES) return@runCatching false
            Memory(byteCount.toLong()).use { table ->
                result = api.getExtendedTcpTable(table, size, 0, AF_INET, OWNER_PID_CONNECTIONS, 0)
                if (result == ERROR_INSUFFICIENT_BUFFER) return@repeat
                if (result != NO_ERROR) return@runCatching false
                return@runCatching matchesTcpTable(
                    table, byteCount, clientPort, clientPid, serverPort, serverPid, allowHalfClosed,
                )
            }
        }
        false
    }.getOrDefault(false)

    internal fun matchesTcpTable(
        table: Pointer,
        byteCount: Int,
        clientPort: Int,
        clientPid: Long,
        serverPort: Int,
        serverPid: Long,
        allowHalfClosed: Boolean = false,
    ): Boolean {
        if (byteCount < TABLE_HEADER_BYTES) return false
        val count = table.getInt(0)
        if (count < 0 || count > (byteCount - TABLE_HEADER_BYTES) / TCP_ROW_BYTES) return false
        var clients = 0
        var servers = 0
        var clientState = 0
        var serverState = 0
        repeat(count) { index ->
            val offset = TABLE_HEADER_BYTES + index.toLong() * TCP_ROW_BYTES
            if (table.getInt(offset + 4) != LOOPBACK_ADDRESS ||
                table.getInt(offset + 12) != LOOPBACK_ADDRESS
            ) {
                return@repeat
            }
            val localPort = networkPort(table.getInt(offset + 8))
            val remotePort = networkPort(table.getInt(offset + 16))
            val pid = Integer.toUnsignedLong(table.getInt(offset + 20))
            if (localPort == clientPort && remotePort == serverPort && pid == clientPid) {
                clients++
                clientState = table.getInt(offset)
            }
            if (localPort == serverPort && remotePort == clientPort && pid == serverPid) {
                servers++
                serverState = table.getInt(offset)
            }
        }
        if (clients != 1 || servers != 1) return false
        return matchesTcpStates(clientState, serverState, allowHalfClosed)
    }

    private fun matchesTcpStates(clientState: Int, serverState: Int, allowHalfClosed: Boolean): Boolean {
        if (clientState == TCP_ESTABLISHED && serverState == TCP_ESTABLISHED) return true
        if (!allowHalfClosed) return false
        val clientClosing = clientState == TCP_FIN_WAIT_1 || clientState == TCP_FIN_WAIT_2
        val serverClosing = serverState == TCP_FIN_WAIT_1 || serverState == TCP_FIN_WAIT_2
        return clientClosing && serverState == TCP_CLOSE_WAIT || serverClosing && clientState == TCP_CLOSE_WAIT
    }

    private fun networkPort(value: Int): Int =
        java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(value.toShort()))

    private const val AF_INET = 2
    private const val OWNER_PID_CONNECTIONS = 4
    private const val UDP_OWNER_PID = 1
    private const val ERROR_INSUFFICIENT_BUFFER = 122
    private const val NO_ERROR = 0
    private const val TCP_ESTABLISHED = 5
    private const val TCP_FIN_WAIT_1 = 6
    private const val TCP_FIN_WAIT_2 = 7
    private const val TCP_CLOSE_WAIT = 8
    private const val LOOPBACK_ADDRESS = 0x0100007f
    private const val TABLE_HEADER_BYTES = 4
    private const val TCP_ROW_BYTES = 24
    private const val UDP_ROW_BYTES = 12
    private const val MIN_TABLE_BYTES = TABLE_HEADER_BYTES
    private const val MAX_TABLE_BYTES = 8 * 1024 * 1024
    private const val MAX_TABLE_ATTEMPTS = 3
}
