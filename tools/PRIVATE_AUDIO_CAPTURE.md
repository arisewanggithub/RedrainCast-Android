# Private incoming-audio sample (debug receiver only)

This records **received audio content**, not diagnostics. The LAN diagnostics
endpoint is unchanged; it never serves media. No upload or external service is
used. Do not attach captured audio to ordinary diagnostic reports. The debug
receiver must be running a cast with **raw/PCM stereo 48 kHz s16le**. Opus and
AAC are explicitly rejected (`UNSUPPORTED_CODEC`); this feature does not decode
or claim to support compressed audio.

## Collect

Use already-authorized ADB on the **receiver**, debug package
`dev.redrain.cast.debug`, and Python 3. This does not install, pair, connect,
start a cast, change sender settings, or request capture permission.

```powershell
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" `
  tools\collect-private-audio.py --serial RECEIVER_SERIAL --duration 5 `
  --output E:\PrivateEvidence\incoming.wav --allow-private-audio
```

ADB defaults to `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`; override
with `--adb PATH` or `ADB`. Choose a new path in a private, non-cloud-synced
directory. The local filesystem must support same-directory hardlinks (e.g.
NTFS); Windows access depends on directory ACLs. The result is standard
little-endian PCM WAV, playable in local audio players (for example VLC).
Ctrl+C requests deletion; do not forcibly terminate the collector. The receiver
also expires retained output after 120 seconds; delete the local file yourself
when finished.

## Capture semantics

The tap observes validated receiver ingress before playback queue admission,
isolation drops, decoding or output. It retains immutable incoming packet
references on a bounded queue and performs file I/O on a dedicated writer.
It never waits for disk or diagnostics or takes playback locks; disabled ingress
is an atomic lookup. Enabled capture still incurs allocation, scheduling, CPU
and storage contention; zero playback impact is not claimed.

The first packet after arming starts the requested 1–30 seconds of source time
(PTS rebased to zero); packets preceding arming are not retained. The output is
exactly the requested duration: packets crossing the boundary are trimmed.
Positive PTS gaps are filled with silence, and a stalled stream is padded to
the boundary after duration plus five wall-clock seconds if it had started.
If no packet arrives within 15 seconds, capture fails with `PACKET_TIMEOUT`.
Non-increasing/overlapping PTS and unaligned PCM fail explicitly. At 48 kHz,
one-frame timestamps may use either floor (`0,20,41,62,...`) or nearest
rounding (`0,21,42,63,83,...`); frame positions are anchored to the first PTS
so sub-frame timestamp quantization does not insert phantom silence. The status
includes `packets`, `silenceFrames`, `firstPtsUs` and `lastPtsUs`; silence is
synthetic and is not evidence that the sender transmitted silence. The capture
does not distinguish sender, transport, or receiver-side queue/output defects;
compare it with playback and existing diagnostics.

Limits: 64 queued packets, 1 MiB queued bytes, 64 KiB per packet, 9,000 packets
and 8 MiB total incoming data; finalized WAV is at most 8 MiB. Overflow fails
and discards rather than dropping dependencies or slowing playback. Session,
format and owner identity fence the capture; recovery continues an in-progress
capture when the same session and format survive, including a new generation
or media lane. PTS gaps across recovery are filled with silence; separate
recovery metadata is not recorded. Session stop or terminal disconnect
invalidates an in-progress capture (`STREAM_CHANGED`). The device
stores only in private, non-backed-up `no_backup/audio-capture`. Partial and
completed files are deleted on cancel/failure, after transfer, on next capture,
after 120 seconds, and at next process start. A failed purge blocks subsequent
starts until an authorized delete succeeds. The shell/privileged `DUMP`
receiver additionally requires a matching one-use, 10-second app-private
`run-as` ticket. Release has no receiver or implementation.

## Validation

```powershell
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" tools\private-audio-test.py
& "$env:LOCALAPPDATA\Copilot\Toolchains\python-3.13.9-arm64\python.exe" tools\private-video-test.py
$env:JAVA_HOME = "$env:LOCALAPPDATA\Copilot\Toolchains\jdk-21.0.13-x64"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
.\gradlew.bat :app:testDebugUnitTest --tests "dev.redrain.cast.capture.*" :app:assembleDebug
```

JVM tests cover opt-in, fencing, PCM samples, WAV headers, gaps, cleanup and
socket ingress. Python tests validate private routing and binary WAV publication.
These host tests do not establish real-device playback or overhead.
