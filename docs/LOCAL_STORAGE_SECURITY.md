# Local storage security

New installations use SQLCipher with a random 256-bit passphrase wrapped by an Android Keystore AES-GCM key. Missing or invalid keys must not cause destructive database recreation. Existing `sms_read.db` installations are deliberately blocked from opening the new database until a verified migration is implemented. Do not delete the old database, uninstall, or clear application data to bypass this guard.

Release gate: implement a crash-safe migration with verified row counts and transaction contents, preserve the original until verification, test upgrade and key loss on real Android devices, and verify backup/device-transfer exclusions. CI compilation alone does not establish encryption or migration correctness.
