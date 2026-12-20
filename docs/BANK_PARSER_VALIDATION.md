# Bank SMS parser validation

## Prototype 2 — conservative candidate extraction

The Android parser recognizes explicit Persian/English bank names in message text and exact symbolic sender names (Melli, Mellat, Saderat, Parsian, Saman, Pasargad, Tejarat and Keshavarzi). It does not claim that those names or numeric sender IDs are verified bank identities. No numeric sender mapping is guessed. Each accepted message is a candidate for explicit user review, not a verified bank transaction.

Supported synthetic formats: explicit deposit/withdrawal direction with a labeled amount (including direct direction/amount formats), optional balance/available balance, explicit rial/toman or IRR/IRT units, Persian/Arabic/Latin digits, valid integral thousands grouping, and optional labeled account/card hint. Toman is converted exactly to rials and signed BIGINT overflow is rejected. Multiple or malformed explicit money fields, missing/unknown units, conflicting bank/direction signals and recognized OTP, URL, failed/pending/promotional signals are rejected. Only one unambiguous trailing four-digit account hint is returned; the full raw SMS remains in encrypted storage. The rules are conservative: unfamiliar formats may be rejected, and name recognition does not authenticate a sender.

An optional single reported Persian date and clock is extracted. The Android receiver validates civil date and time with the Persian calendar and Iran zone rules and rejects invalid, future or ambiguous values. A date without a time stays date-only. Prototype 2 sends it as `occurred_at_jalali` but never asserts `BANK` or provides a confirmed UTC occurrence automatically. The new receipt timestamp is the device clock at broadcast reception, not a substitute for transaction time. Explicit account/time confirmation still controls balance calculation. Original received message text remains unchanged; mixed-sender multipart inputs are rejected.

Encrypted Room schema 2 persists the parser/wire version for each event. Version 1 rows (including legacy plaintext copies) retain version "1" and exactly their old sync payload with null occurrence date and original stored timestamps/hints, even after retry. New generic events use "prototype-2". Existing records are not reparsed or resent under a different payload.

## Bank template 1 — anonymized real layouts (v0.1.2)

The following narrow, whole-message layouts are now supported based on user-reported examples. All committed fixtures contain invented account numbers, amounts, dates and merchant details; they are not copies of personal messages.

| Bank | Required identity/layout | Direction | Date layout |
| --- | --- | --- | --- |
| Mellat | Exact symbolic sender `Bank Mellat`, account line, labeled amount and balance | withdrawal or deposit label | YY/MM/DD-HH:mm |
| Pasargad | Exact symbolic sender `B.Pasargad`, four-group dotted account, signed amount and balance | leading plus/minus | MM/DD_HH:mm |
| Saderat | Exact bank header, signed amount, account, balance | trailing plus/minus | MMDD - HH:mm |
| Refah | Exact bank header, account, purchase, withdrawal or card (`کارت`) with trailing minus, optional internet purchase detail only for withdrawal, balance | withdrawal | [Y/ or YY/]MM/DD-HH:mm |

The user must first confirm the currency unit independently for each bank in the Android settings. Unitless messages for an unconfigured bank are not accepted; explicit-unit generic parsing continues unchanged. Amount and balance use the same confirmed unit, strict integral formatting and BIGINT bounds. Toman is converted to rials. Editing settings never reparses, changes or resends existing records. No full account number is displayed; only a terminal-four-digit hint is returned. The raw text is preserved encrypted. Refah is added by additive SQL migration 005. The date may omit the year or include only its suffix; the partial normalized date is stored and shown as incomplete, never auto-expanded to a confirmed year or UTC transaction instant. Date/time components must be in plausible ranges, but an absent year prevents full leap-year validation. The wire version `bank-template-1` preserves the partial date with `timestamp_source=RECEIVED` and null UTC occurrence. The opposite sign variants of Pasargad and Saderat are synthetic; their real coverage requires additional samples.

## Test coverage and production validation

The JVM suite exercises synthetic deposits and withdrawals across all eight supported bank codes, alternate fields, digit normalization, boundary checks, strict grouping/units/overflow, false-positive rejection, masked hints, malformed/ambiguous dates and raw preservation. Emulator tests validate calendar and wire-payload behavior and migration of an existing encrypted Room v1 database without changing the prior identity/sync state.

Fixtures are deliberately synthetic replacements of observed layouts and generic examples, not evidence of complete real-bank coverage. Before production, obtain consented, redacted real messages for each bank and sender, including both deposit/withdrawal and variant examples. Replace account/card numbers with synthetic digits while preserving format and length, remove personal identifiers and one-time codes, and share only relevant bank-transaction messages. Never commit actual personal SMS or credentials. Verify sender IDs from a trustworthy source and on the target device before enabling a sender-specific rule. Test background delivery, multipart assembly and duplicate delivery on physical devices. Unknown/ambiguous messages are ignored by this prototype; review/quarantine and historical inbox import are not yet implemented.
