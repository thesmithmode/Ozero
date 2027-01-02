"""Check installed JaCoCo provenance and completeness without changing any thresholds."""
import hashlib
import json
import os
from pathlib import Path
import stat
import struct
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

import installed_linux_coverage as cov


def utf(value):
    data = value.encode()
    return len(data).to_bytes(2, "big") + data


def exec_data(session, class_id, name, probes=True):
    # JaCoCo execution format 0x1007; one actual one-bit probe is required.
    return (bytes.fromhex("01c0c01007") + b"\x10" + utf(session) + struct.pack(">qq", 1, 2) +
            b"\x11" + bytes.fromhex(class_id) + utf(name) + b"\x01" + bytes([int(probes)]))


class InstalledLinuxCoverageTest(unittest.TestCase):
    def write_handover(self, output, scenario, attempt):
        engine = "gfvpn" if scenario == "gfvpn-single-vmess-handover" else scenario.removesuffix("-handover")
        output.write(f"OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine={engine} "
                     "attempt=22345678-1234-4234-8234-123456789abc\n")
        for stage in ("RELEASED", "HTTPS_OK", "RESTORED", "CLEANUP"):
            output.write(f"OZERO_FIXTURE_HANDOVER_{stage} engine={engine} attempt={attempt}\n")

    def test_extended_scenarios_match_the_workflow_scope_and_require_ordered_handover(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertEqual(set(cov.required_scenarios()), cov.BASE_SCENARIOS)
        for environment in (
            {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/PC"},
            {"GITHUB_EVENT_NAME": "pull_request", "GITHUB_BASE_REF": "PC"},
        ):
            with patch.dict(os.environ, environment, clear=True):
                self.assertEqual(set(cov.required_scenarios()), set(cov.SCENARIOS))
        attempt = "12345678-1234-4234-8234-123456789abc"
        lines = ["OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine=warp "
                 "attempt=22345678-1234-4234-8234-123456789abc"] + [
            f"OZERO_FIXTURE_HANDOVER_{stage} engine=warp attempt={attempt}"
            for stage in ("RELEASED", "HTTPS_OK", "RESTORED", "CLEANUP")
        ]
        self.assertTrue(cov.handover_evidence(lines, "warp-handover"))
        self.assertFalse(cov.handover_evidence(lines[:-1], "warp-handover"))
        self.assertFalse(cov.handover_evidence(list(reversed(lines)), "warp-handover"))
        self.assertFalse(cov.handover_evidence(lines[1:] + lines[:1], "warp-handover"))
        self.assertFalse(cov.handover_evidence(lines[:-1] + [lines[-1].replace(attempt, "0" * 36)], "warp-handover"))
        self.assertFalse(cov.handover_evidence(lines, "opera-handover"))
        marker = cov.SCENARIOS["warp-handover"][1]
        completion = "OZERO_INSTALLED_COVERAGE_WORKLOAD_OK=warp-handover"
        self.assertTrue(cov.workload_evidence(lines + [marker, completion], "warp-handover", marker))
        self.assertFalse(cov.workload_evidence(lines + [marker], "warp-handover", marker))
        self.assertFalse(cov.workload_evidence(lines + [completion], "warp-handover", marker))
        self.assertFalse(cov.workload_evidence(lines + [marker, completion, completion], "warp-handover", marker))

    def test_gfvpn_tls_coverage_replays_have_distinct_exact_workload_ids(self):
        modes = {
            (True, False, True, False, False): "gfvpn-single-vmess",
            (False, False, False, True, False): "gfvpn-single-trojan",
            (False, False, False, False, True): "gfvpn-single-hysteria",
            (True, True, True, False, False): "gfvpn-single-vmess-handover",
            (True, False, False, False, False): "gfvpn-vmess-fixture",
        }
        with patch.dict(os.environ, {}, clear=True):
            for mode in modes:
                self.assertIsNone(cov.gfvpn_coverage_scenario(*mode))
            self.assertEqual(cov.gfvpn_coverage_scenario(False, False, False, False, False), "gfvpn-fixture")
            self.assertEqual(cov.gfvpn_coverage_scenario(False, True, False, False, False), "gfvpn-handover")
        with patch.dict(os.environ, {cov.ROOT_ENV: "/fixture"}, clear=True):
            self.assertEqual({mode: cov.gfvpn_coverage_scenario(*mode) for mode in modes}, modes)
            with self.assertRaisesRegex(RuntimeError, "Unsupported gfVPN TLS coverage workload"):
                cov.gfvpn_coverage_scenario(False, True, False, True, False)
        names = set(modes.values())
        self.assertTrue(names <= cov.SCENARIOS.keys())
        self.assertEqual(len({cov.SCENARIOS[name][0] for name in names}), 5)

    def test_tls_replays_keep_original_package_validation_and_exact_log_receipts(self):
        workflow = (Path(__file__).resolve().parents[2] / ".github/workflows/desktop.yml").read_text()
        steps = workflow.split("      - name: ")
        cases = {
            "gfvpn-single-vmess": ("Verify installed single gfVPN VMess WS TLS fixture policy HTTPS", "--single-vmess"),
            "gfvpn-single-trojan": ("Verify installed single gfVPN Trojan TLS fixture policy HTTPS", "--single-trojan"),
            "gfvpn-single-hysteria": (
                "Verify installed single gfVPN Hysteria2 TLS fixture policy HTTPS", "--single-hysteria"),
            "gfvpn-single-vmess-handover": (
                "Verify synthetic VPN handover and single gfVPN VMess policy HTTPS",
                "--single-vmess --handover-fixture"),
            "gfvpn-vmess-fixture": (
                "Verify GitHub HTTPS through installed gfVPN VMess WS TLS fixture policy TUN", "--vmess-fixture"),
        }
        collect_index = next(i for i, step in enumerate(steps)
                             if step.startswith("Collect genuine installed workload coverage"))
        for scenario, (label, flags) in cases.items():
            with self.subTest(scenario=scenario):
                bare_index = next(i for i, step in enumerate(steps) if step.startswith(label + "\n"))
                replay_index = next(i for i, step in enumerate(steps)
                                    if step.startswith("Replay installed TLS coverage workload " + scenario + "\n"))
                self.assertLess(bare_index, replay_index)
                self.assertLess(replay_index, collect_index)
                bare, replay = steps[bare_index], steps[replay_index]
                self.assertIn("sudo /usr/bin/python3", bare)
                self.assertNotIn(cov.ROOT_ENV, bare)
                self.assertIn(flags, bare)
                self.assertIn(flags, replay)
                self.assertIn('sudo env ' + cov.ROOT_ENV, replay)
                self.assertIn("set -Eeuo pipefail", replay)
                log, marker, _ = cov.SCENARIOS[scenario]
                self.assertIn(f'log="$RUNNER_TEMP/{log}"', replay)
                self.assertIn(f"grep -Fqx '{marker}'", replay)
                completion = f"OZERO_INSTALLED_COVERAGE_WORKLOAD_OK={scenario}"
                self.assertLess(replay.index("grep -Fqx"), replay.index(completion))

    def test_gfvpn_vmess_handover_requires_the_real_engine_and_exact_attempt(self):
        attempt = "12345678-1234-4234-8234-123456789abc"
        scenario = "gfvpn-single-vmess-handover"
        lines = ["OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine=gfvpn "
                 "attempt=22345678-1234-4234-8234-123456789abc"] + [
            f"OZERO_FIXTURE_HANDOVER_{stage} engine=gfvpn attempt={attempt}"
            for stage in ("RELEASED", "HTTPS_OK", "RESTORED", "CLEANUP")
        ]
        marker = "OZERO_GFVPN_SINGLE_VMESS_HTTPS_FIXTURE_OK"
        completion = "OZERO_INSTALLED_COVERAGE_WORKLOAD_OK=" + scenario
        self.assertTrue(cov.workload_evidence(lines + [marker, completion], scenario, marker))
        self.assertFalse(cov.workload_evidence(lines + [marker], scenario, marker))
        self.assertFalse(cov.workload_evidence(lines + [marker, completion, completion], scenario, marker))
        wrong_engine = [line.replace("engine=gfvpn ", "engine=vmess ") for line in lines]
        self.assertFalse(cov.workload_evidence(wrong_engine + [marker, completion], scenario, marker))
        wrong_attempt = lines[:-1] + [lines[-1].replace(attempt, "0" * 36)]
        self.assertFalse(cov.workload_evidence(wrong_attempt + [marker, completion], scenario, marker))

    def test_masque_coverage_replays_only_the_two_ordinary_transports(self):
        with patch.dict(os.environ, {}, clear=True):
            for transport in ("h2", "h3"):
                self.assertIsNone(cov.native_proxy_coverage_scenario("masque", transport, False, False))
                self.assertIsNone(cov.native_proxy_coverage_scenario("masque", transport, True, False))
        with patch.dict(os.environ, {cov.ROOT_ENV: "/fixture"}, clear=True):
            for transport in ("h2", "h3"):
                self.assertEqual(cov.native_proxy_coverage_scenario("masque", transport, False, False),
                                 f"masque-{transport}-fixture")
                self.assertIsNone(cov.native_proxy_coverage_scenario("masque", transport, True, False))
            with self.assertRaisesRegex(RuntimeError, "Unsupported native proxy coverage workload"):
                cov.native_proxy_coverage_scenario("masque", "auto", False, False)
            with self.assertRaisesRegex(RuntimeError, "Unsupported native proxy coverage workload"):
                cov.native_proxy_coverage_scenario("masque", "h2", False, True)
        for handover, automatic, scenario in (
            (False, False, "opera-fixture"), (True, False, "opera-handover"), (False, True, "opera-auto"),
        ):
            self.assertEqual(cov.native_proxy_coverage_scenario("opera", "", handover, automatic), scenario)

    def test_masque_receipts_require_exact_matching_verified_transport(self):
        for scenario, transport in cov.MASQUE_RECEIPT_TRANSPORTS.items():
            with self.subTest(scenario=scenario):
                marker = cov.SCENARIOS[scenario][1]
                completion = "OZERO_INSTALLED_COVERAGE_WORKLOAD_OK=" + scenario
                verified = cov.MASQUE_TRANSPORT_MARKER + transport
                other_transport = "H3" if transport == "H2" else "H2"
                other = cov.MASQUE_TRANSPORT_MARKER + other_transport
                other_marker = cov.SCENARIOS[f"masque-{other_transport.lower()}-fixture"][1]
                self.assertTrue(cov.workload_evidence([marker, verified, completion], scenario, marker))
                self.assertFalse(cov.workload_evidence([marker, completion], scenario, marker))
                self.assertFalse(cov.workload_evidence([marker, other, completion], scenario, marker))
                self.assertFalse(cov.workload_evidence([marker, verified, other, completion], scenario, marker))
                self.assertFalse(cov.workload_evidence([marker, verified, verified, completion], scenario, marker))
                self.assertFalse(cov.workload_evidence([marker, other_marker, verified, completion], scenario, marker))
                self.assertFalse(cov.workload_evidence([verified, completion], scenario, marker))

    def test_masque_replays_keep_original_transport_and_peer_lifetime(self):
        workflow = (Path(__file__).resolve().parents[2] / ".github/workflows/desktop.yml").read_text()
        steps = workflow.split("      - name: ")
        remove = next(i for i, step in enumerate(steps) if step.startswith("Remove isolated MASQUE HTTPS fixture peer"))
        for scenario, transport in cov.MASQUE_RECEIPT_TRANSPORTS.items():
            with self.subTest(scenario=scenario):
                bare_name = f"Verify public HTTPS through installed MASQUE {transport} policy TUN and fixture peer"
                bare_index = next(i for i, step in enumerate(steps) if step.startswith(bare_name + "\n"))
                replay_index = next(i for i, step in enumerate(steps)
                                    if step.startswith("Replay installed MASQUE coverage workload " + scenario + "\n"))
                self.assertLess(bare_index, replay_index)
                self.assertLess(replay_index, remove)
                bare, replay = steps[bare_index], steps[replay_index]
                self.assertEqual(bare.splitlines()[1:5], replay.splitlines()[1:5])
                self.assertIn("--transport " + transport.lower(), bare)
                self.assertIn("--transport " + transport.lower(), replay)
                self.assertNotIn("--handover-fixture", replay)
                self.assertNotIn(cov.ROOT_ENV, bare)
                self.assertIn("sudo env " + cov.ROOT_ENV, replay)
                self.assertIn("set -Eeuo pipefail", replay)
                log, marker, _ = cov.SCENARIOS[scenario]
                self.assertIn(f'log="$RUNNER_TEMP/{log}"', replay)
                completion = f"OZERO_INSTALLED_COVERAGE_WORKLOAD_OK={scenario}"
                for required in (marker, cov.MASQUE_TRANSPORT_MARKER + transport):
                    self.assertLess(replay.index(f"grep -Fqx '{required}'"), replay.index(completion))

    @patch.dict(os.environ, {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/PC"})
    def test_collect_requires_completed_outer_workloads_and_matching_handover(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            root, logs, receipt = base / "root", base / "logs", base / "receipt"
            (root / "data").mkdir(parents=True)
            logs.mkdir()
            receipt.mkdir()
            manifest = {}
            attempt = "12345678-1234-4234-8234-123456789abc"
            for scenario, (log, marker, class_name) in cov.SCENARIOS.items():
                name = cov.PREFIX + class_name
                identity = cov.class_receipt(bytes.fromhex("cafebabe0000003d") + name.encode())
                manifest[name + ".class"] = identity
                (root / "data" / (scenario + ".exec")).write_bytes(
                    exec_data(scenario, identity["jacoco_id"], name)
                )
                with (logs / log).open("a") as output:
                    output.write(marker + "\n")
                    if scenario not in cov.BASE_SCENARIOS:
                        output.write("OZERO_INSTALLED_COVERAGE_WORKLOAD_OK=" + scenario + "\n")
                    if scenario.startswith("fptn-"):
                        output.write("OZERO_INSTALLED_FPTN_NATIVE_TUN_FIXTURE_HTTPS_OK\n")
                    if scenario in cov.MASQUE_RECEIPT_TRANSPORTS:
                        output.write(cov.MASQUE_TRANSPORT_MARKER + cov.MASQUE_RECEIPT_TRANSPORTS[scenario] + "\n")
                    if scenario.endswith("-handover"):
                        self.write_handover(output, scenario, attempt)
            with (logs / cov.POLICY_LOG).open("a") as output:
                output.write("OZERO_INSTALLED_LINUX_POLICY_LAB_OK\n" * 3)
            cov.write_json(receipt / "classes.json", manifest)
            missing = logs / cov.SCENARIOS["warp-handover"][0]
            original = missing.read_text()
            missing.write_text(original.replace("OZERO_INSTALLED_COVERAGE_WORKLOAD_OK=warp-handover\n", ""))
            with patch.object(cov, "validated_root", return_value=root):
                with self.assertRaisesRegex(RuntimeError, "warp-handover"):
                    cov.collect(root, logs, receipt)
                self.assertFalse((receipt / "completed.json").exists())
                missing.write_text(original)
                policy = logs / cov.POLICY_LOG
                policy_original = policy.read_text()
                policy.write_text(policy_original.replace("OZERO_INSTALLED_DIRECT_UDP_NFT_OK\n", ""))
                with self.assertRaisesRegex(RuntimeError, "Direct UDP nft workload"):
                    cov.collect(root, logs, receipt)
                policy.write_text(policy_original)
                tls_scenario = "gfvpn-single-hysteria"
                tls_exec = root / "data" / (tls_scenario + ".exec")
                original_exec = tls_exec.read_bytes()
                tls_exec.unlink()
                with self.assertRaisesRegex(RuntimeError, "missing or unexpected workload"):
                    cov.collect(root, logs, receipt)
                self.assertFalse((receipt / "completed.json").exists())
                tls_exec.write_bytes(original_exec)
                tls_log = logs / cov.SCENARIOS[tls_scenario][0]
                original_log = tls_log.read_text()
                tls_log.write_text(original_log + cov.SCENARIOS[tls_scenario][1] + "\n")
                with self.assertRaisesRegex(RuntimeError, tls_scenario):
                    cov.collect(root, logs, receipt)
                self.assertFalse((receipt / "completed.json").exists())
                tls_log.write_text(original_log)
                name = cov.PREFIX + cov.SCENARIOS[tls_scenario][2]
                identity = manifest[name + ".class"]["jacoco_id"]
                tls_exec.write_bytes(exec_data("gfvpn-single-trojan", identity, name))
                with self.assertRaisesRegex(RuntimeError, "session identity"):
                    cov.collect(root, logs, receipt)
                self.assertFalse((receipt / "completed.json").exists())
                tls_exec.write_bytes(original_exec)
                cov.collect(root, logs, receipt)
            self.assertEqual(set(json.loads((receipt / "completed.json").read_text())), set(cov.SCENARIOS))

    def test_exact_java_opts_and_no_silent_reuse(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertEqual(cov.java_environment(1001, "fptn"), [])
            self.assertEqual(cov.java_environment(1001, "fptn", "-Djava.io.tmpdir=/private/noexec"),
                             ["JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/private/noexec"])
        with tempfile.TemporaryDirectory() as directory, patch.object(cov, "validated_root", return_value=Path(directory)):
            (Path(directory) / "data").mkdir()
            with patch.dict(os.environ, {cov.ROOT_ENV: directory}):
                option = cov.java_environment(1001, "fptn", "-Djava.io.tmpdir=/private/noexec")[0]
                self.assertIn("-Djava.io.tmpdir=/private/noexec -Xbootclasspath/a:", option)
                self.assertNotIn("-javaagent:", option)
                self.assertIn("-Djacoco-agent.append=false -Djacoco-agent.sessionid=fptn", option)
                (Path(directory) / "data/fptn.exec").touch()
                with self.assertRaisesRegex(RuntimeError, "reuse"):
                    cov.java_environment(1001, "fptn")

    def test_workspace_requires_trusted_paths_ownership_modes_and_agent_digest(self):
        root = Path("/var/tmp/ozero-installed-coverage.a1B2c3")
        agent = root / "agent.jar"
        data = root / "data"
        overlay = root / "overlay"
        private_uid = 1001
        trusted = {
            root: dict(st_mode=stat.S_IFDIR | 0o755, st_uid=0),
            agent: dict(st_mode=stat.S_IFREG | 0o444, st_uid=0, st_nlink=1),
            data: dict(st_mode=stat.S_IFDIR | 0o700, st_uid=private_uid),
            overlay: dict(st_mode=stat.S_IFDIR | 0o755, st_uid=0),
        }
        entries = trusted.copy()
        with patch.object(Path, "resolve", autospec=True, return_value=root) as resolve, \
                patch.object(Path, "lstat", autospec=True,
                             side_effect=lambda path: SimpleNamespace(**entries[path])) as lstat, \
                patch.object(cov, "sha256", return_value=cov.AGENT_SHA256) as digest:
            self.assertEqual(cov.validated_root(root, private_uid), root)
            resolve.assert_called_once_with(root, strict=True)
            digest.assert_called_once_with(agent)
            lstat.reset_mock()
            resolve.return_value = root.with_name("ozero-installed-coverage.z9Y8x7")
            with self.assertRaisesRegex(RuntimeError, "Unexpected installed coverage workspace"):
                cov.validated_root(root, private_uid)
            lstat.assert_not_called()
            resolve.return_value = root
            for path, replacement in ((root, {"st_uid": 1}),
                                      (agent, {"st_nlink": 2}),
                                      (agent, {"st_mode": stat.S_IFLNK | 0o444}),
                                      (data, {"st_mode": stat.S_IFDIR | 0o755})):
                with self.subTest(path=path, replacement=replacement):
                    entries[path] = dict(trusted[path], **replacement)
                    digest.reset_mock()
                    with self.assertRaisesRegex(RuntimeError, "private output workspace is not trusted"):
                        cov.validated_root(root, private_uid)
                    digest.assert_not_called()
                    entries[path] = trusted[path]
            digest.return_value = "wrong"
            with self.assertRaisesRegex(RuntimeError, "private output workspace is not trusted"):
                cov.validated_root(root, private_uid)
            digest.return_value = cov.AGENT_SHA256
            entries[overlay] = dict(trusted[overlay], st_mode=stat.S_IFDIR | 0o777)
            with self.assertRaisesRegex(RuntimeError, "overlay is not trusted"):
                cov.validated_root(root, private_uid)

    def test_offline_overlay_preserves_exact_resources_and_entry_identities(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            original, instrumented = base / "app", base / "instrumented"
            original.mkdir()
            instrumented.mkdir()
            for name in ("Ozero Desktop-a.jar", "shared-routing-ui-jvm-b.jar"):
                for directory, bytecode in ((original, b"original"), (instrumented, b"instrumented")):
                    with zipfile.ZipFile(directory / name, "w") as jar:
                        jar.writestr("ru/ozero/Test.class", bytecode)
                        jar.writestr("native/runtime", b"exact native bytes")
            receipt = cov.verify_instrumented_jars(original, instrumented)
            self.assertEqual(len(receipt), 2)
            self.assertTrue(all(value["package"] != value["instrumented"] for value in receipt.values()))
            with zipfile.ZipFile(instrumented / "Ozero Desktop-a.jar", "w") as jar:
                jar.writestr("ru/ozero/Test.class", b"instrumented")
                jar.writestr("native/runtime", b"changed native bytes")
            with self.assertRaisesRegex(RuntimeError, "changed a package resource"):
                cov.verify_instrumented_jars(original, instrumented)

    def test_no_overlay_mount_without_explicit_ci_workspace(self):
        with patch.dict(os.environ, {}, clear=True), patch.object(cov.subprocess, "run") as run:
            cov.mount_offline_instrumentation(1001)
            run.assert_not_called()
        with patch.dict(os.environ, {cov.ROOT_ENV: "/var/tmp/unused"}), \
                patch.object(cov.os, "geteuid", return_value=0), patch.object(cov.os, "getpid", return_value=1234), \
                patch.object(cov.subprocess, "run") as run:
            with self.assertRaisesRegex(RuntimeError, "isolated root lab"):
                cov.mount_offline_instrumentation(1001)
            run.assert_not_called()

    def test_class_manifest_proves_every_same_byte_and_class_id(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            app, classes = base / "app", base / "classes"
            app.mkdir()
            classes.mkdir()
            name = "ru/ozero/desktop/Fake.class"
            data = bytes.fromhex("cafebabe0000003d") + b"synthetic class bytes"
            for file, entries in (
                ("Ozero Desktop-a.jar", {name: data}),
                ("shared-routing-ui-jvm-b.jar", {"ru/ozero/Other.class": data + b"x"}),
            ):
                with zipfile.ZipFile(app / file, "w") as jar:
                    for entry, value in entries.items():
                        jar.writestr(entry, value)
                        path = classes / entry
                        path.parent.mkdir(parents=True, exist_ok=True)
                        path.write_bytes(value)
            manifest = cov.package_class_manifest(app)
            self.assertEqual(manifest, cov.compiled_class_manifest([classes]))
            self.assertEqual(manifest[name]["sha256"], hashlib.sha256(data).hexdigest())
            self.assertEqual(len(manifest[name]["jacoco_id"]), 16)
            (classes / name).write_bytes(data + b"changed")
            self.assertNotEqual(manifest, cov.compiled_class_manifest([classes]))

    def test_genuine_positive_probe_and_exact_session_are_both_required(self):
        name = cov.PREFIX + cov.SCENARIOS["fptn"][2]
        identifier = "0123456789abcdef"
        manifest = {name + ".class": {"jacoco_id": identifier}}
        expected = exec_data("fptn", identifier, name)
        hits = cov.executed_classes(expected, "fptn")
        cov.verify_hit_identity(hits, manifest, name)
        for payload in (exec_data("fptn", identifier, name, False),
                        exec_data("fptn", "1123456789abcdef", name),
                        exec_data("fptn", identifier, name + "Other")):
            with self.subTest(payload=payload), self.assertRaises(RuntimeError):
                cov.verify_hit_identity(cov.executed_classes(payload, "fptn"), manifest, name)
        for payload in (expected[:-1], expected + b"\xff", exec_data("foreign", identifier, name)):
            with self.subTest(payload=payload), self.assertRaises(RuntimeError):
                cov.executed_classes(payload, "fptn")

    def test_failed_workload_diagnostics_preserve_only_exact_probes_and_never_satisfy_the_gate(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            root, logs, receipt = base / "root", base / "logs", base / "captured"
            (root / "data").mkdir(parents=True)
            logs.mkdir()
            receipt.mkdir()
            classes = base / "classes"
            classes.mkdir()
            origin = {"run_id": "1", "workflow_sha": "a" * 40, "checkout_sha": "b" * 40}
            manifest = {}
            for scenario in ("fptn", "policy-gfvpn", "ipv6-block"):
                log, marker, class_name = cov.SCENARIOS[scenario]
                name = cov.PREFIX + class_name
                class_path = classes / (name + ".class")
                class_path.parent.mkdir(parents=True, exist_ok=True)
                class_path.write_bytes(bytes.fromhex("cafebabe0000003d") + name.encode())
                identity = cov.class_receipt(class_path.read_bytes())
                manifest[name + ".class"] = identity
                data = exec_data(scenario, identity["jacoco_id"], name, probes=scenario != "ipv6-block")
                (root / "data" / (scenario + ".exec")).write_bytes(data)
                if scenario != "fptn":
                    (logs / log).write_text(marker + "\n")
            # Unknown files and non-regular expected paths never enter the diagnostic artifact.
            (root / "data" / "unexpected.exec").write_bytes(b"not coverage")
            (root / "data" / "policy-ordinary.exec").symlink_to(root / "data" / "fptn.exec")
            cov.write_json(receipt / "origin.json", {**origin, "package_sha256": "c" * 64})
            cov.write_json(receipt / "classes.json", manifest)
            target = base / "diagnostic"
            with patch.object(cov, "origin", return_value=origin), patch.object(cov, "validated_root", return_value=root):
                with self.assertRaisesRegex(RuntimeError, "missing or unexpected workload"):
                    cov.collect(root, logs, receipt)
                cov.diagnose(root, logs, receipt, target)
                report = json.loads((target / "diagnostic-only.json").read_text())
                self.assertFalse(report["eligible_for_gate"])
                self.assertEqual(report["workloads"]["fptn"]["probe"], "verified")
                self.assertFalse(report["workloads"]["fptn"]["traffic_marker_present"])
                self.assertTrue(report["workloads"]["policy-gfvpn"]["traffic_marker_present"])
                self.assertEqual(report["workloads"]["ipv6-block"]["probe"], "invalid")
                self.assertEqual(report["workloads"]["policy-ordinary"]["probe"], "invalid")
                self.assertEqual(report["workloads"]["policy-groups"]["probe"], "missing")
                self.assertEqual({p.name for p in target.glob("*.exec")}, {"fptn.exec", "policy-gfvpn.exec"})
                self.assertFalse((target / "completed.json").exists())
                for scenario in ("fptn", "policy-gfvpn"):
                    self.assertEqual((target / (scenario + ".exec")).read_bytes(),
                                     (root / "data" / (scenario + ".exec")).read_bytes())
                with self.assertRaises(FileNotFoundError):
                    cov.verify(target, base / "verified", [classes])
                self.assertFalse((base / "verified").exists())

    @patch.dict(os.environ, {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/PC"})
    def test_aggregate_requires_complete_same_origin_same_class_real_receipt(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            classes, receipt = base / "classes", base / "receipt"
            classes.mkdir()
            receipt.mkdir()
            origin = {"run_id": "1", "workflow_sha": "a" * 40, "checkout_sha": "b" * 40}
            manifest = {}
            completed = {}
            for scenario, (_, _, class_name) in cov.SCENARIOS.items():
                name = cov.PREFIX + class_name
                class_path = classes / (name + ".class")
                class_path.parent.mkdir(parents=True, exist_ok=True)
                class_path.write_bytes(bytes.fromhex("cafebabe0000003d") + name.encode())
                identity = cov.class_receipt(class_path.read_bytes())
                manifest[name + ".class"] = identity
                data = exec_data(scenario, identity["jacoco_id"], name)
                (receipt / (scenario + ".exec")).write_bytes(data)
                completed[scenario] = hashlib.sha256(data).hexdigest()
            cov.write_json(receipt / "origin.json", {**origin, "package_sha256": "c" * 64})
            cov.write_json(receipt / "classes.json", manifest)
            cov.write_json(receipt / "completed.json", completed)
            with patch.object(cov, "origin", return_value=origin):
                output = base / "verified"
                cov.verify(receipt, output, [classes])
                self.assertEqual({p.name for p in output.iterdir()},
                                 {name + ".exec" for name in cov.SCENARIOS} | {"origin.json", "completed.json"})
                self.assertEqual(json.loads((output / "origin.json").read_text()),
                                 {**origin, "package_sha256": "c" * 64})
                self.assertEqual(json.loads((output / "completed.json").read_text()), completed)
                for scenario, digest in completed.items():
                    self.assertEqual(hashlib.sha256((output / (scenario + ".exec")).read_bytes()).hexdigest(),
                                     digest)
                for variant in ("missing", "foreign_origin", "class_bytes", "false_workload"):
                    with self.subTest(variant=variant):
                        self.prepare_invalid_receipt(receipt, variant, origin, manifest, completed)
                        self.assert_rejected_receipt(base, variant, receipt, classes)

    def prepare_invalid_receipt(self, receipt, variant, origin, manifest, completed):
        cov.write_json(receipt / "origin.json", {**origin, "package_sha256": "c" * 64})
        cov.write_json(receipt / "classes.json", manifest)
        cov.write_json(receipt / "completed.json", completed)
        if variant == "missing":
            cov.write_json(receipt / "completed.json", {k: v for k, v in completed.items() if k != "fptn"})
        elif variant == "foreign_origin":
            cov.write_json(receipt / "origin.json", {**origin, "run_id": "2", "package_sha256": "c" * 64})
        elif variant == "class_bytes":
            first = next(iter(manifest))
            cov.write_json(receipt / "classes.json", {**manifest, first: {"sha256": "0" * 64}})
        else:
            cov.write_json(receipt / "completed.json", {**completed, "fptn": "0" * 64})

    def assert_rejected_receipt(self, base, variant, receipt, classes):
        destination = base / variant
        with self.assertRaises(RuntimeError):
            cov.verify(receipt, destination, [classes])
        self.assertFalse(destination.exists())


if __name__ == "__main__":
    unittest.main()
