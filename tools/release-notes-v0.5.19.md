# RedrainCast v0.5.19

Embedded version: `0.5.19` (version code 53).

## Changes

- Playback statistics retain the last positive silence and discarded-PCM
  increases and show decoded-PCM buffer peaks.
- Media queue statistics show current and interval-peak packet counts,
  tracked sizes and spans alongside their ceilings. Last admission status
  distinguishes transient pressure from rejected packets.
- Statistics layouts keep columns stable during ordinary updates and adapt
  to narrow panels and enlarged text.
- A valid receiver fatal control error recorded before the sender captures its
  terminal outcome takes precedence over a preceding, strictly validated
  replacement-media admission rejection. The rejection remains diagnostic
  evidence and remains fatal if no control error arrives.

## Compatibility and limitations

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`.

Automated checks do not establish physical-device rendering, smooth playback,
Stop behavior, Windows interoperability or native runtime behavior across
devices. The intermittent first-rotation tiny-strip issue, sluggish playback
and the cause of the cross-app neighbor failure remain unresolved. Discovery
is multicast-only and unauthenticated; older peers need compatible discovery.
HDR requires a supported native HDR path, with SDR fallback otherwise;
protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
