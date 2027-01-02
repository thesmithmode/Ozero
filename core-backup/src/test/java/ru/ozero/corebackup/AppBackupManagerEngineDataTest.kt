package ru.ozero.corebackup

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.UrnetworkProvideControlMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType
import ru.ozero.engineurnetwork.auth.InMemoryUrnetworkDeviceIdentity
import ru.ozero.engineurnetwork.withUrnetworkLocationWrite
import ru.ozero.enginewarp.AwgParams

@OptIn(ExperimentalCoroutinesApi::class)
class AppBackupManagerEngineDataTest {

    private val fixture = AppBackupManagerFixture()

    @Test
    fun `URnetwork restore waits for the shared location writer before either store changes`() = runTest {
        val original = fixture.makeMinimalBackup()
        val backup = original.copy(
            settings = original.settings.copy(urnetworkCountryCode = "DE"),
            urnetwork = BackupUrnetwork(selectedLocation = BackupUrnetworkLocation("DE", "Bavaria", "Munich")),
        )

        val originalLocation = fixture.urnStore.config().first().selectedLocation
        val restore = withUrnetworkLocationWrite {
            launch { fixture.manager.import(backup, setOf(BackupCategory.URNETWORK)) }.also {
                runCurrent()
                assertNull(fixture.ozeroDs.data.first()[SettingsKeys.URNETWORK_COUNTRY_CODE])
                assertEquals(originalLocation, fixture.urnStore.config().first().selectedLocation)
            }
        }
        restore.join()

        assertEquals("DE", fixture.ozeroDs.data.first()[SettingsKeys.URNETWORK_COUNTRY_CODE])
        assertEquals("DE", fixture.urnStore.config().first().selectedLocation?.countryCode)
    }

    @Test
    fun `restore without URnetwork does not wait for the location writer`() = runTest {
        val original = fixture.makeMinimalBackup()
        val backup = original.copy(settings = original.settings.copy(ipv6Enabled = true))

        withUrnetworkLocationWrite {
            val restore = launch { fixture.manager.import(backup, setOf(BackupCategory.GENERAL_SETTINGS)) }
            runCurrent()
            assertTrue(restore.isCompleted)
            assertEquals(true, fixture.ozeroDs.data.first()[SettingsKeys.IPV6_ENABLED])
        }
    }

    @Test
    fun `export — WARP слоты конвертируются корректно`() = runTest {
        fixture.warpStore.slots.value = listOf(fixture.sampleWarpSlot)
        val data = fixture.manager.export()
        assertEquals(1, data.warpSlots.size)
        assertEquals("warp-id-1", data.warpSlots[0].id)
        assertEquals(5, data.warpSlots[0].awgJc)
    }

    @Test
    fun `export — URnetwork config все поля`() = runTest {
        fixture.urnStore.inject {
            it.copy(
                byJwt = "jwt-token",
                byClientJwt = "client-jwt",
                devicePubkey = "pub-key-1",
                deviceNetworkName = "device-name-1",
                windowType = UrnetworkWindowType.QUALITY,
                fixedIpSize = true,
                allowDirect = false,
                provideEnabled = false,
                provideControlMode = UrnetworkProvideControlMode.AUTO,
                provideNetworkMode = UrnetworkProvideNetworkMode.ALL,
                selectedLocation = UrnetworkLocationSelection("DE", "Bavaria", "Munich"),
            )
        }
        val data = fixture.manager.export()
        assertEquals("jwt-token", data.urnetwork.byJwt)
        assertEquals("client-jwt", data.urnetwork.byClientJwt)
        assertEquals("pub-key-1", data.urnetwork.devicePubkey)
        assertEquals(44, data.urnetwork.deviceSeed?.length)
        assertEquals("device-name-1", data.urnetwork.deviceNetworkName)
        assertEquals("quality", data.urnetwork.windowType)
        assertEquals(true, data.urnetwork.fixedIpSize)
        assertEquals(false, data.urnetwork.allowDirect)
        assertEquals(true, data.urnetwork.provideEnabled)
        assertEquals("always", data.urnetwork.provideControlMode)
        assertEquals("all", data.urnetwork.provideNetworkMode)
        assertEquals("DE", data.urnetwork.selectedLocation?.countryCode)
        assertEquals("Bavaria", data.urnetwork.selectedLocation?.region)
        assertEquals("Munich", data.urnetwork.selectedLocation?.city)
    }

