# SMS Read

Offline-first Android personal finance tracker for Iranian bank SMS.

## Stack
- Android: Kotlin, Room, SQLCipher, WorkManager, SMS BroadcastReceiver
- API: Python FastAPI, SQL Server, Apache reverse proxy
- Dates: UTC instants for ordering; Jalali/Shamsi for presentation

## Documents
- [Requirements](docs/PROJECT_REQUIREMENTS.md)
- [Architecture and sync](docs/ARCHITECTURE.md)
- [API contract](docs/API.md)
- [SQL Server schema](database/sqlserver/001_initial.sql)
- [Server development setup](server/README.md)
- [Windows server installer and optional network access (Persian)](docs/WINDOWS_SERVER_SETUP.fa.md)
- [Bank parser validation](docs/BANK_PARSER_VALIDATION.md)
- [Android APK download and physical-device checklist (Persian)](docs/ANDROID_TEST_GUIDE.fa.md)
- [Android Release signing setup (Persian)](docs/ANDROID_SIGNING.fa.md)
- [Server-managed SMS template architecture (Persian)](docs/SMS_TEMPLATE_PROFILES.fa.md)

## Development status

Phase 5 is under validation on the secure-sync development branch. The Android offline screen shows read-only encrypted local transaction metadata, counts and sync states without device enrollment; a separate parser preview neither persists nor sends data. Version 0.1.2 adds narrowly matched Mellat, Pasargad, Saderat and Refah SMS layouts with per-bank unit confirmation and incomplete reported dates; apply SQL migration 005 for Refah before syncing. Version 0.1.3 adds the observed Refah card-transfer debit layout (`کارت` with a trailing minus), keeping the confirmed-unit and incomplete-date requirements. Android and server prototypes include encrypted storage, device enrollment, reliable batch sync and explicit account/balance confirmation and correction. GitHub Actions validates Android unit, lint and emulator tests, Python tests and isolated SQL Server integration. On pushes, the tested debug APK and unsigned release signing candidate are published as workflow artifacts only when all three test jobs have succeeded. Version 0.1.4 adds an owner-key Android Release workflow for version tags and a same-signer encrypted-data upgrade test. The owner-key v0.1.4 release passed CI and signing; older temporary debug signatures are not compatible. Version 0.1.5 adds offline bank and direction filters, a full filtered result count and filter-aware keyset pagination. It keeps applicationId com.smsread.app, increases versionCode to 6 and requires the existing pinned owner certificate for release. No database migration or permission changes are introduced.

Server-managed template profiles (first backend increment): migration 006 adds an encrypted, per-user configuration snapshot, with authenticated catalog/read/replace APIs and optimistic revision checks. The Android 0.1.5 parser was unchanged; migration 007 adds the Persian browser panel at /panel, separately provisioned web credentials and revision-checked editing of the same user profile. Migration 008 adds private banks and a non-persisting synthetic template preview. Version 0.1.6 downloads and encrypts the user-scoped catalog and profile, uses only active managed templates for a configured profile, rejects ambiguous matches, and displays private bank names in transaction/account lists. A registered device without a valid cached profile pauses new SMS recognition until a successful download; an unregistered device or a valid explicitly unconfigured profile still uses the legacy parser. No database or permission change; the version code is 7.

The APK is for isolated testing, not production. Real-bank templates and physical-device behavior still require validation. See the Android test guide and server limitations before installing or connecting a device.
