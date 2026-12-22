import importlib.machinery
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


STAGER_PATH = Path(__file__).resolve().parents[1] / "scripts" / "native" / "urnetwork-sdk" / "stage.py"
loader = importlib.machinery.SourceFileLoader("ozero_urnetwork_dns_stage", str(STAGER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class UrnetworkBootstrapDnsStagingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.sources = {"connect": self.root}
        self.lock = json.loads((STAGER_PATH.parent / "lock.json").read_text(encoding="utf-8"))
        self.source = self.root / "net_http_doh_bootstrap.go"
        self.original = 'package connect\nimport (\n\t"strings"\n)\n' + stager.BOOTSTRAP_DNS_ORIGINAL
        self.source.write_text(self.original, encoding="utf-8")
        (self.root / "net_http_doh.go").write_text(
            "bootstrapPlainDnsName( bootstrapPlainDnsName( self.bootstrapLookupIP(", encoding="utf-8"
        )

    def test_patch_is_limited_and_reapplication_fails_closed(self):
        digest = stager.disable_bootstrap_plain_dns(self.sources, self.lock)
        expected = self.original.replace(stager.BOOTSTRAP_DNS_ORIGINAL, stager.BOOTSTRAP_DNS_REPLACEMENT)
        expected = expected.replace('\t"strings"\n', "")
        self.assertEqual(self.source.read_text(encoding="utf-8"), expected)
        self.assertEqual(len(digest), 64)
        with self.assertRaises(stager.StagingError):
            stager.disable_bootstrap_plain_dns(self.sources, self.lock)

    def test_rejects_changed_pin_source_and_callers(self):
        self.lock["upstream"]["buildSourceLock"]["sdkLocalReplacementOverrides"]["connect"]["commit"] = "other"
        with self.assertRaises(stager.StagingError):
            stager.disable_bootstrap_plain_dns(self.sources, self.lock)
        self.lock["upstream"]["buildSourceLock"]["sdkLocalReplacementOverrides"]["connect"]["commit"] = (
            stager.BOOTSTRAP_DNS_CONNECT_COMMIT
        )
        self.source.write_text(self.original.replace("strings.HasSuffix", "strings.HasPrefix"), encoding="utf-8")
        with self.assertRaises(stager.StagingError):
            stager.disable_bootstrap_plain_dns(self.sources, self.lock)
        self.source.write_text(self.original, encoding="utf-8")
        (self.root / "net_http_doh.go").write_text("unexpected caller", encoding="utf-8")
        with self.assertRaises(stager.StagingError):
            stager.disable_bootstrap_plain_dns(self.sources, self.lock)
        self.assertEqual(self.source.read_text(encoding="utf-8"), self.original)

    def test_dns_overlay_excludes_upstream_tests_without_editing_them(self):
        native = self.root / "input" / "ozero_bootstrap_dns_test.go"
        native.parent.mkdir()
        native.write_text("package connect\n", encoding="utf-8")
        upstream = self.root / "upstream_test.go"
        external = self.root / "external_test.go"
        upstream.write_text("package connect\nfunc TestMain() {}\n", encoding="utf-8")
        external.write_text("package connect_test\n", encoding="utf-8")
        overlay = stager.dns_test_overlay(self.root, self.root / "input", native)
        replacements = json.loads(overlay.read_text(encoding="utf-8"))["Replace"]
        self.assertEqual(set(replacements), {str(upstream.resolve()), str(external.resolve())})
        self.assertEqual(Path(replacements[str(upstream.resolve())]).read_text(), "package connect\n")
        self.assertIn("TestMain", upstream.read_text(encoding="utf-8"))
        with self.assertRaises(stager.StagingError):
            stager.dns_test_overlay(self.root, self.root / "input", native)
