[← Documentation](../../../../../../../README.md)

# Code structure

- [`quickshare/`](quickshare/README.md) — the Quick Share receiver, pure JVM (no Android imports,
  runs on a desktop): TCP server, UKEY2, encryption, frames, incoming files.
- [`ble/`](ble/README.md) — Bluetooth LE: advertising, GATT server, Nearby's Weave socket as a
  Quick Share transport.
- [`localsend/`](localsend/README.md) — the LocalSend receiver: multicast discovery and the HTTP API,
  on the same listener interface as Quick Share (`quickshare/Model.kt`).
- `service/` — the always-on part:
  - `HoltDropService` — foreground service: runs Quick Share, LocalSend, mDNS and Bluetooth;
  - `MdnsAnnouncer` — NsdManager registration without duplicates;
  - `StayVisible` — re-announces after network changes and wake-up, 5-minute health check;
  - `IncomingHandler` — decline when receiving is off, ask or not (`Prefs.needsConsent`), then hand
    what arrived to the `Opener`;
  - `BootReceiver` — starts after reboot and after updates.
- `consent/` — the "Receive from <device>?" prompt and the pending decisions (60 s timeout).
- `opener/Opener.kt` — links → their app (YouTube…) or Holt Web, text → clipboard, files → `ACTION_VIEW`.
- [`update/`](update/README.md) — new versions from the GitHub releases.
- [`ui/`](ui/README.md) — the screen: `MainActivity` (settings and status) and its dialogs:
  `RenameDialog`, `ReceivingDialog`, `SettingsDialog` (with Troubleshooting), `LanguageDialog`,
  `UpdateDialog`, `LicensesDialog`; `Sheet` is the shared layout of the settings sheets.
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
