"""Sign the transition APK and Suwayomi JAR outside Gradle."""
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile

LEGACY = "707c7a401975a24137992e1811cbde44d378f5719628e840d1a41e06932888ff"
CURRENT = "aa678cc104e1f2e7139d8cea8f39b9bbd1116758a89662e05cdb9d56e467533b"
LINEAGE = Path(__file__).resolve().parents[1] / "remanga.lineage"
LINEAGE_SHA256 = "ce290e8e9159de5df7a2a63b9d82d9be8dc948077c96674915392d34a3f42ed5"
MODULE = Path("src/ru/remanga")
APK_DIR = MODULE / "build/outputs/apk/release"
UNSIGNED_JAR = MODULE / "build/intermediates/extension_jar/release/unsigned.jar"
JAR_DIR = MODULE / "build/outputs/jar/release"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def tool(name):
    suffix = (".bat" if name == "apksigner" else ".exe") if os.name == "nt" else ""
    return Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0" / (name + suffix)


def apksigner(*args):
    return subprocess.check_output([tool("apksigner"), *args], encoding="utf-8")


def check_lineage(output):
    digests = re.findall(r"^Signer #\d+ in lineage certificate SHA-256 digest: (\w+)$", output, re.M)
    require(digests == [LEGACY, CURRENT], "Expected the original and new certificates in order")
    flags = re.findall(r"^Has (.+?) capability\s*:\s*(true|false)$", output, re.M)
    expected = ["installed data", "shared UID", "permission", "rollback", "auth"]
    require([key for key, _ in flags] == expected * 2, "Missing lineage capabilities")
    require([value for _, value in flags] == ["true", "false", "false", "false", "false",
                                               "true", "true", "true", "false", "true"],
            "Unexpected certificate capabilities")


def check_ranges(output):
    ranges = re.findall(
        r"^Signer \(minSdkVersion=(\d+), maxSdkVersion=(\d+)\) certificate SHA-256 digest: (\w+)$",
        output, re.M,
    )
    require(len(ranges) == 2 and set(ranges) == {("24", "32", LEGACY), ("33", "2147483647", CURRENT)},
            "Unexpected APK signing certificates or SDK ranges")
    require("Number of signers: 1" in output.splitlines(), "Parallel signers are not allowed")
    for scheme in ("v2", "v3", "v3.1"):
        require(f"Verified using {scheme} scheme (APK Signature Scheme {scheme}): true" in output.splitlines(),
                f"Missing valid {scheme} signature")


def verify_signatures(apk):
    check_ranges(apksigner("verify", "--verbose", "--print-certs", apk))
    for low, high in (("26", "27"), ("28", "32")):
        output = apksigner("verify", "--min-sdk-version", low, "--max-sdk-version", high, "--print-certs", apk)
        require(re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", output, re.M) == [LEGACY],
                f"Incorrect signer for API {low}–{high}")
    check_lineage(apksigner("lineage", "--in", apk, "--print-certs"))


def sign_jar(unsigned, output, keystore):
    # JARs have no Android signing lineage. Use only the current, private signing key.
    options = ["-keystore", keystore, "-storetype", "PKCS12", "-storepass:env", "REMANGA_KEYSTORE_PASSWORD"]
    certificate = subprocess.check_output(["keytool", "-exportcert", *options, "-alias", "remanga"])
    require(hashlib.sha256(certificate).hexdigest() == CURRENT, "Unexpected JAR signing certificate")
    output.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["jarsigner", *options, "-signedjar", output, unsigned, "remanga"], check=True)
    subprocess.run(["jarsigner", "-verify", "-strict", *options, output, "remanga"], check=True)


def sign():
    require(hashlib.sha256(LINEAGE.read_bytes()).hexdigest() == LINEAGE_SHA256, "Unexpected signing lineage")
    check_lineage(apksigner("lineage", "--in", LINEAGE, "--print-certs"))
    apk, = APK_DIR.glob("*.apk")
    require(re.fullmatch(r"tachiyomi-ru\.remanga-v1\.6\.\d{1,3}\.apk", apk.name), "Unexpected APK name")
    with tempfile.TemporaryDirectory() as folder:
        def signer(prefix):
            password = prefix + "_PASSWORD"
            require(os.environ.get(password), "Missing " + password)
            path = Path(folder) / (prefix + ".p12")
            path.write_bytes(base64.b64decode(os.environ.pop(prefix + "_BASE64"), validate=True))
            return path, ["--ks", path, "--ks-key-alias", "remanga", "--ks-pass", "env:" + password,
                          "--key-pass", "env:" + password]

        _, old = signer("REMANGA_LEGACY_KEYSTORE")
        current_store, new = signer("REMANGA_KEYSTORE")
        signed = Path(folder) / "signed.apk"
        apksigner("sign", "--out", signed, *old, "--next-signer", *new, "--lineage", LINEAGE,
                  "--rotation-min-sdk-version", "33", "--v4-signing-enabled", "false", apk)
        verify_signatures(signed)
        sign_jar(UNSIGNED_JAR, JAR_DIR / apk.with_suffix(".jar").name, current_store)
        apk.write_bytes(signed.read_bytes())


if __name__ == "__main__":
    sign()
