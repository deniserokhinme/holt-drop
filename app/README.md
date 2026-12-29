[← Holt Drop](../README.md)

# Holt Drop documentation

Each document lives next to the code it describes.

### Using it
- [The app on the TV](src/main/java/dev/erokhin/holt/drop/ui/README.md) — the screen, the accept prompt, what happens to what arrives, sending from the TV, languages.
- [Quick Share](src/main/java/dev/erokhin/holt/drop/quickshare/README.md) — sending from Android phones, how the TV stays visible.
- [LocalSend](src/main/java/dev/erokhin/holt/drop/localsend/README.md) — sending from iPhone, Mac, Windows and Linux.
- [Bluetooth](src/main/java/dev/erokhin/holt/drop/ble/README.md) — finding the TV in seconds, sending without Wi-Fi.
- [Updates](src/main/java/dev/erokhin/holt/drop/update/README.md) — new versions from the GitHub releases.
- [Install on the TV](#install-on-the-tv) · [Troubleshooting](#troubleshooting) — on this page.

### Making it
- [Build](#build) · [Testing](#testing) · [Ready-made APKs and releases](../.github/workflows/README.md) · [Licenses](#licenses) — on this page and next to the workflows.
- [Code structure](src/main/java/dev/erokhin/holt/drop/README.md) — what each part does, and how the languages work.

## Install on the TV
1. **Install the APK** from the [latest release](https://github.com/deniserokhinme/holt-drop/releases/latest),
   either with adb (Developer options → Network debugging on the TV, then
   `adb connect <tv-ip>:5555` and `adb install -r holt-drop-<version>.apk`), or without a computer:
   a downloader app on the TV (e.g. *Downloader*) or a file manager and a USB stick.
2. **Open Holt Drop and follow Setup.** It opens by itself the first time and lists what Holt Drop
   needs; OK on a row opens the TV's own setting, Back comes back and the row turns to *Allowed*:
   - **Display over other apps**: without it, links and the prompt are silently blocked unless
     Holt Drop happens to be on screen;
   - **Install updates**: Holt Drop installs its new versions itself ([Updates](src/main/java/dev/erokhin/holt/drop/update/README.md));
   - **Keep running in standby**: no battery optimisation, so a long standby doesn't put it to sleep;
   - **Bluetooth**: the usual Android dialog.

   Later: Settings → Setup, and Details on the main screen says `setup: … missing` until all is done.
   After the first start, the receiver starts by itself on boot and after updates.
3. **Where the TV has no setting for it**, Setup shows the adb command instead. Most Google TVs
   have no battery-optimisation screen, for example. All of them, for reference:
   ```bash
   adb shell appops set dev.erokhin.holt.drop SYSTEM_ALERT_WINDOW allow
   adb shell appops set dev.erokhin.holt.drop REQUEST_INSTALL_PACKAGES allow
   adb shell dumpsys deviceidle whitelist +dev.erokhin.holt.drop
   ```
4. Optional: remove leftovers of older builds, e.g. `adb uninstall dev.couch.browser`.

A debug build (Android Studio **Run**) is signed with a different key than the releases, so
switching between the two needs `adb uninstall dev.erokhin.holt.drop` (settings are lost).
If several devices are connected (TV + emulator), add `-s <serial>` after `adb`.

## Build
Open the `holt-drop` folder in Android Studio and wait for Gradle Sync, or in a terminal:
```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew lintDebug
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk
```
AGP 9.5 with built-in Kotlin, Gradle 9.6, protobuf-javalite, minSdk 26, targetSdk 35. The Gradle
daemon runs on JDK 25 (`gradle/gradle-daemon-jvm.properties`; Gradle downloads it if missing).

### Signing
To install new builds over old ones, they all need the same key (same scheme as Holt Web). The
release build uses it when these variables are set: `HOLT_KEYSTORE` (path to the keystore),
`HOLT_KEYSTORE_PASSWORD`, `HOLT_KEY_ALIAS`, `HOLT_KEY_PASSWORD`. Without them it falls back to the
debug key, so `assembleRelease` always gives an installable APK. The keystore is never committed.
For GitHub Actions, see [the workflows](../.github/workflows/README.md#signing).

### Versions
**year.minor.patch**, as in Holt Web: `2026.1.0`, `2026.1.1`, `2026.2.0`, then `2027.1.0` in a new
year. Only `versionName` in [`build.gradle.kts`](build.gradle.kts) is changed; the version code
follows from it (2026.1.0 → 20260100). Releasing: see [the workflows](../.github/workflows/README.md).

## Testing
Log: `adb logcat -s HoltDrop` (or Android Studio's Logcat filtered by `package:dev.erokhin.holt.drop`).

**Unit tests**: `./gradlew testDebugUnitTest`. `SendLoopbackTest` sends with both senders to
Holt Drop's own receivers on localhost (Quick Share: files, a link, declined; LocalSend: files,
text, declined). Remove any `adb forward tcp:53317` first, or LocalSend's part goes to the emulator.

1. **Opening works at all**: Holt Drop → Settings → Troubleshooting → **Test link** should open Holt Web.
2. **Quick Share without a phone**, from a computer on the same network
   ([`tools/qs_send.py`](../tools/qs_send.py)); the port is shown under Details:
   ```bash
   pip install protobuf cryptography
   python3 tools/qs_send.py <tv-ip> <port> --url https://example.com
   python3 tools/qs_send.py <tv-ip> <port> --text "hello"
   python3 tools/qs_send.py <tv-ip> <port> --file some-video.mp4
   ```
3. **LocalSend without the app**: plain HTTP on port 53317, see
   [LocalSend → Trying it with curl](src/main/java/dev/erokhin/holt/drop/localsend/README.md#trying-it-with-curl).
   On an emulator, `adb forward tcp:53317 tcp:53317` first.
4. **Android phone**: same Wi-Fi, Share → Quick Share → the TV's name. Compare the PIN.
5. **iPhone / Mac**: LocalSend → the TV's name.
6. **Sending from the TV**: `adb shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT https://example.com`
   opens the device list; a phone with LocalSend open or Quick Share visible to everyone should appear.

## Troubleshooting

| Symptom | Cause / fix |
| --- | --- |
| Phone sends, log says `Opened … (VIEW)`, but nothing appears on the TV | Background start blocked: Settings → Setup → **Display over other apps** (or the adb line in [Install](#install-on-the-tv) step 3). |
| One device sees the TV, another doesn't | That device is on another network: guest Wi-Fi, a different band/SSID, or mobile data. Router "client isolation" also hides it. On Samsung, update Google Play services and Quick Share; on old One UI (before ~6.1) look for a separate "Nearby Share"/Google Quick Share entry in the share sheet. Keep the share sheet open 10–15 s or toggle Wi-Fi. |
| TV disappears after a while | Check Details: *receiver: not running* → the system killed it (Settings → Setup → **Keep running in standby**, or its adb line); running but mDNS empty → the record dropped (the watchdog re-announces within 5 min, or Settings → Troubleshooting → Restart receiver). |
| LocalSend doesn't list the TV | Same network? Details should say `LocalSend port 53317`; `off: …` means the port is taken (by a LocalSend app on the TV itself, for example). Use **Send to IP** in LocalSend with the TV's address. |
| A YouTube/Netflix link opens in Holt Web | Logcat `Apps for <url>: []` means no installed app claims that link. Holt Drop needs `QUERY_ALL_PACKAGES` (in the manifest) to see apps that declare links with specific hosts. |
| TV appears twice | A stale mDNS record from an earlier build/run; reboot the TV once. |
| Prompt asks every time although you pressed Always | "Receiving" is set to *Ask every time*, or the phone's name changed. |
| `UKEY2: Next protocol '…'` | Newer Android offers a different next protocol; add support in `InboundConnection.handleUkeyClientInit`. |
| `SecureMessage HMAC mismatch` | Key derivation differs from the phone's; compare with NearDrop's `NearbyConnection.finalizeKeyExchange`. |

## Licenses
[MIT](../LICENSE). The app shows its licence and all third-party notices under **Licenses**; the
texts are in [`src/main/assets/licenses`](src/main/assets/licenses).

- Protocol knowledge and flow: [NearDrop](https://github.com/grishka/NearDrop) by Grishka (Unlicense),
  especially `PROTOCOL.md`.
- `src/main/proto/*.proto`: Google LLC / Chromium, Apache License 2.0 (headers kept).
- [Protocol Buffers](https://github.com/protocolbuffers/protobuf) (protobuf-javalite): BSD 3-Clause.
- AndroidX: Apache License 2.0.
- [Instrument Sans](https://github.com/Instrument/instrument-sans) font: SIL Open Font License 1.1.
- The LocalSend side follows the public [LocalSend protocol](https://github.com/localsend/protocol);
  no LocalSend code is included, so there's no licence to show. The app has a thank-you card for
  it under **Licenses**.
- Quick Share is a trademark of Google LLC and Samsung Electronics. Holt Drop is not affiliated
  with Google, Samsung, Apple or LocalSend.
