import hashlib
import http.client
import importlib.util
import io
import tempfile
import unittest
from pathlib import Path
from unittest import mock


STAGE_PATH = Path(__file__).resolve().parents[1] / "scripts/native/opera/stage.py"
SPEC = importlib.util.spec_from_file_location("opera_stage", STAGE_PATH)
stage = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(stage)


class InterruptedResponse(io.BytesIO):
    def read(self, size=-1):
        if self.tell():
            raise http.client.IncompleteRead(b"partial")
        return super().read(size)


class OperaStageTest(unittest.TestCase):
    def test_retries_incomplete_download_with_fresh_file_and_digest(self):
        payload = b"pinned Opera asset"
        specification = {
            "asset_name": "opera-proxy",
            "asset_url": "https://example.invalid/opera-proxy",
            "asset_size": len(payload),
            "asset_sha256": hashlib.sha256(payload).hexdigest(),
        }
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            asset_path = root / specification["asset_name"]
            responses = iter([InterruptedResponse(b"incomplete"), io.BytesIO(payload)])

            def open_asset(request, timeout):
                self.assertEqual(request.full_url, specification["asset_url"])
                self.assertEqual(timeout, 60)
                self.assertFalse(asset_path.exists())
                return next(responses)

            with mock.patch.object(stage.urllib.request, "urlopen", side_effect=open_asset) as opened, \
                    mock.patch.object(stage.time, "sleep") as pause:
                self.assertEqual(stage.download_asset("test", specification, root), asset_path)
            self.assertEqual(asset_path.read_bytes(), payload)
            self.assertEqual(opened.call_count, 2)
            pause.assert_called_once_with(1)


if __name__ == "__main__":
    unittest.main()
