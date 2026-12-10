import sys


SOURCE_PREFIXES = (
    "desktop/src/main/kotlin/",
    "desktop/src/main/java/",
    "desktop/src/test/kotlin/",
    "shared-routing-ui/src/commonMain/kotlin/",
    "shared-routing-ui/src/jvmMain/kotlin/",
    "shared-routing-ui/src/commonTest/kotlin/",
    "shared-routing-ui/src/jvmTest/kotlin/",
    "shared-warp-settings/src/main/kotlin/",
    "singbox-fmt/src/main/java/",
    "singbox-config/src/main/java/",
    "singbox-subscription/src/main/java/ru/ozero/singboxsubscription/parser/",
    "engines-core/src/main/java/",
    "buildSrc/",
)
SOURCE_SUFFIXES = {".kt", ".java"}
BUILD_CONFIGURATIONS = {
    "app/src/main/assets/singbox/preset_groups.json",
    "detekt.yml",
    "desktop/detekt-baseline.xml",
    "desktop/detekt-desktop.yml",
    "build.gradle.kts",
    "settings.gradle.kts",
    "buildSrc/build.gradle.kts",
    "buildSrc/settings.gradle.kts",
    "gradle/libs.versions.toml",
    "desktop/build.gradle.kts",
    "shared-routing-ui/build.gradle.kts",
    ".github/workflows/desktop.yml",
    "desktop/scripts/coverage_scope.py",
    "desktop/scripts/verify_coverage_baseline.py",
    "desktop/tests/test_coverage_scope.py",
    "desktop/gradle.properties",
    "gradle.properties",
    "gradle/wrapper/gradle-wrapper.properties",
    "gradlew",
    "gradlew.bat",
}


def needs_kotlin_coverage(paths):
    return any(
        path in BUILD_CONFIGURATIONS
        or path.startswith(SOURCE_PREFIXES)
        and any(path.endswith(suffix) for suffix in SOURCE_SUFFIXES)
        for path in paths
    )


if __name__ == "__main__":
    print(str(needs_kotlin_coverage(line.rstrip("\n") for line in sys.stdin)).lower())
