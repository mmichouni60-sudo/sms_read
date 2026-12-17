"""Opt-in integration tests. Only ever connect to a dedicated local SQL Server container."""
import os
import secrets
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import datetime
from pathlib import Path
from threading import Barrier
from unittest.mock import patch
from uuid import uuid4

import pyodbc
from cryptography.fernet import Fernet
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi.testclient import TestClient

from server.app.config import config
from server.app.device_auth import digest
from server.app.main import app


@unittest.skipUnless(os.environ.get("SMS_READ_SQL_INTEGRATION") == "1", "requires isolated SQL Server container")
class SqlServerIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        password = os.environ["SMS_READ_TEST_SQL_PASSWORD"]
        if not password or any(ch in password for ch in ";{}"):
            raise ValueError("Invalid local SQL test password")
        # No production connection string is accepted. Dedicated loopback port only.
        base = (
            "Driver={ODBC Driver 18 for SQL Server};Server=127.0.0.1,14339;"
            "UID=sa;PWD=" + password + ";Encrypt=yes;TrustServerCertificate=yes;"
        )
        cls.admin_dsn = base + "Database=master;"
        cls.db_name = "sms_read_ci_" + uuid4().hex
        cls.dsn = base + "Database=" + cls.db_name + ";"
        deadline = time.monotonic() + 120
        while True:
            try:
                with closing(pyodbc.connect(cls.admin_dsn, autocommit=True, timeout=3)) as connection:
                    connection.cursor().execute("SELECT 1").fetchone()
                break
            except pyodbc.Error:
                if time.monotonic() >= deadline:
                    raise RuntimeError("Dedicated SQL Server container did not become ready") from None
                time.sleep(2)

        with closing(pyodbc.connect(cls.admin_dsn, autocommit=True)) as connection:
            connection.cursor().execute(f"CREATE DATABASE [{cls.db_name}]")
        cls.addClassCleanup(cls.drop_database)

        root = Path(__file__).resolve().parents[2]
        with closing(pyodbc.connect(cls.dsn, autocommit=True)) as connection:
            cursor = connection.cursor()
            for name in ("001_initial.sql", "002_device_credentials.sql"):
                cursor.execute((root / "database/sqlserver" / name).read_text(encoding="utf-8"))
                # Drain all results so errors in later statements cannot be missed.
                while cursor.nextset():
                    pass

        private = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        encryption_key = Fernet.generate_key()
        cls.cipher = Fernet(encryption_key)
        env = {
            "SQLSERVER_CONNECTION_STRING": cls.dsn,
            "JWT_PRIVATE_KEY_PEM": private.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption()
            ).decode("ascii"),
            "JWT_PUBLIC_KEY_PEM": private.public_key().public_bytes(
                serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
            ).decode("ascii"),
            "SMS_ENCRYPTION_KEY_BASE64": encryption_key.decode("ascii"),
        }
        env_patch = patch.dict(os.environ, env)
        env_patch.start()
        config.cache_clear()
        cls.addClassCleanup(config.cache_clear)
        cls.addClassCleanup(env_patch.stop)

    @classmethod
    def drop_database(cls):
        # The identifier is generated above, never accepted from an external source.
        with closing(pyodbc.connect(cls.admin_dsn, autocommit=True)) as connection:
            cursor = connection.cursor()
            cursor.execute(f"ALTER DATABASE [{cls.db_name}] SET SINGLE_USER WITH ROLLBACK IMMEDIATE")
            cursor.execute(f"DROP DATABASE [{cls.db_name}]")

    def setUp(self):
        self.client = TestClient(app)
        self.addCleanup(self.client.close)

    def query(self, statement, *params):
        with closing(pyodbc.connect(self.dsn, autocommit=True)) as connection:
            return connection.cursor().execute(statement, *params).fetchall()

    def execute(self, statement, *params):
        with closing(pyodbc.connect(self.dsn, autocommit=False)) as connection:
            cursor = connection.cursor()
            cursor.execute(statement, *params)
            while cursor.nextset():
                pass
            connection.commit()

    def enrollment(self, seconds=900, user_id=None):
        if user_id is None:
            user_id = str(uuid4())
            self.execute("INSERT INTO finance.AppUser(UserId) VALUES (?)", user_id)
        token = secrets.token_urlsafe(48)
        self.execute(
            "INSERT INTO finance.DeviceEnrollment(TokenHash,UserId,ExpiresAtUtc) "
            "VALUES (?,?,DATEADD(second,?,SYSUTCDATETIME()))",
            digest(token), user_id, seconds
        )
        return user_id, token

    def register(self, user_id=None):
        user_id, token = self.enrollment(user_id=user_id)
        device_id = str(uuid4())
        response = self.client.post("/v1/auth/device/register", json={
            "device_id": device_id, "enrollment_token": token
        })
        self.assertEqual(response.status_code, 200)
        return user_id, device_id, response.json(), token

    def headers(self, device_id, credentials):
        return {"Authorization": "Bearer " + credentials["access_token"], "X-Device-Id": device_id}

    def event(self, **overrides):
        return {
            "event_id": str(uuid4()),
            "bank_code": "MELLAT",
            "direction": "DEPOSIT",
            "amount_irr": 1500000,
            "balance_irr": 4500000,
            "account_hint": "****1234",
            "occurred_at_utc": "2026-01-02T03:04:05+03:30",
            "occurred_at_jalali": "1404/10/12 03:04",
            "timestamp_source": "BANK",
            "received_at_utc": "2026-01-02T00:00:00Z",
            "sender": "TEST_BANK",
            "raw_sms": "پیام آزمایشی تراکنش بانکی",
            "parser_version": "synthetic-1",
            "confidence": 0.9,
            **overrides,
        }

    def send(self, device_id, credentials, *events):
        return self.client.post("/v1/transactions/batch",
            headers=self.headers(device_id, credentials), json={"transactions": events})

    def count(self, user_id, event_id):
        return self.query("SELECT COUNT(*) FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
            user_id, event_id)[0][0]

    def test_schema_has_required_banks(self):
        self.assertEqual({row[0] for row in self.query("SELECT BankCode FROM finance.Bank")}, {
            "MELLI", "MELLAT", "SADERAT", "PARSIAN", "SAMAN", "PASARGAD", "TEJARAT", "KESHAVARZI"
        })

    def test_enrollment_and_refresh_are_single_use(self):
        user, device, credentials, token = self.register()
        self.assertEqual(self.query(
            "SELECT COUNT(*) FROM finance.DeviceEnrollment WHERE TokenHash=? AND UsedAtUtc IS NOT NULL",
            digest(token))[0][0], 1)
        replay = self.client.post("/v1/auth/device/register", json={
            "device_id": str(uuid4()), "enrollment_token": token
        })
        self.assertEqual(replay.status_code, 401)
        old_refresh = credentials["refresh_token"]
        wrong_device = self.client.post("/v1/auth/device/refresh", json={
            "device_id": str(uuid4()), "refresh_token": old_refresh
        })
        self.assertEqual(wrong_device.status_code, 401)
        response = self.client.post("/v1/auth/device/refresh", json={
            "device_id": device, "refresh_token": old_refresh
        })
        self.assertEqual(response.status_code, 200)
        rotated = response.json()
        self.assertNotEqual(digest(rotated["refresh_token"]), digest(old_refresh))
        replay = self.client.post("/v1/auth/device/refresh", json={
            "device_id": device, "refresh_token": old_refresh
        })
        self.assertEqual(replay.status_code, 401)
        self.assertEqual(self.query(
            "SELECT COUNT(*) FROM finance.DeviceRefresh WHERE DeviceId=? AND UsedAtUtc IS NULL",
            device)[0][0], 1)
        event = self.event()
        self.assertEqual(self.send(device, rotated, event).json()["results"][0]["status"], "accepted")
        self.assertEqual(self.count(user, event["event_id"]), 1)

    def test_expired_credentials_are_rejected(self):
        _, expired = self.enrollment(seconds=-60)
        response = self.client.post("/v1/auth/device/register", json={
            "device_id": str(uuid4()), "enrollment_token": expired
        })
        self.assertEqual(response.status_code, 401)
        _, device, credentials, _ = self.register()
        self.execute("UPDATE finance.DeviceRefresh SET ExpiresAtUtc=DATEADD(second,-1,SYSUTCDATETIME()) WHERE TokenHash=?",
            digest(credentials["refresh_token"]))
        response = self.client.post("/v1/auth/device/refresh", json={
            "device_id": device, "refresh_token": credentials["refresh_token"]
        })
        self.assertEqual(response.status_code, 401)

    def test_persistence_encryption_and_idempotency(self):
        user, device, credentials, _ = self.register()
        event = self.event()
        first = self.send(device, credentials, event)
        self.assertEqual(first.status_code, 200)
        self.assertEqual(first.json()["results"][0]["status"], "accepted")
        replay = self.send(device, credentials, event)
        self.assertEqual(replay.json()["results"][0]["status"], "duplicate")
        changed = self.send(device, credentials, {**event, "amount_irr": 42})
        self.assertEqual(changed.json()["results"][0]["code"], "EVENT_ID_COLLISION")
        self.assertEqual(self.count(user, event["event_id"]), 1)
        row = self.query(
            "SELECT AmountIrr,BalanceIrr,SenderCipher,RawSmsCipher,OccurredAtUtc,OccurredAtJalali,ParseStatus,AccountId "
            "FROM finance.SmsTransaction WHERE UserId=? AND EventId=?", user, event["event_id"])[0]
        self.assertEqual(tuple(row[:2]), (1500000, 4500000))
        self.assertNotIn(event["raw_sms"].encode(), bytes(row[3]))
        self.assertNotIn(event["sender"].encode(), bytes(row[2]))
        self.assertEqual(self.cipher.decrypt(bytes(row[3])).decode(), event["raw_sms"])
        self.assertEqual(self.cipher.decrypt(bytes(row[2])).decode(), event["sender"])
        self.assertEqual(row[4], datetime(2026, 1, 1, 23, 34, 5))
        self.assertEqual(row[5], event["occurred_at_jalali"])
        self.assertEqual(row[6], "PARSED")
        self.assertIsNone(row[7])  # A masked hint is not a verified account identity.

    def test_partial_batch_rejects_unknown_bank_and_preserves_valid_event(self):
        user, device, credentials, _ = self.register()
        valid, invalid = self.event(), self.event(bank_code="NOT_A_BANK")
        response = self.send(device, credentials, valid, invalid)
        self.assertEqual(response.status_code, 200)
        results = response.json()["results"]
        self.assertEqual(results[0]["status"], "accepted")
        self.assertEqual(results[1]["code"], "UNKNOWN_BANK")
        self.assertEqual(self.count(user, valid["event_id"]), 1)
        self.assertEqual(self.count(user, invalid["event_id"]), 0)

    def test_invalid_sql_bigint_is_rejected_before_persistence(self):
        user, device, credentials, _ = self.register()
        for invalid in ({"amount_irr": 2**63}, {"balance_irr": 2**63}, {"bank_code": ""}):
            with self.subTest(invalid=invalid):
                event = self.event(**invalid)
                self.assertEqual(self.send(device, credentials, event).status_code, 422)
                self.assertEqual(self.count(user, event["event_id"]), 0)

    def test_revoked_device_and_mismatched_identity_cannot_sync(self):
        user, device, credentials, _ = self.register()
        old_event = self.event()
        self.assertEqual(self.send(device, credentials, old_event).json()["results"][0]["status"], "accepted")
        candidate = self.event()
        self.assertEqual(self.send(str(uuid4()), credentials, candidate).status_code, 401)
        self.execute("UPDATE finance.Device SET RevokedAtUtc=SYSUTCDATETIME() WHERE DeviceId=?", device)
        response = self.send(device, credentials, candidate, old_event)
        self.assertEqual(response.status_code, 200)
        self.assertEqual([x["code"] for x in response.json()["results"]], ["DEVICE_NOT_REGISTERED"] * 2)
        self.assertEqual(self.count(user, candidate["event_id"]), 0)
        self.assertEqual(self.client.post("/v1/auth/device/refresh", json={
            "device_id": device, "refresh_token": credentials["refresh_token"]
        }).status_code, 401)

    def test_same_event_id_is_isolated_by_user(self):
        user_a, device_a, creds_a, _ = self.register()
        user_b, device_b, creds_b, _ = self.register()
        event = self.event()
        self.assertEqual(self.send(device_a, creds_a, event).json()["results"][0]["status"], "accepted")
        self.assertEqual(self.send(device_b, creds_b, event).json()["results"][0]["status"], "accepted")
        self.assertEqual(self.count(user_a, event["event_id"]), 1)
        self.assertEqual(self.count(user_b, event["event_id"]), 1)

    def test_incomplete_event_is_retained_for_review(self):
        user, device, credentials, _ = self.register()
        event = self.event(bank_code=None, direction=None, amount_irr=None, balance_irr=None)
        response = self.send(device, credentials, event)
        self.assertEqual(response.json()["results"][0]["status"], "accepted")
        row = self.query("SELECT ParseStatus, AccountId FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
            user, event["event_id"])[0]
        self.assertEqual(row[0], "REVIEW")
        self.assertIsNone(row[1])

    def test_concurrent_retries_do_not_create_duplicate_rows(self):
        user, device, credentials, _ = self.register()
        event = self.event()
        barrier = Barrier(2)

        def post():
            with TestClient(app) as client:
                barrier.wait(timeout=10)
                response = client.post("/v1/transactions/batch",
                    headers=self.headers(device, credentials), json={"transactions": [event]})
                self.assertEqual(response.status_code, 200)
                return response.json()["results"][0]["status"]

        with ThreadPoolExecutor(max_workers=2) as executor:
            a = executor.submit(post)
            b = executor.submit(post)
            self.assertCountEqual([a.result(timeout=30), b.result(timeout=30)], ["accepted", "duplicate"])
        self.assertEqual(self.count(user, event["event_id"]), 1)

    def test_unexpected_sql_error_rolls_back_whole_batch(self):
        user, device, credentials, _ = self.register()
        valid, failing = self.event(), self.event(amount_irr=7777)
        self.execute("ALTER TABLE finance.SmsTransaction ADD CONSTRAINT CK_CI_ForcedRollback CHECK (AmountIrr <> 7777)")
        def constraint_count():
            return self.query("SELECT COUNT(*) FROM sys.check_constraints WHERE parent_object_id=OBJECT_ID('finance.SmsTransaction') AND name='CK_CI_ForcedRollback'")[0][0]
        try:
            self.assertEqual(constraint_count(), 1)
            response = self.send(device, credentials, valid, failing)
            self.assertEqual(response.status_code, 503)
            self.assertEqual(self.count(user, valid["event_id"]), 0)
            self.assertEqual(self.count(user, failing["event_id"]), 0)
            self.assertEqual(constraint_count(), 1)
        finally:
            self.execute("ALTER TABLE finance.SmsTransaction DROP CONSTRAINT IF EXISTS CK_CI_ForcedRollback")
        self.assertEqual(self.send(device, credentials, valid).json()["results"][0]["status"], "accepted")
        self.assertEqual(self.count(user, valid["event_id"]), 1)


if __name__ == "__main__":
    unittest.main()
