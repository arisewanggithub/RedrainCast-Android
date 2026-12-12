# RedrainCast v0.5.15

Embedded version: `0.5.15` (version code 49).

## Changes

This version updates the release process and retains the receiver address
filtering prepared for v0.5.14:

- Receiver display-address filtering (#54) hides Android-reported IMS-only
  interfaces and unusable special-purpose IPv4 candidates, including CLAT and
  documentation ranges on normal networks. Usable special-purpose exceptions
  and Wi-Fi, Ethernet and cellular INTERNET candidates remain eligible.
- Temporary IPv6 addresses are hidden only when the same interface has a
  receivable non-temporary candidate with the same scope and network prefix.
  Temporary-only addresses and missing or conflicting metadata remain eligible.
  Deprecated and optimistic-DAD addresses remain valid receiving candidates;
  failed DAD and non-optimistic tentative addresses cannot replace temporary ones.
- IPv4-first ordering, listener binding, actual-bind logging, discovery and
  casting behavior are unchanged. The receiver still prefers TCP port 54321
  and falls back to an available port; displayed and discovered endpoints use
  the assigned port.

## Compatibility and limitations

Address candidates remain best-effort, not reachability proofs. Carrier NAT and
vendor-specific interfaces may limit reachability. Android link information
may omit stacked interfaces; unmatched interfaces retain the previous interface
filter. Startup diagnostic logs contain local IP addresses. This change does
not alter socket binding or playback paths.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Automated build and relink checks do not establish
physical-device rendering, smooth playback, Stop behavior, Windows
interoperability or native runtime behavior across devices. Sluggish playback
remains unresolved, as does the cause of the observed cross-app neighbor
failure. HDR requires a supported native HDR path, with SDR fallback otherwise;
protected content may remain unavailable by Android policy. The #54 focused
tests and data-preserving debug installations are not physical playback or
final receiver-UI acceptance.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
