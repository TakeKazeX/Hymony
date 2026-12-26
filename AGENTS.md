# Hymony

Hymony is an Android 13+ client for Huawei Share. The peer runs its built-in sharing service. Changes must interoperate with stock devices in both directions.

## Where to work

Source lives in `app/src/main/java/com/claudex/hymony/`. Start at the layer relevant to the task.

| Area | Entry points |
| --- | --- |
| UI and state | `MainActivity.kt` handles intents and pickers. `Screens.kt` and `Settings.kt` render miuix Compose. `Transfers.kt` owns the shared `TransferState`, preferences and queue used by the UI, notifications, service and tile. |
| AppFunctions | `SharingFunctions.kt` declares functions and their KDoc. KSP generates the service and XML. The manifest and versioned booleans enable it on API 36+. Keep sending and receive-mode confirmation in the app. |
| Updates | `Updates.kt` reads `update.json` from the GitHub releases that `.github/workflows/build.yml` publishes. A new `versionName` on `main` becomes a release, every other commit a snapshot. |
| Discovery | `ble/Radio.kt` handles advertisements. `BleController` owns scanning, visibility and one active `Exchange`. `Gatt.kt` defines the central and peripheral roles. |
| Handshake | `protocol/Nearby.kt` and `Wire.kt` handle the handshake and framing over GATT, then again over TCP in `DirectSession`. |
| Wi-Fi Direct | `ble/Negotiation.kt` handles channel and group negotiation. In `p2p/`, `Band` chooses the frequency, `P2pLink` creates or joins the group, and `Memberships` tracks reusable groups. |
| Transfer | `dtcp/Transfer.kt` implements DTCP commands and file lists. DTCP 801+ uses DFile over UDP. Older peers use Pages over TCP. `Documents.kt` and `LivePhoto.kt` handle storage and conversion. |

## Conventions

- Use Chinese for UI, logs and user documentation. Use English for code, comments and Conventional Commit messages.
- Keep the README concise. Put setup, troubleshooting and AppFunctions examples in [GUIDE.md](GUIDE.md).
- Route changes through `Transfers`. Keep dialogs and sheets outside the recorded `LayerBackdrop` so the glass effect blurs the page beneath them.
- Preserve protocol constants, timings and compatibility branches unless device evidence supports a change. The Java classes under `app/src/test/java/com/huawei/` are serialization fixtures.
- Never log session keys or group passphrases. Use made-up device identifiers, addresses and group names in tests.
- Keep signing material, captures, firmware and local research out of Git. Leave any local `HWShare/` and `extracted/` directories intact. Neither is needed to build.

## Build and verify

Use JDK 21, Android SDK 37.2 and the Gradle wrapper. Set `ANDROID_HOME`. The build derives `versionCode` from the full Git history. See [build instructions](GUIDE.md#构建) for source archives and release signing.

```sh
./gradlew :app:testDebugUnitTest --tests 'com.claudex.hymony.dtcp.TransferTest.encryptedBatch'
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
TZ=Asia/Singapore ./gradlew :app:assembleRelease
```

Choose checks that match the change. JVM tests cover wire formats and loopback transfers. Verify radio and interoperability changes on real peers. For AppFunctions, check the [ADB examples](GUIDE.md#appfunctions) against the installed build. Report build, device and assistant results separately.
