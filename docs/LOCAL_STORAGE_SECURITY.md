# Local storage security

New installations use SQLCipher with a random 256-bit passphrase wrapped by an Android Keystore AES-GCM key. Missing or invalid keys must not cause destructive database recreation. A missing wrapped key also blocks initialization when a database sidecar file remains (WAL, SHM or rollback journal). Instrumentation tests use isolated Keystore aliases and cover key round-trip, missing alias, missing or partial metadata, orphaned sidecars and authentication failure after tampering.

Legacy schema version 1 is copied from `sms_read.db` into an empty encrypted Room database. Copy, row-count verification, field-by-field comparison and a durable completion marker run in one destination transaction. A failure rolls back the copy. A nonempty destination without a completion marker is rejected. The original is retained, and remains plaintext; this is a release blocker, not a fully secure migration. Do not delete the original manually or downgrade to a version that writes to it.

Android 12+ backup and device-transfer rules explicitly exclude all app storage domains; earlier versions have backup disabled. Device/OEM behavior still requires verification.

The Android instrumentation suite exercises migration with full and nullable fields, encrypted reopen, idempotency, transaction rollback and retry after a forced insert failure, unsupported source version, nonempty destination rejection, a committed WAL row, and preserving an unreadable legacy file. It uses isolated synthetic test databases. CI must run these tests on an emulator rather than only compile them.

Release gate: verify the instrumentation results, test upgrade, actual process interruption, key loss, backup/device transfer and recovery on real Android devices; implement verified retirement of legacy plaintext files. Do not equate emulator or compilation success with production release readiness.

Encrypted Room schema 2 adds the column `parserVersion` (default `1`) via a non-destructive migration. Previously stored events keep the exact version 1 wire payload; new events use `prototype-2`. Legacy copied rows inherit the same default. An emulator test upgrades an existing encrypted version 1 database and verifies preserved rows, sync status, attempt counts and migration marker. No original plaintext file is deleted by this upgrade.
