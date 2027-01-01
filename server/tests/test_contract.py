import unittest
from unittest.mock import patch
import os
from uuid import uuid4
from fastapi.testclient import TestClient
from pydantic import ValidationError
from server.app.main import app, canonical_hash
from server.app.models import TransactionIn
from server.app.device_auth import digest
from server.app.accounts import AccountCorrection, AccountConfirmation

class ContractTests(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(app)

    def test_health(self):
        self.assertEqual(self.client.get("/health").json(), {"status": "ok"})

    def test_register_validation(self):
        self.assertEqual(self.client.post("/v1/auth/device/register", json={"device_id": str(uuid4()), "enrollment_token": "short"}).status_code, 422)

    def test_refresh_validation(self):
        self.assertEqual(self.client.post("/v1/auth/device/refresh", json={}).status_code, 422)

    def test_digest(self):
        self.assertEqual(len(digest("example")), 32)
        self.assertNotEqual(digest("example"), digest("different"))

    def test_batch_requires_auth(self):
        self.assertIn(self.client.post("/v1/transactions/batch", json={"transactions": []}).status_code, (401, 422))

    def test_payload_hash(self):
        item = TransactionIn(event_id=uuid4(), timestamp_source="RECEIVED", received_at_utc="2026-01-01T00:00:00Z", sender="TEST", raw_sms="synthetic")
        self.assertEqual(canonical_hash(item), canonical_hash(item.model_copy()))
        self.assertNotEqual(canonical_hash(item), canonical_hash(item.model_copy(update={"raw_sms": "changed"})))

    def test_sql_bigint_and_bank_code_limits(self):
        base = dict(event_id=uuid4(), timestamp_source="RECEIVED", received_at_utc="2026-01-01T00:00:00Z", sender="TEST", raw_sms="synthetic")
        for field in ("amount_irr", "balance_irr"):
            with self.subTest(field=field), self.assertRaises(ValidationError):
                TransactionIn(**base, **{field: 2**63})
            self.assertEqual(getattr(TransactionIn(**base, **{field: 2**63-1}), field), 2**63-1)
        with self.assertRaises(ValidationError):
            TransactionIn(**base, bank_code="")

    def test_timezone_required(self):
        with self.assertRaises(ValidationError):
            TransactionIn(event_id=uuid4(), timestamp_source="RECEIVED", received_at_utc="2026-01-01T00:00:00", sender="TEST", raw_sms="synthetic")

    def test_account_correction_requires_revision_source_and_explicit_destination(self):
        source = uuid4()
        for invalid in (
            {"expected_account_id": source, "destination_account_id": None},
            {"expected_account_id": source, "expected_revision": 0},
            {"expected_account_id": source, "destination_account_id": None, "expected_revision": -1},
            {"expected_account_id": source, "destination_account_id": None, "expected_revision": 2**63},
        ):
            with self.subTest(invalid=invalid), self.assertRaises(ValidationError):
                AccountCorrection(**invalid)
        self.assertIsNone(AccountCorrection(expected_account_id=source, expected_revision=1,
            destination_account_id=None).destination_account_id)
        self.assertEqual(AccountConfirmation(expected_revision=0).expected_revision, 0)
        with self.assertRaises(ValidationError):
            AccountConfirmation(expected_revision=-1)

    def test_panel_assets_security_headers_and_password_validation(self):
        page = self.client.get("/panel")
        self.assertEqual(page.status_code, 200)
        self.assertIn("قالب‌های پیامک بانکی", page.text)
        self.assertIn("frame-ancestors 'none'", page.headers["content-security-policy"])
        self.assertEqual(page.headers["cache-control"], "no-store")
        self.assertEqual(self.client.get("/panel/assets/panel.css").status_code, 200)
        self.assertEqual(self.client.get("/panel/assets/panel.js").status_code, 200)
        marker = "sensitive-test-password" * 8
        with patch.dict(os.environ, {"PANEL_ORIGIN": "https://panel.test"}):
            response = self.client.post("/panel/api/login", json={"username": "test", "password": marker})
            self.assertEqual(response.status_code, 422)
            self.assertNotIn(marker, response.text)
            self.assertEqual(response.headers["cache-control"], "no-store")
            self.assertEqual(self.client.get("/panel/api/profile").status_code, 401)
            self.assertEqual(self.client.post("/panel/api/login", json={"username": "test", "password": "example-password"}).status_code, 403)

    def test_private_catalog_and_preview_require_web_auth(self):
        with patch.dict(os.environ, {"PANEL_ORIGIN": "https://panel.test"}):
            result = self.client.post("/panel/api/banks", json={"display_name_fa":"بانک نمونه"})
            self.assertEqual(result.status_code, 401)
            marker = "sensitive-sample" * 200
            response = self.client.post("/panel/api/preview", json={"sample_text":marker})
            self.assertEqual(response.status_code,422)
            self.assertNotIn(marker,response.text)
            self.assertEqual(response.headers["cache-control"],"no-store")

    def test_template_profile_requires_auth(self):
        headers = {"Authorization": "Basic invalid", "X-Device-Id": str(uuid4())}
        self.assertEqual(self.client.get("/v1/sms-template-profile", headers=headers).status_code, 401)
        self.assertEqual(self.client.put("/v1/sms-template-profile", headers=headers,
            json={"expected_revision": 0, "templates": []}).status_code, 401)
        self.assertEqual(self.client.get("/v1/sms-template-catalog", headers=headers).status_code, 401)

    def test_account_correction_requires_auth(self):
        response = self.client.post(f"/v1/transactions/{uuid4()}/correct-account",
            headers={"Authorization": "Basic invalid", "X-Device-Id": str(uuid4())}, json={"expected_account_id": str(uuid4()), "destination_account_id": None, "expected_revision": 1})
        self.assertEqual(response.status_code, 401)

if __name__ == "__main__":
    unittest.main()
