# Pressure-only Q5 audio buffering

Status: implemented; targeted JVM tests passed. Not yet device-validated.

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
