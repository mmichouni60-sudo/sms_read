# FastAPI server — development prototype

## Guided fresh Windows deployment
Use [the Persian Windows setup guide](../docs/WINDOWS_SERVER_SETUP.fa.md) for a dedicated fresh development database, restricted runtime SQL login, private instance configuration and explicit local/LAN/HTTPS-gateway modes. Existing installations are not adopted or migrated by this tool. Database setup requires SQL authentication already enabled; the script never changes SQL Server authentication mode or firewall rules.

## Setup
1. Create a dedicated SQL Server development database, review and run `database/sqlserver/001_initial.sql` followed by `database/sqlserver/002_device_credentials.sql` then `database/sqlserver/003_account_confirmation.sql` then `database/sqlserver/004_account_correction.sql` then `database/sqlserver/005_refah_bank.sql`, then `database/sqlserver/006_user_sms_template_profile.sql`, then `database/sqlserver/007_web_panel.sql`, then `database/sqlserver/008_private_bank_catalog.sql`.
2. Install Microsoft ODBC Driver 18, Python 3.11+ and `pip install -r server/requirements.txt`.
3. Set `SQLSERVER_CONNECTION_STRING`, `JWT_PRIVATE_KEY_PEM` (RS256 signing key, server only), `JWT_PUBLIC_KEY_PEM` (matching verification key) and `SMS_ENCRYPTION_KEY_BASE64` (generate using `cryptography.fernet.Fernet.generate_key()`).
4. Start from repo root: `uvicorn server.app.main:app --host 127.0.0.1 --port 8000`. Create `server/__init__.py` if needed for your packaging setup.
5. Apache should terminate TLS and reverse proxy only to localhost port 8000.

## Current limits — NOT production ready
- Device enrollment and rotating refresh credentials are implemented. An administrator must provision the AppUser and create a one-time enrollment code via `python -m server.create_enrollment USER_UUID`; web panel logins are separately provisioned by the operator. There is no public self-registration.
- The batch API encrypts raw SMS and sender before storage and checks device registration.
- Users can create separately identified accounts, inspect paginated transaction metadata, and explicitly confirm individual event-to-account assignments. Masked hints never identify accounts automatically. The latest user-confirmed SMS balance uses the confirmed occurrence timestamp; ambiguous same-time balances are marked as a conflict. The Android account panel supports Gregorian-to-Persian display and Persian date entry. An explicit, revision-checked correction/unlink workflow rebuilds balances and records a scoped audit row. There is no live bank verification.
- Partial per-item validation is supported for unknown bank, revoked device and event collision, but unexpected SQL errors roll back the whole batch.
- Authenticated per-user SMS template profile APIs require migrations 006–008. They save a bounded declarative encrypted snapshot and reject stale revisions. The Persian web panel at /panel uses migrations 007–008, operator-provisioned credentials and browser-only sessions. Android 0.1.6 downloads and caches the profile and uses active managed templates only for a configured profile. No database change beyond migration 008.
- Application-level Fernet key rotation and secrets management are not yet implemented.
- Web login has per-account temporary lockout; reverse-proxy rate limiting and request size limits, MFA, comprehensive audit logs and a production migration runner remain deployment work.
- `/health` only confirms process availability, not database health.
- The opt-in SQL Server integration suite validates the schema, enrollment, token rotation, ingestion, encrypted fields, idempotency, ownership, balance reconciliation, correction audit and atomic rollback. Verify its latest CI result and validate on the intended deployment environment before production.

## Web panel (development)

Set PANEL_ORIGIN to the exact external HTTPS origin (e.g. https://sms.example.invalid; replace with your own hostname). Keep the API behind Apache TLS and proxy to localhost. An operator provisions an existing AppUser's separate web username (no password in command line):

```bash
python -m server.create_web_user USER_UUID username
```

For a password reset run the same with `--reset`; all existing browser sessions for that user are revoked, but mobile credentials and template profiles are unchanged. Visit `/panel` on the configured HTTPS origin. The panel can create/edit/enable/disable/remove draft templates and replace the current profile with revision checks. Passwords are salted scrypt hashes; sessions are random tokens with only hashes in SQL, HttpOnly/Secure/SameSite cookies, fixed 8-hour expiry, origin and CSRF validation on writes. Before deployment, configure proxy request-size and login rate limits, access controls, TLS, backup/recovery and operational monitoring. Do not expose the prototype publicly without review.

## Isolated SQL integration tests

GitHub Actions starts an ephemeral SQL Server 2022 Developer container, mapped only to loopback port 14339, and runs migrations in a uniquely named disposable database. Test credentials and cryptographic keys are generated for the test run. No production connection string or existing database is used. See `docs/SQLSERVER_INTEGRATION.md` for the local test procedure.

Private banks are immutable user-owned catalog entries with generated stable codes; no shared catalog entry is changed. The panel can preview one declarative template with a synthetic sample. The preview has no persistence, does not verify bank authenticity, and does not resolve Persian dates to UTC. Do not send real SMS/account details or enable request body logging. Android consumption and visual browser validation remain separate tasks.
