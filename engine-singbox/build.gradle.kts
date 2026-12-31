plugins {
    id("ozero.android.library")
    id("kotlin-parcelize")
}

val soakX86_64 = providers.gradleProperty("ozero.soak.x86_64").isPresent
val supportedAbis =
    if (soakX86_64) listOf("arm64-v8a", "x86_64") else listOf("arm64-v8a")

android {
    namespace = "ru.ozero.enginesingbox"
    sourceSets["main"].apply {
        jniLibs.srcDir(layout.buildDirectory.dir("native"))
        assets.srcDir(layout.buildDirectory.dir("endpoint-assets"))
        assets.srcDir(layout.buildDirectory.dir("psiphon-assets"))
    }

    sourceSets["test"].java.srcDir("../singbox-config/src/contractTest/kotlin")

    buildFeatures {
        aidl = true
    }

    defaultConfig {
        ndk {
            abiFilters += supportedAbis
        }
    }
}

val robolectricPlatform34 by configurations.creating
val prepareRobolectricPlatform by tasks.registering(Copy::class) {
    from(robolectricPlatform34)
    into(layout.buildDirectory.dir("robolectric-runtime-deps"))
}

tasks.withType<Test>().configureEach {
    dependsOn(prepareRobolectricPlatform)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-runtime-deps").get().asFile)
}

dependencies {
    implementation(project(":engines-core"))
    implementation(project(":common-vpn"))
    implementation(project(":singbox-core"))
    implementation(project(":singbox-fmt"))
    implementation(project(":singbox-config"))
    implementation(project(":singbox-room"))
    implementation(libs.bundles.coroutines)
    implementation(libs.hilt.android)
    implementation(libs.datastore.preferences)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.junit.vintage.engine)
    robolectricPlatform34(libs.robolectric.android.all.instrumented35)
    testImplementation(libs.bundles.junit5)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.bundles.testing.unit)
    testImplementation(libs.json)
}
