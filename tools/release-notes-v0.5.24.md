# RedrainCast v0.5.24

Embedded version: `0.5.24` (version code 58).

## Changes

- Add **Sync video to audio** in the sender's Video settings. It is off by
  default and applies to the next cast. Compatible peers can use estimated RAW,
  AAC or Opus timing to present video against audio the receiver has played.
  Single-track casts stay independent. If sync is requested for a dual-track
  cast but the receiver does not support it or the audio source is not playback
  capture, the cast reports an error instead of silently turning sync off.
- Enable **Show playback statistics on receiver (next cast)** to see the
  **Video clock** row. It shows when video is following audio, waiting for
  audio, paused because timing is unavailable or audio was lost, or running
  independently. Ordinary video waits for usable audio timing rather than
  silently switching to the independent clock. Audio can continue while video
  waits. Startup and track recovery remain independent: the first picture and
  protected recovery pictures do not wait for audio timing.
- Start the receiver's passive diagnostic inspection only after session
  acceptance is sent.

## Compatibility and limitations

Audio sync is an estimate, not a measurement of display-to-speaker alignment.
Android playback capture can drift and cannot detect frames dropped upstream
of `AudioRecord`. When an AAC encoder does not report its priming delay, the
estimate can retain an offset; the app does not assume a fixed delay. See
[the protocol notes](https://github.com/arisewanggithub/RedrainCast-Android/blob/v0.5.24/protocol/README.md#opt-in-estimated-audio-led-sync-on-android).

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated checks do not establish physical-device
rendering, smooth playback, shutdown behavior, Windows interoperability or
native runtime behavior across devices. Discovery is multicast-only and
unauthenticated. HDR requires a supported native HDR path, with SDR fallback
otherwise; protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
