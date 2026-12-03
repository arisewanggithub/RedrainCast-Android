# RedrainCast v0.5.9

Embedded version: `0.5.9` (version code 43).

## Highlights

- Improve handling of sender screen rotation and resize, including ordered
  native video updates, deferred retry and rotation reconciliation.
- Update receiver video fitting during layout traversal to better preserve
  presentation geometry as the source changes size.
- Add opt-in, debug-only private video, projection and geometry collectors
  for investigating casting behavior. These captures can contain sensitive
  information and should only be shared with trusted recipients.

## Validation and compatibility caveats

- Automated tests and builds do not establish physical-device rendering,
  smooth playback, interoperability or native/runtime behavior for every
  configuration. Sluggish Galaxy-to-projector playback remains unresolved;
  this release does not claim to fix it.
- Android 11/API 30 remains the minimum. HDR requires a supported native HDR
  path; SDR fallback is required when unavailable. Protected content may remain
  unavailable by Android policy.
- Debug-signed installations use a separate application ID and do not replace
  a production-signed installation. Updating requires the matching production
  signing certificate.

## Installation

`RedrainCast-0.5.9.apk` supports Android 11/API 30 or newer and includes
`arm64-v8a`, `armeabi-v7a` and `x86_64`. Version code 43 permits updating
earlier installations only when the production signing certificate matches.

## Downloads and source

Once published, verify downloads using the attached `SHA256SUMS` and signing
certificate report. Matching license materials and the exact-build LGPL relink
kit are included in the release assets.
