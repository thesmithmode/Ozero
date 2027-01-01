import java.math.BigDecimal
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import ozero.staging.GfVpnAsset

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint)
    jacoco
}

extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
    config.setFrom(rootProject.files("../detekt.yml", "detekt-desktop.yml"))
    baseline = file("detekt-baseline.xml")
    buildUponDefaultConfig = true
    allRules = false
    autoCorrect = false
    parallel = true
}

extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
    version.set("1.3.1")
    outputToConsole.set(true)
    ignoreFailures.set(false)
    reporters {
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.PLAIN)
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.CHECKSTYLE)
    }
    filter {
        exclude("**/generated/**", "**/build/**", "**/Placeholder.kt")
    }
}

jacoco {
    toolVersion = "0.8.14"
}

// Only the installed-package acceptance workflow opts into embedding the harness.
val desktopPackageSmokes = providers.gradleProperty("desktopPackageSmokes")
    .map(String::toBooleanStrict)
    .orElse(false)
    .get()
val packageChecksSource = if (desktopPackageSmokes) "src/smoke/kotlin" else "src/production/kotlin"

kotlin {
    jvmToolchain(17)
    sourceSets {
        main {
            kotlin.srcDir(packageChecksSource)
            kotlin.srcDir("../shared-ui/src/main/kotlin")
            kotlin.srcDir("../engines-core/src/client/kotlin")
            kotlin.srcDir("../shared-warp-settings/src/main/kotlin")
            kotlin.srcDir("../singbox-fmt/src/main/java")
            kotlin.srcDir("../singbox-config/src/main/java")
            kotlin.srcDir("../singbox-subscription/src/main/java/ru/ozero/singboxsubscription/parser")
        }
        // The shared sources above ship in the desktop bundle and are counted by its
        // coverage gate, so their existing pure-JVM unit tests run in the desktop suite too.
        test {
            // Unit tests still exercise the harness when constructing the normal distribution.
            if (!desktopPackageSmokes) {
                kotlin.srcDir("src/smoke/kotlin")
                kotlin.exclude("**/InstalledPackageChecks.kt")
            }
            kotlin.srcDir("../shared-ui/src/test/kotlin")
            kotlin.srcDir("../core-backup/src/contractTest/kotlin")
            kotlin.srcDir("../shared-warp-settings/src/test/kotlin")
            kotlin.srcDir("../singbox-fmt/src/test/java")
            kotlin.srcDir("../singbox-config/src/test/java")
            kotlin.srcDir("../singbox-config/src/contractTest/kotlin")
            kotlin.srcDir("../singbox-subscription/src/test/java/ru/ozero/singboxsubscription/parser")
            resources.srcDir("../singbox-fmt/src/test/resources")
            // This source-text check locates the repository by settings.gradle.kts from the
            // working directory, which resolves to desktop/ here; it keeps running in singbox-fmt.
            kotlin.exclude("**/singboxfmt/V2RayFmtParseVLESSTest.kt")
        }
    }
}

// The desktop UI shows the Android app's own string resources (all UI languages) and preset
// subscriptions, so they stay identical to Android. They are copied from app/ at build time.
val androidStringsOutput = layout.buildDirectory.dir("generated/android-strings")
val syncAndroidStrings = tasks.register<Sync>("syncAndroidStrings") {
    from(layout.projectDirectory.dir("../app/src/main/res")) {
        include("values*/strings*.xml")
        into("ozero-android-strings")
    }
    // Android's preset sing-box subscriptions (Sing-box → «Восстановить по умолчанию»).
    from(layout.projectDirectory.dir("../app/src/main/assets/singbox")) {
        include("preset_groups.json")
        into("ozero-android-assets/singbox")
    }
    from(layout.projectDirectory.dir("../app/src/main/assets")) {
        include("proxytest_strategies.list", "proxytest_*.sites")
        into("ozero-android-assets/byedpi")
    }
    into(androidStringsOutput)
    val indexRoot = androidStringsOutput.get().asFile.resolve("ozero-android-strings")
    doLast {
        val names = indexRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".xml") }
            .map { it.relativeTo(indexRoot).invariantSeparatorsPath }
            .sorted()
            .toList()
        indexRoot.resolve("index.txt").writeText(names.joinToString("\n"))
    }
}
sourceSets.named("main") {
    if (desktopPackageSmokes) resources.srcDir(layout.buildDirectory.dir("generated/windows-warp-smoke-binding"))
    resources.srcDir(files(androidStringsOutput).builtBy(syncAndroidStrings))
}

