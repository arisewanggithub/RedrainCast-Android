# RedrainCast v0.5.18

Embedded version: `0.5.18` (version code 52).

## Changes

- Adaptive Q5 decoded-PCM audio buffering is enabled by default, with no
  build property or user switch. The 50 ms target can rise in 25 ms steps to
  150 ms after qualifying stress and recent arrival/PTS jitter; healthy playback
  permits gradual decay. The steady-state FIFO ceiling is 110% of the target
  plus 60 ms; encoded admission and native output capacities do not grow.
- Playback statistics report measured audio bitrate in kbps (one decimal),
  receiver arrival jitter in milliseconds, and the last audio recovery origin
  and cause when available. Audio diagnostics expose adaptive target state,
  jitter samples and stress episodes; missing jitter is not shown as zero.
- The debug receiver adds opt-in, private incoming raw/PCM audio capture to
  standard little-endian PCM WAV. It observes receiver ingress before playback
  queue admission or decoding and is not a playback-output recording. See
  [private audio capture](PRIVATE_AUDIO_CAPTURE.md) for the local collector
  and handling instructions.

## Compatibility and limitations

Private capture is debug-only: release builds have no receiver or capture
implementation. It supports raw/PCM 48 kHz stereo s16le only; Opus and AAC are
explicitly rejected. It records received audio content, not diagnostics;
positive PTS gaps are filled with silence, not proof that the sender transmitted
silence. Capture is bounded and opt-in, but zero playback overhead is not
claimed. The collector requires already-authorized ADB and a private local
output path; do not attach captured audio to ordinary diagnostic reports.

There is no Windows capture implementation or physical-device proof from this
release. Automated checks do not establish real-device smooth playback, native
audio behavior, capture overhead, or Windows interoperability. The native
resampler JNI library is required on Linux for host JVM tests that exercise it;
the checkout does not provide a Windows host JNI substitute. The prior
sluggish playback and cross-app neighbor failure remain unresolved. Discovery
is still multicast-only and unauthenticated; older broadcast-only peers need a
matching multicast implementation to appear in Nearby. This release does not
claim that a corresponding Windows implementation has been published.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. HDR requires a supported native HDR path, with SDR
fallback otherwise; protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
