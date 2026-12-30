# SCPY Android v4 contract

Authority: the joint Android/Windows V4 revision-2 normal-recovery contract.
This is the approved wire decision, not verified implementation or runtime
interoperability. Earlier Android-only source reviews described a proposal;
they do not establish bilateral, native, build or device behavior. Windows
routing/bootstrap prerequisites and its stopped validation remain external.
Windows must also change its existing same-lane audio-generation advance and
transport-pressure generation increment behavior to the new-audio-lane rules
below; agreement on the wire decision does not establish existing compatibility.
The sibling checkout is not modified by the Android build or protocol probe.

## Mandatory v4

Android normal casts use mandatory SCPY v4 without v3 negotiation or fallback.
Discovery advertises and accepts version 4. Control HELLO offers only `[4]`;
media connections carry the same v4 framing and a lane incarnation.
The multicast discovery design and Android implementation are documented
separately in [Multicast receiver discovery design](MULTICAST_DISCOVERY.md).
Device-level ingress attribution, shared-port delivery and source binding still
require validation.
Both control HELLO offer and acknowledgement require the JSON integer
`audioRecoveryCommitRevision:2`, including video-only sessions. Missing,
Boolean, string, floating-point, exponent or other revisions are VERSION
errors, never a fallback.
Independent presentation is the default. V4 peers may negotiate
[optional audio-led presentation](#optional-audio-led-presentation) without
changing track startup, recovery, or output proof. Cross-platform and device
interoperability have not been established.
The Android sender retains ordinary generic AAC/Opus selection. A higher CONFIG
count, incarnation or generation is not a source-mapping requirement or a reason
to permanently silence compressed audio. RAW retains its existing packet cutoff
and timestamp-based completion. Saved codec choices are never silently changed
to RAW, and there is no automatic codec fallback.

### Optional audio-led presentation

V4 peers with independent video-clock support can offer and acknowledge
`audioLedPresentationVersion:1` in control HELLO. A peer that can prove shared
monotonic PCM and video timing can select
`videoClock:{"version":1,"mode":"audio-led","sourceTiming":"android-projection-monotonic-pcm"}`.
Other dual-track casts select `independent`; single-track casts omit the
selection. An unsupported explicit selection is rejected.

Each qualified audio `STREAM_CONFIG` (RAW or coded) must set
`sourceClockQualified:true`. Negotiation alone does not qualify a source
generation; omit the flag when evidence is unavailable. RAW packet PTS
identifies its first PCM frame directly, so RAW omits both
`sourcePcmOriginUs` and `sourcePrimingFrames`.

The Android MediaProjection sender does not offer these **qualified** capabilities,
and by default it sends independent timing for RAW, AAC and Opus. `AudioRecord.getTimestamp()`
does not identify the first source frame of a `read()` or expose a dropped-frame
counter. In AOSP, [RecordTrack timestamps][record-track-timestamps] translate
capture timing to the track's released-frame count, while the
[RecordThread resampler can discard unread frames upstream][record-thread-overrun].
The [JNI buffer size][record-buffer-size] is the track's `frameCount()`, not
a bound on that upstream queue. A scheduling or timestamp watchdog could flag
some stalls, but passing one cannot prove continuity. An ordinary timestamp is
not clock attestation.

Android's public [playback-capture guide][android-playback-capture] routes
other-app playback through this `AudioRecord` path. AAudio's capture policy
controls whether an output stream can be captured; its xrun counter measures
its own stream, not losses upstream of MediaProjection's playback mix.
Changing encoders cannot establish that missing provenance. A narrower
candidate is an app-owned source that supplies timestamped PCM blocks and
discontinuities before the platform mixer, together with video timestamps in
the same timebase. This is not a substitute for general screen casting and is
not implemented here.

Compressed playback has a separate V4 HELLO capability,
`compressedAudioLedPresentationVersion:1`, and uses
`sourceTiming:"android-projection-monotonic-coded-pcm"`. It does not use the
RAW capability as a proxy. In addition to `sourceClockQualified:true`, a
qualified coded CONFIG carries
`sourcePcmOriginUs` as a decimal string for the native capture frame-zero
origin. Transport recovery preserves the source epoch; restarting capture or
losing continuity requires new evidence. The audio PTS is
the timestamp of decoded frame zero for that AU, **including** the codec
priming offset. In microseconds it is
`sourcePcmOriginUs + floor((auStartOrdinal - primingFrames) * 1_000_000 / sampleRate)`,
where `auStartOrdinal` is the cumulative decoded frame count before the AU
from encoder start, and `primingFrames` is AAC `sourcePrimingFrames` or OpusHead
pre-skip. Apply mathematical floor to the signed offset, not truncation toward
zero: at 48 kHz, ordinal 2048 with 2112 priming frames starts at
`sourcePcmOriginUs - 1334`, not `sourcePcmOriginUs - 1333`.

* Opus qualification is for the ordinary TCP stream from
  `c2.android.opus.encoder` with empty `codecOptions`: AOSP uses cumulative
  processed-sample **end** timestamps and obtains the lookahead in OpusHead
  from `OPUS_GET_LOOKAHEAD`. The sender validates the timestamp and packet
  duration against submitted capture frames before normalizing it. The native
  receiver decodes without implicit pre-skip and checks the actual frame
  count against packet duration.
* AAC qualification requires an explicit positive `KEY_ENCODER_DELAY` in
  encoder output metadata, transmitted as `sourcePrimingFrames`, and validates
  that the encoder AU timestamp represents the input start ordinal. The
  receiver only uses that mapping when decoder outputs match submitted AU PTS
  and the AAC-LC frame count. In particular AOSP C2SoftAacEnc reads FDK
  encoder info but does not export its delay in the examined implementation;
  ASC, packet cadence, and frame size cannot substitute for this evidence.
  Encoders that omit delay or that do not match this timing remain independent.

The receiver removes only coded samples before the attested origin, including
on a replacement lane that starts within priming, and applies its existing
decoder warmup separately on midstream recovery. A new lane must establish its
own decoder output evidence and native AudioTrack timestamp. Without source
attestation, playback remains independent. If attested AAC or Opus output
does not match the declared timing or is not contiguous within the lane, the receiver fails the audio lane
before submitting that PCM or using it as recovery proof. A sender losing
qualification midstream retires that source generation and returns to
ordinary timing. The profile does not apply to RTP; the Android
production wire accepts only custom TCP media.

[record-track-timestamps]: https://android.googlesource.com/platform/frameworks/av/+/refs/tags/android-15.0.0_r1/services/audioflinger/Tracks.cpp#3022
[android-playback-capture]: https://developer.android.com/media/platform/av-capture#capture-audio
[record-thread-overrun]: https://android.googlesource.com/platform/frameworks/av/+/refs/tags/android-15.0.0_r1/services/audioflinger/Threads.cpp#9502
[record-buffer-size]: https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r1/core/jni/android_media_AudioRecord.cpp#480

The receiver uses only qualified native AudioTrack timestamp frames mapped to
the actual submitted PCM spans before pruning. An observation keeps the native
timestamp, expires after 100 ms and is not refreshed by padding, interpolation
or diagnostic reads. The current lane owners fence publication and admission.
Only held decoded pictures are scheduled by this clock. Startup and protected
recovery keys do not wait for audio. When source position is unavailable, stale
or more than 50 ms from the independent video position, video uses its existing
anchor without declaring sync. Negotiated video is submitted to the Surface
only when due; independent casts retain their existing scheduling. Track
recovery, signaling, queue limits and deadlines are unchanged.

#### Opt-in estimated audio-led sync on Android

In the sender's Video settings, check **Sync video to audio** (off by default;
applies to the next cast). This setting is available in ordinary debug and
release builds. For A/V playback capture, capable peers exchange
`estimatedAudioLedPresentationVersion:2` and select
`mode:"audio-led", sourceTiming:"android-projection-estimated-pcm"` for RAW,
Opus or AAC. Unchecked and single-track casts remain independent. A checked
dual-track cast fails explicitly if the receiver lacks this revision or the
source is not playback capture. Receivers using the virtual or hybrid audio
experiment do not negotiate this profile. It never sends `sourceClockQualified`.

The sender uses its existing initial `AudioRecord` origin (or monotonic start
time if unavailable) and advances PCM input PTS by read frame count. There is
no sender timestamp watchdog or packet heartbeat in this profile. Unchecked
capture timing can drift and cannot detect frames dropped invisibly upstream
of `AudioRecord`.

RAW uses the existing first-PCM-frame PTS. Opus checks the encoder's start- or
end-of-packet PTS cadence against the submitted frames and uses OpusHead pre-skip.
AAC with a compatible start-of-AU PTS and positive reported delay uses that
delay. When AAC reports no delay, alignment uses the observed first AU time and
validated cadence, with **unknown priming** and possibly a residual offset.
It never assumes a fixed AAC delay. Coded configurations use
`estimatedSourcePcmOriginUs` when this mapping is available. If the sender later
cannot map an AU (including one whose duration exceeds submitted PCM even though
its timestamp is on cadence), it uses a fresh audio configuration without the
estimated origin before sending subsequent AUs at ordinary encoder PTS. Audio
continues after the usual decoder recovery; video waits without sync authority.
A receiver-side decoded frame count/PTS mismatch also prevents audio-led presentation.
For AAC with reported priming, the sender compares the end of each queued AU
with the freshness cutoff on the capture frame timeline, including on lane
replacement. COMMIT still identifies the selected AU by its exact wire PTS.

The receiver interpolates its existing native played-PCM mapping for RAW,
Opus and AAC with reported priming, 80 ms behind local monotonic time. The
same bounds described for the Windows profile below apply: only fresh
native observations in the same contiguous mapped region can bracket that
position, and the receiver never extrapolates beyond a confirmed observation.
The approximately 40 ms cadence observed on Android informed the delay; it is
not a setting or a capture-loss correction. AAC with unknown priming keeps the
prior approximate stepped estimate rather than interpolating a guessed
priming offset. Ordinary video waits when the applicable mapping or a
fresh native output timestamp is unavailable,
and follows usable audio regardless of its skew from the independent video
clock. Only the first picture and protected recovery pictures may bypass
audio timing to prove startup or recovery. Audio continues while video waits;
early video keeps one held picture and at most one parked successor, using
bounded codec backpressure rather than skipping future pictures. Catch-up
can replace a late picture only with another already due on the audio clock.
If the video queue fills during a manual audio hold, its lane uses the existing
bounded admission wait without dropping the pending AU. If the wait expires
while still held, the cast ends with a visible congestion error rather
than cycling recovery pictures. Other queue failures keep their normal recovery;
after a rejected video AU, in-flight dependents stay out of the old manual-sync
decoder until a fresh configuration and recovery key.
Recovery must establish fresh decoder and output evidence. The strict profile
retains its own 50 ms independent-fallback safeguard.

Before casting, enable **Show playback statistics on receiver (next cast)** in
sender settings. The receiver's **Video clock** row shows **Following audio**
when the latest admitted video used fresh played-audio timing,
**Waiting for audio** when selected but not in use, **Audio timing unavailable —
video paused** when an audio configuration cannot provide a mapping, **Audio lost — video paused**
for terminal audio failure, or **Independent** when not selected. For transitions without the panel, filter receiver logcat
on `ScreenCopyReceiver`: `VIDEO_PRESENTATION_SELECTED` reports selection,
`AUDIO_PRESENTATION_MAPPING` reports the mapping (including unknown AAC
priming), and rate-limited `VIDEO_PRESENTATION_BASIS profile=estimated` events
report `basis=AUDIO` on actual video admission or `basis=WAIT_AUDIO` when ordinary video is held.
Neither the panel nor these logs measure physical display/speaker alignment.

#### Windows estimated audio-led sync v1 (Android receiver)

With the existing V4 recovery revision 2, audio COMMIT revision 2 and video
clock revision 1, the Android receiver acknowledges the exact integer offer
`windowsEstimatedAudioLedPresentationVersion:1`. This is separate from the
Android estimated capability. An eligible Windows WGC and WASAPI
Process_Loopback sender explicitly selects `videoClock` version 1,
`mode:"audio-led"`, `sourceTiming:"windows-wgc-process-loopback-estimated-pcm-v1"`,
with both tracks, empty `video.codecOptions` and `audio.source:"output"` on the ordinary TCP transport.
Unsupported selection is rejected, not retried as independent playback.

Two additional codec/color combinations use this same timing/audio profile.
They require exact names in the HELLO `optionalFeatures:{"version":1,"supported":[...]}`
intersection and in SESSION_ACCEPT, without requiring telemetry or diagnostics:
`videoClock.windows.av1.sdr.v1` for AV1 Profile 0 8-bit 4:2:0 SDR, and
`videoClock.windows.hevc.hdr10.v1` for HEVC Main10 native HDR10. Selection is
inferred from `video.codec` and the existing exact `videoColor` object, not a new
clock selection member. The receiver acknowledges only the selected combination
at session acceptance. H.264 and HEVC SDR (including sender-tone-mapped SDR)
retain their base Windows-v1 behavior and require neither additional ID.

AV1 advertisement requires an installed Main8 video decoder. CONFIG is checked
for one bounded low-overhead sequence header, 8-bit SDR color and compatible
raster; ordinary pictures must retain that sequence, contain a complete displayed
frame and carry truthful random-access flags. The decoder is configured for Main8,
and output must report SDR before use. Actual raster/rate decoder support is
checked at CONFIG; unsupported formats fail explicitly without codec fallback.
HDR advertisement additionally requires HDR-v1 negotiation, a hardware HDR10
decoder, the attached display/mode's effective HDR10 support, and a live native
HDR surface route. The existing Main10 SPS/SEI, exact color acknowledgement,
BT2020/PQ/limited decoder-output validation and unrotated direct SurfaceView
path remain authoritative. This Windows combination never uses receiver-side
HDR-to-SDR mapping or silently downgrades; output loss fences rendering.
Both combinations retain decoded-key plus frame-rendered startup/recovery proof
and ordinary audio-led admission. JVM/source validation is not physical HDR,
scanout, live sender interoperability or device decoder evidence.

