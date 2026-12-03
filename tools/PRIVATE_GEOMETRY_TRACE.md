# Private rotation / presentation geometry trace (debug only)

This is opt-in **metadata**, not screen capture. It records no UI text, pixel data,
encoded payload, network address, or remote/LAN endpoint. It never requests an IDR,
forces layout, changes orientation/crop/resolution, or changes resize ordering.
No new instrumentation is compiled into optimized production playback.

## Playback safeguards

When disabled, debug hooks perform an atomic nullable lookup and return before
allocating event data, querying views/surfaces, logging, taking a lock, or doing
file I/O. Release call sites are guarded by constant `BuildConfig.DEBUG` and have
release no-op definitions. Debug-only layout listeners are not installed in release.
The debug activity uses observing FrameLayout/TextureView subclasses for its root,
video box, SDR box and texture. Each override calls the original superclass once,
with unchanged arguments and exceptions; it does not request another traversal.
Their inactive hooks return before reading any extra view state. Release constructs
the original framework views, not these subclasses.
No new playback-path mutex, wait, queue handoff, or persistent sampling timer exists.

While explicitly armed, producers reserve bounded slots with atomics and publish
metadata in memory; they never wait for the control/file worker. This still adds
allocation, diagnostic-getter and JSON-encoding overhead and may perturb timing.
The original bounded mode stops after 1–60 seconds and keeps the first 2,048
reservations (4 MiB export); saturation drops later events, not playback frames.
The explicitly selected rolling mode keeps the latest **20,480 reservations**,
overwriting old entries until explicit finish or a **15-minute maximum safety
lifetime** (default ten minutes). It does not keep an unlimited history.
Export/delete and private-ticket I/O run on one background
worker. Consent is not resumed after process restart. Completed private files expire
after 300 seconds while the process lives (otherwise purged at next app startup),
or are removed on explicit delete/new start. Failed cleanup
retains retry ownership and blocks a new trace until purge succeeds.

Prefer rolling mode when the reproduction time is uncertain, and finish **immediately
after reproduction**. It retains event count, not a guaranteed number of seconds.
At 35 events/second, 20,480 entries span about 9.75 minutes; at 1,000 events/second,
only about 20.48 seconds. Inspect the exported actual oldest/newest monotonic
timestamps and loss/overwrite counters before claiming any lead-in was captured.
Older installed APKs support only first-2,048 mode and 120-second retention.

Each retained event is an immutable UTF-8 byte array capped at 4,096 bytes.
Rolling retained payload is therefore at most 80 MiB, plus bounded slot/reference
metadata and transient producer/export allocations. The export is capped at 84 MiB
and streamed on the worker without rebuilding an enormous JSON array. Oversized
events are counted and omitted. Ring publication uses at most four CAS attempts;
contention drops and late superseded publications are counted. There are no producer
locks or waits. A finish snapshot does not wait for in-flight producers.

**No GPU/bitmap readback happens when arming or finishing this trace.** The separate
[`collect-private-projection.py`](PRIVATE_PROJECTION_CAPTURE.md) collector requires
`--allow-private-screen` and performs an explicitly consented, potentially stalling
GPU readback. Do not silently combine it with metadata tracing.

## Collection without waiting or polling

Use an existing, authorized, identity-verified ADB selector on each phone. See the
wireless-ADB workflow; never restart shared ADB, scan the LAN, change settings, or
install over an active cast. The debug APK with this feature must already be installed.
Keep local output directories private; Windows callers must restrict inherited ACLs.

```powershell
python -B tools\collect-private-geometry.py --serial VERIFIED_SENDER --action capabilities --allow-private-geometry
python -B tools\collect-private-geometry.py --serial VERIFIED_RECEIVER --action capabilities --allow-private-geometry
python -B tools\collect-private-geometry.py --serial VERIFIED_SENDER --action start --rolling --duration 600 --allow-private-geometry
python -B tools\collect-private-geometry.py --serial VERIFIED_RECEIVER --action start --rolling --duration 600 --allow-private-geometry
```

