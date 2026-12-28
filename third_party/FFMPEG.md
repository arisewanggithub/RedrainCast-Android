# FFmpeg PCM resampler

The receiver's `screencopy_resampler` JNI library statically links FFmpeg 7.1.3
`libswresample` and `libavutil` from the published
`dev.redraincast.native:ffmpeg-pcm-android:7.1.3-r5@aar` Prefab package. The
complete AAR is SHA-256 pinned at
`ffmpeg-pcm-android-7.1.3-r5.sha256` and verified by Gradle before native
configuration. Its standard Prefab modules provide all three Android ABIs.
CMake uses `find_package(redrain_ffmpeg CONFIG REQUIRED)` and links
`redrain_ffmpeg::swresample`, whose package metadata declares its `avutil` and
system-library dependencies.

Application builds use the prebuilt package; they do not compile or instrument
FFmpeg locally and do not fall back to another package or source build. The
app's JNI wrapper and bundled Opus are still built locally. The standard
application build requires the installed Android SDK/NDK, CMake, and Python 3
for the pinned-package verifier; Bash and GNU make are not required for FFmpeg.
See the repository [build instructions](../README.md#build-and-tests).

The unmodified upstream source archive is retained as `ffmpeg-7.1.3.tar.xz`,
from <https://ffmpeg.org/releases/ffmpeg-7.1.3.tar.xz>, with its SHA-256 in
`ffmpeg-7.1.3.sha256`. Source/configuration and producer receipt details for
the package are checked by `tools/verify-native-candidate.py`. The published
r5 receipt identifies the producer commit, configuration and toolchain inputs.
Do not treat the verifier as evidence of a consumer application relink.

## Linux JVM tests

The Linux validation and release-validation jobs run
`bash tools/build-host-resampler.sh` before JVM tests. This verifies the bundled
FFmpeg source checksum, builds only host `libswresample`/`libavutil`, and links the
current JNI wrapper into `build/host-resampler/libscreencopy_resampler.so`.
The jobs set `REDRAIN_HOST_JNI_DIRECTORY`; Gradle passes that directory explicitly
at the front of `java.library.path` in each forked `Test` JVM, preserving existing
search entries. An explicitly configured missing library fails the build; unset
local environments remain unchanged. The real
native filter-tail isolation test runs without substituting a fake or skipping it.
The host build requires Bash, GCC/G++, GNU make, tar/xz, coreutils, and the Linux
JNI headers in the configured `JAVA_HOME`; these are present on the hosted Linux
runner. Configure runs without ambient credentials.

This is Linux host-test preparation only, not a Windows native-load workaround,
Android ABI build, package publication, device validation, or provenance claim
for the pinned r5 Android package. Application dependency and package-verification
rules remain unchanged.

## Explicit native-package maintenance

FFmpeg source builds and package production are maintenance operations, not
part of the application build. A package update must preserve its exact source,
configuration, per-ABI archive/header hashes, licensing notices and producer
build/link receipts; review and verify the actual released AAR before changing
the app's dependency or checksum. Private package verification and consumption
instructions are in [the native package guide](../tools/native-candidate-README.md).

## Integration contract

`PcmResampler` is public for injectable playback factories;
`FfmpegPcmResampler(rate, channels)` is internal and has no identity fallback.
Input and output are interleaved signed 16-bit PCM at the same sample rate and
channel count. Supported rates are 8000..96000 Hz, mono or stereo. Wire format
remains 48000 Hz mono/stereo. Offset and count are **frames**, not shorts.

Each conversion admits at most `floor(rate * 120 / 1000)` input frames.
SWR may keep source frames past the end of a compensation interval. Before
consuming input, JNI caps existing source delay at 120 ms and input plus
retained source at the input maximum plus 256 frames, the source mapping
budget. JNI scratch and managed converted PCM use the same output bound:
`ceil((source budget + 21) * 50 / 49)`, covering SWR's 1:1 estimate guards and
maximum compensation. Excess history or an estimate outside this bound fails
before consuming input, rather than truncating or flushing PCM. Positive
compensation adds output frames; negative compensation removes them.
Distance must be positive, and `abs(delta) * 50 <= distance`
(maximum 2%), except exactly `(0, 0)` cancels compensation without resetting
filter history. The normal distance is `rate * 4`, four seconds.

`SWR_FLAG_RESAMPLE` keeps the filter active even at 1:1, so compensation does
not reinitialize filter history. `delayFrames` uses `swr_get_delay(rate)` in
the source-rate domain, including filter lookahead. The caller maps output
against accepted source spans/PTS and accounts for that delay; JNI does not
rewrite source timestamps or capability negotiation. Zero input returns an
empty array without flushing. There is no idle flush/reset. Create one instance
per native audio epoch and close it on retirement. Close is idempotent and
discards buffered filter history, not a drain. Kotlin synchronizes calls; a
native guarded ID registry also prevents stale pointers and use-after-free.
Invalid arguments, capacity errors, FFmpeg errors, closed sessions and
allocation failures surface as Java exceptions.

The current JNI API exposes create, convert, compensation, delay and destroy
operations. It does not expose per-output FIR support records or the
`enableSupportNative` / `convertWithSupportNative` methods. No source-support,
codec/restart or playback-presentation qualification should be inferred from
this resampler interface alone.

## Licensing and application relinking

The upstream notices and LGPL text are preserved in
`licenses\ffmpeg\LICENSE.md` and `licenses\ffmpeg\COPYING.LGPLv2.1`.
Application notice assets are under `app\src\main\assets\licenses`; do not
remove applicable attribution or license text. The FFmpeg source archive
retains its upstream file notices.

For each binary distribution, meet the applicable LGPL terms, including
prominent FFmpeg attribution and access to the corresponding source/build
materials or another compliant source-distribution mechanism. Retain the exact
released AAR and checksum, its matching static archives, public/generated
headers and configuration, and the package's actual provenance/receipt files.
For application relinking, also provide the matching unstripped
`CMakeFiles\screencopy_resampler.dir\resampler_jni.cpp.o` for each ABI, the
consumer link command and toolchain details, and the instructions/materials
needed to replace the LGPL libraries and relink the `.so`. The Ninja command
(`ninja -t commands screencopy_resampler`) is available in the corresponding
`.cxx` ABI build directory. Keep these records tied to the exact AAR and app
build; a successful package check or build alone does not provide them.

The app packages license/attribution assets, but does not automatically publish
a source offer or distribute release relink objects. Those are distribution
requirements, not consequences of building the library. Review LGPL sections
4–6 and the final distribution package.
