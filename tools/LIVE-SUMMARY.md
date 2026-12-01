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
