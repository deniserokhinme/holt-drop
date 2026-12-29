[← Documentation](../../../../../../../../README.md)

# The app on the TV

Holt Drop has a tile on the Google TV home screen. Its screen:

- **How phones see this TV**: the name in the phone's Quick Share list (and in LocalSend), as a
  preview of the entry. OK opens **Name this TV**; Save re-announces the TV, phones see the new
  name within seconds. An empty name goes back to the TV's own device name.
- **Receiving**: OK opens the choice
  - *Ask every time*: every link and file needs your OK on the TV;
  - *Saved devices only* (default): devices you allowed with **Always from …** send without asking;
  - *Never ask*: anything sent from your network opens right away;
  - *Off*: the TV declines everything.

  **Forget saved devices (N)** at the bottom removes every "Always from …"; those devices ask again.
- **Details** (bottom left): the Quick Share TCP port, the mDNS name, LocalSend's port; below them
  what's wrong, if anything (receiver not running, `setup: … missing`, the last error).
- **Update to …** appears next to Settings when a new version is out: see [Updates](../update/README.md).
- **⚙ Settings** (bottom right) opens a sheet (`SettingsDialog`, built on `Sheet`):
  - **Setup** (`SetupDialog`): the permissions Holt Drop needs, each with a line on why and
    whether it's *Allowed*: Display over other apps, Install updates, Keep running in standby,
    Bluetooth. OK opens the TV's own setting
    (Back comes back, the row updates), or asks with the Android dialog (Bluetooth). Where the TV
    has no such setting (an empty stub counts as none), the adb command is shown instead. Opens
    by itself on the first start if something is missing;
  - **Language**: see [Languages](#languages);
  - **Bluetooth**: on / off, or off on the TV ([Bluetooth](../ble/README.md));
  - **Updates**: check now, or install the new version ([Updates](../update/README.md));
  - **Send to phone** (`ShareDialog`): **Settings** (a `holt-drop-settings.json`) or **Details**
    (the Details lines and the recent log, for asking for help), to a device nearby: see
    [Sending from the TV](#sending-from-the-tv);
  - **Troubleshooting**: **Test link**, **Restart receiver**, and all the Details lines with the
    version and Bluetooth
    ([Troubleshooting](../../../../../../../../README.md#troubleshooting));
  - **Licenses**: a card for everything built into the app; OK on a card opens the full licence.

## The accept prompt
`consent/ConsentActivity`: "Receive from <device>?", what is being sent (files with their size and
type, a link or text with its beginning), and for Quick Share the PIN: the same 4 digits are on
the sender's screen. LocalSend has no PIN, so there's no PIN line. Buttons: **Decline**,
**Always from <device>** and **Accept once**. Without an answer it declines after 60 seconds.

Saved devices are kept by the name the sender announces (Quick Share gives unknown senders no
stable ID). Fine on a home network; a device with the same name would also be let through.

## What happens to what arrives
`opener/Opener.kt`, the same for Quick Share and LocalSend:

| Received | What the TV does |
| --- | --- |
| Link (or text that contains a link) | Opens in the **app made for it** if one is installed (YouTube links → YouTube, Netflix → Netflix, …: any non-browser app that claims the link). Otherwise in **Holt Web** if installed (`dev.erokhin.holt.web`), otherwise in the default browser. Google TV's built-in "no browser" stub would swallow plain web links, which is why Holt Web is preferred. |
| Plain text without a link | Copied to the TV's **clipboard** with a toast. Paste it in Holt Web: the address/search field offers "Paste from clipboard", or hold OK in a page field → Paste. |
| File | Saved to the app's cache and opened with `ACTION_VIEW` (photo → Holt Web, video → player, APK → installer, …). |
| Holt Drop settings file | **Apply these settings?** (`ImportDialog`) with what would change (name, receiving, Bluetooth, language, auto-update, new saved devices); nothing changes without **Apply**. Saved devices are added, never removed. |

## Sending from the TV
Holt Drop is a Share target: in any TV app that shares (a file manager, a gallery, a browser),
Share → **Holt Drop**. Settings → Send to phone opens the same window (`SendActivity`).

- **Devices nearby** fill in as they're found (each protocol's client, merged by `send/Finder`):
  - Android phones with Quick Share visible to **everyone** (visibility *Contacts* only works
    between Google accounts). The TV sends the Bluetooth "wake up" that the phone's own share sheet
    sends, so phones nearby start announcing themselves; that needs the Bluetooth permission;
  - phones and computers with **LocalSend** open (they answer the TV's announcement).

  A device with both is one row; Quick Share is tried first, LocalSend if Quick Share fails
  before the phone has seen the offer (never twice for the same offer).
- **OK** sends. The row shows what happens: *Accept it on the phone · PIN 1234* (Quick Share, the
  same PIN as on the phone), the percentage, then *✓ Sent*, *Declined on the device* or *Didn't
  work: OK tries again*. OK on a row that's sending cancels. One device at a time.

## Languages
English, Deutsch and Polski. **Settings → Language** opens the choice: *TV language* (the default; English when the
TV's language isn't one of them) or one of the three, each in its own language. The screen switches
at once, the notification follows. How it's built: [Code structure → Languages](../README.md#languages).
