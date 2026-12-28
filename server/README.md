# FastAPI server — development prototype

## Setup
1. Create a dedicated SQL Server development database, review and run `database/sqlserver/001_initial.sql` followed by `database/sqlserver/002_device_credentials.sql` then `database/sqlserver/003_account_confirmation.sql` then `database/sqlserver/004_account_correction.sql` then `database/sqlserver/005_refah_bank.sql`, then `database/sqlserver/006_user_sms_template_profile.sql`.
2. Install Microsoft ODBC Driver 18, Python 3.11+ and `pip install -r server/requirements.txt`.
3. Set `SQLSERVER_CONNECTION_STRING`, `JWT_PRIVATE_KEY_PEM` (RS256 signing key, server only), `JWT_PUBLIC_KEY_PEM` (matching verification key) and `SMS_ENCRYPTION_KEY_BASE64` (generate using `cryptography.fernet.Fernet.generate_key()`).
4. Start from repo root: `uvicorn server.app.main:app --host 127.0.0.1 --port 8000`. Create `server/__init__.py` if needed for your packaging setup.
5. Apache should terminate TLS and reverse proxy only to localhost port 8000.

## Current limits — NOT production ready
- Device enrollment and rotating refresh credentials are implemented. An administrator must provision the AppUser and create a one-time enrollment code via `python -m server.create_enrollment USER_UUID`; there is no general interactive user login yet.
- The batch API encrypts raw SMS and sender before storage and checks device registration.
- Users can create separately identified accounts, inspect paginated transaction metadata, and explicitly confirm individual event-to-account assignments. Masked hints never identify accounts automatically. The latest user-confirmed SMS balance uses the confirmed occurrence timestamp; ambiguous same-time balances are marked as a conflict. The Android account panel supports Gregorian-to-Persian display and Persian date entry. An explicit, revision-checked correction/unlink workflow rebuilds balances and records a scoped audit row. There is no live bank verification.
- Partial per-item validation is supported for unknown bank, revoked device and event collision, but unexpected SQL errors roll back the whole batch.
- Authenticated per-user SMS template profile APIs require migration 006. They save a bounded declarative encrypted snapshot and reject stale revisions. There is not yet a web login/editor or mobile consumption of that profile; the existing Android parser is unchanged.
- Application-level Fernet key rotation and secrets management are not yet implemented.
- No request rate limiting, comprehensive audit logs or production migration runner yet.
- `/health` only confirms process availability, not database health.
- The opt-in SQL Server integration suite validates the schema, enrollment, token rotation, ingestion, encrypted fields, idempotency, ownership, balance reconciliation, correction audit and atomic rollback. Verify its latest CI result and validate on the intended deployment environment before production.

## Isolated SQL integration tests

GitHub Actions starts an ephemeral SQL Server 2022 Developer container, mapped only to loopback port 14339, and runs migrations in a uniquely named disposable database. Test credentials and cryptographic keys are generated for the test run. No production connection string or existing database is used. See `docs/SQLSERVER_INTEGRATION.md` for the local test procedure.
