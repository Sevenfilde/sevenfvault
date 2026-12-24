# SevenfVault

Windows + Android password manager with encrypted per-entry sync (Nextcloud WebDAV) and TOTP.

- `windows/` — C# / Avalonia desktop app (`MalanVault` project, displayed as SevenfVault) + tests
- `android/` — native Java Android app (`com.muse.sevenfvault`) + tests

Crypto: master password via PBKDF2-HMAC-SHA256 (600k iterations), entries encrypted with AES-256-GCM. Same master password on both ends. TOTP entries sync independently.

Signing keys and credentials are not in this repo: Android signing expects a local `keystore.env` + `sevenfvault.keystore` (gitignored).
