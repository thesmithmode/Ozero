from pathlib import Path
import unittest


REPOSITORY_ROOT = Path(__file__).resolve().parents[2]


def event_block(workflow_path, event):
    lines = (REPOSITORY_ROOT / workflow_path).read_text(encoding="utf-8").splitlines()
    start = lines.index(f"  {event}:")
    block = []
    for line in lines[start + 1:]:
        if line.startswith("  ") and not line.startswith("    ") and line.strip():
            break
        block.append(line)
    return "\n".join(block)


def job_block(workflow_path, job):
    lines = (REPOSITORY_ROOT / workflow_path).read_text(encoding="utf-8").splitlines()
    start = lines.index(f"  {job}:")
    block = []
    for line in lines[start + 1:]:
        if line.startswith("  ") and not line.startswith("    ") and line.strip():
            break
        block.append(line)
    return "\n".join(block)


class DesktopWorkflowTriggersTest(unittest.TestCase):
    def test_android_desktop_validation_isolated_for_each_pc_push(self):
        ci = (REPOSITORY_ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        concurrency = ci.split("\nconcurrency:\n", 1)[1].split("\njobs:", 1)[0]
        groups = [line for line in concurrency.splitlines() if line.startswith("  group:")]
        self.assertEqual(groups, [
            "  group: android-ci-${{ github.ref }}-${{ github.event_name }}-${{ inputs.desktop-validation && 'desktop' || (inputs.compare_android_run != '' || inputs.compare_desktop_run != '') && 'ui-comparison' || 'build' }}${{ inputs.desktop-validation && github.event_name == 'push' && github.ref == 'refs/heads/PC' && format('-{0}', github.run_id) || '' }}"
        ])
        self.assertIn("cancel-in-progress: true", concurrency)

    def test_pc_pull_request_requires_same_run_ui_comparison(self):
        workflow = ".github/workflows/desktop.yml"
        android = job_block(workflow, "android-ci")
        comparison = job_block(workflow, "compare-ui")
        gate = job_block(workflow, "desktop-final-gate")
        pr = "github.event_name == 'pull_request' && github.event.pull_request.base.ref == 'PC'"
        self.assertIn(pr, android)
        self.assertIn(pr, comparison)
        self.assertIn("desktop-validation: true", android)
        ci = (REPOSITORY_ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        self.assertIn("inputs.desktop-validation && 'desktop'", ci)
        self.assertIn("needs: [android-ci, desktop-kotlin-tests, windows-tests]", comparison)
        self.assertIn("android-run: ${{ github.run_id }}", comparison)
        self.assertIn("desktop-run: ${{ github.run_id }}", comparison)
        self.assertIn("UI_COMPARISON_REQUIRED:", gate)
        self.assertIn(pr, next(line for line in gate.splitlines() if "UI_COMPARISON_REQUIRED:" in line))
        self.assertIn('if [[ "$UI_COMPARISON_REQUIRED" == true && "$UI_COMPARISON_RESULT" != success ]]', gate)
        self.assertNotIn('"UI comparison:$UI_COMPARISON_RESULT" \\', gate)

    def test_junit_timings_are_summarized_for_both_platforms_and_workflows(self):
        script = (REPOSITORY_ROOT / ".github/scripts/junit-timings.ps1").read_text()
        self.assertIn("GetAttribute('classname')", script)
        self.assertIn("GetAttribute('time')", script)
        self.assertIn("DtdProcessing]::Prohibit", script)
        self.assertIn("Select-Object -First 10", script)
        self.assertNotIn("GetAttribute('name')", script)
        self.assertNotIn("GetAttribute('message')", script)
        for workflow in ("desktop",):
            content = (REPOSITORY_ROOT / f".github/workflows/{workflow}.yml").read_text()
            for platform in ("Linux", "Windows"):
                step = content.split(f"- name: Summarize slowest {platform} test classes", 1)[1].split("      - ", 1)[0]
                self.assertIn("if: always()", step)
                self.assertIn("shell: pwsh", step)
                self.assertIn("./.github/scripts/junit-timings.ps1", step)
                self.assertIn("desktop/build/test-results/test", step)
                if platform == "Linux":
                    self.assertIn("shared-routing-ui/build/test-results/jvmTest", step)

    def test_linux_native_matrices_partition_components_and_gate_consumers(self):
        workflow = ".github/workflows/desktop.yml"
        test_runtimes = job_block(workflow, "native-linux-test-runtimes")
        other_runtimes = job_block(workflow, "native-linux")
        import re

        def components(block):
            return re.findall(r"^\s*- component: ([a-z0-9-]+)$", block, re.MULTILINE)

        self.assertCountEqual(components(test_runtimes), ["hev", "singbox"])
        self.assertCountEqual(
            components(other_runtimes), ["warp", "masque", "byedpi", "opera", "urnetwork-sdk"],
        )
        self.assertIn("steps: &native-linux-steps", test_runtimes)
        self.assertIn("steps: *native-linux-steps", other_runtimes)
        kotlin = job_block(workflow, "desktop-kotlin-tests")
        self.assertIn("needs.native-linux-test-runtimes.result == 'success'", kotlin)
        self.assertNotIn("needs.native-linux.result", kotlin)
        for name in ("linux-routing-smokes", "linux-functional-smokes", "linux-deb-build"):
            block = job_block(workflow, name)
            needs = next(line for line in block.splitlines() if line.strip().startswith("needs:"))
            self.assertIn("native-linux-test-runtimes", needs)
            self.assertIn("native-linux", needs.replace("native-linux-test-runtimes", ""))
        gate = job_block(workflow, "desktop-final-gate")
        for name in ("native-linux-test-runtimes", "native-linux"):
            self.assertIn(f"needs.{name}.result", gate)

    def test_deb_build_tags_run_only_linux_package_prerequisites(self):
        workflow = (REPOSITORY_ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        push = event_block(".github/workflows/desktop.yml", "push")
        self.assertIn("      - 'deb-build/*'", push)
        for job in (
            "desktop-linux-helper-tests", "linux-route-preflight",
            "native-windows", "native-windows-fptn", "linux-routing-smokes",
            "linux-functional-smokes", "windows-routing-smokes", "windows-functional-smokes",
            "windows-test-compile", "windows-service-package-contract", "windows-package",
        ):
            with self.subTest(job=job):
                block = job_block(".github/workflows/desktop.yml", job)
                self.assertIn("!startsWith(github.ref, 'refs/tags/deb-build/')", block)
        windows_aggregate = job_block(".github/workflows/desktop.yml", "windows-exe")
        self.assertIn("always() && !cancelled()", windows_aggregate)
        self.assertIn("!startsWith(github.ref, 'refs/tags/deb-build/')", windows_aggregate)
        for job in ("native-linux", "native-linux-test-runtimes", "native-linux-fptn"):
            with self.subTest(required_job=job):
                block = job_block(".github/workflows/desktop.yml", job)
                self.assertIn("refs/tags/deb-build/reuse-", block)
                self.assertNotIn("refs/tags/deb-build/')", block)
        package = job_block(".github/workflows/desktop.yml", "linux-deb-build")
        self.assertNotIn("refs/tags/deb-build/", package)
        self.assertIn("needs: [native-artifact-reuse, native-linux-test-runtimes, native-linux, native-linux-fptn]", job_block(".github/workflows/desktop.yml", "linux-deb-build"))
        reuse_gate = job_block(".github/workflows/desktop.yml", "native-artifact-reuse")
        self.assertIn("startsWith(github.ref, 'refs/tags/deb-build/reuse-')", reuse_gate)
        self.assertIn("verify-native-artifact-reuse.py", reuse_gate)
        coverage_scope = job_block(".github/workflows/desktop.yml", "desktop-coverage-scope")
        self.assertNotIn("refs/tags/deb-build/", coverage_scope)
        self.assertIn('echo "required=true" >> "$GITHUB_OUTPUT"', coverage_scope)

    def test_coverage_scope_uses_shallow_checkout_and_deb_version_keeps_history(self):
        workflow = ".github/workflows/desktop.yml"
        scope = job_block(workflow, "desktop-coverage-scope")
        self.assertIn("uses: actions/checkout@", scope)
        self.assertIn("ref: ${{ inputs.desktop-ref || github.sha }}", scope)
        self.assertNotIn("fetch-depth:", scope)
        self.assertIn("fetch-depth: 0", job_block(workflow, "linux-deb-build"))

    def test_desktop_validation_runs_once_for_a_pc_pull_request(self):
        for workflow_path in (
            ".github/workflows/ci.yml",
            ".github/workflows/desktop.yml",
            ".github/workflows/gradle-wrapper-validation.yml",
        ):
            with self.subTest(workflow=workflow_path):
                push = event_block(workflow_path, "push")
                pull_request = event_block(workflow_path, "pull_request")
                if workflow_path == ".github/workflows/ci.yml":
                    self.assertNotIn("      - PC", push)
                    self.assertNotIn("      - PC", pull_request)
                    self.assertIn("      - main", pull_request)
                    self.assertIn("      - dev", pull_request)
                    self.assertIn("uses: ./.github/workflows/ci.yml", job_block(".github/workflows/desktop.yml", "android-ci"))
                else:
                    self.assertIn("      - PC", push)
                    self.assertIn("      - PC", pull_request)
                self.assertNotIn("pc/**", push)

    def test_installed_warp_https_follows_local_peer_for_pc_pushes_and_pull_requests(self):
        package = job_block(".github/workflows/desktop.yml", "linux-deb")
        steps = package.split("      - name: ")
        local = next(index for index, step in enumerate(steps) if "smoke_linux_deb_warp.py" in step)
        https = steps[local + 1]
        self.assertIn("(github.event_name == 'push' && github.ref == 'refs/heads/PC') ||", https)
        self.assertIn("(github.event_name == 'pull_request' && github.event.pull_request.base.ref == 'PC')", https)
        self.assertIn('sudo /usr/bin/python3 -I -B desktop/tests/smoke_linux_deb_warp_https.py --owner-uid "$(id -u)"', https)
        self.assertNotIn("continue-on-error", https)
        self.assertNotIn("secrets.", https)

    def test_desktop_runtime_and_package_jobs_remain_configured(self):
        workflow = (REPOSITORY_ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        for required_job in (
            "desktop-linux-helper-tests:",
            "desktop-kotlin-coverage:",
            "linux-route-preflight:",
            "native-linux:",
            "native-linux-test-runtimes:",
            "native-linux-fptn:",
            "native-windows:",
            "native-windows-fptn:",
            "linux-routing-smokes:",
            "linux-functional-smokes:",
            "linux-engine-contract-ci:",
            "linux-deb:",
            "windows-routing-smokes:",
            "windows-functional-smokes:",
            "windows-tests:",
            "windows-service-package-contract:",
            "windows-package:",
            "windows-exe:",
        ):
            with self.subTest(job=required_job):
                self.assertIn(required_job, workflow)

    def test_linux_engine_contract_ci_is_pc_only_and_keeps_native_traffic_gates_distinct(self):
        workflow = ".github/workflows/desktop.yml"
        job = job_block(workflow, "linux-engine-contract-ci")
        script = (REPOSITORY_ROOT / "desktop/scripts/run_engine_contract_ci.py").read_text(encoding="utf-8")

        self.assertIn("github.ref == 'refs/heads/PC'", job)
        self.assertIn("github.event.pull_request.base.ref == 'PC'", job)
        self.assertIn("Run deterministic offline Kotlin engine contracts", job)
        self.assertIn("run_engine_contract_ci.py", job)
        self.assertIn("if: always()", job)
        self.assertIn("Upload per-engine outcomes and test diagnostics", job)
        self.assertIn("needs: [desktop-kotlin-tests]", job)
        self.assertIn("name: desktop-jacoco-linux", job)
        self.assertIn('--archive "$RUNNER_TEMP/desktop-jacoco-linux/desktop-jacoco-linux.tar"', job)
        self.assertIn("len(ENGINES)", script)
        self.assertIn("do not prove VPN connectivity or routed traffic", script)
        self.assertIn('os.environ.get("GITHUB_RUN_ID")', script)
        self.assertIn('os.environ.get("GITHUB_SHA")', script)
        self.assertIn("Linux test artifact provenance does not match", script)
        self.assertNotIn("subprocess", script)
        self.assertNotIn("./gradlew", job)


class DesktopKotlinWorkflowTest(unittest.TestCase):
    def test_linux_lint_runs_independently_and_blocks_the_final_gate(self):
        workflow = ".github/workflows/desktop.yml"
        linux = job_block(workflow, "desktop-kotlin-tests")
        lint = job_block(workflow, "desktop-kotlin-lint")
        coverage = job_block(workflow, "desktop-kotlin-coverage")
        final_gate = job_block(workflow, "desktop-final-gate")

        self.assertNotIn("ktlintCheck detekt", linux)
        self.assertIn("needs: [desktop-coverage-scope]", lint)
        self.assertIn("needs.desktop-coverage-scope.outputs.required == 'true'", lint)
        self.assertNotIn("desktop-kotlin-tests", lint)
        self.assertIn("timeout --signal=TERM --kill-after=20s 20m", lint)
        self.assertIn("./gradlew -p desktop ktlintCheck detekt", lint)
        self.assertNotIn("continue-on-error", lint)
        self.assertIn("needs: [desktop-coverage-scope, desktop-kotlin-tests, desktop-kotlin-lint, windows-tests, linux-deb]", coverage)
        self.assertIn('LINUX_LINT_RESULT: ${{ needs.desktop-kotlin-lint.result }}', coverage)
        self.assertRegex(coverage, r'if \[\[ "\$LINUX_LINT_RESULT" != success \]\]; then\s+echo [^\n]+\s+exit 1\s+fi')
        self.assertIn('KOTLIN_COVERAGE_RESULT: ${{ needs.desktop-kotlin-coverage.result }}', final_gate)
        self.assertIn('"Desktop Kotlin coverage:$KOTLIN_COVERAGE_RESULT"', final_gate)
        self.assertIn('if [[ "$status" != success ]]; then failed=1; fi', final_gate)
        self.assertIn('exit "$failed"', final_gate)

    def test_desktop_kotlin_coverage_merges_parallel_platform_results(self):
        workflow = ".github/workflows/desktop.yml"
        linux = job_block(workflow, "desktop-kotlin-tests")
        coverage = job_block(workflow, "desktop-kotlin-coverage")

        self.assertIn("needs: [desktop-coverage-scope, native-linux-test-runtimes, native-artifact-reuse]", linux)
        self.assertNotIn("windows-tests", linux)
        self.assertIn("needs.native-artifact-reuse.result == 'success'", linux)
        self.assertIn("Download Linux sing-box runtime for bundled-config checks", linux)
        self.assertIn("Download reused Linux sing-box runtime for bundled-config checks", linux)
        self.assertIn("name: native-linux-singbox", linux)
        self.assertIn("run-id: ${{ needs.native-artifact-reuse.outputs.source-run-id }}", linux)
        self.assertIn("name: native-linux-hev", linux)
        self.assertIn("path: desktop/src/main/resources/native", linux)
        self.assertIn("tasks=(test :shared-routing-ui:jvmTest)", linux)
        self.assertIn("name: desktop-jacoco-linux", linux)
        self.assertIn("shared-routing-ui/build/jacoco/jvmTest.exec", linux)
        self.assertIn("desktop/build/classes/kotlin/main", linux)
        self.assertIn("shared-routing-ui/build/classes/kotlin/jvm/main", linux)
        package = linux.split("      - name: Package Linux JaCoCo execution data and matching classes\n", 1)[1]
        package, upload = package.split("      - name: Upload Linux JaCoCo execution data\n", 1)
        self.assertIn("id: linux-jacoco-package", package)
        self.assertIn("!cancelled()", package)
        self.assertNotIn("steps.desktop-coverage.outcome", package)
        self.assertIn("linux-tests-completed.txt", package)
        self.assertIn("steps.linux-test-completeness.outcome", package)
        self.assertIn("== success ]] &&", package)
        self.assertIn("-s desktop/build/jacoco/test.exec", package)
        self.assertIn("-s shared-routing-ui/build/jacoco/jvmTest.exec", package)
        self.assertIn("-d desktop/build/classes/kotlin/main", package)
        self.assertIn("-d shared-routing-ui/build/classes/kotlin/jvm/main", package)
        self.assertIn("paths=(desktop/build/jacoco/linux-origin.txt)", package)
        self.assertIn("desktop/build/test-results/test", package)
        self.assertIn("!cancelled() && steps.linux-jacoco-package.outcome == 'success'", upload)
        self.assertIn("if-no-files-found: error", upload)
        self.assertIn('INSTALLED_LINUX_RESULT: ${{ needs.linux-deb.result }}', coverage)
        self.assertIn('if [[ "$INSTALLED_LINUX_RESULT" != success ]]', coverage)
        self.assertIn("name: desktop-jacoco-installed-linux", coverage)
        self.assertIn("desktop/tests/installed_linux_coverage.py verify", coverage)
        self.assertLess(coverage.index("Verify exact installed workload probes and packaged class identity"),
                        coverage.index("Generate and verify desktop JaCoCo report from completed tests"))
        self.assertIn('WINDOWS_TESTS_RESULT: ${{ needs.windows-tests.result }}', coverage)
        self.assertIn('LINUX_TESTS_RESULT: ${{ needs.desktop-kotlin-tests.result }}', coverage)
        self.assertIn('if [[ "$LINUX_TESTS_RESULT" != success || "$WINDOWS_TESTS_RESULT" != success ]]', coverage)
        self.assertIn("scripts/coverage/windows_shards.json", coverage)
        self.assertIn('for name in ("test.exec", "coverage-origin.txt")', coverage)
        self.assertIn('file.stat().st_size', coverage)
        self.assertIn('origin.read_text().strip() != "${{ github.run_id }} ${{ github.sha }}"', coverage)
        self.assertIn('completed.read_text().strip() != shard', coverage)
        # Java output is optional when no Java sources exist. Preserve it in
        # the Linux archive whenever Gradle produces it, then restore the
        # complete archive before generating the report.
        self.assertIn("desktop/build/classes/java/main", package)
        self.assertIn("shared-routing-ui/build/classes/java/jvm/main", package)
        self.assertIn('if [[ -e "$path" ]]; then paths+=("$path"); fi', package)
        self.assertIn('tar -xf "$archive"', coverage)
        self.assertIn("Upload Linux Kotlin test reports", linux)
        self.assertIn("shared-routing-ui/build/reports/tests/jvmTest/**", linux)
        self.assertIn("name: desktop-jacoco-linux", coverage)
        self.assertIn("Restore Linux JaCoCo execution data and matching classes", coverage)
        self.assertIn("jacocoTestReport jacocoTestCoverageVerification -x test -x :shared-routing-ui:jvmTest", coverage)
        self.assertIn("Generate and verify desktop JaCoCo report from completed tests", coverage)


class DesktopNativeWorkflowTest(unittest.TestCase):
    def test_native_fptn_builds_keep_their_artifacts_but_do_not_block_independent_smokes(self):
        workflow = ".github/workflows/desktop.yml"
        linux = job_block(workflow, "native-linux")
        linux_fptn = job_block(workflow, "native-linux-fptn")
        windows = job_block(workflow, "native-windows")
        windows_fptn = job_block(workflow, "native-windows-fptn")
        linux_package = job_block(workflow, "linux-deb-build")
        windows_package = job_block(workflow, "windows-package")
        windows_tests = job_block(workflow, "windows-tests")

        self.assertNotIn("component: fptn", linux)
        self.assertNotIn("component: fptn", windows)
        self.assertIn("name: Linux native — fptn", linux_fptn)
        self.assertIn("name: Windows native — fptn", windows_fptn)
        for job, target, artifact in (
            (linux_fptn, "linux-x86_64", "native-linux-fptn"),
            (windows_fptn, "windows-x86_64", "native-windows-fptn"),
        ):
            with self.subTest(target=target):
                self.assertIn(f"--target {target}", job)
                self.assertIn(f"name: {artifact}", job)
                self.assertIn("record-desktop-validation-sha", job)
                self.assertIn("Restore FPTN Conan dependency cache", job)
                self.assertIn("continue-on-error: true", job)
                self.assertIn("cache-hit != 'true'", job)

        self.assertIn("timeout-minutes: 60", linux_fptn)
        self.assertIn("timeout-minutes: 45", linux_fptn)
        self.assertIn("timeout-minutes: 90", windows_fptn)
        self.assertIn("- name: Build FPTN Windows runtime\n        if: steps.native-cache-validation.outputs.valid != 'true'\n        timeout-minutes: 70", windows_fptn)

        for job, native_id in (
            (linux_package, "native-linux"),
            (windows_package, "native-windows"),
        ):
            self.assertIn(f"{native_id}, {native_id}-fptn", job)
        self.assertIn("needs.native-linux-test-runtimes.result == 'skipped'", linux_package)
        self.assertIn("needs.native-linux-test-runtimes.result == 'success'", linux_package)
        self.assertIn("needs: [native-windows, windows-test-compile]", windows_tests)
        self.assertNotIn("native-windows-fptn", windows_tests)
        self.assertIn(
            "pattern: 'native-windows-{hev,warp,masque,singbox,byedpi,opera,urnetwork-sdk}'",
            windows_tests,
        )
        expected_runtime_patterns = {
            "linux-routing-smokes": "native-linux-{hev,warp,singbox,byedpi,opera,masque}",
            "linux-functional-smokes": "native-linux-{hev,warp,singbox,byedpi,opera,masque}",
            "windows-routing-smokes": "native-windows-{singbox,warp}",
            "windows-functional-smokes": "native-windows-{hev,warp,byedpi,singbox}",
        }
        for job_name, artifact_pattern in expected_runtime_patterns.items():
            job = job_block(workflow, job_name)
            with self.subTest(job=job_name):
                self.assertIn(f"pattern: '{artifact_pattern}'", job)
                self.assertIn("merge-multiple: true", job)
                self.assertNotIn("native-linux-fptn", job)
                self.assertNotIn("native-windows-fptn", job)
                if job_name.startswith("linux-"):
                    self.assertIn("Verify Linux executables", job)
                if job_name == "windows-routing-smokes":
                    self.assertIn("Verify Windows routing smoke inputs", job)
                if job_name == "windows-functional-smokes":
                    self.assertIn("Verify Windows functional smoke inputs", job)

    def test_linux_fptn_peer_is_required_without_blocking_package_builds(self):
        workflow = ".github/workflows/desktop.yml"
        peer = job_block(workflow, "linux-fptn-peer-smoke")
        native = job_block(workflow, "native-linux-fptn")
        gate = job_block(workflow, "desktop-final-gate")
        self.assertIn("needs: [native-linux-fptn]", peer)
        self.assertIn("name: native-linux-fptn", peer)
        self.assertIn("actions/download-artifact", peer)
        self.assertIn("./.github/actions/record-desktop-validation-sha", peer)
        self.assertIn("block_sha:", peer)
        self.assertIn("checkout_sha:", peer)
        self.assertIn("real_peer_smoke.py", peer)
        self.assertIn("real_runner_protocol_smoke.py", native)
        self.assertNotIn("real_peer_smoke.py", native)
        self.assertIn("/0.4.6/fptn-server-0.4.6-ubuntu22.04-amd64.deb", peer)
        self.assertIn("20943854", peer)
        self.assertIn("e01e2784f3ba7789e3d9462c71ef48dbaa8e9d944bd333dcb59d494e14281fa5", peer)
        self.assertIn("sha256sum --check --strict", peer)
        self.assertIn("dpkg-deb --extract", peer)
        self.assertIn("needs.linux-fptn-peer-smoke.result", gate)
        self.assertIn('"Linux FPTN upstream peer:$LINUX_FPTN_PEER_RESULT"', gate)
        for job in ("linux-deb-build", "linux-deb", "linux-functional-smokes", "linux-routing-smokes"):
            with self.subTest(job=job):
                self.assertNotIn("linux-fptn-peer-smoke", job_block(workflow, job))

    def test_linux_warp_build_uses_preinstalled_compiler_tools_without_apt_network_access(self):
        native_linux = job_block(".github/workflows/desktop.yml", "native-linux-test-runtimes")

        self.assertIn("Verify Linux native compiler tools", native_linux)
        self.assertIn('for tool in gcc g++ make git; do', native_linux)
        self.assertIn('command -v "$tool"', native_linux)
        self.assertNotIn("apt-get update", native_linux)
        self.assertNotIn("apt-get install", native_linux)

    def test_masque_readiness_hook_is_built_and_checked_inside_a_network_namespace(self):
        workflow = (REPOSITORY_ROOT / ".github/workflows/desktop.yml").read_text(encoding="utf-8")
        self.assertIn("toolchain: go-1.25.0-ubuntu-22.04", workflow)
        self.assertIn("Verify MASQUE runtime and readiness hook in an isolated network namespace", workflow)
        self.assertIn('sudo unshare -n timeout 10s "$usque" --config "$hook_directory/missing.json" socks', workflow)
        self.assertIn('--on-connect "$hook" --on-disconnect "$hook"', workflow)
        self.assertIn('flags+=(--no-tunnel-ipv6 --dns 9.9.9.9 --dns 149.112.112.112)', workflow)
        self.assertIn('flags+=(--ipv6 --http2)', workflow)
        self.assertIn("Config not loaded. Please register first.", workflow)
        self.assertIn('sudo unshare -n env USQUE_EVENT=connect OZERO_MASQUE_READY_FILE="$marker" "$hook"', workflow)
        self.assertIn('sudo unshare -n env USQUE_EVENT=disconnect OZERO_MASQUE_READY_FILE="$marker" "$hook"', workflow)
        connect = 'sudo unshare -n env USQUE_EVENT=connect OZERO_MASQUE_READY_FILE="$marker" "$hook"'
        disconnect = 'sudo unshare -n env USQUE_EVENT=disconnect OZERO_MASQUE_READY_FILE="$marker" "$hook"'
        hook_check = workflow[workflow.index(connect):workflow.index(disconnect)]
        self.assertIn('test "$(sudo cat "$marker")" = ready', hook_check)
        self.assertIn('test ! -e "$marker"', workflow[workflow.index(disconnect):])
        self.assertIn('sudo rm -f "$marker" "$marker.revision"', workflow)
        self.assertIn('[[ "$next_revision" =~ ^[0-9a-f]{32}$ && "$next_revision" != "$revision" ]]', workflow)
        for job in ("linux-routing-smokes", "linux-functional-smokes", "linux-deb-build"):
            with self.subTest(job=job):
                self.assertIn(
                    "desktop/src/main/resources/native/masque/linux-x86_64/ozero-masque-ready",
                    job_block(".github/workflows/desktop.yml", job),
                )

    def test_linux_package_lifecycle_smoke_upgrades_and_removes_with_active_vpn(self):
        linux_package = job_block(".github/workflows/desktop.yml", "linux-deb")
        lifecycle = "Verify Debian upgrade and removal stop active VPN sessions"
        purge = "Purge installed Debian package and verify removal"

        self.assertLess(linux_package.index(lifecycle), linux_package.index(purge))
        self.assertIn("smoke_linux_deb_package_lifecycle.py", linux_package)
        smoke_source = (REPOSITORY_ROOT / "desktop/tests/smoke_linux_deb_package_lifecycle.py").read_text()
        self.assertIn('"--raw-extract"', smoke_source)
        self.assertIn('run_dpkg("--install", str(upgrade_file))', smoke_source)
        self.assertIn('run_dpkg("--remove", package_name)', smoke_source)
        self.assertIn('start_active_vpn(namespace, arguments.owner_uid, shim)', smoke_source)

    def test_linux_network_smokes_run_independently_of_package_build(self):
        workflow = ".github/workflows/desktop.yml"
        linux_routing = job_block(workflow, "linux-routing-smokes")
        linux_functional = job_block(workflow, "linux-functional-smokes")
        linux_package = job_block(workflow, "linux-deb-build")

        for step, command in (
            (
                "Verify real sing-box process, domain, IP, and priority routing",
                "smoke_singbox_routing_traffic.py --singbox desktop/src/main/resources/native/singbox/linux-x86_64/sing-box",
            ),
            (
                "Verify FakeIP Bridge routing and domain priority through isolated Linux peer",
                "smoke_singbox_bridge_fakeip.py --singbox desktop/src/main/resources/native/singbox/linux-x86_64/sing-box",
            ),
        ):
            with self.subTest(step=step):
                self.assertIn(step, linux_routing)
                self.assertIn(command, linux_routing)
                self.assertNotIn(step, linux_functional)
                self.assertNotIn(step, linux_package)
        for step, command in (
            (
                "Verify native ByeDPI and sing-box chain traffic",
                "smoke_byedpi_traffic.py --byedpi desktop/src/main/resources/native/byedpi/linux-x86_64/ciadpi",
            ),
            (
                "Verify real Linux TUN traffic through HEV",
                "smoke_linux_tunnel_traffic.py --hev desktop/src/main/resources/native/linux-x86_64/hev-socks5-tunnel",
            ),
        ):
            with self.subTest(step=step):
                self.assertIn(step, linux_functional)
                self.assertIn(command, linux_functional)
                self.assertNotIn(step, linux_routing)
                self.assertNotIn(step, linux_package)
        self.assertIn("smoke_full_warp.py", linux_routing)

    def test_windows_network_smokes_run_independently_of_package_build(self):
        workflow = ".github/workflows/desktop.yml"
        windows_routing = job_block(workflow, "windows-routing-smokes")
        windows_functional = job_block(workflow, "windows-functional-smokes")
        windows_package = job_block(workflow, "windows-package")

        for step in (
            "Verify real sing-box process, domain, IP, and priority routing",
            "Verify Windows Bridge traffic reaches and returns from isolated Wintun peer",
        ):
            with self.subTest(step=step):
                self.assertIn(step, windows_routing)
                self.assertNotIn(step, windows_functional)
                self.assertNotIn(step, windows_package)
        self.assertIn(
            "smoke_singbox_routing_traffic.py --singbox desktop/src/main/resources/native/singbox/windows-x86_64/sing-box.exe --wintun desktop/src/main/resources/native/warp/windows-x86_64/wintun.dll",
            windows_routing,
        )
        self.assertIn(
            "smoke_singbox_bridge_windows.py --singbox desktop/src/main/resources/native/singbox/windows-x86_64/sing-box.exe",
            windows_routing,
        )
        for step in (
            "Verify native ByeDPI and sing-box chain traffic",
            "Verify real Windows Wintun traffic through HEV",
        ):
            with self.subTest(step=step):
                self.assertIn(step, windows_functional)
                self.assertNotIn(step, windows_routing)
                self.assertNotIn(step, windows_package)
        self.assertIn(
            "smoke_byedpi_traffic.py --byedpi desktop/src/main/resources/native/byedpi/windows-x86_64/ciadpi.exe",
            windows_functional,
        )
        self.assertIn(
            "smoke_linux_tunnel_traffic.py --hev desktop/src/main/resources/native/windows-x86_64/hev-socks5-tunnel.exe",
            windows_functional,
        )
        self.assertNotIn("windows-test-compile", windows_functional)

    def test_linux_route_preflight_and_warp_route_smokes_are_separate(self):
        workflow = ".github/workflows/desktop.yml"
        linux_route_preflight = job_block(workflow, "linux-route-preflight")
        linux_routing = job_block(workflow, "linux-routing-smokes")
        linux_helpers = job_block(workflow, "desktop-linux-helper-tests")
        linux_package = job_block(workflow, "linux-deb-build")

        self.assertIn("Verify Linux RPDB preflight in an isolated namespace", linux_route_preflight)
        self.assertIn("smoke_linux_rpdb_preflight.py", linux_route_preflight)
        self.assertNotIn("needs:", linux_route_preflight)
        self.assertNotIn("Verify Linux RPDB preflight in an isolated namespace", linux_routing)
        self.assertNotIn("Verify Linux RPDB preflight in an isolated namespace", linux_package)
        self.assertIn("Verify Telegram WARP target route isolation and cleanup", linux_routing)
        self.assertIn("smoke_warp_routes.py", linux_routing)
        self.assertNotIn("Verify Telegram WARP target route isolation and cleanup", linux_helpers)

    def test_package_smokes_and_network_smoke_dependencies(self):
        workflow = ".github/workflows/desktop.yml"
        linux_package = job_block(workflow, "linux-deb")
        windows_package = job_block(workflow, "windows-package")
        linux_routing = job_block(workflow, "linux-routing-smokes")
        linux_functional = job_block(workflow, "linux-functional-smokes")
        windows_routing = job_block(workflow, "windows-routing-smokes")
        windows_functional = job_block(workflow, "windows-functional-smokes")
        self.assertIn("Install Debian package and verify its launcher opens", linux_package)
        self.assertIn("Exercise installed Windows network service lifecycle", windows_package)
        self.assertIn("$primaryFailure = $null", windows_package)
        self.assertIn("$cleanupFailure = $null", windows_package)
        self.assertIn("Windows installed lifecycle primary failure", windows_package)
        self.assertIn("Windows installed lifecycle cleanup failure", windows_package)
        self.assertIn("Verify installed Debian helper rollback", linux_package)
        self.assertIn("--windows-package-smoke", windows_package)
        self.assertIn('smoke_log="$RUNNER_TEMP/ozero-deb-package-smoke.log"', linux_package)
        self.assertIn('exit "$smoke_status"', linux_package)
        self.assertIn("grep -Fqx 'OZERO_LINUX_PACKAGE_SMOKE_OK' \"$smoke_log\"", linux_package)

        for job, block, package, native in (
            ("linux-routing-smokes", linux_routing, linux_package, "linux"),
            ("linux-functional-smokes", linux_functional, linux_package, "linux"),
            ("windows-routing-smokes", windows_routing, windows_package, "windows"),
            ("windows-functional-smokes", windows_functional, windows_package, "windows"),
        ):
            with self.subTest(job=job):
                expected = "needs: [native-linux-test-runtimes, native-linux]" if native == "linux" else "needs: [native-windows]"
                self.assertIn(expected, block)
                self.assertNotIn(job, package)


class DesktopValidationWorkflowTest(unittest.TestCase):
    def test_each_desktop_validation_job_records_its_immutable_source_and_tree_sha(self):
        for job in (
            "desktop-linux-helper-tests",
            "desktop-coverage-scope",
            "desktop-kotlin-tests",
            "desktop-kotlin-lint",
            "desktop-kotlin-coverage",
            "linux-route-preflight",
            "native-linux",
            "native-linux-test-runtimes",
            "native-linux-fptn",
            "native-windows",
            "native-windows-fptn",
            "linux-routing-smokes",
            "linux-functional-smokes",
            "linux-deb-build",
            "linux-deb",
            "windows-routing-smokes",
            "windows-functional-smokes",
            "windows-tests",
            "windows-service-package-contract",
            "windows-package",
            "windows-exe",
        ):
            with self.subTest(job=job):
                block = job_block(".github/workflows/desktop.yml", job)
                if job == "native-linux":
                    block = job_block(".github/workflows/desktop.yml", "native-linux-test-runtimes")
                self.assertIn("./.github/actions/record-desktop-validation-sha", block)
                self.assertIn("block_sha:", block)
                self.assertIn("checkout_sha:", block)

        sha_action = (REPOSITORY_ROOT / ".github/actions/record-desktop-validation-sha/action.yml").read_text(
            encoding="utf-8",
        )
        self.assertIn('[[ "$BLOCK_SHA" =~ ^[0-9a-f]{40}$ ]]', sha_action)
        self.assertIn('[[ "$CHECKOUT_SHA" =~ ^[0-9a-f]{40}$ ]]', sha_action)
        self.assertIn("Block/source SHA:", sha_action)
        self.assertIn("Checked tree SHA:", sha_action)

    def test_native_package_runtime_builds_do_not_wait_for_route_smokes(self):
        linux_native = job_block(".github/workflows/desktop.yml", "native-linux")
        windows_native = job_block(".github/workflows/desktop.yml", "native-windows")

        self.assertNotIn("needs: desktop-linux-helper-tests", linux_native)
        self.assertNotIn("needs: desktop-linux-helper-tests", windows_native)

    def test_karing_probe_only_runs_for_relevant_pc_changes(self):
        probe = event_block(".github/workflows/karing-linux-probe.yml", "push")
        self.assertIn("branches: [PC]", probe)
        self.assertIn("paths:", probe)
        self.assertIn("'desktop/**/Karing*.kt'", probe)
        self.assertIn("'desktop/**/DesktopVpnTakeoverEffect.kt'", probe)
        self.assertIn("'.github/workflows/karing-linux-probe.yml'", probe)
        self.assertIn("'.github/scripts/karing-linux-probe.sh'", probe)

    def test_fptn_survives_overlapping_pc_pushes_and_retains_finished_dependencies(self):
        path = ".github/workflows/desktop.yml"
        top = (REPOSITORY_ROOT / path).read_text(encoding="utf-8").split("\non:", 1)[0]
        self.assertIn("github.ref == 'refs/heads/PC' && github.run_id", top)
        for platform in ("linux", "windows"):
            block = job_block(path, f"native-{platform}-fptn")
            self.assertIn(f"group: desktop-fptn-{platform}-", block)
            self.assertIn("cancel-in-progress: false", block)
            save = block.split("Save FPTN Conan dependency cache", 1)[1].split("uses:", 1)[0]
            self.assertIn("!cancelled()", save)

    def test_invalid_windows_runtime_cache_falls_back_to_rebuild(self):
        for job in ("native-windows", "native-windows-fptn"):
            block = job_block(".github/workflows/desktop.yml", job)
            validation = block.split("id: native-cache-validation", 1)[1].split("      - name:", 1)[0]
            self.assertIn("$valid = $LASTEXITCODE -eq 0", validation)
            self.assertTrue(validation.strip().endswith("exit 0"))

    def test_fptn_conan_cache_is_separate_exact_and_trusted(self):
        for job, target in (("native-linux-fptn", "linux-x86_64"), ("native-windows-fptn", "windows-x86_64")):
            block = job_block(".github/workflows/desktop.yml", job)
            with self.subTest(job=job):
                self.assertIn("Restore FPTN Conan dependency cache", block)
                self.assertIn("actions/cache/restore@v6", block)
                self.assertIn("continue-on-error: true", block)
                self.assertIn("Save FPTN Conan dependency cache", block)
                self.assertIn("actions/cache/save@v6", block)
                trusted = "github.event_name == 'push' && github.ref == 'refs/heads/PC'"
                steps = {}
                for name in (
                    "Restore FPTN Conan dependency cache",
                    "Build FPTN " + ("Linux" if target == "linux-x86_64" else "Windows") + " runtime",
                    "Verify FPTN Conan archive before migration",
                    "Save FPTN Conan dependency cache",
                ):
                    steps[name] = block.split("      - name: " + name + "\n", 1)[1].split("      - name:", 1)[0]
                restore = steps["Restore FPTN Conan dependency cache"]
                self.assertIn("steps.native-cache-validation.outputs.valid != 'true' ||", restore)
                self.assertIn("steps.fptn-conan-lookup.outputs.cache-hit != 'true' && " + trusted, restore)
                build = steps["Build FPTN " + ("Linux" if target == "linux-x86_64" else "Windows") + " runtime"]
                self.assertIn(trusted + " && ", build)
                self.assertIn("'--save-conan-cache' || ''", build)
                verify = steps["Verify FPTN Conan archive before migration"]
                self.assertIn(trusted + " &&", verify)
                self.assertIn("steps.fptn-conan-lookup.outputs.cache-hit != 'true'", verify)
                save = steps["Save FPTN Conan dependency cache"]
                self.assertIn(trusted, save)
                self.assertIn("steps.fptn-conan-migration-validation.outcome == 'success'", save)
                self.assertIn("desktop/scripts/native/fptn/stage.py", block)
                self.assertIn("desktop/scripts/native/fptn/pins.json", block)
                self.assertNotIn("desktop/scripts/native/fptn/overlay", block)
                self.assertIn(f"--target {target}", block)
                self.assertIn("--conan-cache .gradle/fptn-conan-dependency-cache/conan-cache.tgz", block)
                self.assertIn("hashFiles('.gradle/fptn-conan-dependency-cache/conan-cache.tgz') != ''", block)
                self.assertIn("hashFiles('.gradle/fptn-conan-dependency-cache/conan-cache.tgz.manifest.json') != ''", block)

    def test_windows_gradle_cache_writes_are_limited_and_tests_are_fresh(self):
        desktop = job_block(".github/workflows/desktop.yml", "windows-tests")
        compile_job = job_block(".github/workflows/desktop.yml", "windows-test-compile")
        self.assertIn("cache-read-only: true", desktop)
        self.assertEqual(desktop.count("gradle/actions/setup-gradle@"), 1)
        self.assertIn("'--build-cache', '--init-script', '../.github/scripts/windows-shared-cache.init.gradle'", desktop)
        self.assertIn("'--init-script', '../.github/scripts/windows-coverage.init.gradle'", desktop)
        self.assertIn("WINDOWS_SHARD: ${{ matrix.shard }}", desktop)
        self.assertIn("windows-test-compile]", desktop)
        self.assertIn("compileTestKotlin compileTestJava", compile_job)
        self.assertIn("name: desktop-windows-test-compile", compile_job)
        self.assertIn("Windows compilation cache origin mismatch", desktop)
        self.assertIn("Windows compilation cache", desktop)
        package = job_block(".github/workflows/desktop.yml", "windows-package")
        self.assertIn("needs: [native-windows, native-windows-fptn, windows-test-compile]", package)
        self.assertIn("name: desktop-windows-test-compile", package)
        self.assertIn("Windows compilation cache origin mismatch", package)
        self.assertIn("needs.native-windows.result == 'success'", package)
        self.assertIn("needs.native-windows-fptn.result == 'success'", package)
        self.assertIn("needs.windows-test-compile.result == 'failure'", package)
        self.assertIn("always() && !cancelled()", package)
        download = package.split("      - name: Download Windows compilation cache\n", 1)[1]
        download, restore = download.split("      - name: Verify and restore Windows compilation cache\n", 1)
        restore = restore.split("      - name: Download Windows native runtimes\n", 1)[0]
        for step in (download, restore):
            self.assertIn("if: needs.windows-test-compile.result == 'success'", step)
        self.assertIn("$cacheArgs = @('--no-build-cache')", package)
        self.assertIn("$cacheArgs = @('--build-cache', '--init-script'", package)
        self.assertIn("if: github.event_name != 'push' || !startsWith(github.ref, 'refs/tags/deb-build/')", compile_job)
        self.assertIn("(github.event_name != 'push' || !startsWith(github.ref, 'refs/tags/deb-build/')) &&", package)
        for job in (compile_job, package):
            self.assertIn("checkout_sha: ${{ inputs.desktop-ref || github.sha }}", job)

        restore = compile_job.split("      - name: Restore Windows compilation entries\n", 1)[1]
        restore = restore.split("      - name:", 1)[0]
        previous = compile_job.split("      - name: Restore previous Windows compilation entries\n", 1)[1]
        previous = previous.split("      - name:", 1)[0]
        save = compile_job.split("      - name: Save Windows compilation entries\n", 1)[1]
        save = save.split("      - name:", 1)[0]
        for step in (restore, previous, save):
            self.assertIn("github.event_name == 'push' && github.ref == 'refs/heads/PC'", step)
            self.assertIn("steps.compile-toolchain.outputs.fingerprint != ''", step)
            self.assertIn("oz-windows-compile/bundle/cache", step)
            self.assertNotIn("restore-keys:", step)
        self.assertIn("actions/cache/restore@v6", restore)
        self.assertIn("actions/cache/restore@v6", previous)
        self.assertIn("actions/cache/save@v6", save)
        self.assertIn("${{ github.sha }}-${{ steps.compile-toolchain.outputs.fingerprint }}", restore)
        self.assertIn("${{ steps.compile-toolchain.outputs.previous }}-${{ steps.compile-toolchain.outputs.fingerprint }}", previous)
        self.assertIn("steps.compile-cache.outputs.cache-hit != 'true'", previous)
        self.assertIn("github.event.before", compile_job)
        self.assertIn("'^[0-9a-f]{40}$'", compile_job)
        self.assertIn("('0' * 40)", compile_job)
        self.assertIn("steps.compile-cache.outputs.cache-primary-key", save)
        self.assertIn("steps.compile-package.outputs.saveable == 'true'", save)
        self.assertIn("steps.compile-cache.outputs.cache-hit == 'true'", compile_job)
        self.assertIn("steps.previous-compile-cache.outputs.cache-hit == 'true'", compile_job)
        self.assertIn("Discard non-exact Windows compilation cache", compile_job)
        self.assertIn("Discard non-exact previous compilation cache", compile_job)
        self.assertIn("$size -le 48MB", compile_job)
        self.assertIn("$_.Name -notin $oldNames", compile_job)
        self.assertIn("$env:ImageVersion", compile_job)
        self.assertIn("Get-FileHash -LiteralPath $release -Algorithm SHA256", compile_job)
        self.assertLess(compile_job.index("Restore Windows compilation entries"), compile_job.index("Compile Windows test classes"))
        self.assertLess(compile_job.index("Package compilation cache with its origin"), compile_job.index("Save Windows compilation entries"))

        script = (REPOSITORY_ROOT / ".github/scripts/windows-coverage.init.gradle").read_text()
        self.assertIn("if (!groups.containsKey(shard)) throw new GradleException", script)
        self.assertIn("project.tasks.withType(Test).configureEach", script)
        self.assertIn("task.outputs.upToDateWhen { false }", script)
        self.assertIn("task.outputs.doNotCacheIf('Require fresh Windows test execution') { true }", script)

    def test_android_and_desktop_tests_are_not_repeated_for_repository_coverage(self):
        coverage = (REPOSITORY_ROOT / ".github/workflows/coverage-only.yml").read_text()
        self.assertIn("workflow_call:", coverage)
        for job in ("android", "gfvpn", "linux-tests", "windows-tests", "python-helper"):
            self.assertNotIn(f"  {job}:\n", coverage)
        for job in ("native-c", "native-fptn", "powershell", "windows-go"):
            self.assertIn(f"  {job}:\n", coverage)

    def test_windows_desktop_tests_are_exhaustively_sharded_and_package_smoke_is_independent(self):
        workflow = ".github/workflows/desktop.yml"
        tests = job_block(workflow, "windows-tests")
        package = job_block(workflow, "windows-package")
        contract = job_block(workflow, "windows-service-package-contract")
        required = job_block(workflow, "windows-exe")

        self.assertIn("fail-fast: false", tests)
        self.assertNotIn("home-error-card", tests)
        for shard in ("desktop-app", "warp-profile-settings", "singbox-profile-settings",
                      "remaining-tests-1", "remaining-tests-2", "remaining-tests-3",
                      "remaining-tests-4", "remaining-tests-5", "remaining-tests-6"):
            self.assertIn(shard, tests)
        self.assertIn("--init-script', '../.github/scripts/windows-coverage.init.gradle", tests)
        self.assertIn("WINDOWS_SHARD: ${{ matrix.shard }}", tests)
        junit_upload = tests.split("- name: Upload Windows JUnit results", 1)[1]
        self.assertIn("if: always()", junit_upload)
        self.assertIn("name: desktop-junit-windows-${{ matrix.shard }}", junit_upload)
        self.assertIn("path: |\n", junit_upload)
        self.assertIn("desktop/build/test-results/test/TEST-*.xml", junit_upload)
        self.assertIn("desktop/build/windows-diagnostics/**", junit_upload)
        shard_script = (REPOSITORY_ROOT / ".github/scripts/windows-coverage.init.gradle").read_text()
        self.assertIn("excludeTestsMatching(pattern)", shard_script)
        self.assertIn("remainderIndex", shard_script)

        self.assertIn("needs: [native-windows, native-windows-fptn, windows-test-compile]", package)
        linux_package = job_block(workflow, "linux-deb-build")
        self.assertIn("needs: [native-artifact-reuse, native-linux-test-runtimes, native-linux, native-linux-fptn]", linux_package)
        self.assertIn("pattern: native-linux-*", linux_package)
        self.assertIn("if: needs.native-artifact-reuse.result == 'success'", linux_package)
        self.assertIn("run-id: ${{ needs.native-artifact-reuse.outputs.source-run-id }}", linux_package)
        self.assertIn("github-token: ${{ github.token }}", linux_package)
        self.assertIn("pattern: native-windows-*", package)
        self.assertNotIn("windows-tests", package)
        self.assertIn("packageDistributionForCurrentOS", package)
        self.assertNotIn(" test packageDistributionForCurrentOS", package)
        self.assertIn("needs: [windows-tests, windows-service-package-contract, windows-package]", required)
        self.assertIn("always() && !cancelled()", required)
        self.assertIn("python -m unittest desktop.tests.test_windows_network_service_contract -v", contract)
        self.assertIn("command -v pwsh", contract)
        self.assertNotIn("needs:", contract)


class DesktopInstalledDebWorkflowTest(unittest.TestCase):
    def test_installed_deb_vpn_smoke_does_not_depend_on_jvm_tests(self):
        package = job_block(".github/workflows/desktop.yml", "linux-deb")
        kotlin = job_block(".github/workflows/desktop.yml", "desktop-kotlin-coverage")
        linux = job_block(".github/workflows/desktop.yml", "desktop-kotlin-tests")

        package = job_block(".github/workflows/desktop.yml", "linux-deb-build")
        self.assertIn("./gradlew -p desktop packageDistributionForCurrentOS", package)
        self.assertNotIn("desktop-kotlin-coverage", package)
        self.assertNotIn(":shared-routing-ui:jvmTest", package)
        self.assertNotIn("desktop test packageDistributionForCurrentOS", package)
        self.assertIn("tasks=(test :shared-routing-ui:jvmTest)", linux)
        self.assertIn("Generate and verify desktop JaCoCo report from completed tests", kotlin)
        self.assertIn("jacocoTestReport jacocoTestCoverageVerification -x test -x :shared-routing-ui:jvmTest", kotlin)

    def test_installed_deb_vpn_smoke_runs_full_lifecycle_in_isolated_namespace(self):
        smoke = (REPOSITORY_ROOT / "desktop/src/smoke/kotlin/ru/ozero/desktop/InstalledLinuxVpnLifecycleSmoke.kt").read_text(
            encoding="utf-8",
        )
        step = job_block(".github/workflows/desktop.yml", "linux-deb")
        main = (REPOSITORY_ROOT / "desktop/src/main/kotlin/ru/ozero/desktop/Main.kt").read_text(encoding="utf-8")

        self.assertIn("Verify installed Debian app connects, routes traffic, and restores the namespace", step)
        self.assertIn('ip netns add "$namespace"', step)
        self.assertIn('runuser -u "$caller"', step)
        self.assertIn("xvfb-run -a", step)
        self.assertIn("--linux-installed-vpn-smoke", step)
        self.assertIn("OZERO_INSTALLED_LINUX_VPN_LAUNCHER_EXIT", step)
        self.assertIn("OZERO_INSTALLED_LINUX_VPN_COMMAND_EXIT", step)
        self.assertIn("OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_FAILED type=", main)
        self.assertIn('OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_FAILED type=${failure.javaClass.name}', main)
        self.assertIn('message=$safeMessage', main)
        self.assertIn("SingboxDesktopConnection()", smoke)
        self.assertNotIn("engineFactoryOverride", smoke)
        self.assertIn("ControlledSocksUpstream", smoke)
        self.assertIn('reportStage("bundled-sing-box-connected")', smoke)
        self.assertIn('"Linux helper reported a failed operation"', smoke)
        self.assertIn('filter { it.className == "ozero.helper" }', smoke)
        self.assertIn('OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC=', smoke)
        self.assertIn('"helper-diagnostic-captured"', smoke)
        self.assertIn('diagnosticLogger = helperDiagnostics::record', smoke)
        self.assertIn("pkexecAuthorizationAvailable()", smoke)
        self.assertIn('"pkexec-authorization-unavailable"', smoke)
        self.assertIn("if (pkexecAuthorized)", smoke)
        self.assertIn('"/usr/bin/pkexec"', smoke)
        self.assertIn('if [[ "$command_status" -ne 0 ]]', step)
        self.assertIn("OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK", step)
        self.assertIn("desktop/tests/smoke_linux_deb_policy.py", step)
        self.assertIn("OZERO_INSTALLED_LINUX_POLICY_LAB_OK", step)
        self.assertIn("OZERO_INSTALLED_DIRECT_UDP_NFT_OK", step)
        self.assertIn("InstalledLinuxPolicyTunSmoke.requireIsolatedLab(dependencies)", smoke)
        self.assertIn("InstalledLinuxPolicyTunSmoke.exercise(dependencies)", smoke)
        for invariant in (
            "requireLoopbackOnlyNetworkNamespace(dependencies)",
            "connection.connectWithOutcome(profile)",
            "session.snapshot().diagnosticFailure",
            'reportStage("connect-failed")',
            "activeTunnelInterface()",
            'requestThroughTunnel(TEST_DESTINATION, "ipv4")',
            'requestThroughTunnel(TEST_DESTINATION_IPV6, "ipv6")',
            'reportStage("ipv4-marker-request-started")',
            'reportStage("ipv6-marker-request-started")',
            'reportStage("dns-request-started")',
            "repeat(CONNECTION_CYCLES)",
            "session.verifyDns(TEST_DESTINATION)",
            'reportStage("reconnect-and-cleanup-verified")',
            "connection.disconnect()",
            "val restoredNetwork = networkSnapshot(dependencies::ip)",
            "check(restoredNetwork == initialNetwork)",
            "val finalNetwork = networkSnapshot(dependencies::ip)",
            "check(finalNetwork == initialNetwork)",
            "networkSnapshotDifference(initialNetwork, restoredNetwork)",
            "networkSnapshotDifference(initialNetwork, finalNetwork)",
            "helper broker remained alive",
            "refuses external interfaces",
            "DirectProbeServer",
            'reportStage("tunnel-route-verified")',
            'val activeRouteIpv6 = dependencies.ip("-6", "route", "get", TEST_DESTINATION_IPV6)',
            'reportStage("ipv6-tunnel-route-verified")',
            'check(dependencies.ip("-4", "route", "get", TEST_DESTINATION).exitCode != 0)',
            'check(dependencies.ip("-6", "route", "get", TEST_DESTINATION_IPV6).exitCode != 0)',
            'reportStage("marker-traffic-through-tunnel-verified")',
            'reportStage("network-restoration-verified")',
            'reportStage("helper-process-exit-verified")',
            'reportStage("cleanup-verified")',
        ):
            with self.subTest(invariant=invariant):
                self.assertIn(invariant, smoke)

    def test_installed_deb_independent_smokes_run_after_neighbor_failure(self):
        job = job_block(".github/workflows/desktop.yml", "linux-deb")
        steps = job.split("\n      - name: ")
        self.assertIn("id: installed-deb", job)
        for name in (
            "Verify installed Debian app connects, routes traffic, and restores the namespace",
            "Verify installed Debian policy routing and DNS in isolated namespaces",
            "Verify installed Debian IPv6 blocking in isolated namespaces",
            "Verify installed Debian helper rollback in an isolated network namespace",
            "Verify installed WARP handshake, traffic and reconnect with an isolated local peer",
            "Verify GitHub HTTPS over installed WARP before and after reconnect",
            "Render installed ByeDPI settings in a constrained viewport",
            "Verify Debian upgrade and removal stop active VPN sessions",
            "Purge installed Debian package and verify removal",
        ):
            with self.subTest(step=name):
                matching = [step for step in steps if step.startswith(name + "\n")]
                self.assertEqual(len(matching), 1)
                self.assertIn("!cancelled()", matching[0])
                self.assertIn("steps.installed-deb.outcome == 'success'", matching[0])
                self.assertNotIn("continue-on-error", matching[0])
        self.assertEqual(job.count("desktop/tests/smoke_linux_deb_policy.py"), 1)
        ipv6_step = next(step for step in steps if step.startswith(
            "Verify installed Debian IPv6 blocking in isolated namespaces\n"
        ))
        self.assertIn("desktop/tests/smoke_linux_deb_ipv6_block.py", ipv6_step)
        self.assertIn("OZERO_INSTALLED_LINUX_IPV6_BLOCK_LAB_OK", ipv6_step)
        self.assertEqual(job.count("desktop/tests/smoke_linux_deb_ipv6_block.py"), 1)
        ipv6_smoke = (REPOSITORY_ROOT / (
            "desktop/src/smoke/kotlin/ru/ozero/desktop/InstalledLinuxIpv6BlockSmoke.kt"
        )).read_text(encoding="utf-8")
        lifecycle = (REPOSITORY_ROOT / (
            "desktop/src/smoke/kotlin/ru/ozero/desktop/InstalledLinuxVpnLifecycleSmoke.kt"
        )).read_text(encoding="utf-8")
        for invariant in (
            "repeat(2)", "ipv6Enabled = false", "check(!ports.udpRequest())",
            "ports.requireBlocked()", "ports.witnessCount() == accepted", "requirePhysicalPath(dependencies)",
            "override fun udpRequest() = InstalledLinuxIpv6BlockSmoke.udpRequest()",
            "override fun requireBlocked() = InstalledLinuxIpv6BlockSmoke.requireBlocked()",
            "override fun witnessCount() = InstalledLinuxIpv6BlockSmoke.witnessCount()",
            "override fun physicalPath() = requirePhysicalPath(dependencies)",
            "override fun connect() = runtime.connectWithOutcome(",
            "override fun disconnect(): Boolean = runtime.disconnect().get(60, TimeUnit.SECONDS)",
            "check(ports.disconnect())", "Physical IPv6 was not restored",
        ):
            with self.subTest(invariant=invariant):
                self.assertIn(invariant, ipv6_smoke)
        self.assertIn("InstalledLinuxIpv6BlockSmoke.exercise(dependencies)", lifecycle)
        self.assertIn("OZERO_INSTALLED_LINUX_IPV6_BLOCK_OK", lifecycle)

if __name__ == "__main__":
    unittest.main()
