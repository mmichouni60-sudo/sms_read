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
from server.create_web_user import provision
from uuid import UUID
from server.app.web_auth import COOKIE
from server.app.web_passwords import token_digest
from server.app.main import app


@unittest.skipUnless(os.environ.get("SMS_READ_SQL_INTEGRATION") == "1", "requires isolated SQL Server container")
class SqlServerIntegrationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Integration-only process: connections must physically close before disposable DB cleanup.
        pyodbc.pooling = False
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
            for name in ("001_initial.sql", "002_device_credentials.sql", "003_account_confirmation.sql", "004_account_correction.sql", "005_refah_bank.sql", "006_user_sms_template_profile.sql", "007_web_panel.sql", "008_private_bank_catalog.sql"):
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


    def test_windows_installer_creates_isolated_database_and_restricted_login(self):
        from server.instance_setup import create_database, verify_runtime, dsn
        name = "sms_read_setup_" + uuid4().hex
        login = "sms_read_app_" + secrets.token_hex(8)
        password = "Aa1!" + secrets.token_urlsafe(36)
        runtime = dsn("127.0.0.1,14339", name, username=login, password=password, local_trust=True)
        try:
            create_database(self.admin_dsn, name, login, password)
            verify_runtime(runtime, name)
            with closing(pyodbc.connect(runtime, autocommit=True)) as conn:
                user = str(uuid4())
                conn.cursor().execute("INSERT INTO finance.AppUser(UserId) VALUES (?)", user)
                self.assertEqual(str(conn.cursor().execute("SELECT UserId FROM finance.AppUser").fetchone()[0]).lower(), user)
                with self.assertRaises(pyodbc.Error):
                    conn.cursor().execute("CREATE TABLE dbo.Forbidden (id int)")
            with self.assertRaisesRegex(ValueError, 'Database or login already exists'):
                create_database(self.admin_dsn, name, login, password)
            with closing(pyodbc.connect(runtime, autocommit=True)) as conn:
                self.assertEqual(conn.cursor().execute("SELECT COUNT(*) FROM finance.AppUser").fetchone()[0], 1)
        finally:
            # Generated CI-only names; cleanup never accepts a user database.
            with closing(pyodbc.connect(self.admin_dsn, autocommit=True)) as conn:
                cur = conn.cursor()
                cur.execute("USE [master]")
                login_exists = cur.execute("SELECT SUSER_ID(?)", login).fetchone()[0] is not None
                if login_exists:
                    cur.execute(f"ALTER LOGIN [{login}] DISABLE")
                if cur.execute("SELECT DB_ID(?)", name).fetchone()[0] is not None:
                    # Disable the disposable login and run both statements in one batch:
                    # a pooled connection must not take the single-user slot between calls.
                    cur.execute(f"ALTER DATABASE [{name}] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [{name}];")
                    while cur.nextset():
                        pass
                if login_exists:
                    cur.execute(f"DROP LOGIN [{login}]")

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
        self.assertEqual({row[0] for row in self.query("SELECT BankCode FROM finance.Bank WHERE OwnerUserId IS NULL")}, {
            "MELLI", "MELLAT", "SADERAT", "PARSIAN", "SAMAN", "PASARGAD", "TEJARAT", "KESHAVARZI", "REFAH"
        })

    def test_refah_migration_is_repeatable_and_partial_date_requires_confirmation(self):
        root = Path(__file__).resolve().parents[2]
        self.execute((root / "database/sqlserver/005_refah_bank.sql").read_text(encoding="utf-8"))
        self.assertEqual(self.query("SELECT COUNT(*) FROM finance.Bank WHERE BankCode='REFAH'")[0][0], 1)
        user, device, creds, _ = self.register()
        account = self.create_account(device, creds, bank="REFAH")
        event = self.event(bank_code="REFAH", direction="WITHDRAWAL",
            parser_version="bank-template-1", timestamp_source="RECEIVED",
            occurred_at_utc=None, occurred_at_jalali="08/15 07:13")
        self.assertEqual(self.send(device, creds, event).json()["results"][0]["status"], "accepted")
        self.assertEqual(self.send(device, creds, event).json()["results"][0]["status"], "duplicate")
        row = self.query("SELECT BankCode,OccurredAtUtc,OccurredAtJalali FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
            user, event["event_id"])[0]
        self.assertEqual(tuple(row), ("REFAH", None, "08/15 07:13"))
        self.assertEqual(self.confirm(device, creds, account, event).json()["balance_action"], "no_confirmed_time")
        self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "NO_BALANCE")

    def template(self, **changes):
        return {"template_id": str(uuid4()), "bank_code": "REFAH", "sender": "TEST.BANK",
                "direction": "WITHDRAWAL", "unit": "RIAL",
                "pattern": "حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}",
                "date_layout": "JALALI_MONTH_DAY_DASH", **changes}

    def test_template_profiles_are_separate_per_user_and_shared_across_devices(self):
        a, d1, c1, _ = self.register()
        _, d2, c2, _ = self.register(user_id=a)
        b, d3, c3, _ = self.register()
        path = "/v1/sms-template-profile"
        h1, h2, h3 = self.headers(d1, c1), self.headers(d2, c2), self.headers(d3, c3)
        first = self.client.get(path, headers=h1)
        self.assertEqual(first.status_code, 200)
        self.assertEqual(first.json(), {"schema_version": 1, "revision": 0, "configured": False, "templates": []})
        self.assertEqual(first.headers["cache-control"], "no-store")
        template = self.template()
        saved = self.client.put(path, headers=h1, json={"expected_revision": 0, "templates": [template]})
        self.assertEqual(saved.status_code, 200)
        self.assertEqual(saved.json()["revision"], 1)
        self.assertEqual(saved.json()["templates"][0]["pattern"], template["pattern"])
        self.assertEqual(self.client.get(path, headers=h2).json(), saved.json())
        self.assertEqual(self.client.get(path, headers=h3).json()["revision"], 0)
        encrypted = self.query("SELECT PayloadCipher FROM finance.UserSmsTemplateProfile WHERE UserId=?", a)[0][0]
        self.assertNotIn(template["pattern"].encode(), bytes(encrypted))
        self.assertIn(template["sender"].encode(), self.cipher.decrypt(bytes(encrypted)))
        self.assertEqual(self.query("SELECT COUNT(*) FROM finance.UserSmsTemplateProfile WHERE UserId=?", b)[0][0], 0)
        self.assertEqual(self.client.put(path, headers=h2,
            json={"expected_revision": 0, "templates": []}).status_code, 409)
        no_op = self.client.put(path, headers=h2, json={"expected_revision": 1, "templates": [template]})
        self.assertEqual(no_op.json()["revision"], 1)
        empty = self.client.put(path, headers=h2, json={"expected_revision": 1, "templates": []})
        self.assertEqual(empty.json(), {"schema_version": 1, "revision": 2, "configured": True, "templates": []})
        self.assertEqual(self.client.get(path, headers=h1).json(), empty.json())
        self.assertEqual(self.client.get(path, headers=h3).json()["revision"], 0)

    def test_template_migration_rerun_and_concurrent_revision_writes(self):
        root = Path(__file__).resolve().parents[2]
        self.execute((root / "database/sqlserver/006_user_sms_template_profile.sql").read_text(encoding="utf-8"))
        user, d1, c1, _ = self.register()
        _, d2, c2, _ = self.register(user_id=user)
        path = "/v1/sms-template-profile"
        self.assertEqual(self.client.put(path, headers=self.headers(d1, c1),
            json={"expected_revision": 0, "templates": []}).status_code, 200)
        before = Barrier(2)

        def save(device, credentials, template):
            with TestClient(app) as client:
                before.wait(timeout=10)
                return client.put(path, headers=self.headers(device, credentials),
                    json={"expected_revision": 1, "templates": [template]}).status_code

        with ThreadPoolExecutor(max_workers=2) as executor:
            a = executor.submit(save, d1, c1, self.template())
            b = executor.submit(save, d2, c2, self.template(sender="TEST.OTHER"))
            self.assertCountEqual([a.result(timeout=30), b.result(timeout=30)], [200, 409])
        self.assertEqual(self.client.get(path, headers=self.headers(d1, c1)).json()["revision"], 2)

    def test_template_permissions_catalog_and_unknown_bank(self):
        user, device, credentials, _ = self.register()
        path = "/v1/sms-template-profile"
        headers = self.headers(device, credentials)
        catalog = self.client.get("/v1/sms-template-catalog", headers=headers)
        self.assertEqual(catalog.status_code, 200)
        self.assertIn("REFAH", {bank["bank_code"] for bank in catalog.json()["banks"]})
        unknown = self.client.put(path, headers=headers,
            json={"expected_revision": 0, "templates": [self.template(bank_code="UNKNOWN")]})
        self.assertEqual(unknown.status_code, 422)
        self.assertEqual(self.query("SELECT COUNT(*) FROM finance.UserSmsTemplateProfile WHERE UserId=?", user)[0][0], 0)
        self.assertEqual(self.client.get(path, headers=self.headers(str(uuid4()), credentials)).status_code, 401)
        self.execute("UPDATE finance.Device SET RevokedAtUtc=SYSUTCDATETIME() WHERE DeviceId=?", device)
        self.assertEqual(self.client.get(path, headers=headers).status_code, 403)
        self.assertEqual(self.client.put(path, headers=headers,
            json={"expected_revision": 0, "templates": []}).status_code, 403)
        self.assertEqual(self.client.get("/v1/sms-template-catalog", headers=headers).status_code, 403)

    def test_private_bank_scope_for_panel_catalog_templates_accounts_and_events(self):
        a, d1, c1, _ = self.register()
        other_user, d2, c2, _ = self.register()
        name = "bank-" + uuid4().hex[:20]
        password = "synthetic-web-password"
        provision(UUID(a), name, password)
        other_name = "bank-" + uuid4().hex[:20]
        provision(UUID(other_user), other_name, password)
        origin = "https://panel.test"
        headers = {"Origin": origin, "X-SMS-Panel": "1"}
        h1, h2 = self.headers(d1, c1), self.headers(d2, c2)
        with patch.dict(os.environ, {"PANEL_ORIGIN": origin}), TestClient(app, base_url=origin) as web:
            auth = web.post("/panel/api/login", json={"username": name, "password": password}, headers=headers)
            self.assertEqual(auth.status_code, 200)
            csrf = {**headers, "X-CSRF-Token": auth.json()["csrf_token"]}
            body = {"display_name_fa": "بانک نمونه اختصاصی"}
            self.assertEqual(web.post("/panel/api/banks", json=body, headers=headers).status_code, 403)
            created = web.post("/panel/api/banks", json=body, headers=csrf)
            self.assertEqual(created.status_code, 201)
            code = created.json()["bank_code"]
            self.assertRegex(code, r"^CUSTOM[A-Z]{26}$")
            self.assertEqual(web.post("/panel/api/banks", json=body, headers=csrf).status_code, 409)
            self.assertIn(code, {bank["bank_code"] for bank in web.get("/panel/api/catalog").json()["banks"]})
            self.assertIn(code, {bank["bank_code"] for bank in self.client.get("/v1/sms-template-catalog", headers=h1).json()["banks"]})
            self.assertNotIn(code, {bank["bank_code"] for bank in self.client.get("/v1/sms-template-catalog", headers=h2).json()["banks"]})
            template = self.template(bank_code=code)
            sample = {"template": template, "sample_sender": "TEST.BANK",
                "sample_text": "حساب12345678\nبرداشت2,135,000\nمانده50,812,400\n09/27-10:51"}
            before = self.query("SELECT COUNT(*) FROM finance.SmsTransaction WHERE UserId=?", a)[0][0]
            self.assertEqual(web.post("/panel/api/preview", json=sample, headers=headers).status_code, 403)
            tested = web.post("/panel/api/preview", json=sample, headers=csrf)
            self.assertEqual(tested.status_code, 200)
            self.assertTrue(tested.json()["matched"])
            self.assertEqual(tested.json()["amount_irr"], "2135000")
            self.assertNotIn("12345678", tested.text)
            self.assertEqual(self.query("SELECT COUNT(*) FROM finance.SmsTransaction WHERE UserId=?", a)[0][0], before)
            self.assertEqual(web.get("/panel/api/profile").json()["revision"], 0)
            with TestClient(app, base_url=origin) as other:
                login = other.post("/panel/api/login", json={"username":other_name,"password":password},headers=headers)
                self.assertEqual(login.status_code,200)
                other_csrf = {**headers,"X-CSRF-Token":login.json()["csrf_token"]}
                self.assertEqual(other.post("/panel/api/preview",json=sample,headers=other_csrf).status_code,422)
                other_created = other.post("/panel/api/banks",json=body,headers=other_csrf)
                self.assertEqual(other_created.status_code,201)
                self.assertNotEqual(other_created.json()["bank_code"],code)
                self.assertNotIn(code,{bank["bank_code"] for bank in other.get("/panel/api/catalog").json()["banks"]})
            update = {"expected_revision":0, "templates":[template]}
            self.assertEqual(self.client.put("/v1/sms-template-profile", headers=h2, json=update).status_code, 422)
            self.assertEqual(web.put("/panel/api/profile", json=update, headers=csrf).status_code, 200)
            unauthorized_account = self.client.post("/v1/accounts", headers=h2,
                json={"account_id":str(uuid4()),"bank_code":code,"label":"نمونه"})
            self.assertEqual(unauthorized_account.status_code, 422)
            own = self.create_account(d1,c1,bank=code)
            self.assertIsNotNone(own)
            event = self.event(bank_code=code)
            foreign_event = self.send(d2,c2,event).json()["results"][0]
            self.assertEqual(foreign_event["status"],"rejected")
            self.assertEqual(foreign_event["code"],"UNKNOWN_BANK")
            self.assertEqual(self.send(d1,c1,event).json()["results"][0]["status"],"accepted")
        root = Path(__file__).resolve().parents[2]
        self.execute((root / "database/sqlserver/008_private_bank_catalog.sql").read_text(encoding="utf-8"))
        self.assertEqual(self.query("SELECT COUNT(*) FROM finance.Bank WHERE BankCode=? AND OwnerUserId=?",code,a)[0][0],1)

    def test_web_panel_profile_isolation_csrf_and_mobile_interop(self):
        user_a, device, creds, _ = self.register()
        user_b, _ = self.enrollment()
        name_a, name_b = "web-" + uuid4().hex[:20], "web-" + uuid4().hex[:20]
        password = "synthetic-web-password"
        provision(UUID(user_a), name_a, password)
        provision(UUID(user_b), name_b, password)
        origin = "https://panel.test"
        login_headers = {"Origin": origin, "X-SMS-Panel": "1"}
        with patch.dict(os.environ, {"PANEL_ORIGIN": origin}), TestClient(app, base_url=origin) as web, TestClient(app, base_url=origin) as other:
            self.assertEqual(web.get("/panel").status_code, 200)
            self.assertEqual(web.get("/panel/api/profile").status_code, 401)
            body = {"username": name_a, "password": password}
            self.assertEqual(web.post("/panel/api/login", json=body).status_code, 403)
            self.assertEqual(web.post("/panel/api/login", json=body, headers={**login_headers, "Origin": "https://foreign.test"}).status_code, 403)
            auth = web.post("/panel/api/login", json=body, headers=login_headers)
            self.assertEqual(auth.status_code, 200)
            cookie = auth.headers["set-cookie"].lower()
            for part in ("__host-sms-read-panel=", "httponly", "secure", "samesite=strict", "path=/"):
                self.assertIn(part, cookie)
            self.assertNotIn(password, auth.text)
            token = web.cookies.get(COOKIE)
            self.assertNotIn(token, auth.text)
            self.assertEqual(self.query("SELECT COUNT(*) FROM finance.WebSession WHERE TokenHash=?", token_digest(token))[0][0], 1)
            self.assertEqual(web.get("/panel/api/session").json()["username"], name_a)
            self.assertEqual(web.get("/panel/api/profile").json()["revision"], 0)
            self.assertEqual(web.get("/panel/api/catalog").status_code, 200)
            mutation = {"expected_revision": 0, "templates": [self.template()]}
            self.assertEqual(web.put("/panel/api/profile", json=mutation, headers=login_headers).status_code, 403)
            csrf = {**login_headers, "X-CSRF-Token": auth.json()["csrf_token"]}
            self.assertEqual(web.put("/panel/api/profile", json=mutation, headers={**csrf, "Origin": "https://foreign.test"}).status_code, 403)
            saved = web.put("/panel/api/profile", json=mutation, headers=csrf)
            self.assertEqual(saved.status_code, 200)
            self.assertEqual(saved.json()["revision"], 1)
            actor = self.query("SELECT UpdatedVia,UpdatedByDeviceId FROM finance.UserSmsTemplateProfile WHERE UserId=?", user_a)[0]
            self.assertEqual(tuple(actor), ("WEB", None))
            mobile = self.client.get("/v1/sms-template-profile", headers=self.headers(device, creds))
            self.assertEqual(mobile.json(), saved.json())
            self.assertEqual(web.get("/v1/sms-template-profile").status_code, 422)
            self.assertEqual(other.post("/panel/api/login", json={"username": name_b, "password": password}, headers=login_headers).status_code, 200)
            self.assertEqual(other.get("/panel/api/profile").json()["revision"], 0)
            update = self.client.put("/v1/sms-template-profile", headers=self.headers(device, creds),
                json={"expected_revision": 1, "templates": []})
            self.assertEqual(update.status_code, 200)
            self.assertEqual(update.json()["revision"], 2)
            self.assertEqual(web.put("/panel/api/profile", json={"expected_revision": 1, "templates": []}, headers=csrf).status_code, 409)
            self.assertEqual(web.get("/panel/api/profile").json(), update.json())
            self.assertEqual(web.post("/panel/api/logout", headers=csrf).status_code, 200)
            self.assertEqual(web.get("/panel/api/profile").status_code, 401)
            self.assertEqual(web.get("/panel/api/session", headers={"Cookie": COOKIE + "=" + token}).status_code, 401)

    def test_web_login_lock_password_reset_and_session_expiry(self):
        user, _ = self.enrollment()
        name = "web-" + uuid4().hex[:20]
        password = "synthetic-web-password"
        provision(UUID(user), name, password)
        origin = "https://panel.test"
        headers = {"Origin": origin, "X-SMS-Panel": "1"}
        with patch.dict(os.environ, {"PANEL_ORIGIN": origin}), TestClient(app, base_url=origin) as web:
            auth = web.post("/panel/api/login", json={"username": name, "password": password}, headers=headers)
            self.assertEqual(auth.status_code, 200)
            token = web.cookies.get(COOKIE)
            self.execute("UPDATE finance.WebSession SET CreatedAtUtc=DATEADD(day,-2,SYSUTCDATETIME()),ExpiresAtUtc=DATEADD(day,-1,SYSUTCDATETIME()) WHERE TokenHash=?", token_digest(token))
            self.assertEqual(web.get("/panel/api/session").status_code, 401)
            auth = web.post("/panel/api/login", json={"username": name, "password": password}, headers=headers)
            self.assertEqual(auth.status_code, 200)
            for _ in range(5):
                result = web.post("/panel/api/login", json={"username": name, "password": "wrong-password"}, headers=headers)
                self.assertEqual(result.status_code, 401)
            row = self.query("SELECT FailedAttempts,LockedUntilUtc FROM finance.WebCredential WHERE UserId=?", user)[0]
            self.assertEqual(row[0], 5)
            self.assertIsNotNone(row[1])
            self.assertEqual(web.post("/panel/api/login", json={"username": name, "password": password}, headers=headers).status_code, 401)
            provision(UUID(user), name, "new-synthetic-password", reset=True)
            self.assertEqual(web.get("/panel/api/session").status_code, 401)
            self.assertEqual(web.post("/panel/api/login", json={"username": name, "password": password}, headers=headers).status_code, 401)
            self.assertEqual(web.post("/panel/api/login", json={"username": name, "password": "new-synthetic-password"}, headers=headers).status_code, 200)

    def test_web_panel_migration_is_repeatable(self):
        root = Path(__file__).resolve().parents[2]
        self.execute((root / "database/sqlserver/007_web_panel.sql").read_text(encoding="utf-8"))
        self.assertEqual(self.query("SELECT COUNT(*) FROM sys.columns WHERE object_id=OBJECT_ID('finance.UserSmsTemplateProfile') AND name='UpdatedVia'")[0][0], 1)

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

    def create_account(self, device, credentials, bank="MELLAT", label="حساب روزمره", account_id=None):
        account_id = account_id or str(uuid4())
        response = self.client.post("/v1/accounts", headers=self.headers(device, credentials),
            json={"account_id": account_id, "bank_code": bank, "label": label})
        self.assertEqual(response.status_code, 200)
        return account_id

    def confirm(self, device, credentials, account, event, confirmed_time=None):
        body = {} if confirmed_time is None else {"confirmed_occurred_at_utc": confirmed_time}
        return self.client.post(f"/v1/accounts/{account}/transactions/{event['event_id']}/confirm",
            headers=self.headers(device, credentials), json=body)

    def account_summary(self, device, credentials, account):
        response = self.client.get("/v1/accounts", headers=self.headers(device, credentials))
        self.assertEqual(response.status_code, 200)
        return next(x for x in response.json()["accounts"] if x["account_id"] == account)

    def test_account_creation_idempotency_encryption_and_user_scope(self):
        user, device, creds, _ = self.register()
        _, other_device, other_creds, _ = self.register()
        account = self.create_account(device, creds)
        replay = self.client.post("/v1/accounts", headers=self.headers(device, creds),
            json={"account_id": account, "bank_code": "MELLAT", "label": "حساب روزمره"})
        self.assertEqual(replay.json()["status"], "existing")
        mismatch = self.client.post("/v1/accounts", headers=self.headers(device, creds),
            json={"account_id": account, "bank_code": "MELLAT", "label": "different"})
        self.assertEqual(mismatch.status_code, 409)
        other = self.client.get("/v1/accounts", headers=self.headers(other_device, other_creds))
        self.assertEqual(other.json()["accounts"], [])
        row = self.query("SELECT LabelCipher FROM finance.Account WHERE UserId=? AND AccountId=?", user, account)[0]
        self.assertNotIn("حساب روزمره".encode(), bytes(row[0]))
        self.assertEqual(self.cipher.decrypt(bytes(row[0])).decode(), "حساب روزمره")
        self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "NO_BALANCE")

    def test_explicit_assignment_only_masks_hints_and_preserves_replay(self):
        user, device, creds, _ = self.register()
        first = self.create_account(device, creds, label="حساب اول")
        second = self.create_account(device, creds, label="حساب دوم")
        event = self.event(account_hint="0000000000001234")
        self.assertEqual(self.send(device, creds, event).json()["results"][0]["status"], "accepted")
        row = self.query("SELECT AccountId,AccountHintCipher FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
            user, event["event_id"])[0]
        self.assertIsNone(row[0])
        self.assertEqual(self.cipher.decrypt(bytes(row[1])).decode(), event["account_hint"])
        response = self.client.get("/v1/transactions?unassigned_only=true", headers=self.headers(device, creds))
        self.assertEqual(response.status_code, 200)
        item = response.json()["transactions"][0]
        self.assertEqual(item["account_hint"], "****1234")
        self.assertNotIn("raw_sms", item)
        self.assertNotIn("sender", item)
        self.assertEqual(self.account_summary(device, creds, first)["balance_status"], "NO_BALANCE")
        self.assertEqual(self.account_summary(device, creds, second)["balance_status"], "NO_BALANCE")
        confirmed = self.confirm(device, creds, first, event)
        self.assertEqual(confirmed.status_code, 200)
        self.assertEqual(confirmed.json()["balance_action"], "updated")
        self.assertEqual(self.confirm(device, creds, second, event).status_code, 409)
        self.assertEqual(self.send(device, creds, event).json()["results"][0]["status"], "duplicate")
        self.assertEqual(self.confirm(device, creds, first, event).json()["balance_action"], "unchanged")
        self.assertEqual(self.account_summary(device, creds, first)["balance_irr"], event["balance_irr"])
        response = self.client.get("/v1/transactions?unassigned_only=true", headers=self.headers(device, creds))
        self.assertEqual(response.json()["transactions"], [])

    def test_latest_balance_uses_confirmed_time_not_arrival_order(self):
        user, device, creds, _ = self.register()
        account = self.create_account(device, creds)
        newer = self.event(occurred_at_utc="2026-02-02T00:00:00Z", balance_irr=5000)
        older = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=1000)
        self.send(device, creds, newer, older)
        self.assertEqual(self.confirm(device, creds, account, newer).json()["balance_action"], "updated")
        self.assertEqual(self.confirm(device, creds, account, older).json()["balance_action"], "ignored_older")
        latest = self.account_summary(device, creds, account)
        self.assertEqual(latest["balance_irr"], 5000)
        self.assertEqual(latest["source_event_id"], newer["event_id"])
        self.assertEqual(self.confirm(device, creds, account, newer, "2026-03-01T00:00:00Z").status_code, 409)
        self.assertEqual(self.account_summary(device, creds, account)["balance_irr"], 5000)

    def test_received_time_not_used_without_manual_confirmation(self):
        _, device, creds, _ = self.register()
        account = self.create_account(device, creds)
        event = self.event(timestamp_source="RECEIVED", occurred_at_utc=None, balance_irr=12345)
        self.send(device, creds, event)
        self.assertEqual(self.confirm(device, creds, account, event).json()["balance_action"], "no_confirmed_time")
        self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "NO_BALANCE")
        self.assertEqual(self.confirm(device, creds, account, event, "2026-01-02T00:00:00").status_code, 422)
        self.assertEqual(self.confirm(device, creds, account, event, "2026-01-02T03:30:00+03:30").json()["balance_action"], "updated")
        latest = self.account_summary(device, creds, account)
        self.assertEqual(latest["balance_irr"], 12345)
        self.assertTrue(latest["as_of_utc"].startswith("2026-01-02T00:00:00"))
        missing_balance = self.event(balance_irr=None, occurred_at_utc="2026-03-01T00:00:00Z")
        self.send(device, creds, missing_balance)
        self.assertEqual(self.confirm(device, creds, account, missing_balance).json()["balance_action"], "no_balance")
        self.assertEqual(self.account_summary(device, creds, account)["balance_irr"], 12345)

    def test_equal_timestamp_conflict_is_exposed_until_newer_snapshot(self):
        _, device, creds, _ = self.register()
        account = self.create_account(device, creds)
        a = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=1000)
        b = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=2000)
        c = self.event(occurred_at_utc="2026-02-02T00:00:00Z", balance_irr=3000)
        self.send(device, creds, a, b, c)
        self.assertEqual(self.confirm(device, creds, account, a).json()["balance_action"], "updated")
        self.assertEqual(self.confirm(device, creds, account, b).json()["balance_action"], "conflict")
        summary = self.account_summary(device, creds, account)
        self.assertEqual(summary["balance_status"], "CONFLICT")
        self.assertIsNone(summary["balance_irr"])
        self.assertEqual(self.confirm(device, creds, account, a).json()["balance_action"], "conflict")
        self.assertEqual(self.confirm(device, creds, account, c).json()["balance_action"], "updated")
        self.assertEqual(self.account_summary(device, creds, account)["balance_irr"], 3000)

    def test_account_assignment_rejects_foreign_user_wrong_bank_review_and_revocation(self):
        _, device, creds, _ = self.register()
        _, other_device, other_creds, _ = self.register()
        account = self.create_account(device, creds)
        wrong_bank = self.create_account(device, creds, bank="MELLI")
        foreign = self.create_account(other_device, other_creds)
        valid, review = self.event(), self.event(direction=None)
        self.send(device, creds, valid, review)
        self.assertEqual(self.confirm(device, creds, foreign, valid).status_code, 404)
        self.assertEqual(self.confirm(other_device, other_creds, foreign, valid).status_code, 404)
        self.assertEqual(self.confirm(device, creds, wrong_bank, valid).status_code, 409)
        self.assertEqual(self.confirm(device, creds, account, review).status_code, 409)
        other_list = self.client.get("/v1/transactions", headers=self.headers(other_device, other_creds))
        self.assertEqual(other_list.json()["transactions"], [])
        self.execute("UPDATE finance.Device SET RevokedAtUtc=SYSUTCDATETIME() WHERE DeviceId=?", device)
        self.assertEqual(self.confirm(device, creds, account, valid).status_code, 403)
        self.assertEqual(self.client.get("/v1/accounts", headers=self.headers(device, creds)).status_code, 403)
        self.assertEqual(self.client.get("/v1/transactions", headers=self.headers(device, creds)).status_code, 403)

    def test_concurrent_confirmations_keep_latest_balance(self):
        user, device, creds, _ = self.register()
        _, device2, creds2, _ = self.register(user_id=user)
        account = self.create_account(device, creds)
        older = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=1000)
        newer = self.event(occurred_at_utc="2026-02-02T00:00:00Z", balance_irr=5000)
        self.send(device, creds, older, newer)
        barrier = Barrier(2)

        def post(dev, auth, event):
            with TestClient(app) as client:
                barrier.wait(timeout=10)
                response = client.post(f"/v1/accounts/{account}/transactions/{event['event_id']}/confirm",
                    headers=self.headers(dev, auth), json={})
                self.assertEqual(response.status_code, 200)
                return response.json()["balance_action"]

        with ThreadPoolExecutor(max_workers=2) as executor:
            a = executor.submit(post, device, creds, older)
            b = executor.submit(post, device2, creds2, newer)
            self.assertIn(a.result(timeout=30), ("updated", "ignored_older"))
            self.assertEqual(b.result(timeout=30), "updated")
        latest = self.account_summary(device, creds, account)
        self.assertEqual(latest["balance_irr"], 5000)
        self.assertEqual(latest["source_event_id"], newer["event_id"])

    def test_failed_balance_write_rolls_back_assignment(self):
        user, device, creds, _ = self.register()
        account = self.create_account(device, creds)
        event = self.event(balance_irr=8888)
        self.send(device, creds, event)
        self.execute("ALTER TABLE finance.AccountBalance ADD CONSTRAINT CK_CI_RejectBalance CHECK (BalanceIrr <> 8888)")
        try:
            self.assertEqual(self.confirm(device, creds, account, event).status_code, 503)
            row = self.query("SELECT AccountId,AccountConfirmedAtUtc FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
                user, event["event_id"])[0]
            self.assertIsNone(row[0])
            self.assertIsNone(row[1])
            self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "NO_BALANCE")
        finally:
            self.execute("ALTER TABLE finance.AccountBalance DROP CONSTRAINT IF EXISTS CK_CI_RejectBalance")
        self.assertEqual(self.confirm(device, creds, account, event).json()["balance_action"], "updated")

    def test_transaction_pagination_is_scoped_and_stable(self):
        _, device, creds, _ = self.register()
        _, other_device, other_creds, _ = self.register()
        a, b = self.event(), self.event()
        self.send(device, creds, a, b)
        first = self.client.get("/v1/transactions?limit=1", headers=self.headers(device, creds)).json()
        self.assertEqual(first["transactions"][0]["event_id"], b["event_id"])
        self.assertEqual(first["next_cursor"], b["event_id"])
        second = self.client.get("/v1/transactions", params={"limit": 1, "before": first["next_cursor"]},
            headers=self.headers(device, creds)).json()
        self.assertEqual(second["transactions"][0]["event_id"], a["event_id"])
        self.assertIsNone(second["next_cursor"])
        self.assertEqual(self.client.get("/v1/transactions", params={"before": b["event_id"]},
            headers=self.headers(other_device, other_creds)).status_code, 404)


    def correct(self, device, creds, event, source, target, revision):
        return self.client.post(f"/v1/transactions/{event['event_id']}/correct-account",
            headers=self.headers(device, creds), json={
                "expected_account_id": source, "destination_account_id": target,
                "expected_revision": revision,
            })

    def test_move_latest_rebuilds_both_balances_and_records_audit(self):
        user, device, creds, _ = self.register()
        source = self.create_account(device, creds, label="اول")
        target = self.create_account(device, creds, label="دوم")
        older = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=1000)
        latest = self.event(occurred_at_utc="2026-02-03T00:00:00Z", balance_irr=5000)
        destination_old = self.event(occurred_at_utc="2026-02-02T00:00:00Z", balance_irr=3000)
        self.send(device, creds, older, latest, destination_old)
        self.confirm(device, creds, source, older)
        initial = self.confirm(device, creds, source, latest).json()
        self.confirm(device, creds, target, destination_old)
        response = self.correct(device, creds, latest, source, target, initial["assignment_revision"])
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.json()["account_id"], target)
        self.assertEqual(response.json()["assignment_revision"], initial["assignment_revision"] + 1)
        self.assertEqual(self.account_summary(device, creds, source)["balance_irr"], 1000)
        self.assertEqual(self.account_summary(device, creds, target)["source_event_id"], latest["event_id"])
        self.assertEqual(self.account_summary(device, creds, target)["balance_irr"], 5000)
        audit = self.query("""
            SELECT a.PreviousAccountId,a.DestinationAccountId,a.DeviceId,a.PreviousConfirmedOccurredAtUtc
            FROM finance.AccountCorrectionAudit a JOIN finance.SmsTransaction t ON t.TransactionId=a.TransactionId
            WHERE t.UserId=? AND t.EventId=?
        """, user, latest["event_id"])
        self.assertEqual(len(audit), 1)
        self.assertEqual(tuple(str(v).lower() for v in audit[0][:3]), (source, target, device))
        self.assertEqual(audit[0][3], datetime(2026, 2, 3))
        self.assertEqual(self.send(device, creds, latest).json()["results"][0]["status"], "duplicate")
        self.assertEqual(self.correct(device, creds, latest, source, target, initial["assignment_revision"]).status_code, 409)

    def test_unassign_resolves_conflict_and_rejects_stale_confirm(self):
        _, device, creds, _ = self.register()
        account = self.create_account(device, creds)
        a = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=1000)
        b = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=2000)
        self.send(device, creds, a, b)
        first = self.confirm(device, creds, account, a).json()
        second = self.confirm(device, creds, account, b).json()
        self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "CONFLICT")
        removed = self.correct(device, creds, b, account, None, second["assignment_revision"])
        self.assertEqual(removed.status_code, 200, removed.text)
        self.assertEqual(self.account_summary(device, creds, account)["balance_irr"], 1000)
        # Legacy client with no revision may not undo the explicit unlink.
        self.assertEqual(self.confirm(device, creds, account, b).status_code, 409)
        path = f"/v1/accounts/{account}/transactions/{b['event_id']}/confirm"
        stale = self.client.post(path, headers=self.headers(device, creds), json={"expected_revision": 0})
        self.assertEqual(stale.status_code, 409)
        items = self.client.get("/v1/transactions?unassigned_only=true", headers=self.headers(device, creds)).json()["transactions"]
        self.assertEqual(len(items), 1)
        self.assertIsNone(items[0]["confirmed_occurred_at_utc"])
        self.assertFalse(items[0]["account_confirmed"])
        self.assertEqual(items[0]["assignment_revision"], removed.json()["assignment_revision"])
        valid = self.client.post(path, headers=self.headers(device, creds),
            json={"expected_revision": items[0]["assignment_revision"]})
        self.assertEqual(valid.status_code, 200)
        self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "CONFLICT")
        self.assertEqual(self.correct(device, creds, a, account, None, first["assignment_revision"]).status_code, 200)
        self.assertEqual(self.account_summary(device, creds, account)["balance_irr"], 2000)
        self.assertEqual(self.correct(device, creds, b, account, None, valid.json()["assignment_revision"]).status_code, 200)
        self.assertEqual(self.account_summary(device, creds, account)["balance_status"], "NO_BALANCE")

    def test_move_can_create_conflict_and_preserves_unknown_time(self):
        _, device, creds, _ = self.register()
        source = self.create_account(device, creds, label="اول")
        target = self.create_account(device, creds, label="دوم")
        a = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=1000)
        b = self.event(occurred_at_utc="2026-02-01T00:00:00Z", balance_irr=2000)
        unknown = self.event(timestamp_source="RECEIVED", occurred_at_utc=None, balance_irr=9999)
        self.send(device, creds, a, b, unknown)
        r = self.confirm(device, creds, source, a).json()
        self.confirm(device, creds, target, b)
        u = self.confirm(device, creds, source, unknown).json()
        self.assertEqual(self.correct(device, creds, a, source, target, r["assignment_revision"]).status_code, 200)
        self.assertEqual(self.account_summary(device, creds, source)["balance_status"], "NO_BALANCE")
        self.assertEqual(self.account_summary(device, creds, target)["balance_status"], "CONFLICT")
        self.assertEqual(self.correct(device, creds, unknown, source, target, u["assignment_revision"]).status_code, 200)
        self.assertEqual(self.account_summary(device, creds, target)["balance_status"], "CONFLICT")

    def test_correction_rejects_wrong_bank_foreign_user_wrong_revision_and_revoked(self):
        _, device, creds, _ = self.register()
        _, other_device, other_creds, _ = self.register()
        source = self.create_account(device, creds)
        wrong = self.create_account(device, creds, bank="MELLI")
        foreign = self.create_account(other_device, other_creds)
        event = self.event()
        self.send(device, creds, event)
        revision = self.confirm(device, creds, source, event).json()["assignment_revision"]
        self.assertEqual(self.correct(device, creds, event, source, wrong, revision).status_code, 409)
        self.assertEqual(self.correct(device, creds, event, source, foreign, revision).status_code, 404)
        self.assertEqual(self.correct(other_device, other_creds, event, foreign, None, revision).status_code, 404)
        self.assertEqual(self.correct(device, creds, event, source, None, revision + 1).status_code, 409)
        self.assertEqual(self.correct(device, creds, event, source, source, revision).status_code, 422)
        self.assertEqual(self.account_summary(device, creds, source)["balance_irr"], event["balance_irr"])
        self.execute("UPDATE finance.Device SET RevokedAtUtc=SYSUTCDATETIME() WHERE DeviceId=?", device)
        self.assertEqual(self.correct(device, creds, event, source, None, revision).status_code, 403)

    def test_correction_rollback_preserves_snapshot_assignment_and_audit(self):
        user, device, creds, _ = self.register()
        source = self.create_account(device, creds)
        target = self.create_account(device, creds, label="مقصد")
        event = self.event()
        self.send(device, creds, event)
        revision = self.confirm(device, creds, source, event).json()["assignment_revision"]
        self.execute("ALTER TABLE finance.AccountCorrectionAudit WITH NOCHECK ADD CONSTRAINT CK_CI_RejectAudit CHECK(AssignmentRevision<0)")
        # NOCHECK leaves existing audit rows intact but rejects new ones.
        try:
            self.assertEqual(self.correct(device, creds, event, source, target, revision).status_code, 503)
            row = self.query("SELECT AccountId,AssignmentRevision FROM finance.SmsTransaction WHERE UserId=? AND EventId=?",
                user, event["event_id"])[0]
            self.assertEqual(str(row[0]).lower(), source)
            self.assertEqual(row[1], revision)
            self.assertEqual(self.account_summary(device, creds, source)["balance_irr"], event["balance_irr"])
            self.assertEqual(self.account_summary(device, creds, target)["balance_status"], "NO_BALANCE")
        finally:
            self.execute("ALTER TABLE finance.AccountCorrectionAudit DROP CONSTRAINT IF EXISTS CK_CI_RejectAudit")
        self.assertEqual(self.correct(device, creds, event, source, target, revision).status_code, 200)

    def test_two_devices_cannot_correct_same_revision_twice(self):
        user, device, creds, _ = self.register()
        _, device2, creds2, _ = self.register(user_id=user)
        source = self.create_account(device, creds)
        target1 = self.create_account(device, creds, label="مقصد یک")
        target2 = self.create_account(device, creds, label="مقصد دو")
        event = self.event()
        self.send(device, creds, event)
        revision = self.confirm(device, creds, source, event).json()["assignment_revision"]
        barrier = Barrier(2)

        def post(dev, auth, target):
            with TestClient(app) as client:
                barrier.wait(timeout=10)
                return client.post(f"/v1/transactions/{event['event_id']}/correct-account", headers=self.headers(dev, auth),
                    json={"expected_account_id": source, "destination_account_id": target,
                          "expected_revision": revision}).status_code

        with ThreadPoolExecutor(max_workers=2) as executor:
            a = executor.submit(post, device, creds, target1)
            b = executor.submit(post, device2, creds2, target2)
            self.assertEqual(sorted([a.result(timeout=30), b.result(timeout=30)]), [200, 409])
        balances = [self.account_summary(device, creds, target)["balance_irr"] for target in (target1, target2)]
        self.assertEqual(balances.count(event["balance_irr"]), 1)
        self.assertEqual(balances.count(None), 1)
        self.assertEqual(self.account_summary(device, creds, source)["balance_status"], "NO_BALANCE")


if __name__ == "__main__":
    unittest.main()