val robotoFonts by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies.add(robotoFonts.name, "org.robolectric:nativeruntime-dist-compat:1.0.12")
val robotoOutput = layout.buildDirectory.dir("generated/roboto")
val stageRobotoFonts = tasks.register("stageRobotoFonts") {
    inputs.files(robotoFonts)
    outputs.dir(robotoOutput)
    doLast {
        val hashes = mapOf(
            "DroidSansMono.ttf" to "e82b1097b4eebacda57a1dd7815701851059dd45e2bfa72d98604225c8b924f9",
            "NotoNaskhArabicUI-Regular.ttf" to "2829a809d437e3bda7e995728c06235c8c9e0b3dc3af887d087c8066c80f7d8e",
            "NotoSansDevanagariUI-Regular.ttf" to "1fb3424f547f5af942a9f8a95c15add3cc3223132d10a56833db0388dc519154",
            "Roboto-Regular.ttf" to "3ff65d702417183a54cbd292f91dda1f76049acad072deac9682f8343230b763",
            "Roboto-Medium.ttf" to "9951888fb5ce32876be4cb471bff0265eb40b1e51538f72d76d9fc7718b1273a",
            "Roboto-Bold.ttf" to "dfd9a3cf98ad22ed2ff8325dbab7e568a9b4b6380c43362706bcb59113d52467",
        )
        ZipFile(robotoFonts.singleFile).use { archive ->
            val fonts = hashes.mapValues { (name, expected) ->
                val entry = requireNotNull(archive.getEntry("fonts/$name")) { "Missing Android font: $name" }
                val bytes = archive.getInputStream(entry).use { it.readBytes() }
                val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                check(actual == expected) { "Android font SHA-256 mismatch: $name" }
                bytes
            }
            val output = robotoOutput.get().asFile.resolve("fonts")
            check(output.isDirectory || output.mkdirs())
            fonts.forEach { (name, bytes) -> output.resolve(name).writeBytes(bytes) }
        }
    }
}
sourceSets.named("main") {
    resources.srcDir(files(robotoOutput).builtBy(stageRobotoFonts))
}

