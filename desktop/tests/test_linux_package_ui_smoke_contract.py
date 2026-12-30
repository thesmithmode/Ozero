import pathlib
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
MAIN = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt"
BYE_DPI_SCREEN = ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/ByeDpiDesktopSettingsScreen.kt"
SMOKE = ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/DesktopByeDpiPackageUiSmoke.kt"
BUILD = ROOT / "desktop/build.gradle.kts"
VERSION_CATALOG = ROOT / "gradle/libs.versions.toml"
WORKFLOW = ROOT / ".github/workflows/desktop.yml"


class LinuxPackageUiSmokeContractTest(unittest.TestCase):
    def test_installed_harness_is_opt_in_and_enabled_for_exact_artifact_acceptance(self):
        build = BUILD.read_text(encoding="utf-8")
        workflow = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn('providers.gradleProperty("desktopPackageSmokes")', build)
        self.assertIn(".orElse(false)", build.split('gradleProperty("desktopPackageSmokes")', 1)[1].split(".get()", 1)[0])
        self.assertIn('if (desktopPackageSmokes) "src/smoke/kotlin" else "src/production/kotlin"', build)
        self.assertIn("kotlin.srcDir(packageChecksSource)", build)
        self.assertIn("layout.projectDirectory.dir(packageChecksSource)", build)
        self.assertIn("ORG_GRADLE_PROJECT_desktopPackageSmokes: 'true'", workflow)
        self.assertFalse(list(MAIN.parent.glob("*Smoke*.kt")))
        required = {
            "DesktopByeDpiPackageUiSmoke", "DesktopLinuxFirstLaunchSmoke", "DesktopLinuxPackageSmoke",
            "DesktopWarpPackageSmoke", "DesktopWindowsPackageSmoke", "InstalledLinuxFptnPolicySmoke",
            "InstalledLinuxGfVpnPolicySmoke", "InstalledLinuxGfVpnSmoke", "InstalledLinuxIpv6BlockSmoke",
            "InstalledLinuxPolicyGroupsSmoke", "InstalledLinuxPolicyTunSmoke", "InstalledLinuxRetainedGuardSmoke",
            "InstalledLinuxUrnetworkPreparationSmoke", "InstalledLinuxVpnHandoverSmoke",
            "InstalledLinuxVpnLifecycleSmoke", "InstalledLinuxVpnSmokeEndpoints",
        }
        installed = {path.stem for path in SMOKE.parent.glob("*Smoke*.kt") if path.is_file()}
        self.assertEqual(set(), required - installed)
        release = ROOT / "desktop/src/production/kotlin/ru/ozero/desktop/ReleasePackageChecks.kt"
        self.assertIn('error("Installed-package checks are only available in acceptance builds")',
                      release.read_text(encoding="utf-8"))

    def test_gfvpn_stages_pinned_license_before_package_verification_without_an_extra_download(self):
        import hashlib
        build = BUILD.read_text(encoding="utf-8")
        license_data = (ROOT / "desktop/third-party/hysteria-LICENSE.md").read_bytes()
        digest = "b279cfdac4db4b077f0660b5d8156d50a8bc7bd410036dc356499af43c4e84f5"
        self.assertEqual(digest, hashlib.sha256(license_data).hexdigest())
        self.assertIn(f'check(digest == "{digest}")', build)
        self.assertIn('output.resolve("HYSTERIA-LICENSE.md").writeBytes(licenseBytes)', build)
        self.assertNotIn('"https://raw.githubusercontent.com/apernet/hysteria/', build)
        verification = build.split("val verifyDesktopRuntimeResources by tasks.registering {", 1)[1].split("doLast", 1)[0]
        self.assertIn("dependsOn(stageGfVpnRuntimes)", verification)

    def test_packaged_runtime_includes_http_client_for_gfvpn_startup(self):
        distributions = BUILD.read_text(encoding="utf-8").split("nativeDistributions {", 1)[1]
        shared_settings = distributions.split("linux {", 1)[0].split("windows {", 1)[0]

        self.assertRegex(shared_settings, r'(?m)^\s*modules\([^)]*"java\.net\.http"')

    def test_coroutines_swing_runtime_has_one_version_catalog_alias(self):
        version_catalog = VERSION_CATALOG.read_text(encoding="utf-8")

        self.assertEqual(version_catalog.count("coroutines-swing = "), 1)

    def test_installed_bye_dpi_ui_smoke_renders_production_screen_and_checks_live_window(self):
        main = MAIN.read_text(encoding="utf-8")
        bye_dpi_screen = BYE_DPI_SCREEN.read_text(encoding="utf-8")
        smoke = SMOKE.read_text(encoding="utf-8")
        build = BUILD.read_text(encoding="utf-8")
        version_catalog = VERSION_CATALOG.read_text(encoding="utf-8")
        workflow = WORKFLOW.read_text(encoding="utf-8")

        self.assertIn('mainClass = "ru.ozero.desktop.MainKt"', build)
        self.assertIn("BitmapPainter(desktopLauncherIcon().toComposeImageBitmap())", main)
        tray = MAIN.with_name("DesktopTray.kt").read_text(encoding="utf-8")
        self.assertIn("TrayIcon(desktopLauncherIcon()", tray)
        self.assertIn("icon = windowIcon", main)
        self.assertIn(
            'coroutines-swing = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-swing", version.ref = "coroutines" }',
            version_catalog,
        )
        self.assertIn("implementation(libs.coroutines.swing)", build)
        self.assertIn('fun main(args: Array<String>)', main)
        self.assertIn("val command = desktopCliCommand(args)", main)
        self.assertIn("if (command != null) {", main)
        self.assertIn("when (command)", main)
        self.assertIn("DesktopCliCommand.LINUX_BYE_DPI_UI_SMOKE -> byeDpi()", main)
        self.assertIn('LINUX_BYE_DPI_UI_SMOKE("--linux-bye-dpi-ui-smoke")', main)
        self.assertIn("byeDpi: () -> Unit = { desktopPackageChecks().byeDpi() }", main)
        checks = SMOKE.with_name("InstalledPackageChecks.kt").read_text(encoding="utf-8")
        self.assertIn("override fun byeDpi() = runByeDpiPackageUiSmoke()", checks)
        self.assertIn("fun desktopPackageChecks(): DesktopPackageChecks = InstalledPackageChecks", checks)
        main_entry = main[main.index("fun main(args: Array<String>)"):]
        smoke_dispatch = main_entry.index("DesktopCommandRunner().run(command)")
        smoke_return = main_entry.index("return", smoke_dispatch)
        instance_lock = main_entry.index("DesktopSingleInstanceLock.acquire(", smoke_dispatch)
        normal_ui_launch = main_entry.index("if (recoverInterruptedDesktopRestore()) runDesktopApplication()", smoke_dispatch)
        self.assertLess(smoke_dispatch, smoke_return)
        self.assertLess(smoke_return, instance_lock)
        self.assertLess(instance_lock, normal_ui_launch)
        package_smoke_dispatch = main_entry[
            main_entry.index("DesktopCliCommand.LINUX_PACKAGE_SMOKE ->"):
            main_entry.index("DesktopCliCommand.LINUX_INSTALLED_VPN_SMOKE ->")
        ]
        self.assertIn("linuxPackage: () -> Unit = { desktopPackageChecks().linuxPackage() }", main)
        package_command = checks[checks.index("override fun linuxPackage()"):checks.index("override fun linuxVpn()")]
        self.assertLess(
            package_command.index("DesktopLinuxFirstLaunchSmoke.run()"),
            package_command.index("DesktopLinuxPackageSmoke.run(installedPackageSmoke = true)"),
        )
        self.assertIn("exit: (Int) -> Nothing = { kotlin.system.exitProcess(it) }", main)
        self.assertLess(package_smoke_dispatch.index("linuxPackage()"), package_smoke_dispatch.index("exit(0)"))
        self.assertIn("DesktopCliCommand.WINDOWS_NETWORK_SERVICE ->", main_entry)
        self.assert_bye_dpi_render_contract(bye_dpi_screen, smoke, workflow)

    def assert_bye_dpi_render_contract(self, bye_dpi_screen, smoke, workflow):
        self.assertIn("internal fun ByeDpiDesktopSettingsScreen(", bye_dpi_screen)
        self.assertIn("ByeDpiDesktopSettingsScreen(", smoke)
        self.assertIn("OzeroDesktopTheme", smoke)
        self.assertIn("height(300.dp)", smoke)
        self.assertIn('title = "Ozero ByeDPI Nested Scroll Smoke"', smoke)
        self.assertIn("WindowExceptionHandler(::failUiSmoke)", smoke)
        self.assertNotIn("import androidx.compose.ui.window.exitApplication", smoke)
        self.assertIn("onCloseRequest = { exitApplication() }", smoke)
        self.assertIn('private const val UI_SMOKE_RENDERED = "rendered"', smoke)
        self.assertIn('private const val UI_SMOKE_COMPOSE_FAILED = "compose-failed"', smoke)
        self.assertIn("OZERO_BYEDPI_UI_SMOKE_RESULT_DIR", smoke)
        self.assertIn("writeUiSmokeResult(UI_SMOKE_RENDERED)", smoke)
        self.assertIn("writeUiSmokeResult(UI_SMOKE_COMPOSE_FAILED)", smoke)
        self.assertIn("drawWithContent", smoke)
        self.assertIn("drawContent()", smoke)
        self.assertLess(smoke.index("drawContent()"), smoke.index("writeUiSmokeResult(UI_SMOKE_RENDERED)"))
        self.assertIn("StandardOpenOption.CREATE_NEW", smoke)
        self.assertIn("exitProcess(1)", smoke)
        self.assertIn("--linux-bye-dpi-ui-smoke", workflow)
        self.assertIn('"^Ozero ByeDPI Nested Scroll Smoke$"', workflow)
        self.assertIn('kill -0 "$app_pid"', workflow)
        self.assertIn('[[ -f "$success_marker" ]]', workflow)
        self.assertIn('test ! -e "$failure_marker"', workflow)
        self.assertIn("compose-failed", workflow)
        self.assertIn('success_marker="$2"', workflow)
        self.assertIn('failure_marker="$3"', workflow)
        install_step, render_and_later = workflow.split(
            "      - name: Render installed ByeDPI settings in a constrained viewport",
            maxsplit=1,
        )
        render_step = render_and_later.split("      - name: Stage third-party source directions", maxsplit=1)[0]
        self.assertIn('printf \'OZERO_INSTALLED_LAUNCHER=%s\\n\' "$launcher" >> "$GITHUB_ENV"', install_step)
        self.assertIn(': "${OZERO_INSTALLED_LAUNCHER:?installed package launcher is required}"', render_step)
        self.assertIn('test -x "$OZERO_INSTALLED_LAUNCHER"', render_step)
        self.assertIn('bash "$OZERO_INSTALLED_LAUNCHER" "$success_marker" "$failure_marker"', render_step)
        self.assertIn(
            'timeout --signal=TERM --kill-after=10s 180s xvfb-run -a "$launcher" --linux-package-smoke',
            install_step,
        )
        self.assertIn("Linux Debian launcher smoke log (redacted)", install_step)
        self.assertIn("Upload Linux Debian smoke diagnostics", workflow)
        self.assertIn('SKIKO_RENDER_API=SOFTWARE "$1" &', workflow)
        self.assertIn('xdotool search --all --onlyvisible --pid "$app_pid" --name "^Ozero VPN$"', workflow)
        self.assertIn('echo "::error::Ozero remained running but did not show its main window"', workflow)
        self.assertIn('xdotool search --all --onlyvisible --pid "$app_pid" 2>/dev/null || true', workflow)
        self.assertIn('xdotool search --all --name "^Ozero VPN$" 2>/dev/null || true', workflow)
        self.assertIn('kill -KILL "$app_pid" 2>/dev/null || true', workflow)


if __name__ == "__main__":
    unittest.main()