The capability probe is non-mutating and never arms/stops a window. An old APK
rejects it with `INVALID_OPERATION`; rolling start also probes before arming, rather
than silently falling back to first-N behavior. The updated APK must be installed
on **both** phones, only in an authorized idle window. Installing the collector
alone does not update either app. Without `--rolling`, the legacy first-N mode
remains available; use a ten-second duration immediately before a known turn.

Each command prints a distinct 128-bit token **before** sending the start command
(retain it even if the acknowledgement is lost), then returns immediately. There
is no collector polling or automatic manipulation of the cast. With authorized user
participation, reproduce the transition, then explicitly stop and collect immediately
(or collect after the safety stop, before the five-minute retention expires):

```powershell
python -B tools\collect-private-geometry.py --serial VERIFIED_SENDER --action finish --token SENDER_TOKEN --output PRIVATE_DIRECTORY\sender-geometry.json --allow-private-geometry
python -B tools\collect-private-geometry.py --serial VERIFIED_RECEIVER --action finish --token RECEIVER_TOKEN --output PRIVATE_DIRECTORY\receiver-geometry.json --allow-private-geometry
```

Finish is idempotent while the device file remains; a failed transfer retains the
private trace for an explicit retry. Successful publication is exclusive/atomic and
then requests deletion. A reported post-transfer cleanup failure means the local
file exists; retry `--action delete --token SAME_TOKEN` instead of overwriting it.
Control is debug-only, `android.permission.DUMP` protected, and additionally requires
a matching one-use `run-as` ticket that expires after ten seconds.
The transfer has a 60-second watchdog and preserves the device copy if transfer fails.

## Interpretation / correlation

Each report includes process ID, token, initial wall/monotonic/elapsed-realtime
anchors, event reservation sequence, monotonic timestamp, thread and owner object
IDs. IDs are process-local identity hashes, not globally unique or durable identities.
Concurrent producers can publish after a finish snapshot: `unpublishedAtFinish`
counts reserved but unavailable slots (including failed measurements).
`measurementFailures` counts caught diagnostic getter/metadata exceptions; these
do not escape into playback. Sequence is reservation order, **not a
cross-thread happens-before proof**; use timestamps, thread order and begin/end pairs.
Do not compare the two phones' raw monotonic clocks as synchronized clocks.

`mode` distinguishes `rolling` from `bounded`. `stopReason` is `explicit-finish` or
`safety-expired`. `overwrittenReservations` counts reservations outside the rolling
tail; `overwrittenEntries` counts actual successful slot replacements. These differ
when publications fail or arrive late. `supersededPublications`, `contentionDrops`,
`oversizedEvents`, `measurementFailures` and `unpublishedAtFinish` describe overlapping
loss conditions, not additive totals. `dropped` retains its old first-N saturation
meaning and is zero for rolling, **not proof of no loss**.
`firstRetainedSequence`/`lastRetainedSequence` and
`oldestRetainedMonotonicNs`/`newestRetainedMonotonicNs` report actual retained events.
Sequence order need not equal timestamp order across producer threads. Begin/end,
parent and root-measure references can point outside the overwritten tail.

In the ordered-resize experiment, `sender.buffer.resize.post` marks one queued GL
handoff, not an immutable target (pending requests may coalesce before admission).
`sender.buffer.resize.begin/end` identify the actual admitted source dimensions.
`sender.buffer.resize.ack` is the native worker accepting the capture worker's
dispatch of successful GL completion;
the matching `sender.vd.resize.begin/end` must follow it before another GL resize.
An already admitted pair may complete while a newer target waits. This avoids
an old display update overtaking a newer buffer update, without blocking GL or
the codec drain loop waiting for acknowledgment or the VD Binder call. The encoder
worker records `sender.source.commit` only after atomic native completion. Retired
admitted work retains its quarantine through cleanup on the same bounded worker;
queued work is invalidated before it can enter native code. This orders app API calls, not
later asynchronous compositor work or vendor size queries. Its effect on the
vendor projection defect still requires controlled device testing.
`sender.source.offer` replaces the old synchronous-path `sender.source.apply`
request marker; `sender.source.commit` now identifies the worker's successful
matching display completion. Frame rotation remains derived from the GL source
used to draw each frame, not from either worker marker.

