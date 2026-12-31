# RedrainCast v0.5.28

Embedded version: `0.5.28` (version code 62).

## Changes

- Replace separate video and audio checkboxes with a **Casting mode** dropdown
  that matches the Windows app: **Video only**, **Audio only**, or
  **Video and audio**.
- Hide inactive settings sections without discarding their settings. Changes
  take effect after Save and do not change a cast already in progress.
- Mark the current mode in the dropdown and wrap option labels on narrow
  displays with large text.

## Compatibility and limitations

The dropdown change was tested in Android UI regression tests, and a debug
build containing it was installed and verified on two test phones. No live cast
or Windows interoperability test was performed. These checks do not establish
device rendering, physical HDR output, shutdown behavior or native playback
across devices. Render callbacks do not measure physical display FPS. Android
capture can drift or silently lose samples; AAC with unknown priming still uses
approximate timing.

Android 11/API 30 or newer is required. The release includes `arm64-v8a`,
`armeabi-v7a` and `x86_64`. HDR requires a supported native HDR path, and
protected content may remain unavailable by Android policy.

Debug-signed installations use a separate application ID. Updating a production
installation requires the same production signing certificate.

Verify downloads using the attached `SHA256SUMS` and signing certificate report.
Matching license materials and the exact-build LGPL relink kit accompany the APK.
