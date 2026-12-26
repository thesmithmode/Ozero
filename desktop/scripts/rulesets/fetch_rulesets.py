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
import re
import sys
import zipfile

MAX_BYTES = 32 * 1024 * 1024
MAX_ARCHIVE_CONTENT_BYTES = 16 * 1024 * 1024
ROOT = pathlib.Path(__file__).resolve().parents[2]
VENDOR_ARCHIVE = ROOT / "rulesets/vendor/region-rule-sets.zip"
VENDOR_SHA256 = ROOT / "rulesets/vendor/region-rule-sets.zip.sha256"
GEOIP_SOURCE_COMMIT = "59a496cc9dccc27246a0642106218d0defd6a7fe"
RUSSIA_SOURCE_COMMIT = "03694d9586efbdc52c640cc37b51a4d6c9e074dd"
GEOSITE_SOURCE_COMMIT = "96515f9ae379c7d22e6a0c6d09ce1c744dc73968"


def read_list(path):
    entries = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        name, url = line.split()
        if "/" in name or not name.endswith(".srs") or not url.startswith("https://"):
            raise SystemExit("invalid rule-set entry: " + line)
        if name in {entry[0] for entry in entries}:
            raise SystemExit("duplicate rule-set name: " + name)
        entries.append((name, url))
    return entries