- `sender.display.callback`: `a=displayId`.
- `sender.content-resize.callback` / `sender.source.request`: `a,b=callback width,height`
  (`-1` means absent); `relatedOwnerId` on source events identifies the attempt.
- `sender.source.observed` / `sender.source.apply`: `a,b=observed width,height`,
  `c=Android rotation 0..3`; apply `d=1` means unchanged/no resize.
- `sender.renderer.bind` / `sender.owner.bind` link capture, renderer and projection
  owners through `ownerId` / `relatedOwnerId`; emitted during setup and source apply.
- `sender.buffer.*`: `a,b=requested default buffer dimensions`, `c=rotation` when known.
  `resize.post`, `resize.begin/end` distinguish worker enqueue from actual GL-thread
  `setDefaultBufferSize`. These are **not queried producer-buffer dimensions**.
- `sender.vd.*`: requested dimensions, actual `virtualDisplayId`, and VD object ID;
  begin/end bracket existing attach/create/resize calls without reordering them.
  End means the API returned, **not compositor acknowledgement**.
- `sender.frame`: source metadata, existing SurfaceTexture matrix and source `ptsUs`.
  This reports no pixels and makes no additional GL query.
- `sender.snapshot.begin/end`: source PTS. Explicit PNG snapshot metadata also contains
  process ID, renderer owner ID and active trace token for correlation.
- `receiver.ingress`: connection owner, format owner ID, session/generation, raster,
  rotation, keyframe flag and original packet `ptsUs`; never packet contents.
- `receiver.release`: player owner, `relatedOwnerId=format owner ID`, `a=rotation`,
  `b,c=raster width,height`, original `ptsUs`, `relatedTimeNs=scheduled renderAtNs`.
  It records successful decoder submission, not proof that pixels became visible.
- `receiver.rotation.callback/arrive/apply`: player callback, UI arrival, then accepted
  coalesced UI application. `a=degrees`. Player callback links to the format owner;
  UI application links listener-run owner to TextureView. Do not assign callback
  PTS from the most recent frame without checking the release timeline.
- `receiver.texture.updated`: TextureView owner, `a,b=actual dimensions`,
  `relatedTimeNs=SurfaceTexture timestamp`. **This is not necessarily original PTS**:
  timed decoder release can substitute scheduled render time.
- `receiver.fit.before/after`, `.box.layout`, `.texture.layout`, `.first-update`:
  requested and measured dimensions, actual bounds, content/view transforms,
  rotation/pivot/scales, global visible/window frames, ancestor geometry and
  layout-request/in-layout state; expected rotated fit is separate from measurement.
  Global visible bounds are metadata/axis-aligned clipping, **not visible-content
  pixel segmentation**. Hidden SDR geometry is marked by visibility/alpha and must
  not be interpreted as the active HDR SurfaceView picture.
- `receiver.traversal.measure.begin/end`: actual `onMeasure` arguments and results
  for roles `root`, `videoBox`, `sdrBox`, `texture`. `widthSpec` / `heightSpec` contain
  raw integer, mode (`EXACTLY=1073741824`, `AT_MOST=-2147483648`, `UNSPECIFIED=0`)
  and size. `requested` is LayoutParams, not the stream raster; `measured` and
  `measuredState` are actual view results. A restrictive incoming spec differs from
  an unexpected result under the intended spec.
- `receiver.traversal.layout.begin/end`: brackets `super.onLayout`, with supplied
  bounds and `changed`. The outer `View.layout` has already updated the view frame;
  its size callbacks can precede this begin event, and it clears some layout flags
  after this end event.
