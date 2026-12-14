#!/usr/bin/env python3
"""Download the bundled sing-box rule-sets listed in desktop/rulesets/bundled.txt.

Writes every .srs into OUTPUT and a manifest.json with sha256 and size. Each file must be a
binary sing-box rule-set (magic "SRS") and at most 32 MiB; any failure aborts the build so a
package never ships a partial catalog.
"""
import argparse
import hashlib
import json
import pathlib
import sys
import time
import urllib.request

MAX_BYTES = 32 * 1024 * 1024
ROOT = pathlib.Path(__file__).resolve().parents[2]


def read_list(path):
    entries = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        name, url = line.split()
        if "/" in name or not name.endswith(".srs") or not url.startswith("https://"):
            raise SystemExit("invalid rule-set entry: " + line)
        entries.append((name, url))
    return entries


def fetch(url, attempts=4):
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                data = response.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                raise SystemExit("rule-set exceeds the size limit: " + url)
            if not data.startswith(b"SRS"):
                raise SystemExit("not a binary sing-box rule-set: " + url)
            return data
        except OSError:
            if attempt == attempts - 1:
                raise
            time.sleep(2 ** attempt)
    raise AssertionError("unreachable")


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--list", default=str(ROOT / "rulesets" / "bundled.txt"))
    parser.add_argument("--output", required=True)
    args = parser.parse_args(argv)
    output = pathlib.Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    manifest = {}
    for name, url in read_list(pathlib.Path(args.list)):
        data = fetch(url)
        (output / name).write_bytes(data)
        manifest[name] = {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data), "url": url}
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print("fetched %d rule-sets into %s" % (len(manifest), output))
    return 0


if __name__ == "__main__":
    sys.exit(main())
