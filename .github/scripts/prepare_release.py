"""Verify the signed extension and prepare the already checked-out Mihon repo branch."""
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

from rotation import APK_DIR, LEGACY, MODULE, require, tool, verify_signatures

PACKAGE = "eu.kanade.tachiyomi.extension.ru.remanga"
SOURCE = "8983242087533137528"


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, obj, indent=None):
    text = json.dumps(obj, indent=indent, separators=(",", ":") if indent is None else None)
    path.write_text(text + "\n", encoding="utf-8")
    require(load(path) == obj, f"Invalid {path}")


def verify(apk, version, code):
    verify_signatures(apk)
    badging = subprocess.check_output([tool("aapt2"), "dump", "badging", apk], encoding="utf-8")
    expected = f"package: name='{PACKAGE}' versionCode='{code}' versionName='{version}'"
    require(badging.startswith(expected) and "minSdkVersion:'26'" in badging.splitlines(),
            "Wrong APK identity, version or minimum SDK")


def verify_repository(repo, code):
    # Keep the existing store identity during migration. A future switch must be reviewed separately.
    require(load(repo / "repo.json")["meta"]["signingKeyFingerprint"] == LEGACY,
            "Transition requires the original store fingerprint")
    current, = load(repo / "index.min.json")
    require(current["pkg"] == PACKAGE and code > current["code"], "Release must advance the index")


def prepare(repo):
    info = load(MODULE / "build/keiyoushi-source-info.json")
    version, code = info["versionName"], info["versionCode"]
    require(re.fullmatch(r"1\.6\.\d{1,3}", version), "Unexpected version format")
    require(code == 106000 + int(version.split(".")[-1]), "Invalid version code")
    require(info["packageName"] == PACKAGE and info["module"] == "ru.remanga", "Wrong package")
    source, = info["sources"]
    require(str(source["id"]) == SOURCE and source["lang"] == "ru" and source["name"] == "Remanga"
            and source["baseUrl"] == "https://remanga.org", "Unexpected source identity")
    verify_repository(repo, code)
    apk = APK_DIR / f"tachiyomi-ru.remanga-v{version}.apk"
    verify(apk, version, code)

    # Keep old APKs for devices with a cached index.
    (repo / "apk").mkdir(exist_ok=True)
    (repo / "icon").mkdir(exist_ok=True)
    shutil.copyfile(apk, repo / "apk" / apk.name)
    shutil.copyfile(apk, "Remanga.apk")
    shutil.copyfile(MODULE / "res/drawable-xxxhdpi/remanga_logo.png", repo / "icon" / f"{PACKAGE}.png")
    source["id"] = SOURCE
    index = [dict(name="Tachiyomi: Remanga", pkg=PACKAGE, apk=apk.name, lang="ru", code=code,
                  version=version, nsfw=1, sources=[source])]
    write_json(repo / "index.min.json", index)
    write_json(repo / "index.json", index, 2)
    published, = load(repo / "index.min.json")
    require((repo / "apk" / published["apk"]).read_bytes() == apk.read_bytes() == Path("Remanga.apk").read_bytes(),
            "Repository APK does not match signed release")
    with open(os.environ["GITHUB_ENV"], "a", encoding="utf-8") as env:
        env.write(f"version={version}\ncode={code}\napk={apk.as_posix()}\n")


if __name__ == "__main__":
    prepare(Path(sys.argv[1]))
