import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "desktop/scripts/rulesets/fetch_rulesets.py"
SPEC = importlib.util.spec_from_file_location("fetch_rulesets", SCRIPT)
FETCH_RULESETS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(FETCH_RULESETS)


class RuleSetVendorArchiveTest(unittest.TestCase):
    def test_vendor_archive_has_verified_country_and_existing_rule_sets(self):
        entries = FETCH_RULESETS.read_list(ROOT / "desktop/rulesets/bundled.txt")
        files, manifest = FETCH_RULESETS.load_vendor(
            FETCH_RULESETS.VENDOR_ARCHIVE,
            FETCH_RULESETS.VENDOR_SHA256,
            entries,
        )

        self.assertEqual(250, sum(name.startswith("geoip/") for name in files))
        geosites = {name for name in files if name.startswith("geosite/")}
        self.assertEqual({"geosite/cn.srs", "geosite/category-ir.srs"}, geosites)
        self.assertEqual(
            "MetaCubeX/meta-rules-dat",
            manifest["geosite/cn.srs"]["repository"],
        )
        self.assertEqual(
            FETCH_RULESETS.GEOSITE_SOURCE_COMMIT,
            manifest["geosite/category-ir.srs"]["commit"],
        )
        self.assertEqual("geo/geosite/cn.srs", manifest["geosite/cn.srs"]["path"])
        self.assertEqual("geo/geosite/category-ir.srs", manifest["geosite/category-ir.srs"]["path"])
        self.assertEqual({f"ru/{name}" for name, _ in entries}, {name for name in files if name.startswith("ru/")})
        self.assertEqual(set(files), set(manifest))
        self.assertTrue(all(data.startswith(b"SRS") for data in files.values()))

    def test_vendor_archive_checksum_fails_closed(self):
        entries = FETCH_RULESETS.read_list(ROOT / "desktop/rulesets/bundled.txt")
        with tempfile.TemporaryDirectory() as temporary:
            corrupt = Path(temporary) / FETCH_RULESETS.VENDOR_ARCHIVE.name
            shutil.copyfile(FETCH_RULESETS.VENDOR_ARCHIVE, corrupt)
            with corrupt.open("ab") as stream:
                stream.write(b"tampered")

            with self.assertRaises(SystemExit):
                FETCH_RULESETS.load_vendor(corrupt, FETCH_RULESETS.VENDOR_SHA256, entries)

    def test_vendor_archive_rejects_unpinned_source_even_with_valid_archive_checksum(self):
        entries = FETCH_RULESETS.read_list(ROOT / "desktop/rulesets/bundled.txt")
        with tempfile.TemporaryDirectory() as temporary:
            archive_path = Path(temporary) / "vendor.zip"
            checksum_path = Path(temporary) / "vendor.sha256"
            with zipfile.ZipFile(FETCH_RULESETS.VENDOR_ARCHIVE) as original, zipfile.ZipFile(archive_path, "w") as modified:
                for name in original.namelist():
                    data = original.read(name)
                    if name == "manifest.json":
                        manifest = json.loads(data)
                        manifest[next(iter(manifest))]["commit"] = "0" * 40
                        data = json.dumps(manifest).encode()
                    modified.writestr(name, data)
            checksum_path.write_text(f"{hashlib.sha256(archive_path.read_bytes()).hexdigest()}  {archive_path.name}\n")
            with self.assertRaisesRegex(SystemExit, "vendor rule-set source does not match its pinned upstream path"):
                FETCH_RULESETS.load_vendor(archive_path, checksum_path, entries)

    def test_main_stages_every_geoip_and_geosite_file_from_verified_archive(self):
        entries = FETCH_RULESETS.read_list(ROOT / "desktop/rulesets/bundled.txt")
        vendor, _ = FETCH_RULESETS.load_vendor(
            FETCH_RULESETS.VENDOR_ARCHIVE,
            FETCH_RULESETS.VENDOR_SHA256,
            entries,
        )
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary) / "rulesets"
            self.assertEqual(0, FETCH_RULESETS.main(["--output", str(output)]))

            regions = json.loads((output / "regions-manifest.json").read_text(encoding="utf-8"))
            geoip_names = {name for name in regions if name.startswith("region-geoip-")}
            geosite_names = {name for name in regions if name.startswith("region-geosite-")}
            self.assertEqual(250, len(geoip_names))
            self.assertEqual({"region-geosite-cn.srs", "region-geosite-ir.srs"}, geosite_names)
            self.assertEqual(252, len(regions))

            expected_files = {
                f"region-geoip-{Path(name).stem}.srs": data
                for name, data in vendor.items()
                if name.startswith("geoip/")
            }
            expected_files.update({
                "region-geosite-cn.srs": vendor["geosite/cn.srs"],
                "region-geosite-ir.srs": vendor["geosite/category-ir.srs"],
            })
            self.assertEqual(set(expected_files), set(regions))
            for name, expected_data in expected_files.items():
                actual_data = (output / name).read_bytes()
                self.assertEqual(expected_data, actual_data, name)
                self.assertEqual(len(actual_data), regions[name]["size"], name)
                self.assertEqual(hashlib.sha256(actual_data).hexdigest(), regions[name]["sha256"], name)


if __name__ == "__main__":
    unittest.main()