Audio is 48 kHz stereo. RAW uses each packet's first-frame QPC PTS and carries
no coded origin or priming metadata. Captured silent samples still belong to
that packet's source span; receiver padding does not. AAC-LC (1024 frames per
AU) and Opus (960 frames per AU) require canonical positive decimal string
`estimatedSourcePcmOriginUs`, within `1..floor(Int64.MaxValue / 48000)` and
consistent with the usable timestamp range. AAC requires known integer
`sourcePrimingFrames` in `1..8192`. Opus omits that field and requires canonical
OpusHead with matching pre-skip `0..9600`, `codecDelayNs` equal to the floor of
pre-skip in nanoseconds, and `seekPrerollNs:80000000`. Coded CONFIG must use
`audioRecovery:"deferred-v1"`, omitting `recoveryPtsUs`. Invalid mapping is
rejected before READY. No strict or retired timing fields are allowed.

Coded AU PTS is the origin plus the signed floor of `(encoder ordinal -
priming) * 1000000 / 48000`. The sender uses **unshifted** capture-end time
for recovery freshness; COMMIT identifies the first selected AU by its exact
**wire** PTS. An off-grid marker or incorrect bootstrap flag on the current
attempt fails audio with track-local `AUDIO_FAILED`. Replacement CONFIG replays
immutable audio source metadata; audio source or codec restart requires a new
cast. The receiver verifies
decoded PTS, sample count and continuity, distinguishes encoder AU0 from
midstream bootstrap, and removes one AAC AU or four Opus AUs of midstream
warmup separately from origin-relative priming. READY or COMMIT alone does
not confer played-source authority or prove the sender's capture cutoff.

READY write claim, packet enqueue and COMPLETE write claim enforce both the exact attempt's
deadline and the original recovery deadline. Their deadline sample and short
in-memory admission or claim are serialized with lane expiry; the claim does not
hold the lane lock over the socket write. A matching successful COMPLETE already
published before expiry arbitration wins only if written before both deadlines;
an older completion cannot clear a newer recovery deadline. A COMMIT arriving
after only its attempt deadline retires that attempt without disabling audio
while the original aggregate still allows a retry.

Ordinary video requires a fresh native played-audio observation from the current
lane at final admission. In this Windows-selected opt-in profile, the receiver
interpolates the source position at **80 ms behind local monotonic time**, only
between two accepted raw native-timestamp/mapped-source anchors in the same
continuous source region. Two approximately 40 ms native authority advances
provide one advance of jitter room; the delay is an internal presentation bound,
not a sender setting, native authority, or a claim of physical synchronization.
Each bracket is at most 80 ms in native time and source time; gross rate changes
outside 1/2..2 source-time/native-time reset history instead of becoming a new
slope. Native freshness remains 100 ms. History is capped at 160 ms and 64 raw
anchors; losing a required bracket to either bound pauses video, never falls
back to the raw ceiling. Repeated anchors do not renew freshness. Interpolation
never continues past the latest confirmed anchor or submits above its PTS.
Padding, missing source mapping, source discontinuity, invalidation and audio
replacement/recovery fence history, even when a native timestamp skips across
the gap. Region continuity uses the existing input-mapping tolerance of strictly
less than one microsecond for integer-microsecond wire PTS quantization; mapped
source positions themselves are not normalized or advanced by that tolerance.
A new continuous bracket is required before ordinary video resumes.

The existing worker rechecks this local policy at actual release; no future
Surface submission bypasses it, and no new polling loop, timer or scheduler is
introduced. It retains one held decoded picture and at most one parked successor,
the existing bounded codec backpressure, encoded queue byte/count/span limits
and 250 ms bounded pressure admission/error behavior. Under overload, only
already-due pictures can replace a held picture using the existing bounded
catch-up pass. This adds an intentional 80 ms video presentation delay when
brackets are available; scheduling/decoder backlog is not a new delay guarantee.
Strict and independent modes retain their prior behavior, and sync remains
off by default. This is receiver-local policy:
no wire fields, capability versions, selected profiles or proof contracts change.

Same-clock samples bracket the admission CAS, which
orders admission against retirement and publication. A stale post-CAS sample
or expired bracket conservatively rejects admission; freshness is not guaranteed at the later
output call. There is no independent fallback or clock extrapolation
over unmapped output. Lane retirement revokes authority; protected video
startup/recovery pictures and their proof remain independent. This receiver
compatibility does not attest capture completeness, physical synchronization,
or Windows hardware interoperability.

### Ordinary compressed-audio recovery revision 2

Every AAC/Opus CONFIG, including initial startup and an unsuccessful first attach
followed by retry, uses `audioRecovery:"deferred-v1"` and omits `recoveryPtsUs`.
The mode is an ordinary admission/bootstrap barrier, not qualified origin proof.
Codec equality within a source generation excludes exactly `incarnation`,
`recoveryPtsUs`, and `audioRecovery`; codec configuration fields remain immutable.
Raw audio and video retain their existing media behavior.

Deferred READY has exactly `ok:true`, positive integer `incarnation`, and a
newly generated CSPRNG 128-bit `readyNonce`,
encoded as exactly 32 lowercase hexadecimal characters. The receiver registers
it before queuing READY. The mandatory `AUDIO_RECOVERY_COMMIT` wire type is 16:
CONTROL socket, negotiated session, track 2, current generation,
flags zero and PTS -1. Its JSON has exactly `incarnation` (positive signed-int32
integer), `readyNonce`, and `recoveryPtsUs` (canonical nonnegative int64 decimal
string), plus `bootstrap` (`"initial"` or `"midstream"`). Duplicate/unknown fields
and coercions are errors. COMMIT follows successful READY; the sender completes
its actual control write before initiating the first audio AU write. Independent
sockets have no receive-order guarantee: the receiver retains early media in its
bounded attempt-owned queue and does not decode until matching COMMIT applies.
A matching COMMIT
which races local READY-write completion reserves one attempt-owned transaction
and returns immediately to the control reader. Its continuation is registered
outside state locks; actual successful READY settlement releases only the exact
current owner after nonce/marker and original deadline revalidation. Neither the
control reader nor writer waits on the future. Failure, deadline, retirement and
replacement invalidate it. Sender READY received during CONFIG writing is
retained but cannot release media until that actual write succeeds.
After strict COMMIT parsing, a control frame for a retired audio incarnation is
ignored rather than ending surviving tracks. As with track-local ERROR, identities
strictly below the incarnation high-water mark are stale, including skipped
historical numbers; future incarnation or generation identities are errors.
For the latest issued deferred READY, generation and nonce must still match, even
after retirement. An equal-incarnation COMMIT without an issued READY is an error.

`recoveryPtsUs` is the first SELECTED encoded AU's PTS, including codec warmup.
The first admitted packet must match it. It is a correlation/echo marker, never a
captured PCM origin, exact decoded-source position or PCM trimming floor.
`bootstrap:"initial"` means the selected AU is the actual first emitted AU of
that encoder epoch; otherwise it is `"midstream"`. The sender carries that actual
first-AU flag through selection rather than inferring it from PTS, generation,
incarnation or CONFIG count. Unknown encoder-start identity fails explicitly with
track-local AUDIO_FAILED; absent metadata is not known midstream. Capture may
progress before READY, including on the first incarnation. A transport retry may
still retain the encoder's first AU.

A fresh decoder uses valid codec configuration. Apply initial OpusHead pre-skip
once only when the actual encoder-start AU is selected; midstream reconstruction
does not repeat initial pre-skip. The bundled Opus decoder does not implicitly
apply it. Retain bounded genuine codec warmup (Opus seek preroll; AAC-LC's
codec-specific frame/configuration), not fabricated Opus delay for AAC.
Normal recovery tolerates a brief discontinuity. Frequent restarts remain bugs.

After a positive actual current-owner decoded-PCM output write, the receiver
publishes ordinary control STATUS with exactly `state:"stream-recovery-complete"`,
`message:"Independent track recovery"`, `track:2`, current integer `generation`
and `incarnation`, `audioPtsUs` echoing the committed marker, and the same
`readyNonce`. Outer STATUS uses session identity, track/generation zero, PTS -1
and flags zero. Decoded digital silence counts; generated padding/underrun alone
does not. COMPLETE is lifecycle progress, not exact source/native/acoustic proof.
The sender also requires a successfully written fresh current-attempt AU.
A racing COMPLETE remains pending until the actual write succeeds; failed or
retired writes cannot activate the attempt. No decoded PCM/encoder interval
association or waveform amplitude detector is required.

Audio CONFIG is allowed once per incarnation, even before READY. Transport-only
resume retires/joins the old owner and socket, fences/discards stale work, and
uses a new greater incarnation with the SAME generation and identical canonical
configuration. A supported same-format new encoder epoch uses both a higher
generation and a new audio incarnation after cleanup. Actual encoder restart
resets EncodedOutput before CSD, so identical CSD does not suppress the new
generation. Codec/rate/channel changes still require a new session. Only video
may advance generation on the same ready/active lane.

Revision 1 or missing revisions fail HELLO: peers cannot silently disagree about
initial COMMIT, control routing, bootstrap or audio lane replacement. The retired
prepared-origin capability/profile/envelope and distinct PLAYED claim are absent.

Audio maintains its own first-unresolved monotonic ten-second aggregate across
phase changes, generations, detached lanes and retries. A successful native
output write alone cannot clear receiver recovery: its current STATUS must also
be successfully written. Sender completion must match actually successful
current-attempt media writes; an in-flight write's completion remains pending.
Expiration permanently disables audio for the session with TIMEOUT, without
blocking healthy video/control or extending the aggregate using peer clocks.
This also applies when compressed-audio construction finishes at the deadline
before periodic maintenance runs: discard the uninstalled native owner and send
the same track-scoped error, not a session-fatal protocol error. A late constructor
for a retired lane may clean up only its own attempt, never disable its replacement.

Permanent audio failure uses **C-010940 / AERR-P1** control ERROR header:
type 11, negotiated session, track/generation zero, PTS -1 and flags zero.
Its exact six JSON fields are `code` (`AUDIO_FAILED` or `TIMEOUT`), `message`
(1..2048 valid Unicode scalar values), `fatal:false`, `track:2`,
`generation` (canonical integer 1..2147483647), and `incarnation` (canonical
integer 1..2147483647). Negative zero, exponent/decimal tokens, strings,
Booleans, duplicates and unknown fields are rejected. Sender emits only after
validating READY for the exact incarnation and generation; receiver emits only
after accepting valid CONFIG. Before that positive identity exists, audio
is latched unavailable and closed without inventing an ERROR identity.
Receiving a positive generation requires the current or concretely issued
pending CONFIG pair. Strictly older identities are
ignored; impossible future identities are protocol errors. A matching repeated
terminal is idempotent.

The terminal latch fences the latest audio attempt and all delayed
HELLO/CONFIG/READY/native/write/proof results. Future audio HELLO is rejected
with the latched AUDIO_FAILED/TIMEOUT; sender treats either as permanent.
Only one local terminal ERROR may be published, off playback locks, and no
peer ERROR is echoed. Before acknowledged media identity there is no guessed
incarnation-zero ERROR. Already-started frames retain their original write
deadline: terminalization cannot retract bytes, deliberately truncate them or
hold a state gate during I/O. Post-write state/proof is revalidated. Cross-socket
retry can make an ERROR stale; permanent lane rejection plus each peer's
original aggregate deadline gives bounded convergence, not simultaneous notice.

Audio and video recovery remain independent. If
recovery requested on an active V4 video lane remains unresolved for its
original monotonic ten-second aggregate, the receiver ends the whole session
with fatal TIMEOUT, including healthy audio. Retries, source changes and vacant
or replacement lanes do not reset this budget. Only a timely matching,
successfully written video COMPLETE clears it; an initial video construction
retry does not start this terminal budget. Fatal retirement uses the existing
terminal protocol and native-cleanup quarantine.
AudioTrack stays at nominal rate
(speed/pitch 1); FFmpeg libswresample performs bounded drift compensation using
standard `swr_set_compensation`, `swr_convert`, and `swr_get_delay`.
Android consumes the checksum-pinned standard FFmpeg 7.1.3-r5 package, using
its actual ABI/file maps, Prefab interface, source/license materials and keyed
producer receipts. Producer NDK 27.2 and consumer NDK 30 remain
distinct; package acceptance does not prove native loading or playback.
`SWR_FLAG_RESAMPLE` remains enabled, including nominal 48 kHz conversion.
The retained timeline accounts for released admitted INPUT frames as
`acceptedInput - delayAtInputRate - alreadyMappedInput`, then proportionally
distributes those input sourceUnits over actual converted OUTPUT frames.
Output-frame counts do not substitute for unchanged input-frame counts under
compensation. Partial native writes consume proportional sourceUnits; generated
silence does not advance source progress. This is ordinary delay/clock accounting,
not exact filter-support or captured-source provenance.

The resampler retains its synchronized Kotlin lifetime and JNI handle registry/
per-session mutexes. Cleanup settles the old owner before reconstruction; failed
cleanup remains quarantined. These locks protect native lifetime, not diagnostic
qualification. Diagnostics must not add playback-path blocking locks.

