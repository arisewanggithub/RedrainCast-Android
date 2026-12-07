# RedrainCast v0.5.10

Embedded version: `0.5.10` (version code 44).

## Highlights

- Harden independent V4 audio/video startup, recovery, lane replacement and
  teardown. Fix an intermittent healthy-Stop cleanup failure caused by successful
  native retirement racing the receiver's outstanding-owner snapshot.
- New sender audio settings default to raw PCM at 48 kHz stereo s16le
  (1.536 Mbps payload plus transport overhead). Saved PCM, AAC and Opus selections
  are preserved. With stream recovery negotiated, generic compressed encoders
  lacking verified captured-source and encoder-delay mapping fail explicitly
  before capture; choose PCM or disable audio. There is no automatic codec
  fallback or mid-track codec switch.
- Improve deferred compressed-audio recovery and reject stale recovery receipts.
  AAC decoder creation/configuration/start failures can retire audio independently
  only after successful resource cleanup. Permanent audio failure retires capture
  and restores the sender's previous mute state after capture cleanup settles.
  Failed or pending native cleanup is never reported as successful retirement.
- Improve bounded diagnostic publication and terminal-failure attribution.
  Consume the checksum-pinned FFmpeg 7.1.3-r3 three-ABI package with package
  verification and updated source/relink materials; no r5 adoption is included.

## Validation and compatibility caveats

- Focused host regressions cover READY settlement, stale identities, successful
  retirement during Stop, pending owners and failed-cleanup quarantine.
  Full canonical Linux CI and the exact merged-main release workflow must pass
  before publication, including signing and all three ABI relink checks.
- These automated checks do not establish physical-device rendering, smooth
  playback, bilateral Windows interoperability, OEM codec provenance or native
  runtime behavior for every configuration. Sluggish playback remains unresolved;
  this release does not claim to fix it.
- The video COMPLETE publication/settlement recovery-budget race remains
  unconfirmed and is not claimed fixed. If recovery begun on active video exceeds
  its original ten-second deadline, the entire cast ends, including healthy audio.
  Audio and video remain independent while recovery is possible.
- Android 11/API 30 remains the minimum. HDR requires a supported native HDR path;
  SDR fallback is required when unavailable. Protected content may remain
  unavailable by Android policy.
- Debug-signed installations use a separate application ID and do not replace
  production-signed installations. Updating requires the matching production
  signing certificate.

## Installation

`RedrainCast-0.5.10.apk` supports Android 11/API 30 or newer and includes
`arm64-v8a`, `armeabi-v7a` and `x86_64`. Version code 44 permits updating earlier
installations only when the production signing certificate matches.

## Downloads and source

Once published, verify downloads using the attached `SHA256SUMS` and signing
certificate report. Matching license materials and the exact-build LGPL relink
kit are included in the release assets.
