import importlib.util
import json
import os
from pathlib import Path
import runpy
import tempfile
import tarfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('psiphon_staging', Path(__file__).resolve().parents[2] / 'scripts/stage-psiphon.py')
staging = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(staging)


class StagingTest(unittest.TestCase):
    def test_android_direct_source_rejects_unexpected_upstream_changes(self):
        original = (b'package psiphon\nimport (\n\t"github.com/wlynxg/anet"\n)\n'
                    b'\tif runtime.GOOS == "android" {\n'
                    b'\t\tanet.SetAndroidVersion(11)\n'
                    b'\t\t// Disable the tailscale portmapper\n\t}\n')
        with tempfile.TemporaryDirectory() as temporary:
            source = Path(temporary)
            (source / 'psiphon').mkdir()
            utils = source / 'psiphon/utils.go'
            utils.write_bytes(original)
            digest = staging.hashlib.sha256(original).hexdigest()
            with patch.object(staging, 'ANDROID_UTILS_SHA256', digest):
                staging.prepare_android_direct_source(source)
                result = utils.read_bytes()
                self.assertNotIn(b'github.com/wlynxg/anet', result)
                self.assertNotIn(b'anet.SetAndroidVersion', result)
                self.assertIn(b'// Disable the tailscale portmapper', result)
                with self.assertRaises(RuntimeError):
                    staging.prepare_android_direct_source(source)
                utils.write_bytes(original.replace(b'\n', b'\r\n'))
                staging.prepare_android_direct_source(source)
                self.assertNotIn(b'anet.SetAndroidVersion', utils.read_bytes())

    def test_android_rejects_any_remaining_anet_dependency(self):
        staging.ensure_android_direct_dependencies([{'Path': 'example.org/safe'}])
        with self.assertRaises(RuntimeError):
            staging.ensure_android_direct_dependencies([{'Path': 'github.com/wlynxg/anet'}])

    def test_android_source_rebuild_uses_recorded_target_and_tag(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'sdk').mkdir()
            (root / 'modules.json').write_text('[]', encoding='utf-8')
            (root / 'build-target.json').write_text(json.dumps({'GOOS': 'android', 'GOARCH': 'arm64'}))
            script = root / 'rebuild-from-source.py'
            script.write_bytes((staging.ROOT / 'scripts/psiphon/rebuild-from-source.py').read_bytes())
            with patch.dict(os.environ, {'CC': '/ndk/clang', 'GOFLAGS': '-ldflags=-checklinkname=0'}, clear=True), \
                    patch('subprocess.check_output', return_value='go' + staging.GO_VERSION), \
                    patch('subprocess.run') as run:
                runpy.run_path(str(script))
            args = run.call_args.args[0]
            env = run.call_args.kwargs['env']
            self.assertIn('-tags=PSIPHON_DISABLE_INPROXY', args)
            self.assertIn('-buildmode=pie', args)
            self.assertEqual((env['GOOS'], env['GOARCH'], env['CC']), ('android', 'arm64', '/ndk/clang'))
            self.assertEqual(env['GOFLAGS'], '')
            self.assertNotIn('-checklinkname=0', args)

    def test_source_bundle_records_android_target(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            sdk = root / 'sdk'
            sdk.mkdir()
            script = root / 'stage.py'
            script.write_text('fixture')
            archive = root / 'source.tar.gz'
            target = {'GOOS': 'android', 'GOARCH': 'arm64'}
            staging.create_source_bundle(sdk, [], script, archive, target)
            with tarfile.open(archive, 'r:gz') as bundle:
                self.assertEqual(json.load(bundle.extractfile('build-target.json')), target)

    def test_command_decodes_captured_go_output_as_utf8(self):
        result = unittest.mock.Mock(stdout='{"Dir":"C:/путь/依赖"}')
        with patch.object(staging.subprocess, 'run', return_value=result) as run:
            output = staging.command(['go', 'list'], Path('fixture'), capture=True)
        self.assertEqual(output, '{"Dir":"C:/путь/依赖"}')
        self.assertEqual(run.call_args.kwargs['encoding'], 'utf-8')
        self.assertTrue(run.call_args.kwargs['check'])

    def test_android_disables_inproxy_for_test_dependency_list_and_build(self):
        for target in ('arm64-v8a', 'x86_64', 'linux-x86_64', 'windows-x86_64'):
            with self.subTest(target=target), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                android = target in ('arm64-v8a', 'x86_64')
                calls = []

                def command(args, cwd, env=None, capture=False):
                    if args[:2] == ['git', 'checkout']:
                        (cwd / 'LICENSE').write_text('license')
                    if args[:2] == ['git', 'rev-parse']:
                        return staging.REVISION
                    if args[:3] == ['go', 'env', 'GOVERSION']:
                        return 'go' + staging.GO_VERSION
                    if args[:2] in (['go', 'test'], ['go', 'list'], ['go', 'build']):
                        calls.append((args, env.copy()))
                    if args[:2] == ['go', 'list']:
                        return ''
                    if args[:2] == ['go', 'build']:
                        Path(args[args.index('-o') + 1]).write_bytes(b'binary')

                def prepare(source, env):
                    env['GOFLAGS'] = '-mod=readonly -modfile=../ozero-build.mod'

                config = ({'GOOS': 'android' if android else 'linux', 'GOARCH': 'amd64'},
                          target.startswith('windows'))
                with patch.object(staging, 'ROOT', root), patch.object(staging, 'target_config', return_value=config), \
                        patch.object(staging, 'command', side_effect=command), \
                        patch.object(staging, 'prepare_dependencies', side_effect=prepare), \
                        patch.object(staging, 'smoke_native'), \
                        patch.object(staging, 'prepare_android_direct_source') as adapt:
                    staging.stage(target, None)
                self.assertEqual(adapt.call_count, int(android))
                self.assertEqual([args[1] for args, _ in calls], ['test', 'list', 'build'])
                for args, env in calls:
                    flags = env['GOFLAGS'].split()
                    self.assertIn('-mod=readonly', flags)
                    self.assertEqual('-tags=PSIPHON_DISABLE_INPROXY' in flags, android)
                    self.assertNotIn('-checklinkname=0', flags + args)

    def test_download_preserves_pinned_files_and_accepts_verified_additional_sums(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / 'source'
            source.mkdir()
            (source / 'go.mod').write_bytes(b'module example.org/sdk\n')
            original = b'example.org/one v1 h1:original\n'
            (source / 'go.sum').write_bytes(original)
            calls = []

            def go(args, cwd, env=None, capture=False):
                calls.append(args)
                self.assertEqual(env['GOSUMDB'], 'sum.golang.org')
                self.assertEqual(env['GONOSUMDB'], '')
                self.assertEqual(env['GOPRIVATE'], '')
                self.assertIn('-modfile=../ozero-build.mod', env['GOFLAGS'])
                if args == ['go', 'mod', 'download', 'all']:
                    (root / 'ozero-build.sum').write_bytes(original + b'example.org/two v1 h1:verified\n')

            env = {'GOSUMDB': 'off', 'GONOSUMDB': '*', 'GOPRIVATE': '*'}
            with patch.object(staging, 'command', side_effect=go):
                staging.prepare_dependencies(source, env)
            self.assertEqual((source / 'go.sum').read_bytes(), original)
            self.assertEqual((source / 'go.mod').read_bytes(), b'module example.org/sdk\n')
            self.assertEqual(calls, [['go', 'mod', 'download', 'all'], ['go', 'mod', 'verify']])

    def test_download_rejects_changed_pinned_sums_or_module(self):
        for changed in ('sum', 'mod', 'original'):
            with self.subTest(changed=changed), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                source = root / 'source'
                source.mkdir()
                (source / 'go.mod').write_bytes(b'module example.org/sdk\n')
                (source / 'go.sum').write_bytes(b'example.org/one v1 h1:original\n')

                def go(args, cwd, env=None, capture=False):
                    if args == ['go', 'mod', 'download', 'all']:
                        if changed == 'sum':
                            (root / 'ozero-build.sum').write_bytes(b'example.org/one v1 h1:changed\n')
                        elif changed == 'mod':
                            (root / 'ozero-build.mod').write_bytes(b'module changed\n')
                        else:
                            (source / 'go.sum').write_bytes(b'changed\n')

                with patch.object(staging, 'command', side_effect=go):
                    with self.assertRaises(RuntimeError):
                        staging.prepare_dependencies(source, {})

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
