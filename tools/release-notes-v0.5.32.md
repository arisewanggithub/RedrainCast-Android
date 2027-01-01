# RedrainCast v0.5.32

Embedded version: `0.5.32` (version code 66).

## Changes

- Android receivers can now automatically reduce sustained decoded audio
  backlog on a single active physical output. This applies to Raw PCM and
  Opus with independent playback, and to Android audio-led video sync when
  the receiver has a fresh native timestamp and valid decoded source mapping.
  Catch-up uses pitch-preserving PCM processing at nominal AudioTrack speed.
- Catch-up stays off when the route, timing, progress, or native reserve
  checks cannot qualify. Android API 30–35 can report only one routed device;
  catch-up stays off for BLE broadcast and when Android reports multiple
  active outputs.
- Attested and Windows-v1 audio clocks keep their existing playback behavior:
  crossfades cannot provide one exact source anchor, and Windows-v1 still
  needs a valid native/source timestamp bracket or waits for audio.
  If an Android-estimated Opus stream loses valid coded source timing,
  the receiver stops catch-up. Opus without an estimated source origin
  does not establish an estimated clock. There are no sender or protocol changes.

## Compatibility and verification

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Casting remains unauthenticated and unencrypted;
use a trusted LAN or VPN.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
