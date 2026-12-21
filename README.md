# Holt Drop (TV receiver)

[![Android CI](https://github.com/deniserokhinme/holt-drop/actions/workflows/android.yml/badge.svg)](https://github.com/deniserokhinme/holt-drop/actions/workflows/android.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Android TV / Google TV service that receives links, text and files from phones over
**Quick Share** (Google/Samsung's "AirDrop for Android") and opens them on the TV.
No app is needed on Android phones: the TV simply appears in the Quick Share list.

Part of the Holt family: **Holt Web** (the TV browser) and **Holt Drop** (this receiver).
Holt Drop works with any app, not only Holt Web.

Status: works end-to-end on a TCL Google TV with Samsung phone/tablet senders.

## Screenshots
Scroll sideways →

<table>
  <tr>
    <td><img src="docs/screenshots/main.png" alt="Holt Drop on the TV" width="560"></td>
    <td><img src="docs/screenshots/licenses.png" alt="Licenses" width="560"></td>
    <td><img src="docs/screenshots/license-text.png" alt="A licence opened" width="560"></td>
  </tr>
  <tr>
    <td>The app on the TV: the name phones see, when to ask, troubleshooting</td>
    <td>Licenses: a card for everything built into the app</td>
    <td>OK on a card opens its licence; ▲ ▼ scroll</td>
  </tr>
</table>

## What happens to what you send

| Received | What the TV does |
| --- | --- |
| Link (or text that contains a link) | Opens in the **app made for it** if one is installed (YouTube links → YouTube, Netflix → Netflix, …: any non-browser app that claims the link). Otherwise in **Holt Web** if installed (`dev.erokhin.holt.web`), otherwise in the default browser. Google TV's built-in "no browser" stub would swallow plain web links, which is why Holt Web is preferred. |
| Plain text without a link | Copied to the TV's **clipboard** with a toast. Paste it in Holt Web: the address/search field offers "Paste from clipboard", or hold OK in a page field → Paste. |
| File | Saved to the app's cache and opened with `ACTION_VIEW` (photo → Holt Web, video → player, APK → installer, …). Files always go through the confirmation prompt unless "Ask" is set to Never. |

## The app on the TV

Holt Drop has a tile on the Google TV home screen. The screen has:

- **Name on phones**: what phones show in the Quick Share list, with a live preview of the
  entry. Type a name and press **Enter** (or move away from the field) to save; **Use TV name**
  goes back to the TV's own device name. Saving re-announces the TV, phones see the new name
  within seconds.
- **Ask before receiving**: OK cycles through
  - *Every time*: every link and file needs your OK on the TV;
  - *New devices* (default): devices you allowed with **Always from …** send without asking;
  - *Never*: anything sent from your network opens right away.
- **Forget pairs (N)**: removes every "Always from …" pairing; those devices ask again.
- **Details**: version, TCP port, mDNS name, whether the overlay permission is granted, last error.
- **Check for updates** / **Update to …**: see [Updates](#updates).
- **Restart receiver**, **Bluetooth** on/off (see below), **Test link**, **Overlay permission**: troubleshooting.
- **Licenses**: a card for everything built into the app (name, licence, what it's for);
  OK on a card opens the full licence text.

The confirmation prompt shows the sender, what is being sent and the PIN (the same 4 digits
are on the sender's screen), with **Decline**, **Always from <device>** and **Accept once**.

Pairing is by the name the sender announces (Quick Share gives unknown senders no stable ID).
Fine on a home network; a device with the same name would also be let through.

## Setup on a new TV

1. Developer options → Network debugging on the TV, then connect: `adb connect <tv-ip>:5555`
   (or pair from Android Studio's device manager).
2. Install the APK from the [latest release](https://github.com/deniserokhinme/holt-drop/releases/latest):
   `adb install holt-drop-<version>.apk` (or, for development, **Run** in Android Studio). Open
   Holt Drop once: that starts the receiver; after that it starts by itself on boot and after updates.
3. **Allow opening things from the background**. Without this, links and the prompt are
   silently blocked unless Holt Drop happens to be on screen:
   ```
   adb shell appops set dev.erokhin.holt.drop SYSTEM_ALERT_WINDOW allow
   ```
   (On some TVs: Settings → Apps → Special app access → Display over other apps → Holt Drop.)
   Details on the Holt Drop screen should then say `overlay: allowed`.
4. **Keep it awake**: exempt it from battery optimisation so the TV doesn't put it to sleep:
   ```
   adb shell dumpsys deviceidle whitelist +dev.erokhin.holt.drop
   ```
5. **Allow updates**: Holt Drop installs its new versions itself (see [Updates](#updates)):
   ```
   adb shell appops set dev.erokhin.holt.drop REQUEST_INSTALL_PACKAGES allow
   ```
   (Or Settings → Apps → Special app access → Install unknown apps → Holt Drop.)
6. Optional: remove leftovers of older builds, e.g. `adb uninstall dev.couch.browser`.

A debug build (Android Studio **Run**) is signed with a different key than the releases, so
switching between the two needs `adb uninstall dev.erokhin.holt.drop` (settings are lost).

If several devices are connected (TV + emulator), add `-s <serial>` after `adb`
(the serial is shown in Android Studio / `adb devices`).

## Staying visible in Quick Share

Over Wi-Fi, phones find the TV through its mDNS record (`_FC9F5ED42C8A._tcp`). The record goes stale when the TV sleeps or changes network, so
the service re-announces itself:

- when the network or IP address changes;
- 5 s after the TV wakes up (screen on);
- every 5 minutes if the receiver or its mDNS record has disappeared.

A re-announce waits while a confirmation prompt is open. The endpoint ID and the random part of
the endpoint info are stored once per install, so the TV keeps the same identity and does not
appear twice.

## Bluetooth (on by default)

Phones find the TV over Bluetooth LE within a second or two and can send even with their Wi-Fi off.

- **Discovery** (`quickshare/QsBle.kt`, format from google/nearby `connections/implementation/mediums/ble.cc`):
  connectable advertisement with service data 0xFEF3 = 17-byte header (V2, bloom filter of
  "NearbySharing", advertisement hash); GATT service 0xFEF3 serves the full advertisement
  (endpoint ID + name) from characteristic `00000000-0000-3000-8000-000000000000`.
- **Connection** (`BleReceiver.kt`): Nearby's Weave socket on the same service. The phone writes
  packets to `00000100-0004-1000-8000-001a11000101`, we indicate on `…0102`. Packet header:
  bit 7 control, bits 6-4 counter, bit 3 first, bit 2 last; control 0 = ConnectionRequest
  (answered with ConnectionConfirm: version 1, packet size ≤ 509). A message is
  `FC 9F 5E` + 4-byte length + frame (control messages start `00 00 00` and are ignored).
  The frames feed the same `InboundConnection` as Wi-Fi.
- **Wi-Fi upgrade** (`quickshare/QsTransport.kt`, `LanUpgrade`): for files, if the phone's
  ConnectionRequest lists WIFI_LAN, we offer `UPGRADE_PATH_AVAILABLE` (our IP + a fresh port);
  the phone connects, sends a plaintext CLIENT_INTRODUCTION (we ACK), then LAST_WRITE on
  Bluetooth; we answer SAFE_TO_CLOSE and continue the encrypted stream on TCP. Without Wi-Fi on
  the phone, files go over Bluetooth: 12–185 KB/s depending on the phone (a 1.1 MB picture took 1.5 min from a Samsung tablet).
- Android 12+ asks for Bluetooth permissions on the first start of the Holt Drop app. The button
  **Bluetooth: on/off** on the Holt Drop screen switches it.

Tested: link and a 5.7 MB photo from a Samsung tablet with Wi-Fi off. Not yet seen in the wild:
the Wi-Fi upgrade (a phone with Wi-Fi on normally finds the TV over mDNS and uses Wi-Fi directly).

## Layout

```
app/src/main/java/dev/erokhin/holt/drop/
  quickshare/            Pure-JVM Quick Share receiver (no Android imports, runs on a desktop)
    QuickShareServer.kt    TCP listener, advertisement data, hands transports to connections
    InboundConnection.kt   Per-connection state machine: request → UKEY2 → consent → payloads → upgrade
    Ukey2Server.kt         UKEY2 handshake, server side (PIN + session keys)
    FrameIo.kt             Length-prefixed frames, encryption on/off, switching sockets
    Frames.kt              Builders for every frame we send (offline + sharing layers)
    IncomingFiles.kt       Writing received files chunk by chunk, safe names, cleanup
    QsTransport.kt         Transport interface (TCP / Bluetooth)
    LanUpgrade.kt          Bluetooth → Wi-Fi LAN bandwidth upgrade, receiver side
    SecureChannel.kt       AES-256-CBC + HMAC-SHA256 SecureMessage layer
    QsCrypto.kt            HKDF, P-256 ECDH, PIN
    QsAdvertising.kt       mDNS service name / TXT "n" record encoding
    QsBle.kt               Bluetooth advertisement bytes (header, GATT value, bloom filter, MurmurHash3)
    Model.kt               Listener interface and data types
  ble/                   Bluetooth LE
    BleReceiver.kt         Advertising, GATT server, routing Weave packets to the session
    WeaveSession.kt        One phone's Weave socket as a QsTransport (sender thread, notifications)
    Weave.kt               Weave packet format (pure JVM)
    Streams.kt             Blocking input stream / frame-collecting output stream
  service/
    HoltDropService.kt     Foreground service: runs the server, mDNS and Bluetooth
    MdnsAnnouncer.kt       NsdManager registration without duplicates
    StayVisible.kt         Re-announce on network change / wake-up, 5-minute health check
    IncomingHandler.kt     Ask or not (Prefs.needsConsent), then hand what arrived to the Opener
    BootReceiver.kt        Auto-start after reboot / update
  consent/               "Receive from <device>?" prompt (Decline / Always / Accept once), 60 s timeout
  opener/Opener.kt       Links → their app (YouTube…) or Holt Web, text → clipboard, files → ACTION_VIEW
  ui/                    Home-screen tile: MainActivity (settings + status), RenameDialog,
                         ReceivingDialog, LicensesDialog
  Prefs.kt               Name, ask mode, paired devices, Bluetooth, stable endpoint ID
  Status.kt              Observable service state for the screen
  HoltDrop.kt            Log tag ("HoltDrop") and the debug logger
app/src/main/res/        Holt look: dark background, lavender accents, focus "lift" for the remote
app/src/main/proto/      Quick Share protobufs (from NearDrop, originally Chromium)
app/src/main/assets/licenses/  Licence texts shown in the app (Licenses screen)
art/                     Logo sources
tools/qs_send.py         Desktop Quick Share *sender* for testing without a phone
```

Build: AGP 9.5 with built-in Kotlin, Gradle 9.6, protobuf-javalite, minSdk 26, targetSdk 35.

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew lintDebug
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk
```

The Gradle daemon runs on JDK 25 (`gradle/gradle-daemon-jvm.properties`; Gradle downloads it if missing).

**Release key** (same scheme as Holt Web): the release build is signed with the key given by the
environment variables `HOLT_KEYSTORE` (path to the keystore), `HOLT_KEYSTORE_PASSWORD`,
`HOLT_KEY_ALIAS` and `HOLT_KEY_PASSWORD`. Without them it falls back to the debug key, so
`assembleRelease` always gives an installable APK. The keystore is never committed.

**CI**: [`.github/workflows/android.yml`](.github/workflows/android.yml) builds the release APK and
runs lint on every push to `main` and on pull requests; the APK (`holt-drop-<version>-<sha>.apk`) and
the lint report are attached to the run. Pushing a `v*` tag (e.g. `v2026.1.0`) also publishes a GitHub
Release with the APK. The repository secrets `HOLT_KEYSTORE_BASE64` (the keystore, base64),
`HOLT_KEYSTORE_PASSWORD`, `HOLT_KEY_ALIAS` and `HOLT_KEY_PASSWORD` switch it to the release key.

**Versions** are year.minor.patch, as in Holt Web: `2026.1.0`, `2026.1.1`, `2026.2.0`, then `2027.1.0`.
Only `versionName` in [app/build.gradle.kts](app/build.gradle.kts) is changed; the version code follows
from it (2026.1.0 → 20260100). A release: bump `versionName`, commit, then
`git tag v2026.1.1 && git push origin main v2026.1.1`. The tag must match `versionName`.

## Updates

Holt Drop updates itself from the [GitHub releases](https://github.com/deniserokhinme/holt-drop/releases)
(`update/Updater.kt`, same as Holt Web's updater):

- The service asks GitHub for the latest release once a day (first a couple of minutes after it starts).
  Nothing about the user is sent: it's a plain request for the latest release.
- With **Auto-update: On** (the default, switched in the update window) a newer version is downloaded,
  its SHA-256 checked against the one GitHub publishes, and installed without asking. Not while a
  phone waits for an OK on the TV; the next check tries again.
- Android installs it only if it's signed with the same key as the installed app, so settings and
  saved devices stay, and no other APK can replace Holt Drop.
- The **first** self-update after installing with adb (or a file manager) needs one confirmation:
  Android asks whether Holt Drop may update itself. That prompt only appears on the Holt Drop
  screen (the button says **Update to …**), never over whatever is playing. After that, updates
  go without asking (Android 12+).
- **Check for updates** on the screen asks right away; **Update to …** opens the window with
  what's new, the progress, and the Auto-update switch.

## Testing

Log: `adb logcat -s HoltDrop` (or Android Studio's Logcat filtered by `package:dev.erokhin.holt.drop`).

1. **Opening works at all**: Holt Drop → **Test link** should open Holt Web.
2. **Without a phone**, from a computer on the same network:
   ```
   pip install protobuf cryptography
   python3 tools/qs_send.py <tv-ip> <port> --url https://example.com
   python3 tools/qs_send.py <tv-ip> <port> --text "hello"
   python3 tools/qs_send.py <tv-ip> <port> --file some-video.mp4
   ```
   The port is shown under Details.
3. **Android phone**: same Wi-Fi, Share → Quick Share → the TV's name. Compare the PIN.
4. **iPhone / Mac**: a Quick Share client such as NearDrop (macOS) or QuickDrop (iOS);
   a Holt Drop sender for iPhone is planned.

## Troubleshooting

| Symptom | Cause / fix |
| --- | --- |
| Phone sends, log says `Opened … (VIEW)`, but nothing appears on the TV | Background start blocked: grant `SYSTEM_ALERT_WINDOW` (setup step 3). |
| One device sees the TV, another doesn't | That device is on another network: guest Wi-Fi, a different band/SSID, or mobile data. Router "client isolation" also hides it. On Samsung, update Google Play services and Quick Share; on old One UI (before ~6.1) look for a separate "Nearby Share"/Google Quick Share entry in the share sheet. Keep the share sheet open 10–15 s or toggle Wi-Fi. |
| TV disappears after a while | Check Details: *Not running* → the system killed it (do setup step 4); running but mDNS empty → the record dropped (the watchdog re-announces within 5 min, or press Restart receiver). |
| A YouTube/Netflix link opens in Holt Web | Logcat `Apps for <url>: []` means no installed app claims that link. Holt Drop needs `QUERY_ALL_PACKAGES` (in the manifest) to see apps that declare links with specific hosts. |
| TV appears twice | A stale mDNS record from an earlier build/run; reboot the TV once. |
| Prompt asks every time although you pressed Always | "Ask" is set to *Every time*, or the phone's name changed. |
| `UKEY2: Next protocol '…'` | Newer Android offers a different next protocol; add support in `InboundConnection.handleUkeyClientInit`. |
| `SecureMessage HMAC mismatch` | Key derivation differs from the phone's; compare with NearDrop's `NearbyConnection.finalizeKeyExchange`. |

## Not done yet

- Holt Drop HTTP API (`/info`, `/pair`, `/open`) and the iPhone/Mac sender app (ad-free Quick Share)
- Progress UI for large files, cleanup of old received files

## License

Holt Drop is released under the [MIT License](LICENSE). The app shows its licence and all
third-party notices under **Licenses**.

## Credits and third-party licences

- Protocol knowledge and flow: [NearDrop](https://github.com/grishka/NearDrop) by Grishka (Unlicense),
  especially `PROTOCOL.md`.
- `app/src/main/proto/*.proto`: Google LLC / Chromium, Apache License 2.0 (headers kept).
- [Protocol Buffers](https://github.com/protocolbuffers/protobuf) (protobuf-javalite): BSD 3-Clause.
- AndroidX: Apache License 2.0.
- [Instrument Sans](https://github.com/Instrument/instrument-sans) font: SIL Open Font License 1.1
  (`app/src/main/assets/licenses/ofl-instrument-sans.txt`).
- Quick Share is a trademark of Google LLC and Samsung Electronics. Holt Drop is not affiliated
  with Google, Samsung or Apple.
