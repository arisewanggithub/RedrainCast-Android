# RedrainCast v0.5.29

Embedded version: `0.5.29` (version code 63).

## Changes

- Opus is now the default Android audio codec. The Android sender uses a fixed
  256 kb/s Opus bitrate. Raw PCM remains available, and existing PCM selections
  are preserved.
- Android no longer sends or receives AAC. Saved AAC selections open as Opus.
  If a peer does not support Opus, choose PCM or disable audio. Android does not
  automatically switch codecs when a peer rejects the selected codec.

## Compatibility and limitations

After an interruption, Opus recovery requires verified captured-source and encoder
timing. Generic encoders may not provide that evidence; use PCM if Opus recovery
is unavailable.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated checks do not establish Windows
interoperability, physical rendering or HDR output, shutdown behavior, or
native playback across devices. HDR requires a supported native HDR path, and
Android may block capture of protected content.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
