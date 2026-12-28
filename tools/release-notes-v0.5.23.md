# RedrainCast v0.5.23

Embedded version: `0.5.23` (version code 57).

## Changes

- Give the Android receiver's decoded-PCM queue (Q5) more headroom when
  playback pressure remains after refilling native output. The adaptive
  target still starts at 50 ms and can now grow to 500 ms instead of 150 ms.
  Encoded input and native audio output capacities are unchanged.
- Shrink the target faster once playback has been pressure-free for 30 seconds
  and the queue has enough headroom: by up to 100 ms above 150 ms, while
  retaining 25 ms steps at or below 150 ms.
- Account for source PCM retained by the FFmpeg resampler between conversions.
  The receiver and native resampler use the same bounded output allowance
  for retained source and rate compensation, without flushing filter history
  or silently truncating PCM.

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
