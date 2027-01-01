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
Server must validate event ownership, bank code, amount, limits, dates, sender length, and payload size. Replay of an existing event_id with different canonical payload is a conflict, not a duplicate. Unknown banks and event-ID collisions produce per-item rejections. Accepted items in a batch commit together; an unexpected SQL failure rolls back the batch and returns HTTP 503. Never ACK an uncommitted item. `account_hint` is encrypted at rest (new events after migration 003) but does not establish a verified account identity. Android parser version `prototype-2` sends a validated reported Persian date in `occurred_at_jalali` when available, with `occurred_at_utc` null and `timestamp_source` RECEIVED. It never asserts that this date is bank-verified; explicit user confirmation is still required. Android parser version `bank-template-1` uses user-confirmed units for exact bank-specific layouts and carries a partial reported date (MM/DD HH:mm or YY/MM/DD HH:mm), still with null UTC occurrence and RECEIVED timestamp source. Partial dates must never determine a balance automatically. The Refah bank catalog code is REFAH (migration 005). Older Android events retain the original version `1` or `prototype-2` wire payload on every retry.

## POST /v1/accounts
Create a user-defined account with `account_id` (client-generated UUID), uppercase `bank_code` and a short `label` (1–32 characters). Choose a friendly name, not a full bank identifier. The label is encrypted. Same UUID, bank and label is idempotent; competing contents or another owner are rejected.

## GET /v1/accounts?limit=100&after=...
Returns `{ "accounts": [...], "next_cursor": ... }` for the authenticated user. Each account contains bank, label, latest confirmed balance in rials, UTC timestamp, source event ID and a `balance_status` of NO_BALANCE, CONFIRMED_SMS, CONFLICT or UNCONFIRMED. The balance is null for conflict/unconfirmed/no balance; the original snapshot is retained in SQL. Cursor is the last returned account UUID.

## GET /v1/transactions?limit=50&before=...&unassigned_only=true
Returns paginated metadata for the authenticated user in descending storage order, with bank, direction, amount, balance, timestamps, account ID, parse status, `assignment_revision`, `account_confirmed`, confirmed occurrence UTC and at most a masked four-digit account hint. No raw SMS/sender is exposed. `before` is a prior returned event UUID; a foreign-user cursor is rejected. This ordering is for pagination, not balance chronology.

## POST /v1/accounts/{account_id}/transactions/{event_id}/confirm
Explicit confirmation by an authenticated user/device; body `{"expected_revision": 0, "confirmed_occurred_at_utc": "2026-11-16T07:00:00Z"}`. The timestamp is optional. Send the revision from the current transaction list; outdated revisions get 409. Legacy requests lacking a revision work for initially unassigned events, but cannot reassign an explicitly unlinked event. The user must verify that the event belongs to the selected account. Only parsed transactions of the same bank and user can be assigned. A transaction already assigned to another account, or an attempt to silently change a confirmed timestamp, returns 409. An event with a BANK source and UTC occurrence time can use that time on explicit confirmation; other events require a user-confirmed timestamp before updating the balance. A null balance never changes a snapshot. Older confirmed timestamps never overwrite newer ones; different balances at the exact same time result in CONFLICT until a newer confirmation. No account is inferred from a masked hint. All assignment/snapshot changes commit together. User confirmation is not bank verification.

## POST /v1/transactions/{event_id}/correct-account
Explicitly move a previously confirmed parsed transaction to another same-bank account owned by the authenticated user, or unlink it by setting the destination to null:
```json
{
  "expected_account_id": "d0c983a6-3ca2-4f7e-997e-1a31c8149932",
  "destination_account_id": null,
  "expected_revision": 1
}
```
The destination field is required (null means unlink), as are the expected source and revision. Success returns the event ID, nullable account ID, status "corrected", the new assignment revision and a map of affected account IDs to balance status. The server validates ownership, same-bank eligibility and current revision and atomically rebuilds the affected balances and writes a scoped audit row. Original SMS and ingestion payload are unchanged. Moves preserve the confirmed occurrence time; unlink clears it. Stale or ineligible corrections are 409, unknown/foreign account or event is 404, revoked device is 403. No silent retries after an uncertain result: reload the transaction. Requires migration 004.

