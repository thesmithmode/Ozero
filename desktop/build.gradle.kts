import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    application
}

kotlin {
    jvmToolchain(17)
    sourceSets {
        main {
            kotlin.srcDir("../shared-warp-settings/src/main/kotlin")
        }
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)

    // Desktop engine configuration and platform tunnel adapters.
    implementation(libs.json)
    implementation(libs.brotli.dec)
    implementation("net.java.dev.jna:jna:5.17.0")
}

// The CI workflow stages verified HEV binaries and their license here.
// Compose Desktop includes main resources in the packaged application.
val requiredHevRuntimeFiles = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
        listOf("native/windows-x86_64/hev-socks5-tunnel.exe", "native/windows-x86_64/wintun.dll")
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
        listOf("native/linux-x86_64/hev-socks5-tunnel")
    else -> emptyList()
}

tasks.matching { it.name == "packageDistributionForCurrentOS" }.configureEach {
    doFirst {
        val resources = layout.projectDirectory.dir("src/main/resources").asFile
        val missing = requiredHevRuntimeFiles.filterNot { resources.resolve(it).isFile }
        check(missing.isEmpty()) {
            "Verified HEV runtime resources are missing: ${missing.joinToString()}. Run the desktop workflow staging step before packaging."
        }
        check(requiredHevRuntimeFiles.isEmpty().not()) {
            "Desktop VPN packages are supported on Windows x64 and Linux x64 only."
        }
        check(resources.walkTopDown().any { it.isFile && it.name == "HEV-LICENSE.txt" }) {
            "HEV license notice must be packaged with the runtime."
        }
    }
}

compose.desktop {
    application {
        mainClass = "ru.ozero.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Deb)
            packageName = "Ozero"
            packageVersion = "0.1.0"
            description = "Ozero VPN desktop client"
            vendor = "Ozero"
        }
    }
}