The standard three-ABI native candidate contract keeps truthful source/config/
tool/helper receipts, complete hashes, ELF identity and whole-archive/no-undefined
16 KiB link checks. It removes custom SWR support headers/symbols, not ordinary
package integrity or LGPL corresponding-source/relink obligations. Candidate
verification is not publication, device playback or interoperability evidence.

V4 retains the 40-byte header, existing message types plus type 16, limits, and header
generation field. Generation identifies encoder/source configuration, not the
socket lifetime. A lane has a positive signed-int32 `incarnation`, scoped by
accepted session, track and `mediaToken`; a replacement must use an incarnation
strictly greater than the scope's previous high-water mark. Exhaustion at
signed-int32 maximum fails rather than wrapping. Media HELLO adds JSON
`incarnation` alongside its role, channel and token. Its HELLO acknowledgement
echoes channel and incarnation on the same session. Each lane STREAM_CONFIG and control
STREAM_READY includes that incarnation in its JSON payload, while track and
encoder/source generation remain in the header. READY must match the pending
configuration's session, track, generation and lane incarnation. Socket
replacement must not itself be treated as an encoder-generation change.
Malformed, missing, non-integer, zero, negative and out-of-range incarnation
values are errors. Implementations must reject mismatched or retired identities
before admitting a lane or accepting configuration/readiness. The v4 codec
rejects non-v4 headers.
`fixtures/v4-lane.json` and `fixtures/v4-ready.hex` illustrate a lane with
incarnation 2 and generation 7.

A ready/active video lane may accept a strictly higher source generation without
another HELLO or incarnation change. Duplicate/current, regressing, and
construction-in-flight CONFIGs remain errors. Replacement sockets may replay an
unchanged source configuration at the same generation; a changed configuration
requires a higher generation. Audio CONFIG replacement still requires a new lane.
Sender recovery diagnostics are local; replacement CONFIG does not add recovery
origin or cause fields to the source configuration.
Receiver playback statistics retain a receiver-requested audio recovery for its
first subsequently admitted replacement, even when failed connection attempts
skip incarnation numbers; a later replacement without a new receiver request clears it.
Video generation advancement fences the old worker, callbacks, READY and proofs
before bounded native retirement outside lane bookkeeping locks. New construction
requires successful old-owner cleanup; timeout/failure must not release a
quarantined slot or claim readiness. Each generation has fresh readiness/proof
state, but advancing an unresolved video recovery retains its existing deadline.
Decoded and presented video proof remains pending in READY until the matching
COMPLETE is actually written before its deadline; pending proof can still expire.
For this deadline, Android samples its monotonic clock immediately after the
successful ordered writer operation returns and atomically publishes the exact
attempt's completion before taking the lane lock. Expiry and publication race
at that atomic boundary; a stale or failed write cannot clear recovery. This is
an application-observed completion time, not a kernel or peer-receipt timestamp:
writer scheduling can delay observation after bytes have been sent.
Initial video READY expiry uses the same publication boundary, without turning
unsuccessful initial attempts into fatal ACTIVE-recovery timeouts.
When recovery requested on an ACTIVE video lane reaches its original deadline,
the session ends with fatal TIMEOUT even if the peer keeps its socket open.
Until that terminal outcome, the sibling audio lane, worker, generation and
output clock remain independent of video recovery.
Initial RAW audio likewise remains pending until its legacy COMPLETE is written
before the READY deadline; a write at or after that deadline cannot activate it.
Audio COMPLETE uses the same lock-free application-writer publication and
expiry arbitration, bound to the exact lease, generation, worker and (when
deferred) READY nonce. Delayed lane-lock settlement cannot expire a timely
published write. The original READY and aggregate deadlines still apply;
expiry-first, failed/blocked writes and retired owners cannot activate a lane.
An initial RAW COMPLETE belongs to its configured attempt's recovery epoch.
If the same live worker requests recovery before that write settles,
settlement may confirm initial playback but must not clear the newer REQUEST's
ten-second deadline, including when expiry performs the settlement.
Sender streaming-status checks observe the track's published active phase
without taking its recovery lock, so a full control queue can drain while a
buffered compressed-audio COMMIT is admitted. FIFO ordering, current-owner
validation and release only after the successful COMMIT write are unchanged.
A state failure specifically from AAC decoder creation, configuration or start
retires only that audio lane after successful codec and player-resource cleanup,
and permits another incarnation; it does not imply READY or PCM output.
Unrelated player/output/resampler factory state failures and protocol errors are
not reclassified. Constructor cleanup failures remain fatal, including failures
suppressed on an existing PlaybackException.

For V4 terminal telemetry, `cleanupSucceeded:true` requires every admitted
native attempt in that session to finish cleanup and close its retained owner.
A bounded wait that expires, or cleanup that fails, is not success. Pending
ownership remains fenced until real cleanup settles; failed cleanup stays
quarantined. No new terminal fields are introduced.

Orderly V4 Stop preserves the selected configuration/media write until it finishes
under its original transport deadline, before sending the sender terminal frame.
Cancellation of recovery checks during this drain does not retire the media lane.
Android commits a shared V4 attach/HELLO admission fence with Stop intent, before
capture cleanup or terminal draining. No retry or unstarted HELLO can cross that
fence. A HELLO already selected for writing may still finish and arrive after
Stop; its pending attachment is retired without truncating that frame. Only
socket cancellation owned by this stop is nonfatal: malformed acknowledgements
and genuine deadline/cleanup failures remain failures. Attach ownership joins
use the bounded media cleanup budget, outside playback/publication locks.
On receiver-initiated Stop, native output and lane admission are fenced first,
but authenticated media readers drain and discard until the control terminal
settles. A started frame retains its original ten-second read deadline;
truncated-frame EOF is fatal, while idle media EOF is clean. Draining never
re-admits media, replacement configuration, or native workers.

Android JVM fixtures use `V4Fixtures.hello` for the mandatory recovery/clock
capabilities and an absolute control-reply deadline that heartbeats cannot
extend. `MediaSockets` attaches only accepted tracks and uses a fresh
incarnation/socket for each replacement configuration. Injected control-writer
tests use `v4ControlWriteForTests`, not the historical v3 writer hook.
Frozen `v3.json`, `v3-current-session.json`, and `windows-v3-*.hex` remain
historical inputs: tests assert rejection of their v3 headers, then explicitly
replay their payload/framing-validation cases with v4 headers. This test-only
replay is not protocol fallback or Windows v4 interoperability evidence.

Optional Android [remote diagnostics v2](REMOTE_DIAGNOSTICS.md) uses one locally
enabled, unauthenticated plain LAN collector listener on the sender. Explicit
START arms the next cast. SCPY HELLO negotiates the distinct optional proxy
capability; after normal admission a token-bound fourth connection uses the
receiver's existing cast listener to carry diagnostic records to the sender.
The receiver has no diagnostic listener or diagnostic discovery advertisement.
An armed cast requires validated receiver bootstrap before media; unarmed casts
remain independent. Anyone on the LAN can read bounded metadata or control
captures while enabled: `--lan` is mandatory and there is no authentication.
Neither diagnostic consent nor this capability changes media permissions.

Active-cast **live-summary v1** is a distinct draft13 protocol, not a v2 mode or
an alias for `CAPTURE_ENDED`. Its Android codecs, bounded lifecycle and
live-only listener/UDP code remain experimental and are not activated by the
saved diagnostics checkbox. The app does not request per-cast live opt-in or
start that listener. Android raw-FD binding, exclusive permitted-interface
behavior and cross-network/platform operation remain unvalidated. Local
deterministic fixtures are not shared interoperability evidence; the frozen
parser/ID corpus is not full conformance or a device result. Every v1
final file is `incomplete`, and publication on an unverified filesystem fails
closed. See [collector limits](../tools/LIVE-SUMMARY.md).

An internal collector handoff is available for the already-negotiated receiver
session-telemetry STATUS stream: `TelemetryRegistry.liveReceiver(session, permitted)`
returns a handle fenced to the exact sender owner and the supplied revocable
permission predicate. `latest(afterSequence)` returns at most one defensive
copy of the latest accepted receiver batch, its arrival time, sequence gap
and sender staging-drop count. The first read has an unknown sequence gap.
The existing saved-diagnostics listener also offers this handoff, together
with sender telemetry, via `LIVE_INSPECT`/`LIVE_FETCH`; see
[remote diagnostics](REMOTE_DIAGNOSTICS.md). This is a lossy latest-value
handoff, not a live-summary v1 record stream.
Consumers must recheck `current()` immediately before delivery and close their
transport on revocation. The handoff does not itself grant network access.

The same saved setting also permits `LIVE_RECORD_FETCH`: a separately
negotiated admitted STATUS proxy carries bounded chunks of receiver structured
records and cumulative audio/video summaries alongside sender records. The
collector's `--live-records --lan` mode reports source loss and incomplete
tails; it does not activate the experimental live-summary v1 listener. See
[remote diagnostics](REMOTE_DIAGNOSTICS.md) for limits and plaintext risks.

