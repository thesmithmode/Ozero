#!/usr/bin/env python3
"""Rebuild the review bundle with Go 1.26.11 and a native C compiler."""
import json
import os
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parent
sdk = root / 'sdk'
env = os.environ.copy()
env.update({'GOTOOLCHAIN': 'local', 'GOWORK': 'off', 'GOPROXY': 'off', 'GOSUMDB': 'off', 'CGO_ENABLED': '1', 'GOFLAGS': ''})
flags = []
target = root / 'build-target.json'
if target.is_file():
    settings = json.loads(target.read_text(encoding='utf-8'))
    if settings.get('GOOS') != 'android' or settings.get('GOARCH') not in ('arm64', 'amd64') or not env.get('CC'):
        sys.exit('Android rebuild requires its recorded target and an NDK compiler in CC')
    env.update(settings)
    flags = ['-tags=PSIPHON_DISABLE_INPROXY', '-buildmode=pie']
if subprocess.check_output(['go', 'env', 'GOVERSION'], env=env, text=True).strip() != 'go1.26.11':
    sys.exit('Go 1.26.11 is required')
for module in json.loads((root / 'modules.json').read_text(encoding='utf-8')):
    if module['Source'] == 'sdk':
        continue
    directory = (root / module['Source']).resolve()
    subprocess.run(['go', 'mod', 'edit', '-replace', module['Path'] + '=' + str(directory)], cwd=sdk, env=env, check=True)
subprocess.run(['go', 'build', '-mod=mod', '-trimpath', *flags, '-o', str(root / 'ozero-psiphon'), './OzeroPsiphon'], cwd=sdk, env=env, check=True)
