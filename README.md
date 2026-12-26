# PDSync

Bidirectional sync between folders on an Android phone and folders on Proton Drive, in pairs you choose.

**This is a third-party application not officially supported by Proton.** It carries no Proton branding and identifies
itself to the API as `external-drive-pdsync`. For personal, non-commercial use, per the
[SDK guidelines](https://github.com/ProtonDriveApps/sdk#usage-guidelines-for-personal-projects).

Logo: [Quark structure proton](https://commons.wikimedia.org/wiki/File:Quark_structure_proton.svg) by Arpad Horvath,
[CC BY-SA 2.5](https://creativecommons.org/licenses/by-sa/2.5/). The app icons are adapted from it.

PDSync is licensed under the [GNU GPL, version 3](LICENSE). Sign-in and key unlocking are ported from Proton's Drive SDK, which is MIT licensed: see [NOTICE.md](NOTICE.md).

## Build and install

    export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
    ./gradlew :sync:test :app:assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

The debug build is for development only: it can be inspected over USB debugging. For daily use install a release
build, signed with your own key, which these scripts keep in Proton Pass (`pass-cli`):

    scripts/signing-setup.sh      # once
    scripts/build-release.sh
    adb install app/build/outputs/apk/release/app-release.apk

The release build is shrunk by R8, which removes unused code and resources but renames nothing
(`app/proguard-rules.pro`). The debug build and the device tests are not shrunk, so try a release after updating a
library.

A release cannot replace a debug install: uninstall that first (the app's settings are lost, your files stay).
`PDSYNC_VAULT` (default `Personal`), `PDSYNC_ITEM` (`PDSync release signing`) and `PASS_CLI` (`pass-cli`) choose
where the key is kept. Set them in the environment or in `scripts/signing.local`, which git ignores.

Calls to `*.proton.me` only accept the public keys Proton publishes for its own Android apps (`PROTON_PINS`). If
a sync reports "Proton's certificate keys are not the expected ones" (or sign-in "Certificate pinning failure")
on more than one network, Proton changed keys: update the pins and rebuild.
The sign-in page runs in the browser and is not covered. Folder pairs, sync history and results are stored
encrypted with a key wrapped by the Android Keystore.

Library checksums are pinned in `gradle/verification-metadata.xml`. After changing a dependency:

    ./gradlew --write-verification-metadata sha256 :sync:test :app:assembleDebug :app:assembleRelease

`./gradlew :app:connectedDebugAndroidTest` checks on a device that the native libraries load together (no account needed).

## Layout

| Path | Content |
| --- | --- |
| `sync/` | Sync engine in plain Kotlin, no Android, unit tested |
| `app/.../proton/DriveRemote.kt` | The only code that calls the Drive SDK |
| `app/.../proton/WebLogin.kt`, `Keys.kt` | Browser sign-in and key unlocking, ported from the SDK's account module |

## How it syncs

Each run compares the phone, Drive, and the state after the previous run.

- The first run merges both folders and deletes nothing. Same name with different content counts as a conflict (or, one-way,
  the source replaces it).
- Changed on both sides: both are kept, the phone copy gets `(conflict <time>)` in its name.
- Edited on one side and deleted on the other: the edit wins.
- Deleted files go to the Drive trash, or to `.pdsync-trash/` in the phone folder. Nothing is deleted permanently, unless you let a pair empty its phone trash (see below).
- A run that would delete more than 10 items and more than a quarter of the folder, or finds one side empty, stops
  and asks first.
- After the first full listing, Drive changes are read from events.

## Modes

Each pair has a direction and a "propagate deletions" switch. New pairs start two-way with deletions off.

- **Two-way**: as described above. Without deletions, a removal stays on its own side and is not copied back.
- **Upload only / download only**: only the destination is written. The source wins when both changed (download only
  keeps the phone's version in `.pdsync-trash/`). Something removed from the destination is copied there again. With
  deletions on, only items that were synced before are removed; other files at the destination are never touched.
- Turning deletions on later also applies removals made while it was off.
- Two-way conflicts: keep both (default), phone wins, or Drive wins (the phone's version goes to
  `.pdsync-trash/`). "Edited on one side, deleted on the other" is not affected: the edit wins.

## Emptying the phone trash

Per pair, under Sync options: never (default), after 1 week, after 4 weeks or after a custom number of days
(1 to 3650). The age counts from the moment a file was moved to `.pdsync-trash/`, not from its own date. The check
runs at the start of each sync of the pair, so a pair that never syncs keeps its trash. What it removes is gone for
good. The Drive trash is not touched.

## Schedules and connections

A new pair has no schedules and only syncs when started. Each pair can have several: a start date and time, a repeat in
hours, days or weeks, its own connection rules and notifications (on problems, on success). The connection rules are:
any connection or Wi-Fi / mobile data / Ethernet, require VPN, roaming, metered, and only while charging. A separate set
applies to a sync started by hand.

Times are approximate, since Android may postpone work, and nothing runs on a low battery. A run whose rules are not met
is tried again until the next one is due.

## Status

While a pair syncs, its card shows the change being worked on and the bytes done (also within a file). The
same progress is shown as a notification, also for scheduled runs. After a
run it shows how many files, folders and bytes are in sync, what was transferred and how long it took.

## Theme

Follows the system, or is set by hand to day or night at the bottom of the main screen. Night is true black for AMOLED.

## Filters and options

- Exclude or include filters on folder name (equals, contains) or file name (equals, contains, starts with, ends with),
  ignoring case. Exclude beats include. With include filters only matching files and the folders leading to them sync.
- A filtered path is left alone on both sides and loses its history: removing the filter later merges again and deletes
  nothing. Renaming a synced file into an excluded name does look like a deletion, so the other copy goes to the trash.
- A folder that still holds filtered content is not removed.
- Per pair: leave out of "Sync all", do not create empty folders, reset history.

## Limits

- Folder pairs may not share or nest folders, on the phone or on Drive. Removing a pair leaves all files in place.
- Renames and moves are repeated on the other side without transferring, when the file is otherwise unchanged,
  also with deletions off. An emptied folder then stays behind.
  Edited and renamed at once counts as delete plus add.
- A changed file is transferred whole; the SDK offers no block-level delta.
- Files whose names Android cannot store, or that differ only in case, are skipped and reported.
- No continuous sync or file watching.
- Proton plans a new encryption model around the end of 2026 or early 2027. Older SDK releases stop working then:
  raise `me.proton.drive:sdk` in `app/build.gradle.kts`, adapt `DriveRemote.kt` and check with `scripts/sbom.py` which
  native libraries come with it.

## Thumbnails

Proton cannot read the content, so the app makes the small pictures itself and uploads them encrypted with the file:
a thumbnail (512 px) for photos, videos and PDFs, and a preview (1920 px) for large photos and formats other than
JPEG and WebP. A file that cannot be read this way is uploaded without. Files that are already on Drive get one only
when they change.

## Security

Self-review of 2026-12-26 against the OWASP Mobile Top 10 (2024), with Android lint and a lookup of the libraries in
the OSV database. It is not a penetration test: no traffic was intercepted and the Proton SDK was not audited.

### Findings

| # | Severity | OWASP | Finding | Status |
|---|---|---|---|---|
| 1 | Low, reachability not shown | M2 | Native code inside Proton's libraries is behind: OpenSSL 3.5.7, Go 1.23.12 (no longer supported), `golang.org/x/crypto` 0.41.0 (34 OSV entries, mostly in its `ssh` and `openpgp` packages) and `cloudflare/circl` 1.6.2 (2 entries). The app's own network traffic uses Android's TLS, not these. | **Open.** SDK 0.39.0 still has OpenSSL 3.5.7; the Go code comes with `android-golib` |
| 2 | Low | M4, M10 | Signatures on names and content that Drive could not verify were ignored | Fixed: the files still sync, and the result lists them as a warning |
| 3 | Low | M6 | Notifications held file names, which could show on the lock screen | Fixed: counts only. The name of the pair's phone folder is still shown |
| 4 | Very low | M4 | A Drive folder such as `.PDSYNC-trash` could mix with the app's own | Fixed: reserved names are refused in any case |

An earlier review the same week led to: a signed release build, revoking the session on sign-out, certificate pinning,
encrypted pair names, history and results, no backup or device transfer, and pinned library checksums.

### By design

- Scheduled syncs run unattended, so the key password is usable without a fingerprint.
- The app has access to all files.
- Synced files and `.pdsync-trash` are readable on the phone, and that trash is kept unless the pair is set to empty it.
- Other people's public keys are trusted as Proton's server gives them.
- No obfuscation and no tamper detection.
- Whoever can read the password manager item with the release key can sign an update for your install.
- Uploaded photos, videos and PDFs are opened with Android's own decoders to make thumbnails. Parts of those run
  inside the app's own process, which holds the account keys, so Android security updates matter. A file that crashed
  the app this way is uploaded without a thumbnail at the next run.

### Limits

- The clean OSV result covers the Maven libraries only, not the native code (see finding 1).
- The SBOM lists the native code only in part: the Rust crates in `libproton_crypto.so`, the .NET packages in
  `libproton_drive_sdk.so` and the SQLite version could not be read.
- Library checksums were recorded on first download; signatures are not verified.

### SBOM

`sbom.cdx.json` (CycloneDX 1.6) lists the Maven libraries of the release build, the native files in the APK and the
OpenSSL and Go versions found in them, each with its supplier and dependencies, plus the time and author of the
file. For Go modules the supplier is the account or domain that publishes them. Rebuild it after a dependency change:

    ./gradlew :app:assembleRelease
    scripts/sbom.py
