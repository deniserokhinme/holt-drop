[← Documentation](../../../../../../../README.md)

# Code structure

- [`quickshare/`](quickshare/README.md) — Quick Share, pure JVM (no Android imports, runs on a
  desktop): the receiver (TCP server, UKEY2, encryption, frames, incoming files) and
  `QuickShareSender`, the sending side.
- [`ble/`](ble/README.md) — Bluetooth LE: advertising, GATT server, Nearby's Weave socket as a
  Quick Share transport.
- [`localsend/`](localsend/README.md) — LocalSend: multicast discovery and the HTTP API, on the same
  listener interface as Quick Share (`quickshare/Model.kt`); `LocalSendPeers` (who's around) and
  `LocalSendSender` for sending.
- `protocol/` — the protocols on Android, one shape for both:
  - `Protocol` — `createServer(ctx, listener)` and `createClient(ctx)`; `Protocols.all` lists them
    in the order a device with several is tried (Quick Share, then LocalSend);
  - `Server` — receiving: `start`, `stop`, `needsRestart` (the watchdog);
  - `Client` — sending: `discover`, `stop`, `send`, `abort`; it finds `Peer`s;
  - `DeviceContext` — the TV as every protocol presents it: name, model, Quick Share endpoint ID,
    LocalSend fingerprint, where received files go (read from `Prefs` on each use);
  - `QuickShareProtocol` — server: the TCP receiver, mDNS, the Bluetooth beacon; client: mDNS
    browsing, the Bluetooth wake-up for phones, `QuickShareSender`;
  - `LocalSendProtocol` — server: `LocalSendServer`; client: `LocalSendPeers`, `LocalSendSender`
    with the TV's certificate.
- `send/` — sending from the TV ([the app on the TV → Sending](ui/README.md#sending-from-the-tv)):
  `Outgoing` (what to send, the result), `Finder` (merges the clients' devices: the same name at
  the same address is one row with several routes).
- `share/SettingsFile` — the settings as a `.json` to send to another TV, and reading it back.
- `service/` — the always-on part:
  - `HoltDropService` — foreground service: starts every protocol's server, holds the multicast
    lock, the notification and the update check;
  - `MdnsAnnouncer` — NsdManager registration without duplicates (used by Quick Share's server);
  - `StayVisible` — re-announces after network changes and wake-up, 5-minute health check;
  - `IncomingHandler` — decline when receiving is off, ask or not (`Prefs.needsConsent`), then hand
    what arrived to the `Opener` (a Holt Drop settings file opens "Apply these settings?" instead);
  - `BootReceiver` — starts after reboot and after updates.
- `consent/` — the "Receive from <device>?" prompt and the pending decisions (60 s timeout).
- `opener/Opener.kt` — links → their app (YouTube…) or Holt Web, text → clipboard, files → `ACTION_VIEW`.
- [`update/`](update/README.md) — new versions from the GitHub releases.
- [`ui/`](ui/README.md) — the screen: `MainActivity` (settings and status) and its dialogs:
  `RenameDialog`, `ReceivingDialog`, `SettingsDialog` (with Troubleshooting), `LanguageDialog`,
  `UpdateDialog`, `LicensesDialog`, `ShareDialog` (Send to phone), `ImportDialog`;
  `Sheet` is the shared layout of the settings sheets. `SendActivity` is the Share target: the
  device list for what other apps send.
- `i18n/Languages.kt` — the app's language, see [Languages](#languages) below.
- `Prefs.kt` — name, receiving mode, saved devices, Bluetooth, language, updates, the stable
  Quick Share and LocalSend identity.
- `Status.kt` — observable service state for the screen. `HoltDrop.kt` — log tag (`HoltDrop`) and the debug logger.

Outside the code: `res/` (the Holt look: dark background, lavender accents, focus "lift" for the
remote), `proto/` (Quick Share protobufs, from NearDrop, originally Chromium), `assets/licenses/`
(licence texts shown in the app), `art/` (logo sources), `tools/qs_send.py` (a desktop Quick Share
sender for testing).

## Languages

The texts are Android string resources: `res/values/strings.xml` (English), `values-de` (Deutsch),
`values-pl` (Polski). A text a language lacks comes from English, and lint reports missing and
extra translations and mismatched placeholders.

No language chosen (the default) follows the TV's language when there are texts for it, otherwise
English; Android picks the folder by itself. A chosen language (`Prefs.language`, picked in
`LanguageDialog`) is applied by `Languages.wrap(context)`: in `attachBaseContext` of the activities,
and where the service makes texts (the notification, `Opener`'s toasts, `Updater`'s messages), so it
can change while the service runs. Choosing recreates the screen and refreshes the notification.

- **A new text**: a `<string>` in `values/strings.xml`, then the same name in `values-de` and
  `values-pl`. Placeholders are `%1$s`, `%1$d`; `%%` for a percent sign.
- **A new language**: copy `values-de` to `values-<code>` (`values-fr`), translate it, and add it to
  `Languages.available` with its own name (`Language("fr", "Français")`).
- Kept in English on purpose, as in Holt Web: the Details lines (technical) and the licence cards.
- Labels must fit a 960 dp wide TV: the two rows of buttons at the bottom have little room.
