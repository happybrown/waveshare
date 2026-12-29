# Changelog

All notable changes to **WaveShare** are documented in this file.
Format follows [Keep a Changelog](https://keepachangelog.com/ko/1.1.0/) & Semantic Versioning.

## [0.2.0-m2] - 2026-12-29
### Added
- **Encrypted TCP Transfer Engine (`TransferProtocol`, `TransferServer`)**: ECDH P-256 `HELLO` → HKDF-SHA256 → AES-256-GCM AEAD stream + 6-digit SAS pairing handshake.
- **Resume & Integrity**: `.part` temporary streaming write, resume offset negotiation, SHA-256 verification, atomic rename commit, collision auto-rename (`name (1).ext`).
- **Foreground Transfer Service (`TransferForegroundService`)**: `dataSync` foreground service with `WifiLock` (`FULL_LOW_LATENCY` / `FULL_HIGH_PERF`) + `PARTIAL_WAKE_LOCK` + live progress notification.
- **Interactive UI (`MainActivity`)**: Peer picker → multi-file send, incoming pair Accept/Reject dialog with 6-digit SAS code & dangerous-file (`.apk`) warning, runtime `POST_NOTIFICATIONS` request on API 33+.
- **Loopback JUnit Tests (`TransferLoopbackTest`)**: End-to-end encrypted multi-chunk file transfer verification and rejected-pairing safety test.

## [0.1.0-m1] - 2026-12-29
### Added
- Initial Android project scaffold (`minSdk 22 / targetSdk 35`, Kotlin + Material 3 XML, phone 1-pane & tablet `sw600dp` 2-pane).
- Core security & framing: `LanCrypto.kt`, `FrameCodec.kt`, `UdpDiscoveryEngine.kt`, `StorageAdapter.kt`, `DeviceTier.kt`, `CoreProtocolTest.kt`.
- GitHub Actions CI & Release workflow (`.github/workflows/android-build.yml`).
