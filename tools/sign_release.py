"""Sign a prebuilt ExManga APK using the pinned Kuchie catalog certificate."""
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

PIN = "5073e9e6426bef12ebf3d029ccc1dc6c32a51e0a6c35567d81ed437c3b0647f3"
root = Path(__file__).resolve().parents[1]
os.chdir(root)
out = Path("build/ExManga.apk")
out.unlink(missing_ok=True)
encoded = os.environ.pop("EXMANGA_SIGNING_ZIP_B64", "").strip()
if not encoded:
    sys.exit("Missing EXMANGA_SIGNING_ZIP_B64. Signing stopped.")
catalog = json.loads(Path(sys.argv[1]).read_text())
if catalog["meta"]["signingKeyFingerprint"] != PIN:
    sys.exit("Kuchie catalog signer mismatch. Signing stopped.")
try:
    with zipfile.ZipFile(io.BytesIO(base64.b64decode(encoded, validate=True))) as bundle:
        if any(f.file_size > 32768 for f in bundle.infolist()):
            raise ValueError()
        key = bundle.read("ExManga-signing.p12")
        password = bundle.read("KEY_PASS.txt").decode().rstrip("\r\n")
        if not key or not password or "\n" in password or "\x00" in password:
            raise ValueError()
except Exception:
    sys.exit("Invalid signing bundle. Signing stopped.")
with tempfile.TemporaryDirectory(dir="build") as directory:
    tmp = Path(directory)
    keystore = tmp / "key.p12"
    keystore.write_bytes(key)
    candidate = tmp / "verified.apk"
    result = subprocess.run(
        ["java", "-cp", "build/checks.jar:.cache/apksig.jar:.cache/kotlin-stdlib.jar",
         "SignKt", keystore, "build/unsigned.apk", candidate],
        env={"PATH": os.environ["PATH"], "KEY_PASS": password},
        capture_output=True, text=True, timeout=90,
    )
    if result.returncode or result.stdout.strip() != PIN:
        sys.exit("Signing or signer verification failed. APK withheld.")
    candidate.replace(out)
print("Signer SHA-256:", PIN)
print("APK SHA-256:", hashlib.sha256(out.read_bytes()).hexdigest())
