import importlib.util
import json
from pathlib import Path
import tempfile
import tarfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('psiphon_staging', Path(__file__).resolve().parents[2] / 'scripts/stage-psiphon.py')
staging = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(staging)


class StagingTest(unittest.TestCase):
    def test_native_smoke_rejects_invalid_input_silently(self):
        result = unittest.mock.Mock(returncode=1, stdout=b'', stderr=b'')
        with patch.object(staging.subprocess, 'run', return_value=result) as run:
            staging.smoke_native(Path('/fixture/psiphon'))
        run.assert_called_once_with(['/fixture/psiphon'], input=b'{}\n', stdout=staging.subprocess.PIPE,
                                    stderr=staging.subprocess.PIPE, timeout=10, check=False)
        for returncode, stdout, stderr in ((0, b'', b''), (1, b'leak', b''), (1, b'', b'leak')):
            result = unittest.mock.Mock(returncode=returncode, stdout=stdout, stderr=stderr)
            with patch.object(staging.subprocess, 'run', return_value=result):
                with self.assertRaises(RuntimeError):
                    staging.smoke_native(Path('/fixture/psiphon'))

    def test_dependency_notices_cover_each_used_module(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            first, second = root / 'first', root / 'second'
            first.mkdir(); second.mkdir()
            (first / 'LICENSE').write_text('first license')
            (second / 'COPYING').write_text('second license')
            modules = [dict(Path='example.org/one', Version='v1', Dir=str(first)),
                       dict(Path='example.org/two', Version='v2', Dir=str(second))]
            destination = root / 'notices'
            staging.copy_notices(modules, destination)
            self.assertEqual(len(list(destination.glob('*/MODULE.txt'))), 2)
            self.assertEqual({p.read_text() for p in destination.glob('*/LICENSE*')} | {p.read_text() for p in destination.glob('*/COPYING*')}, {'first license', 'second license'})

    def test_missing_dependency_license_fails_closed(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with self.assertRaises(RuntimeError):
                staging.copy_notices([dict(Path='example.org/missing', Version='v1', Dir=str(root))], root / 'out')

    def test_replaced_module_uses_replacement_license(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            replacement = root / 'replacement'
            replacement.mkdir()
            (replacement / 'LICENSE').write_text('replacement license')
            staging.copy_notices([dict(Path='example.org/original', Version='v1', Replace=dict(Path='example.org/fork', Version='v2', Dir=str(replacement)))], root / 'out')
            self.assertEqual(next((root / 'out').glob('*/LICENSE')).read_text(), 'replacement license')

    def test_json_stream_collects_unique_nonstandard_modules(self):
        encoded = '\n'.join(json.dumps(value) for value in [
            dict(Module=dict(Path='example.org/one', Version='v1', Dir='/one')),
            dict(Module=dict(Path='example.org/one', Version='v1', Dir='/one')),
            dict(Standard=True),
        ])
        self.assertEqual(len(staging.used_modules(encoded)), 1)

    def test_module_stream_reads_complete_module_graph(self):
        data = '{"Path":"example.org/a","Dir":"/a"}\n{"Path":"example.org/b","Dir":"/b"}'
        self.assertEqual([m['Path'] for m in staging.module_graph(data)], ['example.org/a', 'example.org/b'])

    def test_source_bundle_includes_sdk_wrapper_and_dependency(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            sdk, dependency = root / 'sdk', root / 'dependency'
            sdk.mkdir(); dependency.mkdir()
            (sdk / 'go.mod').write_text('module sdk')
            (sdk / '.git').mkdir()
            (sdk / '.git' / 'config').write_text('must not ship')
            (dependency / 'library.go').write_text('package library')
            script = root / 'stage.py'
            script.write_text('build instructions')
            archive = root / 'sources.tar.gz'
            modules = [dict(Path='example.org/library', Version='v1', Dir=str(dependency))]
            staging.create_source_bundle(sdk, modules, script, archive)
            with tarfile.open(archive, 'r:gz') as bundle:
                names = bundle.getnames()
                self.assertIn('sdk/go.mod', names)
                self.assertIn('stage-psiphon.py', names)
                self.assertIn('rebuild-from-source.py', names)
                self.assertTrue(any(name.endswith('/library.go') for name in names))
                self.assertNotIn('sdk/.git/config', names)
                manifest = json.load(bundle.extractfile('modules.json'))
                self.assertEqual(manifest[0]['Path'], 'example.org/library')

    def test_source_bundle_removes_owner_metadata_from_every_entry(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            sdk, dependency = root / 'sdk', root / 'dependency'
            sdk.mkdir(); dependency.mkdir()
            (sdk / 'go.mod').write_text('module sdk')
            (dependency / 'library.go').write_text('package library')
            script = root / 'stage.py'
            script.write_text('build instructions')
            archive = root / 'sources.tar.gz'
            original = tarfile.TarFile.gettarinfo

            def synthetic_owner(tar, *args, **kwargs):
                info = original(tar, *args, **kwargs)
                if info is not None:
                    info.uid, info.gid = 12345, 23456
                    info.uname, info.gname = 'fixture-owner', 'fixture-group'
                return info

            with patch.object(tarfile.TarFile, 'gettarinfo', synthetic_owner):
                staging.create_source_bundle(
                    sdk, [dict(Path='example.org/library', Version='v1', Dir=str(dependency))],
                    script, archive,
                )
            with tarfile.open(archive, 'r:gz') as bundle:
                entries = bundle.getmembers()
                self.assertTrue(any(member.name.startswith('modules/') for member in entries))
                self.assertIn('rebuild-from-source.py', [member.name for member in entries])
                for member in entries:
                    with self.subTest(member=member.name):
                        self.assertEqual((0, 0, '', ''),
                                         (member.uid, member.gid, member.uname, member.gname))
                self.assertEqual(b'module sdk', bundle.extractfile('sdk/go.mod').read())

    def test_source_review_is_manual_and_rebuilds_archive(self):
        workflow = (Path(__file__).resolve().parents[2] / '.github/workflows/psiphon-source-review.yml').read_text()
        self.assertIn('workflow_dispatch:', workflow)
        self.assertIn('rebuild-from-source.py', workflow)
        self.assertNotIn('pull_request:', workflow)
        self.assertNotIn('push:', workflow)

    def test_unknown_target_is_rejected(self):
        with self.assertRaises(ValueError):
            staging.target_config('darwin-arm64', None)
