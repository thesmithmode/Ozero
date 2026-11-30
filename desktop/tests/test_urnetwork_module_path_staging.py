import importlib.machinery
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


STAGER_PATH = Path(__file__).resolve().parents[1] / "scripts" / "native" / "urnetwork-sdk" / "stage.py"
loader = importlib.machinery.SourceFileLoader("ozero_urnetwork_stage", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class UrnetworkModulePathStagingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        root = Path(self.temp.name)
        self.sdk = root / "sdk"
        self.connect = root / "connect"
        (self.sdk / "cgo").mkdir(parents=True)
        self.connect.mkdir()
        self.sources = {"sdk": self.sdk, "connect": self.connect}
        self.lock = json.loads(
            (STAGER_PATH.parent / "lock.json").read_text(encoding="utf-8")
        )
        self.write_module_file(self.sdk / "go.mod", "../")
        self.write_module_file(self.sdk / "cgo/go.mod", "../../")
        self.write_module_file(self.connect / "go.mod", "../")
        (self.sdk / "sdk.go").write_text(
            'package sdk\nimport "github.com/urnetwork/glog"\n', encoding="utf-8"
        )
        (self.connect / "connect.go").write_text(
            'package connect\nimport quic "github.com/urnetwork/quic-go"\n', encoding="utf-8"
        )

    def tearDown(self):
        self.temp.cleanup()

    @staticmethod
    def write_module_file(path, relative_prefix):
        path.write_text(
            "module example.test/module\n\n"
            "require (\n"
            "\tgithub.com/urnetwork/glog v0.0.0\n"
            "\tgithub.com/urnetwork/quic-go v0.0.0 // indirect\n"
            ")\n\n"
            f"replace github.com/urnetwork/glog => {relative_prefix}glog\n"
            f"replace github.com/urnetwork/quic-go => {relative_prefix}quic-go\n",
            encoding="utf-8",
        )

    def test_patches_all_sdk_and_connect_modules_to_one_canonical_path(self):
        patch_hash = stager.apply_sdk_module_path_compatibility_patch(self.sources, self.lock)

        self.assertEqual(len(patch_hash), 64)
        expected_replacements = {
            self.sdk / "go.mod": ("../glog", "../quic-go"),
            self.sdk / "cgo/go.mod": ("../../glog", "../../quic-go"),
            self.connect / "go.mod": ("../glog", "../quic-go"),
        }
        for path, (glog_path, quic_path) in expected_replacements.items():
            contents = path.read_text(encoding="utf-8")
            self.assertIn("github.com/urnetwork/glog/v2026 v2026.0.0", contents)
            self.assertIn("github.com/urnetwork/quic-go/v2026 v2026.0.0", contents)
            self.assertIn(f"replace github.com/urnetwork/glog/v2026 => {glog_path}", contents)
            self.assertIn(f"replace github.com/urnetwork/quic-go/v2026 => {quic_path}", contents)
            self.assertNotRegex(contents, r"github\.com/urnetwork/glog(?!/v2026)")
            self.assertNotRegex(contents, r"github\.com/urnetwork/quic-go(?!/v2026)")

        self.assertIn("github.com/urnetwork/glog/v2026", (self.sdk / "sdk.go").read_text())
        self.assertIn("github.com/urnetwork/quic-go/v2026", (self.connect / "connect.go").read_text())

        self.assertEqual(
            stager.apply_sdk_module_path_compatibility_patch(self.sources, self.lock),
            patch_hash,
        )

    def test_rejects_a_replacement_outside_the_locked_source_tree(self):
        path = self.connect / "go.mod"
        path.write_text(
            path.read_text(encoding="utf-8").replace("=> ../glog", "=> ../untrusted-glog"),
            encoding="utf-8",
        )
        with self.assertRaises(stager.StagingError):
            stager.apply_sdk_module_path_compatibility_patch(self.sources, self.lock)


if __name__ == "__main__":
    unittest.main()
