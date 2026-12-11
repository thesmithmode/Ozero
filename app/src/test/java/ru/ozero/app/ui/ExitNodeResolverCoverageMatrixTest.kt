package ru.ozero.app.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonnet.IpInfoProvider
import ru.ozero.enginescore.ExitNodeStrategy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExitNodeResolverCoverageMatrixTest {

    @Test
    fun `non-network exit strategies preserve empty and nullable metadata`() = runTest {
        val cases = listOf(
            LocalStrategyCase(
                name = "location without metadata",
                strategy = ExitNodeStrategy.LocationOnly(country = null, countryCode = null),
                expected = IpInfo(
                    ip = "",
                    country = null,
                    countryCode = null,
                    city = null,
                    fetchedAtMs = 321L,
                ),
            ),
            LocalStrategyCase(
                name = "provider label with empty static IP",
                strategy = ExitNodeStrategy.ProviderLabel(label = "", ip = "", countryCode = null),
                expected = IpInfo(ip = "", country = "", countryCode = null, city = null, fetchedAtMs = 321L),
            ),
            LocalStrategyCase(
                name = "provider label without static IP",
                strategy = ExitNodeStrategy.ProviderLabel(label = "Relay", ip = null, countryCode = "XX"),
                expected = IpInfo(ip = "", country = "Relay", countryCode = "XX", city = null, fetchedAtMs = 321L),
            ),
        )

        cases.forEach { case ->
            val provider = MatrixIpInfoProvider()
            val state = ExitNodeResolver(provider, clock = { 321L }).resolve(case.strategy)

            assertEquals(IpInfoState.Loaded(case.expected), state, case.name)
            assertEquals(0, provider.directCalls, case.name)
            assertEquals(0, provider.proxyCalls, case.name)
        }
    }

    @Test
    fun `non network status strategies preserve automatic and unavailable states`() = runTest {
        val cases = listOf(
            StatusStrategyCase(
                "automatic selection",
                ExitNodeStrategy.AutoSelected(label = "custom"),
                IpInfoState.AutoSelected,
            ),
            StatusStrategyCase(
                "empty unavailability reason",
                ExitNodeStrategy.Unavailable(reason = ""),
                IpInfoState.Error(""),
            ),
            StatusStrategyCase(
                "unavailability reason",
                ExitNodeStrategy.Unavailable(reason = "route missing"),
                IpInfoState.Error("route missing"),
            ),
        )

        cases.forEach { case ->
            val provider = MatrixIpInfoProvider()
            val state = ExitNodeResolver(provider, clock = { error("clock must not be used") }).resolve(case.strategy)

            assertEquals(case.expected, state, case.name)
            assertEquals(0, provider.directCalls, case.name)
            assertEquals(0, provider.proxyCalls, case.name)
        }
    }

    @Test
    fun `direct and SOCKS failures map messages and fallback class names`() = runTest {
        val cases = listOf(
            FailureCase(
                "direct message",
                ExitNodeStrategy.DirectHttp,
                "direct network failed",
                "direct network failed",
            ),
            FailureCase("direct without message", ExitNodeStrategy.DirectHttp, "", "IllegalStateException"),
            FailureCase("SOCKS message", ExitNodeStrategy.ViaSocks("host", 1080), "proxy refused", "proxy refused"),
            FailureCase("SOCKS without message", ExitNodeStrategy.ViaSocks("host", 1080), "", "IllegalStateException"),
        )

        cases.forEach { case ->
            val failure = if (case.exceptionMessage.isEmpty()) {
                IllegalStateException()
            } else {
                IllegalStateException(case.exceptionMessage)
            }
            val provider = MatrixIpInfoProvider(result = Result.failure(failure))
            val state = ExitNodeResolver(provider).resolve(case.strategy)

            assertEquals(IpInfoState.Error(case.expectedMessage), state, case.name)
            assertEquals(case.strategy is ExitNodeStrategy.DirectHttp, provider.directCalls == 1, case.name)
            assertEquals(case.strategy is ExitNodeStrategy.ViaSocks, provider.proxyCalls == 1, case.name)
        }
    }

    @Test
    fun `cancellation failures propagate from both network routes`() = runTest {
        val cases = listOf(
            ExitNodeStrategy.DirectHttp,
            ExitNodeStrategy.ViaSocks("host", 1080),
        )

        cases.forEach { strategy ->
            val provider = MatrixIpInfoProvider(result = Result.failure(CancellationException("cancelled")))
            val resolver = ExitNodeResolver(provider)

            assertFailsWith<CancellationException> { resolver.resolve(strategy) }
            assertEquals(strategy is ExitNodeStrategy.DirectHttp, provider.directCalls == 1)
            assertEquals(strategy is ExitNodeStrategy.ViaSocks, provider.proxyCalls == 1)
        }
    }

    private data class LocalStrategyCase(
        val name: String,
        val strategy: ExitNodeStrategy,
        val expected: IpInfo,
    )

    private data class StatusStrategyCase(
        val name: String,
        val strategy: ExitNodeStrategy,
        val expected: IpInfoState,
    )

    private data class FailureCase(
        val name: String,
        val strategy: ExitNodeStrategy,
        val exceptionMessage: String,
        val expectedMessage: String,
    )

    private class MatrixIpInfoProvider(
        private val result: Result<IpInfo> = Result.success(IpInfo("203.0.113.1", "DE", "DE", "Berlin", 1L)),
    ) : IpInfoProvider {
        var directCalls = 0
        var proxyCalls = 0

        override suspend fun fetch(): Result<IpInfo> {
            directCalls++
            return result
        }

        override suspend fun fetchVia(socksHost: String?, socksPort: Int?): Result<IpInfo> {
            proxyCalls++
            return result
        }
    }
}
