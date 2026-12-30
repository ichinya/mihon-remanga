import hashlib
import os
import secrets
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from prepare_release import (PACKAGE, PAGES_URL, SCHEMA, SOURCE, STORE_URL, load, verify_jar,
                             verify_repository, write_indexes, write_json)
from rotation import LEGACY, sign_jar


class StoreTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.repo = Path(folder.name)
        self.meta = dict(name="Remanga", shortName="Remanga", website="https://remanga.org",
                         signingKeyFingerprint=LEGACY)
        self.store = dict(meta=self.meta, index_v2=None)
        self.source = dict(name="Remanga", lang="ru", id=int(SOURCE), baseUrl="https://remanga.org")
        self.info = dict(name="Remanga", packageName=PACKAGE, versionName="1.6.235", versionCode=106235,
                         extensionLib="1.6", contentWarning=2, sources=[self.source])
        write_json(self.repo / "repo.json", self.store, indent=2)
        write_json(self.repo / "index.min.json", [dict(pkg=PACKAGE, code=106232)])

    def test_parallel_indexes_preserve_legacy_store_across_updates(self):
        original = (self.repo / "repo.json").read_bytes()
        for version in (235, 236):
            self.info.update(versionName=f"1.6.{version}", versionCode=106000 + version)
            apk = f"tachiyomi-ru.remanga-v1.6.{version}.apk"
            store = verify_repository(self.repo, self.info["versionCode"])
            write_indexes(self.repo, self.info, apk, store)
            self.assertEqual((self.repo / "repo.json").read_bytes(), original)
            self.assertIsNone(load(self.repo / "repo.json")["index_v2"])
            legacy, = load(self.repo / "index.min.json")
            self.assertEqual(load(self.repo / "index.json"), [legacy])
            self.assertEqual(legacy["sources"], [dict(self.source, id=SOURCE)])
            self.assertEqual(legacy["apk"], apk)
            self.assertEqual(legacy["code"], self.info["versionCode"])

            binary = (self.repo / "index.pb").read_bytes()
            decoded = subprocess.check_output(
                ["protoc", "--decode=ExtensionStore", SCHEMA.name], cwd=SCHEMA.parent, input=binary
            ).decode()
            for expected in (
                f'signing_key: "{LEGACY}"', 'badge_label: "Remanga"', 'website: "https://remanga.org"',
                f'package_name: "{PACKAGE}"', f'apk_url: "{STORE_URL}/apk/{apk}"',
                f'icon_url: "{STORE_URL}/icon/{PACKAGE}.png"', 'extension_lib: "1.6"',
                f'jar_url: "{STORE_URL}/jar/{Path(apk).stem}.jar"',
                f'version_code: {legacy["code"]}', f'version_name: "{legacy["version"]}"',
                'content_warning: MIXED', f'id: {SOURCE}', 'language: "ru"', 'home_url: "https://remanga.org"',
            ):
                self.assertIn(expected, decoded)
            fields = [line.strip() for line in decoded.splitlines()]
            self.assertEqual(fields.count("extensions {"), 1)
            self.assertEqual(fields.count("sources {"), 1)
            # Check the on-wire tags independently of the schema used to encode the store.
            raw = subprocess.check_output(["protoc", "--decode_raw"], input=binary).decode()
            self.assertIn("101 {", raw)
            self.assertIn("501: ", raw)
            self.assertIn("7: 2", raw)
            self.assertIn(f"1: {SOURCE}", raw)
            mirror = subprocess.check_output(
                ["protoc", "--decode=ExtensionStore", SCHEMA.name], cwd=SCHEMA.parent,
                input=(self.repo / "index.pages.pb").read_bytes()
            ).decode()
            self.assertEqual(mirror, decoded.replace(STORE_URL, PAGES_URL))
            self.assertNotIn("raw.githubusercontent.com", mirror)

    def test_reject_automatic_redirects(self):
        for url in (f"{STORE_URL}/index.pb", f"{PAGES_URL}/index.pages.pb", "https://example.org/index.pb"):
            with self.subTest(url=url):
                write_json(self.repo / "repo.json", dict(self.store, index_v2=url))
                with self.assertRaisesRegex(ValueError, "redirect"):
                    verify_repository(self.repo, self.info["versionCode"])

    def test_reject_inconsistent_build_metadata(self):
        for change in (dict(contentWarning=1), dict(extensionLib="1.4")):
            with self.assertRaises(ValueError):
                write_indexes(self.repo, dict(self.info, **change), "Remanga.apk", self.store)
        self.assertEqual(load(self.repo / "repo.json"), self.store)
        self.assertFalse((self.repo / "index.pb").exists())

    def test_suwayomi_jar_requires_pinned_key_and_matching_version(self):
        unsigned = self.repo / "unsigned.jar"
        signed = self.repo / "signed.jar"
        with zipfile.ZipFile(unsigned, "w") as archive:
            archive.writestr("keiyoushi/source/Generated.class", b"fixture")
            archive.writestr("AndroidManifest.xml", f"""<manifest package="{PACKAGE}"
                xmlns:android="http://schemas.android.com/apk/res/android"
                android:versionCode="106235" android:versionName="1.6.235" />""")
        with self.assertRaisesRegex(ValueError, "signature"):
            verify_jar(unsigned, "1.6.235", 106235)

        key = self.repo / "test.p12"
        opts = ["-alias", "remanga", "-keystore", key, "-storetype", "PKCS12",
                "-storepass:env", "REMANGA_KEYSTORE_PASSWORD"]
        with patch.dict(os.environ, REMANGA_KEYSTORE_PASSWORD=secrets.token_hex(16)):
            subprocess.run(["keytool", "-genkeypair", *opts, "-keyalg", "RSA", "-dname", "CN=Store test"],
                           check=True, capture_output=True)
            with self.assertRaisesRegex(ValueError, "certificate"):
                sign_jar(unsigned, signed, key)
            self.assertFalse(signed.exists())
            cert = subprocess.check_output(["keytool", "-exportcert", *opts])
            with patch("rotation.CURRENT", hashlib.sha256(cert).hexdigest()):
                sign_jar(unsigned, signed, key)
        verify_jar(signed, "1.6.235", 106235)
        with self.assertRaisesRegex(ValueError, "version"):
            verify_jar(signed, "1.6.236", 106236)
