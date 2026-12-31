# RedrainCast for Android

One native Android app for **Send** or **Receive**, with one active role at a time.
Display name: **RedrainCast**. Application ID: `dev.redrain.cast`.
Debug builds use the **RedrainCast Debug** label and DEV-badged launcher icon
and Android TV banner; release launcher artwork is unchanged.
Android 11/API 30 or later is required for the unified capture/hardware-codec
policy; there is no migration from the retired applications.

## Use

The receiver first listens on TCP port 54321. If that bind fails, it requests
an available port from the OS; the displayed and discovered endpoints use the
port actually assigned.

The receiver lists IPv4 addresses first, followed by IPv6 addresses. IPv6
endpoints are bracketed, including any interface scope, when copied with a port.
The list hides IPv6 link-local addresses, known software interfaces,
Android-reported VPN and IMS-only interfaces, and unusable special-purpose IPv4
addresses (including the non-routed 192.0.0.0/29 IPv4 continuity prefix).
It retains usable special-purpose addresses and Wi-Fi, Ethernet and cellular
INTERNET candidates. Interface capabilities are refreshed while listening;
unmatched interfaces or incomplete Android network information fall back to
the previous interface filter, and incomplete information is logged. This
best-effort filter does not guarantee reachability, detect carrier NAT or identify
every vendor-specific virtual interface. It does not change listener binding.
IPv6 temporary addresses are hidden only when Android reports a usable
non-temporary address on the same interface with the same scope and network
prefix; otherwise they remain visible. Missing or conflicting address metadata
is not guessed. Android's public link information may omit stacked interfaces.
Deprecated IPv6 addresses remain valid destinations; optimistic DAD addresses
can also receive. Neither is rejected merely because it is not a preferred
source address. Failed DAD and non-optimistic tentative addresses are never
used to replace temporary candidates.
Receiver startup logs distinguish the actual socket bind from enumerated local
address candidates and the filtered display list; candidates are not reachability
proofs. These logs contain IP addresses.
Startup logs use a bounded diagnostic queue and may be truncated.

**Troubleshooting:** For symptoms, automatic sender reports, consented live v2
collection, and interpreting logs and metrics, see the
[troubleshooting runbook](TROUBLESHOOTING.md). Automatic telemetry and live
LAN diagnostics are separate; both carry sensitive metadata. Casting and live
diagnostics are unauthenticated and unencrypted: use a trusted LAN and VPN.
For explicitly opted-in debug receiver media capture, see
[private incoming audio (PCM WAV)](tools/PRIVATE_AUDIO_CAPTURE.md) and
[private incoming video](tools/PRIVATE_VIDEO_CAPTURE.md).
For a text-only convention for discussing processing stages and queues, see
[media pipeline notation](tools/MEDIA_PIPELINE_NOTATION.md).

**Available live records:** Save **Allow unpaired LAN / VPN diagnostics** on the
sender, then use the LAN collector. The sender proxies receiver records over
the cast control session using `LIVE_RECORD_FETCH`; no receiver opt-in is
required. See the [live diagnostics collector guide](tools/LIVE-SUMMARY.md).

