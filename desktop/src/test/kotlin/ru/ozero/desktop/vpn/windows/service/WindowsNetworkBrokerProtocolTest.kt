package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

class WindowsNetworkBrokerProtocolTest {
    @Test
    fun `start round trips typed validated route plan`() {
        val request = WindowsNetworkBrokerProtocol.Request.Start(
            UUID.randomUUID(),
            UUID.randomUUID(),
            RoutePlan(
                interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                fwmark = null,
                tunnelRoutes = listOf("0.0.0.0/0", "::/0"),
                bypassRoutes = listOf("198.51.100.8/32"),
                dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
            ),
        )

        assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)))
    }

    @Test
    fun `decoder rejects trailing bytes unsupported operation and oversized frame`() {
        val stop = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), UUID.randomUUID()),
        )
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.decodeRequest(stop + byteArrayOf(0))
        }
        val badOperation = stop.clone().also { it[6] = 99 }
        assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.decodeRequest(badOperation) }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.decodeRequest(ByteArray(WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 1))
        }
    }

    @Test
    fun `decoder rejects invalid exact flow identities even when encoded by an untrusted caller`() {
        val requestId = UUID.randomUUID()
        val leaseId = UUID.randomUUID()
        val invalidFlows = listOf(
            WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
                requestId, leaseId, UUID.randomUUID(), "ozero123456789", 0,
                "10.20.30.40", 50_123, "149.154.175.50",
            ),
            WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
                requestId, leaseId, UUID.randomUUID(), "ozero123456789", 12,
                "10.20.30.40", 0, "149.154.175.50",
            ),
        )

        invalidFlows.forEach { request ->
            val encoded = WindowsNetworkBrokerProtocol.encode(request)
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.decodeRequest(encoded)
            }
        }
    }

    @Test
    fun `decoder validates untrusted WARP start policy and response status fields`() {
        val id = UUID.randomUUID()
        listOf(
            untrustedWarpStart(id, UUID.randomUUID(), "", bypassLan = false, egressOnly = false),
            untrustedWarpStart(id, UUID.randomUUID(), "profile", bypassLan = true, egressOnly = true),
        ).forEach { frame ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.decodeRequest(frame)
            }
        }

        val invalidResponses = listOf(
            WindowsNetworkBrokerProtocol.Response(id, ok = true, errorCode = 1),
            WindowsNetworkBrokerProtocol.Response(id, ok = false, errorCode = 0),
            WindowsNetworkBrokerProtocol.Response(
                id,
                ok = false,
                errorCode = 1,
                tunnelInterfaceName = "ozero123456789",
            ),
            WindowsNetworkBrokerProtocol.Response(id, ok = false, errorCode = 1, processExitCode = 2),
        )
        invalidResponses.forEach { response ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.encode(response))
            }
        }
    }

    @Test
    fun `frame body rejects oversized and truncated payload lengths`() {
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.readFrameBody(
                DataInputStream(ByteArrayInputStream(byteArrayOf())),
                WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 1,
            )
        }
        assertThrows(java.io.EOFException::class.java) {
            WindowsNetworkBrokerProtocol.readFrameBody(
                DataInputStream(ByteArrayInputStream(byteArrayOf(1, 2))),
                3,
            )
        }
    }

    @Test
    fun `framing bounds length before allocating payload`() {
        val bytes = ByteArrayOutputStream().also { output ->
            DataOutputStream(output).writeInt(WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 1)
        }.toByteArray()
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.readFrame(DataInputStream(ByteArrayInputStream(bytes)))
        }
    }

    @Test
    fun `response schema rejects contradictory flags`() {
        val response = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Response(UUID.randomUUID(), ok = false, errorCode = 7),
        )
        assertFalse(WindowsNetworkBrokerProtocol.decodeResponse(response).ok)
        val invalid = response.clone().also { it[27] = 0 }
        assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.decodeResponse(invalid) }
        assertTrue(WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES <= 64 * 1024)
    }

    @Test
    fun `WARP flow protocol carries only the typed exact socket tuple`() {
        val request = WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            flowId = UUID.randomUUID(),
            interfaceName = "ozero-warp",
            interfaceIndex = 17,
            localAddress = "10.20.30.40",
            localPort = 50_123,
            remoteAddress = "149.154.175.50",
        )
        assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)))
    }

    @Test
    fun `health RPC is an empty typed read only request`() {
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)))
    }

    @Test
    fun `WARP policy attachment protocol binds parent and distinct attachment identities`() {
        val leaseId = UUID.randomUUID()
        val attachmentId = UUID.randomUUID()
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute("ozero123456789", "149.154.175.50/32"),
            ),
        )
        val attach = WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy(
            UUID.randomUUID(), leaseId, attachmentId, plan,
        )
        assertEquals(attach, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(attach)))
        val detach = WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy(UUID.randomUUID(), leaseId, attachmentId)
        assertEquals(detach, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(detach)))
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(attach.copy(attachmentId = leaseId))
        }
    }

    @Test
    fun `WARP start accepts only a bounded typed profile and policy`() {
        val request = WindowsNetworkBrokerProtocol.Request.StartWarp(
            UUID.randomUUID(), UUID.randomUUID(),
            "[Interface]\nPrivateKey = redacted\nAddress = 10.0.0.2/32\nDNS = 1.1.1.1\n" +
                "[Peer]\nPublicKey = redacted\nEndpoint = 198.51.100.3:2408\nAllowedIPs = 0.0.0.0/0\n",
            bypassLan = false,
            egressOnly = false,
        )
        assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)))
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(
                request.copy(configIni = "x".repeat(WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(request.copy(bypassLan = true, egressOnly = true))
        }
    }

    @Test
    fun `successful WARP start response returns only Ozero tunnel identity`() {
        val id = UUID.randomUUID()
        val valid = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Response(id, ok = true, tunnelInterfaceName = "ozero123456789"),
        )
        assertEquals("ozero123456789", WindowsNetworkBrokerProtocol.decodeResponse(valid).tunnelInterfaceName)
        val invalid = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Response(id, ok = true, tunnelInterfaceName = "C:\\arbitrary.exe"),
        )
        assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.decodeResponse(invalid) }
    }

    @Test
    fun `successful HEV health responses preserve running and exited process states`() {
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())

        listOf(null, 0, 23).forEach { processExitCode ->
            val response = WindowsNetworkBrokerProtocol.Response(
                requestId = request.requestId,
                ok = true,
                processExitCode = processExitCode,
            )

            val decoded = WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.encode(response))

            assertEquals(response, decoded)
            assertEquals(request.requestId, decoded.requestId)
        }
    }

    @Test
    fun `HEV start protocol contains typed tunnel endpoint and route data only`() {
        val request = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = "ozero",
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = "fc00::1",
            udpMode = true,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = RoutePlan(
                interfaceName = "ozero",
                fwmark = null,
                tunnelRoutes = listOf("0.0.0.0/0", "::/0"),
                bypassRoutes = listOf("198.51.100.8/32"),
            ),
        )

        assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(request)))
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(request.copy(proxyHost = "192.0.2.5"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(request.copy(interfaceName = "../../evil"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkBrokerProtocol.encode(
                request.copy(routePlan = request.routePlan.copy(interfaceName = "other")),
            )
        }
    }

    @Test
    fun `HEV start protocol transports bounded SOCKS authentication without exposing it in diagnostics`() {
        assertThrows(IllegalArgumentException::class.java) { SocksCredentials("sdk\nuser", "secret") }
        assertThrows(IllegalArgumentException::class.java) {
            SocksCredentials("u".repeat(256), "secret")
        }
        val request = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            socksCredentials = SocksCredentials("sdk-user", "sdk-secret"),
            interfaceName = "ozero",
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = null,
            udpMode = false,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = RoutePlan(
                interfaceName = "ozero",
                tunnelRoutes = listOf("0.0.0.0/0"),
                bypassRoutes = listOf("192.0.2.1/32"),
                fwmark = null,
            ),
        )

        val encoded = WindowsNetworkBrokerProtocol.encode(request)
        assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(encoded))
        assertFalse(request.toString().contains("sdk-secret"))
    }

    private fun untrustedWarpStart(
        requestId: UUID,
        leaseId: UUID,
        config: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
    ): ByteArray = ByteArrayOutputStream().use { buffer ->
        DataOutputStream(buffer).use { output ->
            output.writeInt(0x4f5a4e42)
            output.writeShort(2)
            output.writeByte(7)
            output.writeLong(requestId.mostSignificantBits)
            output.writeLong(requestId.leastSignificantBits)
            output.writeLong(leaseId.mostSignificantBits)
            output.writeLong(leaseId.leastSignificantBits)
            val bytes = config.toByteArray(Charsets.UTF_8)
            output.writeShort(bytes.size)
            output.write(bytes)
            output.writeBoolean(bypassLan)
            output.writeBoolean(egressOnly)
        }
        buffer.toByteArray()
    }
}
