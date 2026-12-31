# RedrainCast v0.5.27

Embedded version: `0.5.27` (version code 61).

## Changes

- Fix outgoing Android Opus at 256 kbps and AAC at 320 kbps. Android
  configures the encoder and advertises the same rate in the session request.
  The encoded bitrate control has been removed, and legacy overrides no
  longer affect compressed audio.
- Android prefers compatible encoders for the selected codec without silently
  changing the codec or bitrate. Raw PCM, disabled audio, video, and Android
  receiver handling of peer-provided bitrates are unchanged.

## Compatibility and limitations

The debug APK for this change was installed and its identity verified on two
test phones. No live cast or Windows interoperability test was performed.
Automated checks and install verification do not establish device rendering,
physical HDR output, shutdown behavior or native playback across devices.
Render callbacks do not measure physical display FPS. Android capture can drift
or silently lose samples, and AAC with unknown priming still uses approximate
timing.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. HDR requires a supported native HDR path, and
protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
