# AirLink (MVP, v0.2.0)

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
QR pairing, visibility options, history, further settings, custom destination, retry button,
resume, transfer queue, shared plain text (EXTRA_TEXT), separate transport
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

## New in 0.2.0
- Quick settings button, light theme with animations, profile name and picture, paired devices.
- Pairing: each install has a keystore key and signs every connection. The code is shown unless both
  phones already saved each other. The receiver still taps Accept every time.
- Both phones need 0.2.0. It does not connect to 0.1.0.
- Built and unit tested by CI only; test on two phones.

## New in 0.3.0
- Quick settings and Share open a see-through pop-up. The app itself holds settings only.
- Speed: fastest-link mode, waits briefly for the Wi-Fi upgrade, and hashes while sending instead of before.
- Radios: Android doesn't let current apps switch Wi-Fi or Bluetooth silently, so the pop-up asks, and
  turning AirLink off leaves both as they are.
- Configurable on-time (1, 3, 5 or 10 minutes).
- Font: Inter (SIL Open Font License).
- Both phones need 0.3.0. Speeds have not been benchmarked.

## New in 0.5.0
- Works with 0.3.0 and 0.4.0 (not older). Unknown future messages are ignored.
- Shows when the other phone is on a different version. The newer phone can send the app over AirLink.
- Shared text and links arrive as a .txt file. Folders are not supported.

## New in 0.6.0
- Discovery setting (Off, Paired, Everyone) keeps the phone reachable in the background, with a notification.
  Requests pop up if "display over other apps" is allowed; otherwise they arrive as a notification.
  After a reboot or force stop, open AirLink from quick settings once to resume.
- Batches: the next file is queued without waiting for the previous one to be verified. One overall bar.
- Elapsed time. Wake and Wi-Fi locks during transfers.
- Not included: sending to several devices at once. Speed has not been benchmarked.

## New in 0.7.0: Universal Tap (first stage)
- A Bluetooth LE beacon highlights the phone held close. The sender confirms, the receiver accepts. No NFC needed.
- Signal thresholds are uncalibrated and need testing on real phones. The device list is always available.
- Not yet: NFC handoff, QR pairing, sending to several devices.
- The beacon carries the same short, stable device tag as the Nearby name, so a phone can be recognized again.

## New in 0.8.0: tap to pair
- With the pop-up open on both phones, holding them close runs a 3.5 second pairing countdown; moving apart cancels.
- Then either side can send over the same connection. First-time pairs still compare the code.
- The phone is findable while the pop-up is open, even with Discovery off.
- Tap pairing needs 0.8.0 on both phones.

## New in 0.9.0
- With Discovery on (Paired or Everyone), holding phones together links them from any screen, when unlocked.
  Needs "display over other apps"; without it a notification appears instead. Uses more battery.
- Full-screen linking animation. It draws over the screen; it can't bend what is underneath.

## New in 0.10.0: quicker, more reliable linking
- Searches as soon as another phone is around, and dials during the animation instead of after it.
- The dialled phone plays the animation too. Failed attempts retry twice.
- Slightly more sensitive detection, and a faster beacon (more battery). Needs 0.10.0 on both phones.

## New in 0.11.0
- Discovery and tap linking need only Bluetooth. Declining it leaves AirLink off.
- Wi-Fi is asked for after linking, and is required to send or accept files. No internet needed.

## New in 0.12.0
- Paired devices appear directly in the system Share menu. (Apps can't add buttons inside Gallery or Files.)
- Hold for 3 seconds to cancel. Swipe down or press back to hide; a bar at the bottom brings it back.
- Speed tips and the measured average speed. Receive now asks for Wi-Fi first.

## New in 0.13.0: resume interrupted transfers
- Files of 20 MB or more are sent as streams and continue from the byte where they stopped.
  Smaller files already saved are not sent again. Every file is still SHA-256 checked before saving.
- Needs 0.13.0 on both phones. Partial data is kept for 24 hours.
- Stream throughput has not been compared with the previous file payloads.

## New in 0.14.0: Turbo mode (experimental, off by default)
- File data goes over a Wi-Fi Direct group made by the receiver (5 GHz if possible); control stays on Nearby.
- Needs 0.14.0 and Turbo on for both phones. If it fails, Resume sends the normal way.
- Adds the INTERNET permission, which Android requires for local sockets.
- Not yet tested on devices or benchmarked.

## 0.14.1: Turbo setup fixes
- Falls back to a system-named Wi-Fi Direct group, clears leftovers, retries joining, waits longer.
- A failure now names the step and reason. Not yet verified on devices.

## 0.15.0: linking and resume
- Fixed: linked phones fell back to the linking screen when sending; tap retry cancelled itself; a result screen blocked relinking.
- Links within the 3 s animation or goes back (up to 1.5 s more if already mid-handshake).
- Unfinished sends survive restarts (7 days): Resume or Start new. Files under 20 MB that hadn't finished are sent again.
- The link refreshes itself when Wi-Fi comes on. Turbo is chosen on the linked screen.
- Not yet verified on devices.

## 0.16.0: synchronized linking
- Phones connect silently, then both show one 3 s countdown started by the same signal.
- A clearly weak signal or "Not now" stops it on both. Failed attempts retry without an error screen.
- Removed the time limit on connecting. Tap linking needs 0.16.0 on both phones.
- Not yet verified on devices.

## 0.17.0: catapult linking and sending
- Instant link animation on both phones (same signal), haptics and sound; code comes after it.
- Phones stay linked after sending, declining or cancelling before acceptance.
- Select files, tap Send: sling animation, light arrives on the receiver, accept or decline.
- Turbo switched off. No distance check after linking starts. Not yet verified on devices.

## 0.17.1
- The catapult animations use the iridescent light waves: wind up, release, settle. Look not yet checked on a device.

## 0.18.0
- Slower, eased animations. Send and Accept draw the light back at once, hold while loading, then release.
- Vibration patterns for draw, hold, release, link, arrival and decline. Not yet verified on devices.

## 0.18.1
- Vibration no longer repeats while waiting.
- Phones still together relink after a short pause; no need to pull them apart. Faster detection.
- Screen shows where to hold the phones (tops together).

## 0.19.0: group send, step 1
- Temporary switch in the app: Normal (point to point) or Group (star) connection mode, to compare speed.
- Group sending itself is not built yet.

## 0.20.0: group send (first version, Group mode only)
- Host taps Group send; up to 3 phones join by touching it; same files to all who accept, at the same time.
- Guests answer within 30 s. The host does not resume an interrupted group send.
- Automatic host detection by touch is not built. Not yet tested on devices.

## 0.21.0: group send, continued
- A third phone touching a linked one makes it the host; the first friend rejoins by itself.
- After a drop, rejoin and send again to those who missed it; files of 20 MB or more continue where they stopped.
- Not yet tested on devices.

## 0.22.0
- No Group mode setting: every connection is one-to-many (speed against the old mode not measured).
- "Start a group send" appears with 2+ phones around; whoever taps it hosts. Guests get a waiting page.
- A friend can join by touching the host or a guest.
- Detection is more sensitive and beacon power higher. Not yet tested on devices.

## 0.23.0
- Problem report: a local log (no file or people's names), shared only when tapped.
- Setup check: permissions, radios, overlay, battery and discovery, each with a fix button.