// The shared sing-box config/format/parser sources are plain Kotlin. Pull in only their
// small engine-core model dependencies; the Android services and Room implementation stay
// outside the desktop source set.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
    source(
        files(
            "../common-net/src/main/java/ru/ozero/commonnet/CountryFlag.kt",
            "../common-vpn/src/main/java/ru/ozero/commonvpn/BytesFormatter.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/BackupCipher.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/DesktopBackupEnvelope.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/DesktopBackupFormat.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/AppBackupData.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/SingboxBackupProvider.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/BackupWarpSerializer.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/BackupJsonExtensions.kt",
            "../engine-singbox/src/main/java/ru/ozero/enginesingbox/SingboxRoutedProbe.kt",
            "../app/src/main/java/ru/ozero/app/ui/strategy/DomainListPolicy.kt",
            "../app/src/main/java/ru/ozero/app/ui/strategy/EvolutionGenerationPresenter.kt",
            "../app/src/main/java/ru/ozero/app/ui/strategy/StrategyRunSummary.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/ByeDpiStrategy.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/ByeDpiArgvValidator.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/ByeDpiKnownSeeds.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/EvolutionEngine.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/GeneMemory.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/GenePool.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/SocksProbeClient.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/StrategyEvolver.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/StrategyFitnessCache.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/strategy/StrategyGene.kt",
            "../engine-byedpi/src/main/java/ru/ozero/enginebyedpi/ByeDpiUiArgsBuilder.kt",
            "../engine-fptn/src/main/java/ru/ozero/enginefptn/FptnBypassMethod.kt",
            "../engine-opera/src/main/java/ru/ozero/engineopera/OperaProxyConfig.kt",
            "../engine-opera/src/main/java/ru/ozero/engineopera/OperaProxyCommand.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/ByeDpiUiSettings.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/GfVpnOptions.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/GfVpnServerCatalog.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/CyberportalCatalog.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/CyberportalImport.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineConfig.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EnginePlugin.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineCapabilities.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EnginePreflight.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineStats.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/ExitNodeStrategy.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/IpProbeRoute.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/ProbeResult.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/StartResult.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/TunSpec.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/Upstream.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/SettingsModel.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/AppMode.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/SplitTunnelMode.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/TrafficMode.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/ByeDpiPortableArguments.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/ByeDpiSavedStrategies.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/DesktopByeDpiSection.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/DesktopBackupVersions.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/PortableNetwork.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineId.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineAttemptHistory.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/NetworkChangeBatch.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/RouteLogs.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/SubscriptionLogRedaction.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/SingboxRoutes.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/WireGuardOutboundConfig.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/XhttpSettings.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/HostsMode.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/LegacyEngineMigration.kt",
        ),
    )
}

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    source(
        files(
            // Exercise the actual Android exporter against the desktop import boundary.
            "../core-backup/src/main/java/ru/ozero/corebackup/AppBackupSerializer.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/BackupSettingsSerializer.kt",
            "../core-backup/src/main/java/ru/ozero/corebackup/BackupStrategySerializer.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/OperaServerAddress.kt",
            "../engine-singbox/src/test/java/ru/ozero/enginesingbox/SingboxHttp204RoutedProbeTest.kt",
            "../engine-singbox/src/test/java/ru/ozero/enginesingbox/SingboxHttp204RoutedProbeBoundaryTest.kt",
            "../engine-singbox/src/test/java/ru/ozero/enginesingbox/RoutedProbeResultMatrixTest.kt",
            // The exact Android builder ships in the desktop backup/settings path.
            "../engine-byedpi/src/test/java/ru/ozero/enginebyedpi/ByeDpiUiArgsBuilderTest.kt",
            "../engine-byedpi/src/test/java/ru/ozero/enginebyedpi/ByeDpiUiArgsBuilderBoundaryTest.kt",
            "../engines-core/src/test/java/ru/ozero/enginescore/ByeDpiPortableArgumentsTest.kt",
            "../engines-core/src/test/java/ru/ozero/enginescore/ByeDpiPortableArgumentsBoundaryTest.kt",
            "../engines-core/src/test/java/ru/ozero/enginescore/ByeDpiPortableArgumentsMatrixTest.kt",
            "../engines-core/src/test/java/ru/ozero/enginescore/ByeDpiPortableArgumentsValueShapeTest.kt",
            "../engines-core/src/test/java/ru/ozero/enginescore/DesktopByeDpiSectionTest.kt",
            "../engines-core/src/test/java/ru/ozero/enginescore/XhttpSettingsTest.kt",
        ),
    )
}