The Android-only `testIdentity:1` revision is **not** part of the frozen draft13
hash or Windows agreement. It adds owner-issued control-admission identities,
read-only collector `INSPECT`, and conditional ATTACH with the complete expected
identity checked before receiver source reservation and again at commit.
Empty collector ATTACH is rejected. Independent confirmation uses the current
identity displayed in the collection-permission dialog on both intended phones,
not caller-supplied IDs alone. This is correlation on a trusted isolated network,
not peer authentication or a distributed atomic transaction. Production collector
wire authorization remains false. A separate Windows-hosted Android-pair test
entry requires explicit test authorization, two locally confirmed matching
snapshots, one configured sender/interface and bound discovery/TCP; it is not
Windows production activation or physical-device validation.
See the [revised schemas and remaining boundaries](../tools/LIVE-SUMMARY.md#implemented-android-only-identity-profile-testidentity1).

The sender seam defaults to no provider unless that cast explicitly opts in.
It prepares an ordinary HELLO per connection, admits
any socket-bound offer synchronously after acquiring the control writer gate,
and independently rechecks cast viability before writing. A consumed logical
cast probe is never reset by connection replacement. Admission is not proof
of the OS's first-byte timing; subsequent revocation cannot retract in-flight
bytes. No admitted live cast or network interoperability is claimed.

The implemented replacement for automatic incident diagnostics is
[sender-owned session telemetry](PRESSURE_INCIDENTS.md). Compatible Android
endpoints negotiate `sessionTelemetry`; the receiver publishes bounded
metadata over the admitted control connection and the sender retains and,
on pressure or failure, saves the paired report. STATUS payloads are capped
at 8 KiB (8,192 bytes); with the 40-byte SCPY header, one telemetry frame is
at most 8,232 bytes on the wire, excluding TCP framing. There is no receiver
report persistence or automatic post-stop fetch/fallback. An older peer casts
normally without receiver telemetry. This is separate from the consented LAN
diagnostic listener above; neither transport is encrypted or cryptographically
paired.

## Optional uncapped capture FPS

Updated Android control HELLO advertises Boolean `uncappedFps:true`. The
receiver advertises its support even to legacy senders; unknown HELLO members
remain additive. Offered/acknowledged values, when present, must be Boolean.
Senders may request `video.maxFps:0` only after the receiver explicitly
advertises support. Absence or false means an explicit positive cap is required;
do not silently replace Uncapped with a guessed cap. Current older Windows and
Android receivers reject zero and remain compatible with capped requests.

`maxFps` accepts exact integers 0..240 on updated Android: zero is uncapped,
positive values are capture limits, not measured throughput. Uncapped removes
both GPU pacing and the encoder maximum-FPS key; the independent encoder
frame-rate hint remains 60. Preflight still validates size/alignment but does
not test a fictitious zero-FPS rate. Receiver decoder configuration omits an
unknown frame-rate hint for zero, and statistics display Uncapped.
Existing positive-cap wire fixtures and behavior are unchanged.

## Optional native HDR10 video

This additive extension uses root `receiveCapabilities` in discovery
and in receiver HELLO only when sender HELLO offers integer `hdrVideoVersion:1`.
Capabilities have `version:1`, `videoModes`, `nativeHdrAvailable` (Boolean or null)
and Boolean `hdrToSdr`. The supported HDR tuple is exactly
`{"codec":"h265","profile":"main10","dynamicRange":"hdr10","colorPrimaries":"bt2020","transfer":"pq","matrix":"bt2020nc","range":"limited","bitDepth":10}`.
Legacy SDR modes are implicit. Unknown positive capability revisions negotiate
no HDR; malformed known fields, duplicate JSON keys and coerced integer/Boolean
values are rejected. Both `receiveCapabilities` and `videoColor` envelopes are
limited to 2048 original UTF-8 bytes, including whitespace and unknown members,
before revision handling. Discovery retains its 1024-byte total limit.

SESSION_REQUEST root `videoColor` contains `version:1`, that exact tuple and
optional `staticMetadata`. SESSION_ACCEPT echoes the selected color. Every
video STREAM_CONFIG generation repeats the same selected color and metadata;
missing, changed or unsolicited HDR color is an error. Old peers remain SDR,
never an optimistic HDR fallback. Selection is revalidated against current
output availability and exact decoder size/rate support before readiness.

Static metadata uses `masteringPrimaries:[Rx,Ry,Gx,Gy,Bx,By,Wx,Wy]` integers
in 0..50000 with each normalized xy pair satisfying x+y <=50000,
maximum mastering nits in 1..10000, minimum in ten-thousandths of
a nit in 0..min(65535,maximum*10000), and content/frame-average light levels in 0..10000
(zero means unknown). When content light is positive, frame-average light must
not exceed it; unknown content light permits a positive frame-average value.
Invalid light relationships are rejected before ACCEPT and descriptor output,
never clamped. The decoder receives the 25-byte little-endian CTA-861.3
descriptor with ID zero, not raw SEI. The shared wire schema rejects minimum
luminance above 65535 during metadata/color parsing, before ACCEPT. The
descriptor also defensively rejects unrepresentable typed values explicitly,
never clamps or wraps. A bounded HEVC SPS syntax walker verifies Main10 10-bit 4:2:0,
the declared raster and exact raw VUI BT2020/PQ/BT2020nc limited-range values
(9/16/9). Sub-layers, reference sets/pictures and scaling-list traversal are
bounded before walking untrusted values; no reference-picture arrays are
allocated from stream counts. Supplied static SEI is checked against selected metadata.
Only encoded mastering chromaticities may differ by at most one integer 1/50000
unit, accounting for hardware requantization of Media Foundation float primaries;
encoded xy pairs must still be normalized and in range. Mastering luminance and
content/frame-average light levels remain exact. Request/configuration/accept
metadata equality is unchanged; this allowance applies only to encoded SEI.
The genuine NVIDIA synthetic VPS/SPS/SEI regression uses a reconstructed metadata
fixture, not a retained phone capture, and is not proof of real-device HDR playback.
Unannounced VPS/SPS/PPS changes are rejected. Decoder output color is validated
before rendering. This verifies the input signaling, not physical HDR scanout.
The shared canonical schema/metadata fixture is `fixtures/hdr-video.json`.

Android uses a secure SurfaceView and guarded attached-display/current-mode HDR
queries (API30 baseline; per-mode HDR types API34). Display capability does not
prove active HDR scanout or expose the user's hidden disabled-HDR settings.
Hardware decoder capabilities are cached outside the broadcast loop. Android
uses `nativeHdrAvailable` with the advertised decoder tuple to describe the
reported eligible native presentation path, not proof that HDR is currently
being emitted. A missing public active-HDR getter does not disable an otherwise
eligible path. OEM/user HDR switches and physical emission remain unverified.
Android currently advertises `hdrToSdr:false`: API31's optional decoder SDR transfer
request must be confirmed by input-format acknowledgement and SDR output color,
not inferred from API level. Native HDR display loss stops rendering/fails the
session with restart guidance rather than silently clipping. Codec substitution
requires a new session; existing sequential generations/recovery proofs remain.
HDR playback and SurfaceView rotation/overlay behavior need real-device testing.

Explicit `hdrVideoVersion:1` peers have a bounded 45-second post-HELLO
SESSION_REQUEST preparation window. Initial socket HELLO, legacy/future peers,
track setup, liveness and recovery retain their existing deadlines. Preparation
PING/PONG does not extend the absolute 45-second window. The absolute deadline
is checked on each preparation message, including SESSION_REQUEST, as well as
by periodic maintenance, so a late request cannot win a timer race.

## General optional features

Control HELLO may offer
`"optionalFeatures":{"version":1,"supported":["diagnostic.video.receiveDrop.v1","diagnostic.video.queueDrop.v1","diagnostic.video.decodeDrop.v1"]}`.
These are independent stable feature IDs, not protocol-version requirements.
IDs match by exact case-sensitive string equality. Change an ID's version suffix
only for an incompatible contract change; compatible fixes retain the same ID.
`feature.v1` and `feature.v2` do not match and never trigger automatic downgrade.
A receiver advertises both only when both contracts are genuinely implemented.
The sender offer describes consumer understanding, not sender-local receiver
implementation. A release sender may offer a diagnostic contract it genuinely
understands and discover a Debug receiver's implemented points without having
local drop hooks. Generic parsing alone does not imply understanding of arbitrary
future feature contracts. Receiver lists describe implemented availability;
release or audio-only receivers do not list these video diagnostic points.
The receiver acknowledges only the intersection of sender-understood and
actually implemented IDs. An empty intersection omits the envelope; writing an
empty set also withdraws any previous envelope on the same JSON root.
SESSION_ACCEPT may carry the same envelope with the actual session subset;
the sender intersects it with the HELLO-negotiated IDs. Missing envelopes,
unfamiliar well-formed IDs and unsupported positive envelope revisions mean
no corresponding features and never prevent casting. No SESSION_REQUEST
selection is required. Existing mandatory media negotiations remain unchanged.

The generic parser preserves arbitrary valid IDs for revision 1; consumers
perform their own intersection. The envelope is at most 2048 original UTF-8
bytes, with at most 16 distinct members and 16 distinct supported strings.
Member names and IDs are 1..64 non-control characters. `version` must be an
exact positive signed-int32 JSON integer token; `supported` is required and
must be an array of strings. Duplicate keys, duplicate IDs and malformed or
oversized recognized envelopes are PROTOCOL errors, including for unsupported
positive revisions. Unknown bounded members are ignored. Global strict JSON
rules still apply within ignored entries.

Negotiation is informational and grants no activation or remote-control
authority. It does not arm diagnostics, change consent, or activate a drop.
Android Debug V4 receivers offer the three video cuts and select only the
negotiated subset for a video session with live diagnostics. Entry fences the
existing decoder and rendered callbacks; decode
drop stays pending until a validated key produces a non-rendered output.
Returning to NORMAL requires video-owner retirement and fresh V4 recovery,
including decoded and presented key proof and the ordered COMPLETE write.
Unsettled or failed retirement cannot confirm NORMAL. Transition overlap keeps
coverage unknown. This extension does not change legacy isolation behavior.
Sender session feature visibility is limited to the current accepted session
and is cleared when it stops.

Android Debug V4 also offers `diagnostic.audio.receiveDrop.v1`,
`diagnostic.audio.queueDrop.v1`, `diagnostic.audio.outputDrop.v1`, and
`diagnostic.isolation.inspect.v1` independently. Audio cuts require a current
eligible PCM owner and negotiated audio recovery; compressed recovery remains
ineligible without validated source-to-presentation mapping. `RECEIVE_DROP`
disposes validated input before queue admission, and `QUEUE_DROP` disposes
after dequeue and before decoding. `OUTPUT_DROP` uses the normal PCM
preparation and SWR conversion path, then discards its converted PCM before
the audio regulator and native output. `rawPcmOutputDiscardedFrames` counts
those converted, discarded frames, not native device frames; RAW has no codec
decoder, so `codecDecodedUnits` remains zero. The regulator and its next
compensation decision do not run for discarded output. V3 `DECODE_DROP` keeps
its compressed-decoder semantics and is not an alias for this V4 cut.

The V4 audio cut lease begins before fencing and is not renewed by retries.
Before a cut becomes effective the worker pauses and flushes native output,
clears held and queued work, and destroys and replaces the old SWR instance
and its retained timeline. Coverage is unknown on overlap or
without observed work at the selected boundary. Returning to NORMAL requires
actual old native-owner retirement, a new Android audio lane and current
replacement output, followed by the matching written recovery proof. A RAW
COMPLETE is legacy lifecycle progress, not qualified captured-source or
acoustic proof. An initial NORMAL state is not a confirmed post-cut recovery.
Failed or unsettled cleanup cannot confirm restoration, and audio-only
recovery does not require video recovery. Generic AAC/Opus mapping is not
established by these diagnostics.

An accepted cut that definitively fails before its worker claims it releases
the experiment without asserting restoration. Pending or ambiguous transitions
retain their experiment; a different cut on the same effective track remains
unsupported, and an outstanding restoration cannot be displaced by a command.

After mutual `diagnostic.isolation.inspect.v1` negotiation, the sender may
send a STATUS with `state:"live-diagnostic-request"`, `message:"metadata"`,
the existing `run`, `requestId`, `after:"0"`, `sequence:null`, `offset:0`,
and `inspect:{"session":"<session>"}`. The existing
`session-live-diagnostic`/`metadata` reply contains `result`. This branch does
not create or renew a capture, isolation controller, experiment or lease.
The request is at most 2048 UTF-8 bytes and the complete STATUS reply is at
most 8192 UTF-8 bytes.
Its version-1 available result contains `session`, `acceptedFeatures`,
`sequence`, positive monotonic decimal `revision`, `experiment` (null or sequence, track, cut,
transition and lease fields), and two `tracks`. Each track reports the same
publication revision, owner
generation/incarnation/epoch, effective and target mode, transition,
experiment sequence and cut, deadline and receiver-local remaining lease, coverage,
per-cut eligibility and proof provenance. `currentProof` and
`currentProofIdentity` describe the current written readiness evidence;
`normalProof` and `normalProofIdentity` are present only for confirmed
post-cut restoration. The identity records the successfully validated and written control message: session,
generation and incarnation, plus `keyPtsUs` for video; audio includes local
epoch and `audioPtsUs`. Ordinary compressed `complete-written` includes its
current READY/COMMIT `readyNonce`; RAW carries null nonce. Retired `audioOrigin`
and `audioOriginEpoch` diagnostic fields remain null, never qualified proof.
These written proofs do not establish physical display or acoustic output.
Audio additionally reports codec, post-cut restoration confirmation and available RAW/codec
coverage counters. Counters, epochs and sequences are bounded decimal strings;
generation and incarnation are positive int32 JSON integers. Snapshot and
reply are fenced to the current session, owner, proof and controller state;
unavailable state returns an explicit error. Read-only inspection does not
make a pending or unknown transition NORMAL.
The session-owned revision identifies an immutable publication, not an
authorization token; identity is rechecked independently before reply.
Remaining lease time is computed locally from the published deadline without
renewing the lease. INITIAL NORMAL readiness is distinct from confirmed
post-cut restoration.

The active mode result's `metrics.normalOutputReady` indicates current NORMAL
baseline readiness for either track; it is not restoration proof. A2 requires
an observed effective cut and `normalRecoveryConfirmed:true`, which refers to
the current restored owner.

The available result has exactly `status`, `version`, `revision`, `session`,
`acceptedFeatures`, `sequence`, `experiment`, and `tracks`. The accepted
feature array has at most 16 distinct names of 1..64 non-control characters;
tracks are exactly one video track followed by one audio track. Every track
has exactly `revision`, `track`, `mode`, `targetMode`, `transition`,
`experimentSequence`, `experimentCut`, `leaseDeadlineNs`, `leaseRemainingMs`,
`coverage`, `coverageEpoch`, `coverageRevision`, `owner`, `eligibility`, `currentProof`, `currentProofIdentity`,
`normalRecoveryConfirmed`, `normalProof`, and `normalProofIdentity`.
Audio also has `codec` and, when available, the four decimal counters
`rawPcmPreparedUnits`, `rawPcmOutputDiscardedFrames`, `codecDecodedUnits`,
and `codecOutputDiscardedFrames`. A non-null experiment has exactly
`sequence`, `track`, `cut`, `transition`, `leaseDeadlineNs`, and
`leaseRemainingMs`, matching the selected track. Eligibility has exactly
`receiveDrop`, `queueDrop`, and `decodeDrop` for video or `outputDrop` for
audio; values are `eligible`, `unsupported`, or `unavailable`.
Owner is null or `{generation,incarnation,epoch}`; epoch is null for video.
All nonnegative decimal strings are canonical int64 values, session and
non-null epochs are positive, and lease deadlines are canonical signed int64
strings. Remaining lease is null or a decimal integer in 0..30000 milliseconds.
The response echoes the 32-character lowercase hexadecimal `run` and ASCII
`requestId` of 1..64 letters, digits, underscores, or hyphens. Error results
contain only `status:"error"` and `code`. With mutual
`diagnostic.isolation.inspect.pending.v1`, asynchronous publication or a
stale observation returns exactly `{"status":"pending"}` and carries no
owner or proof. Without that feature it returns `STATE_UNAVAILABLE` as before.
`STATE_UNAVAILABLE` remains a terminal error, including for oversized results.
The collector also caps the actual diagnostic
response envelope at 8192 UTF-8 bytes.

The Android collector exposes this separately as `LIVE_ISOLATION_INSPECT`
after a diagnostic HELLO advertising `liveIsolationInspection:1`, and
`collect-diagnostics.py --sender HOST:PORT --lan --inspect-isolation`.
Pending replies require a bounded retry; unsupported peers receive no
unnegotiated inspection RPC. The collector does not arm a capture for this
operation. These Android-only IDs do not assert Windows interoperability.

For mutually negotiated `diagnostic.video.decodeDrop.v1` and
`diagnostic.video.decodeKeyRequest.v1`, after flushing the decoder
the receiver sends a track-fenced `diagnostic-video-key-request` STATUS with
message `Isolation decoder flush` and video track, generation and incarnation.
The Android sender requests a fresh encoder keyframe only for its current lane;
the request does not replace either track. Without the latter capability the
receiver reports DECODE_DROP unsupported instead of waiting for an unsolicited
keyframe. Older receivers and senders retain their previous behavior.

## Optional receiver playback statistics

This additive v3 extension matches Windows `ReceiverOptions.cs`; it does not
change framing, flags, mandatory settings or the three TCP connections.
Sender HELLO may offer
`"receiverOptions":{"version":1,"supported":["playbackStats","videoQueueLimitMs","audioQueueLimitMs"]}`.
An implementing receiver acknowledges only the intersection of offered and
actually implemented names with the same shape. An empty intersection omits
the entire member; old senders receive no acknowledgement.

Playback statistics are optional: only a checked sender preference and mutual
acknowledgement include `"playbackStats":true` in SESSION_REQUEST. Queue limits
are required for each enabled track and are selected independently with exact
integer values 250, 500, 750, 1000, or 2000 ms in `videoQueueLimitMs` and
`audioQueueLimitMs`. SESSION_ACCEPT must echo the exact selected limits for
enabled tracks and omit disabled-track selections before media sockets attach.
The limits remain immutable for a session, including native recovery
reconfiguration. Missing queue-limit support is an explicit upgrade error, not
a coupled-clock or default-buffer fallback. The per-track settings default to
250 ms and persist independently; playback statistics remain default-off.
Selections are per cast and do not change a future session's preferences.
Older peers may advertise the same option names while rejecting 2000 ms; such
rejection must not silently change the requested value.
Panel-specific worker observations and sampling run only while the negotiated
panel is shown in the foreground. Reopening waits for fresh worker observations;
playback clocks, safety counters and separately enabled LAN diagnostics continue
independently when the panel is hidden.

Version is an exact positive signed-int32 JSON integer token (not `1.0`, `1e0`,
a string, zero, negative or overflow). Supported is a required array in capability
envelopes, with at most 16 distinct strings of 1..64 non-control characters.
Envelopes are at most 2048 original UTF-8 bytes and 16 distinct members, whose
names are also 1..64 non-control characters. Duplicate envelopes/members/names
are protocol errors. `playbackStats` requires a JSON Boolean; queue-limit
selections require exact integer tokens from the supported enumeration.
Unknown bounded names/members are
ignored; unknown positive revisions negotiate no options, so enabled tracks fail
with an explicit queue-limit upgrade error. Playback statistics remain optional.
Raw strict parsing preserves duplicate, number-token and whitespace byte bounds.
The portable raw fixture is `fixtures/receiver-options.json`.

The Android display reads immutable typed caches at 1 Hz, not diagnostic strings
or UI-thread native queries. Actual presented counts/PTS come from MediaCodec's
frame-rendered callback; scheduled releases are labeled separately. Audio source
PTS maps actual played source content through compensation/filter delay and
silence, not the device frame count. Video scheduling uses its own monotonic
timeline and never waits on or follows audio-clock observations. Statistics
remain per-track; no combined synchronization estimate is reported.
First rates, unknown metrics and disabled audio are N/A; a later idle delta can
legitimately be zero. Queue spans describe waiting packet-start PTS ranges, not
decoded PCM or native output padding.
Android's PCM buffer / target shows decoded PCM milliseconds as
`current (peak) / target`, including equal values. Its peak captures actual
buffer increases between panel samples and includes the boundary occupancy;
the current adaptive target is not a hard capacity. On narrow panels the visible
value can omit current and show `peak / target`, while accessibility retains the
complete value. Silence and discard values may omit `last` to fit, without
omitting either figure.
Recent renderer skipped percentage is skipped / (actual presented + skipped);
an empty or unavailable denominator is N/A, not receive-minus-decode loss.
Encoded waiting queues exclude packets already dequeued into codec work.
Android reports `Packets` (waiting encoded count), `Size` (queued encoded bytes
plus retained input bytes), and `Span` (waiting packet-start PTS range) for
Video and Audio over the preceding 1-second panel interval. The title is
`CONNECTIONS & QUEUES — current (peak) / ceiling`; peaks are always shown,
including when equal to current, and the three maxima are independent. Retained decoded recovery
bytes are a subset of retained input, not counted twice; reservation/release
changes also update Size and its peak. Audio's temporary reservation conservatively
covers up to 120 ms PCM. Normal PCM output is not part of the cap, and video
native decoder buffers are not tracked. Each panel sample resets that track's
window; hiding or a new generation/epoch clears it.
Last admission pressure is separate from queued data and distinguishes a
rejected packet from transient pressure; an incoming packet is not queued.
The connection table's Last activity is cached monotonic age since the last
fully received valid video/audio packet, or the last valid control message.
It is N/A before a packet arrives and does not reuse oldest queue admission age.
Media RTT and control Packets/Span/Size are not applicable (an em dash), not
zero. The RTT column hides when no control RTT is available and reappears when
available; Control is N/A if the column is visible for another reason.
RTT uses only a matching locally generated heartbeat nonce and monotonic send
time; peer PING is not an RTT sample and no new probes are generated.
New sessions reset both tracks' rolling baselines. A track's generation, epoch,
counter regression or recovery resets only that track; hidden/background
transitions reset the display baselines. Stop, failure and retirement clear the view.
Default-off and hidden sessions do not run a recurring statistics UI timer.
The top-left translucent overlay takes no focus/touch and uses 16sp normal or
10sp dense diagnostic text, still honoring Android font scaling. This replaces
the earlier 14sp minimum with the user's requested smaller-font presentation.
The overlay draws cached snapshots on its own renderer thread and Surface, outside
the player/activity view traversal. A stalled track or paused main-thread UI can
therefore leave stale values visible without blocking redraw; the display marks
samples stale instead of querying or locking the player.
The selected input queue limits bound the queued packet-start timestamp span;
Android also enforces independent safety caps of 512 packets/64 MiB for video
and 512 packets/1 MiB for audio. This is separate from audio decoded
PCM and native output buffering. Sender queue caps and normal playback/stale
output handling are unchanged by the receiver selections.
The full aligned layout uses four equal KPI cells, generation totals, actual
label/value grids and a connection table. A phone-sized viewport
retains every metric with shorter labels, content-measured label widths and
explicitly shared millisecond units in connection headers. Values and units
are not removed; the full shared model remains available independently of these
display abbreviations. Landscape phone mode is bounded to 65% viewport width.
The complete layout remains available in a separate scrollable Full playback
diagnostics view through Advanced settings or a long press on receiving video.
The overlay itself still intercepts no input; the existing video owns the
explicit long-press action. No wire option or remote command is added.
Native tests require the full phone panel to cover less than half the actual
reported Galaxy viewport at 115% font scale, in both orientations, with no
clipped inner text, no ellipsis and no wrapping of short field labels.
Full diagnostics can scroll instead of clipping lower metrics. It keeps
receiver-canvas pixels distinct from its own dialog width, clears on
background/Stop, and does not create a second sampling timer or native query.
No string-space padding or automatic font shrinking is used.

Display dimensions are diagnostic-only, with no wire fields or render-mode
requests. The main video section includes Encoded size and Display mode
(Display px in the compact panel).
Render target is retained only in full display diagnostics and accepts only
verified compositor-target dimensions; the current TextureView/SurfaceView paths
have no such measurement and report N/A. Neither STREAM_CONFIG size,
TextureView/SurfaceView bounds nor display mode is a
valid fallback for that field. Display mode uses the attached display's
active `Display.Mode.physicalWidth/physicalHeight` and its nominal refresh rate
(Display refresh, or Display Hz compact). Display/lifecycle events and the
existing foreground and visible statistics refreshes update the attached-display
measurement, including when playback statistics are disabled.
The reported Hz is not instantaneous VRR, physical scanout, or video FPS.
These are Android-reported
mode dimensions in their mode orientation, not a native-imager/optical-resolution
or scanout guarantee. Full display diagnostics retain App view size separately.
The session-wide State remains in the footer. Android places Video generation
and Scheduled frames in Video stream, and Audio instance and Device played in
Audio. Audio instance is the local audio counter, not a protocol generation.
The empty supplemental row and unmeasured Playback epoch and Occluded fields
are absent from the Android panel; the Windows comparison remains unchanged.

The display-only golden manifest `fixtures/playback-statistics-display.json`
uses local `displayContractVersion: 3`, `wireContractChanged: false`. The
Windows canonical comparison manifest is copied without schema changes to
`fixtures/playback-statistics-display-contract.json`. Both manifests specify
measured audio payload bitrate in kbps; measured and configured video bitrate
remain in Mbps. Android displays one decimal, with N/A before a comparable
sample is available. The Android-only connection title, column names, tracked
Size and conditional RTT are recorded in the local manifest; the canonical
Windows comparison retains its original connection fields. Android retains its
existing platform dimension fields; both begin the video group with
`videoCodec`, `videoDynamicRange` (Stream range), `videoDecodeFormat`
(Profile / depth), and `presentationOutput` (Output). The three new fields
have no numeric unit. Technical identifiers stay technical; new labels,
output words, unknown text and bit-depth text use Android string resources.
The existing compact layout uses localized Range/Prof/depth captions and
removes only separator spacing in these values; full labels and technical
identifiers remain available in the model and accessibility descriptions.
Compact panels use 2dp outer vertical insets (normal panels retain 4dp) to
accommodate the additional rows without changing font size or removing metrics.
Compact landscape panel width is capped at 50% of the viewport so the taller
video metadata group still leaves more than half the player area uncovered.
Within that panel, video and audio receive column shares of 1.35 and 1.25.
Connections and queues occupy a full-width table below them rather than a
narrow third column. Shared columns reserve space for the headers and current/peak/ceiling
format rather than sizing from live values; headers and channel rows stay aligned
as queue sizes change, without reducing text size or removing units. RTT availability
can reflow the columns, but ordinary updates cannot.
Android shows tracked Size and its ceiling in KiB to one decimal;
zero is `0.0 KiB`, and positive values below 0.1 KiB are `<0.1 KiB`.
Compact cells share units in headers (KiB and ms); full cells carry their units.
Explicit examples are `0 (3) / 256`, `0.0 (8.0) / 512.0 KiB`,
`0.0 (11.0) / 500.0 ms`, and an empty queue shows `0 (0) / 256`,
`0.0 (0.0) / 512.0 KiB`, `0.0 (0.0) / 500.0 ms`. Packets counts waiting encoded packets only; Size
also includes retained input, so it is not necessarily a direct limit on Packets alone.
When larger accessibility fonts exceed the available width, the shared columns
shrink and cells wrap rather than clipping the rightmost metrics.
At large font scales the compact track columns also use condensed text and
weighted widths to keep captions and values legible. The non-scrolling inline
panel can still exceed the viewport at 2× font size; Full playback diagnostics
is scrollable.
Compact landscape preserves both two-row summary grids side by side.

Incoming HDR10 is validated independently of presentation; PQ/BT.709 comes
from actual decoder output color metadata. Missing SDR metadata remains N/A.
Profile is read from decoder output `KEY_PROFILE`; component depth is reported
only for explicit decoded planar/semi-planar/flexible 8-bit YUV420 or P010 (10), not
opaque Surface formats, profile assumptions, capabilities or buffer precision.
Unknown profile/depth components independently display N/A.
Output is the last matched successful frame-rendered decoder/Surface path,
not a scheduled release or the latest format-change event. Validated
BT2020/PQ/limited direct output can report HDR output, which is not proof of
physical HDR emission or OEM display state. SDR output needs actual SDR
transfer metadata. Production does not request tone mapping; the optional
API31 request/format validation lacks independent runtime mapping proof and
does not publish SDR (tone-mapped). Unknown presented paths clear any previous
classification when rendered. A bounded, player-owned PTS cache keeps ambiguous
duplicate PTS and unmatched/evicted observations unknown, ignores duplicate or
older callbacks, and rejects retired callbacks. Replacement generations start
without old output. Malformed optional statistics metadata is logged and remains
unknown rather than failing otherwise valid playback.
Sampling reads these typed caches without MediaCodec/display queries or SPS
parsing on the UI timer.

The Android manifest
defines common field IDs, labels, order, units and null semantics. It is not a
wire extension or a shared runtime dependency. Native readings are not expected
to have equal numerical values across platforms.
This manifest records the agreed comparison target; it does not assert that a
Windows UI build containing that layout has been deployed. The protocol is
unchanged and no new Windows build is required to validate these Android-only
display changes.

| Item | Aligned meaning | Honest platform difference |
|---|---|---|
| Submitted FPS (Android) | Source pictures submitted to MediaCodec for rendering per second | Separate from decoder output and asynchronous render callbacks. |
| Render callback FPS / Render callbacks (Android); Presented FPS / Presented (Windows) | Source-picture presentation progress, separate from decoded/submitted | Android counts MediaCodec frame-rendered callbacks. Windows counts successful presentation API calls. Neither measures physical scanout. |
| Renderer discard % (Android) | Recent explicit renderer discards / (submissions + explicit renderer discards) | Unavailable with no resolved decisions; delayed/missing render callbacks and network losses do not enter this denominator. |
| Packets / Span / Size | Waiting encoded packet count and their actual packet-start PTS span, excluding dequeued/in-flight codec work; Android Size includes queued encoded and retained input bytes | Android shows each track's packet, byte and selected timestamp ceilings (250/500/750/1000/2000 ms); retained decoded recovery is a subset, not double-counted. |
| Last activity | Age since last received media packet / valid control message | Not oldest queued-packet age, source freshness or a health verdict. |
| Playback epoch | Equivalent native playback-instance lifetime, if available | Not displayed on Android; Audio instance is not a full playback epoch. |
| Occluded | Cached platform occlusion status, if available | Not displayed on Android. |
| Display mode / diagnostic Render target | Reported active mode dimensions / verified compositor buffer in full diagnostics only | Video target is N/A unless measured, not inferred from view size. Android mode dimensions do not establish optical projection resolution. |
| Android track fields | Video generation, Scheduled frames, Audio instance, Device played | Device played is cumulative device duration in seconds (one decimal), includes silence and is not source content time. App view size is diagnostic-only, not rendered pixel resolution. |

Common video codec labels are H.264, H.265 (HEVC), AV1; audio labels are PCM,
Opus, AAC, Off. Android does not display unmeasured network loss; renderer
skips are not network loss. Silence/discard totals and their last positive 1-Hz
increases are sample-frame-derived milliseconds: e.g. `470.0 (last +5.0) ms`.
Zero increases retain the last positive value independently per field; before
the first positive increase, the cumulative total remains and its increase is
`(last N/A)`. Missing/stale audio displays N/A, and session/audio instance,
owner, codec changes or counter regressions clear the increase history.
Positive increases below 0.1 ms display `+<0.1`. Compact panels omit the final
` ms` because their captions already include the unit; a space remains before `(`.
Renderer Skipped is not loss.
## Legacy v3 reference: connections and lifecycle

The following legacy v3 description is retained for historical fixture and
diagnostic reference. V4 lane ownership and framing above supersede it for
normal casts; it does not describe a supported fallback.

UDP 27183 advertisements are JSON objects with `protocol:"screencopy"`,
`version:3`, `name`, TCP `port`, `state:"available"|"busy"`, and optional
`instanceId`. Use the datagram source address, never an advertised host address.
TCP listener ports are dynamic; 27184 is not an implicit receiver endpoint.

1. Control socket: sender HELLO at session zero, `role:"sender"`, `versions:[3]`,
   `name:"RedrainCast"`. Audio-only senders additionally offer the strictly
   typed `audioOnlyVersion:1`; a receiver that supports the feature acknowledges
   exactly `audioOnlyVersion:1` in HELLO before the request may set
   `video.enabled:false`. Acknowledgements without an offer, malformed values,
   and version mismatches are rejected. A missing `video.enabled` remains
   video-enabled for older senders. A receiver without the acknowledgement
   rejects audio-only explicitly; video is never silently enabled as fallback.
   The independent video-clock capability is integer `videoClockVersion:1`,
   offered with `streamRecovery:true` and `streamRecoveryVersion:2`, and
   acknowledged only when that recovery version is negotiated. Every dual-track
   SESSION_REQUEST selects `videoClock:{"version":1,"mode":"independent"}`.
   The selection is omitted for single-track casts and cannot be sent without
   negotiation. `mode:"audio"` is rejected; a peer without the required
   capability cannot accept a dual-track cast, and the sender reports an explicit
   upgrade error rather than falling back to coupled playback.
2. Sender sends SESSION_REQUEST (type 3) with a positive session ID and explicit
   video/audio settings. Receiver replies SESSION_ACCEPT (4), exact enabled
   `tracks:[1]`, `[2]`, or `[1,2]`, and a fresh 64-hex-character `mediaToken`.
3. Open **both** video and audio TCP connections to that same endpoint, even for
   single-track and dual-track sessions. Each sends HELLO at the accepted session ID with
   `role:"media"`, `channel:"video"|"audio"`, and `token:mediaToken`. Each receives
   HELLO acknowledgement containing its channel. Tokens bind to the live control
   session; duplicate, stale and wrong-token attachments fail.
4. STREAM_CONFIG (6) and VIDEO_FRAME (8) use only the video connection (track 1).
   Audio STREAM_CONFIG and AUDIO_PACKET (9) use only the audio connection
   (track 2), and only when audio was accepted. Disabled tracks may not send
   configuration, media, or recovery. Readiness (7), status, heartbeat,
   stop, error, and session-end use only the control connection.
5. Receiver configures the requested decoder/output before STREAM_READY
   (`ok:true`, matching track/generation). Media transmission waits for each
   track's own readiness; dual-track startup has no all-tracks barrier.
   Audio-only has no video decoder, video deadline, or key-frame startup barrier.
   A codec/output failure is not readiness.
6. Independent 2-second PING/PONG liveness and bounded startup/write deadlines
   remain active during media congestion. STOP (14, `reason`) is acknowledged by
   SESSION_END (15) after retirement. Fatal ERROR (11, `code`, `message`, `fatal`)
   ends the session. A lost media connection terminates its owning session.
   Cleanup closes all three sockets and retires playback/capture ownership.

Control connects before the token-bound media lanes. Graceful teardown keeps
its reader alive after Stop or media EOF and closes control last. With negotiated
`streamRecoveryVersion:2`, orderly Stop abandons unsent media/control but finishes
each already-selected/started media frame under its original 10-second write
deadline before sending the sender's terminal frame and retiring media sockets.
The Android sender bounds pending orderly drain/terminal delivery at 22 seconds.
After its own STOP is successfully written, its peer acknowledgement wait remains
two seconds: started media has already drained. Legacy and fatal teardown retain
their original two-second total bound.

For negotiated session telemetry, receiver cleanup and final publication are
part of the existing teardown budget. The final batch, if delivered, precedes
the receiver's STOP or SESSION_END and the terminal references its sequence;
otherwise the terminal gives a skipped reason. Final preparation is limited to
250 ms and transmission to 750 ms, not extra time added to the existing stop
deadline. An unstarted final can be skipped; a partially written timed-out
frame requires closing control rather than writing another frame. The sender
continues reading telemetry while stopping. A matching terminal and successful
cleanup are required before marking the receiver side complete. Fatal ERROR
retains priority, and simultaneous Stops retain the media-drain and terminal
arbitration rules below.
Fatal ERROR uses the same optional final sequence and cleanup metadata after
bounded playback retirement; a fatal cast does not imply failed cleanup.
Audio-start current rows include clock-decision and cached output-progress
evidence while blocked. See [the numeric layout and bounds](PRESSURE_INCIDENTS.md).

The optional `finalSkipReason` is `PREPARATION_TIMEOUT`, `PREPARATION_FAILED`,
`UNAVAILABLE`, or `WRITE_SKIPPED`; a terminal naming a final sequence must not
also name a skip reason. Older peers may omit this field.

For receiver-initiated v2 Stop, the 22-second SESSION_END acknowledgement window
starts only after the complete STOP control frame is successfully written/flushed,
not when it is enqueued or an earlier control frame completes. This allows two
started 10-second media-frame drain windows plus terminal acknowledgement.
The receiver retires playback immediately but continues reading/discarding whole
framed media without admission, decoder recreation, rendering or recovery.
Every started media/control frame retains its original 10-second absolute I/O
deadline; idle media reads have no frame deadline. Control's normal 10-second idle
timeout must not truncate the v2 acknowledgement window. Actual I/O failures,
truncated started frames, write deadlines and absent acknowledgements are fatal,
not intentional cancellation. No terminal message reuses a partially written
frame. Legacy receiver-initiated Stop retains its two-second cutoff.
Pending receiver STOP delivery has its own 22-second bound, with each selected
control write still limited to ten seconds. Crossed local Stops acknowledge
terminal intent without adding another terminal frame; retirement still waits
for the already-serialized receiver STOP write to finish successfully.
Local and peer Stop intents are arbitrated atomically before closing media or
choosing a terminal frame. A queued fatal ERROR supersedes an unsent orderly
terminal and cannot be replaced by STOP/SESSION_END. Sender media EOF received
while its terminal write is completing waits for that write's result: successful
delivery permits peer media retirement, but a failed write remains fatal.
Stop halts installed workers before waiting for serialized recovery retirement,
outside the playback-state lock. An in-flight replacement must recheck ownership
and stopping state before installation or readiness publication.
Intentional local startup cancellation can abort transport before playback is ready
without requiring an acknowledgement on that deliberately closed connection.
This exception records the startup-abort intent before closing; a generic
closed control socket or an unexplained peer EOF is not exempt.
Receiving v2 STOP after media attachment still drains started configuration/media
frames before SESSION_END, even before initial STREAM_READY. Capture startup is
cancelled without using the local-startup transport-abort exception.
A media transport failure is provisional: a valid fatal receiver ERROR received
during draining supersedes that fallback, but never an earlier capture, codec or
congestion failure. Matching user-stop cancellation stays nonfatal.
For a replacement media HELLO, a same-session fatal `PROTOCOL` ERROR containing
only `code`, `message` and `fatal` is a provisional media-admission failure.
It remains a fatal protocol outcome if no control ERROR arrives; a later valid
session-wide fatal ERROR supersedes it while retaining the rejection as local
diagnostic evidence. Initial attachment rejections and malformed replies retain
their existing protocol-failure handling. This adds no wire fields or codes.

For handled receiver playback/media failures, ERROR is queued before media
retirement. A serialized receiver retirement worker cleans up playback, drains
the control writer and closes control last, waking the reader. Broken
control transport and hard watchdog deadlines still force aborts. These rules
cannot guarantee delivery after a native crash, OS kill or network loss.
Sender diagnostics retain the receiver error code/origin without dumping
arbitrary peer text or application payloads; the bounded error message remains
available to the local user.
Receiver media EOF leaves a 500 ms control-priority grace interval for a Stop
already in flight on the independent control socket. Media admission closes
immediately; the session lease remains held. Without a terminal control message,
the existing timer reports an explicit media failure after that grace instead
of hiding the disconnect or waiting indefinitely.

Receiver session errors belong only to the connection that acquired the active
session. A connection that ends before SESSION_REQUEST must not replace the
receiver's status or report that a cast disconnected, including immediately
after a clean Stop. Setup protocol failures still receive ERROR when possible
and produce a structured connection diagnostic. Unexpected EOF in an owned
session remains fatal; this does not relax framing or disconnect detection.
A new receiving session clears the previous session's UI error. Cleanup alone
does not clear a genuine failure from the session that just ended.

There is no single-socket media mode, negotiated transport override, or old-app
fallback. A receiver role does not obtain a MediaProjection token.

The unified foreground home starts an OS-assigned-port listener and discovery
automatically. Listening alone does not acquire the receiving-session lease.
On Android 17/API 37+, local-network permission is required before discovery,
outgoing connection or incoming listener operation. Denial keeps these stopped;
grant resumes foreground readiness without requesting capture or microphone.
This OS consent gate does not change any HELLO or wire capability.
Outgoing sharing reserves the mutually exclusive role before consent, retires
the listener, and resumes foreground listening only after cancellation or full
sender cleanup. Receiver instance identity survives listener restarts so
discovery can suppress stale self advertisements even when ports change.
The outgoing reservation records when Android's permission/consent flow starts.
Activity recreation cancels an unlaunched reservation without restarting consent;
an already-launched flow retains its request ID for the platform result across
configuration changes and non-finishing Activity destruction. Explicitly finishing
the Activity cancels its pending consent. Stale Activity cancellation cannot release
or overwrite an adopted service request.

Independent media connections must remain independent during bounded admission:
validate/capture track ownership under the receiver lifecycle lock, then wait
for that track's queue outside the shared lock. Per-track socket readers remain
serial, and track shutdown rejects/wakes pending admission. Do not retain a
single-socket read-loop lock around blocking queue offers.
Packet duration parsing, recovery-key inspection and Annex B validation run
outside that lock. Their results are committed only after rechecking the
session, track generation, worker, format and recovery state; a retired
snapshot cannot admit media or switch the recovery key. Recovery audio clock
callbacks are sampled outside the lifecycle lock, then the current clock state
is read under it. READY and recovery completion enqueue remain ordered with
stop under the lifecycle lock. A delayed recovery request is enqueued only if
its track generation is still the active recovery attempt.
Worker replacement is serialized per track. Detach retired workers under the
shared lifecycle lock, then close/join them outside it so their output callbacks
can finish. Stop waits for both track operations in a fixed order before final
retirement. Recheck session ownership before installing and acknowledging the
replacement.
Initial and legacy configuration use the same snapshot/create/install discipline:
codec construction, presentation startup and UI callbacks run outside the shared
lifecycle lock and are serialized only against work for the same track. Video
installation and READY require the current session, generation and an open
Surface lifetime; audio installation and READY require the current session and
generation but do not acquire the video Surface lifetime gate. Rejected workers
and presentation leases retire outside the lifecycle lock. Each track starts
media after its own READY; an accepted dual-track cast has no all-tracks-READY
barrier.
Surface closure publishes retirement intent before waiting for in-flight video
decoder construction, preventing that construction from acknowledging a retired
Surface.
The short lifetime lock linearizes closure with installation and READY enqueue,
separately from the resource lock held during codec construction and retirement.
Construction admission returns a retired result if closure won that race; codec
factory failures still propagate through the normal failure channel.
Initial or legacy video configuration arriving after that intent is a diagnosed
retired operation, not a fatal session error. Audio configuration remains
independent of video Surface lifetime; session teardown retires its worker.
Decoded video callbacks skip the recovery lock when no recovery key is pending;
pending proofs still revalidate their generation under the lifecycle lock.
Ordinary live audio may discard decoded source samples strictly before a
separate, unslewed presented-source cutoff. Only a qualified native DAC timestamp's
actual frame (not its extrapolated estimate or playback-head floor) supplies this
authority. Original source PTS and source-sample units pass through the existing
resampler filter-delay mapping and accepted output writes; output frame counts
are not source-sample identities. No cutoff exists without this mapping and
native proof, or after detach/replacement. Admission uses the cached cutoff
without sampling native output or advancing the clock.
It does not use newest arrivals, submitted PCM, video, wall time, scheduling
prediction or the shared monotonic floor as independent freshness evidence.
A repeated qualified native frame supplies at most a fixed cutoff, not a moving
live edge; warming, unavailable, stale or invalid native timing disables trimming.
Source gaps or overlaps of at least one microsecond, nonmonotonic retained
intervals, or decoded FIFO drops disable normal trimming for that output
lifetime. Sub-microsecond differences can result from integer PTS rounding;
they are not assumed continuous. Played coverage retains its exact source-sample
units and a real gap starts a new coverage interval. Trimming is restricted to
whole samples within the current proved interval, and the scalar cutoff is
disabled after any gap; no audio crossing an unproved gap is treated as played.
The extra original-source write history
has the existing presentation-history bound; exhaustion disables trimming rather
than growing a ledger or evicting compressed packets. Conservative mapping loss
uses the original admission/recovery/failure bounds, not a substitute clock.
AAC/Opus packets remain FIFO-decoded, including entirely stale dependencies;
PCM uses the same decoded trimming path. Played-audio trimming removes only
whole proved source frames (all channels), before resampling and source-unit accounting.
The TRIM reason `PLAYED_AUDIO` reports the discarded source range from the
before/after audible PTS and frame counts. Existing source-clock slew is unchanged.
Audio statistics use audio's own phase slew, timestamp estimates and monotonic
playback-head fallback; these are not destructive trim authority and may be
ahead of the unslewed DAC-confirmed cutoff. No new wire field is required:
`PLAYED_AUDIO`'s cutoff is the separate proved source boundary.

Each track's receiver queue limit counts the raw minimum/maximum PTS of every
queued packet and the incoming packet, including reordered and duplicate
timestamps. An earlier FIFO Opus decode can invalidate played coverage before a
later stale dependency is serviced, so admission never exempts or clamps it.
Stale dependencies can therefore cause ordinary PTS pressure before safe
post-decode trimming; they are not silently evicted or reported as admitted.
Each track's selected limit is immutable for the session, including recovery
reconfiguration. Android audio has 512 packet slots and a 1 MiB shared
encoded/reservation cap; its 120 ms decoded-output bound remains unchanged. A one-second span of 20 ms
48 kHz stereo PCM packet-start timestamps needs 51 slots and 195,840 bytes;
smaller packets, larger payloads or retained decoded input can hit another cap
first. Both tracks default to a 250 ms span and support 500, 750, 1000 and 2000 ms
choices. These are maximum queued timestamp spans, not playback delays; existing
byte and packet caps still apply. Recovery cutoffs, preservation and READY/COMPLETE
proofs are unchanged. Queue statistics report the actual queued span; PTS
rejection reports the attempted raw span.

Native audio timing is sampled by the audio worker and its joined cleanup.
Audio publishes its own presented source-sample mapping and original monotonic
observation time, including during encoded-input gaps. Audio regulation,
resampling and recovery retain their audio-owned timing; video never reads,
projects or waits for those observations. Retired audio source identities cannot
publish into or detach a replacement.

Video anchors its first input PTS to its own monotonic timeline. Scheduling
and diagnostic deadlines use the same scheduling read/time; output submission
deadlines never move behind an earlier successful submission. With stale
dropping enabled, at least three advancing decoded pictures more than 250 ms
late over at least 500 ms enable immediate presentation after bounded decoded
catch-up. This does not re-anchor the timeline or retain an added delay.
Before that fallback, the newest stale decoded picture remains held while
compressed-input admission continues. A newer decoded picture can replace it;
if it remains held for 500 ms, it is presented even without further input.
This bounded grace preserves an isolated late static-screen update.
A picture no more than 250 ms late, or a protected recovery picture, ends that
fallback and clears its evidence. Normal PTS pacing resumes when delivery
catches up; a later stale run needs fresh evidence. No timer manufactures frames
for static screens and no frame-rate estimate is needed. Video timestamps and
local availability alone do not establish network delay or a perfect live edge.
Already submitted Surface deadlines cannot be withdrawn.

Video recovery proof uses usable decoded output in the current video generation,
not an audio observation. Its validated recovery picture remains protected from
stale dropping and catch-up replacement until successful release or retirement.
The existing freshness checks and recovery deadline still apply.
Capability callbacks, decoder-name
queries and discovery logging run outside playback-state transactions; proof,
READY and terminal enqueue ordering remain inside them.

## Framing

All integers are big-endian. Every packet has a 40-byte header:

| Offset | Bytes | Field |
|---|---:|---|
| 0 | 4 | ASCII `SCPY` |
| 4 | 2 | Version 3 |
| 6 | 2 | Packet type |
| 8 | 4 | Payload byte count |
| 12 | 4 | Flags |
| 16 | 8 | Nonnegative session ID |
| 24 | 4 | Track |
| 28 | 4 | Generation |
| 32 | 8 | Signed microsecond PTS |

Control JSON is strict UTF-8: duplicate names, non-integer JSON numbers,
out-of-range signed 32-bit JSON integers, malformed input, and unknown/reserved
packet types fail. Untracked packets use track/generation zero and PTS -1.
Configuration/readiness are tracked but use PTS -1. Media uses positive track
and generation and nonnegative PTS. Limits are 64 KiB control/configuration,
4 MiB video and 256 KiB audio. Negotiated session telemetry STATUS envelopes
are further limited to 8192 original UTF-8 bytes. Media payloads cannot be empty.

Video configuration carries requested `codec`, fixed `width`/`height`, and
canonical Base64 `csd` buffers (Annex B for H.264/H.265). Audio configuration
matches the accepted codec at 48 kHz; RAW is stereo `s16le` with empty CSD.
Canonical OpusHead delay/preroll and AAC AudioSpecificConfig are validated.
PTS, dependencies and codec choices are not rewritten to conceal congestion.

## Fixed-natural rotation extension

Android sender HELLO offers Boolean `videoRotation:true`; a supporting receiver
acknowledges Boolean `videoRotation:true`. Without this capability the unified
sender returns explicit `UNSUPPORTED_CONFIG` before starting capture.

Each video picture's flags contain bit 0 for keyframe and bits 1-2 for clockwise
presentation quarter-turns (0, 90, 180, 270 degrees). Rotation is associated with
that encoded picture's header PTS, including repeat frames. There is **no
separate JSON timestamp envelope**. Encoded payload and encoder raster stay
unchanged through phone rotations.

The sender's GPU samples natural coordinates, including off-center crops, using
Android physical-to-logical conventions. Android routes accepted SDR
(`videoColor` absent) to the existing TextureView path, applying that picture's
rotation and aspect-preserving fitting. Accepted HDR (`videoColor` present)
uses the framework-owned secure SurfaceView directly, never TextureView, and
only supports zero picture rotation. Nonzero HDR picture rotation explicitly
logs/fails `UNSUPPORTED_CONFIG` before decoder input dequeue/queue and output
release rather than silently
ignoring it or converting HDR to SDR. Rotation extension acknowledgement covers
the SDR presentation path; it is not a claim of rotating native HDR output.
The decoder is configured with KEY_ROTATION=0 for every initial format.
SDR rotation layout is asynchronous and latest-only within the current
session/generation. A changed rotation is posted no earlier than its submitted
picture's presentation deadline, without delaying codec submission. UI scheduling
and compositor commits are not atomic with the picture, so layout can lag it.
New session ownership resets geometry to zero; same-session recovery retains it.
Video presentation does not wait for UI layout or frame commit.
Both surfaces remain attached across mode selection; an opaque SDR panel covers
inactive native output, while HDR makes that panel and its TextureView
transparent/non-opaque. MediaCodec retains ownership of HDR buffers/crop.
Codec retirement precedes owned TextureView Surface release; the framework
retains ownership of the HDR holder Surface. Late UI callbacks must
also match the current surface identity; retired destruction/availability
callbacks cannot replace or retire a newer epoch. Presentation callbacks must
still own the live session/generation. On portable displays, automatic Activity
orientation follows the displayed aspect and explicit orientation wins. Decoder
setup/recovery retains the last picture rotation and does not update automatic
orientation until the new generation supplies presentation metadata; the
unrotated codec raster is not a new portrait/landscape instruction. Android
TV and Leanback receivers keep their startup window axis; declared landscape-only
or portrait-only displays use their supported axis in all receiver orientation
modes, taking precedence over the TV default. Picture rotation and
aspect-preserving fitting remain unchanged. Teardown restores the prior Activity
policy in both cases.

The experimental child-SurfaceControl bridge was removed after landscape
rendering went black. Its oracle transposed compositor matrix fields:
[RequestedLayerState](https://android.googlesource.com/platform/frameworks/native/+/android-15.0.0_r1/services/surfaceflinger/FrontEnd/RequestedLayerState.cpp)
applies `set(dsdx,dtdy,dtdx,dsdy)`, and
[Transform](https://android.googlesource.com/platform/frameworks/native/+/android-15.0.0_r1/libs/ui/Transform.cpp)
maps `x'=dsdx*x+dtdy*y`, `y'=dtdx*x+dsdy*y`.
The former 270-degree configuration mapped 1080x1920 into
`[-1920,1080,0,2160]`, entirely outside a 1920x1080 parent. Earlier rectangle
tests therefore provided false confidence, not actual pixel evidence.

Current Windows receiver source supports this extension: HELLO acknowledges true
only for a Boolean true offer and a rotation-capable playback factory. Absent or
false offers and noncapable playback do not negotiate it; nonBoolean offers are
rejected. Wire accepts video flags 0..7, but after media token attachment the
receiver rejects flags above 1 with `PROTOCOL` unless rotation was negotiated.
Reserved video bits and any flags on other packet types remain invalid.
Do not remove the required capability check or silently fall back for old peers.
Windows-to-Android frames without rotation bits legitimately present at zero.

## Evidence

Rotation geometry regressions cover 0/90/180/270 degrees, all four mapped
corners, fixed projector and portable window sizes, cropped/noncropped natural
rasters, and landscape/portrait/landscape reconfiguration. The manually gated
synthetic rendering diagnostic uses the same SDR TextureView path
(an isolated non-secure fixture window permits PixelCopy). It is not an HDR
surface test. Passing unit geometry/route tests alone does not establish physical projector
rendering or HDR emission; the literal-frame diagnostic and actual projector
portrait/landscape retest remain required when an idle, authorized target is
available.

`fixtures/windows-v3-*.hex` were produced and decoded by the actual Windows
protocol source with `tools/WindowsProtocolCheck`, not handwritten packet mocks.
The 18 fixtures retain the original eight and add sender/receiver rotation HELLOs
and all four key/nonkey orientations. Android cross-engine tests consume those
same bytes through both real Android Wire engines. The helper's 204 protocol/shared-helper
cases include strict Windows writer/reader flag rejection and actual
ReceiverServer loopback sessions with explicitly fake/headless playback.
They cover every absent/false/true offer versus supported/unsupported factory,
malformed offers, both token-attached media sockets for video-only sessions,
readiness, equal PTS, generation changes, unnegotiated rejection and STOP/cleanup.
It also verifies a rotation-capable headless factory declines a valid recovery
v1 offer rather than acknowledging playback recovery it does not implement.
Shared recovery helper checks match Android's PCM 120 ms packet boundary,
malformed Opus duration checks, AAC ceiling preroll, PCM sample trim and exact
first/subsequent continuity rules.
These establish framing/lifecycle behavior, **not native/GPU playback or live
Android-to-Windows hardware media acceptance**, which remains unverified.

## Optional independent track recovery v2

This extension is independent of rotation. The sender offers and the receiver
explicitly acknowledges **both** Boolean `streamRecovery:true` and integer
`streamRecoveryVersion:2` in their control HELLOs. NonBoolean capabilities,
noninteger/nonpositive revisions are protocol errors. Absent/false capability,
missing revision or an unsupported positive offer revision does not negotiate
recovery. A sender rejects a true ACK with a missing/incompatible revision.
Revision 1's shared recovery and the unfrozen prototype are not fallbacks.
Windows v0.1.15 does not acknowledge recovery; its strict congestion behavior
remains unchanged. Receipt of a generic STATUS is never an ACK.

### Ownership, messages and acknowledgements

All recovery STATUS packets belong to the currently accepted control session:
header track/generation zero, PTS -1, flags zero. Required JSON fields are
`state` (at most 80 characters), `message` (at most 2048 characters) and
`track` (1 for video, 2 for enabled audio), and `generation` (that track's current
wire generation, positive signed int32).

| Direction | `state` | Additional required fields |
|---|---|---|
| Receiver to sender | `stream-recovery-request` | None |
| Receiver to sender | `stream-recovery-key` | Video only: `keyPtsUs` |
| Receiver to sender | `stream-recovery-complete` | Video: `keyPtsUs`; audio: `audioPtsUs`, never both |

Timestamp values are **canonical nonnegative decimal strings** in signed int64
range: `"0"` or a nonzero leading digit followed by digits, without whitespace,
sign, leading zero, exponent or fraction. They are not JSON numbers. Windows'
signed-int32 validation still applies to every JSON number, including extras.
No packet type or flag bit changes.

The accepted session ID, track and sequential wire generation identify the recovery
transaction; no additional request ID is needed. Invalid/future generations
fail; well-formed stale generations are ignored. Requests are coalesced while
waiting for that track's READY, and repeated old-generation requests cannot start another
reset after the sender advances generation. A new current-generation pressure
request while waiting for source/proof/completion can retire only that track's attempt.
Video KEY and COMPLETE match the exact sent random-access picture PTS; COMPLETE
follows KEY without waiting for audio. Audio COMPLETE proves actual source-sample
submission at/after its own cutoff, with no video key field or dependency.
Matching duplicate proofs are idempotent; conflicting proofs fail. Duplicate STREAM_READY
is a protocol error, not permission to re-enable an epoch.
Audio completion must additionally belong to an actual successfully written
packet's source interval in its current generation, after cutoff trimming.
End timestamps are exclusive. Queued/not-started packets, holes between sent
intervals and impossible future timestamps are not proof of output. A matching
proof racing the completion of its in-flight write is retained without clearing
the original deadline, and completed only after that write succeeds.
Already-written eligibility intervals are coalesced without filling timestamp
holes, and capped at 4096 disjoint intervals per attempt. Exceeding that bound
reports capacity pressure and retries only audio under its original deadline,
rather than accepting guessed proofs or prematurely terminating healthy video.

### Ordered retirement and random access

Receiver admission is nonblocking when negotiated: keep reading/validating
complete framed packets and discard the obsolete epoch, even during slow native
retirement. Sender pressure can initiate the same recovery. Drop only unsent
complete obsolete media chains, never an in-flight frame. This applies to
**all** packet types, including Ping/Pong/STATUS/configuration: each TCP lane has
one serialized writer. Finish its started frame before another frame or Stop;
if a write/deadline fails, retire the socket/session, never reuse a partial frame.
Unsent terminal cleanup may discard pending control/media; started control writes
remain ordered ahead of Stop/SESSION_END. Per-write deadlines remain 10 seconds.

The sender drains capture without changing its encoder/quality/raster, advances
only the affected track's wire generation, and sends cached STREAM_CONFIG behind
that lane's completing old packet. The other lane's queued/in-flight packets,
generation, decoder and output remain unchanged. Each lane's TCP ordering is its
own retirement barrier. The receiver reconstructs only the affected output on
its playback worker and sends READY after real initialization from valid CSD.
Workers retain their session lifecycle, while video scheduling uses a separate
video-owned monotonic timeline. Video operations do not anchor, trim or reset
audio timing.
Reset construction/retirement is serialized per track. The one-second reset
cooldown is scheduled, not slept on a shared worker: neither a cooling track nor
a slow native reset blocks the other track's recovery. Superseded pending resets
are cancelled and still check the live session/generation before touching output.
Stop cancels pending cooldowns, halts installed workers and waits for both track
operations before final retirement; native joins stay outside the playback state
lock and video lifetime gate.
Every accepted dual-track cast has negotiated independent video timing. Each
track may initialize and admit media without waiting for the other track's
initial READY; there is no all-tracks startup barrier. Initial audio retains
bounded codec preroll, and the existing per-track and session deadlines apply.
`fixtures/track-lifecycle.json` illustrates this negotiated dual-track mode
with the relevant recovery and clock HELLO offer/acknowledgement fields: video
admits media before audio READY, and audio continues during video generation
replacement. Its assertions cover track admission, not codec decodability or
actual presentation.
Video KEY/COMPLETE proves the current video generation without reading or
waiting for an audio observation. Audio startup and recovery use their own
source/output timing; audio availability or recovery never gates video
presentation. A single-track cast has no other enabled track to wait for.

After video is READY, request a hardware sync frame, retrying no
faster than every 500 ms. READY and periodic retries share one per-incarnation
atomic request claim, including the initial request in that interval; a fresh
incarnation starts a fresh request history. Suppress stale/dependent video until a verified fresh
random-access picture: original PTS at/after video READY,
and at most 250 ms old at admission. H.264 requires IDR, H.265 IRAP 16..21, AV1 a
shown key frame (not show-existing/intra-only). Flags alone are insufficient.
Cached CSD must match any embedded parameter/sequence headers; an unannounced
change fails. An announced encoder configuration change is serialized as another
sequential generation, retaining the same unresolved deadline. Decoder-reported
visible raster, including alignment crop, must match that configuration.
Picture PTS and rotation remain associated unchanged through decode/presentation.
Future decoded pictures are released at their video-PTS deadline on the
video-owned monotonic timeline; pictures already due remain immediate.
Catch-up replaces a held decoded picture only while its deadline is strictly
past, checking the timeline again for each replacement. Future and exactly-due
pictures are scheduled rather than replaced. Each worker step replaces at most
eight pictures; timed Surface release does not wait for presentation or enlarge
the existing compressed queue or decoded-picture ownership bounds. A validated
decoded recovery picture is protected from stale dropping and catch-up replacement
until its successful output release; later pictures follow ordinary stale policy.

Allow dependent video after the verified key so the decoder can produce output.
KEY acknowledges usable decoded output at/after that key, not merely admission.
Catch-up discards replaceable pictures only after decode; compressed dependencies
are still consumed. The newest stale decoded picture has the bounded presentation
grace described above, and validated recovery pictures retain release protection.
A late decoded key
can be followed by usable dependent output without resetting healthy audio.
KEY proof is validated by the live generation and exact sent key PTS, not its
wall-clock age at sender receipt. Legitimate network/decode/control-return delay
does not invalidate a key that met source freshness at admission. KEY and
COMPLETE still cannot arrive at or after that track's first-unresolved deadline.

### Audio resynchronization

Audio recovery advances the audio wire generation, leaving video unchanged.
Its cached STREAM_CONFIG additionally requires canonical int64-string
`recoveryPtsUs`: the sender's current source time plus codec preroll. The format
must match the accepted audio configuration; a format change requires a new
session. Initial configuration has no recovery cutoff.
New native audio gets a fresh decoder/resampler/output epoch while preserving
audio's own source/output accounting. Video never advances or rewrites the audio
recovery anchor, and audio recovery does not wait for video. Recovery trimming
uses the sender cutoff and audio-owned presentation evidence.
Original packet PTS/bytes are never retimed. Opus pre-skip is initial-only.
Only recovering audio is held in its bounded mux while awaiting audio READY
and its own preroll coverage. Healthy audio is never held for a video proof.

Retain enough **duration-aware** prefix around `recoveryPtsUs` for PCM (zero preroll), Opus
(negotiated 80 ms), or AAC-LC (one 960/1024-sample AU). Derive Opus durations from
TOC (including 60/120 ms packets), AAC from ASC and PCM from aligned sample count.
Release compressed audio only with contiguous preroll coverage (one sample of
timestamp rounding tolerance) and a packet extending past the audio cutoff. If audio has
not arrived or has not yet reached that cutoff, continue bounded buffering under the
original deadline. Do not reset just because 250 ms of wall-clock time elapsed.
A present AAC prefix starting after its required preroll start or a known gap in
that monotonic prefix requires a new bounded attempt. RAW has no decoder
dependency: after delayed READY, select the newest retained complete PCM packet,
retiring the older unsent PCM prefix without changing the configured cutoff.
Use the available source timestamps, not an assumed receiver clock offset.
A straddling packet keeps its original PTS/bytes for receiver-side sample
trimming. A suffix starting more than 250 ms after the
original cutoff is not loss evidence and must not restart the generation.
The signaled cutoff remains unchanged as a lower bound, not a required exact
start; existing recovery-v2 receivers already trim to their continuing clock and
accept later source samples, so this needs no new wire field or revision.
Completion still requires an actually written source interval in that generation,
not the skipped prefix, a hole, or the exclusive end of a packet; fresh selection
does not extend the original unresolved deadline or enlarge either queue.
Opus source PTS may move backward, so an apparent prefix
gap is WAITING, not proof that the source window is LOST. Coverage is checked
in original admission order, not as a reordered interval union; an unproven
Opus prefix remains bounded by the existing caps and original deadline.
Queue limits do not grow to retain an obsolete source window.
Local cap-pressure eviction of a packet intersecting the selected cutoff's required
Opus decode window is explicit loss evidence, not an inference from PTS order.
The removed decode-chain packet is the evidence even if later equal/reversed
intervals cover the same timestamps; do not reconstruct that chain by sorting
or an interval union.
Latch that evidence for the selected cutoff until coverage is checked; then retry only audio
under the original deadline. Evictions ending at/before the preroll start do not
count. Clear the evidence when retiring the attempt, and collect fresh preroll
before selecting the next audio cutoff. No packet reordering is allowed.
Discard packets whose **end** is at/before the preroll window, not just by
start PTS. Decode retained Opus/AAC packets in order to preserve overlap/state,
then discard decoded samples strictly before the audio cutoff. Before admitting
the first retained packet, the receiver may advance the cutoff to its continuing
clock and discard an obsolete complete prefix before that new preroll window.
Once decoding begins, preserve compressed admission order. Pending decoded
startup PCM is retrimmed against the current clock, so delayed startup never
rewinds the healthy video timeline or fails merely because audio became stale.
While a recovery start is future-dated, the Android receiver may retain decoded
source slices and continue decoding in admission order. Before decoding another
slice for retention, it reserves room for up to 120 ms of decoded PCM. Encoded
queue bytes, retained decoded bytes and this temporary reservation share the
1 MiB audio input cap; the encoded packet-count/PTS limits and the
256 retained-slice limit also remain in force. If there is no room, decoding
pauses while output and startup/deadline checks continue. Subsequent admission
pressure requests audio-only recovery rather than failing the session; if an
encoded queue prevents a reservation and no retained slice can reach a start
deadline, the receiver requests the same track-local recovery without waiting
for another packet. A repeated request does not extend the unresolved deadline.
Trim PCM on sample-frame
boundaries, including packets straddling the cutoff. Initial pre-skip is not
reapplied during resets. The preroll is intentionally inaudible (80 ms for Opus,
one AU for AAC, plus the straddling prefix); the whole retired backlog is skipped,
not synthesized as silence. Normal small underrun handling remains unchanged.
Android applies bounded FFmpeg compensation after source-domain trimming.
Filter lookahead and converted frame ratios retain their original source spans;
completion/presentation use mapped source timestamps, not nominal output-frame
counts. Each retired native audio epoch releases its resampler, and the next
starts with fresh filter state at the new audio wire generation.
During recovery draining and startup catch-up Android pauses decoding at its
decoded-FIFO target while continuing output servicing and the no-progress check,
including after the first source submission. Recovery samples that survive
source-time trimming are not discarded to enforce the normal FIFO limit, even
when a single 120 ms packet exceeds that limit. The temporary preserved FIFO is
bounded separately to the 50 ms target plus one bounded resampler output batch
(6,161 frames at 48 kHz); input retention remains under the 1 MiB cap. Encoded dependencies and
retained slices stay in order when the native ring is full. Catch-up ends after
the encoded queue drains and one target's worth of original source audio has
actually been presented. At an encoded-queue empty observation under the
admission lock, Opus/PCM mark the end of the recovery source history. They
return to normal trimming only once that history has been mapped through the
resampler and its source units submitted. Newer decoded FIFO contents and filter
lookahead need not become empty. AAC also marks the latest submitted
input at such an observation, but an empty queue or unavailable output is not
a codec drain proof. It waits for both a later input and a later decoded output
past that input boundary by more than the greater of 120 ms and 1024 source
samples (up to 128 ms at 8 kHz), then maps and submits all preceding source spans,
including decoded slices still awaiting resampling, before returning to normal
trimming. Decoded output remains
timestamp ordered. If no such later audio arrives, preservation remains bounded
and no drain is inferred. Compensation, network admission and their bounds
remain in force.

Audio COMPLETE proves actual source-audio sample submission (not inserted
silence), with its sample-aligned original `audioPtsUs` at/after the audio cutoff.
There is no key-relative 250 ms A/V failure rule. Temporary offsets are resolved
by stale decoded-data trimming and source-time scheduling, not shared resets.
With stale dropping enabled, at least three advancing decoded pictures more than
250 ms late across 500 ms, or one stale picture held for 500 ms, enable immediate
presentation after bounded catch-up without shifting the original video timeline. The
fallback ends when delivery is no more than 250 ms late or a protected recovery
picture is presented. Recovery pictures retain their release protection;
audio timing and track deadlines are unchanged.
The sender clears only that track's unresolved deadline after its matching proof.
This is admission/startup resynchronization, not permission to skip compressed
dependencies within a retained epoch. Long-idle/no-fresh-media recovery still
times out; disabled audio does not wait for an audio proof.

### Bounds, Stop and failures

Each track has a **10-second deadline anchored to its first unresolved recovery**
covering reset/cooldown, READY and usable source output. Initial
negotiated startup is also bounded. Repeated reset/config/READY/key/request
events cannot extend it. One track's completion never resets the other's deadline.
Recovery is excluded from the generic absolute setup-phase deadline; its
track-local deadlines and control-read/write liveness checks still apply.
Audio recovery before first playback explicitly uses its own recovery startup
state: video completion cannot restore the initial three-second timeout, and
fresh audio is governed by its own cutoff and source/output measurements. Video
cannot advance or re-anchor audio timing. Its independent monotonic timeline
remains the default and fallback for
[optional audio-led presentation](#optional-audio-led-presentation); startup
and recovery proof do not wait for the other track. Neither track's completion
changes the other's deadline.
Native resets are spaced at least one second apart per track;
sync requests at least 500 ms apart. These are rate limits, not new deadlines.
Track generation exhaustion at signed-int32 maximum is fatal, never wraparound.
Sender queue byte limits are track-local: video 8 MiB and audio 512 KiB.
Their aggregate queued-media bound is 8.5 MiB; neither
lane borrows the other's capacity. Existing PTS/count caps, independent
heartbeats and socket deadlines remain. Sender configuration queues also have
separate per-track limits of 64 records and 256 KiB; the control queue has its
own 64-record and 256 KiB budget. Configuration pressure on one track cannot
consume the sibling's or control lane's queue budget.

Stop serializes resource retirement with reconstruction. Every worker install,
failure/proof callback and READY must still own its accepted session and current
track generation/audio epoch; retired completions cannot revive or poison a
new epoch. Current codec/output failures remain fatal, not success-shaped READY.
Pending Stop cannot start new audio, and SESSION_END follows retirement.
Successful in-flight writes finishing after Stop or capture retirement do not
feed recovery proofs or recheck recovery deadlines. Actual transport-write
failures retain their existing error/teardown handling.
Audio-format changes require a new capture session. A successful recovery keeps
the session/presentation lease; no shared, software, codec, quality or audio fallback.
Fatal errors mean a required stream cannot recover, a current decoder/output
fails, or the transport/protocol is broken; A/V mismatch by itself is not fatal.

The real TCP recovery tests use fake codecs/output; they establish bounded
protocol/worker behavior, not native hardware recovery or live Windows casting.
Prior art consulted: scrcpy
[`demuxer.c`](https://github.com/Genymobile/scrcpy/blob/a60891aea193d92e7e5c3942700eca63f9d19a5f/app/src/demuxer.c),
[`decoder.c`](https://github.com/Genymobile/scrcpy/blob/a60891aea193d92e7e5c3942700eca63f9d19a5f/app/src/decoder.c)
and [`frame_buffer.c`](https://github.com/Genymobile/scrcpy/blob/a60891aea193d92e7e5c3942700eca63f9d19a5f/app/src/frame_buffer.c).
Independent demux/decode and latest-decoded-frame replacement are useful models;
this bounded negotiated recovery contract is not claimed to be scrcpy's policy.
