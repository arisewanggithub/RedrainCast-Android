# RedrainCast v0.5.21

Embedded version: `0.5.21` (version code 55).

## Changes

- Add independent 2-second video and audio receiver input queue limits.
- Raise Android receiver packet and byte safety limits to accommodate longer
  queues. The selected limit bounds queued packet timestamp span, not playback
  delay; other safety limits can still apply first.

## Compatibility and limitations

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Older peers can reject the 2-second selection;
update both sender and receiver when using it.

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
