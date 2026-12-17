# API contract (proposed v1)

All endpoints HTTPS; JSON UTF-8. Authorization: Bearer access token bound to user and registered device. Refresh tokens rotated and securely stored. Requests carry X-Device-Id. Device registration requires an administrator-issued, short-lived, single-use enrollment code; device ID alone is not authentication.

## POST /v1/auth/device/register
Registers a device using `device_id` and `enrollment_token`. Returns an RS256 access token, refresh token, token type and lifetime. The enrollment token cannot be reused.

## POST /v1/auth/device/refresh
Exchanges `device_id` and `refresh_token` for fresh credentials. A consumed, expired, wrong-device or revoked-device refresh token is rejected.

## POST /v1/transactions/batch
Idempotent partial-success batch, maximum 100 items; each item includes:
```json
{
  "event_id": "d0c983a6-3ca2-4f7e-997e-1a31c8149932",
  "bank_code": "MELLAT",
  "direction": "DEPOSIT",
  "amount_irr": 1500000,
  "balance_irr": 4500000,
  "account_hint": "****1234",
  "occurred_at_utc": "2026-11-16T07:00:00Z",
  "occurred_at_jalali": "1405/08/25 10:30",
  "timestamp_source": "BANK",
  "received_at_utc": "2026-11-16T07:00:02Z",
  "sender": "BANK",
  "raw_sms": "example redacted text",
  "parser_version": "mellat-1",
  "confidence": 0.98
}
```
Response:
```json
{
  "results": [
    {"event_id": "d0c983a6-3ca2-4f7e-997e-1a31c8149932", "status": "accepted"},
    {"event_id": "another-uuid", "status": "duplicate"},
    {"event_id": "another-uuid", "status": "rejected", "code": "VALIDATION_ERROR"}
  ]
}
```
Server must validate event ownership, bank code, amount, limits, dates, sender length, and payload size. Replay of an existing event_id with different canonical payload is a conflict, not a duplicate. Unknown banks and event-ID collisions produce per-item rejections. Accepted items in a batch commit together; an unexpected SQL failure rolls back the batch and returns HTTP 503. Never ACK an uncommitted item. `account_hint` is accepted but does not establish a verified account identity.

## Planned: GET /v1/transactions?cursor=...&limit=...
Paginated transactions scoped to authenticated user.

## Planned: GET /v1/accounts
Accounts with latest trusted balance snapshot, timestamp, source and reconciliation status.

## Planned: GET /v1/sync/status
Last accepted sync and pending server reconciliation count.

Current errors: 401 invalid credentials, 409 already registered device, 422 validation failure, 503 temporary database failure. Device revocation and event-ID collision are per-item batch rejections. Rate limiting and request-size limits remain deployment work. Use request IDs; redact sensitive data from logs.