dependencies {
    implementation(project(":shared-routing-ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation(libs.json)
    implementation(libs.gson)
    implementation(libs.brotli.dec)
    implementation(libs.okhttp.core)
    implementation(libs.kryo)
    implementation(libs.snakeyaml)
    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")

    testImplementation(libs.bundles.junit5)
    testImplementation(libs.kotlin.test)
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.0.20")
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.coroutines.test)
    testImplementation(compose.desktop.uiTestJUnit4)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

// Exercise the actual build-time downloader in the regular JVM suite; never ship it in the app.
sourceSets.test { java.srcDir("buildSrc/src/main/java") }

tasks.test {
    if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        systemProperty("java.util.prefs.PreferencesFactory", "ru.ozero.desktop.DesktopTestPreferencesFactory")
    } else {
        doFirst {
            val preferences = Files.createTempDirectory(temporaryDir.toPath(), "preferences-")
            systemProperty("java.util.prefs.userRoot", preferences.toAbsolutePath().toString())
        }
    }
    useJUnitPlatform()
    doFirst {
        val testHome = temporaryDir.resolve("home")
        check(!testHome.exists() || testHome.deleteRecursively())
        check(testHome.mkdirs())
        systemProperty("user.home", testHome.absolutePath)
        environment("HOME", testHome.absolutePath)
        environment("USERPROFILE", testHome.absolutePath)
        val pathOverrides = setOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA")
        environment.keys.removeAll { it.uppercase() in pathOverrides }
        environment("XDG_CACHE_HOME", testHome.resolve("cache").absolutePath)
    }
}

evaluationDependsOn(":shared-routing-ui")
val sharedRoutingUi = project(":shared-routing-ui")
val desktopCoverageSources = files(
    layout.projectDirectory.dir("../shared-ui/src/main/kotlin"),
    layout.projectDirectory.dir("src/main/kotlin"),
    layout.projectDirectory.dir(packageChecksSource),
    layout.projectDirectory.dir("src/main/java"),
    layout.projectDirectory.dir("../shared-warp-settings/src/main/kotlin"),
    layout.projectDirectory.dir("../singbox-fmt/src/main/java"),
    layout.projectDirectory.dir("../singbox-config/src/main/java"),
    layout.projectDirectory.dir("../singbox-subscription/src/main/java/ru/ozero/singboxsubscription/parser"),
    layout.projectDirectory.dir("../engines-core/src/main/java"),
    layout.projectDirectory.dir("../core-backup/src/main/java"),
    layout.projectDirectory.dir("../app/src/main/java"),
    layout.projectDirectory.dir("../engine-byedpi/src/main/java"),
    layout.projectDirectory.dir("../engine-opera/src/main/java"),
    layout.projectDirectory.dir("../engine-singbox/src/main/java"),
    sharedRoutingUi.layout.projectDirectory.dir("src/commonMain/kotlin"),
    sharedRoutingUi.layout.projectDirectory.dir("src/jvmMain/kotlin"),
)
val desktopCoverageClasses = files(
    layout.buildDirectory.dir("classes/kotlin/main"),
    layout.buildDirectory.dir("classes/java/main"),
    sharedRoutingUi.layout.buildDirectory.dir("classes/kotlin/jvm/main"),
    sharedRoutingUi.layout.buildDirectory.dir("classes/java/jvm/main"),
)
val desktopCoverageData = files(
    layout.buildDirectory.file("jacoco/test.exec"),
    sharedRoutingUi.layout.buildDirectory.file("jacoco/jvmTest.exec"),
    // Windows test shards contribute branches that cannot execute on the Linux coverage runner.
    fileTree(layout.buildDirectory.dir("jacoco/windows")) {
        include("**/*.exec")
    },
    // Genuine same-build installed Linux traffic/cleanup workloads, admitted
    // only after the workflow verifies their exact production class bytes.
    fileTree(layout.buildDirectory.dir("jacoco/installed-linux")) {
        include("**/*.exec")
    },
)
val sharedRoutingUiTests = sharedRoutingUi.tasks.named("jvmTest")

tasks.named<JacocoReport>("jacocoTestReport") {
    dependsOn(tasks.test, sharedRoutingUiTests)
    sourceDirectories.setFrom(desktopCoverageSources)
    classDirectories.setFrom(desktopCoverageClasses)
    executionData.setFrom(desktopCoverageData)
    reports {
        html.required.set(true)
        xml.required.set(true)
        csv.required.set(false)
    }
}

tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    dependsOn(tasks.test, sharedRoutingUiTests, tasks.named("jacocoTestReport"))
    sourceDirectories.setFrom(desktopCoverageSources)
    classDirectories.setFrom(desktopCoverageClasses)
    executionData.setFrom(desktopCoverageData)
    violationRules {
        rule {
            element = "BUNDLE"
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = BigDecimal("0.95")
            }
        }
        rule {
            element = "BUNDLE"
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = BigDecimal("0.95")
            }
        }
    }
}

// gfVPN v2 runtimes: pinned official releases, verified by SHA-256 and staged into the gitignored
// resource folder. The binaries are never committed; the e2e tests and the .deb use this staged copy.
data class GfVpnRuntimeDownload(val url: String, val sha256: String, val fileName: String)

