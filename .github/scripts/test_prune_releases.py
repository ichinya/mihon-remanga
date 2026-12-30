import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from prune_releases import main, obsolete_releases, verify_store_copies


def release(number, draft=False, prerelease=False):
    return dict(tag_name=f"v1.6.{number}", draft=draft, prerelease=prerelease)


class ReleaseRetentionTest(unittest.TestCase):
    def test_keep_two_stable_versions_even_with_gaps(self):
        releases = [release(99), release(238), release(235), release(236), release(232),
                    release(240, draft=True), release(234, prerelease=True), release("238-beta")]
        self.assertEqual(obsolete_releases(releases, "v1.6.238"), [release(235), release(232), release(99)])

    def test_no_deletion_with_one_or_two_releases(self):
        for versions in ([release(238)], [release(238), release(236)]):
            self.assertEqual(obsolete_releases(versions, "v1.6.238"), [])

    def test_reject_stale_index(self):
        with self.assertRaises(ValueError):
            obsolete_releases([release(240), release(238), release(236)], "v1.6.238")

    @patch("builtins.print")
    def test_only_apply_deletes_by_release_id_and_requires_matching_latest(self, _print):
        pages = [[release(238), release(236)], [dict(release(235), id=42, assets=[])]]
        with tempfile.TemporaryDirectory() as folder, patch.dict("os.environ", GITHUB_REPOSITORY="owner/repo"):
            (Path(folder) / "index.min.json").write_text('[{"version":"1.6.238"}]')
            for args, latest in (([], 238), (["--apply"], 236), (["--apply"], 238)):
                replies = [json.dumps(pages), json.dumps(release(latest))]
                with patch("sys.argv", ["prune_releases.py", folder, *args]), \
                        patch("subprocess.check_output", side_effect=replies), patch("subprocess.run") as run:
                    if latest != 238:
                        with self.assertRaises(ValueError):
                            main()
                    else:
                        main()
                    if args and latest == 238:
                        run.assert_called_once_with(["gh", "api", "--method", "DELETE", "repos/owner/repo/releases/42"],
                                                    check=True)
                    else:
                        run.assert_not_called()

    def test_verify_apk_alias_and_jar_before_deletion(self):
        with tempfile.TemporaryDirectory() as folder:
            repo = Path(folder)
            entry = release(238)
            entry["assets"] = []
            for ext in ("apk", "jar"):
                name = f"tachiyomi-ru.remanga-v1.6.238.{ext}"
                (repo / ext).mkdir()
                (repo / ext / name).write_bytes(ext.encode())
                digest = "sha256:" + hashlib.sha256(ext.encode()).hexdigest()
                entry["assets"].append(dict(name=name, digest=digest))
            entry["assets"].append(dict(name="Remanga.apk", digest=entry["assets"][0]["digest"]))
            verify_store_copies(repo, entry)
            entry["assets"][-1]["digest"] = "sha256:wrong"
            with self.assertRaises(ValueError):
                verify_store_copies(repo, entry)
