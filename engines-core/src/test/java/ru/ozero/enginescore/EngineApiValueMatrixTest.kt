package ru.ozero.enginescore

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EngineApiValueMatrixTest {
    @Test
    fun explicitSingboxUpstreamNamesTheByeDpiEngine() {
        assertEquals(EngineId.BYEDPI, EngineChains.singboxExplicitUpstream)
    }

    @ParameterizedTest
    @MethodSource("capabilityCases")
    fun `capability matrix preserves every feature flag and generated value contract`(
        value: EngineCapabilities,
        expected: List<Boolean>,
    ) {
        assertEquals(
            expected,
            listOf(
                value.supportsTcp,
                value.supportsUdp,
                value.supportsDoH,
                value.localOnly,
                value.requiresServer,
                value.supportsUpstreamSocks,
                value.providesLocalSocks,
                value.providesLocalSocksWithoutUpstream,
                value.requiresRoutedProbe,
            ),
        )
        assertEquals(value, value.copy())
        assertEquals(value.hashCode(), value.copy().hashCode())
        assertEquals(value.toString(), value.copy().toString())
        listOf(
            value.copy(supportsTcp = !value.supportsTcp),
            value.copy(supportsUdp = !value.supportsUdp),
            value.copy(supportsDoH = !value.supportsDoH),
            value.copy(localOnly = !value.localOnly),
            value.copy(requiresServer = !value.requiresServer),
            value.copy(supportsUpstreamSocks = !value.supportsUpstreamSocks),
            value.copy(providesLocalSocks = !value.providesLocalSocks),
            value.copy(providesLocalSocksWithoutUpstream = !value.providesLocalSocksWithoutUpstream),
            value.copy(requiresRoutedProbe = !value.requiresRoutedProbe),
        ).forEach { changed -> assertNotEquals(value, changed) }
    }

    @ParameterizedTest
    @MethodSource("statsCases")
    fun `stats matrix preserves zero negative and maximum counters`(
        value: EngineStats,
        expectedBytesIn: Long,
        expectedBytesOut: Long,
        expectedConnectedSince: Long,
        expectedActiveConnections: Int,
    ) {
        assertEquals(expectedBytesIn, value.bytesIn)
        assertEquals(expectedBytesOut, value.bytesOut)
        assertEquals(expectedConnectedSince, value.connectedSince)
        assertEquals(expectedActiveConnections, value.activeConnections)
        assertEquals(value, value.copy())
        assertEquals(value.hashCode(), value.copy().hashCode())
        assertEquals(value.toString(), value.copy().toString())
        assertNotEquals(value, value.copy(bytesIn = value.bytesIn + 1))
        assertNotEquals(value, value.copy(bytesOut = value.bytesOut + 1))
        assertNotEquals(value, value.copy(connectedSince = value.connectedSince + 1))
        assertNotEquals(value, value.copy(activeConnections = value.activeConnections + 1))
    }

    @ParameterizedTest
    @MethodSource("exitNodeCases")
    fun `exit node strategy variants retain nullable and non nullable payloads`(
        value: ExitNodeStrategy,
        expected: List<String?>,
    ) {
        when (value) {
            ExitNodeStrategy.DirectHttp -> assertEquals(emptyList(), expected)
            is ExitNodeStrategy.ViaSocks -> assertEquals(listOf(value.host, value.port.toString()), expected)
            is ExitNodeStrategy.LocationOnly -> assertEquals(listOf(value.country, value.countryCode), expected)
            is ExitNodeStrategy.ProviderLabel ->
                assertEquals(listOf(value.label, value.ip, value.countryCode), expected)
            is ExitNodeStrategy.AutoSelected -> assertEquals(listOf(value.label), expected)
            is ExitNodeStrategy.Unavailable -> assertEquals(listOf(value.reason), expected)
        }
        val equalCopy = exitNodeEqualCopy(value)
        assertEquals(value, equalCopy)
        assertEquals(value.hashCode(), equalCopy.hashCode())
        val changedCopy = exitNodeChangedCopy(value)
        assertNotEquals(value, changedCopy)
        assertTrue(value.toString().isNotBlank())
    }

    private fun exitNodeEqualCopy(value: ExitNodeStrategy): ExitNodeStrategy = when (value) {
        ExitNodeStrategy.DirectHttp -> ExitNodeStrategy.DirectHttp
        is ExitNodeStrategy.ViaSocks -> value.copy(host = value.host, port = value.port)
        is ExitNodeStrategy.LocationOnly -> value.copy(country = value.country, countryCode = value.countryCode)
        is ExitNodeStrategy.ProviderLabel ->
            value.copy(label = value.label, ip = value.ip, countryCode = value.countryCode)
        is ExitNodeStrategy.AutoSelected -> value.copy(label = value.label)
        is ExitNodeStrategy.Unavailable -> value.copy(reason = value.reason)
    }

    private fun exitNodeChangedCopy(value: ExitNodeStrategy): ExitNodeStrategy = when (value) {
        ExitNodeStrategy.DirectHttp -> ExitNodeStrategy.Unavailable("changed")
        is ExitNodeStrategy.ViaSocks -> value.copy(port = value.port + 1)
        is ExitNodeStrategy.LocationOnly -> value.copy(country = "changed")
        is ExitNodeStrategy.ProviderLabel -> value.copy(label = "changed")
        is ExitNodeStrategy.AutoSelected -> value.copy(label = "changed")
        is ExitNodeStrategy.Unavailable -> value.copy(reason = "changed")
    }

    @ParameterizedTest
    @MethodSource("ipProbeRouteCases")
    fun `ip probe route variants retain optional and required values`(
        value: IpProbeRoute,
        expected: List<String?>,
    ) {
        when (value) {
            IpProbeRoute.Default -> assertEquals(emptyList(), expected)
            IpProbeRoute.AutoSelected -> assertEquals(emptyList(), expected)
            is IpProbeRoute.Socks -> assertEquals(listOf(value.host, value.port.toString()), expected)
            is IpProbeRoute.StaticLocation -> assertEquals(listOf(value.country, value.countryCode, value.ip), expected)
            is IpProbeRoute.Unavailable -> assertEquals(listOf(value.reason), expected)
        }
        val equalCopy = ipProbeRouteEqualCopy(value)
        assertEquals(value, equalCopy)
        assertEquals(value.hashCode(), equalCopy.hashCode())
        val changedCopy = ipProbeRouteChangedCopy(value)
        assertNotEquals(value, changedCopy)
        assertTrue(value.toString().isNotBlank())
    }

    private fun ipProbeRouteEqualCopy(value: IpProbeRoute): IpProbeRoute = when (value) {
        IpProbeRoute.Default -> IpProbeRoute.Default
        IpProbeRoute.AutoSelected -> IpProbeRoute.AutoSelected
        is IpProbeRoute.Socks -> value.copy(host = value.host, port = value.port)
        is IpProbeRoute.StaticLocation ->
            value.copy(country = value.country, countryCode = value.countryCode, ip = value.ip)
        is IpProbeRoute.Unavailable -> value.copy(reason = value.reason)
    }

    private fun ipProbeRouteChangedCopy(value: IpProbeRoute): IpProbeRoute = when (value) {
        IpProbeRoute.Default -> IpProbeRoute.AutoSelected
        IpProbeRoute.AutoSelected -> IpProbeRoute.Default
        is IpProbeRoute.Socks -> value.copy(port = value.port - 1)
        is IpProbeRoute.StaticLocation -> value.copy(country = "changed")
        is IpProbeRoute.Unavailable -> value.copy(reason = "changed")
    }

    @ParameterizedTest
    @MethodSource("probeResultCases")
    fun `probe result matrix distinguishes success failure defaults and causes`(
        value: ProbeResult,
        expectedLatency: Long?,
        expectedReason: String?,
        expectedCode: ProbeResult.Failure.Code?,
        expectedCause: Throwable?,
    ) {
        when (value) {
            is ProbeResult.Success -> {
                assertEquals(expectedLatency, value.latencyMs)
                assertEquals(value, value.copy())
                assertNull(expectedReason)
            }
            is ProbeResult.Failure -> {
                assertEquals(expectedReason, value.reason)
                assertEquals(expectedCode, value.code)
                assertSame(expectedCause, value.cause)
                assertEquals(value, value.copy())
                assertEquals(value.hashCode(), value.copy().hashCode())
                assertTrue(value.toString().isNotBlank())
            }
        }
    }

    @ParameterizedTest
    @MethodSource("startResultCases")
    fun `start result matrix preserves success ports and failure causes`(
        value: StartResult,
        expectedPort: Int?,
        expectedReason: String?,
        expectedCause: Throwable?,
    ) {
        when (value) {
            is StartResult.Success -> {
                assertEquals(expectedPort, value.socksPort)
                assertEquals(value, value.copy())
            }
            is StartResult.Failure -> {
                assertEquals(expectedReason, value.reason)
                assertSame(expectedCause, value.cause)
                assertEquals(value, value.copy())
            }
        }
    }

    @ParameterizedTest
    @MethodSource("upstreamCases")
    fun `upstream matrix preserves none socks and http endpoint values`(
        value: Upstream,
        expectedHost: String?,
        expectedPort: Int?,
    ) {
        when (value) {
            Upstream.None -> {
                assertNull(expectedHost)
                assertNull(expectedPort)
            }
            is Upstream.Socks5 -> {
                assertEquals(expectedHost, value.host)
                assertEquals(expectedPort, value.port)
                assertEquals(value, value.copy())
            }
            is Upstream.Http -> {
                assertEquals(expectedHost, value.host)
                assertEquals(expectedPort, value.port)
                assertEquals(value, value.copy())
            }
        }
        assertTrue(value.toString().isNotBlank())
    }

    @ParameterizedTest
    @MethodSource("wireGuardCases")
    fun `wireguard config matrix retains edge settings and never prints private key`(
        value: WireGuardOutboundConfig,
        expectedMtu: Int,
        expectedKeepalive: Int,
        expectedAddressCount: Int,
    ) {
        assertEquals(expectedMtu, value.mtu)
        assertEquals(expectedKeepalive, value.keepaliveSeconds)
        assertEquals(expectedAddressCount, value.localAddresses.size)
        assertEquals(value, value.copy())
        assertEquals(value.hashCode(), value.copy().hashCode())
        val rendered = value.toString()
        assertTrue(rendered.contains("server=${value.serverHost}:${value.serverPort}"))
        assertTrue(rendered.contains("mtu=$expectedMtu"))
        assertTrue(rendered.contains("addrs=$expectedAddressCount"))
        assertFalse(rendered.contains(value.privateKey))
        assertFalse(rendered.contains(value.peerPublicKey))
    }

    @Test
    fun `preflight result matrix returns ok and failure without changing socket protector`() = runTest {
        val socket = Socket()
        var protectedSocket: Socket? = null
        val protector = SocketProtector { candidate ->
            protectedSocket = candidate
            false
        }
        val ok = EnginePreflight { supplied ->
            assertFalse(supplied.protect(socket))
            EnginePreflight.Result.Ok
        }.probe(protector)
        assertSame(socket, protectedSocket)
        assertSame(EnginePreflight.Result.Ok, ok)

        val failure = EnginePreflight { EnginePreflight.Result.Fail("unreachable") }.probe(protector)
        assertEquals(EnginePreflight.Result.Fail("unreachable"), failure)
        assertEquals("unreachable", assertIs<EnginePreflight.Result.Fail>(failure).reason)
        socket.close()
    }

    @Test
    fun `tun acceptor matrix dispatches file descriptors and returns either outcome`() = runTest {
        val received = mutableListOf<Int>()
        val acceptor = object : TunFdAcceptor {
            override suspend fun attachTun(tunFd: Int): TunAttachResult {
                received += tunFd
                return if (tunFd < 0) TunAttachResult.Failure("invalid fd") else TunAttachResult.Success
            }
        }

        assertSame(TunAttachResult.Success, acceptor.attachTun(0))
        assertEquals(TunAttachResult.Failure("invalid fd"), acceptor.attachTun(-1))
        assertEquals(listOf(0, -1), received)
    }

    companion object {
        @JvmStatic
        fun capabilityCases() = listOf(
            Arguments.of(
                EngineCapabilities(true, true, true, false, true, false),
                listOf(true, true, true, false, true, false, true, true, false),
            ),
            Arguments.of(
                EngineCapabilities(
                    supportsTcp = false,
                    supportsUdp = false,
                    supportsDoH = false,
                    localOnly = true,
                    requiresServer = false,
                    supportsUpstreamSocks = true,
                    providesLocalSocks = false,
                    providesLocalSocksWithoutUpstream = false,
                    requiresRoutedProbe = true,
                ),
                listOf(false, false, false, true, false, true, false, false, true),
            ),
            Arguments.of(
                EngineCapabilities(false, true, false, true, true, true, true, false, true),
                listOf(false, true, false, true, true, true, true, false, true),
            ),
        )

        @JvmStatic
        fun statsCases() = listOf(
            Arguments.of(EngineStats(), 0L, 0L, 0L, 0),
            Arguments.of(
                EngineStats(Long.MAX_VALUE, Long.MIN_VALUE, -1L, Int.MAX_VALUE),
                Long.MAX_VALUE,
                Long.MIN_VALUE,
                -1L,
                Int.MAX_VALUE,
            ),
            Arguments.of(
                EngineStats(-1L, 1L, Long.MAX_VALUE, Int.MIN_VALUE),
                -1L,
                1L,
                Long.MAX_VALUE,
                Int.MIN_VALUE,
            ),
        )

        @JvmStatic
        fun exitNodeCases() = listOf(
            Arguments.of(ExitNodeStrategy.DirectHttp, emptyList<String?>()),
            Arguments.of(ExitNodeStrategy.ViaSocks("::1", 0), listOf("::1", "0")),
            Arguments.of(ExitNodeStrategy.LocationOnly(null, null), listOf(null, null)),
            Arguments.of(ExitNodeStrategy.LocationOnly("", ""), listOf("", "")),
            Arguments.of(ExitNodeStrategy.ProviderLabel("label", null, null), listOf("label", null, null)),
            Arguments.of(
                ExitNodeStrategy.ProviderLabel("label", "192.0.2.1", "ZZ"),
                listOf("label", "192.0.2.1", "ZZ"),
            ),
            Arguments.of(ExitNodeStrategy.AutoSelected(), listOf("Авто")),
            Arguments.of(ExitNodeStrategy.Unavailable("offline"), listOf("offline")),
        )

        @JvmStatic
        fun ipProbeRouteCases() = listOf(
            Arguments.of(IpProbeRoute.Default, emptyList<String?>()),
            Arguments.of(IpProbeRoute.AutoSelected, emptyList<String?>()),
            Arguments.of(IpProbeRoute.Socks("::1", 65_535), listOf("::1", "65535")),
            Arguments.of(IpProbeRoute.StaticLocation(null, null, null), listOf(null, null, null)),
            Arguments.of(IpProbeRoute.StaticLocation("US", "US", "2001:db8::1"), listOf("US", "US", "2001:db8::1")),
            Arguments.of(IpProbeRoute.Unavailable(""), listOf("")),
        )

        @JvmStatic
        fun probeResultCases(): List<Arguments> {
            val cause = IllegalStateException("timeout")
            return listOf(
                Arguments.of(ProbeResult.Success(0L), 0L, null, null, null),
                Arguments.of(ProbeResult.Success(Long.MAX_VALUE), Long.MAX_VALUE, null, null, null),
                Arguments.of(ProbeResult.Failure("offline"), null, "offline", ProbeResult.Failure.Code.UNKNOWN, null),
                Arguments.of(
                    ProbeResult.Failure("route failed", cause, ProbeResult.Failure.Code.ROUTED_PROBE_FAILED),
                    null,
                    "route failed",
                    ProbeResult.Failure.Code.ROUTED_PROBE_FAILED,
                    cause,
                ),
            )
        }

        @JvmStatic
        fun startResultCases(): List<Arguments> {
            val cause = IllegalArgumentException("closed")
            return listOf(
                Arguments.of(StartResult.Success(0), 0, null, null),
                Arguments.of(StartResult.Success(65_535), 65_535, null, null),
                Arguments.of(StartResult.Failure("failed"), null, "failed", null),
                Arguments.of(StartResult.Failure("failed", cause), null, "failed", cause),
            )
        }

        @JvmStatic
        fun upstreamCases() = listOf(
            Arguments.of(Upstream.None, null, null),
            Arguments.of(Upstream.Socks5("::1", 0), "::1", 0),
            Arguments.of(Upstream.Socks5("", 65_535), "", 65_535),
            Arguments.of(Upstream.Http("192.0.2.1", 65_535), "192.0.2.1", 65_535),
            Arguments.of(Upstream.Http("host.invalid", -1), "host.invalid", -1),
        )

        @JvmStatic
        fun wireGuardCases() = listOf(
            Arguments.of(
                WireGuardOutboundConfig("private-key", "peer-key", "::1", 0, emptyList()),
                WireGuardOutboundConfig.DEFAULT_MTU,
                WireGuardOutboundConfig.DEFAULT_KEEPALIVE,
                0,
            ),
            Arguments.of(
                WireGuardOutboundConfig(
                    "another-private-key",
                    "another-peer",
                    "host.invalid",
                    65_535,
                    listOf("::/0"),
                    -1,
                    0,
                ),
                -1,
                0,
                1,
            ),
            Arguments.of(
                WireGuardOutboundConfig(
                    "third-private-key",
                    "third-peer",
                    "192.0.2.1",
                    -1,
                    listOf("10.0.0.0/8", "fd00::/8"),
                    Int.MAX_VALUE,
                    Int.MIN_VALUE,
                ),
                Int.MAX_VALUE,
                Int.MIN_VALUE,
                2,
            ),
        )
    }
}
