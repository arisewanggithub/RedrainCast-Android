# RedrainCast v0.5.11

Embedded version: `0.5.11` (version code 45).

## Changes

- Consume the checksum-pinned FFmpeg 7.1.3-r5 three-ABI package, with updated
  source, provenance, consumer validation and LGPL relink materials.
- Add bounded setup-handshake tracing to debug builds for diagnosing connection
  setup. The trace provider is absent from production builds.

## Compatibility and validation

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated build and relink checks do not establish
physical-device playback or interoperability; sluggish playback remains
unresolved. Updating an existing installation requires the same production
signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
