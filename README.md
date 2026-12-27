# AirLink (MVP, v0.1.0)

Offline file sharing between Android 10+ phones with Google Play services, using Nearby Connections.

## Status

| Item | State |
|---|---|
| Protocol, filename safety, SHA-256, speed maths | Implemented, 5 JVM tests passed |
| Discovery, code confirmation, accept/reject, file transfer | Written, Compiles; **not tested on a phone** |
| Share menu (single and multiple), file picker | Written, Compiles; **not tested on a phone** |
| Verified save to Downloads/AirLink, progress, foreground notification | Written, Compiles; **not tested on a phone** |
| Debug APK | Built by GitHub Actions (run 52135496022) |

## Not implemented yet
QR pairing, trusted devices, history, settings, custom destination, custom device name, retry button,
resume, transfer queue, shared plain text (EXTRA_TEXT), branded icon and theme, separate transport
interface, ViewModels, multi-module layout.

## Build
- **GitHub:** push this folder to a repository, open Actions, run "Build APK", download the artifact.
- **Android Studio:** open the folder, use Gradle 8.13 and JDK 17, then Run. No wrapper is included
  (`gradle wrapper --gradle-version 8.13` creates one).

Dependency versions are a known-compatible set, not necessarily the newest. Check them before release.

## Use
1. Receiver: open AirLink, tap Receive.
2. Sender: share files to AirLink (or tap Send), pick the receiver.
3. Both compare the code and confirm. Receiver taps Accept.

## Limitations
- "Byte-for-byte" means identical to what the source app hands to AirLink. Android or a gallery app can
  remove photo location data before sharing. Compare hashes against the originals when testing.
- Receiving needs temporary space for a second copy of the largest file.
- Senders hash every file before offering it, so large selections take a while to start.
- Discovery and visibility stop when the app leaves the screen.
- If the app is closed during a transfer, restart the transfer.

## Test on two phones
- [ ] Install, grant permissions, discover each other
- [ ] Reject, then accept
- [ ] Share 1 photo and several photos from Google Photos / Gallery
- [ ] Video, PDF, ZIP, 100 MB, 1 GB: compare SHA-256 on both sides
- [ ] Duplicate filename, cancel midway, walk out of range, lock screen
- [ ] Bluetooth off, Wi-Fi off, low storage
