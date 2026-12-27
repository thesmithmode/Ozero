package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/** Fixed binary named-pipe contract. It deliberately has no command, path, or script fields. */
internal object WindowsNetworkBrokerProtocol {
    const val MAX_FRAME_BYTES = 64 * 1024
    private const val MAGIC = 0x4f5a4e42 // OZNB
    private const val VERSION = 2
    private const val START = 1
    private const val STOP = 2
    private const val PERMIT_WARP_FLOW = 3
    private const val RELEASE_WARP_FLOW = 4
    private const val HEALTH = 5
    private const val RESPONSE = 6
    private const val START_WARP = 7
    private const val START_HEV = 8
    private const val ATTACH_WARP_POLICY = 9
    private const val DETACH_WARP_POLICY = 10
    private const val START_PACKET = 11
    private const val STOP_PACKET = 12
    private const val VERIFY_LEASE = 13
    private const val PREPARE_CLASSIFIER = 14
    private const val CLASSIFIER_STATE = 15
    private const val REGISTER_CLASSIFIER = 16
    private const val STOP_CLASSIFIER = 17
    private const val START_DIRECT = 18
    private const val STOP_DIRECT = 19
    private const val TRANSFER_HEV_TO_GUARD = 20
    private const val STOP_HEV_GUARD = 21
    private const val MAX_WARP_CONFIG_BYTES = MAX_FRAME_BYTES - 64

    data class DirectIdentity(val uiPort: Int, val classifierPort: Int, val classifierUdpPort: Int?)
    data class DirectDestination(val address: String, val port: Int, val transport: WindowsDirectTransport)

    sealed interface Request {
        val requestId: UUID
        val leaseId: UUID

        data class Start(override val requestId: UUID, override val leaseId: UUID, val plan: RoutePlan) : Request
        data class Stop(override val requestId: UUID, override val leaseId: UUID) : Request
        data class StartPacket(
            override val requestId: UUID,
            override val leaseId: UUID,
            val kind: WindowsPacketTunnelKind,
        ) : Request
        data class StopPacket(override val requestId: UUID, override val leaseId: UUID) : Request
        data class TransferHevToGuard(override val requestId: UUID, override val leaseId: UUID) : Request
        data class StopHevGuard(override val requestId: UUID, override val leaseId: UUID) : Request
        data class PrepareClassifier(override val requestId: UUID, override val leaseId: UUID) : Request
        data class ClassifierState(override val requestId: UUID, override val leaseId: UUID) : Request
        data class RegisterClassifier(
            override val requestId: UUID,
            override val leaseId: UUID,
            val processId: Int,
        ) : Request
        data class StopClassifier(override val requestId: UUID, override val leaseId: UUID) : Request
        data class StartDirect(
            override val requestId: UUID,
            override val leaseId: UUID,
            val classifierId: UUID,
            val flowId: UUID,
            val identity: DirectIdentity,
            val destination: DirectDestination,
        ) : Request
        data class StopDirect(
            override val requestId: UUID,
            override val leaseId: UUID,
            val flowId: UUID,
        ) : Request
        data class PermitWarpFlow(
            override val requestId: UUID,
            override val leaseId: UUID,
            val flowId: UUID,
            val interfaceName: String,
            val interfaceIndex: Int,
            val localAddress: String,
            val localPort: Int,
            val remoteAddress: String,
        ) : Request
        data class ReleaseWarpFlow(
            override val requestId: UUID,
            override val leaseId: UUID,
            val flowId: UUID,
        ) : Request
        data class Health(override val requestId: UUID, override val leaseId: UUID) : Request
        data class VerifyLease(
            override val requestId: UUID,
            override val leaseId: UUID,
            val kind: WindowsVerifiedLeaseKind,
        ) : Request
        data class StartWarp(
            override val requestId: UUID,
            override val leaseId: UUID,
            val configIni: String,
            val bypassLan: Boolean,
            val egressOnly: Boolean,
        ) : Request
        data class StartHev(
            override val requestId: UUID,
            override val leaseId: UUID,
            val proxyHost: String,
            val proxyPort: Int,
            val socksCredentials: SocksCredentials? = null,
            val interfaceName: String,
            val mtu: Int,
            val ipv4Address: String,
            val ipv6Address: String?,
            val udpMode: Boolean,
            val wintunRingCapacityBytes: Long,
            val startupGraceMillis: Long,
            val routePlan: RoutePlan,
            val guardToken: UUID? = null,
            val autoProtected: Boolean = false,
        ) : Request
        data class AttachWarpPolicy(
            override val requestId: UUID,
            override val leaseId: UUID,
            val attachmentId: UUID,
            val plan: RoutePlan,
        ) : Request
        data class DetachWarpPolicy(
            override val requestId: UUID,
            override val leaseId: UUID,
            val attachmentId: UUID,
        ) : Request
    }