**Experimental active-cast live-summary v1 is not available in the app.**
Its draft13-derived wire, bounded lifecycle, probe-policy and collector
components are used only by tests and isolated fixtures, not wired into production
casts. In those fixtures, live-only listeners and discovery require separate process-only
collection permission and an explicitly selected verified permitted network.
Ordinary casts do not probe or offer v1 capability. Public Android raw-FD binding,
exclusive-interface behavior and cross-platform operation require platform
verification; existing v2 is not a v1 fallback.
All v1 evidence is explicitly incomplete, even with confirmed
terminals. In the fixture, an opted-in probe can delay/fail legacy startup, and
a forged UDP positive or unrelated service can cause an offer that breaks a legacy cast.
Fixture probe opt-in is a separate explicit choice for each cast, not process-only
collection consent. It constructs only the control socket on an explicitly
selected verified permitted Android Network before connecting; media retains
ordinary routing. Cross-network behavior is unvalidated, and revocation does
not reroute a connected cast. Fixture collection shows active/inactive state and
discloses reachable collectors and externally controlled file retention.
Collector discovery can be silent for at least 250 ms after an interface
assignment; silence is unknown and does not trigger an automatic retry. See the
[live-summary tooling and validation limits](tools/LIVE-SUMMARY.md).
The Android-only `testIdentity:1` revision adds read-only preattach inspection
and conditional ATTACH tied to both admitted owners. Confirm the current identity
locally on both intended phones; network-supplied IDs alone do not authenticate
them. The production collector remains hard-gated; a
[separate explicitly authorized Android-pair test entry](tools/LIVE-SUMMARY.md#isolated-two-android-device-test-entry-not-production-activation)
uses bound sockets and two locally confirmed identity snapshots. It does not
install, start casts, or establish physical-device/platform validation.
This revision is not frozen draft13/Windows agreement.
An [opt-in native instrumentation runbook](tools/LIVE-SUMMARY.md#android-native-network-instrumentation-device-execution-still-pending)
describes the exact future two-idle-phone setup and bounded real-FD/UDP assertions;
local compilation is not a device result.

**Playback statistics (default off):** Settings on the sending Android device
has **Show playback statistics on receiver (next cast)** at the bottom of
**Advanced**, with a diagnostic-use hint. Save it before starting
the next cast. Updated Android/Windows receivers negotiate this optional v1
feature; an older receiver continues casting without the overlay and the sender
retains a nonfatal unavailable notice. Old senders never activate it.
The display-only translucent overlay stays above receiver video/fullscreen,
uses 16sp text on larger windows and dense 10sp diagnostic text on phones,
refreshing cached typed counters once per second.
The receiver samples on a dedicated statistics executor, reading published
immutable queue/control/decoder observations rather than playback or native-output
locks. The overlay and full diagnostic grid draw into their own secure translucent
surfaces on dedicated rendering loopers, independently of video callbacks and the
player's main UI looper. A stalled decoder, audio output, video surface, or foreground
activity pause does not stop their refresh. Missing observations show N/A; audio
observations older than one second are unavailable, and a snapshot older than
2.5 seconds is explicitly stale with live rates suppressed. During a temporary
missing or invalid snapshot, the grid remains visible with
unavailable values rather than showing the previous session or generation.
Replaced media workers also start new output-rate baselines.
The footer shows State and the device's Android release (not its API level).
Stopping/backgrounding
the activity or ending/disabling statistics retires rendering and sampling. Android
still controls surface lifetime, scrolling/dialog controls and window changes;
no panel can render while the OS suspends the process or removes its surface.
Each renderer owns a new SurfaceControl child and its own producer, using public
Android APIs rather than a parcel alias of the holder's producer. The secure
SurfaceView is only a placement/clipping anchor: rendering never accesses its
holder Surface. On stop, resize or destruction, the UI queues an atomic child
hide/detach transaction before the callback returns, without taking the drawing
Surface's lock or waiting for compositor presentation. The worker
releases its producer and control after its active draw returns. A late submission
can only reach the detached child, not a recreated anchor or a new renderer.
An indefinitely hung native call still retains its retired worker and resources;
there is no claim of forcibly cancelling it. Setup failures release unused handles.
Detached table Views belong exclusively to the rendering looper; attached layout
remains on the main UI thread.
Independent secure rendering requires Android 12/API 31 or later and an actual
`FLAG_SECURE` host window, where secure ancestor protection applies to child layers.
`SurfaceView.setSecure` alone does not secure children of its public container.
The panel binds the actual owning Window through a `StatisticsWindowProtection`,
not merely an Activity obtained from its Context. Its constructor is private and
its shared factory is app-internal. The owner must register while the Window is
initially secure and not yet attached. The Activity registers during creation;
the dialog registers before showing. Registering after attachment, starting with
an insecure Window, or previously clearing its secure flag cannot grant a
statistics capability. Re-adding `FLAG_SECURE` later is not proof that WMS has
already secured the compositor ancestor.

Before any producer allocation, the owner retains protection with a separate
retirement token for each child, including every resize/recreated generation.
Both receiver Activity flag-clear paths use the owner's veto; the diagnostics
dialog never requests removal of its secure flag. On API 33+, an actual public
transaction committed listener acknowledges the atomic hide/detach. An explicit
owner request to clear the flag is deferred until every token is acknowledged,
without waiting on the UI or drawing thread. A detached, hidden child's hung
producer cannot reparent or show itself. On API 31/32 there is no public Java
commit listener, so protection lasts until Window destruction. Missing commit
acknowledgements or uncertain allocation failures also retain protection; there
is no timeout that declassifies a potentially visible layer.

Switching to sending while protection is retained shows a resource-backed notice
that this app's own window remains excluded from capture until safe retirement,
or for the entire Window lifetime where confirmation is unavailable. Sharing
other applications remains available. After a clear request, no new producer can
start until receiving resumes and the owner cancels the deferred clear. Late
retirement acknowledgements cannot clear that restored receiver protection.
Cancellation never reverses an actual declassification: the same Window cannot
regain statistics eligibility after its secure flag was cleared.
New Window instances have their own ownership state.
If recreation preserves a Window, its existing protection owner and declassification
history remain authoritative; recreating an Activity cannot requalify that Window.
An Activity window declassified for sending cannot itself host statistics when
switching back to receiving. A new
PhoneWindow wrapping already attached preserved decor is likewise rejected,
because its initial secure ancestry cannot be established. On API 31+, these
cases use a fresh, initially secure `TYPE_APPLICATION_PANEL` Dialog instead.
This transparent, non-modal window is neither focusable nor touchable, needs no
overlay permission, and uses the same independent child-surface renderer. Its
position and size follow the inline anchor in the parent window's coordinates,
including content insets, rotation and multiwindow relayout. It remains below
separate modal diagnostics windows. Stopping, disabling or destroying the host
retires its producer and dismisses the panel; temporary player UI pause does not.
Missing parent tokens and failed attachment explicitly report unavailability
and log failures, never allocate into an untrusted Activity window.

This is an explicit app-only ownership invariant: all host flag-removal requests
must use the protection owner, including future direct WindowManager updates.
Arbitrary raw Window mutations outside that contract are not intercepted or
claimed safe. Hosts unable to maintain this lifetime contract must not bind an
owner and show the explicit unavailable state. There is no Window.Callback
wrapper, flag restoration, or claim that queuing hide/detach commits before WMS
removes a flag. `Window.setFlags` dispatches its callback before the normal WMS
update, but that is not cross-client compositor commit ordering. Public Java
transaction committed listeners require API 33 and do not prevent bypassed host
updates. They supply a real acknowledgement for retirement, not protection
against arbitrary host mutations. The API 31/32 policy does not depend on
asynchronous transaction ordering at all.
A newly allocated child stays hidden until host security is revalidated.
A dialog or future Presentation must bind its own lifetime-secure Window; a secure
Activity does not authorize another window. On Android 11/API 30, statistics show
the explicit unavailable state and log the compatibility reason instead of using
an insecure child or a main-looper-dependent fallback. Casting remains available.
API 29 is below the application's minimum SDK and cannot install it.
Child placement, crop, transform and relative Z-order inherit from the anchor;
the anchor is above receiver video, and resize/orientation changes create a fresh
correctly sized producer rather than modifying one that may still be drawing.
This follows the public SurfaceControl hierarchy contract and Android 12's
recursive secure-ancestor handling, not a private API or a secure SurfaceView's
otherwise unrelated buffer flag.
Host tests exercise the production lifecycle with injected owned targets, native
bitmap rendering, blocked teardown, resize/recreation, actual window binding,
owner-vetoed/deferred policy removal, every-token acknowledgement, initial secure
capability checks, callback non-interference, startup failures and late callback fencing.
`StatisticsSurfaceOwnershipTest` in `androidTest` retains the real Binder parcel
round-trip regression and tests owned SurfaceControl drawing across actual anchor
destruction/replacement and API 33+ compositor retirement acknowledgement. These
instrumentation tests are compiled and packaged,
not executed during host-only validation; host bitmaps do not prove compositor
placement or capture protection on a device.
Phone mode retains the full
metrics rather than replacing them with a six-row summary. It uses measured,
content-sized short labels, shared units and tighter spacing; the landscape
panel is bounded to 65% of the player width. At the Galaxy-sized test viewport
and 115% font scaling it covers less than half the screen area in either
orientation. It respects system font scaling, without altering phone settings
or automatically shrinking fonts to force a fit.
Hold the receiving video for **Full playback diagnostics**, or open that action
under Settings > Advanced. The separate diagnostics view scrolls to retain every
metric on smaller viewports or larger accessibility font settings. It is unavailable
until receiver statistics are actually selected and active; it never enables a
cast or changes the sender preference.
Larger windows keep the full aligned panel: four equal KPI cells, three equal
current-generation totals with labels above numbers, VIDEO STREAM and AUDIO &
SYNC label/value grids, and the connection/queue table. Numeric cells align to
the right instead of padding strings. The full diagnostics view uses this same
grid, stacking sections where needed, with a reachable footer rather than
compressing text into the viewport.
It distinguishes requested FPS/bitrate from measured payload and actual rendered
frames, encoded queues from decoded PCM/device padding, and played source audio
from the device clock. Video scheduling and audio playback use independent
monotonic timelines; statistics report each track separately. Renderer skips
are not network packet loss. Unavailable metrics show N/A. Measured audio
bitrate is displayed in kbps (one decimal); measured and configured video
bitrates remain in Mbps.
The main video section separates **Encoded size** and **Display mode**
(**Display px** in the compact panel).
Render target is kept only in Full playback diagnostics: it is N/A on the
current video paths because their final compositor buffer dimensions are
not measured; encoded/view/mode sizes are never substituted for that
measurement. Display mode is the attached
display's reported active Android mode dimensions, in that mode's orientation,
not proof of native optical projection or physical scanout. **Display refresh**
(**Display Hz** compact) is that mode's reported nominal refresh rate, not
instantaneous VRR, physical scanout or video FPS; unavailable values are N/A.
The foreground refresh and visible statistics recheck the attached display as
well as display change events.
App view size is
available separately in Full playback diagnostics and is not labeled as rendered
resolution. The session-wide State remains in the footer. Video generation and
Scheduled frames appear in Video stream; Audio instance and Device played appear
in Audio. Audio instance is the local audio counter, not a protocol generation.
Device played is the cumulative device duration in seconds (one decimal),
including device silence rather than only source audio.
PCM buffer / target shows decoded PCM milliseconds as `current (peak) / target`,
including equal peaks. The peak covers actual buffer increases during the panel
sampling interval, including occupancy at its boundaries; the adaptive target is
not the buffer's hard capacity. On narrow panels the value may show only
`peak / target`; accessibility retains the complete value.
Arrival jitter (Jitter in compact panels) shows receiver arrival timing variation
after accounting for source PTS cadence, in milliseconds (one decimal), as
`current (maximum) ms`. The maximum covers up to the preceding 30 seconds of
once-per-second statistics samples collected while the panel is visible, not
subsecond peaks. Opening or reopening the panel starts a new history; earlier
samples are not available. Missing audio statistics or a recent valid pair show
N/A; a valid zero measurement shows `0.0 (0.0) ms`. The history also resets with
a new session, audio instance, codec or player.
Inserted silence and Discarded PCM show cumulative milliseconds plus the last
positive 1-Hz increase, e.g. `470.0 (last +5.0) ms`. Zero samples retain that
increase independently for each field; before the first positive increase it is
`(last N/A)`, and absent/stale audio is N/A. Positive increases below 0.1 ms
show `+<0.1`. A new session/audio instance/owner/codec or counter regression
clears the history. Compact panels use their `Silence ms`/`Discard ms` captions
for the unit and retain a space before `(`. If necessary, they omit `last` while
retaining both figures; accessibility retains the complete value.
Each track's counter discontinuity, recovery, or epoch change invalidates only
that track's rolling measurement baseline. The incoming-session transition
closes any idle full diagnostics dialog before playback starts.
Media Last activity is the age of the last received packet, not oldest queue age.
Queues contain waiting packets only, excluding dequeued codec work. The table
title is **CONNECTIONS & QUEUES — current (peak) / ceiling**. Video and Audio
show `Packets` (waiting encoded packets), `Size` (queued encoded bytes plus
retained input bytes), and `Span` (waiting packet-start PTS range) over the
preceding 1-second panel interval. Peaks are always shown, including when equal
to current; the maxima are independent and include retained reservation/release
changes. Examples: `0 (3) / 256`, `0.0 (8.0) / 512.0 KiB`, `0.0 (11.0) / 500.0 ms`;
an empty queue shows `0 (0) / 256`, `0.0 (0.0) / 512.0 KiB`, `0.0 (0.0) / 500.0 ms`.
Retained decoded recovery bytes are a subset of retained input, not counted twice.
Audio's temporary reservation conservatively covers up to 120 ms PCM; normal PCM
output is not part of the cap, and video native decoder buffers are not tracked.
RTT hides without a control sample and reappears when available; media RTT is
`—` and Control is `N/A` if the column is visible for another reason.
Last admission pressure is shown
separately and distinguishes rejected from transient pressure; an incoming
packet is never counted as queued unless admitted.
Android's actual MediaCodec-rendered
Presented values differ from Windows' accepted presentation API calls; neither
claims screen scanout. Android does not display Playback epoch or Occluded
because it has no equivalent lifetime/occlusion signal. Android labels/order/units are tested
against `protocol/fixtures/playback-statistics-display.json`.
Local display contract v2 adds **Stream range**, **Profile / depth**, and
**Output** immediately after Codec; the network contract is unchanged.
Stream range separates validated incoming HDR10 from the decoder's reported
transfer (PQ/BT.709). Missing SDR color evidence is N/A, not assumed SDR.
Profile comes from the decoder output format; depth is shown only for explicit
decoded YUV component formats (8-bit or P010 10-bit). An opaque Surface does
not establish depth, even with a Main 10 profile.
Output is cached only after a matching MediaCodec frame-rendered callback for
the submitted picture's validated output format. **HDR output** means the
BT2020/PQ/limited direct Surface path, not physical HDR emission, display-wire
protocol or an OEM HDR switch. Capabilities and negotiated HDR alone cannot
establish it. The optional tone-map request has no independent runtime mapping
proof, so it does not report **SDR (tone-mapped)**. Missing evidence stays N/A.
Metadata is cached on decoder/output events, never queried on the 1-Hz refresh;
retired players and unmatched callbacks cannot publish old presentation paths.
The copied Windows comparison manifest is
`protocol/fixtures/playback-statistics-display-contract.json`; Android retains
its existing display-mode/app-view diagnostic fields and typography.
Compact landscape panels retain their original half-width maximum.
Landscape KPI and generation-total grids share a horizontal summary row,
retaining their title-over-value cells.
Native-rendering tests inspect inner text bounds and the real reported Galaxy
canvas dimensions at 450 dpi and 115% font scaling, including summary area and
short-label wrapping. Full diagnostics tests scroll to the footer and retain the
original receiver canvas value. Robolectric does not provide a
Windows ARM64 native renderer; those tests require a supported host JVM (an x64
Java process under Windows emulation works). This test-host choice does not
change the app's Android ABI or require any phone installation.
Stop/failure/background hides it; a new session resets both track baselines,
while a track generation/epoch/recovery change resets only that track. No phone
permissions, capture, network probes or audio/quality settings are changed by
statistics.

- Opening the app **automatically starts receiving readiness and discovery**.
  The receiver card shows READY and its OS-assigned TCP endpoints, with copy
  buttons; availability is advertised on UDP 27183. Readiness is not an active
  receiving session and never requests capture or microphone permission.
  When display surfaces are unavailable, the receiver is not ready. If a prior
  cast's native cleanup is still pending or failed, the receiver shows Busy and
  advertises busy until cleanup completes; persistent failure may require force
  stopping and reopening the app. Delayed cleanup notifications cannot hide a
  newer active video or audio-only presentation.
  On Android 17/API 37 and later, Android additionally requires **local network
  access** (in the Nearby devices permission group) for LAN discovery, sending
  and receiving. The app asks before opening LAN sockets. Denial keeps networking
  stopped and shows an Allow local network action; permanently denied permission
  can be changed through the app's Android settings. This never approves capture
  or microphone access, and older Android versions do not receive this prompt.
- The Windows-inspired home has **Send screen** and **Receive screen** cards:
  stacked on portrait phones, side-by-side on landscape viewports at least
  600 dp wide, and side-by-side on wide displays (840 dp or more) regardless of
  orientation. Very narrow split-screen windows remain stacked. Main headings,
  **Nearby receivers**, **Send**/**Stop**, **Settings**, and **Connection help**
  follow Windows terminology; capture-permission help stays Android-specific.
  Nearby receivers update automatically; this app's current and retired self endpoints are excluded.
  Choose Send on a receiver row, or **Connect by IP : Port** for manual entry.
- Sending reserves the outgoing role and **fully closes the local listener
  before requesting Android consent**. Receiving shows PAUSED. Cancellation,
  denial, startup failure, and normal sender teardown release the reservation;
  listening automatically resumes while the app is foregrounded. A restarted
  listener can get a different port, so its displayed/advertised endpoints refresh.
- **Cast settings** are accessed through the header settings button and saved
  only on Save. The **Casting mode** dropdown offers **Video only**, **Audio only**,
  and **Video and audio**. Inactive sections are hidden without losing their
  settings. Video codec, size, Maximum capture FPS,
  bitrate and receiver orientation are grouped under Video; audio codec and source
  are grouped under Audio. Encoded audio bitrate is not selectable: the Android
  sender always uses exactly 256,000 bits/s for Opus and 320,000 bits/s for AAC
  in both its encoder configuration and outgoing request. Previously saved user
  bitrate values cannot override these rates. Preference storage retains the
  historical PCM bitrate placeholder across codec switches without using it for
  compressed encoding. Receiver support for peer-provided
  bitrates and the protocol schema remain unchanged.
  The Android sender requests a fixed 2000 ms receiver input queue limit per
  enabled track. A receiver must support the per-track queue option and accept
  2000 ms; a receiver that rejects it fails setup instead of falling back to a
  lower value. Dual-track playback always uses
  independent video timing. A peer without the required clock capability is
  rejected with an upgrade error rather than falling back to audio-led playback.
  Crop and other existing advanced controls are under Advanced. Codec and quality
  selectors open standard Android single-choice dialogs with the current option checked.
  Text inputs select their full value when gaining focus for easy replacement;
  subsequent taps in the focused field retain normal cursor placement.
  Maximum video size offers Original and the common 1280/1920/2560/3840-pixel
  presets. Video bitrate offers integer 1–30 Mbps choices; existing fractional
  and non-preset values remain visible as the current selection until changed.
  Size presets are checked against the current natural capture raster, crop,
  aligned output geometry, FPS ceiling and encoder.   Known unsupported presets are filtered, except a saved/current selection is
  retained and labeled. Capability-unverified options are labeled rather than
  assumed supported. Bitrate presets follow the same distinction.
  Maximum capture FPS defaults to **Uncapped**, followed by the common caps:
  15, 24, 25, 30, 48, 50, 60, 90 and 120. This is a limit, not a promised
  capture or playback rate. A previously saved custom FPS remains selectable alongside
  the sorted presets, but new arbitrary values cannot be entered.
  Selecting updates only the draft; cancelling a choice retains its prior value,
  and cancelling Cast settings discards all edits. Child dialogs close with
  their parent, and the settings scroll position is retained.
  Receiver orientation follows the displayed video in Auto mode on phones and
  tablets; explicit Portrait/Landscape overrides still apply there. Displays
  declaring only landscape or only portrait support keep their supported axis
  in every mode. Android TV and Leanback receivers otherwise keep their startup
  window axis. Pictures and per-picture rotation still fit either window without
  stretching. This avoids unsupported window transitions on fixed-axis receivers;
  it does not change the sender raster, codec or quality. Devices without these
  platform declarations retain the phone/tablet behavior.
  Only codecs with
  an eligible hardware video encoder on this device are offered. An unsupported
  saved codec requires an explicit supported selection; it is not silently
  replaced.   Encoder names are selected automatically, including when loading
  older saved manual overrides. Automatic audio selection skips known fixed-rate
  or format rejections within the selected codec, prefers verified exact-format
  support, and retains encoder order among equally viable candidates. Unverified
  metadata remains a fallback, not a promise of support; explicit encoder choices
  are validated without substitution and known audio format/rate rejections report
  unsupported configuration. Custom typed options remain unchanged for encoding
  even when Android cannot inspect their types during a capability probe.
  Video selection is unchanged.
  Raw PCM uses fixed 48 kHz stereo s16le instead;
  disabled audio retains its existing request placeholders and skips encoding.
  Fullscreen ignores the active crop while retaining its four dormant natural-
  orientation pixel coordinates. Bounds are checked when the crop is active;
  hidden crop drafts do not block saving.
  Audio-only casting requires the receiver to acknowledge `audioOnlyVersion:1`
  during HELLO. Older receivers report an update-or-enable-video error instead
  of silently switching back to video. The receiver's audio controls appear
  after real source audio is submitted to the output, not on decoder readiness
  or inserted silence.
  New video settings default to uncapped H.264 capture at 8 Mbps with a
  1920-pixel maximum size; existing saved codec, bitrate and FPS selections
  are preserved. New audio settings default to raw PCM at 48 kHz stereo s16le
  (1.536 Mbps payload plus transport overhead), subject to the receiver accepting
  the actual request and configuration. Saved Opus, AAC and raw PCM choices remain
  unchanged. When HELLO negotiates stream recovery, generic compressed encoders
  without verified captured-source and encoder-delay mapping fail before capture
  or SESSION_REQUEST with an explicit choose-PCM-or-disable-audio error. No codec
  fallback, mid-track switch or prepared software profile is enabled. Generic
  compressed encoding without negotiated recovery remains unchanged.
  Uncapped capture requires a receiver advertising
  `uncappedFps:true` in HELLO. Older Android/Windows receivers need an explicit
  FPS cap until updated; unsupported uncapped selections fail clearly without
  silently imposing a cap.
  HDR decoder selection checks the requested raster without a rate constraint
  for Uncapped; positive FPS caps require both raster and rate support. Rejection
  diagnostics retain the uncapped request and never change resolution or impose a cap.
  Invalid settings and persistence failures stay visible without codec/quality/
  audio fallback. Errors appear at the top; each new home error is brought into
  view once, rather than repeatedly stealing scroll position during updates.
  Cancel does not change saved settings.
- Video encoding follows scrcpy's defaults: a 60-FPS encoder hint, optional
  capture cap, 10-second keyframe interval, limited color range, real-time
  priority, one-frame requested latency and a 100-ms unchanged-frame repeat.
  The hint is not a throttle. Hardware behavior and throughput remain
  device-dependent. Explicit codec options still override supported defaults.
  Zero B-frames remain an explicit receiver/protocol safeguard. Audio encoder
  settings, including AAC-LC and the 3840-byte input hint, are unchanged.
- Android's screen-sharing consent is required for every new sending session.
  Audio permission is requested only when sending with audio enabled. Playback
  capture is subject to Android's source-app capture policy; DRM/protected content
  cannot be captured. Microphone capture uses the microphone foreground-service
  type. Notification Stop remains available when the activity is backgrounded.
- Accepted SDR uses the proven MediaCodec-to-TextureView presentation path;
  accepted HDR uses direct MediaCodec-to-SurfaceView, with secure-surface/window
  protection. Decoded video alone triggers fullscreen playback, with no initial
  banner, local stop button, or touch/D-pad overlay. The sender controls normal
  session start/stop. A sender stop returns the receiver to readiness without
  closing its healthy listener.
  Native HDR10 reception requires explicit v1 HDR negotiation, a hardware HEVC
  Main10 HDR10 decoder and HDR10 support on the attached display's current mode.
  SDR senders keep their existing protocol and playback path. Android does not
  advertise HDR-to-SDR conversion without verified decoder support; losing HDR
  output ends the HDR session explicitly and requires an SDR restart.
  Capability reporting and JVM tests are not proof of real-device HDR scanout.
  HDR bitstream admission failures retain their specific validation reason in
  the playback error, alongside structured stage/generation diagnostics, without
  exposing encoded pictures or vendor exception text.
  Unsupported decoder selection preserves the requested MIME, raster, frame
  rate and profile in the SELECT error. Per-hardware-candidate logs include
  profile/level support, raster bounds/alignment, size support, frame-rate range
  at that exact raster, and format/size-rate support. Generic maximum resolution
  or frame rate is not a guarantee that their combination is supported.
  Long candidate details are explicitly truncated to the bounded 1100-character
  selection reason within the existing 2048-character error envelope; full
  per-candidate diagnostics remain in the ScreenCopyReceiver log.
  Rejection does not change HDR gates, settings or the protocol. A manual
  1920x1080@60 retry is an option, not a compatibility guarantee; SDR is required
  when native HDR display support is unavailable.
  Routing uses the accepted `videoColor`, not the codec name: unmarked HEVC is
  SDR, and HDR never enters TextureView even for a tone-mapping request.
  SDR rotates its TextureView by each picture's 0/90/180/270-degree metadata
  with aspect-preserving fitting. HDR keeps the framework-owned SurfaceView
  unrotated and supports only zero picture rotation; nonzero HDR rotation
  explicitly logs/fails `UNSUPPORTED_CONFIG` before decoder input dequeue/queue
  and before output release. Nonzero HDR initial format rotation is rejected
  before decoder creation.
  KEY_ROTATION remains zero, so there is only one SDR rotation owner.
  Both views stay attached; the SDR panel is opaque black during SDR and
  transparent/non-opaque during HDR, avoiding decoder-surface teardown or
  leaking old native video into SDR letterboxes. Codec slots, including detached
  pending retirements, close before the owned TextureView Surface is released.
  Retired TextureView/holder callbacks are identity-checked and cannot close or
  replace a newer surface epoch.
  The experimental child-SurfaceControl geometry bridge was removed after it
  placed landscape video entirely outside the parent; its earlier matrix unit
  oracle had transposed compositor coefficients and was not pixel-render proof.
  Physical projector and HDR retests still require an authorized idle target.
  Encoded mastering chromaticities tolerate at most one normalized 1/50000 unit
  of hardware requantization; luminance/light levels and negotiated wire metadata
  remain exact.
  Leaving the activity retires the listener and playback resources; it does not
  create a background receiver service. An outgoing cast can continue in its
  foreground service, and readiness resumes when the app returns after it ends.
  Listen only on a trusted LAN: discovery and casting are not encrypted or
  authenticated remote-access services.
- While sending, RedrainCast's own controls are capturable rather than redacted
  to black. Secure-window protection is restored before receiving resumes.
  Other apps' protected windows/DRM content can still appear black by Android
  policy; the app does not bypass those protections.

The playback statistics connection/queue table spans the full overlay width,
including on landscape phones. Shared columns reserve space for headers and
the current/peak/ceiling format rather than sizing from live values; ordinary
updates keep column positions stable, while RTT appearance can reflow the table.
Enlarged fonts can wrap values without clipping.

### Android media scheduling

Android has no direct application-level MMCSS registration equivalent. Capture
and playback use dedicated audio and video workers, with a separate GPU capture
HandlerThread; codec-internal and system mixer/compositor threads remain owned
by Android. Each actual media worker observes its own native Linux nice priority
once on entry, including replacement workers. `MEDIA_THREAD_PRIORITY` records
the role, thread name and actual priority with `policy=unchanged`;
`MEDIA_THREAD_PRIORITY_UNAVAILABLE` warns if readback is denied or unavailable
without failing startup. No application priority writes are made: an audio
boost of -1 has no measured benefit here, and forcing video to 0 could downgrade
an inherited or framework-assigned priority. Network, control, timer and UI
priorities are also unchanged.

AudioTrack retains its existing default performance-mode selection and logs the
actual mode, sample rate, buffer size and capacity as `AUDIO_OUTPUT_PERFORMANCE`
with `policy=unchanged`. No low-latency request is made. Android's low-latency
mode requires the sink sample rate and careful buffer tuning; it can change
the output path and effects support. Mocked readback cannot establish real
device latency or buffer changes. PCM rate, bounded buffer preparation, FFmpeg
drift compensation, refill/silence policy and wire timestamps are unchanged. Video
capture retains the realtime MediaCodec priority hint, no B frames and GPU-only
delivery; receiver decoding retains hardware preference and Surface delivery.

The public [Process API](https://developer.android.com/reference/android/os/Process)
documents nice priorities, not realtime reservations, and discourages normal
application use of AUDIO (-16), URGENT_AUDIO (-19) and VIDEO (-10).
VIDEO is public since API 28, not a portable reason to select it.
See also Android's [threading guidance](https://developer.android.com/topic/performance/threads)
and [AudioTrack performance-mode contract](https://developer.android.com/reference/android/media/AudioTrack.Builder#setPerformanceMode(int)).
The [low-latency mode requirements](https://developer.android.com/reference/android/media/AudioTrack#PERFORMANCE_MODE_LOW_LATENCY)
do not establish compatibility with every negotiated source rate or route.
[ADPF](https://developer.android.com/games/optimize/adpf) provides power/thermal
and workload hints, not core locking; it is not enabled speculatively here.
Real-device before/after underrun, refill wall/CPU time and frame-presentation
measurements under comparable load are required to establish improvement.

### Troubleshooting playback

See the [troubleshooting runbook](TROUBLESHOOTING.md) for missing frames,
receiver audio crackles, debug trace collection, and interpretation.

The sender uses MediaProjection, hardware MediaCodec video encoding, an EGL
natural-coordinate mapping/crop, and a **fixed encoder raster across rotations**.
Picture-PTS-associated rotation metadata rotates presentation, not the encoder.
Compressed frames are never arbitrarily removed from a retained dependency
chain. With mutually negotiated stream recovery, obsolete chains are discarded
as a unit and playback restarts from a fresh keyframe on the same connection.
Queues retain their explicit byte/time limits and requested quality; genuine
codec, transport and recovery-timeout errors remain terminal and visible.

## Bounded stream recovery

Android peers offer and explicitly acknowledge Boolean `streamRecovery:true`
**and integer `streamRecoveryVersion:2`** in HELLO. Both peers must be updated;
revision 1's shared recovery is not implemented as a fallback.
On receiver queue pressure the TCP readers continue consuming framed data rather
than waiting on decoder admission. The receiver requests recovery and discards
the obsolete epoch. Sender-side queue pressure can initiate the same recovery.

Each track owns its wire generation, queue retirement and completion proof.
Accepted dual-track sessions use track-local startup: each track can begin after
its own READY, without an all-tracks barrier. During slow initial decoder setup,
audio retains only a bounded, ordered preroll. Readiness and recovery remain
per track, including while the other track is still initializing.
Sender byte capacity is independent too: 8 MiB for video and 512 KiB for audio,
matching receiver track budgets (8.5 MiB maximum queued media in total). A full
video queue cannot consume the capacity reserved for healthy audio.
Video pressure discards only the obsolete video chain, configures a fresh video
decoder, and requests a verified fresh keyframe. Healthy audio keeps playing
without being held for video readiness or decode proof.
Audio pressure reconstructs only audio with the same negotiated format and a
source-timestamp cutoff. It preserves Opus's 80 ms/AAC's one-AU preroll, trims
decoded samples on frame boundaries, and does not reapply initial Opus pre-skip.
Healthy video continues decoding without another keyframe or decoder reset.

Video scheduling always uses a video-owned monotonic timeline; audio clock
observations, audio recovery and audio output availability do not anchor, delay
or reset it. Audio retains its own source/output clock, resampler, regulator and
recovery accounting. After recovery READY, a future first audible PTS can
legitimately wait longer than the selected audio input-queue span. The audio
worker checks that gate in bounded steps while continuing to decode codec
dependencies. It retains the first slice and following original-source PCM in
decode order, sharing the 1 MiB input byte cap with encoded admission
(at most 256 retained decoded entries). Once its source deadline arrives, output
drains those slices through the unchanged resampler and native output regulation;
it does not replace the first slice with each new arrival, fill the wait with
silence, or jump the clock to the newest packet.

The receiver input queue limit is negotiated per enabled track. An updated
Android receiver also honors valid limits requested by older senders. The
limit covers the raw PTS span of queued packets, including reordered and
duplicate timestamps; it is not prebuffer delay or a latency guarantee.
Independent byte and packet safety caps remain, with
video at 512 packets/64 MiB and audio at 512 packets/1 MiB. Other caps can bind
first, including retained decoded bytes and unusually small or large packets.
Only decoded video pictures and decoded PCM may be trimmed within a retained
compressed chain. Safe native played-audio trimming remains post-decode only;
stale encoded backlog can still trigger track recovery rather than being
silently discarded.

Late decoded pictures may be replaced by newer decoded pictures. With stale
handling enabled, the newest picture more than 250 ms late remains held and
replaceable while compressed-input admission continues. Three advancing stale
pictures across 500 ms, or one stale picture held for 500 ms, permit immediate
presentation after bounded catch-up. This preserves an isolated late static-screen
update without shifting the original video timeline; recovered delivery resumes
ordinary PTS pacing. A validated
current-generation recovery picture is protected from catch-up replacement and
stale dropping until its successful output release, preserving a recovered static
screen; subsequent pictures follow ordinary stale behavior. Future pictures keep
their video-owned deadlines, and compressed dependencies are not skipped.
Video completion proves usable decoded output; audio completion proves actual
source-sample submission, not silence. Temporary A/V offsets do not terminate
the session. Codec, bitrate, raster, rotation metadata and timestamps are not
substituted or rewritten. Presentation ownership and control heartbeats survive.
Audio proofs must fall inside source intervals from successfully written packets
in their current generation. A proof racing its in-flight write is deferred
until that write succeeds; queued data and impossible timestamps cannot clear
the recovery deadline.
Receiver decoder setup preserves the last picture rotation and waits for new
presentation metadata before updating automatic orientation, avoiding a
temporary portrait request during recovery of a landscape picture. Recovery
does not eliminate the underlying load/transport problem, but a video stall no
longer interrupts a healthy audio output.

Native resets are limited to one per second **per track**; video sync requests
are spaced at least 500 ms apart. Each track's ten-second deadline starts at
its first unresolved recovery and cannot be extended by more resets or READY
messages. Completing one track never clears the other track's deadline.
Source keys remain at most 250 ms old when admitted, and proofs match their
live track/generation and source window. Apparent Opus PTS gaps wait; actual
selected-preroll eviction retries only audio under its original deadline.
Packet/decode order and byte/count/PTS caps remain bounded.
Recovery before the first audio submission uses the audio recovery deadline and
fresh-source window, not the initial three-second startup checks or the original
first-video timestamp. Ordinary startup still retains its independent audio-start
and decoder failure checks, but missing video cannot trigger the three-second
audio-start check after audio starts. The separately negotiated video recovery
deadline still fails the session if usable video never arrives within ten seconds.
Stop retires pending work and cannot produce late readiness or
start new audio output. Audio format changes require a new capture session.
An unsupported or non-acknowledging peer retains the strict congestion policy;
Windows rotation-only builds currently do not negotiate this recovery extension.
See [the exact recovery v2 contract](protocol/README.md#optional-independent-track-recovery-v2)
for schemas, duplicate/stale rules, partial-write protection and A/V cutoff policy.

## Windows compatibility boundary

The transport follows the **actual current RedrainCast Windows implementation**,
not the retired Android single-socket layout: control, video, and audio TCP
connections use the same listener port, with session/token attachment. Both media
connections are associated even when audio is disabled.

**Current Windows receiver source supports negotiated per-picture rotation.**
It echoes Boolean `videoRotation:true` only when the sender offers true and its
playback factory supports rotation. Android's sender still requires that HELLO
acknowledgement: old/noncapable peers must be rejected explicitly rather than
switching raster modes or silently showing incorrectly rotated pictures.
Windows-to-Android receive does not need this extension: Windows' logical-raster
frames display at rotation zero. Android-to-Android negotiates the extension.
Source support and local protocol checks are not a claim of full Windows parity.
The existing dirty Windows worktree is intentionally not modified here.

Live Android/Windows interoperability and user-approved screen capture must be
validated on idle, consenting devices before calling this app production-ready.
Socket/codec-fixture tests alone are **not** live interoperability.

### Live acceptance still required

On idle, explicitly approved devices, start with **H.264**, not an automatic H.265
cast. Install the new package side-by-side; do not uninstall the existing apps.

1. Android-to-Android: approve sending through Android's own consent UI. Use an
   asymmetric off-center crop with distinct corner content. Rotate through all
   four orientations and verify the same natural region, unchanged encoder
   width/height, correct per-picture presentation, and no compressed-frame loss.
2. Verify video-only, then requested playback/microphone audio, lip sync, explicit
   unsupported-codec errors, and restoration of the previous local mute state.
3. Stop from each endpoint, revoke projection, background the receiver, and change
   networks; confirm sockets/codecs/audio resources retire before role switching.
4. Windows-to-Android: use the actual Windows app and its discovered listener
   addresses. Confirm picture/audio playback, heartbeat, stop and reconnect.
5. Android-to-Windows: use a rotation-capable Windows receiver and confirm the
   Boolean HELLO acknowledgement before capture. Verify all four orientations,
   unchanged encoder raster, audio, stop and reconnect. Old/noncapable receivers
   must still fail explicitly. Live acceptance remains unverified.

Receiver `FLAG_SECURE` is intentional. Do not disable it for screenshots;
presentation pixel checks must use a separate synthetic instrumentation fixture.

## Build and tests

Uses the checked-in Gradle 9.9.2 wrapper, AGP 9.5.3 (built-in Kotlin), JDK 21,
Android SDK/API 37 (`compileSdk` and `targetSdk`), Build-Tools 37.0.0,
NDK 30.0.16248370 and CMake 4.1.2. Minimum Android remains API 30.
Set `JAVA_HOME` and `ANDROID_HOME` to your installed toolchains.
FFmpeg's minimal LGPL-only `libavutil`/`libswresample` libraries are consumed
from the published, three-ABI 7.1.3-r5 Prefab AAR, verified against its pinned
SHA-256 before native configuration. Python 3 is required for package
verification. CMake builds the JNI wrapper and bundled Opus locally; FFmpeg is
not compiled or instrumented by ordinary application builds, and there is no
fallback to another package or source build. See
[FFmpeg build and source/relink information](third_party/FFMPEG.md).

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease --console=plain
```

Android validation and public release workflows cache Robolectric's instrumented
SDKs separately from Gradle:
Robolectric downloads them to `~/.m2/repository/org/robolectric/android-all-instrumented`,
which `setup-gradle` does not cache. The cache key covers the test build configuration
and test sources so SDK selection changes can populate a new cache, while a prefix
restore reuses existing SDKs. Cache misses still use the configured canonical Maven
Central endpoint and Robolectric's POM/JAR SHA-512 verification; a cold cache can
still fail if Central returns HTTP 429. Only successful jobs save a cache, so a failed
cold run does not seed it. Only public SDK artifacts are cached, not Maven settings
or credentials. No tests are skipped on cache hits.

Ordinary release builds are optimized and **unsigned**. The manually triggered
[public prerelease workflow](tools/RELEASING.md) signs and publishes only after
production signing and reviewed LGPL relink materials are configured; a separate
same-repository publisher uses the ephemeral GitHub token. No production key
material or in-app APK installer is included.
Debug builds use application ID `dev.redrain.cast.debug`, launcher name
**RedrainCast Debug**, and a version name such as
`0.5.9-debug-2026-11-30-18-36-32`. The suffix contains the build machine's local
wall-clock timestamp in `yyyy-MM-dd-HH-mm-ss` format, without a timezone marker
or trailing hash, fixed in that APK. Release remains `dev.redrain.cast`,
**RedrainCast**, version `0.5.9`, code `43`; both variants retain source
namespace `dev.redrain.cast`.
The distinct IDs allow debug and release to be installed side by side, with
separate app data, saved settings and permissions; installing debug does not
replace release. Older debug APKs using the release ID do not migrate to the
new debug ID. Debug keeps normal development signing; release signing is unchanged.

Build only (these commands do not install or launch either app):

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest --console=plain
```

Outputs are `app\build\outputs\apk\debug\app-debug.apk`,
`app\build\outputs\apk\release\app-release-unsigned.apk`, and
`app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk`.
Debug instrumentation uses package `dev.redrain.cast.debug.test` and targets
`dev.redrain.cast.debug`; component class names retain their source packages.
The launch update check compares the base version without the debug-only suffix,
preserving alpha/beta/rc ordering and strict public release validation. It still
offers public **release** pages, not debug updates: a downloaded release APK updates
the separately installed release app (subject to its signing certificate), never
the debug app. The displayed debug version retains its full build identifier.
Ordinary push/PR CI runs validation only; public publication is manual and gated.
The separate public
[RedrainCast-Native repository](https://github.com/arisewanggithub/RedrainCast-Native)
owns manual, parallel ABI builds and immutable native-package releases. Both
developer machines and application CI consume that same package without a
GitHub Packages read token. Only a native source/toolchain/configuration change
requires rebuilding the published package. End users still install one universal
APK, not a separate APK per ABI.
CI installs the stable/base `platforms;android-37.0` package. SDK setup requests
`platform-tools`, not the obsolete Android `tools` package. Android 17 permission
grant/denial is covered by targeted policy/UI tests; SDK-30 Robolectric simulation
does not claim full Android-17 platform enforcement. Receiving remains a visible
Activity, sending starts its projection/microphone foreground service from the
user-approved Activity flow, and durable mute recovery runs after Activity resume
to respect Android 17's background-audio restrictions.
Mute ownership is process-wide: Activity recovery must not unmute a live
projection or clear its durable restoration marker. Owner cleanup restores the
previous state; failed cleanup leaves the marker available for a later recovery.
When V4 audio becomes permanently unavailable, its capture retires independently
of healthy video and releases its mute after capture cleanup settles. A blocked
native cleanup can delay restoration; retryable audio failures remain recoverable.
An unresolved V4 recovery started on active video ends the entire cast with
fatal TIMEOUT once its original ten-second deadline expires, including healthy audio;
until then the tracks remain independent. Initial video retries are unchanged.

### Startup update checks

Like PartialCast, each new Activity launch checks the public GitHub release
metadata anonymously on a background worker; configuration recreation retains
the same check and ordinary resume does not repeat it. Only a **newer stable
release** with a completed, version-matching universal APK in
`arisewanggithub/RedrainCast-Android` can prompt. Drafts and testing prereleases
are excluded, including the historical 0.4.6 preview and the 0.4.10 RC builds.
When no stable release is available, GitHub's `/releases/latest` endpoint returns
404; this is logged without presenting an update or affecting casting.
New versions use [this repository](https://github.com/arisewanggithub/RedrainCast-Android/releases).
This change affects future binaries; it does not modify already-installed apps
or migrate historical assets.
Future testing versions use an explicit `-alpha.N`, `-beta.N` or `-rc.N`
suffix in the embedded app version, GitHub tag and APK filename. An installed
`0.5.0-rc.1` can recognize stable `0.5.0` as newer, while still ignoring other
prereleases. Android versionCode must increase for that transition. The existing
0.4.6 preview is left unchanged; see [release versioning](tools/RELEASING.md#version-identity-for-future-releases).

The prompt waits for a resumed, focused, idle home with no active Send/Receive
role or permission/settings dialog. Incoming casting takes priority, and
backgrounding/recreation does not count as choosing "Later." Update failures
are logged without blocking discovery or capture consent.
An error arriving after the update prompt appears withdraws that prompt too;
the update remains available after the user dismisses the actual error, without
starting another metadata request.

"Download in browser" opens the validated release page only after an explicit
press, so the user can read warnings and download its APK through the browser.
There is no background APK download, automatic installation, unknown-sources
permission request or silent uninstall. Android still controls installation and
signing compatibility; a production-signed release cannot replace a debug-signed
development install in place.

Metadata responses are bounded to 256 KiB with connection/read timeouts,
cancellation and rate-limit cooldown. Redirects and cross-repository release
or APK URLs are rejected. No credentials, capture content, microphone data or
device identifiers are sent by the update checker.

### Manual synthetic rendering diagnostics

Debug builds include a non-exported `SyntheticVideoProbeActivity`; release builds
do not. Its instrumented tests use synthetic colors, a hardware H.265 encoder,
the production SDR decoder/TextureView presentation, including first-rotation/Auto
window-resize races and a separate sender normalization probe.

These are opt-in diagnostics, not automatic casting tests. Never install or run
instrumentation during a cast. First verify the requested device identity,
no active projection/session/services, and an unlocked, awake screen. Install
the diagnostic debug and androidTest APKs only after that gate. The explicit
`syntheticVideoProbe=true` argument is required; omit these tests from ordinary
instrumentation runs unless the manual safety gate has been satisfied.

```text
adb -s <verified-device> shell am instrument -w -e syntheticVideoProbe true -e class org.screencopy.receiver.SyntheticVideoRenderingDiagnosticTest#firstHevcQuarterTurnRacesAutoWindowResizeAcrossFreshStarts dev.redrain.cast.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s <verified-device> shell am instrument -w -e syntheticVideoProbe true -e class org.screencopy.receiver.SyntheticVideoRenderingDiagnosticTest#firstProjectionResizeRacesAutoWindowWithIndependentCropAcrossFreshStarts dev.redrain.cast.debug.test/androidx.test.runner.AndroidJUnitRunner
```

PixelCopy reads only the isolated synthetic window, never protected production
content. Remove the debug/test helpers afterward if no longer needed; the separate
release installation and its data are untouched.
The intermittent tiny-strip rendering issue is still unresolved: the initial
diagnostic Activity setup crash was corrected, but the retry was blocked by a
locked receiver. Compilation is not a valid native pixel-rendering baseline.

### Verified locally

- Latest review follow-up passed the **478-test full JVM suite** with zero
  failures/errors/skips, lint, and all APK builds. Stop after acceptance but
  before playback records an intentional startup abort rather than requiring
  an acknowledgement on a deliberately closed connection. Non-startup closure
  still fails explicitly. New application/sender errors withdraw an existing
  update modal; dismissing the real error makes that same update available
  again without another metadata request. The unpublished candidate remains
  **0.4.10/code 20**; no phone or public release was changed.
- Future prerelease naming passed **16 focused updater tests**, the
  **474-test full JVM suite**, **26 release-tooling tests**, workflow lint, and
  all APK builds (Android lint: zero errors, 10 existing warnings). A temporary
  release build embedded `0.4.10-rc.1`; its matching tag was accepted and a
  mismatched stable tag rejected. The ordinary `0.4.10` APK and output metadata
  were restored by hash afterward. Existing public releases were not changed.
- Startup browser update checks **0.4.10/code 20** passed **39 focused tests**
  and the **470-test full JVM suite**, lint (zero errors, 10 existing warnings),
  and debug/optimized unsigned release/androidTest APK builds. Metadata tests
  cover stable-only selection, numeric version comparison, strict public-repo
  links, completed APK assets, response limits, HTTP failures, cancellation and
  rate-limit cooldown. Lifecycle tests cover one check across recreation,
  foreground/focus and active-role deferral, "Later", late results, off-main
  networking and explicit browser navigation without an installer/service.
  No APK was downloaded automatically, no phone was modified, and this candidate
  has not been published.
- Control-last teardown **0.4.9/code 19** passed **19 focused tests** and the
  **447-test full JVM suite**, lint (zero errors, 10 existing warnings), and
  debug/optimized unsigned release/androidTest APK builds. The sender retains
  control reading through a bounded two-second drain; both media sockets close
  before control. A valid receiver fatal error can supersede a provisional
  media-disconnect diagnosis, but not an earlier genuine capture/codec failure.
  Real-TCP tests cover delayed Stop acknowledgement and receiver ERROR, cleanup
  PINGs, missing terminal response, and playback retirement before control close.
  A 500 ms receiver control-priority grace handles media EOF arriving before an
  in-flight Stop without hiding genuine unexplained disconnects. These are JVM
  protocol tests, not live JMGO/projector acceptance. No phone was modified and
  no public release was published for this candidate.
- Non-finishing destruction follow-up **0.4.6/code 16** passed the **419-test
  full JVM suite**, lint (zero errors, 10 existing warnings), and debug/optimized
  unsigned release builds. Launched consent survives framework destruction
  without an explicit Activity finish, including the "Don't keep activities"
  scenario; explicit finishes still cancel. Both idle phones were updated and
  their installed hashes matched the signed debug APK. No permission/capture
  automation, commits or pushes were performed.
- Consent-lifecycle fix **0.4.5/code 15** passed **20 focused lifecycle/request
  tests** and the **417-test full JVM suite** with zero failures/errors/skips.
  Lint has zero errors and 10 existing warnings; debug and optimized unsigned
  release builds passed. Recreation cancels unlaunched reservations without
  restarting consent, preserves launched permission/projection results, and
  cannot let stale Activity cancellation overwrite an adopted service's status.
  Both identity-verified idle phones were updated and their installed hashes
  matched the signed debug APK. No app launch or permission/capture automation
  was performed.
- Review fixes **0.4.4/code 14** passed all **7 new focused regressions** and
  the **411-test full JVM suite**, with zero failures/errors/skips. Lint reports
  zero errors and 10 existing warnings; debug and optimized unsigned release
  builds passed. Activity recovery cannot restore a live projection's mute,
  failed owner restoration remains recoverable, and decoder replacement joins
  retired workers outside the callback-facing lifecycle lock. A new receive
  session clears stale errors without hiding genuine current-session failures.
  Both identity-verified idle phones were updated and their installed APK hashes
  matched the signed debug build. No app launch, permission grant, or live
  casting/capture automation was performed.
- Receiver error-reporting fix **0.4.3/code 13** passed all **24 receiver
  protocol/lifecycle tests**, lint, and debug/optimized unsigned release builds.
  Two new real-TCP regressions failed before the fix with the false
  `Session error: PROTOCOL` status. Unowned setup connections can no longer
  publish cast errors after a clean Stop; peer ERROR replies and structured
  diagnostics remain, and genuine active-session disconnects remain fatal.
  Both phones were updated while idle and their installed APK hashes verified.
  No app launch or permission/capture automation was used. These are protocol
  regressions, not a new live MediaProjection casting/Stop acceptance run.
- Prebuilt integration **0.4.2/code 12** passed **402 JVM tests** with zero
  failures/errors/skips, lint with zero errors (10 existing warnings), and
  debug/optimized unsigned release builds. The release retains all three ABIs,
  FFmpeg notices and 16 KiB native ZIP alignment.
  An isolated source snapshot with empty native outputs and no cached FFmpeg
  package downloaded the pinned public AAR and built all three native Debug ABIs
  in **4 minutes 27 seconds**. Existing non-native Gradle downloads were reused;
  this was not a literal fresh Git clone or an entirely empty toolchain cache.
  Compile-command audits found only the app's JNI and bundled Opus sources,
  with **zero FFmpeg C compilation**. The cached offline native rebuild passed
  in 90 seconds. Scratch-only wrong-checksum and missing-package tests both
  failed explicitly without source fallback. All five core FFmpeg native tests
  passed on the identity-verified idle OnePlus with the installed, hash-matched
  0.4.2 APK. The temporary test package was removed; no capture/mic/LAN consent
  was automated. This validates package consumption and core JNI behavior,
  not resolution of the previously observed audio-startup issue below.
- SDK update **0.4.1/code 11** compiles/targets API 37 with Build-Tools 37.0.0
  and retains min API 30. **402 JVM tests** (including 18 targeted home/
  permission/lifecycle tests), lint and all APK variants passed. Both installed
  debug APKs were checksum-verified on idle devices.
  Galaxy runs API 37 and displayed the OS local-network permission prompt;
  it was left for the user, not approved through ADB. OnePlus/API 33 passed the
  five native FFmpeg tests. Its 2-second PCM confirmation passed on retry, but
  the 15-second confirmation reported 3982 missing submitted source frames;
  native audio acceptance is therefore not claimed for this SDK update.
  This remains an open audio/startup investigation, separate from the verified
  SDK metadata and LAN permission gate. No buffer limits were relaxed.
- The preceding **0.4.0 full run passed 398 tests**, with zero failures/errors/skips.
  Added coverage includes filter-delay/source-span accounting, compensated
  source/output ratios, fractional partial writes, explicit resampler failures
  and fixed nominal native playback during software compensation.
  Recovery v1 coverage includes decoded-key/completion proofs, the first-request
  deadline across resets, codec-aware preroll, sample-accurate production PCM
  submission, actual-output raster guards and stale admission/Stop races.
  Coverage includes native choices, measured landscape card layout, fixed-natural
  geometry, bounded queues, three-socket lifecycle, golden fixtures, per-lane
  diagnostics, real-socket media-admission isolation in both directions, and
  negotiated sender-to-receiver keyframe recovery without releasing the session.
  Recovery tests use real TCP and explicitly fake codecs/outputs; they cover
  queue pressure, original PTS/rotation, audio epoch/pre-skip reset, live control
  during decoder reconstruction, stopped-epoch admission, Stop races and genuine
  decoder failure. They are not live hardware capture/recovery acceptance.
  The blocked-video/audio-progress regression failed before the receiver lock
  correction and passed afterward. Run with
  `JAVA_TOOL_OPTIONS=-Djava.util.concurrent.ForkJoinPool.common.parallelism=3`;
  the initial tests/lint/debug/release/native-test-APK build with FFmpeg took
  27 minutes 17 seconds on Windows ARM64; final JNI rebuilds reused the archives.
- Android lint, debug APK, and optimized unsigned release APK builds passed.
  APK metadata confirms `RedrainCast`, `dev.redrain.cast`, min SDK 30, and
  arm64-v8a/armeabi-v7a/x86_64 native libraries.
- The **0.4.0 debug APK (code 10)** passed signature verification and was installed
  and checksum-verified on both identity-verified idle phones. OnePlus resumed
  its home after native tests (receiver surface readiness still requires an awake,
  foreground Activity); Galaxy was safely stopped with no app service/projection
  and was updated in the background without changing the user's foreground.
  That historical build negotiated shared recovery v1; current builds require
  independent recovery v2 on both peers.
  No active cast was interrupted and no capture consent was automated. Live
  user-approved recovery/interoperability validation remains unverified.
- Historically, on the real OnePlus AudioTrack, the silent-PCM single-step test failed on
  0.3.1 with **240 submitted frames instead of 2880**, then passed on 0.3.2.
  The native refill test and continuous silent-PCM clock/rate test passed on
  **both phones** (two tests each). Only synthetic silent PCM was played; no
  screen capture, microphone recording or H.265 cast was started. Temporary
  instrumentation packages were removed. Sustained user-cast acceptance remains
  separate from this demonstrated native refill fix.
- The FFmpeg JNI conversion/continuity/lifecycle tests and stable-AudioTrack PCM
  tests passed on **both phones (10 tests each)**. Both completed a 120-second
  scripted software-compensation run with **zero steady-input underruns**,
  119 compensation updates and exact source accounting: 5759983 source frames
  submitted plus 17 retained filter frames equals 5760000 input frames.
  Physical playback rate stayed nominal. Tests distinguish steady input from
  the artificial source-ended tail; that tail can report underruns and is not
  included in the steady-input assertion. This is native silent-PCM evidence,
  not a claim of sustained mixed-video/network or Windows casting acceptance.
- Eighteen golden framing fixtures round-tripped against actual Windows Wire,
  retaining the original eight unchanged and adding rotation HELLOs and all
  key/nonkey orientations. The helper also passed 251 protocol/shared-helper cases: actual
  ReceiverServer loopback negotiation/admission and strict reader/writer flags.
  Playback is explicitly fake/headless; no native/GPU or live casting is claimed.
  Shared Windows recovery helper checks independently cover Android's PCM 120 ms
  cap, malformed Opus packet boundaries, AAC preroll rounding, sample-frame
  cutoff and first/subsequent coverage tolerance. They also call
  `RecoveryDeadline.Complete(monotonicMs)` at the original deadline boundary,
  require late completion to retain pending state, and distinguish absent audio,
  monotonic source loss and unproven Opus coverage. The canonical Opus source-order
  JSON fixture is embedded in the checker, so both verification and generation
  into a fresh directory check equal and large reversed PTS without sorting.
  Receiver options add 30 shared raw-schema cases and eight actual Windows Core
  negotiation/immutable-selection/Stop cases. Android statistics validation
  includes real three-socket legacy/recovery fixtures, typed-counter baselines,
  exact stats-on/off PCM identity and unchanged native-query counts, and
  Robolectric setting/layout/input/background checks. These are not physical
  phone, native rendered-pixel or live Android/Windows casting acceptance.

These are build/protocol/install results, not live capture/interoperability or
optimized-release device-runtime acceptance. The old Android checkouts remain
clean at the source baseline commits, and Windows sources were not edited.

With the sibling Windows checkout present, regenerate or verify the golden
framing fixtures against its **actual** protocol writer/reader:

```powershell
dotnet run --project .\tools\WindowsProtocolCheck\WindowsProtocolCheck.csproj -- verify .\protocol\fixtures
```

The Android cross-engine tests consume the same golden frames. The helper links
the portable Windows receiver Core sources and shared
`src\RedrainCast.Protocol\StreamRecovery.cs` into its own build, not a project reference;
it does not modify that checkout or write its build caches. Its loopback cases
attach both token-authenticated media sockets even for video-only sessions and
exercise capability negotiation, readiness, equal PTS, generation changes,
unnegotiated rotation rejection and STOP/cleanup.
Its headless playback factory explicitly leaves stream recovery unsupported;
rotation-only fixtures do not acknowledge or exercise native recovery.
Use `-p:WindowsRoot=...` to point MSBuild at a different Windows checkout.

### Reading congestion diagnostics

For pressure symptoms, queue limits and interpreting per-lane evidence, see the
[troubleshooting runbook](TROUBLESHOOTING.md#pressure-recovery-or-disconnect).

Receiver media admission is also independent per track. Ownership, generation
and packet validation remain under a short shared lifecycle lock, but a bounded
queue wait occurs outside it. Each media socket has one serial reader, so its
configuration cannot overtake its own in-progress admission; stopped workers reject
late admission during cleanup. Holding the shared lock while waiting on one
track would block the other track and defeat the three-socket transport.
Real-socket fault-injection tests cover both directions of this failure.

Receiver PCM servicing is independent of input arrival. Before waiting for
another encoded packet, and after decoding, the audio worker refills the
currently writable native output capacity in bounded chunks. Five milliseconds
is a write-chunk/silence-cushion size, not a per-step refill quota: native mixers
may require a complete 40 ms block. A zero nonblocking write yields immediately;
partial writes preserve samples/PTS and the existing 250 ms no-progress limit.
Pre-input servicing never inserts silence ahead of already-queued PCM; the small
silence cushion is considered only after input/decode servicing finds a gap.
For normal startup, native-buffer, encoded-queue, rate and quality limits are
unchanged. The decoded-FIFO target starts at 50 ms.
During startup catch-up, decoding pauses whenever the FIFO reaches its current
target, including after the first actual source-sample write. This keeps
a held startup burst from discarding source samples while the native ring is
temporarily full. Additional source packets stay in the existing bounded encoded
queue. At refill completion, startup catch-up checks mapped presentation using
the output-timing snapshot taken before that refill; progress during the refill
can be noticed on a later refill. The initial target is 50 ms. It does not wait
for the encoded queue to drain or an arbitrary measurement interval. Before the
initial FIFO starts, its separate non-recovery admission bound is 60 ms, so a
large first conversion can be trimmed before the first AudioTrack write.
Subsequent adaptation still requires fresh native-head progress and recent
conversion activity; zero-output conversions can refresh activity but cannot
change the target. A temporary burst after catch-up can grow the FIFO within
existing bounds and is not by itself evidence of false accounting; no five-second
startup freeze is justified without a reproduced false-growth path.
Output servicing and the 250 ms no-progress deadline continue while waiting;
network admission remains independent and bounded. Packet-local overflow and
steady-state compensation/overflow retain their existing behavior, including
bounded decoded trimming to recover low latency after repeated short gaps.
Recovery is different: its retained source PCM shares the 1 MiB input budget
with encoded data and reservations, and its preservation path permits a
converted FIFO up to the current target plus one bounded resampler output batch.
See [bounded stream recovery](#bounded-stream-recovery) for retention and
admission limits; this is not an increase to the encoded queue budget.
Regression tests exercise a 3921-frame native ring with a 1920-frame mixer
quantum, PCM refill before input admission, partial/zero writes and bounded
silence. These establish servicing behavior, not a claim that every possible
native/network underrun has been eliminated.
Prior art: scrcpy's
[`audio_player.c`](https://github.com/Genymobile/scrcpy/blob/a60891aea193d92e7e5c3942700eca63f9d19a5f/app/src/audio_player.c)
satisfies the audio device's whole requested amount through bounded chunks.

### FFmpeg audio compensation

Version 0.4.0 bundles pinned FFmpeg 7.1.3 `libswresample`/`libavutil` through JNI.
Decoded PCM passes through a persistent resampler; bounded clock compensation
changes its output sample count instead of repeatedly reconfiguring AudioTrack.
AudioTrack is prepared once at nominal rate and stays at that rate. Hardware
video encoding, audio codec choices, wire PTS and all existing queue/buffer
ceilings remain unchanged; there is no native-failure identity fallback.
For a staged Q5 batch, compensation is decided after the post-conversion refill
has updated the target and applied any actual trim. Production accounting still
updates once per conversion, and the decision affects future resampler output,
not the already-converted batch.

Original source spans survive filter lookahead, packet boundaries and changing
conversion ratios. Presentation maps accepted output frames back to fractional
source-sample positions, with explicit silence spans; partial writes cannot
accumulate per-chunk rounding loss. Retired sessions discard their owned filter
state, and every new audio epoch gets a fresh resampler. Source frames retained
in the filter are accounted for rather than mislabeled as packet loss.

The audio worker always enables bounded adaptive decoded-PCM buffering; there is
no build property or user switch. Its 50 ms target doubles as needed up to
500 ms immediately when qualified residual Q5 exceeds the ceiling, or after
40 ms of qualified residual pressure within 25 ms of it. The worker first
attempts native writes and counts only accepted frames.
After 30 seconds of qualified, pressure-free active playback, it can decrease by
up to 100 ms above 150 ms (without crossing 150 ms), or by 25 ms at or below
150 ms, when residual Q5 fits with 30 ms of headroom. The steady-state FIFO
ceiling remains 110% of its target plus 60 ms (610 ms at 500 ms); encoded
admission and native output capacities do not grow. Native-head progress and
recent accepted PCM qualify adaptation, with freshness evaluated at refill
completion using existing observations; arrival jitter, shortages, silence and
underruns remain diagnostic only. Playback already in progress resumes with
available source PCM rather than waiting to refill a new target. This
worker-local state never gates video or adds diagnostic locks.

The policy and its validation limits are described in
[Pressure-only Q5 audio buffering](tools/AUDIO_Q5_PRESSURE_DESIGN.md).

### Investigation leading to the new audio path

The refill fix is not a claim that the live cutout problem is fully solved.
Reference comparison uses official scrcpy 5.0.1, tag commit
`a60891aea193d92e7e5c3942700eca63f9d19a5f`, with its Apache-2.0 license retained.
scrcpy waits for its target PCM preroll, fills the whole output request (including
accounted underrun silence), and uses FFmpeg resampling for compensation.
RedrainCast 0.3.2 started from its first synchronized packet, kept a small
native silence cushion, and updated Android playback parameters for compensation.
These are different output/control architectures, not interchangeable queue code.

Controlled 15-second local silent-PCM probes reproduced remaining gaps without
Wi-Fi, capture, or video decoding. On OnePlus, repeated nominal native rate calls
produced 22 underruns and a roughly 160 ms positive-write gap; suppressing
unchanged calls reduced this to three underruns and preserved all 720000 source
frames in that run. Increasing the native ring to the existing 130 ms ceiling or
using audio thread priority did not independently eliminate the problem.
Direct continuously supplied AudioTrack output ran for ten seconds with zero
underruns, including a run with frequent timestamp queries (maximum query time
about 0.75 ms). These probes motivated the software-compensation path above;
neither disabling compensation nor increasing limits was shipped as a fallback.
A live official scrcpy capture baseline and sustained mixed-video acceptance
still need approval. Recovery proof-age/transport-latency handling is corrected
separately from FFmpeg adoption, without retiming source PTS or enlarging queues.
The separate intermittent OnePlus startup probe loss (3982 original source
frames in reported two- and fifteen-second runs) is not established as fixed by
that recovery correction. Exact source accounting excludes frames still held
in the FFmpeg filter; native probes retain their exact submission/presentation
assertions. A fresh 0.4.6 probe lost 2062 source frames; a 0.4.7 probe with only
the first-write guard lost 6862. The latter processed all 115200 input frames,
submitted its first source sample at the original 1000000 us, and reported
exactly 6862 decoded-FIFO dropped output frames. This isolates those observed
losses to decoding past writable output capacity after the first write, rather
than missing capture packets or unaccounted filter delay. Bounded startup
catch-up pacing at the existing FIFO target addresses that path without
increasing buffers, relaxing the loss threshold, or disabling steady-state
low-latency gap recovery; sustained mixed-video acceptance remains separate.
The native probe logs the first submitted source PTS, processed source frames
and observed decoded-FIFO drops to distinguish startup trimming from filter delay.
The startup catch-up correction passes the JVM regressions, including unchanged
steady-state gap recovery, but its exact real-AudioTrack probe rerun is still
pending. Do not treat those unit results as native or live-casting acceptance.

Arbitrarily dropping queued compressed H.264/H.265/AV1 packets is not safe:
subsequent pictures may reference them. The receiver can skip presentation of
already-decoded pictures without breaking dependencies. Negotiated recovery
instead discards the obsolete chain and rebuilds decoder/audio state before
accepting a fresh keyframe. It does not enlarge or silently disable queue limits.

## Source and notices

Media/capture code is derived from the merged ScrcpySend baseline
`6a9370c4a1101b4830b49c0e773e72cf9ca46743`
and ScrcpyReceive `6606b7b22054b65a0e72e9bc39501d65c240d9cd`.
Original internal package names are retained for media-engine provenance and JNI
binding stability; they do not define the new application identity.
No Shizuku, ADB capture, legacy single-socket transport, or old-app data migration
is part of this app.

Bundled Opus source archive/checksum and required third-party notices/licenses are
preserved. See the in-app **Third-party notices** and `third_party/`.
FFmpeg is built with GPL, nonfree and version-3 code disabled. Its LGPL-2.1 text,
upstream notices, pinned source and relinking/build information are included;
see [FFmpeg distribution obligations](third_party/FFMPEG.md) before distributing
APK binaries outside this development setup.
No new license grant for the application source is implied.
