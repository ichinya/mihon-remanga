import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from prepare_release import PACKAGE, verify_repository
from rotation import CURRENT, LEGACY, LINEAGE, LINEAGE_SHA256, check_lineage, check_ranges


class RotationTest(unittest.TestCase):
    def test_pinned_lineage(self):
        self.assertEqual(hashlib.sha256(LINEAGE.read_bytes()).hexdigest(), LINEAGE_SHA256)

    def test_sdk_ranges(self):
        valid = "\n".join([
            "Number of signers: 1",
            *[f"Verified using {v} scheme (APK Signature Scheme {v}): true" for v in ("v2", "v3", "v3.1")],
            f"Signer (minSdkVersion=33, maxSdkVersion=2147483647) certificate SHA-256 digest: {CURRENT}",
            f"Signer (minSdkVersion=24, maxSdkVersion=32) certificate SHA-256 digest: {LEGACY}",
        ])
        check_ranges(valid)
        for bad in (valid.replace("signers: 1", "signers: 2"), valid.replace("=33,", "=28,"),
                    valid.replace(CURRENT, LEGACY), valid.replace(LEGACY, "0" * 64),
                    valid.replace("v3.1): true", "v3.1): false"), valid.split("Signer (")[0]):
            with self.assertRaises(ValueError):
                check_ranges(bad)

    def test_no_rollback_or_extra_capabilities(self):
        lines = []
        for i, cert in enumerate([LEGACY, CURRENT], 1):
            lines.append(f"Signer #{i} in lineage certificate SHA-256 digest: {cert}")
            for name in ("installed data", "shared UID", "permission", "rollback", "auth"):
                allowed = name == "installed data" or (i == 2 and name != "rollback")
                lines.append(f"Has {name} capability : {str(allowed).lower()}")
        valid = "\n".join(lines)
        check_lineage(valid)
        for bad in (valid.replace(LEGACY, CURRENT), valid.replace("rollback capability : false", "rollback capability : true"),
                    valid.replace("auth capability : false", "auth capability : true"),
                    valid.replace("installed data capability : true", "installed data capability : false")):
            with self.assertRaises(ValueError):
                check_lineage(bad)

    def test_only_advance_original_store(self):
        with tempfile.TemporaryDirectory() as folder:
            repo = Path(folder)
            (repo / "index.min.json").write_text(json.dumps([{"pkg": PACKAGE, "code": 106232}]))
            meta = repo / "repo.json"
            meta.write_text(json.dumps({"meta": {"signingKeyFingerprint": LEGACY}}))
            verify_repository(repo, 106233)
            for code in (106232, 106231):
                with self.assertRaises(ValueError):
                    verify_repository(repo, code)
            meta.write_text(json.dumps({"meta": {"signingKeyFingerprint": CURRENT}}))
            with self.assertRaises(ValueError):
                verify_repository(repo, 106233)
