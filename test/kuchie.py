"""Run a built APK in the server distributed with Kuchie's iOS runtime v17."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
apk = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else root / "build/unsigned.apk"
if not apk.is_file():
    sys.exit("Build the APK with python3 build.py first")

url = "https://github.com/kuchie-app/Kuchie/releases/download/ios-runtime-v17/MExtensionServer-ios.jar"
expected = "859e92899db83be544b23f745214292ad2adf4c039142be16c4c66a94457e742"
jar = root / ".cache/MExtensionServer-ios-v17.jar"
jar.parent.mkdir(exist_ok=True)
if not jar.is_file():
    subprocess.run(["curl", "-fsSL", "--retry", "2", url, "-o", jar], check=True)
if hashlib.sha256(jar.read_bytes()).hexdigest() != expected:
    sys.exit(f"Invalid Kuchie runtime checksum: {jar}")

def run_test(test, home, *args):
    subprocess.run([
        "java", f"-Duser.home={home}", f"-Dsuwayomi.tachidesk.config.server.rootDir={home}",
        "-cp", jar, root / "test" / test, apk, home, *args,
    ], cwd=home, check=True, timeout=60)

with tempfile.TemporaryDirectory() as home:
    run_test("CatalogKuchieTest.java", home)

with tempfile.TemporaryDirectory() as home:
    for phase in ("", "restore", "expire", "forget", "guest"):
        run_test("KuchieTest.java", home, *([phase] if phase else []))
        for settings in Path(home).rglob("*.xml"):
            data = settings.read_bytes()
            if any(raw in data for raw in (b"fixture-session", b"test-only", b"demo@example.invalid")):
                sys.exit("Unprotected login information in runtime settings")