    data class Response(
        val requestId: UUID,
        val ok: Boolean,
        val errorCode: Int = 0,
        val tunnelInterfaceName: String? = null,
        val processExitCode: Int? = null,
    )

    fun encode(request: Request): ByteArray = frame { out ->
        out.writeInt(MAGIC)
        out.writeShort(VERSION)
        when (request) {
            is Request.Start -> {
                out.writeByte(START)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                writePlan(out, request.plan)
            }
            is Request.Stop -> {
                out.writeByte(STOP)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.StartPacket -> {
                out.writeByte(START_PACKET)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                out.writeByte(
                    when (request.kind) {
                        WindowsPacketTunnelKind.FPTN -> 1
                        WindowsPacketTunnelKind.URNETWORK -> 2
                    },
                )
            }
            is Request.StopPacket -> {
                out.writeByte(STOP_PACKET)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.PrepareClassifier -> {
                out.writeByte(PREPARE_CLASSIFIER)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.ClassifierState -> {
                out.writeByte(CLASSIFIER_STATE)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.RegisterClassifier -> {
                require(request.processId > 0) { "Invalid classifier process identity" }
                out.writeByte(REGISTER_CLASSIFIER)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                out.writeInt(request.processId)
            }
            is Request.StopClassifier -> {
                out.writeByte(STOP_CLASSIFIER)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.StartDirect -> writeDirect(out, request)
            is Request.StopDirect -> {
                out.writeByte(STOP_DIRECT)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                writeUuid(out, request.flowId)
            }
            is Request.PermitWarpFlow -> {
                out.writeByte(PERMIT_WARP_FLOW)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                writeUuid(out, request.flowId)
                writeString(out, request.interfaceName, 64)
                out.writeInt(request.interfaceIndex)
                writeString(out, request.localAddress, 64)
                out.writeInt(request.localPort)
                writeString(out, request.remoteAddress, 64)
            }
            is Request.ReleaseWarpFlow -> {
                out.writeByte(RELEASE_WARP_FLOW)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                writeUuid(out, request.flowId)
            }
            is Request.Health -> {
                out.writeByte(HEALTH)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.VerifyLease -> {
                out.writeByte(VERIFY_LEASE)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
                out.writeByte(if (request.kind == WindowsVerifiedLeaseKind.WARP) 1 else 2)
            }
            is Request.StartWarp -> writeWarp(out, request)
            is Request.StartHev -> writeHev(out, request)
            is Request.TransferHevToGuard -> {
                out.writeByte(TRANSFER_HEV_TO_GUARD)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.StopHevGuard -> {
                out.writeByte(STOP_HEV_GUARD)
                writeUuid(out, request.requestId)
                writeUuid(out, request.leaseId)
            }
            is Request.AttachWarpPolicy -> writeAttachWarpPolicy(out, request)
            is Request.DetachWarpPolicy -> writeDetachWarpPolicy(out, request)
        }
    }

    private fun writeAttachWarpPolicy(out: DataOutputStream, request: Request.AttachWarpPolicy) {
        require(request.attachmentId != request.leaseId) { "WARP attachment identity must be distinct" }
        require(
            !request.plan.egressOnly &&
                !request.plan.externalTunnel &&
                request.plan.warpTelegramRoutes.isNotEmpty(),
        ) {
            "WARP policy attachment must be an ordinary Windows plan with WARP route targets"
        }
        out.writeByte(ATTACH_WARP_POLICY)
        writeUuid(out, request.requestId)
        writeUuid(out, request.leaseId)
        writeUuid(out, request.attachmentId)
        writePlan(out, request.plan)
    }

    private fun writeDetachWarpPolicy(out: DataOutputStream, request: Request.DetachWarpPolicy) {
        require(request.attachmentId != request.leaseId) { "WARP attachment identity must be distinct" }
        out.writeByte(DETACH_WARP_POLICY)
        writeUuid(out, request.requestId)
        writeUuid(out, request.leaseId)
        writeUuid(out, request.attachmentId)
    }

    private fun writeDirect(out: DataOutputStream, request: Request.StartDirect) {
        validateDirectRequest(request)
        out.writeByte(START_DIRECT)
        writeUuid(out, request.requestId)
        writeUuid(out, request.leaseId)
        writeUuid(out, request.classifierId)
        writeUuid(out, request.flowId)
        out.writeInt(request.identity.uiPort)
        out.writeInt(request.identity.classifierPort)
        out.writeInt(request.identity.classifierUdpPort ?: 0)
        writeString(out, request.destination.address, 64)
        out.writeInt(request.destination.port)
        out.writeByte(if (request.destination.transport == WindowsDirectTransport.TCP) 1 else 2)
    }

    private fun writeWarp(out: DataOutputStream, request: Request.StartWarp) {
        require(
            request.configIni.isNotBlank() &&
                request.configIni.toByteArray(StandardCharsets.UTF_8).size <= MAX_WARP_CONFIG_BYTES,
        ) { "WARP profile exceeds broker limit" }
        require(!request.egressOnly || !request.bypassLan) { "WARP egress mode cannot bypass LAN" }
        out.writeByte(START_WARP)
        writeUuid(out, request.requestId)
        writeUuid(out, request.leaseId)
        writeString(out, request.configIni, MAX_WARP_CONFIG_BYTES)
        out.writeBoolean(request.bypassLan)
        out.writeBoolean(request.egressOnly)
    }

    private fun writeHev(out: DataOutputStream, request: Request.StartHev) {
        validateHevRequest(request)
        out.writeByte(START_HEV)
        writeUuid(out, request.requestId)
        writeUuid(out, request.leaseId)
        writeString(out, request.proxyHost, 64)
        out.writeInt(request.proxyPort)
        out.writeBoolean(request.socksCredentials != null)
        request.socksCredentials?.let { credentials ->
            writeString(out, credentials.username, 255)
            writeString(out, credentials.password, 255)
        }
        writeString(out, request.interfaceName, 64)
        out.writeInt(request.mtu)
        writeString(out, request.ipv4Address, 64)
        writeString(out, request.ipv6Address.orEmpty(), 64)
        out.writeBoolean(request.udpMode)
        out.writeLong(request.wintunRingCapacityBytes)
        out.writeLong(request.startupGraceMillis)
        writePlan(out, request.routePlan)
        if (request.autoProtected) {
            out.writeBoolean(true)
            out.writeBoolean(request.guardToken != null)
            request.guardToken?.let { writeUuid(out, it) }
        }
    }

    fun decodeRequest(bytes: ByteArray): Request {
        require(bytes.size <= MAX_FRAME_BYTES) { "Broker request frame is too large" }
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == MAGIC) { "Invalid broker request signature" }
        require(input.readUnsignedShort() == VERSION) { "Unsupported broker protocol version" }
        val opcode = input.readUnsignedByte()
        val request = if (opcode in START_PACKET..STOP_HEV_GUARD) {
            readModernRequest(opcode, input)
        } else {
            readLegacyRequest(opcode, input)
        }
        require(input.available() == 0) { "Trailing data in broker request" }
        return request
    }

    private fun readModernRequest(opcode: Int, input: DataInputStream): Request = when (opcode) {
        START_PACKET -> Request.StartPacket(
            readUuid(input), readUuid(input),
            when (input.readUnsignedByte()) {
                1 -> WindowsPacketTunnelKind.FPTN
                2 -> WindowsPacketTunnelKind.URNETWORK
                else -> throw IllegalArgumentException("Unsupported packet tunnel kind")
            },
        )
        STOP_PACKET -> Request.StopPacket(readUuid(input), readUuid(input))
        PREPARE_CLASSIFIER -> Request.PrepareClassifier(readUuid(input), readUuid(input))
        CLASSIFIER_STATE -> Request.ClassifierState(readUuid(input), readUuid(input))
        REGISTER_CLASSIFIER -> Request.RegisterClassifier(readUuid(input), readUuid(input), input.readInt()).also {
            require(it.processId > 0) { "Invalid classifier process identity" }
        }
        STOP_CLASSIFIER -> Request.StopClassifier(readUuid(input), readUuid(input))
        START_DIRECT -> Request.StartDirect(
            readUuid(input), readUuid(input), readUuid(input), readUuid(input),
            DirectIdentity(input.readInt(), input.readInt(), input.readInt().takeUnless { it == 0 }),
            DirectDestination(
                readString(input, 64), input.readInt(),
                when (input.readUnsignedByte()) {
                    1 -> WindowsDirectTransport.TCP
                    2 -> WindowsDirectTransport.UDP
                    else -> throw IllegalArgumentException("Unsupported direct transport")
                },
            ),
        ).also(::validateDirectRequest)
        STOP_DIRECT -> Request.StopDirect(readUuid(input), readUuid(input), readUuid(input))
        TRANSFER_HEV_TO_GUARD -> Request.TransferHevToGuard(readUuid(input), readUuid(input))
        STOP_HEV_GUARD -> Request.StopHevGuard(readUuid(input), readUuid(input))
        VERIFY_LEASE -> Request.VerifyLease(
            readUuid(input), readUuid(input),
            when (input.readUnsignedByte()) {
                1 -> WindowsVerifiedLeaseKind.WARP
                2 -> WindowsVerifiedLeaseKind.HEV
                else -> throw IllegalArgumentException("Unsupported verified lease kind")
            },
        )
        else -> throw IllegalArgumentException("Unsupported broker operation")
    }

    private fun readLegacyRequest(opcode: Int, input: DataInputStream): Request = when (opcode) {
        START -> Request.Start(readUuid(input), readUuid(input), readPlan(input))
        STOP -> Request.Stop(readUuid(input), readUuid(input))
        PERMIT_WARP_FLOW -> Request.PermitWarpFlow(
            requestId = readUuid(input),
            leaseId = readUuid(input),
            flowId = readUuid(input),
            interfaceName = readString(input, 64),
            interfaceIndex = input.readInt(),
            localAddress = readString(input, 64),
            localPort = input.readInt(),
            remoteAddress = readString(input, 64),
        ).also {
            require(it.interfaceIndex > 0 && it.localPort in 1..65_535) { "Invalid WARP flow socket identity" }
        }
        RELEASE_WARP_FLOW -> Request.ReleaseWarpFlow(readUuid(input), readUuid(input), readUuid(input))
        HEALTH -> Request.Health(readUuid(input), readUuid(input))
        START_WARP -> readWarp(input)
        START_HEV -> readHev(input)
        ATTACH_WARP_POLICY -> readWarpAttachment(input)
        DETACH_WARP_POLICY -> Request.DetachWarpPolicy(readUuid(input), readUuid(input), readUuid(input)).also {
            require(it.attachmentId != it.leaseId) { "WARP attachment identity must be distinct" }
        }
        else -> throw IllegalArgumentException("Unsupported broker operation")
    }

    private fun readHev(input: DataInputStream): Request.StartHev {
        val request = Request.StartHev(
            readUuid(input), readUuid(input), readString(input, 64), input.readInt(),
            if (input.readBoolean()) SocksCredentials(readString(input, 255), readString(input, 255)) else null,
            readString(input, 64), input.readInt(), readString(input, 64),
            readString(input, 64).ifEmpty { null }, input.readBoolean(), input.readLong(), input.readLong(),
            readPlan(input),
        )
        if (input.available() == 0) return request.also(::validateHevRequest)
        require(input.readBoolean()) { "Invalid Windows Auto protection flag" }
        val token = if (input.readBoolean()) readUuid(input) else null
        return request.copy(guardToken = token, autoProtected = true).also(::validateHevRequest)
    }

    private fun readWarp(input: DataInputStream): Request.StartWarp = Request.StartWarp(
        readUuid(input), readUuid(input), readString(input, MAX_WARP_CONFIG_BYTES),
        input.readBoolean(), input.readBoolean(),
    ).also { request ->
        require(request.configIni.isNotBlank()) { "WARP profile is empty" }
        require(!request.egressOnly || !request.bypassLan) { "WARP egress mode cannot bypass LAN" }
    }

    private fun readWarpAttachment(input: DataInputStream): Request.AttachWarpPolicy = Request.AttachWarpPolicy(
        readUuid(input), readUuid(input), readUuid(input), readPlan(input),
    ).also { request ->
        require(request.attachmentId != request.leaseId) { "WARP attachment identity must be distinct" }
        require(!request.plan.egressOnly && !request.plan.externalTunnel) {
            "WARP policy attachment must be an ordinary Windows policy route plan"
        }
        require(request.plan.warpTelegramRoutes.isNotEmpty()) {
            "WARP policy attachment requires WARP route targets"
        }
    }

    fun encode(response: Response): ByteArray = frame { out ->
        out.writeInt(MAGIC)
        out.writeShort(VERSION)
        out.writeByte(RESPONSE)
        writeUuid(out, response.requestId)
        out.writeBoolean(response.ok)
        out.writeInt(response.errorCode)
        writeString(out, response.tunnelInterfaceName.orEmpty(), 64)
        out.writeBoolean(response.processExitCode != null)
        response.processExitCode?.let(out::writeInt)
    }

    fun decodeResponse(bytes: ByteArray): Response {
        require(bytes.size <= MAX_FRAME_BYTES) { "Broker response frame is too large" }
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readInt() == MAGIC) { "Invalid broker response signature" }
        require(input.readUnsignedShort() == VERSION && input.readUnsignedByte() == RESPONSE) {
            "Unsupported broker response"
        }
        val requestId = readUuid(input)
        val ok = input.readBoolean()
        val errorCode = input.readInt()
        val tunnelInterfaceName = readString(input, 64).ifEmpty { null }
        val processExitCode = if (input.readBoolean()) input.readInt() else null
        val response = Response(requestId, ok, errorCode, tunnelInterfaceName, processExitCode)
        require(input.available() == 0) { "Trailing data in broker response" }
        require(response.ok || response.errorCode in 1..255) { "Invalid broker error code" }
        require(!response.ok || response.errorCode == 0) { "Successful response contains an error" }
        require(
            response.tunnelInterfaceName == null ||
                response.tunnelInterfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}")),
        ) {
            "Invalid WARP tunnel identity in broker response"
        }
        require(response.ok || response.tunnelInterfaceName == null) { "Rejected response contains a tunnel identity" }
        require(response.ok || response.processExitCode == null) { "Rejected response contains a process status" }
        return response
    }

    /** Outer framing is a bounded unsigned 32-bit byte count followed by exactly one protocol frame. */
    fun writeFrame(output: java.io.DataOutputStream, bytes: ByteArray) {
        require(bytes.size in 1..MAX_FRAME_BYTES) { "Invalid broker frame length" }
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    fun readFrame(input: DataInputStream): ByteArray {
        return readFrameBody(input, readFrameLength(input))
    }

    fun readFrameLength(input: DataInputStream): Int {
        val length = input.readInt()
        require(length in 1..MAX_FRAME_BYTES) { "Invalid broker frame length" }
        return length
    }

    fun readFrameBody(input: DataInputStream, length: Int): ByteArray {
        require(length in 1..MAX_FRAME_BYTES) { "Invalid broker frame length" }
        return ByteArray(length).also(input::readFully)
    }

    private fun frame(block: (DataOutputStream) -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use(block)
            buffer.toByteArray()
        }
        require(bytes.size <= MAX_FRAME_BYTES) { "Broker frame is too large" }
        return bytes
    }

    private fun writePlan(out: DataOutputStream, plan: RoutePlan) {
        require(plan.fwmark == null) { "Windows service does not accept Linux fwmarks" }
        writeString(out, plan.interfaceName, 64)
        out.writeInt(plan.mtu)
        out.writeInt(plan.version)
        out.writeBoolean(plan.bypassLan)
        out.writeBoolean(plan.externalTunnel)
        out.writeBoolean(plan.egressOnly)
        writeStrings(out, plan.addresses)
        writeStrings(out, plan.tunnelRoutes)
        writeStrings(out, plan.bypassRoutes)
        writeStrings(out, plan.dnsServers)
        writeStrings(out, plan.permittedEgressInterfaces)
        require(plan.bridgeRouteTables.isEmpty()) { "Windows service does not accept Linux route tables" }
        out.writeByte(plan.warpTelegramRoutes.size)
        plan.warpTelegramRoutes.forEach { route ->
            writeString(out, route.interfaceName, 64)
            writeString(out, route.destinationPrefix, 64)
        }
    }

    private fun readPlan(input: DataInputStream): RoutePlan {
        val interfaceName = readString(input, 64)
        val mtu = input.readInt()
        val version = input.readInt()
        val bypassLan = input.readBoolean()
        val externalTunnel = input.readBoolean()
        val egressOnly = input.readBoolean()
        val addresses = readStrings(input)
        val tunnelRoutes = readStrings(input)
        val bypassRoutes = readStrings(input)
        val dnsServers = readStrings(input)
        val permittedEgressInterfaces = readStrings(input)
        val warpCount = input.readUnsignedByte()
        require(warpCount <= 64) { "Too many WARP scoped route entries" }
        val warpRoutes = List(warpCount) { WarpTelegramRoute(readString(input, 64), readString(input, 64)) }
        return RoutePlan(
            interfaceName = interfaceName,
            addresses = addresses,
            mtu = mtu,
            fwmark = null,
            tunnelRoutes = tunnelRoutes,
            bypassRoutes = bypassRoutes,
            bypassLan = bypassLan,
            version = version,
            externalTunnel = externalTunnel,
            dnsServers = dnsServers,
            egressOnly = egressOnly,
            permittedEgressInterfaces = permittedEgressInterfaces,
            bridgeRouteTables = emptyList(),
            warpTelegramRoutes = warpRoutes,
        )
    }

    private fun validateHevRequest(request: Request.StartHev) {
        require(request.autoProtected || request.guardToken == null) { "HEV guard requires Auto protection" }
        require(request.guardToken != request.leaseId) { "HEV guard identity must be distinct" }
        require(request.proxyPort in 1..65_535) { "HEV SOCKS port is invalid" }
        val proxy = runCatching { RouteInputs.ip(request.proxyHost) }.getOrNull()
        require(proxy != null && (proxy.family == 4 && proxy.literal.startsWith("127.") || proxy.literal == "::1")) {
            "HEV SOCKS endpoint must be a numeric loopback address"
        }
        require(request.interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,9}"))) {
            "HEV interface name is outside the reserved Ozero namespace"
        }
        require(request.mtu in 576..9000) { "HEV tunnel MTU is invalid" }
        require(RouteInputs.ip(request.ipv4Address).family == 4) { "HEV IPv4 address is invalid" }
        require(request.ipv6Address == null || RouteInputs.ip(request.ipv6Address).family == 6) {
            "HEV IPv6 address is invalid"
        }
        require(
            request.wintunRingCapacityBytes in 131_072L..67_108_864L &&
                request.wintunRingCapacityBytes and (request.wintunRingCapacityBytes - 1L) == 0L,
        ) {
            "HEV Wintun ring capacity is invalid"
        }
        require(request.startupGraceMillis in 0L..5_000L) { "HEV startup grace is invalid" }
        require(request.routePlan.fwmark == null && request.routePlan.interfaceName == request.interfaceName) {
            "HEV route plan must own the same Ozero interface"
        }
    }

    private fun validateDirectRequest(request: Request.StartDirect) {
        require(
            request.leaseId != request.classifierId &&
                request.flowId != request.leaseId &&
                request.flowId != request.classifierId,
        ) { "Direct identities must be distinct" }
        require(
            request.identity.uiPort in 1..65_535 &&
                request.identity.classifierPort in 1..65_535 &&
                request.destination.port in 1..65_535,
        ) { "Direct socket port is invalid" }
        require(
            if (request.destination.transport == WindowsDirectTransport.UDP) {
                request.identity.classifierUdpPort?.let { it in 1..65_535 } == true
            } else {
                request.identity.classifierUdpPort == null
            },
        ) { "Direct datagram identity is invalid" }
        val destination = RouteInputs.ip(request.destination.address)
        require(destination.literal == request.destination.address) {
            "Direct destination is not a canonical IP literal"
        }
    }

    private fun writeStrings(out: DataOutputStream, values: List<String>) {
        require(values.size <= RoutePlan.MAX_PLAN_ENTRIES) { "Too many broker plan entries" }
        out.writeShort(values.size)
        values.forEach { writeString(out, it, 128) }
    }

    private fun readStrings(input: DataInputStream): List<String> {
        val count = input.readUnsignedShort()
        require(count <= RoutePlan.MAX_PLAN_ENTRIES) { "Too many broker plan entries" }
        return List(count) { readString(input, 128) }
    }

    private fun writeString(out: DataOutputStream, value: String, maxBytes: Int) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= maxBytes && '\u0000' !in value) { "Invalid broker string" }
        out.writeShort(bytes.size)
        out.write(bytes)
    }

    private fun readString(input: DataInputStream, maxBytes: Int): String {
        val length = input.readUnsignedShort()
        require(length <= maxBytes) { "Broker string is too long" }
        val bytes = ByteArray(length).also(input::readFully)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val value = decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        require('\u0000' !in value) { "Invalid broker string" }
        return value
    }

    private fun writeUuid(out: DataOutputStream, uuid: UUID) {
        out.writeLong(uuid.mostSignificantBits)
        out.writeLong(uuid.leastSignificantBits)
    }

    private fun readUuid(input: DataInputStream): UUID = UUID(input.readLong(), input.readLong())
}
