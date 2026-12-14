import java.math.BigDecimal
import java.nio.file.Files
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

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
    toolVersion = "0.8.12"
}

kotlin {
    jvmToolchain(17)
    sourceSets {
        main {
            kotlin.srcDir("../shared-warp-settings/src/main/kotlin")
            kotlin.srcDir("../singbox-fmt/src/main/java")
            kotlin.srcDir("../singbox-config/src/main/java")
            kotlin.srcDir("../singbox-subscription/src/main/java/ru/ozero/singboxsubscription/parser")
        }
        // The shared sources above ship in the desktop bundle and are counted by its
        // coverage gate, so their existing pure-JVM unit tests run in the desktop suite too.
        test {
            kotlin.srcDir("../shared-warp-settings/src/test/kotlin")
            kotlin.srcDir("../singbox-fmt/src/test/java")
            kotlin.srcDir("../singbox-config/src/test/java")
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
    resources.srcDir(files(androidStringsOutput).builtBy(syncAndroidStrings))
}

// The shared sing-box config/format/parser sources are plain Kotlin. Pull in only their
// small engine-core model dependencies; the Android services and Room implementation stay
// outside the desktop source set.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
    source(
        files(
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineConfig.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/EngineId.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/WireGuardOutboundConfig.kt",
            "../engines-core/src/main/java/ru/ozero/enginescore/settings/HostsMode.kt",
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
    implementation(libs.brotli.dec)
    implementation(libs.okhttp.core)
    implementation(libs.kryo)
    implementation(libs.snakeyaml)
    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")

    testImplementation(libs.bundles.junit5)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.coroutines.test)
    testImplementation(compose.desktop.uiTestJUnit4)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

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
    listOf("XDG_CONFIG_HOME", "XDG_STATE_HOME", "XDG_DATA_HOME", "APPDATA", "LOCALAPPDATA")
        .forEach { environment(it, "") }
    // Tests (including the live WARP and MASQUE registrations) must never read or write the developer's
    // real profile: give every run a fresh, empty home directory under the task's temporary directory.
    val isolatedHome = temporaryDir.resolve("isolated-home")
    doFirst {
        isolatedHome.deleteRecursively()
        check(isolatedHome.mkdirs()) { "Could not create the isolated test home $isolatedHome" }
        systemProperty("user.home", isolatedHome.absolutePath)
        environment("HOME", isolatedHome.absolutePath)
        environment("USERPROFILE", isolatedHome.absolutePath)
    }
}

evaluationDependsOn(":shared-routing-ui")
val sharedRoutingUi = project(":shared-routing-ui")
val desktopCoverageSources = files(
    layout.projectDirectory.dir("src/main/kotlin"),
    layout.projectDirectory.dir("src/main/java"),
    layout.projectDirectory.dir("../shared-warp-settings/src/main/kotlin"),
    layout.projectDirectory.dir("../singbox-fmt/src/main/java"),
    layout.projectDirectory.dir("../singbox-config/src/main/java"),
    layout.projectDirectory.dir("../singbox-subscription/src/main/java/ru/ozero/singboxsubscription/parser"),
    layout.projectDirectory.dir("../engines-core/src/main/java"),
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
        "native/byedpi/windows-x86_64/ciadpi.exe",
        "native/byedpi/windows-x86_64/LICENSE",
        "native/masterdns/windows-x86_64/masterdnsvpn-client.exe",
        "native/masterdns/windows-x86_64/LICENSE.txt",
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
        "native/byedpi/linux-x86_64/ciadpi",
        "native/byedpi/linux-x86_64/LICENSE",
        "native/masterdns/linux-x86_64/masterdnsvpn-client",
        "native/masterdns/linux-x86_64/LICENSE.txt",
        "native/opera/linux-x86_64/opera-proxy",
        "native/opera/linux-x86_64/LICENSE",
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
        commandLine(python, layout.projectDirectory.file("scripts/package/desktop-version.py").asFile.path, rootDir.path)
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
            packageName = "Ozero"
            packageVersion = desktopPackageVersion.get()
            linux {
                debPackageVersion = desktopDebPackageVersion.get()
            }
            description = "Ozero VPN desktop client"
            vendor = "Ozero"
        }
    }
}
