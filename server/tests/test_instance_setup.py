import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from server.instance_setup import (config_path, database_name, dsn, network_settings,
                                  validated_network, write_instance, ROOT)


class InstanceSetupTests(unittest.TestCase):
    def test_only_dedicated_names_and_no_repo_secrets(self):
        for name in ("master", "DWH", "SMS_Read_Dev];DROP TABLE x", "SMS_Read_"):
            with self.assertRaises(ValueError):
                database_name(name)
        self.assertEqual(database_name("SMS_Read_Dev"), "SMS_Read_Dev")
        with self.assertRaises(ValueError):
            config_path(ROOT / ".instance.json")

    def test_encrypted_sql_connection_and_local_development_exception(self):
        v = dsn("localhost", "SMS_Read_Dev", username="tester", password="P;a}ss")
        self.assertIn("Encrypt=yes;TrustServerCertificate=no;", v)
        self.assertIn("PWD={P;a}}ss};", v)
        with self.assertRaises(ValueError):
            dsn("sql.example.invalid", "SMS_Read_Dev", local_trust=True)
        self.assertIn("TrustServerCertificate=yes", dsn(r"localhost\SQLEXPRESS", "master", local_trust=True))

    def test_network_modes_never_default_to_open_listener(self):
        local = network_settings()
        self.assertEqual(local["listen"], "127.0.0.1")
        self.assertIsNone(local["origin"])
        external = network_settings("external", origin="https://sms.example.invalid")
        self.assertEqual(external["listen"], "127.0.0.1")
        self.assertEqual(validated_network(external), external)
        with self.assertRaises(ValueError):
            validated_network(dict(external, listen="0.0.0.0"))
        for origin in ("http://example.invalid", "https://user:pass@example.invalid",
                       "https://example.invalid/panel", "https://example.invalid?x=y", "https://example.invalid:0"):
            with self.assertRaises(ValueError):
                network_settings("external", origin=origin)
        with self.assertRaises(ValueError):
            network_settings("lan", origin="https://sms.example.invalid:8443", listen="0.0.0.0")
        with self.assertRaises(ValueError):
            network_settings("lan", origin="https://sms.example.invalid:8443", listen="192.168.1.10")
        with patch("server.instance_setup.ssl.SSLContext") as tls:
            lan = network_settings("lan", origin="https://sms.example.invalid:8443",
                                   listen="192.168.1.10", cert="cert.pem", key="key.pem")
            self.assertEqual(lan["listen"], "192.168.1.10")
            tls.return_value.load_cert_chain.assert_called_once()

    def test_fresh_config_cannot_overwrite_and_network_change_preserves_keys(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "instance.json"
            original = {"key": "synthetic", "network": network_settings()}
            write_instance(path, original)
            with self.assertRaises(FileExistsError):
                write_instance(path, {"key": "wrong"})
            self.assertEqual(json.loads(path.read_text()), original)
            changed = dict(original, network=network_settings("external", origin="https://sms.example.invalid"))
            write_instance(path, changed, replace=True)
            self.assertEqual(json.loads(path.read_text()), changed)

    def test_private_tls_cli_keeps_existing_instance_unchanged_except_network(self):
        from server.instance_setup import keys, main, load_instance
        from uuid import uuid4
        from io import StringIO
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "instance.json"
            instance = dict(db_name="SMS_Read_Dev", sql_dsn="synthetic", user_id=str(uuid4()),
                            network=network_settings(), **keys())
            write_instance(path, instance)
            args = ["instance_setup", "--config", str(path), "private-tls", "--listen", "192.168.1.10"]
            with patch("sys.argv", args), patch("sys.stdout", new_callable=StringIO) as out:
                main()
                self.assertIn("SHA-256 (Android): ", out.getvalue())
            new = load_instance(path)
            self.assertEqual(new["network"]["origin"], "https://192.168.1.10:8443")
            self.assertEqual({k: v for k, v in new.items() if k != "network"},
                             {k: v for k, v in instance.items() if k != "network"})
            with patch("sys.argv", args), patch("sys.stdout", new_callable=StringIO):
                main()
            self.assertEqual(new, load_instance(path))
