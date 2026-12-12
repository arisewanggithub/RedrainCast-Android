# RedrainCast v0.5.13

Embedded version: `0.5.13` (version code 47).

## Changes

- The receiver prefers TCP port 54321 and falls back to an available port if
  binding fails. Displayed and discovered endpoints use the assigned port.
- Receiver addresses show IPv4 first, then IPv6, excluding IPv6 link-local
  addresses and known software and VPN interfaces on a best-effort basis.
  Displayed addresses do not guarantee reachability. Startup diagnostic logs
  contain local IP addresses.

## Compatibility and limitations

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
