# RedrainCast v0.5.8

Embedded version: `0.5.8` (version code 42).

## Highlights

- Add LAN-controlled video and audio isolation modes for diagnosing casting
  paths. `NORMAL` remains the default; experiments use bounded transitions and
  track recovery to restore ordinary playback.
- Reduce avoidable sender queue and telemetry work and make definite control
  admission congestion retryable.
- Default new audio settings to Opus at 192 kbps. Existing saved codec choices
  are preserved. Opus requires a compatible encoder; the sender does not
  silently switch codecs when one is unavailable.

## Validation and compatibility caveats

- H.265/PCM and Opus physical-device casts were performed during development.
  Their evidence does not establish exact audio-isolation coverage, smooth
  playback, losslessness or audibility. AAC decode isolation has not been
  device-tested.
- PCM decode isolation is unsupported because PCM has no compressed decoder to
  bypass. Audio and video isolation results depend on the selected encoder,
  receiver, device and network; no physical-performance or zero-overhead claim
  is made.
- Isolation modes are diagnostic experiments, not production playback modes.
  Return to `NORMAL` and confirm recovery before treating a session as ordinary
  playback. Diagnostic captures may contain sensitive operational information;
  share them only with trusted recipients.
- Automated tests and builds do not establish physical-device rendering,
  interoperability or native/runtime behavior for every configuration.
- Android 11/API 30 remains the minimum. HDR requires a supported native HDR
  path; SDR fallback is required when unavailable. Protected content may remain
  unavailable by Android policy.
- Debug-signed installations use a separate application ID and do not replace
  a production-signed installation. Updating requires the matching production
  signing certificate.

## Installation

`RedrainCast-0.5.8.apk` supports Android 11/API 30 or newer and includes
`arm64-v8a`, `armeabi-v7a` and `x86_64`. Version code 42 permits updating
earlier installations only when the production signing certificate matches.

## Downloads and source

Once published, verify downloads using the attached `SHA256SUMS` and signing
certificate report. Matching license materials and the exact-build LGPL relink
kit are included in the release assets.
