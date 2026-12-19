plugins {
    id("ozero.android.library")
}

android {
    namespace = "ru.ozero.commoncrypto"
}

val robolectricPlatform34 by configurations.creating
val prepareRobolectricPlatforms by tasks.registering(Copy::class) {
    from(robolectricPlatform34)
    into(layout.buildDirectory.dir("robolectric-runtime-deps"))
}

tasks.withType<Test>().configureEach {
    dependsOn(prepareRobolectricPlatforms)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-runtime-deps").get().asFile)
}

dependencies {
    implementation(project(":engines-core"))
    implementation(libs.bundles.bouncycastle)
    implementation(libs.bundles.coroutines)

    testImplementation(libs.bundles.junit5)
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.robolectric)
    robolectricPlatform34(libs.robolectric.android.all.instrumented35)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.bundles.testing.unit)
}
