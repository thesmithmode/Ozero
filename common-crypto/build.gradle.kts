plugins {
    id("ozero.android.library")
}

android {
    namespace = "ru.ozero.commoncrypto"
}

dependencies {
    implementation(project(":engines-core"))
    implementation(libs.bundles.bouncycastle)
    implementation(libs.bundles.coroutines)

    testImplementation(libs.bundles.junit5)
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testImplementation(libs.bundles.testing.unit)
}
