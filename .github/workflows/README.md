[← Documentation](../../app/README.md)

# Ready-made APKs and releases (GitHub Actions)

## Android CI — [`android.yml`](android.yml)
Every push to `main` and every pull request builds the release APK and runs lint:
Actions → *Android CI* → the run → *Artifacts* (`holt-drop-<version>-<sha>.apk` and the lint report).
It can also be run by hand: Actions → *Android CI* → *Run workflow*.

## Releases
A `v*` tag also publishes a GitHub Release with `holt-drop-<version>.apk`; Holt Drop finds its
[updates](../../app/src/main/java/dev/erokhin/holt/drop/update/README.md) there.
```bash
git tag v2026.2.0 && git push origin main v2026.2.0
```
Before tagging, raise `versionName` in [`app/build.gradle.kts`](../../app/build.gradle.kts)
(see [Versions](../../app/README.md#versions)) and commit it. The tag must match `versionName`.

## Signing
To install new builds over old ones, they all need the same key. Add it as repository secrets
(Settings → Secrets and variables → Actions):
`HOLT_KEYSTORE_BASE64` (`base64 -i holt-drop.jks`), `HOLT_KEYSTORE_PASSWORD`, `HOLT_KEY_ALIAS`,
`HOLT_KEY_PASSWORD`. Without them the build is signed with a debug key, which TVs with a release
installed won't accept as an update.