    @Test
    fun `import — Urnetwork prefs восстанавливаются`() = runTest {
        val importedIdentity = InMemoryUrnetworkDeviceIdentity(ByteArray(32) { 9 })
        val importingManager = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fixture.fptnStore,
            urnetworkDeviceIdentity = importedIdentity,
        )
        val data = fixture.makeMinimalBackup().copy(
            urnetwork = BackupUrnetwork(
                byJwt = "imported-jwt",
                byClientJwt = "imported-client-jwt",
                devicePubkey = "imported-pub",
                deviceSeed = fixture.manager.export().urnetwork.deviceSeed,
                deviceNetworkName = "imported-device",
                windowType = "speed",
                fixedIpSize = true,
                allowDirect = false,
                provideEnabled = false,
                provideControlMode = "auto",
                provideNetworkMode = "all",
                selectedLocation = BackupUrnetworkLocation("ES", "Madrid", "Madrid"),
            ),
        )
        importingManager.import(data)

        val cfg = fixture.urnStore.config().first()
        assertEquals("imported-jwt", cfg.byJwt)
        assertEquals("imported-client-jwt", cfg.byClientJwt)
        assertEquals("imported-pub", cfg.devicePubkey)
        assertEquals("imported-device", cfg.deviceNetworkName)
        assertEquals(UrnetworkWindowType.SPEED, cfg.windowType)
        assertEquals(true, cfg.fixedIpSize)
        assertEquals(false, cfg.allowDirect)
        assertEquals(true, cfg.provideEnabled)
        assertEquals(UrnetworkProvideControlMode.ALWAYS, cfg.provideControlMode)
        assertEquals(UrnetworkProvideNetworkMode.ALL, cfg.provideNetworkMode)
        assertEquals("ES", cfg.selectedLocation.countryCode)
        assertEquals("Madrid", cfg.selectedLocation.city)
        assertEquals(fixture.urnIdentity.pubkeyBase58(), importedIdentity.pubkeyBase58())
    }

    @Test
    fun `import categories — только URNETWORK — WARP не трогает`() = runTest {
        fixture.warpStore.slots.value = listOf(fixture.sampleWarpSlot)
        val data = fixture.makeMinimalBackup().copy(
            warpSlots = emptyList(),
            urnetwork = BackupUrnetwork(byJwt = "new-jwt"),
        )
        fixture.manager.import(data, setOf(BackupCategory.URNETWORK))

        assertEquals(listOf(fixture.sampleWarpSlot), fixture.warpStore.slots.value)
        assertEquals("new-jwt", fixture.urnStore.config().first().byJwt)
    }

    @Test
    fun `import urnetwork ignores invalid seed and preserves current nullable fields`() = runTest {
        fixture.urnStore.inject {
            it.copy(
                byJwt = "old-jwt",
                windowType = UrnetworkWindowType.QUALITY,
                fixedIpSize = true,
                allowDirect = false,
                provideEnabled = false,
                provideControlMode = UrnetworkProvideControlMode.ALWAYS,
                provideNetworkMode = UrnetworkProvideNetworkMode.WIFI,
                selectedLocation = UrnetworkLocationSelection("US", "CA", "LA"),
            )
        }
        val beforeSeed = fixture.urnIdentity.pubkeyBase58()

        fixture.manager.import(
            fixture.makeMinimalBackup().copy(
                urnetwork = BackupUrnetwork(
                    deviceSeed = "bad",
                    selectedLocation = BackupUrnetworkLocation(null, "Region", "City"),
                ),
            ),
            setOf(BackupCategory.URNETWORK),
        )

        val cfg = fixture.urnStore.config().first()
        assertEquals("old-jwt", cfg.byJwt)
        assertEquals(UrnetworkWindowType.QUALITY, cfg.windowType)
        assertEquals(true, cfg.fixedIpSize)
        assertEquals(false, cfg.allowDirect)
        assertEquals(true, cfg.provideEnabled)
        assertEquals(UrnetworkProvideControlMode.ALWAYS, cfg.provideControlMode)
        assertEquals(UrnetworkProvideNetworkMode.WIFI, cfg.provideNetworkMode)
        assertEquals(null, cfg.selectedLocation.countryCode)
        assertEquals("Region", cfg.selectedLocation.region)
        assertEquals("City", cfg.selectedLocation.city)
        assertEquals(beforeSeed, fixture.urnIdentity.pubkeyBase58())
    }

    @Test
    fun `import urnetwork applies raw enum values and decoded seed`() = runTest {
        val importedIdentity = InMemoryUrnetworkDeviceIdentity(ByteArray(32) { 0 })
        val importingManager = AppBackupManager(
            fixture.ozeroDs,
            fixture.warpStore,
            fixture.urnStore,
            fixture.splitDao,
            fixture.fptnStore,
            urnetworkDeviceIdentity = importedIdentity,
        )

        importingManager.import(
            fixture.makeMinimalBackup().copy(
                urnetwork = BackupUrnetwork(
                    deviceSeed = fixture.manager.export().urnetwork.deviceSeed,
                    windowType = "speed",
                    fixedIpSize = false,
                    allowDirect = true,
                    provideEnabled = true,
                    provideControlMode = "always",
                    provideNetworkMode = "public",
                ),
            ),
            setOf(BackupCategory.URNETWORK),
        )

        val cfg = fixture.urnStore.config().first()
        assertEquals(UrnetworkWindowType.SPEED, cfg.windowType)
        assertEquals(false, cfg.fixedIpSize)
        assertEquals(true, cfg.allowDirect)
        assertEquals(true, cfg.provideEnabled)
        assertEquals(UrnetworkProvideControlMode.ALWAYS, cfg.provideControlMode)
        assertEquals(UrnetworkProvideNetworkMode.WIFI, cfg.provideNetworkMode)
        assertEquals(fixture.urnIdentity.pubkeyBase58(), importedIdentity.pubkeyBase58())
    }

    @Test
    fun `import — WARP пустой — replaceAll не вызывается`() = runTest {
        fixture.warpStore.slots.value = listOf(fixture.sampleWarpSlot)
        fixture.manager.import(fixture.makeMinimalBackup())
        assertEquals(listOf(fixture.sampleWarpSlot), fixture.warpStore.slots.value)
    }

    @Test
    fun `import warp restores optional amnezia values when present`() = runTest {
        val slot = BackupWarpSlot(
            id = "slot-id",
            name = "Renamed",
            isActive = false,
            privateKey = "priv",
            publicKey = "pub",
            peerPublicKey = "peer",
            peerEndpoint = "1.2.3.4:2408",
            interfaceAddressV4 = "172.16.0.2/32",
            interfaceAddressV6 = "2606:4700:110::2/128",
            accountLicense = "license",
            mtu = 1400,
            dnsServers = listOf("9.9.9.9"),
            keepaliveSeconds = 30,
            awgJc = 1,
            awgJmin = 2,
            awgJmax = 3,
            awgS1 = 4,
            awgS2 = 5,
            awgH1 = 6L,
            awgH2 = 7L,
            awgH3 = 8L,
            awgH4 = 9L,
            awgS3 = 10,
            awgS4 = 11,
            awgI1 = 12,
            awgI2 = 13,
            awgI3 = 14,
            awgI4 = 15,
            awgI5 = 16,
            awgI1Hex = "0c",
            awgI2Hex = "0d",
            awgI3Hex = "0e",
            awgI4Hex = "0f",
            awgI5Hex = "10",
        )

        fixture.manager.import(fixture.makeMinimalBackup().copy(warpSlots = listOf(slot)), setOf(BackupCategory.WARP))

        val restored = fixture.warpStore.slots.value.single()
        assertEquals("slot-id", restored.id)
        assertEquals("Renamed", restored.name)
        assertEquals(false, restored.isActive)
        assertEquals(1400, restored.config.mtu)
        assertEquals(listOf("9.9.9.9"), restored.config.dnsServers)
        assertEquals(10, restored.config.awgParams.underloadPacketJunkSize)
        assertEquals(16, restored.config.awgParams.payloadPacketSizeCount3)
        assertEquals("0c", restored.config.awgParams.payloadHexI1)
        assertEquals("10", restored.config.awgParams.payloadHexI5)
    }

    @Test
    fun `import warp uses awg defaults when optional amnezia values are absent`() = runTest {
        fixture.manager.import(
            fixture.makeMinimalBackup().copy(
                warpSlots = listOf(
                    BackupWarpSlot(
                        id = "slot-id",
                        name = "Defaulted",
                        isActive = true,
                        privateKey = "priv",
                        publicKey = "pub",
                        peerPublicKey = "peer",
                        peerEndpoint = "1.2.3.4:2408",
                        interfaceAddressV4 = "172.16.0.2/32",
                        interfaceAddressV6 = "2606:4700:110::2/128",
                        accountLicense = "",
                        mtu = 1280,
                        dnsServers = emptyList(),
                        keepaliveSeconds = 25,
                        awgJc = 1,
                        awgJmin = 2,
                        awgJmax = 3,
                        awgS1 = 4,
                        awgS2 = 5,
                        awgH1 = 6L,
                        awgH2 = 7L,
                        awgH3 = 8L,
                        awgH4 = 9L,
                    ),
                ),
            ),
            setOf(BackupCategory.WARP),
        )

        val awg = fixture.warpStore.slots.value.single().config.awgParams
        assertEquals(AwgParams.DEFAULT_S3, awg.underloadPacketJunkSize)
        assertEquals(AwgParams.DEFAULT_S4, awg.payloadPacketJunkSize)
        assertEquals(AwgParams.DEFAULT_I1, awg.payloadPacketSizeCount1)
        assertEquals(AwgParams.DEFAULT_I2, awg.payloadPacketSizeCount2)
        assertEquals(AwgParams.DEFAULT_I3, awg.specialJunk3)
        assertEquals(AwgParams.DEFAULT_I4, awg.specialJunk4)
        assertEquals(AwgParams.DEFAULT_I5, awg.payloadPacketSizeCount3)
        assertNull(awg.payloadHexI1)
        assertNull(awg.payloadHexI5)
    }
}
