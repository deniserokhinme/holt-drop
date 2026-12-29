<p align="center">
  <img src="art/holt-drop-squircle-lavender.svg" alt="Holt Drop" width="120">
</p>

<p align="center">
  <a href="https://github.com/deniserokhinme/holt-drop/releases/latest"><b>Download</b></a> ·
  <a href="app/README.md"><b>Documentation</b></a> ·
  <a href="app/README.md#install-on-the-tv">Setup</a> ·
  <a href="app/README.md#build">Build</a> ·
  <a href="#donations">Donations</a>
</p>

<p align="center">
  <a href="https://github.com/deniserokhinme/holt-drop/actions/workflows/android.yml"><img src="https://github.com/deniserokhinme/holt-drop/actions/workflows/android.yml/badge.svg" alt="Android CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT"></a>
</p>

# Holt Drop — send from any phone to the TV

An Android TV / Google TV receiver for links, text and files. Android phones send with
**Quick Share**, which is built in: the TV simply shows up in the share sheet. iPhones, Macs and
computers send with the free **LocalSend** app. What arrives opens on the TV: a YouTube link in
YouTube, a page in [Holt Web](https://github.com/deniserokhinme/holt-web), a photo in the viewer.

## Features
- **Quick Share** from Android phones and tablets (Samsung, Pixel, …): no app on the phone.
- **LocalSend** from iPhone, Mac, Windows and Linux: the TV appears in the app by itself.
  LocalSend is free and open source: [localsend.org](https://localsend.org).
- **Bluetooth**: phones find the TV within seconds, and can send with their Wi-Fi off.
- **Links open in their app** (YouTube, Netflix, …), otherwise in Holt Web or the browser;
  text goes to the TV's clipboard; files open with the TV's default app.
- **You decide what comes in**: ask every time, only for new devices, never, or receiving off.
  "Always from …" remembers a device.
- **Send from the TV**: Share in any TV app → Holt Drop → a phone or computer nearby. It goes over
  Quick Share or LocalSend, whichever that device has.
- **Move your settings to another TV**: Settings → Send to phone → Settings → the other TV (it's
  in the list too); it shows what would change and applies it on OK.
- **Your name for the TV**, as phones show it.
- **Set up on the TV**: Holt Drop walks you through its permissions; adb only where a TV has no
  setting for one.
- **English, German and Polish**: the TV's language by default.
- **Updates itself** from the GitHub releases.
- **Stays visible**: re-announces itself after standby and network changes, starts on boot.

More: [the app on the TV](app/src/main/java/dev/erokhin/holt/drop/ui/README.md) ·
[Quick Share](app/src/main/java/dev/erokhin/holt/drop/quickshare/README.md) ·
[LocalSend](app/src/main/java/dev/erokhin/holt/drop/localsend/README.md) ·
[Bluetooth](app/src/main/java/dev/erokhin/holt/drop/ble/README.md)

## Screenshots
Scroll sideways →

<table>
  <tr>
    <td><img src="docs/screenshots/main.png" alt="Holt Drop on the TV" width="560"></td>
    <td><img src="docs/screenshots/settings.png" alt="Settings" width="560"></td>
    <td><img src="docs/screenshots/licenses.png" alt="Licenses" width="560"></td>
    <td><img src="docs/screenshots/license-text.png" alt="A licence opened" width="560"></td>
  </tr>
  <tr>
    <td>The app on the TV: the name phones see, when to ask, the ports and names</td>
    <td>Settings: language, Bluetooth, updates, troubleshooting, licences</td>
    <td>Licenses: a card for everything built into the app</td>
    <td>OK on a card opens its licence; ▲ ▼ scroll</td>
  </tr>
</table>

## Install
1. Download `holt-drop-<version>.apk` from the [latest release](https://github.com/deniserokhinme/holt-drop/releases/latest).
2. Put it on the TV. With a computer: turn on developer options and wireless debugging on the TV
   (it shows the IP address and port), then:
   ```bash
   T=<ip:port>   # e.g. 192.168.1.50:5555
   adb connect $T
   adb -s $T install -r holt-drop-<version>.apk
   ```
   Without a computer, any TV app that installs APKs from a link (e.g. Downloader) works too.
3. Open Holt Drop once: the receiver starts, and from then on it starts by itself.
4. Give it the permissions a TV doesn't offer in its settings (opening things from the
   background, staying awake, updating itself): [three adb commands](app/README.md#install-on-the-tv).

To build it yourself, see [Build](app/README.md#build).

## Donations
I don't ask for any money: I made Holt Drop for myself in the first place, and it stays free.
If you'd like to donate anyway, please give the money to your local animal shelter instead.

## License
[MIT](LICENSE). Third-party parts and their licences: see [Licenses](app/README.md#licenses).
Quick Share is a trademark of Google LLC and Samsung Electronics; LocalSend is an independent
open-source project. Holt Drop is not affiliated with Google, Samsung, Apple or LocalSend.
