"""Run a built APK in the server distributed with Kuchie's iOS runtime v18."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
apk = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else root / "build/unsigned.apk"
if not apk.is_file():
    sys.exit("Build the APK with python3 build.py first")

url = "https://github.com/kuchie-app/Kuchie/releases/download/ios-runtime-v18/MExtensionServer-ios.jar"
expected = "195bbd9d3852655385c89c6faddc7015bdb64f81445beaf53ab8d54f3ff772ab"
jar = root / ".cache/MExtensionServer-ios-v18.jar"
jar.parent.mkdir(exist_ok=True)
if not jar.is_file():
    subprocess.run(["curl", "-fsSL", "--retry", "2", url, "-o", jar], check=True)
if hashlib.sha256(jar.read_bytes()).hexdigest() != expected:
    sys.exit(f"Invalid Kuchie runtime checksum: {jar}")

with tempfile.TemporaryDirectory() as home:
    for phase in ("", "restore", "expire", "forget", "guest"):
        subprocess.run([
            "java", f"-Duser.home={home}", f"-Dsuwayomi.tachidesk.config.server.rootDir={home}",
            "-cp", jar, root / "test/KuchieTest.java", apk, home, *([phase] if phase else []),
        ], cwd=home, check=True, timeout=60)
        for settings in Path(home).rglob("*.xml"):
            data = settings.read_bytes()
            if any(raw in data for raw in (b"fixture-session", b"test-only", b"demo@example.invalid")):
                sys.exit("Unprotected login information in runtime settings")
