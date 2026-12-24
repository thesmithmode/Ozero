"""Check installed JaCoCo provenance and completeness without changing any thresholds."""
import hashlib
import os
from pathlib import Path
import struct
import tempfile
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
    def test_exact_java_opts_and_no_silent_reuse(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertEqual(cov.java_environment(1001, "fptn"), [])
            self.assertEqual(cov.java_environment(1001, "fptn", "-Djava.io.tmpdir=/private/noexec"),
                             ["JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/private/noexec"])
        with tempfile.TemporaryDirectory() as directory, patch.object(cov, "validated_root", return_value=Path(directory)):
            (Path(directory) / "data").mkdir()
            with patch.dict(os.environ, {cov.ROOT_ENV: directory}):
                option = cov.java_environment(1001, "fptn", "-Djava.io.tmpdir=/private/noexec")[0]
                self.assertIn("-Djava.io.tmpdir=/private/noexec -javaagent:", option)
                self.assertIn("append=false,includes=ru.ozero.*,sessionid=fptn", option)
                (Path(directory) / "data/fptn.exec").touch()
                with self.assertRaisesRegex(RuntimeError, "reuse"):
                    cov.java_environment(1001, "fptn")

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
                self.assertEqual({p.name for p in output.iterdir()}, {name + ".exec" for name in cov.SCENARIOS})
                for variant in ("missing", "foreign_origin", "class_bytes", "false_workload"):
                    with self.subTest(variant=variant):
                        # Restore exact receipt before each independent failure.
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
                        destination = base / variant
                        with self.assertRaises(RuntimeError):
                            cov.verify(receipt, destination, [classes])
                        self.assertFalse(destination.exists())


if __name__ == "__main__":
    unittest.main()
