# RedrainCast v0.5.30

Embedded version: `0.5.30` (version code 64).

## Changes

- Removed the separate LAN diagnostics service, live summaries and probes, and
  their remote capture/export tools. The app no longer advertises or accepts
  those diagnostic features.
- Playback statistics and bounded automatic sender reports remain available.
  When supported by the receiver, telemetry travels over the existing cast
  connection; exporting a report is still an explicit action in Settings.
- Debug-only private media capture over authorized ADB remains available; it
  is not part of the production app.

## Compatibility and limitations

Casting and playback do not require the removed diagnostics features. Tools
that relied on the separate diagnostic service no longer work with this version.
Casting remains unauthenticated and unencrypted; use a trusted LAN or VPN.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. Physical paired performance was not measured.
Automated checks do not establish Windows interoperability, physical rendering
or HDR output, shutdown behavior, or native playback across devices. HDR
requires a supported native HDR path, and Android may block capture of
protected content.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
