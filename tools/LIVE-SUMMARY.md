# Live diagnostics collector

On the sender, save **Allow unpaired LAN / VPN diagnostics** in sharing
settings. It is off by default. Allow any Android network permission requested
by the OS. Use the diagnostics status button to find a sender endpoint.
No receiver setting, receiver dialog, identity display, or per-cast opt-in is
required. The endpoint is unauthenticated plaintext: anyone able to reach it
can collect diagnostic metadata and control diagnostic captures. Only enable
it on trusted networks; disable it and save to revoke access.

Start the collector before the cast (substitute the sender endpoint):

```powershell
python tools\collect-diagnostics.py --live-records --lan --sender 192.168.1.2:43211 --wait 180 --duration 180 > .\live-records.jsonl
```

The collector waits up to `--wait` seconds (1–600, default 180) for an admitted
cast, then collects for `--duration` seconds (1–180, default 180). Before
waiting it reserves the next sender capture; `senderPrearmed` in the output
reports whether that succeeded or a cast was already active.
Use a private output location; stdout contains potentially sensitive structured
metadata, and warnings/errors go to stderr. On a compatible Android receiver
the sender proxies bounded receiver records over the admitted cast control
session. The receiver has no diagnostic listener. This does not start or stop
casting or require receiver interaction.

For an explicit, LAN-diagnostics-only video isolation experiment, add
`--video-cut RECEIVE_DROP`, `QUEUE_DROP`, or `DECODE_DROP`. The collector records NORMAL/cut/NORMAL phases over
the requested duration and emits `live-isolation` status lines, for example:

```powershell
python tools\collect-diagnostics.py --live-records --video-cut DECODE_DROP --lan --sender 192.168.1.2:43211 --duration 180 > .\live-isolation.jsonl
```

