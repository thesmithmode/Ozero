import importlib.machinery
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


STAGER_PATH = Path(__file__).resolve().parents[1] / "scripts" / "native" / "urnetwork-sdk" / "stage.py"
loader = importlib.machinery.SourceFileLoader("ozero_urnetwork_provider_stage", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class UrnetworkProviderSnapshotStagingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.sdk = Path(self.temp.name)
        (self.sdk / "cgo").mkdir()
        self.source = self.sdk / "connect_view_controller.go"
        self.original = (
            "\tgeneration uint64\n\t// providerGridPointList\n"
            "\tgeneration uint64\n\n\tsideLength\n"
            "\t\t\tgrid.generation = self.generation\n"
            "func (self *ConnectViewController) ConnectLocationChanged(location *ConnectLocation) {\n"
            "\tretainRemoteGrid := false\n\tselectedLocationChanged := false\n\tfunc() {\n"
            "\t\tself.stateLock.Lock()\n\t\tdefer self.stateLock.Unlock()\n"
        )
        self.source.write_text(self.original, encoding="utf-8")
        self.lock = json.loads((STAGER_PATH.parent / "lock.json").read_text(encoding="utf-8"))

    def test_snapshot_patch_binds_each_grid_to_its_destination_event(self):
        digest = stager.install_linux_provider_snapshot({"sdk": self.sdk}, self.lock)
        patched = self.source.read_text(encoding="utf-8")
        self.assertEqual(len(digest), 64)
        self.assertEqual(patched.count("\tozeroEpoch uint64"), 2)
        self.assertIn("grid.ozeroEpoch = self.ozeroEpoch", patched)
        self.assertIn("self.ozeroEpoch++", patched)
        for name in ("ozero_provider_ready.go", "ozero_provider_ready_test.go"):
            self.assertEqual((self.sdk / name).read_bytes(), (STAGER_PATH.parent / name).read_bytes())
        self.assertTrue((self.sdk / "cgo" / "ozero_provider_ready_cgo.go").is_file())
        with self.assertRaises(stager.StagingError):
            stager.install_linux_provider_snapshot({"sdk": self.sdk}, self.lock)

    def test_changed_source_and_revision_fail_before_writing(self):
        self.source.write_text(self.original.replace("grid.generation =", "grid.generation !="), encoding="utf-8")
        damaged = self.source.read_text(encoding="utf-8")
        with self.assertRaises(stager.StagingError):
            stager.install_linux_provider_snapshot({"sdk": self.sdk}, self.lock)
        self.assertEqual(damaged, self.source.read_text(encoding="utf-8"))
        self.source.write_text(self.original, encoding="utf-8")
        self.lock["upstream"]["sdk"]["commit"] = "other"
        with self.assertRaises(stager.StagingError):
            stager.install_linux_provider_snapshot({"sdk": self.sdk}, self.lock)
        self.assertEqual(self.original, self.source.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
