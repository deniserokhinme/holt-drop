[← Documentation](../../../../../../../../README.md)

# Updates

Holt Drop updates itself from the [GitHub releases](https://github.com/deniserokhinme/holt-drop/releases)
(`Updater.kt`, the same as Holt Web's updater):

- The service asks GitHub for the latest release once a day (first a couple of minutes after it
  starts). Nothing about the user is sent: it's a plain request for the latest release.
- With **Auto-update: On** (the default, switched in the update window) a newer version is
  downloaded, its SHA-256 checked against the one GitHub publishes, and installed without asking.
  Not while a phone waits for an OK on the TV; the next check tries again.
- Android installs it only if it's signed with the same key as the installed app, so settings and
  saved devices stay, and no other APK can replace Holt Drop.
- The **first** self-update after installing with adb (or a file manager) needs one confirmation:
  Android asks whether Holt Drop may update itself. That prompt only appears on the Holt Drop
  screen (the button says **Update to …**), never over whatever is playing. After that, updates go
  without asking (Android 12+).
- **Settings → Updates** asks right away; **Update to …** (next to Settings, and in Settings →
  Updates) opens the window with what's new (the release notes), the progress, and the
  Auto-update switch.
- After an update started from the screen, Holt Drop opens again (`service/BootReceiver.kt`).

Needs the "install unknown apps" permission: Settings → Setup → Install updates ([Install on the TV](../../../../../../../../README.md#install-on-the-tv)).
How releases are made: [the workflows](../../../../../../../../../.github/workflows/README.md).
