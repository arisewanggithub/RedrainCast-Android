# Private sender GPU-stage snapshots (debug only)

This captures actual sender screen pixels. It is not ordinary diagnostics, and
never exposes media through LAN endpoints. Use only with explicit sender-content
consent. **GPU readback synchronizes with the GPU and may temporarily stall an
actively casting sender.** PNG encoding and filesystem operations are off the
render thread; no playback locks or periodic readbacks are added.

The sender must already have this debug build installed. **Do not install over
an active cast**: installation can terminate it. The collector does not install,
restart, connect devices, change crops, or change display/network settings.

## Collect one frame

Use an existing, identity-verified, authorized ADB sender transport. Choose a new
ZIP filename in a private, non-cloud-synced directory whose Windows ACL allows
only the intended user, SYSTEM, and administrators. Python file mode `0600`
does not establish Windows ACL privacy. NTFS hardlinks are required for exclusive
publication of the completed ZIP.

```powershell
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" `
  tools\collect-private-projection.py --serial SENDER_TRANSPORT `
  --output E:\PrivateEvidence\sender-frame.zip --allow-private-screen
```

ADB defaults to `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`; override
with `--adb` or `ADB`. Collection waits for one naturally occurring accepted
sender frame, without requesting recovery, a keyframe, or encoder restart.

The ZIP contains a same-latched-frame pair:

* `input.png`: the full external-OES input sampled through its SurfaceTexture
  transform, before application crop and source-rotation normalization. This is
  **not** a raw gralloc dump. The producer's own crop/transform is still applied.
* `output.png`: the actual encoder-surface framebuffer after the application's
  normal crop/rotation shader and letterboxing, before presentation/swap/encoding.
  The input diagnostic is rendered afterward into a separate temporary FBO;
  it does not replace the encoder framebuffer.
* `metadata.json`: source/requested buffer dimensions and rotation, an independent
  display observation, active crop/fullscreen settings, encoder geometry,
  timestamp/PTS, rotation metadata, SurfaceTexture matrix, application UVs,
  planned/queried viewport, queried EGL surface dimensions, scissor enablement,
  and readback duration. PNG coordinates are top-left.
  `crop` is `[x,y,width,height]` in the natural display raster; viewports/scissor
  boxes are `[x,y,width,height]` in GL bottom-left coordinates. UV pairs follow
  the quad's bottom-left, bottom-right, top-left, top-right vertex order, before
  multiplication by the column-major SurfaceTexture matrix.

Actual external producer buffer dimensions cannot be queried through GLES2.
Input dimensions are the renderer's requested default-buffer dimensions, not
proof that the producer honored them. The independent display observation is
not atomic with Android's buffer publication or virtual-display resizing.
Use non-content `dumpsys display` alongside the pair to inspect actual virtual
display state. Only the SDR ProjectionRenderer path is instrumented.

## Privacy, limits, and interpretation

Control follows the receiver collector's existing pattern: a debug-only
`DUMP`-protected receiver and a matching one-use app-private `run-as` ticket,
expiring after ten seconds. Status and files remain in non-backed-up app-private
`no_backup/projection-capture`; no files, pixels, tokens or exception messages
are put in logs. Release builds have no control receiver or readback implementation.
The inactive debug path performs only a nullable atomic check; release has no
per-frame diagnostic work.

There is one outstanding request, tied to the renderer identity. A replacement
renderer cannot consume it. A request without an accepted frame times out after
ten seconds. Dimensions are at most 4096 per side, with at most eight million
input/output pixels combined. Readback uses GPU memory plus CPU buffers; PNG
encoding adds bounded transient copies. The collector limits the ZIP payload
to 40 MiB, metadata to 64 KiB, and uses per-process transfer watchdogs.
No claim of zero rendering impact is made while explicitly enabled.

Ctrl+C requests deletion. Files are deleted after collection, on cancellation,
failed capture, new capture, or after 120 seconds of retained result lifetime.
Next process initialization purges interrupted files. Cleanup failures are fixed
error codes and block new collection until a purge succeeds; the token is
retained for delete retry. Process suspension, process death, blocked storage,
or lost ADB may defer cleanup until timers run or the next process start.
Local ZIPs persist until you delete them.

A strip already in `input.png` places the problem upstream of application crop/
rotation (including producer transform), not necessarily in a particular Android
component. Clean input with faulty output implicates application transform/
viewport/rendering or the encoder EGL target. Clean output with faulty independently
played pre-decode MP4 points later, toward encoding/transport or the PC decoder.
The pair alone cannot prove transport integrity or exact simultaneous receiver
presentation. Compare matching PTS where possible.

## Validation

```powershell
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" tools\private-projection-test.py
$env:JAVA_HOME = "$env:LOCALAPPDATA\Copilot\Toolchains\jdk-21.0.13-x64"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
.\gradlew.bat :app:testDebugUnitTest --tests "*PrivateProjectionCaptureTest" `
  :app:assembleDebug :app:compileReleaseKotlin
```

Host tests cover private authorization, one-frame/owner fencing, cancellation,
late completion rejection, readback bounds, failed FBO allocation, synthetic
RGBA-to-PNG channel/origin conversion, cleanup failure/retry, and collector
transfer/exclusive-publication behavior. They do **not** establish physical GPU
readback correctness, PNG colors/orientation, real-device memory/latency, or
preserved playback during an enabled capture. Validate those only after an
authorized idle-time deployment and an explicitly triggered test cast.
## Optional metadata correlation

The separate [private geometry trace](PRIVATE_GEOMETRY_TRACE.md) can be explicitly
armed before a consented snapshot. Snapshot metadata then includes its trace token,
process ID and renderer owner ID; the trace records snapshot begin/end with the same
source PTS. Neither tool automatically arms the other. The metadata-only trace
performs no GPU readback; this snapshot collector still requires separate
`--allow-private-screen` consent and can stall the active sender.
