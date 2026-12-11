package binaries

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class JacocoExcludesContractTest {

    private val jacocoScript by lazy {
        val file = File("src/main/kotlin/ozero.jacoco.gradle.kts")
        assertThat(file.exists()).isTrue()
        file.readText()
    }

    @Test
    fun `coverage excludes do not hide broad testable production layers`() {
        listOf(
            "\"**/*Service*.*\"",
            "\"**/*Runtime*.*\"",
            "\"**/*Bridge*.*\"",
            "\"**/*Proxy*.*\"",
            "\"**/*Gateway*.*\"",
            "\"**/*Native*.*\"",
            "\"**/*Api*.*\"",
            "\"**/*Task*.*\"",
        ).forEach { mask ->
            assertThat(jacocoScript)
                .withFailMessage("$mask hides testable production code from coverage.")
                .doesNotContain(mask)
        }
    }

    @Test
    fun `coverage keeps root navigation dispatch in the coverage gate`() {
        assertThat(jacocoScript)
            .withFailMessage("RootNavigation routes and action mapping are deterministic and must remain in coverage.")
            .doesNotContain("\"**/ui/RootNavigationKt*.*\"")
        assertThat(jacocoScript)
            .withFailMessage("Root screen composables are production behavior and must stay in coverage.")
            .doesNotContain("\"**/ui/RootNavigationScreensKt*.*\"")
    }

    @Test
    fun `coverage excludes do not hide deterministic business logic`() {
        listOf(
            "StartSequenceCoordinator",
            "ShutdownCoordinator",
            "EngineWatchdogCoordinator",
            "RuntimeFailureRouter",
            "EngineSettingsRestartObserver",
            "EngineRuntimeConfigRestartObserver",
            "ConfigBuilder",
            "RawShareLinksParser",
            "V2RayFmt",
            "V2RayFmtUtils",
            "UriCompat",
            "Ed25519Verifier",
            "LogSanitizer",
            "PersistentLoggers",
            "OzeroVpnService",
            "BinaryDownloader",
            "LockFileParser",
            "WarpConfParser",
            "WarpIniBuilder",
            "AwgParams",
            "BytesFormatter",
            "TunnelController",
            "HealthMonitor",
            "NativeHevTunnelGateway",
            "DownloadBinaryTask",
            "Base58",
            "UrnetworkConfig",
            "UrnetworkContractStatusObserver",
            "UrnetworkDeviceIdentity",
            "UrnetworkPreflight",
            "ChainOrchestrator",
            "Placeholder",
            "UrnetworkLocationSelection",
            "UrnetworkCachedLocation",
            "MasterDnsClientWrapper",
            "MasterDnsClientWrapperContract",
            "MasterDnsPortAllocator",
            "MasterDnsServerDeployer",
            "MasterDnsConfigWriter",
            "MasterDnsResolversCache",
            "SshjMasterDnsDeployer",
            "UrnetworkAuthService",
            "InMemoryUrnetworkConfigStore",
            "AppBackupSerializer",
            "BackupSettingsSerializer",
            "BackupStrategySerializer",
            "BackupWarpSerializer",
            "BackupCategory",
            "BackupWarpSlot",
            "BackupSavedStrategy",
            "BackupJsonExtensionsKt",
            "BackupUrnetworkLocation",
            "RawUpdater",
            "HttpUrlConnectionClient",
            "FptnEngine",
        ).forEach { className ->
            assertThat(jacocoScript)
                .withFailMessage("$className is deterministic production logic and must stay in coverage gate.")
                .doesNotContain(className)
        }
    }

    @Test
    fun `coverage excludes do not hide view model behavior`() {
        assertThat(jacocoScript)
            .withFailMessage("ViewModel state and action logic is testable and must remain in coverage.")
            .doesNotContain("ViewModel")
    }

    @Test
    fun `coverage includes production screen composables`() {
        assertThat(jacocoScript)
            .withFailMessage("Screen composables have Robolectric Compose matrices and must remain in coverage.")
            .doesNotContain("**/ui/**/*ScreenKt*.*")
    }

    @Test
    fun `coverage includes production card composables`() {
        assertThat(jacocoScript)
            .withFailMessage("Card composables have Robolectric Compose coverage and must remain in coverage.")
            .doesNotContain("**/ui/**/*CardKt*.*")
    }

    @Test
    fun `coverage includes production component section and content composables`() {
        listOf(
            "**/ui/components/**",
            "**/ui/**/*SectionKt*.*",
            "**/ui/**/*ContentKt*.*",
            "**/ui/**/*DialogKt*.*",
        ).forEach { mask ->
            assertThat(jacocoScript)
                .withFailMessage("$mask hides UI behavior exercised by Compose matrices.")
                .doesNotContain(mask)
        }
    }

    @Test
    fun `coverage includes deterministic Android UI helpers`() {
        listOf(
            "**/ui/launcher/**",
            "**/*Receiver*.*",
            "**/OzeroQuickTile*.*",
            "**/*Tile*.*",
            "**/*Notification*.*",
            "**/ui/theme/**",
            "**/ui/TopScreen*.*",
            "**/ui/*MainState*.*",
            "**/ui/ExitNodeResolver*.*",
            "**/ui/SpeedSample*.*",
            "**/ui/*MainCallbacks*.*",
            "**/ui/TimeframeOption*.*",
            "**/ui/settings/SettingsNavActions*.*",
            "**/ui/settings/LocaleApplier*.*",
            "**/ui/splittunnel/AppListProvider*.*",
            "**/ui/splittunnel/AppRow*.*",
            "**/logging/*.*",
            "**/*Worker*.*",
        ).forEach { mask ->
            assertThat(jacocoScript)
                .withFailMessage("$mask hides deterministic UI code exercised by tests.")
                .doesNotContain(mask)
        }
    }

    @Test
    fun `coverage includes Android activity lifecycle behavior`() {
        assertThat(jacocoScript)
            .withFailMessage("MainActivity lifecycle and intent routing must remain in the coverage gate.")
            .doesNotContain("**/MainActivity*.*")
        assertThat(jacocoScript)
            .withFailMessage("An Activity wildcard would hide other testable activity code.")
            .doesNotContain("**/*Activity*.*")
    }

    @Test
    fun `coverage includes settings repositories backed by DataStore matrices`() {
        listOf(
            "**/settings/SettingsRepositoryImpl*.*",
            "**/settings/UserFlagsRepositoryImpl*.*",
            "**/settings/AppMode*.*",
            "**/settings/HostsMode*.*",
            "**/settings/SettingsKeys*.*",
            "**/settings/SettingsModel*.*",
            "**/settings/SplitTunnelMode*.*",
            "**/settings/TrafficMode*.*",
        ).forEach { mask ->
            assertThat(jacocoScript)
                .withFailMessage("$mask hides settings behavior exercised by model and DataStore tests.")
                .doesNotContain(mask)
        }
    }

    @Test
    fun `coverage does not broadly exclude application classes`() {
        assertThat(jacocoScript)
            .withFailMessage("Application lifecycle behavior must remain in the coverage gate.")
            .doesNotContain("**/*Application*.*")
        assertThat(jacocoScript)
            .withFailMessage("OzeroApp startup and process behavior must remain in the coverage gate.")
            .doesNotContain("**/OzeroApp*.*")
    }

    @Test
    fun `coverage includes split tunnel rules provider`() {
        assertThat(jacocoScript)
            .withFailMessage("RoomSplitTunnelRulesProvider has deterministic allowlist and blocklist behavior with failure-path tests.")
            .doesNotContain("**/RoomSplitTunnelRulesProvider*.*")
    }

    @Test
    fun `coverage includes callback methods in websocket JNI wrappers`() {
        assertThat(jacocoScript)
            .withFailMessage("FptnNativeWebSocket callback and library-load paths have JVM tests.")
            .doesNotContain("**/*WebSocket*.*")
    }

    @Test
    fun `coverage includes engine configuration and engine identifiers`() {
        listOf("**/EngineConfig*.*", "**/EngineId*.*").forEach { mask ->
            assertThat(jacocoScript)
                .withFailMessage("$mask hides engine identity/configuration behavior covered by matrices.")
                .doesNotContain(mask)
        }
    }

    @Test
    fun `coverage includes engine result capability routing and wireguard models`() {
        listOf(
            "EngineCapabilities",
            "EnginePreflight",
            "EngineStats",
            "ExitNodeStrategy",
            "IpProbeRoute",
            "ProbeResult",
            "StartResult",
            "TunAttachResult",
            "TunFdAcceptor",
            "Upstream",
            "WireGuardOutboundConfig",
        ).forEach { className ->
            assertThat(jacocoScript)
                .withFailMessage("$className is deterministic engine API behavior and must stay in the coverage gate.")
                .doesNotContain("**/$className*.*")
        }
    }

    @Test
    fun `coverage includes Room DAO source contracts and transactions`() {
        listOf("**/*Dao*.*", "**/dao/**", "**/entity/**").forEach { mask ->
            assertThat(jacocoScript)
                .withFailMessage("$mask hides Room persistence and entity behavior exercised by tests.")
                .doesNotContain(mask)
        }
    }

    @Test
    fun `Room database migrations remain in coverage after legacy schema matrices`() {
        assertThat(jacocoScript)
            .withFailMessage("The broad Database exclusion hides the tested OzeroDatabase migration path.")
            .doesNotContain("**/*Database*.*")
        assertThat(jacocoScript)
            .withFailMessage("SingboxDatabase v1 and v4 legacy upgrade paths have real Room validation matrices.")
            .doesNotContain("**/SingboxDatabase*.*")
    }

    @Test
    fun `coverage excludes do not hide EngineWarp implementation`() {
        assertThat(jacocoScript)
            .withFailMessage("Main EngineWarp implementation must stay in coverage gate.")
            .doesNotContain("\"**/EngineWarp*.*\"")
        assertThat(jacocoScript)
            .withFailMessage("EngineWarp no longer uses a generated-class coverage mask in this revision.")
            .doesNotContain("\"**/EngineWarp\\${'$'}awaitReady\\${'$'}*.*\"")
    }

    @Test
    fun `coverage exclusions are limited to generated code`() {
        val exclusionBlock = jacocoScript
            .substringAfter("val excludedClasses = listOf(")
            .substringBefore("\n)")
        val exclusions = Regex("\"([^\"]+)\"")
            .findAll(exclusionBlock)
            .map { it.groupValues[1].replace("\\$", "\$") }
            .toList()

        assertThat(exclusions).containsOnly(
            "**/R.class",
            "**/R\$*.class",
            "**/BuildConfig.*",
            "**/Manifest*.*",
            "**/*_Hilt*.*",
            "**/*Hilt_*.*",
            "**/*_Factory.*",
            "**/*_GeneratedInjector.*",
            "**/dagger/hilt/internal/**",
            "**/hilt_aggregated_deps/**",
            "**/*\$DefaultImpls*.*",
        )
    }

    @Test
    fun `coverage thresholds stay at project policy minimum`() {
        val thresholds = Regex("""CoverageThresholds\(BigDecimal\("([0-9.]+)"\), BigDecimal\("([0-9.]+)"\)\)""")
            .findAll(jacocoScript)
            .flatMap { match -> match.groupValues.drop(1) }
            .map { it.toBigDecimal() }
            .toList()
        assertThat(thresholds)
            .withFailMessage("coverage threshold declarations must be explicit and testable.")
            .isNotEmpty()
        thresholds.forEach { threshold ->
            assertThat(threshold)
                .withFailMessage("coverage threshold $threshold is below the repo minimum policy.")
                .isGreaterThanOrEqualTo("0.95".toBigDecimal())
        }
        assertThat(jacocoScript).contains("0.95")
    }
}