- `receiver.traversal.request.begin/end`: brackets the existing `super.requestLayout`;
  it never makes an extra request. End flags show observed state, **not proof** that
  ViewRoot scheduled or accepted another traversal.

Traversal events contain view and immediate-parent requested/measured/actual sizes,
layout-request/in-layout flags and actual view rotation. `callId` pairs begin/end;
`parentCallId` is the enclosing instrumented call on the same thread, not necessarily
the geometric parent. The `parent` object's `ownerId` identifies the actual View parent.
`rootMeasureCallId` links a nested call or root layout to the most recently observed
root `onMeasure` in the same consent window; `-1` means unknown. This is **not a
ViewRoot traversal/frame ID**. View measurement caching can bypass `onMeasure`;
a missing callback alone does not establish a lost request. End `completed=false`
means the superclass threw its original exception. Diagnostic getter failures are
counted without escaping; an end may be absent on expiry, saturation or finish.
Scopes cannot link across consent windows and retain no completed window in views.

## Controlled experiment plan — no playback fix is included

1. Preserve existing private evidence before any clean/build cleanup. Obtain an idle
   deployment window and permission for the exact verified APK on **both** phones;
   never update either phone over an active cast. Verify identities, installed hashes
   and version. Do not change networking, encoder/crop, display settings or resize code.
2. User starts a normal Galaxy→OnePlus cast. First observe with tracing **disabled**
   to establish an unarmed, same-APK symptom/continuity baseline. The debug observing
   subclasses still exist when unarmed; their device behavior must be checked, not
   inferred solely from unit-test equivalence.
3. Arm rolling metadata on both phones, then have the user perform one previously reproducing
   portrait→landscape transition. Hold the resulting orientation; finish both traces.
   Record host command time ranges separately. Repeat landscape→portrait and, in a
   separate armed window, rapid rotations only with explicit user participation.
4. Strip hypothesis: compare callback/source observation → buffer enqueue/application
   → VD resize return → next acquired frames. Collect read-only DisplayManager,
   media-projection and SurfaceFlinger geometry tied to that trace's VD ID. A portrait
   fit transform into a landscape output narrows the suspect boundary, but does not
   prove which API or Android compositor lifecycle event caused it.
5. Border hypothesis: compare ingress raster/rotation, decoder submission, rotation
   UI application, fit requested dimensions, subsequent measured bounds/layout flags,
   actual content matrix and ancestor transforms. Determine whether requested
   1080×1920 stays measured 607×1080 across a subsequent layout versus a transient pass.
   Inspect the texture's measure spec/result pair and enclosing SDR/video/root calls:
   did Android deliver 607×1080, return that size under a 1080×1920 exact spec, or
   never invoke `onMeasure` after the LayoutParams change? Follow existing request
   calls and parent flags; do not treat an unobserved callback as proof of a missed
   event, especially when the report dropped events or started mid-traversal.
   Do not add a forced layout/resize to test this: that would change the experiment.
6. Only with explicit pixel-capture consent, trigger the existing one-frame sender
   snapshot and bounded receiver predecode sample close together during an armed
   window. Record snapshot PTS and GPU stall duration; natural-IDR timeout means
   **no playable receiver sample**, not absence of the defect. Do not force recovery.
7. Finish/delete, verify device cleanup, preserve private outputs/hashes, and compare
   tracing-disabled vs armed runs. Separate the strip's already-clipped encoder input
   from receiver-only four-sided scaling. No exact frame match is assumed.

The saved strip input was already clipped to `[0,921,1080,1080]` in a 2340×1080
sample and output to `[0,0,159,870]` in 1080×1920. Earlier full-frame sender samples
were 21m19.490s earlier. Later SurfaceFlinger linked the same projection/layer stack
to scale0.4615,Y921. These establish stage localization, **not a proven resize fix**.