val gfVpnLinuxRuntimeDownloads = listOf(
    GfVpnRuntimeDownload(
        "https://github.com/XTLS/Xray-core/releases/download/v26.11.9/Xray-linux-64.zip",
        "b651f7e1d9966ee2c1b1ee1bf8b52c72771824d3065dce96bbc8bcc19ed95f82",
        "Xray-linux-64.zip",
    ),
    GfVpnRuntimeDownload(
        "https://github.com/apernet/hysteria/releases/download/app/v2.14.0/hysteria-linux-amd64",
        "fc25edff9948708cb00a4ff01f3bccde677660aca050133bb1ad46c6860362d2",
        "hysteria-linux-amd64",
    ),
)
val gfVpnWindowsRuntimeDownloads = listOf(
    GfVpnRuntimeDownload(
        "https://github.com/XTLS/Xray-core/releases/download/v26.11.9/Xray-windows-64.zip",
        "1262522266337b824f07beb8e1375786b437683b3890105469088f8e17e0a69d",
        "Xray-windows-64.zip",
    ),
    GfVpnRuntimeDownload(
        "https://github.com/apernet/hysteria/releases/download/app/v2.14.0/hysteria-windows-amd64.exe",
        "6ee18e99f826670a249ad20400c536900cb6fb5369237e30768df9032ac92d80",
        "hysteria-windows-amd64.exe",
    ),
)
val isWindowsBuild = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val isLinuxBuild = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
val gfVpnRuntimeDownloads = if (isWindowsBuild) gfVpnWindowsRuntimeDownloads else gfVpnLinuxRuntimeDownloads
val gfVpnRuntimeOutput = layout.projectDirectory.dir(
    "src/main/resources/native/gfvpn/${if (isWindowsBuild) "windows" else "linux"}-x86_64",
).asFile
val gfVpnRuntimeCache = layout.buildDirectory.dir("gfvpn-runtime-downloads").get().asFile

val stageGfVpnRuntimes by tasks.registering {
    description = "Downloads and verifies pinned Xray-core and hysteria2 releases for gfVPN v2."
    val downloads = gfVpnRuntimeDownloads
    val output = gfVpnRuntimeOutput
    val cache = gfVpnRuntimeCache
    // https://raw.githubusercontent.com/apernet/hysteria/app/v2.14.0/LICENSE.md
    val license = layout.projectDirectory.file("third-party/hysteria-LICENSE.md").asFile
    inputs.file(license)
    onlyIf { isWindowsBuild || isLinuxBuild }
    inputs.property("gfVpnRuntimeDownloads", downloads.joinToString { it.url + "@" + it.sha256 })
    outputs.dir(output)
    doLast {
        val licenseBytes = license.readBytes()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(licenseBytes))
        check(digest == "b279cfdac4db4b077f0660b5d8156d50a8bc7bd410036dc356499af43c4e84f5") {
            "Hysteria v2.14.0 license SHA-256 mismatch"
        }
        cache.mkdirs()
        val verified = downloads.associate { download ->
            val target = cache.resolve(download.fileName)
            GfVpnAsset.stage(download.url, download.sha256, target.toPath())
            download.fileName to target
        }
        output.mkdirs()
        val xrayArchive = if (isWindowsBuild) "Xray-windows-64.zip" else "Xray-linux-64.zip"
        val xrayName = if (isWindowsBuild) "xray.exe" else "xray"
        val xrayLicenseName = if (isWindowsBuild) "XRAY-LICENSE.txt" else "XRAY-LICENSE"
        ZipFile(verified.getValue(xrayArchive)).use { zip ->
            mapOf(xrayName to xrayName, "LICENSE" to xrayLicenseName).forEach { (entryName, outName) ->
                val entry = checkNotNull(zip.getEntry(entryName)) { "Xray archive has no " + entryName }
                zip.getInputStream(entry).use { input ->
                    output.resolve(outName).outputStream().use { outputStream -> input.copyTo(outputStream) }
                }
            }
        }
        val hysteriaSource = if (isWindowsBuild) "hysteria-windows-amd64.exe" else "hysteria-linux-amd64"
        val hysteriaName = if (isWindowsBuild) "hysteria.exe" else "hysteria"
        verified.getValue(hysteriaSource).copyTo(output.resolve(hysteriaName), overwrite = true)
        output.resolve("HYSTERIA-LICENSE.md").writeBytes(licenseBytes)
        if (isLinuxBuild) {
            listOf(xrayName, hysteriaName).forEach { check(output.resolve(it).setExecutable(true, true)) }
        }
    }
}

tasks.named("processResources") { dependsOn(stageGfVpnRuntimes) }
tasks.test { dependsOn(stageGfVpnRuntimes) }