## SMS template configuration (migrations 006–008, backend first)

All routes require the existing bearer token bound to a non-revoked device; user identity is derived from that token, not request fields. Responses use Cache-Control: no-store. These are storage/configuration APIs; Android 0.1.6 consumes the validated user-specific snapshot.

- GET /v1/sms-template-catalog: visible bank codes, Persian display names and is_private (shared catalog + current user's private banks).
- GET /v1/sms-template-profile: `{"schema_version":1,"revision":0,"configured":false,"templates":[]}` for a new user. Revision zero means no remote profile has been configured; an explicitly empty configured profile is different.
- PUT /v1/sms-template-profile: overwrite only the authenticated user's profile, with the exact `expected_revision` returned from GET. 409 on stale revision. Return the whole saved snapshot with the new revision; a no-op save returns the existing revision. Limit 50 templates.

Example (synthetic, not production sender verification):

```json
{
  "schema_version": 1,
  "expected_revision": 0,
  "templates": [
    {
      "template_id": "d0c983a6-3ca2-4f7e-997e-1a31c8149932",
      "bank_code": "REFAH",
      "sender": "TEST.BANK",
      "direction": "WITHDRAWAL",
      "unit": "RIAL",
      "pattern": "حساب{account}\nبرداشت{amount}\nمانده{balance}\n{date}",
      "date_layout": "JALALI_MONTH_DAY_DASH",
      "enabled": true
    }
  ]
}
```

Send only template structure with placeholders, no real account numbers, message bodies, OTPs or credentials. The server validates known bank codes, exact sender identifiers, transaction and balance markers, amount/balance placeholders, optional account/date placeholders, bounded known date layouts, unique IDs and nonduplicate sender/pattern pairs. Templates are declarative literal data, not regex or code. The validator checks structure only; it does not authenticate a sender or exercise Android matching. The snapshot is encrypted with the existing server encryption key. Existing transactions are never modified.

## Planned: GET /v1/sync/status
Last accepted sync and pending server reconciliation count.

Current errors: 401 invalid credentials, 409 already registered device, 422 validation failure, 503 temporary database failure. Device revocation and event-ID collision are per-item batch rejections. Rate limiting and request-size limits remain deployment work. Use request IDs; redact sensitive data from logs.

## Browser-only template panel (migrations 007–008)

`/panel` serves the Persian editor. Browser APIs under `/panel/api/`: `POST login` (username/password), `GET session`, `POST logout`, `GET catalog`, `GET profile`, `PUT profile` (same ProfileUpdate schema). Browser-only opaque session cookie, fixed expiry, owner scope derived from SQL session, explicit HTTPS PANEL_ORIGIN and X-SMS-Panel header on POST/PUT, and X-CSRF-Token obtained from authenticated session JSON for writes/logout. Browser credentials cannot be substituted for a mobile bearer and vice versa. Both actors edit one per-user revision stream; SQL records WEB or DEVICE. No public registration. Mobile API behavior is unchanged except migration requirement.

### Private banks and synthetic preview (migration 008)
- POST /panel/api/banks: {display_name_fa}; creates an immutable bank with a generated uppercase 32-character code. Names are unique among the user's visible catalog, max 50 private banks per user. Returns 201 plus bank_code, display_name_fa, is_private. Never alters the shared catalog. A foreign code is treated as unknown on template saves, account creation and transaction ingestion.
- POST /panel/api/preview: {template, sample_sender, sample_text}; authenticated browser and CSRF required. Tests exact normalized sender and full literal template with bounded placeholders. Returns matched=false and reason, or matched=true, direction, exact amount_irr and balance_irr decimal strings, masked account_hint, reported_date and date_confirmed=false. No database writes; no sample echo or raw SMS field. Only synthetic samples; partial date syntax checked, no exact calendar conversion. Android 0.1.6 uses the same bounded placeholder grammars and rejects multiple complete splits or multiple active template matches. The single-template preview also rejects ambiguous splits and failed/unsafe messages. Neither preview nor matching verifies bank authenticity. Android stores a compact managed-1:<revision>:<base64url UUID> parser_version (max 49 characters), a canonical unconfirmed reported date, and otherwise retains the existing idempotent wire payload; no occurrence time inference.
