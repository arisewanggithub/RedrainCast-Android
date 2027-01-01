# Pressure-only Q5 audio buffering

Status: pressure-only buffering is implemented. The
[backlog catch-up extension](#backlog-catch-up-production-design) is a local
candidate under static review, not device-qualified. Current review fixes
and regression tests have not been built or run.

## Goal and scope

Retain arriving decoded-PCM bursts before overflow trimming, increasing buffering
quickly when Q5 is under pressure and reducing latency slowly when a smaller
ceiling can accommodate incoming PCM.

Q5 is the decoded/resampled PCM FIFO. Q6 is native AudioTrack padding. Changing
the Q5 target does not resize encoded admission or native output capacity.
Receiver-arrival jitter, source shortages, inserted silence, and underrun metrics
remain diagnostic only: their values and event counts do not drive the target.

This is retention protection, not an estimator of required jitter reserve or a
guarantee against every playback interruption.

## Target, ceiling, and frame arithmetic

- Start each audio epoch at a 50 ms target.
- Maximum target: 500 ms.
- Increase by doubling, capped at 500 ms.
- Above 150 ms, decrease by up to 100 ms without crossing 150 ms.
- At or below 150 ms, decrease by 25 ms, never below 50 ms.

Preserve the existing steady-state ceiling calculation. For sample rate `rate`
and integer target `T` in milliseconds:

```text
F = floor(rate * T / 1000)
C(T) = F + floor(F / 10) + floor(rate * 60 / 1000)
U = ceil(rate * 25 / 1000)
D = ceil(rate * 30 / 1000)
```

`C` is approximately 110% of the target plus 60 ms. At 48 kHz, targets of
50, 100, 150, and 500 ms have ceilings of 115, 170, 225, and 610 ms respectively.
The 500 ms cap applies to the target, not instantaneous FIFO occupancy.

Use wide intermediates and frame-domain comparisons. Round the combined
30 ms downward reserve once; do not separately round 25 ms and 5 ms.

## Bounded batch staging and refill

For each nonzero-output resampler conversion:

1. Stage all mapped spans without copying their PCM, bounded by
   `max(current remainder, steady ceiling) + one converted batch` (at most
   6,161 converted frames for the batch at 48 kHz). An above-ceiling remainder is allowed
   only for the bounded recovery exception described below.
2. Update production/average accounting once for the conversion, before native
   refill. Non-staged conversions retain their existing immediate compensation
   behavior; staged conversions defer that decision until refill completes.
3. Use the existing post-conversion refill to attempt native writes. Count only
   accepted writes, including partial writes, and stop on zero.
4. Calculate `q` from the residual FIFO, make one target decision, then trim
   any excess under the resulting ceiling.
5. After refill has finalized the target and applied any actual trim, choose
   and apply a due staged compensation before another conversion; it changes
   later resampler output, not the already-converted batch.

Keep span ordering, fractional source-unit mapping, partial-span discard
accounting, and discard-coverage invalidation intact. Do not independently
adapt between spans of the same conversion.

Zero-output conversions still update resampler/source accounting and refresh
the worker activity timestamp, so they can affect activity qualification and
start or reset pressure/cooldown evidence. Because they have no output, their
residual evaluation cannot increase or decrease the target.
Startup and preserved recovery retain their separate existing limits and
immediate non-staged compensation ordering. While the initial non-recovery FIFO
has not reached its 50 ms target and started, its admission limit is target plus
10 ms (60 ms). Each span is trimmed against that limit before the FIFO is marked
started, so an oversized first span can be trimmed before the first AudioTrack
write.
Once recovery ends, its live suffix can remain above the steady ceiling.
Allow that remainder, bounded by the larger of the steady ceiling and the
preservation limit (target plus one bounded resampler output batch), to stage
one conversion. Its transient bound is the larger of the current remainder
and steady ceiling plus one converted-batch bound. The existing post-conversion
refill settles the residual and trims under the resulting ceiling before any
next conversion or staged compensation; this does not enlarge preservation
admission or grandfather a steady-state ceiling.

A real-player JVM regression exercises audio-only recovery with an identity
resampler and a finite 3,921-frame native output. Two protected packets establish
an 8,640-frame source boundary. A subsequent live packet leaves 5,760 frames
after the boundary is written and preservation ends. Active head observations
then qualify: the next step's PRE refill writes one frame, leaving 5,759.
While that step resamples 960 frames, the mixer frees 3,000 frames (62.5 ms).
The POST refill leaves 3,719 frames, which fit the 50 ms ceiling with its 25 ms
reserve. The former non-staged fallback raised the target to 100 ms before
these writes; the staged remainder keeps 50 ms without dropping source PCM.
Variants with zero or 96 frames freed retain genuine residual pressure and
increase to 100 ms. A zero-output conversion leaves the exceptional remainder
unchanged and retains its source history; it can refresh qualification activity
but does not change the target or trim. This is a deterministic real
`AudioPlayer.step()` lifecycle, not physical-device validation.

## Output qualification and activity

Reuse existing worker-side native-head observations, independently of
diagnostic-panel caching. Do not add native timing reads or diagnostic locks.

Initial qualification parameters, evaluated at refill completion using the
head observation and playback-state sample taken before that refill:

- Head observation age at most 100 ms.
- Positive native-head advance within the previous 250 ms.
- No worker-observation gap exceeding 100 ms.
- Normal active playback, outside startup, recovery, and isolation.
- Recent accepted conversion activity, with a 250 ms freshness grace. A
  zero-output conversion can refresh this timestamp and affect qualification,
  even though it cannot change the target.

Successful writes are not head advancement. DAC timestamp age/validity is not
native-head observation age/validity. Synthetic or virtual output is
unqualified. A head regression, stale/invalid observation, or observation gap
over 100 ms resets head-progress and cooldown history. Inactive/virtual output
and epoch resets also clear the activity timestamp; ordinary head resets leave
it subject to the 250 ms freshness limit.

Use a worker-owned conversion-activity timestamp, not encoded-packet arrival
time. Check expiry of the previous activity timestamp before refreshing it,
including when an accepted source conversion produces zero output. Expiry
invalidates previous cooldown evidence; a new batch cannot retroactively
qualify idle time.

These are bounded practical proxies, not proof of continuous source audio or
physical audibility. Short inactive gaps within the activity grace remain
indistinguishable. Timing values require device validation.

Startup catch-up remains source-presentation based. At refill completion, its
check uses the output-timing presentation snapshot taken before that refill;
presentation progress during the refill is not reflected until a later refill.
It ends when that snapshot maps to the current target (50 ms initially), without
waiting for an arbitrary five-second interval. Temporary post-catch-up burst
growth within the existing FIFO bounds is not by itself evidence of false
accounting; add no time-based hold without reproducing such a failure. The
adaptation proof gates above still apply after catch-up.

## Increasing the target

Evaluate residual pressure against the current target before considering a
decrease, after actual write attempts:

```text
pressure = q + U > C(T)
```

Pressure resets decrease qualification even when the target is already 500 ms.
Head qualification and discontinuities are checked before refill, but occupancy
does not invalidate cooldown until the post-refill residual is known.

With qualified output, a residual above `C(T)` immediately doubles `T` as
needed, capped at 500 ms, until `q + U <= C(T)` or the cap is reached. For
soft pressure (`q <= C(T)` but `q + U > C(T)`), require 40 ms of observed
residual pressure before increasing on a nonzero batch. Falling below the
threshold or losing qualification resets that interval. This prevents a
normal 20 ms batch from undoing a decrease just before a coarse 40 ms head
update. The interval measures residual pressure: it neither proves native
capacity was free nor requires a head advance after pressure began. Recent head
progress is still required for qualification. From 50 ms, at most four increases
are needed in one decision.

For example, at 48 kHz a decrease to 75 ms with 4,699 residual frames can be
followed by a 960-frame batch while Q6 remains full. The 5,659-frame residual
exceeds the soft threshold of 5,640 but still fits the 6,840-frame ceiling.
A subsequent 1,920-frame native-head advance can clear the pressure before
the 40 ms interval expires. Only successful writes reduce Q5 in this example.

The increase restores the 25 ms margin, not merely batch fit. For example,
at 48 kHz a residual 150 ms FIFO sustained for 40 ms moves a 100 ms target to 200 ms:
the 100 ms target's 170 ms ceiling leaves only 20 ms headroom.

The triggering residual fits the new margin unless capped; a later pressured
batch can legitimately increase the target again.

Unknown or stopped output progress holds the target and invalidates cooldown
evidence. Existing bounded overflow handling still applies. At the maximum
target, retain what fits and handle unavoidable excess normally.

## Decreasing the target

Maintain a nullable worker-local `eligibleSince` monotonic timestamp.

- Initialize it on the first eligible, pressure-free observation.
- Preserve it across subsequent valid refills.
- Reset it on pressure, clipping, target changes, invalid observations,
  unknown/stopped output, inactivity, or lifecycle transitions.
- Evaluate elapsed time only while eligibility remains valid.

After 30 consecutive eligible, pressure-free seconds, consider a decrease after
a nonzero converted batch and its refill, provided `T > 50`. Above 150 ms,
try cuts of 100, 75, 50, then 25 ms, clamped to a minimum candidate of 150 ms.
At or below 150 ms, try only a 25 ms cut, clamped to 50 ms.

Commit the first candidate that satisfies:

```text
q + D <= C(candidate)
```

The residual FIFO fits the candidate ceiling with 30 ms headroom. Change the
target and ceiling, then reset the cooldown.

If candidate headroom fails without current-target pressure, keep the target and
the matured cooldown; retry on later batches. Do not restart 30 seconds merely
because a batch is too large for a decrease.

No settlement estimator, rolling peak/mean controller, grandfathered ceiling,
trial, or rollback is required. The soft-pressure interval is deliberately
bounded; a hard overflow is handled immediately.

## Preserved behavior and implementation boundaries

- Keep AudioTrack nominal, continuous SWR history, and the existing 2% compensation
  bound. Only staged compensation decision timing changes as described above.
- Raising the target does not pause playback or create PCM. An existing burst
  supplies reserve; otherwise actual occupancy builds through arrivals and
  compensation.
- Lowering the target does not discard queued PCM merely to reach that target:
  the residual check proves the FIFO fits the new ceiling.
- Keep startup and preserved recovery's existing separate admission bounds and
  source-boundary semantics. Do not apply steady-state trimming to preservation.
- Reset adaptation and observation history on new epochs, clear, isolation, and
  release. Do not couple audio adaptation to video or panel sampling.
- Remove the current jitter/stress-driven target decision path while retaining
  relevant diagnostic observations.
- Keep controller state small: target, cooldown and soft-pressure starts, worker
  observation/head history, last positive head advance, and last accepted
  real-PCM activity.

## Accepted limitations

Large residual queues can prevent decreases. A later burst can reverse a decrease
through the normal increase rule. Bursts beyond the maximum ceiling can still
cause trimming, even though increasing the target itself does not drop PCM.
Unknown-progress gating can prevent an otherwise useful increase and cause more
trimming after a decrease. Pressure-only control cannot detect every starvation
case, and the policy does not guarantee the lowest achievable latency. Head
updates slower than the soft-pressure interval can still cause an increase.

## Focused verification

Use existing test runners and focused tests for:

- Stable cadence, pressure-free cooldown, and a headroom-blocked decrease that
  succeeds on a later batch without another 30-second wait.
- Whole-batch/multi-span admission, including partial-oldest-span trimming.
- Single and multiple increases, restored margin below the cap, and cap pressure
  resetting cooldown even without a target change.
- Exact UP/DOWN equality and rounding at 44.1, 48, and 96 kHz.
- Successful writes with frozen head, coarse head updates, stale observations,
  invalid gaps, virtual output, and activity expiry before refresh.
- Zero-output conversion accounting, startup, preserved recovery, and
  isolation/epoch resets.
- Jitter, shortages, silence, and underrun observations alone not changing
  the target.
- Existing nominal output rate, resampler source mapping, and discard behavior.

Model reviews support implementation, not device-level playback claims. Compare
audible interruptions, inserted silence, discarded PCM, actual Q5 occupancy,
and A/V latency under repeatable bursty delivery before claiming improvement.

## Backlog catch-up (production design)

Enable catch-up in the normal build wherever the negotiated clock can use the
splice renderer and the receiver observes a single active physical output.
Use the active route, not a requested route. A route's device class does not
select a policy or a fixed head-uncertainty allowance. Decide eligibility
before applying the stretcher or alternate drift target. Unavailable route
observations and incompatible clock modes retain ordinary playback and drift.
Route changes must not carry eligibility or catch-up state forward; preserve
the existing route-change failure and reconnect behavior.
Catch-up reduces persistent decoded backlog; it does not change admission,
adaptive capacity, overflow trimming, or the 30-second downshift rule.
Keep the **500 ms adaptive target cap** distinct from the **610 ms steady FIFO
ceiling** at that target. The 150 ms exit threshold is an occupancy goal, not
a new capacity or a guarantee of sufficient jitter reserve.

### Rate policy and ownership

- In normal physical playback, observe residual Q5 after actual native writes,
  the existing target decision, and any trim. Use frame-domain comparisons.
  Begin entry evidence at 180 ms or more on a qualified refill with fresh
  nonempty source input. Require 100 ms continuously above or at that threshold
  in qualified observations, and fresh nonempty source input again at entry.
  A zero-output conversion or refill-only observation may clear evidence but
  cannot enter catch-up. Losing qualification, including a gap between
  observations over 100 ms, clears the entry timer.
- Request +3% on entry. While active, use +3% through 180 ms, ramp the
  requested rate linearly with occupancy to +10% at 350 ms, and cap it there.
  Apply ordinary rate changes at at most one percentage point per 50 ms of
  eligible playback after entry. At 150 ms or less, latch exit and ramp to
  nominal without re-entering until a fresh entry window. A safety cancellation
  overrides the ramp and requests nominal immediately.
- Use one rate owner. Select the steady-state command at refill finalization
  and apply it before the next PCM conversion. Neither the immediate
  conversion path nor the staged path may overwrite a catch-up command.
  Disable SWR drift compensation during catch-up and its exit ramp; do not
  multiply the two rates. Before any catch-up, use the existing drift policy.
  After an ordinary catch-up exit and nominal drain, cap only the target
  used to request slowdown at `min(adaptiveTarget, 150 ms)`, so the old high
  target cannot immediately rebuild the backlog. Keep this cap until the
  adaptive target reaches 150 ms or less, the adaptive controller next raises
  its target, or a safety guard fails. Do not arm the cap on a safety
  cancellation. Rebase the drift occupancy estimate when returning ownership
  so catch-up's conversion history cannot request a stale correction. Keep
  the existing drift deadband and +/-2% limit. Startup and preserved recovery
  retain their existing policy and ordering.

### Safety guards

Reuse the existing playback-head observations (at most 100 ms old, positive
advance within 250 ms) and also require a successfully admitted source packet
within 250 ms, measured in the same monotonic clock domain. A conversion of
already queued input is not proof of fresh arrival. After any wait for input,
recheck cheap time-based guards before converting; a refill decision may have
expired while waiting.

For the Q6 guard, keep the exclusive device-frame end of the last successful
generated-silence write for the current output epoch. Do not accelerate until
the observed pre-refill head has reached that end; total native padding can
include silence accepted in a previous refill. After that check, estimate
remaining source padding as `submitted - consumed` from the pre-refill sample
plus source frames actually accepted in this refill, less rounded-up nominal
consumption since the start of the native head read and a live head margin.
The DAC observation still uses its existing timestamp and completion time.
Budget nominal consumption during intervals when the head did not advance.
A smaller-than-nominal positive step alone cannot distinguish device clock
skew from publication lag, so it neither adds debt nor repays existing debt.
Above-nominal progress repays debt with fractional-frame precision; round
up only when applying the margin. An explicit observation reset or a
confirmed empty client queue clears it. Separately retain the
above-nominal part of the latest positive head step as a burst allowance;
use the larger of the debt and burst allowance, not their sum. A regular
sparse poll does not itself count as a burst. Without
recent head progress or enough reserve after the margin, do not accelerate. A new
silence write cancels acceleration regardless of the estimate. As a starting
floor, require the smaller of 10 ms and half the route's native buffer. Reuse
the estimate with updated elapsed time after an input wait. This is a safety
margin based on observed behavior, not a calibrated bound on future head
updates or proof of hardware presentation. Add no native timing reads or
diagnostic locks to the playback path.

Cancel on a failed guard, inserted silence, a source discontinuity, or loss of
normal playback (startup, recovery, virtual output, isolation, or epoch
change). Clear rate and entry evidence. Cancellation must prevent further
accelerated conversion. Catch-up itself never rewrites already queued or
submitted PCM; existing discontinuity and teardown rules still apply.

### PCM and timeline contract

Use a bounded, pitch-preserving streaming time stretcher upstream of Q5.
Run it on PCM with original source mapping after SWR, leaving AudioTrack
nominal. Do not widen the native SWR +/-2% guard: sample-rate compensation
at fixed device rate changes pitch. The shipped FFmpeg package disables
`libavfilter`, so `atempo` is not available in the existing build. A bounded
overlap-add stretcher is a candidate, not an existing dependency or a selected
implementation. The nominal path must not acquire the stretcher's lookahead.

Commit each conversion result as one worker-owned update: emitted PCM with its
per-span source position and source support, newly accounted original-source
intervals, and retained-buffer change. Distinguish source already accounted for
in output, pending source still owed to playback, and retained overlap history
used only for processing. Overlap history may contribute again to output
support but must not advance the accounted source frontier or be replayed as
pending source. Account for output trims separately, when PCM is removed from
Q5 rather than handed to the device.

- After the ordinary exit ramp, or immediately on a safety cancellation with
  continuous source, settle pending source at nominal rate in source order
  before bypassing the stretcher or resuming drift compensation. Place it
  after old Q5 output and before newer PCM. Release overlap-only history
  without emitting it as pending source.
- Mark a new source region before SWR at the existing original-source gap
  or overlap check. One source unit is one millionth of an original sample,
  independent of output frame count. Compare the absolute difference between
  the next start and previous end directly against `sampleRate` in source
  units, inclusive and without rounding to whole samples. This is one
  microsecond (48,000 source units, or 0.048 samples, at 48 kHz).
  Carry the region through delayed source mapping. Reset the stretcher before
  feeding the first mapped span of the new region, even mid-batch. If SWR
  mapping cannot separate a mixed or unmapped output span at the boundary,
  reset before emitting that span on the bypass path and preserve its
  existing mapping status; do not feed it to either region's stretcher state.
- On a source boundary or epoch teardown, discard unrepresented stretcher
  tail and record its original-source duration as a transition discard;
  release overlap history without counting it again. Keep existing Q5 and
  presentation invalidation and teardown behavior.
- Charge actual retained PCM, including overlap history, to the existing
  audio budget until released. Bound retained input, history, and emitted
  batches across both stages, including nominal drain. If a drain would
  exceed the staging bound, split it into bounded batches and settle each
  batch through the normal refill/trim path before admitting the next.

No output span may derive its PTS or infer audible source support solely from
an output-frame index or the requested ratio. Catch-up tracks three different
quantities: original units consumed for backlog accounting, a device-frame
position for video scheduling, and exact original intervals for coverage and
recovery proof. At a waveform splice, the Android estimated scheduler follows
the oldest contributing branch until only the forward branch remains. Video
interpolates native device frames between two qualified DAC anchors, rounds down
to an accepted frame, then resolves the frame through an immutable bounded
write map. It does not interpolate source PTS over a splice jump. DAC evidence
loss or unmapped output clears the old bracket for this path; video waits for
a new bracket. That position is an estimate, not proof. Partial writes publish
only the accepted prefix; zero writes publish nothing. A splice does not
connect or extend exact discard coverage, prove recovery, or itself create a
source-clock discontinuity.
Unmixed writes can still establish fresh, local coverage beyond a splice,
without restoring the contiguous discard cutoff for the epoch.

New brackets reject an expired left DAC sample and gaps over 80 ms. Q5 also
checks both anchor ages at each guard, including after an input wait. A
duplicate right sample cannot renew those ages; video may still use the
historical bracket within its existing delayed-scheduling window. Existing underrun and compensation timing
reads can revoke the bracket without taking another native sample. Once a
mixed write is accepted, the retiring playback generation can add only an
exact contiguous played cutoff to the sender's recovery cutoff. Accounting
progress and the position used for A/V scheduling cannot trim recovery PCM.
For legacy non-deferred PCM recovery with that proof-only policy, a packet
rejected by the existing 250 ms startup gate leaves the admission queue as a
whole packet. It is independently decodable and at most 120 ms long. This is
not an inferred trim cutoff; the next packet gets its own admission decision.
If none is usable, the original startup deadline still applies with an empty
queue. When device mapping first appears, video can still use a confirmed
historical plain bracket, but it cannot interpolate across the unverified
transition to the first advancing mapped anchor.

### Release checks

- At constant 1.10x with steady input, output from new source is `1/1.10` of
  nominal, so a 500 to 150 ms Q5 drain takes 3.85 seconds in the ideal
  zero-lookahead model. This is a frame-accounting check, not a recovery-time
  promise for a ramped controller or a jittery network.
- In worker tests, exercise equality at the thresholds, a one-batch spike,
  stale observations during an input wait, partial/zero writes, silence,
  source and epoch discontinuities, and rearming. Test a nonempty retained
  tail on ordinary exit, continuous-source cancellation, and reset; verify
  source intervals are not lost, replayed, or counted twice. Verify ineligible
  paths keep the existing drift behavior. Hold the adaptive target at 500 ms
  with steady input and verify no catch-up/drift cycle. Test a mixed SWR
  batch that crosses a source boundary, old silence still in Q6, and repeated
  bursts after ordinary exit near 150 ms. Check that a failed reserve guard
  restores the original drift policy without requiring another catch-up.
- On actual devices, compare identical clean, burst, sustained-jitter and
  input-gap traces with the current release. Define the measurement window
  for each fixture before running it: start at the first scheduled delivery
  and end at a fixed offset including the recovery tail. Timestamp each
  completed refill on the receiver's monotonic clock. Integrate time at or
  above 450 ms by holding the last post-refill Q5 sample until the next
  sample, clipped to the window; start from the initial queue state and
  record queue resets explicitly. Require less time above this threshold
  on fixtures that exhibit persistent backlog on the baseline. Report time
  near the current ceiling separately as a pressure diagnostic. Where the
  baseline drops audio, require less dropped original-source duration; require
  no new drops on zero-drop traces. Measure original-source units removed
  by trims (including partial spans), not the current dropped output-frame
  counter; report transition discards separately and include them in the
  total. Intentional time compression is not a drop. Report both Q5 and
  the latency of the same identifiable markers from source capture to
  measured device presentation, using a common or calibrated time base.
  AudioTrack enqueue time is not presentation. Report missing markers
  separately rather than omitting their loss from the comparison. Require
  no increase in underruns or inserted silence, no audible pitch or transient
  regression, and no worse A/V presentation error on eligible routes. Include
  sustained speech and music. Record validation evidence by build, fixture,
  codec, clock mode, and device/route; include both passing and failing cases.
  The shipped app does not consult test reports or a per-device allowlist.
  Exercise ordinary and strict clock modes, valid and invalid source mapping,
  unicast versus broadcast or multi-sink routes, and regular head polls versus
  actual publication stalls.

### Implementation and qualification status

The normal build contains a bounded PCM stretcher. It copies the waveform at
nominal sample spacing and removes short intervals at waveform-matched
crossfades; it does not change AudioTrack speed or widen the SWR guard.
Each window consumes its own source, so there is no overlap history to
replay on drain. Only PCM not yet represented by an emitted window is drained
in order or discarded at a source transition. Source position, crossfade
support, and original-source accounting are separate. The receiver's
worker-owned post-refill state exposes residual Q5, accepted source, trim
units, and transition discard units only through an internal, explicitly
enabled test seam. Normal configured refills do not allocate or publish this
state; debug diagnostics allocate it only when an emission is due. It is not
a capture or replay facility.

When Q5 empties during refill, settle its staged batch before admitting a
retained overflow suffix. Before generating a low-padding silence cushion,
cancel acceleration and drain any playable stretcher tail into Q5 first.
Real PCM keeps its source order and is submitted once; an incomplete window
is not a reason to put silence ahead of already accepted source.
Empty accepted stretch conversions still stage an empty batch to refresh
conversion activity, without changing the target or supplying fresh output
for catch-up entry.

Split staging copies only the bounded Q5 prefix. The suffix scratch is reserved
with the stretcher. Before accepting a split, separately reserve the exact
suffix-copy bytes; insufficient input budget fails the audio lane explicitly.
That charge transfers to every Q5 span referencing the copied array and survives
nominal exit and re-entry. Partial consumption/trim does not release the charge;
the final FIFO reference removal does. Release completed charges after all
native writes and final trim, before catch-up entry allocates new storage,
without taking admission locks from the
FIFO consumption path. Completed suffix bytes cannot falsely reject a fitting
re-entry reservation at the input-budget boundary.
Retirement clears FIFO references and all reservations, including on audio
failure. Q5 must not retain the full combined prefix/suffix backing array.
Stretcher output arrays are sized to emitted PCM, not unused builder capacity.

Read the accepted-admission timestamp before sampling the injected monotonic
clock for the guard. A concurrent newer admission cannot make that snapshot
appear to come from the future; genuinely future timestamps, stale admission,
and stale head/reserve observations still fail the unchanged age bounds.

Qualification queries the current active route before conversion, rather
than trusting a main-looper routing callback cache. Installed SDK 36 stubs
expose `AudioTrack.getRoutedDevices()` and the SDK API database marks the
multi-device method as added in 36. On API 36+, require exactly one reported
known physical sink; a first device does not qualify a simultaneous second sink.
API 30-35 expose only the single-device query, so simultaneous sinks cannot
be ruled out with that API. Live polling and routing callbacks share atomic
route identity/invalidation, preserving the reconnect failure when an
established active route changes or disappears. Capture the state before each
native query and commit only against that exact version; every successful query
advances the version even for an unchanged speaker. Stale observations requery
within four attempts and otherwise fail closed for that refill. An inconclusive
or temporarily unavailable query does not latch player route invalidation:
the next valid observation can qualify again. Sticky invalidation requires the
tracker's confirmed loss/change or a different valid non-null route identity.
Pause/close mark the state
inactive before their native operation, and successful play enables querying;
in-flight samples cannot commit across those active-state changes. This avoids
committing an old startup empty-route observation after a newer query already
established the speaker. These queries are correctness
gates, not diagnostic timing reads. They are not atomic with a later conversion:
a switch after the query is caught by the next query/callback, not retroactively
prevented. No device-specific head uncertainty is inferred from this check.

When Playback Statistics is visible, its existing audio snapshot carries the
requested Q5 catch-up speed (for example, `1.00×` or `1.08× · Catching up`).
This is the Q5 controller request, not SWR drift compensation, AudioTrack
speed, or measured drain. Missing or stale audio statistics show `N/A`.

Debug builds publish `event=AUDIO_Q5_CATCH_UP` at most once per second through
the existing bounded, nonblocking audio diagnostic dispatcher. Formatting and
logging run on its consumer. The record contains actual decoded codec and
clock mode, last observed route type/count/generation, eligibility, specific
guard block, entry/settling/acceleration decision, rate, Q5/target, accepted
frames and retained source. There are no extra native timing/route reads for
this diagnostic and no release-build logging or default refill-snapshot work.
Variant-aware regressions expect the exact one-second debug emission threshold,
but verify event absence in release rather than waiting for a debug event.
Dispatcher drop counters remain visible; these best-effort records are not
release qualification evidence.

In a Galaxy-to-OnePlus cast, PCM/ESTIMATED playback on one built-in speaker
was ineligible despite sustained Q5 pressure. The clock-mode gate rejected
the path before it could qualify for catch-up. The user reported no issue
with the updated sync-on speaker path. This is qualitative acceptance, not
paired calibrated release evidence or a result for other routes or profiles.
Keep Sync video to audio on for the reproduction. Wire `raw` negotiates
48 kHz stereo s16le and decodes as `pcm`;
an estimated capability with sync enabled selects Android estimated timing.
Stream recovery capability alone does not select that clock mode.

Standard debug and release builds use the same eligibility policy. No release
evidence ID or device-class list gates normal operation. The matrix describes
renderer and runtime eligibility, not a claim that every eligible device has
passed calibrated testing.

| Negotiated clock | Raw PCM, single active physical sink | Opus, single active physical sink |
| --- | --- | --- |
| Legacy / independent | Eligible under live guards | Eligible under the same guards and decoded source continuity |
| Android estimated | Eligible with a fresh qualified native timestamp and source mapping | Also requires valid coded PCM origin, decoded duration and continuity; absent origin negotiates no estimated Opus clock |
| Attested | Existing playback only; splices do not supply one exact qualified source anchor | Same; attested coded origin and decoded count/continuity remain mandatory |
| Windows estimated | Existing playback only; splices cannot guarantee a raw-anchor bracket under the Windows-v1 rules | Same; canonical coded origin, 960 decoded frames per AU and deferred-v1 are mandatory |

Earpiece, wired, USB, Bluetooth (including LE), HDMI and other single physical
sinks use the same live guards as a built-in speaker. Unknown, virtual/discard,
remote submix, BLE broadcast, observed multi-sink, and changed routes do not
qualify. A single BLE broadcast route entry can represent multiple receivers;
unicast BLE devices use the normal single-sink check.
API 30-35 can report only one sink; see the route-query limitation above.
Startup, recovery preservation, stale source
admission, stale head/timestamp evidence and insufficient padding retain the
existing fallbacks. Once startup settles, exercise repeatable jitter that
leaves at least 180 ms in Q5 for 100 ms of qualified refills.

The two exact-clock profiles cannot use the crossfade renderer on any route.
Attested pacing consumes the original
source mapping at the actual native timestamp; if that mapping is unavailable
it retains its independent video anchor without claiming sync. Windows-v1
requires two mapped raw native anchors, at most 80 ms apart in native **and**
source time, with the negotiated slope bounds, and waits when no bracket
exists. Its no-fallback policy cannot be replaced by Android's splice
position estimate. Ignoring mixed anchors is not a general alternative: a
45 ms sound-device timestamp cadence can remain at the same phase of the
15 ms splice hop indefinitely and every sample can land inside a crossfade.
Retimestamping an unmixed frame would fabricate a native observation.

An unmixed waveform-matched cut can preserve a single source coordinate:
copy real PCM at its original sample rate on both sides of a matched seam,
and record the omitted samples as a hole, never as played support. Attested
video can use the next exact DAC point, subject to its existing 50 ms skew
gate. This applies to PCM packet PTS and, after deferred-v1 bootstrap and
decoded-origin validation, to attested Opus. It is not enough to qualify the
renderer: even a good match on periodic audio can omit an isolated
transient or a source marker, and a poor match on aperiodic audio can create
a click. Phase-preserving copies cannot both retain every source frame and
consume more than one original frame per output frame at nominal device rate.
The host-only `python tools/q5_attested_seam.py` experiment compares +3% and
+10% with untouched source samples at 48 kHz. Its 15 ms hop searches at most
49 offsets, comparing the entire prospective omission to both neighboring
windows and rejecting excessive seam jumps or shape errors. A rejected hop
plays nominal and accrues no omission debt. The JSON reports attempted,
accepted and rejected seams, longest rejection run, source omissions,
and achieved drain in ms per second of output (not live Q5 occupancy).
Jump and flank error are in normalized full-scale units. Reported markers
are source-identity labels, not an input to selection: even a waveform-
identical periodic seam can omit a labeled source instant. Absent seam
metrics are `null`, not zero. The built-in original fixtures cover periodic
and nonmatching tones, isolated transients and synthetic speech-like
material. The thresholds are experimental, not listening or route criteria.

Run `python tools/q5-attested-seam-test.py` for the host invariants. Before
any runtime integration, add sustained music and speech, measure recorded
output and listening quality, then verify presented single-source anchors
before, at and after cuts on the speaker with a calibrated capture rig.
Check existing skew, recovery and exact coverage, including omitted
markers. Do not assume a seam that matches one waveform is safe on all
material or that rejected seams leave enough net drain under load.

Windows-v1 has a second blocker even with perfect single-source coordinates.
A valid 80 ms native cadence leaves no room for sustained compression:
at the +3% entry rate an 80 ms interval advances source time by 82.4 ms on
average, beyond the 80 ms source limit even though the 0.5–2 slope is valid.
Over consecutive maximum-cadence intervals, requiring every source advance
to be at most 80 ms constrains the total advance to at most nominal.
Unmixed cuts additionally fence a bracket on each omitted interval; an
exact source point after a real gap is not evidence that the gap was played.
This affects both Windows RAW and Windows Opus once priming/bootstrap is
complete. A route qualification could measure shorter native cadence but
would not make brackets across omitted samples legal, nor establish a
guarantee for arbitrary cadence by observation alone.

For Windows, the feasible direction for sustained compression is a new
opt-in capability and selected profile on both endpoints. Specify how
accepted device-frame mappings and independently validated source-support
bounds allow conservative pacing through a renderer seam; keep native
freshness and ownership, distinguish renderer omissions from input gaps,
and continue to fence missing mappings, padding and replacement. A sender or
receiver without that capability keeps Windows-v1 unchanged. No pacing
estimate may become a destructive cutoff. Raw retirement retains exact
DAC/contiguous coverage; V4 Opus COMMIT/bootstrap and positive-PCM COMPLETE
remain lifecycle events, not played-source proof. No catch-up renderer
is enabled for either strict profile.

JVM fixtures exercise scheduling, source coverage, proof separation, and
guard/fallback behavior. They do not establish device timing, perceptual
quality, or end-to-end latency. Quantify those with paired capture/presentation
and fixed-window traces plus speech/music on the actual routes. Stretched
support remains insufficient for strict presentation proof or destructive
recovery decisions.
