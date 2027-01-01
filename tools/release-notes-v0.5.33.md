# RedrainCast v0.5.33

Embedded version: `0.5.33` (version code 67).

## Changes

- Android receivers now support Windows-estimated audio-led presentation
  version 2 only. Windows version-1 offers do not qualify and version-1
  selections are rejected; there is no silent downgrade. The video-clock
  envelope remains version 1. Android-estimated version 2, attested clocks,
  recovery, COMMIT and unrelated codec/color capabilities are preserved.
- Windows-estimated Raw PCM and Opus video pacing now maps fresh native
  device-frame brackets through pitch-preserving audio crossfades, using the
  oldest audible source contribution and forward continuity.
- Guarded Q5 catch-up uses Android's own route and native-reserve policy.
  Lost timing proof holds ordinary video and cancels or reanchors catch-up,
  without an independent video-clock fallback. A source discontinuity requires
  fresh timing in the new source region before catch-up can resume.
- Expiry of catch-up proof on a duplicate timestamp preserves still-valid
  video timing history. Mixed or estimated scheduling support remains separate
  from destructive recovery cutoffs; pending-tail settlement and discontinuity
  discard accounting are retained.

## Compatibility and verification

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Casting remains unauthenticated and unencrypted;
use a trusted LAN or VPN. Windows senders using the replaced estimated
version-1 profile must migrate to the exact version-2 contract.

The receiver patch passed independent static review, 201 targeted local JVM
tests and a local debug build. These checks do not establish physical
Windows/Android capture, network or acoustic interoperability, device-specific
rendering or shutdown behavior, or HDR acceptance.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
Production signing differs from debug signing; switching certificates can require
uninstalling and losing app data. Do not uninstall automatically.
