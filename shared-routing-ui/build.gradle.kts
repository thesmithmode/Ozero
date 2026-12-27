@file:OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.detekt)
    jacoco
}

extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
    config.setFrom(rootProject.files("../detekt.yml"))
    source.setFrom("src")
    buildUponDefaultConfig = true
    allRules = false
    autoCorrect = false
    parallel = true
}

jacoco {
    toolVersion = "0.8.14"
}
kotlin {
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }

        commonTest {
            kotlin.srcDir("src/modelTest/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(compose.uiTest)
            }
        }

        jvmTest.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(compose.desktop.uiTestJUnit4)
        }
    }
}
