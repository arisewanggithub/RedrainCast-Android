# RedrainCast v0.5.17

Embedded version: `0.5.17` (version code 51).

## Changes

- Wi-Fi and Ethernet receiver IPv6 display and discovery offers now use
  link-local addresses. IPv4 remains available; other interfaces retain their
  existing address policy.
- Receiver and sender address labels omit device-local link-local zones while
  retaining the selected interface and network for routing.
- Discovered link-local connections use the sender's discovery ingress scope
  for control, media, reattachments and diagnostics.
- Manual connection selects a sender-local scope for a zone-free link-local
  address only when one eligible Wi-Fi/Ethernet path exists. Ambiguous paths
  keep the dialog open with sender-local zone examples rather than guessing.

## Compatibility and limitations

Discovery remains multicast-only and unauthenticated; older broadcast-only
peers need a matching multicast implementation to appear in Nearby. This
release does not claim that a corresponding Windows implementation has been
published.

Link-local IPv6 requires both peers on the same local link. Explicit manual
zones must identify the sender's interface, not the receiver's. Network loss
or unavailable interface metadata can require reconnecting or retrying;
there is no automatic interface fallback after selection. Shared-port delivery,
network ingress attribution, source binding and streaming interoperability
still require device validation across supported networks and devices.
Address candidates are not reachability proofs; carrier NAT and vendor-specific
interfaces can limit reachability. Debug discovery logs may include local
network addresses and interface metadata.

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
