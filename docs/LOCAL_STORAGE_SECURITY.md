# Local storage security

New installations use SQLCipher with a random 256-bit passphrase wrapped by an Android Keystore AES-GCM key. Missing or invalid keys must not cause destructive database recreation.

Legacy schema version 1 is copied from `sms_read.db` into an empty encrypted Room database. Copy, row-count verification, field-by-field comparison and a durable completion marker run in one destination transaction. A failure rolls back the copy. A nonempty destination without a completion marker is rejected. The original is retained, and remains plaintext; this is a release blocker, not a fully secure migration. Do not delete the original manually or downgrade to a version that writes to it.

Release gate: test migration, interrupted migration, WAL recovery, key loss and reopen on Android devices; implement verified retirement of legacy plaintext files and backup/device-transfer exclusions. CI compilation alone does not establish encryption or migration correctness.
