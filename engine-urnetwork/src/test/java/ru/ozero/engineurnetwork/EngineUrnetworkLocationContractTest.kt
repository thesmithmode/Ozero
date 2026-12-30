package ru.ozero.engineurnetwork

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.auth.ClientJwtResult
import ru.ozero.engineurnetwork.auth.GuestJwtResult
import ru.ozero.engineurnetwork.auth.UrnetworkAuthService
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineUrnetworkLocationContractTest {

    @Test
    fun `ipProbeRoute возвращает AutoSelected когда selectedLocation null (Best Available режим)`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        val route = e.ipProbeRoute(0)
        assertIs<ru.ozero.enginescore.IpProbeRoute.AutoSelected>(
            route,
            "selectedLocation==null = Best Available режим. UI обязан показывать 'Авто', " +
                "не ошибку 'не удалось получить IP'.",
        )
    }

    @Test
    fun `exitNodeStrategy returns AutoSelected when selectedLocation is null`() = runTest {
        val (e, _, _) = urnetworkContractEngine()
        val strategy = e.exitNodeStrategy(0)
        assertIs<ExitNodeStrategy.AutoSelected>(strategy)
    }

    @Test
    fun `exitNodeStrategy returns AutoSelected when selectedLocation is SDK best available token`() = runTest {
        val bridge = FakeUrnetworkSdkBridge().also {
            it.selectedLocationResult = object : UrnetworkSdkBridge.LocationToken {
                override val countryCode = null
                override val bestAvailable = true
            }
        }
        val (e, _, _) = urnetworkContractEngine(bridge = bridge)
        val strategy = e.exitNodeStrategy(0)
        assertIs<ExitNodeStrategy.AutoSelected>(strategy)
    }

    @Test
    fun `ipProbeRoute возвращает StaticLocation с кодом когда selectedLocation валидный`() = runTest {
        val bridge = FakeUrnetworkSdkBridge().also {
            it.selectedLocationResult = object : UrnetworkSdkBridge.LocationToken {
                override val countryCode = "IN"
            }
            it.locationInfoResult = UrnetworkSdkBridge.LocationInfo(
                country = "India",
                countryCode = "IN",
                name = "India",
            )
        }
        val (e, _, _) = urnetworkContractEngine(bridge = bridge)
        val route = e.ipProbeRoute(0)
        assertIs<ru.ozero.enginescore.IpProbeRoute.StaticLocation>(route)
        assertEquals("IN", route.countryCode)
        assertEquals("India", route.country)
    }

    @Test
    fun `exitNodeStrategy returns LocationOnly when selectedLocation is valid`() = runTest {
        val bridge = FakeUrnetworkSdkBridge().also {
            it.selectedLocationResult = object : UrnetworkSdkBridge.LocationToken {
                override val countryCode = "IN"
            }
            it.locationInfoResult = UrnetworkSdkBridge.LocationInfo(
                country = "India",
                countryCode = "IN",
                name = "India",
            )
        }
        val (e, _, _) = urnetworkContractEngine(bridge = bridge)
        val strategy = e.exitNodeStrategy(0)
        val location = assertIs<ExitNodeStrategy.LocationOnly>(strategy)
        assertEquals("IN", location.countryCode)
        assertEquals("India", location.country)
    }

    @Test
    fun `ipProbeRoute возвращает StaticLocation с null country когда country и name оба null`() = runTest {
        val bridge = FakeUrnetworkSdkBridge().also {
            it.selectedLocationResult = object : UrnetworkSdkBridge.LocationToken {
                override val countryCode = "US"
            }
            it.locationInfoResult = UrnetworkSdkBridge.LocationInfo(
                country = null,
                countryCode = "US",
                name = null,
            )
        }
        val (e, _, _) = urnetworkContractEngine(bridge = bridge)
        val route = e.ipProbeRoute(0)
        assertIs<ru.ozero.enginescore.IpProbeRoute.StaticLocation>(route)
        assertNull(route.country)
        assertEquals("US", route.countryCode)
    }

    @Test
    fun `start с пустым selectedLocation fallback на config_region в setPreferredLocation`() = runTest {
        val bridge = FakeUrnetworkSdkBridge()
        val (e, _, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj", bridge = bridge)
        e.start(EngineConfig.Urnetwork(jwtToken = "", region = "us"), Upstream.None)
        val pref = bridge.lastPreferredLocation
        assertNotNull(pref, "setPreferredLocation должен быть вызван с не-null selection — config.region передан")
        assertEquals("US", pref.countryCode)
        assertNull(pref.region)
        assertNull(pref.city)
    }

    @Test
    fun `start с заполненным selectedLocation игнорирует config_region — store wins`() = runTest {
        val bridge = FakeUrnetworkSdkBridge()
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byJwt = "j",
                byClientJwt = "cj",
                selectedLocation = UrnetworkLocationSelection(
                    countryCode = "DE",
                    region = "Bavaria",
                    city = "Munich",
                ),
            ),
        )
        val engine = EngineUrnetwork(store, bridge, RealUrnetworkJwtBootstrapper(store, FakeAuthService(), null))
        engine.start(EngineConfig.Urnetwork(jwtToken = "", region = "us"), Upstream.None)
        val pref = bridge.lastPreferredLocation
        assertNotNull(pref)
        assertEquals("DE", pref.countryCode)
        assertEquals("Bavaria", pref.region)
        assertEquals("Munich", pref.city)
    }

    @Test
    fun `start с пустым selectedLocation И пустым config_region передаёт null в setPreferredLocation`() = runTest {
        val bridge = FakeUrnetworkSdkBridge()
        val (e, _, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj", bridge = bridge)
        e.start(EngineConfig.Urnetwork(jwtToken = "", region = null), Upstream.None)
        assertEquals(1, bridge.preferredLocationCalls)
        assertNull(bridge.lastPreferredLocation, "Пустая selection → normalized() → null → auto-best")
    }

    @Test
    fun `start с provideEnabled=true вызывает setProvidePaused(false) на bridge`() = runTest {
        val bridge = FakeUrnetworkSdkBridge()
        val (e, _, _) = urnetworkContractEngine(byJwt = "j", byClientJwt = "cj", provideEnabled = true, bridge = bridge)
        e.start(urnetworkContractBaseConfig, Upstream.None)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `start игнорирует legacy provideEnabled false и включает provider`() = runTest {
        val bridge = FakeUrnetworkSdkBridge()
        val (e, _, _) = urnetworkContractEngine(
            byJwt = "j", byClientJwt = "cj", provideEnabled = false, bridge = bridge,
        )
        e.start(urnetworkContractBaseConfig, Upstream.None)
        assertEquals(false, bridge.lastProvidePaused)
    }
}
