plugins {
    id("ozero.android.library")
}

android {
    namespace = "ru.ozero.enginewarp"

    buildFeatures {
        aidl = true
    }

    defaultConfig {
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }
}

val robolectricPlatform24 by configurations.creating
val robolectricPlatform34 by configurations.creating
val prepareRobolectricPlatforms by tasks.registering(Copy::class) {
    from(robolectricPlatform24, robolectricPlatform34)
    into(layout.buildDirectory.dir("robolectric-runtime-deps"))
}

tasks.withType<Test>().configureEach {
    dependsOn(prepareRobolectricPlatforms)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-runtime-deps").get().asFile)
}

dependencies {
    api(project(":shared-warp-settings"))
    implementation(project(":engines-core"))
    implementation(project(":common-crypto"))
    implementation(project(":common-vpn"))
    implementation(libs.bundles.coroutines)

    implementation(libs.hilt.android)
    implementation(libs.datastore.preferences)

    testImplementation(libs.bundles.junit5)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.bundles.testing.unit)
    testImplementation(libs.datastore.preferences.core)
    testImplementation(libs.json)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    robolectricPlatform24("org.robolectric:android-all-instrumented:7.0.0_r1-robolectric-r1-i6")
    robolectricPlatform34(libs.robolectric.android.all.instrumented35)
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
}
