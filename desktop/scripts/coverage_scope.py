import sys


SOURCE_PREFIXES = (
    "desktop/src/",
    "shared-routing-ui/",
    "shared-warp-settings/",
    "singbox-fmt/",
    "singbox-config/",
    "singbox-subscription/",
    "engines-core/",
    "buildSrc/",
    ".github/actions/",
    ".github/scripts/",
)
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
        for path in paths
    )


if __name__ == "__main__":
    print(str(needs_kotlin_coverage(line.rstrip("\n") for line in sys.stdin)).lower())