The receiver applies the cut asynchronously at a video-worker boundary; accepted is not the
same as effective. DECODE_DROP still feeds the real decoder and makes one
non-rendering release attempt for every decoded output; release failures remain
playback failures. RECEIVE_DROP observes complete, normally validated access
units at the current video owner, then disposes them before queue admission.
Its media-lane-owned validator retains first-keyframe and monotonic-input-PTS
checks, seeded from the activation boundary after the worker has accepted the
startup keyframe (until then activation remains pending), and has its own HDR validator;
the worker draining pre-existing queue entries never shares that validator.
Owner, generation and mode-epoch checks fence the actual disposal decision.
QUEUE_DROP uses the real bounded offer/admission/dequeue path, then disposes
compressed units before decoding; real capacity rejections remain recovery
events, not intentional disposals. Predecode cuts require negotiated V3 stream
recovery. Audio and its native clock continue unchanged.
Use `--audio-cut RECEIVE_DROP`, `QUEUE_DROP`, or `DECODE_DROP` to select audio
instead. Audio cuts require negotiated V3 recovery and independent video timing.
PCM has no compressed decoder and rejects DECODE_DROP; AAC and Opus use their
real decoded PCM boundary. The receiver retires the audio owner before requesting
recovery and confirms NORMAL only after the new generation and audio epoch prove
fresh source progress. Audio and video scheduling remain independent.
Receive evidence describes packet timing validation, not full compressed
bitstream validation. Counts and byte sizes do not establish audio audibility.
Native output may contain work from before activation; cross-boundary and
cross-writer alignment remain unknown. Decode-drop counts are disposal attempts;
AAC buffer release attempts, successes and failures are separate. Audio queue-dequeue
metrics are unknown in DECODE_DROP; decoder metrics are unknown in predecode modes,
and AAC metrics are unknown for non-AAC audio. `pendingQueueOffers` is unknown for
both tracks because completed, rate-limited snapshots cannot reliably describe a live
offer. During an audio cut, the statistics
panel labels audio isolated and reports audio observations unavailable/stale
when the worker has stopped updating them.
The receiver lease lasts 30 seconds from effective activation and is not
renewed by a repeated command. The collector requests restoration no later than
20 seconds after its first cut request, or at the planned A2 boundary if
earlier; response and transport delays can still cause expiry. Status polling
is bounded and an unavailable or expired status is not proof of effective mode.
If restoration encounters a pending cut, the collector refreshes that same
command before retrying NORMAL; retries do not renew the receiver lease.
Sender control-queue admission rejection reports retryable `BUSY`, not a permanent
transport failure. Mode polling retains the same command sequence and one-second
sender cadence; record fetching retries the unchanged cursor at its existing pace,
without extending the source-contact or collection deadlines. Other send failures
remain `TAIL_TRANSPORT_FAILED`; delivery is not assumed to have been rejected.
Once the session ends or tail draining begins, mode polling stops and record
fetching continues for the bounded tail window.
Disconnect, explicit stop, or local expiry asks
the video owner to restore NORMAL. Observable revocation requests restoration;
an unobservable collector disappearance is bounded by the fixed receiver lease,
not an instantaneous restoration promise. A timed-out transition/restoration reports
BLOCKED or unknown rather than claiming the requested mode is effective.
The original restoration remains fenced to its owner and experiment after a
deadline: late cleanup or verified recovery can confirm NORMAL, while the
deadline result remains BLOCKED.
The experiment is opt-in per collector invocation; LAN diagnostics remains its
only enablement and playback stays NORMAL by default. Phase comparisons remain
`unknown` unless matched offered load, configuration/content, coverage and
generation can all be established; these counters alone prove neither loss,
bit-perfect delivery nor cross-clock latency.
The video worker publishes immutable, coherent input/output counters at a
requested worker boundary, at most once per second during a cut (with final
publication on restoration or failure). `snapshotAtNs` is receiver-local, and a response
may contain an older publication while the next is requested. Coverage is
`unknown` during transitions or when the owner/generation is unavailable.
Known receive-transition overlap, pre-existing queue work in a predecode cut,
and held/waiting work are reported explicitly and make that experiment's
coverage unknown. Receive-path errors and stale units are counted when the
owning experiment is observable; normal error/recovery handling is unchanged.
Any observed queue admission or dequeue also disqualifies receive-only coverage,
even when the activation-boundary queue sample was empty. An offer crossing an
ingress change also marks the affected experiment as overlapping.
Receive and worker snapshots are individually coherent, with separate timestamps;
their cross-writer window alignment remains unknown. Receive counters distinguish
validated access units/bytes, real queue admissions/rejections, and intentional
receive disposals. Worker counters distinguish actual dequeues, predecode
disposals, and a packet already waiting at activation. Codec-input bytes are encoded access-unit bytes; output bytes are nonnegative
sizes reported by the codec, not necessarily decoded pixel bytes. A held
picture present at activation is separately counted. Purge and native in-flight
totals remain unknown (no queue scans); these snapshots do not
establish matched load, loss, or one-to-one frame correspondence.

On predecode restoration the original video worker owns native decoder
retirement at its boundary. Only after successful retirement does a diagnostic
control timer request the existing negotiated V3 recovery. The ordinary resource
slot then releases an already retired owner without joining or freeing an active
decoder, and installs the new generation. No replacement is requested while
retirement is stuck; status becomes BLOCKED. NORMAL is confirmed only after the
new decoder's existing verified-keyframe/recovery proof. Old-generation and
dependent pictures cannot bypass that gate. Timer scheduling/cancellation stays
off media workers; worker acknowledgements publish bounded atomic state only.
Recovery exceptions leave explicit BLOCKED failure details and an asynchronous
receiver diagnostic failure event; late timer proof cannot replace that state.
The collector first confirms NORMAL/recovery before requesting B, and confirms
recovery again for A2. Warmup, transitions, unmatched sender offered/encoded/sent
load, and incomplete or unalignable windows are not usable A/B evidence.
`live-isolation-sender-evidence` reports existing actual encoded, accepted/rejected
completed queue-offer, and whole-message-send counts over their sender-local
summary windows. In-flight offers and cross-phase alignment remain unknown;
completed offers are not a complete offered-load measurement.

