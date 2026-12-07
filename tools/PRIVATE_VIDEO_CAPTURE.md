# Private incoming-video sample (debug receiver only)

For explicitly triggered sender GPU-stage PNG snapshots, see
[PRIVATE_PROJECTION_CAPTURE.md](PRIVATE_PROJECTION_CAPTURE.md).

This is **screen content**, not diagnostics. Nothing is added to the unauthenticated
LAN diagnostics endpoint; its no-media promise and all existing diagnostic consent
windows remain unchanged. No server, upload, external codec service or third-party
transfer is used. Do not attach this file to ordinary diagnostic reports.

The sender can proxy compatible receiver diagnostic records and isolation commands
without receiver ADB, but those commands carry metadata, not encoded video.
The implemented private MP4 collector below is a separate receiver-side ADB
route; a generic diagnostic proxy is not a media export. See the
[route matrix](LIVE-SUMMARY.md#choose-the-right-route) for alternatives.

## Collect during an existing cast

Use an already-authorized ADB connection to the **receiver**, the debug app
`dev.redrain.cast.debug`, and Python 3. No app installation, deployment, pairing,
device discovery or connection is performed by this command:

```powershell
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" `
  tools\collect-private-video.py --serial RECEIVER_SERIAL --duration 5 `
  --output E:\PrivateEvidence\incoming.mp4 --allow-private-video
```

ADB defaults to `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`; override
with `--adb PATH` or `ADB`. Choose a new filename in a private, non-cloud-synced
directory. Windows privacy follows that directory's ACLs; Python's mode `0600`
is not a substitute for Windows ACLs. The local filesystem must support
same-directory hardlinks (e.g. NTFS), used for exclusive, complete-file publication.
The output is a silent MP4; playback needs local H.264/H.265 decoder support.

Every invocation requires the explicit opt-in flag and device serial.
**Ctrl+C cancels and requests deletion**, including during transfer. Do not terminate
the collector forcibly: on an interrupted ADB connection, receiver expiry remains
the fallback. There is no permanent capture preference or unattended auto-arming.

## What is captured

The tap is after receiver protocol/current-generation validation but **before
playback queue admission, isolation drops, decoder input, rendering or UI rotation**.
It retains the incoming encoded access units, not decoded screen pixels.
Playback drops/congestion may therefore differ from the sample.

* `--duration` is 1–30 whole seconds of **source presentation time**, beginning at
  the next flagged and bitstream-verified IDR. Pre-IDR frames are discarded.
* The protocol has no standalone, non-disruptive keyframe request. The tool does
  **not** abuse stream recovery, restart an encoder or alter the cast. If no IDR
  arrives within fifteen seconds, it fails with
  `KEYFRAME_TIMEOUT_NO_REQUEST_AVAILABLE`. HEVC CRA/BLA are explicitly unsupported,
  rather than risk leading pictures/dependencies masquerading as a decodable start.
  The bounded wait accommodates the sender's default ten-second IDR interval plus
  margin. Longer user-configured intervals are not overridden: if their next IDR
  misses this deadline, capture fails explicitly. Existing byte/packet limits still
  apply while waiting and may fail earlier on high-rate streams.
* PTS is rebased to zero. Frames in `[first IDR PTS, first IDR PTS + duration)` are
  included. The next frame reaching the boundary proves coverage; an empty muxer
  EOS sample specifies the final sample's exact end. The boundary frame itself
  is not included. Stalls, missing boundary frames, non-increasing PTS (including
  duplicates/B-frame reordering), or gaps over one second fail, not short-success.
* Supported: SDR, single-layer Annex-B H.264 or HEVC video, with exactly one
  SPS/PPS or VPS/SPS/PPS set. AV1, HDR/tone mapping, changed/incomplete CSD and
  non-Annex-B input fail explicitly. Codec parameter sets are supplied to Android's
  MP4 muxer; in-band parameter-set changes are checked on included samples.
* The first included frame's clockwise rotation becomes MP4 track rotation.
  Any different per-frame rotation **within the requested interval** fails with
  `ROTATION_CHANGED` and deletes the whole sample. A change at/after the excluded
  boundary does not change the sample. No silently wrong track-level orientation,
  transcoding or guessed rotation segmentation is performed.
* Connection-owner/session/generation/configuration identity is fenced. Recovery,
  video-lane retirement/replacement, format changes, stop or disconnect invalidate
  an in-progress sample (`STREAM_CHANGED`). A new cast cannot inherit consent.
  Audio-only and release receivers cannot capture.

## Bounds, privacy, and cleanup

Control uses a debug-manifest receiver protected by `android.permission.DUMP`
(shell/privileged callers) **plus a one-use, app-private run-as ticket**. The ticket
expires after ten seconds, using receiver time; its random 128-bit token also
binds status and the transferred filename. Neither broadcasts nor LAN diagnostics
serve media. Release has no control receiver/provider or capture implementation.
ADB authorization and access to a debuggable app are powerful: this mechanism
does not protect a debug build against someone who already controls its ADB UID.

Ingress offers references to immutable packets to a nonblocking, bounded queue;
it never waits for disk, parsing, muxing or diagnostics, and adds no playback
lock. Disabled ingress is an atomic nullable lookup. Enabled limits are 64 queued
packets, 8 MiB queued bytes, 2 MiB per packet, 256 KiB codec configuration,
64 MiB / 9,000 packets total incoming encoded data (including discarded pre-IDR data), and
65 MiB finalized file size including MP4 overhead. Overflow fails and discards,
rather than dropping dependencies or delaying playback. One writer thread does
parsing and disk I/O. There is still allocation, memory retention, scheduling,
CPU and storage contention while enabled: **zero playback impact is not claimed**.

The receiver uses only its private, non-backed-up `no_backup/encoded-capture`
directory. There is no raw elementary-stream staging file. Incomplete MP4s and
queued references are discarded on errors/cancellation; collector transfer uses
a private local `.partial` file which is removed on failure. Successful device
files are deleted after transfer; all retained results expire after 120 seconds
or are purged by the next capture. Capture wall-time watchdogs enforce a
fifteen-second keyframe deadline and duration-plus-five-second recording deadline;
ingress independently stops accepting bytes after at most duration-plus-twenty
seconds even if the writer is stalled.

The collector allows duration-plus-22 seconds for capture (15-second IDR wait,
five-second recording grace, two-second status margin). Its 12-second timeout is
per ADB metadata/control subprocess, not a limit on the overall capture: start
acknowledges immediately and collection observes private status separately.
Binary transfer retains its separate 20-second watchdog and 12-second process-exit
timeout; deletion is requested afterwards, including on timeout/failure.
These transfer and cleanup budgets remain within the 120-second retention window
under responsive ADB; disconnected/unresponsive devices fall back to receiver expiry.

As with all app timers, a killed/suspended process or blocked filesystem cannot
execute timely deletion. On the next app-process start, the debug initializer
purges the entire dedicated directory before accepting any new control command.
Cleanup errors are explicit and prohibit starting another sample. No media or
exception payload is written to app logs. Delete the collector file yourself
when finished.
During completion/expiry, deletion, status-write and scheduling failures emit
fixed error codes under the local `PrivateVideoCapture` log tag, never paths,
tokens, exception text or screen data. If deletion fails, an in-process cleanup-failure latch preserves
the owning token for an authorized delete retry. New starts must successfully
retry that purge before they can capture; a failed retry returns `CLEANUP_FAILED`.
Successful purge (including next-process startup cleanup) clears the latch.
If status cannot be written either, the fixed local error log remains the report;
failed cleanup is not silently treated as successful expiration.

## Interpreting evidence and validation

An artifact in this independently played encoded sample places the defect before
receiver decoding/rendering, but does not by itself distinguish sender capture,
sender encoding, transport corruption or the PC player's own decoder. A clean
sample also does not prove that the visual incident occurred within this interval.
The file is re-muxed without transcoding, not a byte-for-byte network trace.

Deterministic JVM tests cover IDR/configuration, timestamp and rotation behavior,
limits/deadlines/cancellation, fencing, access controls and cleanup.
The socket-ingress regression also negotiates an actual loopback receiver cast,
arms capture, and verifies that an incoming HEVC CRA reaches the predecode
capture core and produces its expected unsupported-start error. This verifies
the stream tap, not native muxing or playability. Collector tests use fake ADB
and binary streams:

```powershell
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" tools\private-video-test.py
$env:JAVA_HOME = "$env:LOCALAPPDATA\Copilot\Toolchains\jdk-21.0.13-x64"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
.\gradlew.bat :app:testDebugUnitTest --tests "dev.redrain.cast.capture.*" :app:assembleDebug
```

Host tests do not establish device muxer interoperability, physical playback,
real-device overhead or exact PC player rotation behavior. Verify those only
on an idle, authorized device; the implementation task does not deploy to or
alter currently active devices.
The JVM capture tests use a fake `SampleSink`, and collector tests use synthetic
binary streams: neither invokes Android's native `MediaMuxer` or decodes a real
muxed MP4. They therefore cannot prove actual output playability. An isolated
Android emulator/instrumentation run with a valid synthetic AVC/HEVC fixture and
local decode/probe could establish additional evidence without touching live
devices, but that is not established by this host-only test setup.
