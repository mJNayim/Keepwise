<p align="center">
  <img src="app/play-store-assets/keepwise-play-store-icon-512x512.png" alt="Keepwise icon" width="96" height="96" />
</p>

<h1 align="center">Keepwise</h1>

<p align="center">
  An offline-first Android app for tracking household items, expiry dates, warranties, and attached documents.
</p>

<p align="center">
  <a href="https://github.com/mJNayim/Keepwise/actions/workflows/android-ci.yml"><img src="https://github.com/mJNayim/Keepwise/actions/workflows/android-ci.yml/badge.svg" alt="Android CI" /></a>
  <a href="https://github.com/mJNayim/Keepwise/releases">Releases</a> ·
  <a href="https://github.com/mJNayim/Keepwise/issues">Issues</a>
</p>

---

## What Keepwise Does

Keepwise helps you keep receipts, warranty cards, purchase details, and expiry dates organized in one private place on your phone—without requiring an account or cloud service to work.

## Main Features

- **Household item management** — Save items with category, brand, purchase price, room/location, and notes. Search and filter by status (`All`, `Active`, `Expiring`, `Expired`, `Warranty`) or category.
- **Expiry-date & warranty tracking** — Track product expiry and warranty dates together across Overview, Items, and the Dates calendar, with consistent countdowns and local reminders.
- **Documents & attachments** — Attach receipts, invoices, warranty cards, manuals, or photos from storage or the camera. Image attachments show thumbnail previews, and stored files are integrity-checked using SHA-256.
- **Local suggestions** — Built-in English, Bengali, and Banglish brand/product suggestions for faster entry.
- **English & Bengali (বাংলা)** — Switch between English and Bengali directly in Settings without changing your device's system language.
- **Dark-first Material 3 UI** — Supports System, Light, Dark, and AMOLED themes with Keepwise's Phthalo Green (`#065949`) brand accent.

## Supported Android Requirements

- **OS:** Android 10 (API 29) or newer (targeted through Android 16 / API 36)
- **Architectures:** `arm64-v8a` (recommended), `armeabi-v7a`, and `universal`
- **Permissions:**
  - `POST_NOTIFICATIONS` (optional, Android 13+) — used for expiry, warranty, and backup reminders
  - `INTERNET` and `ACCESS_NETWORK_STATE` — used only when you connect Google Drive backup

## Privacy & Local Data Protection

- **Offline-first & encrypted on device** — Your local database is encrypted using SQLCipher with keys sealed by Tink and Android Keystore (fail-closed, no plaintext key fallback).
- **Restricted network traffic** — Cleartext HTTP is blocked globally via Android Network Security Config; Google Drive requests run over HTTPS with redirects disabled to protect OAuth tokens.
- **Safe attachment handling** — Attachments live in private app storage under content-addressed names and are shared externally only via restricted `FileProvider` read-only URIs with safe MIME-type filtering.

## Local & Google Drive Backup

- **Local backup files** — Export or import full backups (`HVZIP001`, passphrase-free) or inventory-only backups. Anyone who obtains a passphrase-free local backup file can read its contents—store it securely.
- **Legacy encrypted backups** — Older password-protected `.hvbackup` (`HVBAK001`) archives remain supported when restoring and require their original passphrase.
- **Google Drive backup** — Optionally connect a Google account (`drive.file` scope) for manual or automatic backups. Google Drive backups rely on your Google account access controls, HTTPS transport, and Google's storage protections; they are **not** client-side end-to-end encrypted.
- **Safety checks** — Imported archives are validated against path traversal, entry-count floods, oversized payloads, missing attachments, and SHA-256 checksum mismatches before data is replaced, with rollback protection if restoration fails.

## Installation

Signed production APK downloads will be published on the [Releases](https://github.com/mJNayim/Keepwise/releases) page once the release is finalized. The recommended download for most modern Android phones is `arm64-v8a`.

> **Note:** On-device verification of v1.5.7 on physical hardware is pending prior to public release publication.

## Build Instructions (Developers)

Prerequisites: **JDK 21**, **Android SDK Platform 36** (`minSdk 29`), and `sdk.dir` configured in a local gitignored `local.properties` file.

```powershell
# Run unit tests
.\gradlew.bat :app:testDebugUnitTest --no-daemon

# Build debug APK
.\gradlew.bat :app:assembleDebug --no-daemon

# Build GitHub release APK variants (signed with app-signing key via keystore.app-signing.properties or APP_SIGNING_* env vars)
.\gradlew.bat :app:assembleRelease -PkeepwiseSigningMode=github --no-daemon

# Build Google Play bundle (signed with separate upload key via keystore.upload.properties or UPLOAD_* env vars)
.\gradlew.bat :app:bundleRelease -PkeepwiseSigningMode=play --no-daemon
```

Release builds have **no** `debug.keystore` fallback. Never commit keystores, passwords, or `keystore.*.properties` files.

## Security & Responsible Vulnerability Reporting

If you discover a security vulnerability in Keepwise, please report it responsibly by opening a minimal issue on [GitHub Issues](https://github.com/mJNayim/Keepwise/issues) stating that you have a security finding (do **not** post exploit details, personal backups, receipts, credentials, or account data publicly).

Keepwise avoids unnecessary third-party services and does not include generative AI integrations, analytics SDKs, or external backends.

## License

**All rights reserved.** No open-source license has been selected or added yet. Public visibility of this repository does **not** grant permission to copy, modify, redistribute, or use its source code or binaries until a `LICENSE` file is explicitly added by the project owner.
