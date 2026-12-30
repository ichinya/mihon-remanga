"""Keep the latest two stable Remanga releases without deleting tags or store files."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

from rotation import require


def obsolete_releases(releases, current):
    stable = [r for r in releases if not r["draft"] and not r["prerelease"]
              and re.fullmatch(r"v1\.6\.\d+", r["tag_name"])]
    stable.sort(key=lambda r: int(r["tag_name"].split(".")[-1]), reverse=True)
    require(stable and stable[0]["tag_name"] == current, "Unexpected newest release")
    return stable[2:]


def verify_store_copies(repo, release):
    stem = "tachiyomi-ru.remanga-" + release["tag_name"]
    apk = repo / "apk" / (stem + ".apk")
    files = {"Remanga.apk": apk, apk.name: apk, stem + ".jar": repo / "jar" / (stem + ".jar")}
    for asset in release["assets"]:
        name = asset["name"]
        require(name in files, f"Unexpected release asset: {name}")
        digest = hashlib.sha256(files[name].read_bytes()).hexdigest()
        require(asset["digest"] == "sha256:" + digest, f"Missing matching store copy of {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo", type=Path, help="Checkout of the published repo branch")
    parser.add_argument("--apply", action="store_true", help="Delete releases after verification")
    args = parser.parse_args()
    index, = json.loads((args.repo / "index.min.json").read_text(encoding="utf-8"))
    current = "v" + index["version"]
    url = f"repos/{os.environ['GITHUB_REPOSITORY']}/releases"
    pages = json.loads(subprocess.check_output(["gh", "api", url + "?per_page=100", "--paginate", "--slurp"]))
    old = obsolete_releases((r for page in pages for r in page), current)
    for release in old:
        verify_store_copies(args.repo, release)
    latest = json.loads(subprocess.check_output(["gh", "api", url + "/latest"]))
    require(latest["tag_name"] == current, "Latest release does not match the published store")
    for release in old:
        print("Deleting" if args.apply else "Would delete", release["tag_name"])
        if args.apply:
            subprocess.run(["gh", "api", "--method", "DELETE", f"{url}/{release['id']}"], check=True)


if __name__ == "__main__":
    main()
