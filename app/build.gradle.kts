import binaries.StripGoClassesFromAarTask

fun gitVersionNameFromGit(): String = runCatching {
    providers.exec {
        commandLine("git", "describe", "--tags", "--match", "v*.*.*", "--abbrev=0")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().removePrefix("v").ifEmpty { "0.0.0" }
}.getOrDefault("0.0.0")

val gitVersionName: String = providers.environmentVariable("OZERO_VERSION_NAME")
    .orNull?.removePrefix("v")?.ifEmpty { null }
    ?: gitVersionNameFromGit()

val gitVersionCode: Int = (findProperty("VERSION_CODE") as? String)?.toInt()
    ?: error("VERSION_CODE not set in gradle.properties")

val robolectricRuntimeDeps24 by configurations.creating
val robolectricRuntimeDeps28 by configurations.creating
val robolectricRuntimeDeps29 by configurations.creating
val robolectricRuntimeDeps33 by configurations.creating
val robolectricRuntimeDeps34 by configurations.creating

val prepareRobolectricRuntimeDeps by tasks.registering(org.gradle.api.tasks.Copy::class) {
    from(robolectricRuntimeDeps24)
    from(robolectricRuntimeDeps28)
    from(robolectricRuntimeDeps29)
    from(robolectricRuntimeDeps33)
    from(robolectricRuntimeDeps34)
    into(layout.buildDirectory.dir("robolectric-runtime-deps"))
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(prepareRobolectricRuntimeDeps)
    systemProperty(
        "robolectric.dependency.dir",
        layout.buildDirectory.dir("robolectric-runtime-deps").get().asFile.absolutePath,
    )
    systemProperty("robolectric.offline", "true")
}

val strippedUrnetworkSdk = layout.buildDirectory.file("generated/urnetwork/URnetworkSdk.aar")
val soakX86_64 = providers.gradleProperty("ozero.soak.x86_64").isPresent
val supportedAbis =
    if (soakX86_64) listOf("arm64-v8a", "x86_64") else listOf("arm64-v8a")
val stripUrnetworkGoRuntime by tasks.registering(StripGoClassesFromAarTask::class) {
    sourceAar.set(rootProject.layout.projectDirectory.file("engine-urnetwork/libs/URnetworkSdk.aar"))
    outputAar.set(strippedUrnetworkSdk)
}

plugins {
    id("ozero.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    id("org.owasp.dependencycheck")
}

android {
    namespace = "ru.ozero.app"
    sourceSets.named("main") {
        java.srcDir("../shared-ui/src/main/kotlin")
        java.srcDir("../engines-core/src/client/kotlin")
        java.srcDir("../shared-routing-ui/src/commonMain/kotlin")
    }
    sourceSets.named("test") {
        java.srcDir("../shared-ui/src/test/kotlin")
        java.srcDir("../core-backup/src/contractTest/kotlin")
        java.srcDir("../shared-routing-ui/src/modelTest/kotlin")
        java.srcDir("../shared-routing-ui/src/commonTest/kotlin")
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "ru.ozero.app"
        versionCode = gitVersionCode
        versionName = gitVersionName
        ndk {
            abiFilters += supportedAbis
        }
    }

    packaging {
        jniLibs.keepDebugSymbols += "**/libopera_proxy.so"
        jniLibs.keepDebugSymbols += "**/libusque.so"
        jniLibs.keepDebugSymbols += "**/libozero_endpoint.so"
        jniLibs.keepDebugSymbols += "**/libozero_psiphon.so"
        resources {
            excludes +=
                setOf(
                    "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/DEPENDENCIES",
                    "META-INF/AL2.0",
                    "META-INF/LGPL2.1",
                )
        }
    }
}

tasks.matching { it.name == "packageDebug" || it.name == "packageRelease" }.configureEach {
    for (runtime in listOf("endpoint", "psiphon")) {
        inputs.file(rootProject.file("engine-singbox/build/$runtime-assets/$runtime/LICENSE"))
            .withPropertyName("${runtime}License")
    }
    inputs.file(rootProject.file("engine-singbox/build/endpoint-assets/endpoint/SOURCE.txt"))
        .withPropertyName("endpointSource")
    inputs.dir(rootProject.file("engine-singbox/build/psiphon-assets/psiphon"))
        .withPropertyName("psiphonNotices")
    supportedAbis.forEach { abi ->
        inputs.file(rootProject.file("engine-masque/build/native/$abi/libusque.so"))
            .withPropertyName("masqueNative_$abi")
        for (runtime in listOf("endpoint", "psiphon")) {
            inputs.file(rootProject.file("engine-singbox/build/native/$abi/libozero_$runtime.so"))
                .withPropertyName("${runtime}Native_$abi")
        }
    }
}

gradle.taskGraph.whenReady {
    val isRelease = allTasks.any { it.name.endsWith("Release") && it.name.contains("assemble") }
    if (!isRelease) return@whenReady
    check(!soakX86_64) { "Release APK must contain ARM64 only" }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.appcompat)

    implementation(platform(libs.compose.bom))
    implementation(libs.bundles.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)
    ksp(libs.hilt.androidx.compiler)

    implementation(libs.datastore.preferences)

    implementation(libs.bundles.coroutines)

    implementation(project(":engines-core"))
    implementation(project(":core-storage"))
    implementation(project(":common-vpn"))
    implementation(project(":common-net"))
    implementation(project(":common-dns"))
    implementation(project(":common-crypto"))
    implementation(project(":engine-byedpi"))
    implementation(project(":engine-urnetwork"))
    implementation(project(":engine-warp"))
    implementation(project(":engine-masque"))
    implementation(project(":shared-warp-settings"))
    implementation(project(":engine-opera"))
    implementation(project(":engine-fptn"))
    implementation(project(":engine-singbox"))
    implementation(project(":engine-gfvpn"))
    implementation(project(":singbox-process"))
    implementation(project(":singbox-core"))
    implementation(project(":singbox-fmt"))
    implementation(project(":singbox-config"))
    implementation(project(":singbox-room"))
    implementation(project(":singbox-subscription"))
    implementation(project(":core-backup"))

    implementation(files(strippedUrnetworkSdk).builtBy(stripUrnetworkGoRuntime))
    val goStubsDir = "${rootProject.projectDir}/singbox-core/libs-stubs"
    compileOnly(fileTree(mapOf("dir" to goStubsDir, "include" to listOf("*.jar"))))

    implementation(libs.bundles.okhttp)

    testImplementation(libs.bundles.junit5)
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.bundles.testing.unit)
    testImplementation(libs.json)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.work.testing)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.espresso.core)
    testRuntimeOnly(libs.junit.vintage.engine)
    debugImplementation(libs.compose.ui.test.manifest)
    robolectricRuntimeDeps24("org.robolectric:android-all-instrumented:7.0.0_r1-robolectric-r1-i6")
    robolectricRuntimeDeps28("org.robolectric:android-all-instrumented:9-robolectric-4913185-2-i6")
    robolectricRuntimeDeps29("org.robolectric:android-all-instrumented:10-robolectric-5803371-i6")
    robolectricRuntimeDeps33(libs.robolectric.android.all.instrumented)
    robolectricRuntimeDeps34(libs.robolectric.android.all.instrumented35)
    androidTestImplementation(libs.bundles.testing.android)
    androidTestImplementation(libs.hilt.android.testing)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    kspAndroidTest(libs.hilt.compiler)
}

dependencyCheck {
    format = "ALL"
    failBuildOnCVSS = 7.0f
    suppressionFile = rootProject.file("owasp-suppressions.xml").takeIf { it.exists() }?.absolutePath
    nvd {
        apiKey = providers.environmentVariable("NVD_API_KEY").orNull ?: ""
    }
}
