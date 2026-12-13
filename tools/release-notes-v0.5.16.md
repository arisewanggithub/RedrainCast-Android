# RedrainCast v0.5.16

Embedded version: `0.5.16` (version code 50).

## Changes

- Nearby receiver discovery now uses IPv4 and IPv6 multicast on eligible
  local Wi-Fi and Ethernet networks. Addresses observed for the same receiver
  are grouped into one card, with automatic or explicit address selection.
- Receiver card controls respond to the first tap while preserving keyboard
  focus navigation.

## Compatibility and limitations

Discovery is multicast-only; older broadcast-only discovery peers need a
matching multicast discovery implementation to appear in Nearby. Manual
connection behavior is unchanged. Discovery is an unauthenticated hint, not
proof of receiver identity. This release does not claim that a corresponding
Windows implementation has been published.

Shared-port delivery, network ingress attribution, source binding and streaming
interoperability still require device validation across supported networks and
devices. Address candidates are not reachability proofs; carrier NAT and
vendor-specific interfaces can limit reachability. Debug discovery logs may
include local network addresses and interface metadata.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated build and relink checks do not establish
physical-device rendering, smooth playback, Stop behavior, Windows
interoperability or native runtime behavior across devices. Sluggish playback
remains unresolved, as does the cause of the observed cross-app neighbor
failure. HDR requires a supported native HDR path, with SDR fallback otherwise;
protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
