# RedrainCast v0.5.26

Embedded version: `0.5.26` (version code 60).

## Changes

- Remove the video and audio receiver input queue limit controls from Android
  sharing settings. The Android sender now requests a fixed 2000 ms limit for
  each enabled track. If the receiver does not support the option or rejects
  2000 ms, setup fails without retrying at a lower limit. Android receivers
  still accept the existing 250, 500, 750, 1000 and 2000 ms values from
  compatible senders.
- The limit bounds the timestamp span of queued packet starts; it is not a
  prebuffer delay or a latency guarantee. The underlying safety caps are
  unchanged: 512 packets and 64 MiB for video, and 512 packets and 1 MiB for
  audio. Other existing limits, including decoded-output bounds, can bind first.

## Compatibility and limitations

No live Windows interoperability test was performed for this change.
Automated checks do not establish device rendering, physical HDR output,
shutdown behavior or native runtime behavior across devices. Render callbacks
do not measure physical display FPS. Android capture can drift or silently
lose samples, and AAC with unknown priming still uses approximate timing.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. HDR requires a supported native HDR path, and
protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
