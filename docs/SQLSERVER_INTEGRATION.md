# SQL Server integration validation

The CI job uses SQL Server 2022 Developer, Microsoft ODBC Driver 18, a fresh database and the actual FastAPI routes. It is intentionally separate from unit tests. It checks bank catalog, one-time enrollment, refresh rotation and expiry, encryption and decryption of synthetic SMS, duplicate and conflict handling, user isolation, device revocation, per-item rejection, signed BIGINT limits, review records, concurrent retries and full rollback under a forced SQL error. Template profiles are also tested for encrypted storage, same-user sharing, cross-user isolation, scoped revision conflicts, revoked-device rejection, migration reruns and concurrent writes. Web panel integration tests also cover secure session cookies, cross-origin and CSRF rejection, user isolation, expiry, lockout, password reset revocation and shared revision state with mobile.

No production data or secrets are required. The test runner accepts only a local test-container password and connects to loopback port 14339. It creates a unique database with all seven repository migrations and drops only that generated database at the end. Use a disposable container, not a production instance. TLS certificate trust is relaxed only for this local self-signed test server; deployment configuration must validate the server certificate.

## Optional local execution (Bash, Docker, Python and ODBC Driver 18)

From the repository root:

```bash
python -m pip install -r server/requirements.txt httpx
export MSSQL_SA_PASSWORD="CiOnlyAa1!$(python -c 'import secrets; print(secrets.token_urlsafe(24))')"
export SMS_READ_TEST_SQL_PASSWORD="$MSSQL_SA_PASSWORD"
docker run --detach --name sms-read-ci-db -e ACCEPT_EULA=Y -e MSSQL_PID=Developer -e MSSQL_SA_PASSWORD -p 127.0.0.1:14339:1433 mcr.microsoft.com/mssql/server:2022-latest
SMS_READ_SQL_INTEGRATION=1 python -m unittest discover -s server/tests -p test_sqlserver_integration.py -v
docker rm -f sms-read-ci-db
unset MSSQL_SA_PASSWORD SMS_READ_TEST_SQL_PASSWORD
```

The test waits for SQL Server to become ready. Ordinary unit-test discovery skips the opt-in suite; the separate GitHub Actions job explicitly enables it. A failure is not suppressed.

## Remaining release gates

The suite does not establish production installation compatibility, physical Android device behavior or accurate real-bank parsing. Masked SMS hints are not unique account identifiers. The suite validates explicit account association, latest-balance reconciliation, revision-checked correction/unlink, conflict reconstruction, user isolation, concurrent correction and rollback. Real-bank samples and user workflows still need verification before deployment.

Migration 008 adds private bank ownership and is rerunnable. Integration tests exercise authenticated browser creation and preview, two-user catalog isolation, duplicate detection, foreign template/account/event rejection, and absence of preview transaction writes.
