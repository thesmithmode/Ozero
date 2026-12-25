import importlib.util
from pathlib import Path
import shutil
import tempfile
import unittest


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


if __name__ == "__main__":
    unittest.main()
