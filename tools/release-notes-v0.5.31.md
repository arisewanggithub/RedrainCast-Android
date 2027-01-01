# RedrainCast v0.5.31

Embedded version: `0.5.31` (version code 65).

## Changes

- Playback statistics now show the requested Q5 catch-up speed. This is a
  receiver request, not a measurement of the device's playback speed.
- Automatic Q5 catch-up remains inactive pending paired-device qualification.
  Ordinary audio playback and drift compensation remain in use.

## Compatibility and verification

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Casting remains unauthenticated and unencrypted;
use a trusted LAN or VPN.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
