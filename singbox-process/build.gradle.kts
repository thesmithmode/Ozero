plugins {
    id("ozero.android.library")
}

android {
    namespace = "ru.ozero.singboxprocess"

    defaultConfig {
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }
}

val robolectricPlatform24 by configurations.creating
val robolectricPlatform26 by configurations.creating
val robolectricPlatform28 by configurations.creating
val robolectricPlatform34 by configurations.creating
val prepareRobolectricPlatforms by tasks.registering(Copy::class) {
    from(robolectricPlatform24, robolectricPlatform26, robolectricPlatform28, robolectricPlatform34)
    into(layout.buildDirectory.dir("robolectric-runtime-deps"))
}

tasks.withType<Test>().configureEach {
    dependsOn(prepareRobolectricPlatforms)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-runtime-deps").get().asFile)
}

dependencies {
    implementation(project(":engine-singbox"))
    implementation(project(":engine-opera"))
    implementation(project(":singbox-core"))
    implementation(project(":engines-core"))
    compileOnly(fileTree(mapOf("dir" to rootProject.file("singbox-core/libs-stubs"), "include" to listOf("*.jar"))))
    implementation(libs.bundles.coroutines)

    testImplementation(libs.junit4)
    testImplementation(libs.json)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.junit.vintage.engine)
    robolectricPlatform24("org.robolectric:android-all-instrumented:7.0.0_r1-robolectric-r1-i6")
    robolectricPlatform26("org.robolectric:android-all-instrumented:8.0.0_r4-robolectric-r1-i6")
    robolectricPlatform28("org.robolectric:android-all-instrumented:9-robolectric-4913185-2-i6")
    robolectricPlatform34(libs.robolectric.android.all.instrumented35)
    testImplementation(libs.bundles.junit5)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.bundles.testing.unit)
    testImplementation(
        fileTree(
            mapOf(
                "dir" to rootProject.file("singbox-core/libs-stubs"),
                "include" to listOf("*.jar"),
            ),
        ),
    )
    androidTestImplementation(libs.bundles.testing.android)
}