val desktopRuntimeFiles = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> listOf(
        "native/windows-x86_64/hev-socks5-tunnel.exe",
        "native/windows-x86_64/wintun.dll",
        "native/windows-x86_64/HEV-LICENSE.txt",
        "native/warp/windows-x86_64/amneziawg.exe",
        "native/warp/windows-x86_64/wintun.dll",
        "native/warp/windows-x86_64/AMNEZIAWG-WINDOWS-LICENSE.txt",
        "native/warp/windows-x86_64/WINTUN-LICENSE.txt",
        "native/warp/windows-x86_64/GO-LICENSE.txt",
        "native/warp/windows-x86_64/source-manifest.json",
        "native/urnetwork-sdk/windows-x86_64/URnetworkSdk.dll",
        "native/urnetwork-sdk/windows-x86_64/LICENSE",
        "native/urnetwork-sdk/windows-x86_64/THIRD-PARTY-LICENSES.txt",
        "native/urnetwork-sdk/windows-x86_64/build-manifest.json",
        "native/singbox/windows-x86_64/sing-box.exe",
        "native/singbox/windows-x86_64/libcronet.dll",
        "native/singbox/windows-x86_64/LICENSE",
        "native/endpoint/windows-x86_64/sing-box.exe",
        "native/endpoint/windows-x86_64/LICENSE",
        "native/psiphon/windows-x86_64/ozero-psiphon.exe",
        "native/psiphon/windows-x86_64/LICENSE",
        "native/gfvpn/windows-x86_64/xray.exe",
        "native/gfvpn/windows-x86_64/XRAY-LICENSE.txt",
        "native/gfvpn/windows-x86_64/hysteria.exe",
        "native/gfvpn/windows-x86_64/HYSTERIA-LICENSE.md",
        "native/byedpi/windows-x86_64/ciadpi.exe",
        "native/byedpi/windows-x86_64/LICENSE",
        "native/opera/windows-x86_64/opera-proxy.exe",
        "native/opera/windows-x86_64/LICENSE",
        "native/masque/windows-x86_64/usque.exe",
        "native/masque/windows-x86_64/ozero-masque-ready.exe",
        "native/masque/windows-x86_64/LICENSE.md",
        "native/masque/windows-x86_64/wintun.dll",
        "native/masque/windows-x86_64/wintun-LICENSE.txt",
        "native/fptn/windows-x86_64/fptn-desktop-host.exe",
        "native/fptn/windows-x86_64/fptn_desktop_host.dll",
        "native/fptn/windows-x86_64/wintun.dll",
        "native/fptn/windows-x86_64/FPTN-LICENSE.txt",
        "native/fptn/windows-x86_64/provenance.json",
        "native/fptn/windows-x86_64/SHA256SUMS",
        "native/fptn/windows-x86_64/licenses/libtuntap-README.md",
    )
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> listOf(
        "native/linux-x86_64/hev-socks5-tunnel",
        "native/linux-x86_64/hev-runtime.sha256",
        "native/linux-x86_64/hev-runtime-version.txt",
        "native/linux-x86_64/HEV-LICENSE.txt",
        "native/warp/linux-x86_64/amneziawg-go",
        "native/warp/linux-x86_64/awg",
        "native/warp/linux-x86_64/AMNEZIAWG-GO-LICENSE.txt",
        "native/warp/linux-x86_64/AMNEZIAWG-TOOLS-COPYING.txt",
        "native/warp/linux-x86_64/GO-LICENSE.txt",
        "native/warp/linux-x86_64/source-manifest.json",
        "native/urnetwork-sdk/linux-x86_64/libURnetworkSdk.so",
        "native/urnetwork-sdk/linux-x86_64/LICENSE",
        "native/urnetwork-sdk/linux-x86_64/THIRD-PARTY-LICENSES.txt",
        "native/urnetwork-sdk/linux-x86_64/build-manifest.json",
        "native/singbox/linux-x86_64/sing-box",
        "native/singbox/linux-x86_64/libcronet.so",
        "native/singbox/linux-x86_64/LICENSE",
        "native/endpoint/linux-x86_64/sing-box",
        "native/endpoint/linux-x86_64/LICENSE",
        "native/psiphon/linux-x86_64/ozero-psiphon",
        "native/psiphon/linux-x86_64/LICENSE",
        "native/byedpi/linux-x86_64/ciadpi",
        "native/byedpi/linux-x86_64/LICENSE",
        "native/opera/linux-x86_64/opera-proxy",
        "native/opera/linux-x86_64/LICENSE",
        "native/gfvpn/linux-x86_64/xray",
        "native/gfvpn/linux-x86_64/XRAY-LICENSE",
        "native/gfvpn/linux-x86_64/hysteria",
        "native/gfvpn/linux-x86_64/HYSTERIA-LICENSE.md",
        "native/masque/linux-x86_64/usque",
        "native/masque/linux-x86_64/ozero-masque-ready",
        "native/masque/linux-x86_64/LICENSE.md",
        "native/fptn/linux-x86_64/fptn-desktop-host",
        "native/fptn/linux-x86_64/libfptn_desktop_host.so",
        "native/fptn/linux-x86_64/FPTN-LICENSE.txt",
        "native/fptn/linux-x86_64/provenance.json",
        "native/fptn/linux-x86_64/SHA256SUMS",
        "native/fptn/linux-x86_64/licenses/libtuntap-README.md",
    )
    else -> emptyList()
}

