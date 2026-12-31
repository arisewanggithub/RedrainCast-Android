# RedrainCast v0.5.25

Embedded version: `0.5.25` (version code 59).

## Changes

- Add receiver support for compatible Windows senders using AV1 SDR or
  HEVC HDR10, including coded audio timing and native startup and recovery
  checks.
- Smooth video timing in selected Windows casts and opt-in Android casts
  using RAW, Opus or AAC with reported priming. The receiver interpolates
  between confirmed played-audio positions about 80 ms behind local
  monotonic time, trading latency for fewer catch-up discards when audio
  observations arrive in steps. It does not extrapolate past confirmed
  audio. Startup and protected recovery pictures can still proceed without
  an audio timing bracket. Independent scheduling is unchanged.
- Show decoded, submitted and render-callback FPS separately in playback
  statistics. The recent renderer discard percentage is the share of
  submissions plus explicit renderer discards that were discarded. It does
  not count network loss or missing render callbacks as discards.

## Compatibility and limitations

Android AAC with unknown priming keeps the previous approximate timing
estimate. Android capture can drift or silently lose samples; interpolation
does not correct or attest to those losses. Render callbacks do not measure
physical display FPS or prove that frames were dropped on-screen.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. HDR requires a supported native HDR path, and
protected content may remain unavailable by Android policy. Automated checks
do not establish physical HDR output, device rendering, shutdown behavior,
Windows interoperability or native runtime behavior across devices.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
