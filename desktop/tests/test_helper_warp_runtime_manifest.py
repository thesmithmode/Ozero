import hashlib
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import stat
import types
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_warp_manifest", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


GO_BINARY = b"amneziawg-go runtime"
AWG_BINARY = b"awg tools runtime"
GO_HASH = hashlib.sha256(GO_BINARY).hexdigest()
AWG_HASH = hashlib.sha256(AWG_BINARY).hexdigest()


def manifest(**overrides):
    result = {
        "runtime": "AmneziaWG",
        "target": "linux-x86_64",
        "source_commit": helper.AWG_GO_COMMIT,
        "go_version": helper.AWG_GO_VERSION,
        "tools_source_commit": helper.AWG_TOOLS_COMMIT,
        "amneziawg_go_sha256": GO_HASH,
        "awg_tools_sha256": AWG_HASH,
    }
    result.update(overrides)
    return json.dumps(result).encode("utf-8")


def manifest_info(raw, mode=stat.S_IFREG | 0o644, uid=0):
    return types.SimpleNamespace(st_mode=mode, st_uid=uid, st_size=len(raw))


class HelperWarpRuntimeManifestTest(unittest.TestCase):
    def validate_with_manifest(self, raw, metadata=None, binary_hashes=(GO_HASH, AWG_HASH)):
        metadata = metadata or manifest_info(raw)
        with mock.patch.object(helper.os, "open", return_value=7), \
                mock.patch.object(helper.os, "fstat", return_value=metadata), \
                mock.patch.object(helper.os, "fdopen", return_value=io.BytesIO(raw)), \
                mock.patch.object(helper.os, "close"), \
                mock.patch.object(helper, "validate_installed_file") as installed, \
                mock.patch.object(helper, "validate_no_file_capabilities") as capabilities, \
                mock.patch.object(helper, "file_sha256", side_effect=binary_hashes):
            helper.validate_warp_runtime()
        self.assertEqual(2, installed.call_count)
        self.assertEqual(2, capabilities.call_count)

    def test_valid_manifest_pins_both_linux_binaries_and_source_revisions(self):
        self.validate_with_manifest(manifest())

    def test_manifest_open_and_file_metadata_must_be_trusted(self):
        with mock.patch.object(helper.os, "open", side_effect=OSError("missing")), \
                self.assertRaisesRegex(helper.HelperError, "manifest is unavailable"):
            helper.validate_warp_runtime()

        raw = manifest()
        for metadata in (
            manifest_info(raw, mode=stat.S_IFDIR | 0o755),
            manifest_info(raw, uid=1000),
            manifest_info(raw, mode=stat.S_IFREG | 0o666),
            types.SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_uid=0, st_size=16385),
        ):
            with self.subTest(metadata=metadata), \
                    mock.patch.object(helper.os, "open", return_value=7), \
                    mock.patch.object(helper.os, "fstat", return_value=metadata), \
                    mock.patch.object(helper.os, "close"), \
                    self.assertRaisesRegex(helper.HelperError, "manifest is not trusted"):
                helper.validate_warp_runtime()

    def test_manifest_revisions_hashes_and_binary_digests_must_match_pins(self):
        invalid_manifests = (
            (manifest(runtime="other"), "source revisions are unsupported"),
            (manifest(target="linux-arm64"), "source revisions are unsupported"),
            (manifest(source_commit="0" * 40), "source revisions are unsupported"),
            (manifest(go_version="go1.0"), "source revisions are unsupported"),
            (manifest(tools_source_commit="0" * 40), "source revisions are unsupported"),
            (manifest(amneziawg_go_sha256=1), "binary hashes are invalid"),
            (manifest(amneziawg_go_sha256="bad"), "binary hashes are invalid"),
            (manifest(awg_tools_sha256="BAD"), "binary hashes are invalid"),
        )
        for raw, message in invalid_manifests:
            with self.subTest(message=message), self.assertRaisesRegex(helper.HelperError, message):
                self.validate_with_manifest(raw)

        for binary_hashes in (("0" * 64, AWG_HASH), (GO_HASH, "0" * 64)):
            with self.subTest(binary_hashes=binary_hashes), \
                    self.assertRaisesRegex(helper.HelperError, "hash did not match"):
                self.validate_with_manifest(manifest(), binary_hashes=binary_hashes)

    def test_manifest_json_must_be_bounded_and_well_formed(self):
        for raw in (b"not-json", b"x" * 16385):
            metadata = types.SimpleNamespace(
                st_mode=stat.S_IFREG | 0o644, st_uid=0, st_size=min(len(raw), 16384),
            )
            expected = "too large" if len(raw) > 16384 else "invalid"
            with self.subTest(size=len(raw)), \
                    mock.patch.object(helper.os, "open", return_value=7), \
                    mock.patch.object(helper.os, "fstat", return_value=metadata), \
                    mock.patch.object(helper.os, "fdopen", return_value=io.BytesIO(raw)), \
                    mock.patch.object(helper.os, "close"), \
                    self.assertRaisesRegex(helper.HelperError, expected):
                helper.validate_warp_runtime()


if __name__ == "__main__":
    unittest.main()
