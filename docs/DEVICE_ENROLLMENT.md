# Device enrollment (personal deployment)
Apply database/sqlserver/002_device_credentials.sql after the initial schema in a development database.
Configure matching RSA public/private PEM keys outside Git. Keep the private key on the server only.
Create an AppUser using the trusted SQL administrator, then run:
`python -m server.create_enrollment USER_UUID`
The command prints a one-time secret valid for 15 minutes. Transfer it privately to the intended device; do not log it or commit it.
POST /v1/auth/device/register over HTTPS with device_id (UUID) and enrollment_token.
POST /v1/auth/device/refresh with device_id and refresh_token. Each refresh credential is single-use; access JWT expires in 15 minutes, refresh in 30 days.
Revoke a device by setting finance.Device.RevokedAtUtc. The API checks revocation before acknowledging transactions.
This is operator-provisioned enrollment, not public signup. Android enrollment UI and automatic refresh integration are pending. A lost refresh response requires operator recovery; do not blindly retry a consumed token.
Before deployment: add rate limiting, integration tests, secure recovery and token reuse handling. Never expose real financial data in test fixtures.
