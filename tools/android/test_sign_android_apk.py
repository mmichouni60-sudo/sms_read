import importlib.util
import pathlib
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

SCRIPT = pathlib.Path(__file__).with_name('sign_android_apk.py')
spec = importlib.util.spec_from_file_location('sign_android_apk', SCRIPT)
signer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signer)


class SigningPreflightTests(unittest.TestCase):
    def test_accepts_colon_delimited_certificate_sha256(self):
        self.assertEqual('12' * 32, signer.fingerprint(':'.join(['12'] * 32)))

    def test_rejects_malformed_hashes(self):
        for value in ('', 'g' * 64, 'a' * 63, 'a' * 65):
            with self.subTest(value=value), self.assertRaises(ValueError):
                signer.fingerprint(value)

    def test_refuses_bad_input_hash_before_external_tools_or_password_prompt(self):
        with tempfile.TemporaryDirectory() as path:
            root = pathlib.Path(path)
            apk, key, output = (root / name for name in ('input.apk', 'key.p12', 'output.apk'))
            apk.write_bytes(b'fixture')
            key.write_bytes(b'not a real key')
            args = SimpleNamespace(input=apk, keystore=key, output=output,
                                   expected_cert='a' * 64, expected_sha256='0' * 64, build_tools=root)
            with patch.object(signer, 'run') as command, patch.object(signer.getpass, 'getpass') as prompt:
                with self.assertRaisesRegex(ValueError, 'SHA-256 mismatch'):
                    signer.sign(args)
                command.assert_not_called()
                prompt.assert_not_called()
            self.assertFalse(output.exists())

    def test_never_overwrites_existing_output(self):
        with tempfile.TemporaryDirectory() as path:
            root = pathlib.Path(path)
            apk, key, output = (root / name for name in ('input.apk', 'key.p12', 'output.apk'))
            for file in (apk, key, output):
                file.write_bytes(b'fixture')
            with self.assertRaises(FileExistsError):
                signer.sign(SimpleNamespace(input=apk, keystore=key, output=output))
            self.assertEqual(b'fixture', output.read_bytes())

    def test_debuggable_package_refused(self):
        badging = "package: name='com.smsread.app' versionCode='5'\napplication-debuggable\n"
        with patch.object(signer, 'run', return_value=badging):
            with self.assertRaises(ValueError):
                signer.package_info('aapt', 'apk')


if __name__ == '__main__':
    unittest.main()
