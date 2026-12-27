import importlib.machinery
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

STAGER = Path(__file__).resolve().parents[1] / 'scripts/native/urnetwork-sdk/stage.py'
loader = importlib.machinery.SourceFileLoader('urnetwork_registration_stage', str(STAGER))
spec = importlib.util.spec_from_loader(loader.name, loader)
stager = importlib.util.module_from_spec(spec)
loader.exec_module(stager)


class RegistrationStagingTest(unittest.TestCase):
    def test_exact_pinned_sdk_bridge_is_installed_once(self):
        lock = json.loads((STAGER.parent / 'lock.json').read_text(encoding='utf-8'))
        with tempfile.TemporaryDirectory() as temp:
            sdk = Path(temp)
            (sdk / 'cgo').mkdir()
            stager.install_client_registration({'sdk': sdk}, lock)
            source = sdk / 'cgo/ozero_registration_cgo.go'
            self.assertEqual(source.read_bytes(), (STAGER.parent / source.name).read_bytes())
            with self.assertRaises(stager.StagingError):
                stager.install_client_registration({'sdk': sdk}, lock)

    def test_other_revision_fails_closed(self):
        with tempfile.TemporaryDirectory() as temp:
            sdk = Path(temp)
            (sdk / 'cgo').mkdir()
            with self.assertRaises(stager.StagingError):
                stager.install_client_registration({'sdk': sdk}, {'upstream': {'sdk': {'commit': 'other'}}})
            self.assertFalse((sdk / 'cgo/ozero_registration_cgo.go').exists())

    def test_only_sdk_classified_errors_are_retryable(self):
        source = (STAGER.parent / 'ozero_registration_cgo.go').read_text(encoding='utf-8')
        self.assertIn('errors.As(err, &unavailable) || errors.As(err, &unsupported)', source)
        self.assertNotIn('errors.Is(err, context.Canceled)', source)