**Coverage is not guaranteed complete from cast start or through its end.**
With `senderPrearmed: true`, sender capture begins at sender session start. A
compatible receiver prepares capture asynchronously before session admission;
the receiver source reports `startCoverage: "prearmed"` when it was ready.
Preparation that is unavailable, still running, or conflicts with another
capture does not delay casting: collection fails with `PREARM_UNAVAILABLE`
or `UNSUPPORTED` instead of silently starting late. A current-cast attachment reports
`startCoverage: "late"` and cannot reconstruct earlier events or counts.
Receiver audio interval deltas are derived from
cumulative counters on an asynchronously bound audio worker; unavailable,
changed or delayed baselines and native reads are
marked in the records. Sender summaries put cumulative PCM read counts, bytes, frames, empty reads and
failures in `senderAudio`; these are capture metrics, not receiver playback or
silence metrics. Counts start with capture admission, and the separately sampled
atomic fields do not represent a single instant. `audio` remains null on sender.
Summaries sample every five seconds; a final sender summary is attempted when
its session ends. Records
are bounded and may be sampled, dropped or evicted: inspect source loss
watermarks and sequence gaps rather than treating the stream as a full log.
The first sequence gap is unknown. A retention eviction counter can include
records already fetched successfully: it does not, by itself, count missing
collector records. Sequence gaps, intentional skip events, and producer
admission loss are separate evidence and must not be added as independent losses.

The admitted transport batches up to 128 ordered records per response using
bounded zlib compression (64 KiB expanded / 4 KiB compressed); the collector
expands these into ordinary `live-record` lines. Oversized or poorly compressible
records fall back to bounded individual-record chunks. This increases throughput,
but does not guarantee every event under arbitrary event rates or network delays.
The collector paces busy requests to at most 16 per second, counting request
latency toward that interval instead of adding a fixed delay after each pass;
idle sources are polled more slowly. Use the updated collector with the matching
sender/receiver APKs.
If more than 1,024 retained records are waiting, the source may jump to its latest
summary to keep cumulative metrics timely. `live-records-skipped` explicitly
reports the sequence range crossed and how many still-retained records were
skipped; other missing sequences in that range are not attributed to this
selection. Those skipped records, including any logs, are not delivered later.

The collection ends at duration, session retirement, failure, revocation or
disconnect. After normal retirement, an already attached collector can drain
retained sender and receiver records through their terminal records for at most
ten seconds. A collector that pre-armed the cast can also first inspect and
fetch after a short cast has ended, while that same tail lease remains valid.
This does not extend the deadline or permit attaching to a replacement cast.
The retired control connection is owned by a bounded diagnostic
worker, not media playback; it closes on timeout, disconnect, revocation or a
replacement cast. Handoff is best effort: an unavailable worker, unsupported
peer, failed transport, fatal stop or incomplete source can truncate the tail.
The final `live-records-ended` line reports per-source `tailStatus` (`drained`,
`truncated`, `timeout`, `transport_failed`, `fenced`, or `unknown`), `tailUnknown`, unannounced
sources, partial records, outstanding requests, and the reason (`duration`,
`session_ended`, or `error`). `drained` means the retained source terminal was
reached, not that producers, source sampling, or earlier records were lossless.
Its additive `sourceWatermarks` map holds the latest validated source watermarks
from each successful fetch, including pending, ended, chunked, and batched
responses. A `null` value means no usable watermark was reported, either because
no response was received or because received watermarks were null; it is not a
zero-loss report. These source counters do not establish tail completeness, and
retention evictions are not added to network or collector loss.
When the connection fails before the session is identified there is no final
line; the command reports the error and exits nonzero. Bytes already delivered
cannot be retracted. Unsupported peers, busy recorders, lost chunks and
unavailable sources are reported rather than silently replaced with telemetry.
Collector disconnect or saved-consent revocation fences the sender and sends a
best-effort cancellation to the admitted receiver; a lost cancellation is
bounded by the receiver's 60-second lease. Bytes already delivered cannot be
retracted.

The separate `--live-telemetry --lan --sender ...` mode is a lossy latest-value
current-cast telemetry view, not a summary/log stream. Experimental draft
live-summary v1 and production v4 remain gated and are not this workflow.
See [remote diagnostics](..\protocol\REMOTE_DIAGNOSTICS.md) for wire and
security details. No physical-device or cross-platform interoperability result
is implied by local tests.
