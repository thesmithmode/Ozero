#!/usr/bin/env python3
"""Build the pinned Psiphon SDK client and stage its executable and notices."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = 'https://github.com/Psiphon-Labs/psiphon-tunnel-core.git'
REVISION = 'f58f61c2c117bb1ae93b23c4330d6a9cb1c2b109'
GO_VERSION = '1.26.11'
ANDROID_UTILS_SHA256 = '0b34c4d01486c6f78c0256e359fbc23aa13b7435e92c63da51496ebc39527445'


def command(args, cwd, env=None, capture=False):
    return subprocess.run(args, cwd=cwd, env=env, check=True, text=True, encoding='utf-8',
                          stdout=subprocess.PIPE if capture else None).stdout


def smoke_native(binary):
    result = subprocess.run([str(binary)], input=b'{}\n', stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, timeout=10, check=False)
    if result.returncode != 1 or result.stdout or result.stderr:
        raise RuntimeError('Psiphon executable did not reject an invalid profile silently')


def json_values(stream):
    decoder = json.JSONDecoder()
    position = 0
    while position < len(stream):
        while position < len(stream) and stream[position].isspace():
            position += 1
        if position == len(stream):
            break
        value, position = decoder.raw_decode(stream, position)
        yield value


def used_modules(stream):
    modules = {}
    for value in json_values(stream):
        module = value.get('Module')
        if module:
            modules[(module['Path'], module.get('Version', ''))] = module
    return list(modules.values())


def module_graph(stream):
    return list(json_values(stream))


def copy_notices(modules, destination):
    for module in modules:
        effective = module.get('Replace', module)
        directory = Path(effective['Dir'])
        licenses = sorted(p for p in directory.iterdir() if p.is_file() and not p.is_symlink()
                          and p.name.upper().startswith(('LICENSE', 'LICENCE', 'COPYING', 'NOTICE')))
        if not any(p.name.upper().startswith(('LICENSE', 'LICENCE', 'COPYING')) for p in licenses):
            raise RuntimeError('No license found for dependency: ' + module['Path'])
        key = hashlib.sha256((module['Path'] + '@' + module.get('Version', '')).encode()).hexdigest()
        output = destination / key
        output.mkdir(parents=True, exist_ok=True)
        def identity(item):
            return {key: item[key] for key in ('Path', 'Version', 'Sum', 'GoModSum') if key in item}
        metadata = identity(module)
        if 'Replace' in module:
            metadata['Replace'] = identity(module['Replace'])
        (output / 'MODULE.txt').write_text(json.dumps(metadata, sort_keys=True, indent=2) + '\n', encoding='utf-8')
        for license_file in licenses:
            shutil.copyfile(license_file, output / license_file.name)


def create_source_bundle(source, modules, script, destination, target=None):
    """Archive the actual SDK and module sources used for this target."""
    manifest = []
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(destination, 'w:gz') as archive:
        def filter_source(info):
            if '.git' in Path(info.name).parts:
                return None
            info.uid = info.gid = 0
            info.uname = info.gname = ''
            return info
        archive.add(source, arcname='sdk', filter=filter_source)
        archive.add(script, arcname='stage-psiphon.py', filter=filter_source)
        archive.add(ROOT / 'scripts/psiphon/rebuild-from-source.py', arcname='rebuild-from-source.py', filter=filter_source)
        for module in modules:
            effective = module.get('Replace', module)
            directory = Path(effective['Dir'])
            key = hashlib.sha256((module['Path'] + '@' + module.get('Version', '')).encode()).hexdigest()
            relative = 'sdk' if directory.resolve() == source.resolve() else 'modules/' + key
            if relative != 'sdk':
                archive.add(directory, arcname=relative, filter=filter_source)
            record = {key: module[key] for key in ('Path', 'Version', 'Sum', 'GoModSum') if key in module}
            if 'Replace' in module:
                record['Replace'] = {key: effective[key] for key in ('Path', 'Version', 'Sum', 'GoModSum') if key in effective}
            record['Source'] = relative
            manifest.append(record)
        content = (json.dumps(manifest, sort_keys=True, indent=2) + '\n').encode()
        entry = tarfile.TarInfo('modules.json')
        entry.size = len(content)
        archive.addfile(entry, io.BytesIO(content))
        if target is not None:
            content = (json.dumps(target, sort_keys=True) + '\n').encode()
            entry = tarfile.TarInfo('build-target.json')
            entry.size = len(content)
            archive.addfile(entry, io.BytesIO(content))


def target_config(target, ndk):
    if target in ('linux-x86_64', 'windows-x86_64'):
        expected = 'win32' if target.startswith('windows') else 'linux'
        if not sys.platform.startswith(expected):
            raise ValueError('Desktop runtime must be built on its target platform')
        return {'GOOS': expected if expected == 'linux' else 'windows', 'GOARCH': 'amd64', 'CGO_ENABLED': '1'}, target.endswith('windows-x86_64')
    if target not in ('arm64-v8a', 'x86_64') or not ndk:
        raise ValueError('Unsupported target or missing Android NDK')
    host = 'windows-x86_64' if sys.platform == 'win32' else 'linux-x86_64' if sys.platform.startswith('linux') else None
    if not host:
        raise ValueError('Unsupported NDK host')
    clang = 'aarch64-linux-android24-clang' if target == 'arm64-v8a' else 'x86_64-linux-android24-clang'
    cc = Path(ndk) / 'toolchains/llvm/prebuilt' / host / 'bin' / (clang + ('.cmd' if host.startswith('windows') else ''))
    if not cc.is_file():
        raise ValueError('Android NDK compiler unavailable')
    return {'GOOS': 'android', 'GOARCH': 'arm64' if target == 'arm64-v8a' else 'amd64', 'CGO_ENABLED': '1', 'CC': str(cc)}, False


def prepare_dependencies(source, env):
    # Downloading the complete graph adds sums even with -mod=readonly. Keep
    # those sums in a separate modfile; Go authenticates missing sums via sumdb.
    original_mod = (source / 'go.mod').read_bytes()
    original_sum = (source / 'go.sum').read_bytes()
    build_mod = source.parent / 'ozero-build.mod'
    build_sum = source.parent / 'ozero-build.sum'
    build_mod.write_bytes(original_mod)
    build_sum.write_bytes(original_sum)
    env.update({'GOFLAGS': '-mod=readonly -modfile=../ozero-build.mod',
                'GOSUMDB': 'sum.golang.org', 'GONOSUMDB': '', 'GOPRIVATE': ''})
    command(['go', 'mod', 'download', 'all'], source, env=env)
    command(['go', 'mod', 'verify'], source, env=env)
    if (source / 'go.mod').read_bytes() != original_mod or build_mod.read_bytes() != original_mod:
        raise RuntimeError('Dependency module definition changed')
    if ((source / 'go.sum').read_bytes() != original_sum or
            not set(original_sum.splitlines()).issubset(set(build_sum.read_bytes().splitlines()))):
        raise RuntimeError('Dependency checksums changed')


def prepare_android_direct_source(source):
    # SetAndroidVersion has no effect when the compiled graph excludes anet.
    path = source / 'psiphon/utils.go'
    content = path.read_bytes().replace(b'\r\n', b'\n')
    if hashlib.sha256(content).hexdigest() != ANDROID_UTILS_SHA256:
        raise RuntimeError('Unexpected Psiphon Android source')
    content = content.replace(b'\t"github.com/wlynxg/anet"\n', b'', 1)
    start = content.index(b'\tif runtime.GOOS == "android" {')
    end = content.index(b'\t\t// Disable the tailscale portmapper', start)
    content = content[:start] + b'\tif runtime.GOOS == "android" {\n' + content[end:]
    path.write_bytes(content)


def ensure_android_direct_dependencies(modules):
    if any(module['Path'] == 'github.com/wlynxg/anet' for module in modules):
        raise RuntimeError('Android direct build still depends on anet')


def build_and_install(target, windows, source, env, notices, tmp):
    binary = Path(tmp) / ('ozero-psiphon.exe' if windows else 'ozero-psiphon')
    build = ['go', 'build', '-trimpath', '-o', str(binary)]
    if target in ('arm64-v8a', 'x86_64'):
        build.append('-buildmode=pie')
    command(build + ['./OzeroPsiphon'], source, env=env)
    if not binary.is_file() or binary.stat().st_size == 0:
        raise RuntimeError('Missing Psiphon executable')
    if target in ('linux-x86_64', 'windows-x86_64'):
        smoke_native(binary)
    if target in ('arm64-v8a', 'x86_64'):
        destination = ROOT / 'engine-singbox/build/native' / target / 'libozero_psiphon.so'
        notice_destination = ROOT / 'engine-singbox/build/psiphon-assets/psiphon'
    else:
        notice_destination = ROOT / 'desktop/src/main/resources/native/psiphon' / target
        destination = notice_destination / binary.name
    destination.parent.mkdir(parents=True, exist_ok=True)
    notice_destination.mkdir(parents=True, exist_ok=True)
    shutil.copytree(notices, notice_destination, dirs_exist_ok=True)
    shutil.copyfile(binary, destination)
    destination.chmod(0o755)


def stage(target, ndk, source_bundle=None):
    target_env, windows = target_config(target, ndk)
    env = os.environ.copy()
    env.update(target_env)
    env.update({'GOTOOLCHAIN': 'local', 'GOWORK': 'off'})
    with tempfile.TemporaryDirectory(prefix='ozero-psiphon-build-') as tmp:
        source = Path(tmp) / 'source'
        source.mkdir()
        command(['git', 'init', '--quiet'], source)
        command(['git', 'remote', 'add', 'origin', UPSTREAM], source)
        command(['git', 'fetch', '--depth=1', 'origin', REVISION], source)
        command(['git', 'checkout', '--detach', 'FETCH_HEAD'], source)
        if command(['git', 'rev-parse', 'HEAD'], source, capture=True).strip() != REVISION:
            raise RuntimeError('Unexpected Psiphon revision')
        version = command(['go', 'env', 'GOVERSION'], source, env=env, capture=True).strip()
        if version != 'go' + GO_VERSION:
            raise RuntimeError('Unexpected Go toolchain: ' + version)
        app = source / 'OzeroPsiphon'
        app.mkdir()
        for file in (ROOT / 'scripts/psiphon').glob('*.go'):
            shutil.copyfile(file, app / file.name)
        prepare_dependencies(source, env)
        if target_env['GOOS'] == 'android':
            # Android uses direct connections; exclude both sides of in-proxy.
            env['GOFLAGS'] += ' -tags=PSIPHON_DISABLE_INPROXY'
            prepare_android_direct_source(source)
        # Tests run on the runner before cross compilation.
        test_env = env.copy()
        for key in ('GOOS', 'GOARCH', 'CC'):
            test_env.pop(key, None)
        command(['go', 'test', './OzeroPsiphon'], source, env=test_env)
        dependencies = used_modules(command(['go', 'list', '-deps', '-json', './OzeroPsiphon'], source, env=env, capture=True))
        if target_env['GOOS'] == 'android':
            ensure_android_direct_dependencies(dependencies)
        if source_bundle is not None:
            graph = module_graph(command(['go', 'list', '-m', '-json', 'all'], source, env=env, capture=True))
            bundle_target = {key: target_env[key] for key in ('GOOS', 'GOARCH')} if target_env['GOOS'] == 'android' else None
            create_source_bundle(source, graph, Path(__file__).resolve(), source_bundle, bundle_target)
        notices = Path(tmp) / 'notices'
        notices.mkdir()
        shutil.copyfile(source / 'LICENSE', notices / 'LICENSE')
        copy_notices(dependencies, notices / 'dependencies')
        (notices / 'SOURCE.txt').write_text(f'Psiphon Tunnel Core: {UPSTREAM}\nRevision: {REVISION}\nGo: {GO_VERSION}\nBuild instructions: scripts/stage-psiphon.py in Ozero source.\n', encoding='utf-8')
        build_and_install(target, windows, source, env, notices, tmp)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--target', required=True)
    parser.add_argument('--source-bundle', type=Path, help='Write SDK and used dependency sources for review')
    args = parser.parse_args()
    stage(args.target, os.environ.get('ANDROID_NDK_HOME'), args.source_bundle)
