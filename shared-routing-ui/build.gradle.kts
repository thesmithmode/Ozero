plugins {
    // buildSrc pins these plugin implementations on the build classpath. Applying
    // them without versions avoids Gradle's "already on the classpath with an
    // unknown version" failure when plugin aliases request the same artifacts.
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.android.library")
}

kotlin {
    androidTarget()
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    namespace = "ru.ozero.shared.routingui"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
    }
}
