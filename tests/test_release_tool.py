import base64
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives.serialization import BestAvailableEncryption
from cryptography.hazmat.primitives.serialization.pkcs12 import serialize_key_and_certificates


TOOL = Path(__file__).resolve().parents[1] / "scripts" / "volna-patch.py"
PASSWORD = "throwaway-test-key"


class ReleaseToolTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Volna test")])
        now = datetime.now(timezone.utc)
        cls.cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
                    .public_key(cls.key.public_key()).serial_number(1)
                    .not_valid_before(now).not_valid_after(now + timedelta(days=1))
                    .sign(cls.key, hashes.SHA256()))
        cls.keystore = serialize_key_and_certificates(
            b"test", cls.key, cls.cert, None, BestAvailableEncryption(PASSWORD.encode())
        )

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.output = self.root / "updates"
        self.key_path = self.root / "test.p12"
        self.key_path.write_bytes(self.keystore)
        self.target = self.root / "volna-9.8.7.apk"
        self.write_apk(self.target, b"new")
        self.apk_package = "app.volna.android"
        self.apk_version_name = "9.8.7"
        self.apk_version_code = 987
        self.apk_signer = self.cert.fingerprint(hashes.SHA256()).hex()

    @staticmethod
    def write_apk(path, version):
        with ZipFile(path, "w") as apk:
            apk.writestr("version", version)
            apk.writestr("classes.dex", bytes(range(256)) * 16)

    def android_tool_output(self, command, **_):
        if command == ("aapt2", "dump", "badging", str(self.target)):
            return (f"package: name='{self.apk_package}' versionCode='{self.apk_version_code}' "
                    f"versionName='{self.apk_version_name}' platformBuildVersionName='14'\n")
        if command == ("apksigner", "verify", "--print-certs", str(self.target)):
            return f"Signer #1 certificate SHA-256 digest: {self.apk_signer}\n"
        self.fail(f"unexpected Android SDK command {command}")

    def run_tool(self, *args):
        with (patch("sys.argv", [str(TOOL), *map(str, args)]),
              patch("getpass.getpass", return_value=PASSWORD),
              patch("subprocess.check_output", side_effect=self.android_tool_output)):
            runpy.run_path(str(TOOL), run_name="__main__")

    def publish(self, *args):
        self.run_tool("publish", "--version", "9.8.7", "--code", "987",
                      "--target", self.target, "--key", self.key_path, "--out", self.output, *args)
        manifest = json.loads((self.output / "release.json").read_text(encoding="utf-8"))
        payload = base64.b64decode(manifest["payload"], validate=True)
        self.key.public_key().verify(base64.b64decode(manifest["signature"], validate=True),
                                     b"volna-app-update-v1\0" + payload, padding.PKCS1v15(), hashes.SHA256())
        release = json.loads(payload)
        self.assertEqual(release["schema"], 1)
        self.assertEqual(release["version"], "9.8.7")
        self.assertEqual(release["versionCode"], 987)
        self.assertEqual(release["apkSize"], self.target.stat().st_size)
        self.assertEqual(release["apkSha256"], hashlib.sha256(self.target.read_bytes()).hexdigest())
        return release

    def test_full_apk_release(self):
        self.assertEqual(self.publish()["patches"], {})
        self.assertEqual({path.name for path in self.output.iterdir()}, {"release.json"})

    def test_rejects_legacy_application_id(self):
        self.apk_package = "app.volna"
        with self.assertRaisesRegex(ValueError, "target APK must have package"):
            self.publish()
        self.assertFalse((self.output / "release.json").exists())

    def test_rejects_wrong_apk_version(self):
        for version, code in (("9.8.6", 987), ("9.8.7", 986)):
            with self.subTest(version=version, code=code):
                self.apk_version_name = version
                self.apk_version_code = code
                with self.assertRaisesRegex(ValueError, "target APK version does not match"):
                    self.publish()
                self.assertFalse((self.output / "release.json").exists())

    def test_rejects_wrong_apk_signer(self):
        self.apk_signer = "0" * 64
        with self.assertRaisesRegex(ValueError, "one signer matching the PKCS#12 certificate"):
            self.publish()
        self.assertFalse((self.output / "release.json").exists())

    def test_release_with_patches(self):
        first = self.root / "first.apk"
        second = self.root / "second.apk"
        self.write_apk(first, b"old")
        self.write_apk(second, b"older")
        patches = self.publish("--base", first, "--base", second)["patches"]
        self.assertEqual(len(patches), 2)
        for source in (first, second):
            with self.subTest(source=source.name):
                metadata = patches[hashlib.sha256(source.read_bytes()).hexdigest()]
                delta = self.output / metadata["file"]
                self.assertEqual(metadata["size"], delta.stat().st_size)
                self.assertEqual(metadata["sha256"], hashlib.sha256(delta.read_bytes()).hexdigest())
                restored = self.root / "restored.apk"
                self.run_tool("apply", "--base", source, "--patch", delta, "--out", restored)
                self.assertEqual(restored.read_bytes(), self.target.read_bytes())


if __name__ == "__main__":
    unittest.main()
