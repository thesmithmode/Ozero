#!/usr/bin/env python3

from __future__ import annotations

import argparse
import hashlib
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
LINUX_SOURCE_COMMIT = "75dbc1e9ace6c70d3d1b94df7c283efe1de7effc"
LINUX_RUNTIME_VERSION = "2.20.0-ozero.1"
LINUX_ALT_STACK_BYTES = 64 * 1024
LINUX_STACK_DETECTOR = "third-part/hev-task-system/src/lib/misc/hev-task-stack-detector.c"
WINDOWS_URL = "https://github.com/heiher/hev-socks5-tunnel/releases/download/2.20.0/hev-socks5-tunnel-win-x64.zip"
WINDOWS_SHA256 = "34fb2bef8000c2c6f948694caeaaf90ee0c307a124e8e436485953804b06c99d"
LICENSE = """Copyright (c) 2022 hev

Permission is hereby granted, free of charge, to any person obtaining a copy of
this software and associated documentation files (the "Software"), to deal in
the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""


def _download_digest(request: urllib.request.Request, destination: Path) -> str:
    hasher = hashlib.sha256()
    total = 0
    with urllib.request.urlopen(request, timeout=90) as response, destination.open("wb") as output:
        while block := response.read(1024 * 1024):
            total += len(block)
            if total > 500 * 1024 * 1024:
                raise RuntimeError("HEV download exceeded the size limit.")
            hasher.update(block)
            output.write(block)
    return hasher.hexdigest()


def download(url: str, expected_hash: str, destination: Path) -> None:
    destination.unlink(missing_ok=True)
    for attempt in range(2):
        request_url = url
        if attempt:
            parts = urllib.parse.urlsplit(url)
            query = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
            query.append(("ozero_retry", str(time.time_ns())))
            request_url = urllib.parse.urlunsplit(parts._replace(query=urllib.parse.urlencode(query)))
        request = urllib.request.Request(request_url, headers={"User-Agent": "Ozero-Desktop-HEV-Stager/1"})
        try:
            digest = _download_digest(request, destination)
        except urllib.error.HTTPError as error:
            error.close()
            destination.unlink(missing_ok=True)
            if attempt == 0 and error.code == 618:
                continue
            raise
        except (TimeoutError, urllib.error.URLError) as error:
            destination.unlink(missing_ok=True)
            # urlopen wraps a connection timeout; response.read can raise TimeoutError directly.
            if attempt == 0 and isinstance(getattr(error, "reason", error), TimeoutError):
                continue
            raise
        except Exception:
            destination.unlink(missing_ok=True)
            raise
        if digest != expected_hash:
            destination.unlink(missing_ok=True)
            raise RuntimeError("HEV archive SHA-256 mismatch.")
        return


def build_linux_runtime(build_root: Path) -> Path:
    source = build_root / "hev-socks5-tunnel-source"
    shutil.rmtree(source, ignore_errors=True)
    subprocess.run(
        ["git", "clone", "--no-checkout", "https://github.com/heiher/hev-socks5-tunnel.git", str(source)],
        check=True,
        timeout=180,
    )
    subprocess.run(["git", "-C", str(source), "checkout", "--detach", LINUX_SOURCE_COMMIT], check=True, timeout=60)
    subprocess.run(
        ["git", "-C", str(source), "submodule", "update", "--init", "--recursive"],
        check=True,
        timeout=300,
    )
    detector = source / LINUX_STACK_DETECTOR
    contents = detector.read_text(encoding="utf-8")
    original = "    char stack[SIGSTKSZ];"
    replacement = f"    char stack[{LINUX_ALT_STACK_BYTES}];"
    if contents.count(original) != 1:
        raise RuntimeError("Pinned HEV task-system signal stack source changed unexpectedly.")
    contents = contents.replace(original, replacement)
    original_size = "    ss.ss_size = SIGSTKSZ;"
    replacement_size = "    ss.ss_size = sizeof (self->stack);"
    if contents.count(original_size) != 1:
        raise RuntimeError("Pinned HEV signal stack setup changed unexpectedly.")
    detector.write_text(contents.replace(original_size, replacement_size), encoding="utf-8")
    subprocess.run(["make", "-C", str(source), "-j2"], check=True, timeout=600)
    executable = source / "bin" / "hev-socks5-tunnel"
    if not executable.is_file() or executable.stat().st_size == 0:
        raise RuntimeError("Pinned HEV source build did not produce its runtime.")
    return executable


def stage(target: str) -> None:
    temporary = ROOT / ".gradle" / "hev-stage"
    temporary.mkdir(parents=True, exist_ok=True)
    archive_path = temporary / ("hev-windows.zip" if target == "windows-x86_64" else "hev-linux")
    destination = ROOT / "desktop" / "src" / "main" / "resources" / "native"
    if target == "linux-x86_64":
        runtime_source = build_linux_runtime(temporary)
        output = destination / target
        output.mkdir(parents=True, exist_ok=True)
        runtime = output / "hev-socks5-tunnel"
        shutil.copyfile(runtime_source, runtime)
        runtime.chmod(0o755)
        digest = hashlib.sha256(runtime.read_bytes()).hexdigest()
        (output / "hev-runtime.sha256").write_text(digest + "\n", encoding="ascii")
        (output / "hev-runtime-version.txt").write_text(LINUX_RUNTIME_VERSION + "\n", encoding="ascii")
    elif target == "windows-x86_64":
        download(WINDOWS_URL, WINDOWS_SHA256, archive_path)
        expected = {
            "hev-socks5-tunnel/hev-socks5-tunnel.exe": "hev-socks5-tunnel.exe",
            "hev-socks5-tunnel/wintun.dll": "wintun.dll",
        }
        with zipfile.ZipFile(archive_path) as archive:
            actual = {item.filename for item in archive.infolist() if not item.is_dir()}
            if actual != set(expected):
                raise RuntimeError("Unexpected files in HEV Windows archive.")
            output = destination / target
            output.mkdir(parents=True, exist_ok=True)
            for entry, name in expected.items():
                with archive.open(entry) as source, (output / name).open("wb") as target_file:
                    shutil.copyfileobj(source, target_file)
    else:
        raise ValueError(f"Unsupported HEV desktop target: {target}")
    (output / "HEV-LICENSE.txt").write_text(LICENSE, encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True, choices=("linux-x86_64", "windows-x86_64"))
    arguments = parser.parse_args()
    try:
        stage(arguments.target)
    except urllib.error.HTTPError as error:
        print(f"HEV staging failed: HTTP {error.code}", file=sys.stderr)
        return 1
    except Exception as error:
        print(f"HEV staging failed: {type(error).__name__}: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
