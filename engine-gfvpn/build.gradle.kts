import binaries.ExtractGfVpnHevTask
import binaries.PrepareGfVpnSdkTask

plugins {
    id("ozero.android.library")
    id("ozero.binaries")
}

ozeroBinaries {
    artifact("hev-gfvpn-2.20.0.aar")
}

val prepareGfVpnHev by tasks.registering(ExtractGfVpnHevTask::class) {
    dependsOn(tasks.named("downloadBinaries"))
    sourceAar.set(layout.projectDirectory.file("libs/hev-gfvpn-2.20.0.aar"))
    outputDirectory.set(layout.buildDirectory.dir("generated/gfvpn-hev/jniLibs"))
}

// The archive is a build input, not a file selected by the installed app.
val sdkArchive = providers.gradleProperty("ozero.gfvpn.sdkArchive").orNull
    ?.let { rootProject.file(it) }
    ?: layout.projectDirectory.file("vendor/runtime-bundle-1.0.6.zip").asFile
val unitTestsOnly = providers.gradleProperty("ozero.gfvpn.unitTestsOnly").orNull == "true"

val robolectricPlatform24 by configurations.creating
val robolectricPlatform34 by configurations.creating
val prepareRobolectricPlatforms by tasks.registering(Copy::class) {
    from(robolectricPlatform24, robolectricPlatform34)
    into(layout.buildDirectory.dir("robolectric-runtime-deps"))
}

// Pass the resolved build inputs to the forked JVM, including SDK-free runs.
// A file collection tracks both archive content and absence without requiring a placeholder.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(prepareRobolectricPlatforms)
    // Robolectric maps the real SDK assets into heap, including the 75 MiB library.
    if (!unitTestsOnly || sdkArchive.isFile) maxHeapSize = "1536m"
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-runtime-deps").get().asFile)
    systemProperty("ozero.gfvpn.sdkArchive", sdkArchive.absolutePath)
    systemProperty("ozero.gfvpn.unitTestsOnly", unitTestsOnly.toString())
    inputs.files(sdkArchive).withPropertyName("gfVpnTestArchive").withPathSensitivity(PathSensitivity.NONE)
}

val prepareGfVpnSdk by tasks.registering(PrepareGfVpnSdkTask::class) {
    sourceArchive.fileValue(sdkArchive)
    outputDirectory.set(layout.buildDirectory.dir("generated/gfvpn-sdk/assets"))
}

android {
    namespace = "ru.ozero.enginegfvpn"
    if (!unitTestsOnly) {
        sourceSets.getByName("main").assets.srcDir(prepareGfVpnSdk.flatMap { it.outputDirectory })
    }
    sourceSets.getByName("main").jniLibs.srcDir(prepareGfVpnHev.flatMap { it.outputDirectory })
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(prepareGfVpnHev)
    if (!unitTestsOnly) dependsOn(prepareGfVpnSdk)
}

// Validate requested tasks at configuration time, including configuration-cache builds.
if (unitTestsOnly) {
    val allowed = setOf("testDebugUnitTest", "jacocoTestReport", "jacocoTestCoverageVerification")
    val testCompilation = setOf(":app:compileDebugAndroidTestKotlin", ":app:compileDebugAndroidTestJavaWithJavac")
    val requested = gradle.startParameter.taskNames
    val includesTests = requested.any { it.substringAfterLast(':') == "testDebugUnitTest" }
    val testsOnly = requested.all {
        it in testCompilation || (it.startsWith(":") && it.substringAfterLast(':') in allowed)
    }
    check(includesTests && testsOnly) {
        "SDK-free unit-test mode requires explicit JVM test and coverage tasks only"
    }
}

dependencies {
    implementation(project(":common-vpn"))
    implementation(project(":common-net"))
    implementation(libs.okhttp.core)
    implementation(project(":engines-core"))
    implementation(libs.bundles.coroutines)
    testImplementation(libs.bundles.junit5)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.robolectric)
    robolectricPlatform24("org.robolectric:android-all-instrumented:7.0.0_r1-robolectric-r1-i6")
    robolectricPlatform34(libs.robolectric.android.all.instrumented35)
}
