# RedrainCast v0.5.12

Embedded version: `0.5.12` (version code 46).

## Changes

- Preserve the sender's physical-write fence during teardown to avoid premature
  Stop completion and attachment-owner timeouts.
- Avoid reporting receiver readiness when its listener is dead or native cleanup
  is quarantined, and prevent stale cleanup from hiding a newer cast.
- Dispatch bounded video diagnostics asynchronously to avoid blocking playback.

## Compatibility and limitations

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated build and relink checks do not establish
physical-device playback or interoperability. Sluggish playback remains
unresolved, as does the cause of the observed cross-app neighbor failure.
Updating an existing installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
