# RedrainCast v0.5.6

Embedded version: `0.5.6` (version code 40).

## Highlights

- Make receiver video scheduling independent of audio: video uses a
  video-owned monotonic timeline and track-local startup/recovery, while audio
  retains its own source/output clock and regulation.
- Add independent receiver input queue limits for video and audio. The choices
  are 250 ms, 500 ms, 750 ms and 1000 ms, with 250 ms as the default. Each limit
  bounds the encoded packet-start presentation-timestamp span; it is not a
  playback-delay or end-to-end-latency guarantee. Existing byte and packet safety
  caps still apply.
- Bound late-video handling by retaining the newest stale decoded picture and
  permitting bounded, immediate presentation fallback after the documented stale
  conditions. Recovered delivery does not reanchor the original video timeline.
  Recovery-picture protection, catch-up and stale dropping remain bounded and
  generation-specific.
- Continue track-local stream recovery and independent queue/worker accounting.
  Playback statistics identify track-isolated queues and measurements, and remove
  misleading coupled playback-epoch/skew fields.
- Update settings, diagnostics, protocol documentation and fixtures for strict
  queue-limit negotiation and independent video timing.

## Validation and compatibility caveats

- Validation scope is limited: do not interpret source, fixture or JVM coverage as a
  physical-device, native AudioTrack, codec, compositor or live-casting result.
- Automated checks do not establish physical-device rendering, optical scanout,
  network interoperability, all native/runtime paths or Windows acceptance.
  Presentation smoothness can vary with encoder, decoder, device load and network
  conditions. Continuous input beyond queue capacities can still cause
  congestion, recovery or frame loss; lossless overload is not guaranteed.
- Dual-track playback requires compatible independent-video-clock negotiation.
  Queue-limit selections and receiver capability support must be negotiated
  explicitly. Verify video-only and dual-track compatibility with each intended
  peer before treating an older or mixed build as interchangeable.
- The Android 11/API 30 minimum remains unchanged. HDR requires a supported
  native HDR path; SDR fallback is required when the device does not provide
  one. Protected content may remain unavailable by Android policy.
- Debug-signed installations use a separate application ID and do not replace
  a production-signed installation. Updating to a production build requires the
  matching production signing certificate.
- Diagnostic evidence and playback statistics can contain sensitive operational
  information. Share captures only with trusted recipients. Virtual and hybrid
  audio diagnostic modes remain debug experiments, not production playback modes.

## Installation

`RedrainCast-0.5.6.apk` supports Android 11/API 30 or newer and
includes `arm64-v8a`, `armeabi-v7a` and `x86_64`. Version code 40
permits updating earlier installations only when the production signing
certificate matches.

## Downloads and source

Verify downloads using the attached `SHA256SUMS` and signing certificate
report. Matching license materials and the exact-build LGPL relink kit are
included. This is the stable v0.5.6 release.
