"""Verify the signed extension and prepare the already checked-out Mihon repo branch."""
import json
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

from rotation import APK_DIR, JAR_DIR, LEGACY, MODULE, require, tool, verify_signatures

PACKAGE = "eu.kanade.tachiyomi.extension.ru.remanga"
SOURCE = "8983242087533137528"
STORE_URL = "https://raw.githubusercontent.com/ichinya/mihon-remanga/repo"
PAGES_URL = "https://ichinya.github.io/mihon-remanga"
SCHEMA = Path(__file__).with_name("extension_store.proto").resolve()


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


def verify_jar(jar, version, code):
    android = "{http://schemas.android.com/apk/res/android}"
    with zipfile.ZipFile(jar) as archive:
        manifest = ET.fromstring(archive.read("AndroidManifest.xml"))
        require(manifest.get("package") == PACKAGE and manifest.get(android + "versionName") == version
                and manifest.get(android + "versionCode") == str(code), "Wrong JAR identity or version")
        require("keiyoushi/source/Generated.class" in archive.namelist(), "Missing JAR source factory")
        require("META-INF/REMANGA.SF" in archive.namelist(), "Missing JAR signature")


def verify_repository(repo, code):
    # Keep the existing store identity during migration. A future switch must be reviewed separately.
    store = load(repo / "repo.json")
    require(store["meta"]["signingKeyFingerprint"] == LEGACY,
            "Transition requires the original store fingerprint")
    # Both mirrors serve this file. A redirect would also move existing Pages users to raw GitHub.
    require(store.get("index_v2") is None, "Legacy store must not redirect to another index")
    current, = load(repo / "index.min.json")
    require(current["pkg"] == PACKAGE and code > current["code"], "Release must advance the index")
    return store


def encode_store(meta, info, apk_name, base_url):
    source, = info["sources"]
    require(info["extensionLib"] == "1.6" and info["contentWarning"] == 2,
            "Expected Remanga API 1.6 with mixed content")
    quote = json.dumps
    message = f"""
name: {quote(meta["name"])}
badge_label: {quote(meta["shortName"] or meta["name"])}
signing_key: {quote(meta["signingKeyFingerprint"])}
contact {{ website: {quote(meta["website"])} }}
extension_list {{
  extensions {{
    name: {quote(info["name"])}
    package_name: {quote(info["packageName"])}
    resources {{
      apk_url: {quote(f"{base_url}/apk/{apk_name}")}
      icon_url: {quote(f"{base_url}/icon/{PACKAGE}.png")}
      jar_url: {quote(f"{base_url}/jar/{Path(apk_name).stem}.jar")}
    }}
    extension_lib: {quote(info["extensionLib"])}
    version_code: {info["versionCode"]}
    version_name: {quote(info["versionName"])}
    content_warning: MIXED
    sources {{
      id: {source["id"]}
      name: {quote(source["name"])}
      language: {quote(source["lang"])}
      home_url: {quote(source["baseUrl"])}
    }}
  }}
}}
"""
    return subprocess.check_output(
        ["protoc", "--encode=ExtensionStore", SCHEMA.name], cwd=SCHEMA.parent, input=message.encode("utf-8")
    )


def write_indexes(repo, info, apk_name, store):
    source, = info["sources"]
    # Legacy clients expect a decimal string. The protobuf schema stores the full int64.
    index = [dict(name="Tachiyomi: Remanga", pkg=PACKAGE, apk=apk_name, lang="ru", code=info["versionCode"],
                  version=info["versionName"], nsfw=1, sources=[dict(source, id=SOURCE)])]
    # Store resource URLs are absolute. Keep the Pages fallback independent of raw GitHub.
    for filename, base_url in (("index.pb", STORE_URL), ("index.pages.pb", PAGES_URL)):
        binary = encode_store(store["meta"], info, apk_name, base_url)
        path = repo / filename
        path.write_bytes(binary)
        require(binary and path.read_bytes() == binary, f"Invalid {filename}")
    write_json(repo / "index.min.json", index)
    write_json(repo / "index.json", index, 2)


def prepare(repo):
    info = load(MODULE / "build/keiyoushi-source-info.json")
    version, code = info["versionName"], info["versionCode"]
    require(re.fullmatch(r"1\.6\.\d{1,3}", version), "Unexpected version format")
    require(code == 106000 + int(version.split(".")[-1]), "Invalid version code")
    require(info["packageName"] == PACKAGE and info["module"] == "ru.remanga", "Wrong package")
    source, = info["sources"]
    require(str(source["id"]) == SOURCE and source["lang"] == "ru" and source["name"] == "Remanga"
            and source["baseUrl"] == "https://remanga.org", "Unexpected source identity")
    store = verify_repository(repo, code)
    apk = APK_DIR / f"tachiyomi-ru.remanga-v{version}.apk"
    jar = JAR_DIR / apk.with_suffix(".jar").name
    verify(apk, version, code)
    verify_jar(jar, version, code)

    # Keep old packages for clients with a cached index.
    (repo / "apk").mkdir(exist_ok=True)
    (repo / "jar").mkdir(exist_ok=True)
    (repo / "icon").mkdir(exist_ok=True)
    shutil.copyfile(apk, repo / "apk" / apk.name)
    shutil.copyfile(jar, repo / "jar" / jar.name)
    shutil.copyfile(apk, "Remanga.apk")
    shutil.copyfile(MODULE / "res/drawable-xxxhdpi/remanga_logo.png", repo / "icon" / f"{PACKAGE}.png")
    write_indexes(repo, info, apk.name, store)
    published, = load(repo / "index.min.json")
    require((repo / "apk" / published["apk"]).read_bytes() == apk.read_bytes() == Path("Remanga.apk").read_bytes(),
            "Repository APK does not match signed release")
    require((repo / "jar" / jar.name).read_bytes() == jar.read_bytes(), "Repository JAR does not match signed release")
    with open(os.environ["GITHUB_ENV"], "a", encoding="utf-8") as env:
        env.write(f"version={version}\ncode={code}\napk={apk.as_posix()}\njar={jar.as_posix()}\n")


if __name__ == "__main__":
    prepare(Path(sys.argv[1]))
