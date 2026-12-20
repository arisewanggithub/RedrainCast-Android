# RedrainCast v0.5.22

Embedded version: `0.5.22` (version code 56).

## Changes

- Adapt the Android decoded-PCM buffer target to measured residual queue
  pressure after native output writes, increasing quickly under pressure and
  decreasing gradually when the queue has sustained headroom.
- Keep arrival jitter, source shortages, inserted silence and underruns
  diagnostic-only for the adaptive target. Require recent native-head progress
  and conversion activity before adapting.
- Show the current arrival-jitter estimate alongside the maximum from the
  preceding 30 seconds of visible playback-statistics samples.

## Compatibility and limitations

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated checks do not establish physical-device
rendering, smooth playback, shutdown behavior, Windows interoperability or
native runtime behavior across devices. The buffering policy remains a bounded
retention safeguard, not a guarantee against playback interruptions or a
jitter-reserve estimator. Discovery is multicast-only and unauthenticated.
HDR requires a supported native HDR path, with SDR fallback otherwise;
protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
