import hashlib
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from xml.sax.saxutils import escape

sys.path.insert(0, str(Path(__file__).resolve().parent))
import make_adb_migration_backup as migration


class AdbMigrationBackupTest(unittest.TestCase):
    def test_builds_manifest_bound_backup_from_shared_preferences_xml(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            header = root / "bitcoin-mainnet-headers.dat"
            header.write_bytes(bytes(range(80)))
            config = root / "cfg.xml"
            config.write_text(
                '<?xml version="1.0"?><map>'
                '<string name="address">bc1qexample</string>'
                '<int name="threads" value="8" />'
                '<boolean name="lastBenchmarkHardwareSha" value="true" />'
                '<string name="unlisted_secret">should-not-export</string>'
                '</map>',
                encoding="utf-8",
            )
            payout = root / "payout.xml"
            payout.write_text(
                '<?xml version="1.0"?><map><string name="records">[]</string></map>',
                encoding="utf-8",
            )
            output = root / "migration.zip"
            migration.build_backup(output, header, config, payout)

            with zipfile.ZipFile(output) as archive:
                self.assertEqual(
                    ["manifest.json", "header-journal.bin", "settings.json", "payout-watch.json"],
                    archive.namelist(),
                )
                manifest = json.loads(archive.read("manifest.json"))
                self.assertEqual(1, manifest["schema"])
                self.assertEqual(migration.PACKAGE_NAME, manifest["packageName"])
                entries = {item["name"]: item for item in manifest["entries"]}
                for name, item in entries.items():
                    data = archive.read(name)
                    self.assertEqual(len(data), item["length"])
                    self.assertEqual(hashlib.sha256(data).hexdigest(), item["sha256"])
                settings = json.loads(archive.read("settings.json"))
                encoded = {item["key"]: item for item in settings["preferences"]}
                self.assertIn("threads", encoded)
                self.assertNotIn("unlisted_secret", encoded)
                self.assertEqual(8, encoded["threads"]["value"])
                self.assertEqual([], json.loads(archive.read("payout-watch.json")))

    def test_rejects_header_journal_with_partial_record(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            header = root / "headers.dat"
            header.write_bytes(b"x" * 81)
            with self.assertRaises(ValueError):
                migration.build_backup(root / "bad.zip", header, None, None)

    def test_rejects_invalid_safety_preferences(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            config = root / "cfg.xml"
            config.write_text('<map><int name="threads" value="100" /></map>', encoding="utf-8")
            with self.assertRaises(ValueError):
                migration.parse_android_preferences(config)

    def test_rejects_non_json_payout_history(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            payout = root / "payout.xml"
            payout.write_text('<map><string name="records">not-json</string></map>', encoding="utf-8")
            with self.assertRaises(json.JSONDecodeError):
                migration.parse_payout_preferences(payout)


if __name__ == "__main__":
    unittest.main()