def load_vendor(archive_path, checksum_path, entries):
    fields = checksum_path.read_text(encoding="ascii").strip().split()
    if len(fields) != 2 or fields[1] != archive_path.name or not re.fullmatch(r"[0-9a-f]{64}", fields[0]):
        raise SystemExit("vendor rule-set checksum file is invalid")
    archive_bytes = archive_path.read_bytes()
    if hashlib.sha256(archive_bytes).hexdigest() != fields[0]:
        raise SystemExit("vendor rule-set archive SHA-256 mismatch")

    try:
        with zipfile.ZipFile(archive_path) as archive:
            names = archive.namelist()
            if len(names) > 512 or len(names) != len(set(names)):
                raise SystemExit("vendor archive has duplicate or excessive entries")
            if any(name.startswith("/") or ".." in pathlib.PurePosixPath(name).parts for name in names):
                raise SystemExit("vendor archive contains an unsafe path")
            source_manifest = json.loads(archive.read("manifest.json"))
            notice = archive.read("NOTICE.txt")
            if len(notice) > 16 * 1024:
                raise SystemExit("vendor notice is too large")
            required_ru = {f"ru/{name}" for name, _ in entries}
            countries = {name for name in names if re.fullmatch(r"geoip/[a-z]{2}\.srs", name)}
            geosites = {"geosite/cn.srs", "geosite/category-ir.srs"}
            if len(countries) != 250 or set(source_manifest) != required_ru | countries | geosites:
                raise SystemExit("vendor archive does not match its expected source files")
            if set(names) != set(source_manifest) | {"manifest.json", "NOTICE.txt"}:
                raise SystemExit("vendor archive has unexpected entries")
            expected_sources = {
                f"ru/{name}": (
                    "runetfreedom/russia-v2ray-rules-dat",
                    RUSSIA_SOURCE_COMMIT,
                    url.split("/release/", 1)[-1],
                )
                for name, url in entries
            }
            if any(
                not url.startswith(
                    "https://raw.githubusercontent.com/runetfreedom/russia-v2ray-rules-dat/release/"
                ) or pathlib.PurePosixPath(expected_sources[f"ru/{name}"][2]).name != name
                for name, url in entries
            ):
                raise SystemExit("bundled rule-set list contains a non-pinned Russian source")
            expected_sources.update({
                name: ("Loyalsoldier/geoip", GEOIP_SOURCE_COMMIT, f"srs/{pathlib.PurePosixPath(name).name}")
                for name in countries
            })
            expected_sources.update({
                "geosite/cn.srs": ("MetaCubeX/meta-rules-dat", GEOSITE_SOURCE_COMMIT, "geo/geosite/cn.srs"),
                "geosite/category-ir.srs": (
                    "MetaCubeX/meta-rules-dat", GEOSITE_SOURCE_COMMIT, "geo/geosite/category-ir.srs",
                ),
            })
            if sum(info.file_size for info in archive.infolist()) > MAX_ARCHIVE_CONTENT_BYTES:
                raise SystemExit("vendor archive uncompressed content exceeds the size limit")
            data_by_name = {}
            for name, metadata in source_manifest.items():
                if (metadata.get("repository"), metadata.get("commit"), metadata.get("path")) != expected_sources[name]:
                    raise SystemExit("vendor rule-set source does not match its pinned upstream path: " + name)
                if not re.fullmatch(r"[0-9a-f]{40}", metadata.get("gitBlob", "")):
                    raise SystemExit("vendor Git blob ID is invalid: " + name)
                if not re.fullmatch(r"[0-9a-f]{64}", metadata.get("sha256", "")):
                    raise SystemExit("vendor digest is invalid: " + name)
                if archive.getinfo(name).file_size > MAX_BYTES:
                    raise SystemExit("vendor rule-set exceeds the size limit: " + name)
                data = archive.read(name)
                if len(data) != metadata.get("size") or hashlib.sha256(data).hexdigest() != metadata["sha256"]:
                    raise SystemExit("vendor rule-set does not match its source manifest: " + name)
                if not data.startswith(b"SRS"):
                    raise SystemExit("vendor file is not a sing-box rule-set: " + name)
                data_by_name[name] = data
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as failure:
        raise SystemExit("cannot read bundled rule-set vendor archive: " + str(failure)) from failure
    return data_by_name, source_manifest


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--list", default=str(ROOT / "rulesets" / "bundled.txt"))
    parser.add_argument("--output", required=True)
    parser.add_argument("--vendor-archive", default=str(VENDOR_ARCHIVE))
    parser.add_argument("--vendor-sha256", default=str(VENDOR_SHA256))
    args = parser.parse_args(argv)
    output = pathlib.Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    manifest = {}
    entries = read_list(pathlib.Path(args.list))
    vendor, source_manifest = load_vendor(
        pathlib.Path(args.vendor_archive), pathlib.Path(args.vendor_sha256), entries,
    )
    for name, url in entries:
        data = vendor[f"ru/{name}"]
        (output / name).write_bytes(data)
        manifest[name] = {
            "sha256": hashlib.sha256(data).hexdigest(), "size": len(data), "url": url,
            "sourceCommit": RUSSIA_SOURCE_COMMIT,
        }
    regions = {}
    for archive_name in source_manifest:
        if archive_name.startswith("geoip/"):
            code = pathlib.PurePosixPath(archive_name).stem
            file_name = f"region-geoip-{code}.srs"
            data = vendor[archive_name]
            (output / file_name).write_bytes(data)
            regions[file_name] = {
                "sha256": hashlib.sha256(data).hexdigest(), "size": len(data),
                "url": f"https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/{code}.srs",
                "sourceCommit": GEOIP_SOURCE_COMMIT,
            }
        elif archive_name.startswith("geosite/"):
            source_name = pathlib.PurePosixPath(archive_name).name
            code = "ir" if source_name == "category-ir.srs" else "cn"
            file_name = f"region-geosite-{code}.srs"
            data = vendor[archive_name]
            (output / file_name).write_bytes(data)
            regions[file_name] = {
                "sha256": hashlib.sha256(data).hexdigest(), "size": len(data),
                "url": (
                    "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/"
                    f"{GEOSITE_SOURCE_COMMIT}/geo/geosite/{source_name}"
                ),
                "sourceCommit": GEOSITE_SOURCE_COMMIT,
            }
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (output / "regions-manifest.json").write_text(
        json.dumps(regions, indent=2, sort_keys=True) + "\n", encoding="utf-8",
    )
    print("staged %d existing and %d regional rule-sets into %s" % (len(manifest), len(regions), output))
    return 0


if __name__ == "__main__":
    sys.exit(main())