val verifyDesktopRuntimeResources by tasks.registering {
    dependsOn(stageGfVpnRuntimes)
    doLast {
        check(desktopRuntimeFiles.isNotEmpty()) {
            "Desktop VPN packages are supported on Windows x64 and Linux x64 only."
        }
        val resources = layout.projectDirectory.dir("src/main/resources").asFile
        val missing = desktopRuntimeFiles.filterNot { relativePath ->
            resources.resolve(relativePath).let { it.isFile && it.length() > 0L }
        }
        check(missing.isEmpty()) {
            "Required verified desktop runtime files or license notices are missing or empty: ${missing.joinToString()}. Run the desktop workflow staging steps before packaging."
        }
    }
}

tasks.matching {
    it.name in setOf("packageDistributionForCurrentOS", "packageDeb", "packageExe")
}.configureEach {
    dependsOn(verifyDesktopRuntimeResources)
    if (name == "packageDistributionForCurrentOS") {
        finalizedBy("createDistributable")
    }
}

val desktopRunPackageVersion = providers.environmentVariable("GITHUB_RUN_NUMBER").map { runNumber ->
    val parsedRunNumber = runNumber.toIntOrNull()
        ?: error("GITHUB_RUN_NUMBER must be an integer to generate a desktop preview package version.")
    check(parsedRunNumber in 1..65535) {
        "GITHUB_RUN_NUMBER must be between 1 and 65535 for Windows package versioning."
    }
    "0.1.$parsedRunNumber"
}
// Versions come from desktop-vX.Y.Z git tags (scripts/package/desktop-version.py); an explicit
// release version still wins, and a machine without Python or git keeps the old preview numbering.
val desktopGitVersions: Map<String, String> = runCatching {
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    providers.exec {
        commandLine(
            python,
            layout.projectDirectory.file("scripts/package/desktop-version.py").asFile.path,
            rootDir.path,
        )
        isIgnoreExitValue = true
    }.standardOutput.asText.get().lines().mapNotNull { line ->
        line.split("=", limit = 2).takeIf { it.size == 2 && it[0] in setOf("package", "deb") }?.let { it[0] to it[1] }
    }.toMap()
}.getOrDefault(emptyMap())
val desktopExplicitPackageVersion = providers.gradleProperty("desktopPackageVersion")
    .orElse(providers.environmentVariable("OZERO_DESKTOP_PACKAGE_VERSION"))
val desktopPackageVersion = desktopExplicitPackageVersion
    .orElse(providers.provider { desktopGitVersions["package"] })
    .orElse(desktopRunPackageVersion)
    .orElse("0.1.0")
val desktopDebPackageVersion = desktopExplicitPackageVersion
    .orElse(providers.provider { desktopGitVersions["deb"] })
    .orElse(desktopPackageVersion)

compose.desktop {
    application {
        mainClass = "ru.ozero.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Deb)
            modules("java.net.http")
            if (desktopPackageSmokes) modules("jdk.crypto.ec")
            packageName = "Ozero"
            packageVersion = desktopPackageVersion.get()
            linux {
                debPackageVersion = desktopDebPackageVersion.get()
                iconFile.set(project.file("../app/src/main/res/mipmap-xxxhdpi/ic_launcher.png"))
            }
            description = "Ozero VPN desktop client"
            vendor = "Ozero"
        }
    }
}
