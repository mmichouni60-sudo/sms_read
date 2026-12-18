# Local storage security

New installations use SQLCipher with a random 256-bit passphrase wrapped by an Android Keystore AES-GCM key. Missing or invalid keys must not cause destructive database recreation. A missing wrapped key also blocks initialization when a database sidecar file remains (WAL, SHM or rollback journal). Instrumentation tests use isolated Keystore aliases and cover key round-trip, missing alias, missing or partial metadata, orphaned sidecars and authentication failure after tampering.

Legacy schema version 1 is copied from `sms_read.db` into an empty encrypted Room database. Copy, row-count verification, field-by-field comparison and a completion marker run in one destination transaction. A failure rolls back the copy. A nonempty destination without a completion marker is rejected. Migration alone retains the original; no silent or automatic deletion occurs.

Encrypted Room schema 2 adds the column `parserVersion` (default `1`) via a non-destructive migration. Previously stored events keep the exact version 1 wire payload; new events use `prototype-2`. Legacy copied rows inherit the same default. An emulator test upgrades an existing encrypted version 1 database and verifies preserved rows, sync status, attempt counts and migration marker.

## Explicit retirement of the original plaintext database

The app offers “بررسی و حذف دیتابیس قدیمی” when legacy artifacts exist. The user must confirm the irreversible file cleanup. The app first completes the normal copy if necessary, then independently reopens the encrypted Room database using the current wrapped key. The retirement path:

1. Requires the prior migration completion marker, a valid encrypted database and a valid legacy v1 schema. It refuses unexpected tables, columns, file types and artifacts.
2. Verifies the source database integrity and compares every legacy row with the encrypted destination. All immutable payload fields and parser version 1 must match; additional new destination events are allowed. Sync status may only progress from PENDING to ACKED/REJECTED, and attempts cannot regress.
3. In an encrypted destination transaction, records a manifest of original event UUIDs, length-prefixed SHA-256 payload digests, prior sync state/attempt counts and exact file fingerprints (main, WAL, SHM, rollback journal). It verifies manifest counts and commits this authorization before unlinking any source file. The source main/WAL/journal fingerprints must remain unchanged across verification.
4. Removes only authorized, unchanged files in the exact legacy database family. After interruption or deletion failure, the user may retry; surviving files must match the committed manifest and every verified encrypted row must still exist. A changed source, orphan without authorization, missing key, inconsistent destination or unknown artifact blocks cleanup. No unrelated file is removed.

The original database is deleted from the app's active file namespace; this is **not a guarantee of physical erasure from flash storage, previous backups or system copies**. The app does not overwrite flash sectors, delete device SMS, or touch unrelated data. Never downgrade to a version that writes to the retired plaintext database. If cleanup is blocked, do not manually delete files; retain them and investigate the inconsistency. Only the app-private legacy database is eligible, not external files.

Android 12+ backup and device-transfer rules explicitly exclude all app storage domains; earlier versions have backup disabled. Device/OEM behavior still requires verification.

## Validation and release gates

The Android instrumentation suite exercises migration and encrypted reopen, row preservation, rollback and retry after a forced insert failure, unsupported source version, nonempty destination rejection, committed WAL data, and preserving an unreadable legacy file. Retirement tests cover explicit authorization, preserving advanced sync status, missing/tampered destination rows, source changes, unknown artifacts, orphan files, interrupted cleanup and verified retry including an offline WAL snapshot. Test fixtures use synthetic data and isolated filenames. CI runs instrumentation tests on an emulator rather than only compiling them.

Before production release, test real-device upgrade, actual power/process interruption, key loss, backup/device transfer, recovery and the user-facing confirmation workflow. Emulator success is not a guarantee of device-level recovery or secure physical erasure.
