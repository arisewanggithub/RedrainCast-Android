# Modeled Android V4 local harness

The Android and Windows modeled readiness checks require SCPY wire version 4.
Evidence schema revisions are independent of the SCPY wire version.

This test-only harness runs the actual Android `ReceiverServer` and `SenderSession`
cores in separate parent-owned Robolectric JVM processes. Capture, H264 decode,
PCM output, and PCM resampling are explicitly modeled. This is **not** an Android
app, device test, native decoding/playback test, or proof of Windows interop.
No ADB, deployment, discovery, or non-loopback networking is used.

Build the test runtime with the installed x64 Java 21 (Robolectric's native JVM
support does not support Windows ARM64). Python uses the installed native ARM64
interpreter. Do not install toolchains into the checkout:

```powershell
$env:JAVA_HOME = [Environment]::GetEnvironmentVariable('JAVA_HOME_X64', 'User')
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$env:ANDROID_HOME = [Environment]::GetEnvironmentVariable('ANDROID_HOME', 'User')
.\gradlew.bat --offline -I tools\android-harness.init.gradle :app:androidHarnessClasspath :app:testDebugUnitTest --tests 'dev.redrain.cast.harness.HarnessTransportTest'
python tools\android-harness-test.py
python tools\android-harness.py self-test
python tools\android-harness.py command
python tools\android-harness.py manifest
```

`command` returns a JSON `argv` array and `cwd` for a parent to spawn **directly**.
The runtime descriptor is generated under the ignored build directory. The child
reads UTF-8 NDJSON commands on stdin and writes only UTF-8 NDJSON events on stdout;
JVM/Robolectric diagnostics go to stderr. Keep stdin open until `finish` completes.
The exporter requires the already cached API30 Robolectric instrumented jar and
sets offline resolution explicitly. `manifest` lists and SHA-256 hashes the
runtime descriptor, all classpath files, referenced Android test resources,
instrumented Android jar, Java runtime files, and harness source/tools. Shared
outputs and caches are mutable: compare this manifest before and after a run.
Checks include added/removed classpath files and the exact manifest file hash.
`interop` and `telemetry-interop` require explicit `--windows-root`,
`--windows-bundle`, and `--android-manifest` paths. There are no machine-specific
defaults. `--android-manifest-sha` must match the handed-off manifest.

Commands:

```json
{"run":"r","scenario":"baseline","id":"start","command":"start","role":"receiver"}
{"run":"r","scenario":"baseline","id":"start","command":"start","role":"sender","port":12345}
{"run":"r","scenario":"baseline","id":"stop","command":"stop"}
{"run":"r","scenario":"baseline","id":"finish","command":"finish"}
```

Each child accepts one role/run/scenario. Correlation fields are 1-80 ASCII
letters, digits, dots, underscores, or hyphens. Events carry the current command
`id`, `run`, `scenario`, `event`, and `mode: "modeled"`. Receiver `ready` includes
`host: "127.0.0.1"`, `protocol: 4`, and the actual port **only after** binding `127.0.0.1:0`.
The runner also inspects the actual `ServerSocket` and rejects wildcard,
non-loopback, closed, or unbound listeners. A focused real-core binding test
covers that guard.
Sender `started` reports `protocol: 4` and is distinct from `accepted`, which follows the real core's
validated ACCEPT and media attachment before modeled capture starts.

Proofs include `kind`, numeric `track`/`generation`, and decimal-string `ptsUs`
from actual source access units, never wall-clock substitutes or manufactured
packet ordinals. Kinds include `source-queued`, `video-rendered`,
`audio-submitted`, and actual receiver recovery-control proof state names.
Audio proof is projected from the real V4 completion control after the modeled
output's qualified source presentation. The synchronous control-write seam observes
the actual flushed write without replacing the core's proof callback. The general
control observer is asynchronous and must not be used as a before-write fence.
The output clock is explicitly modeled; this is not audible playback proof. Encoded
payloads, control JSON, tokens, and secrets are never emitted.

Sender `stop` requests real core STOP. `stop-sent` observes actual written control
bytes; receiver `session-end-sent` observes successful core control writing;
sender `session-end-observed` observes actual read control bytes.
`finish` requires SESSION_END evidence and cleans up before emitting one terminal
`{event:"terminal",ok:true,code:"OK",recovery:"untested"}`.
It also requires both track proofs and modeled source/output disposal.
Duplicate IDs, unknown fields, unsupported commands, and invalid transitions fail.

Limits: 16,384 bytes per input/output line, 64 input commands, 1 MiB input/output,
256 pending events, 4,096 ordinary events. Playback publication uses a bounded
lock-free queue; only its owner serializes/writes stdout. Any overflow explicitly
fails and reserves one best-effort terminal event. A 90-second child deadline,
bounded core cleanup, and parent process deadlines prevent orphaned runners.
The parent must fail for a missing/duplicate/failed terminal or nonzero exit,
and terminate only the exact children it created. Closed/blocking pipes cannot
guarantee terminal delivery; missing delivery is failure, not success.

Recovery is **untested** by this minimal baseline runner. Do not substitute
reconnection or generation counters for actual same-socket track-local recovery.
Cross-platform verification remains pending until both owners agree the contract
and run Windows sender -> Android modeled receiver **and** Android modeled sender
-> Windows receiver. The parent adapter keeps each protocol separate:

| Android | Definitive Windows contract | Meaning |
| --- | --- | --- |
| `run`, `baseline` | `runId`, `dual-track` | Correlated run, separately validated scenarios |
| receiver `ready.port` | receiver `ready.port` | Actual loopback bind; used to launch peer sender |
| sender `started` | sender `ready` | Process startup, not admission |
| sender `accepted` | `sessionAccepted` | Validated sender-core admission |
| `source-queued` | `source` | Offered input only, never output proof |
| `video-rendered`, `audio-submitted` | `packet` | Explicitly modeled output, match original source PTS |
| `session-end-sent` | `sessionEndSent` | Receiver-side core terminal send |
| receiver `finish` | wait `sessionRetired`, then receiver `stop` | Retired receiver cleanup, avoiding crossed STOP |
| `terminal` | `result` | Exactly one successful result plus zero exit required |

Each sender is stopped using its own protocol; stdin stays open until its final
event. The parent requires the sender's actual Streaming barrier and both peer
output proofs before requesting Stop. Android sender additionally reports actual `stop-sent` and
`session-end-observed` control-byte evidence. Windows sender has no SESSION_END
read callback: its result is partial, and the parent must leave receipt unverified.
Baseline interop does not test fail/release recovery without matching real seams.
The Windows snapshot must be capability-correct and jointly agreed, with every
file rehashed before/after execution. Superseded snapshots must not be run.

## Telemetry evidence

The test-only `telemetry-v2` child scenario uses the same start/stop/finish commands.
It observes actual control bytes, emits only whitelisted metadata, and does not
export telemetry rows or arbitrary peer text:

- `telemetry-negotiation`: `stage` (`sender-hello`, `receiver-hello`,
  `session-request`, `session-accept`), `direction` (`sent`, `received`), `supported`.
- `telemetry-status`: receiver batch `direction`, decimal-string `seq`, Boolean
  `final`, and numeric `version: 2`, validated by the production telemetry parser.
- `terminal-control`: receiver terminal `direction`, `type`, `finalSeq`,
  `cleanupSucceeded`, and `finalSkipReason`; absent metadata is represented by null.

`finish` additionally requires a receiver final STATUS and matching terminal
sequence with successful cleanup. A skipped or missing final does not pass this
happy-path scenario. The parent verifies all four negotiation stages and final
STATUS ordering. Receiver events prove writes; only a sender read tap proves
receipt. These are control-plane observations, not native playback evidence.

After rebuilding the test runtime, `self-test --scenario telemetry-v2` checks the
two Android JVM cores. Cross-platform telemetry and nonnegotiated fallback remain
gated on the telemetry owners' compatible scenario/seam agreement and fresh
Android/Windows source, bundle, and runtime identities. The old CC698 baseline
manifest/report do not identify changed sources or newly built telemetry runners.

The `telemetry-fallback` Android child scenario observes the same real cores but
requires the agreed nonnegotiated exchange: the Windows sender genuinely omits
its own offer, or the Windows receiver genuinely declines the Android offer.
It does not change, strip, or synthesize the Android core's negotiation. A peer
that still negotiates telemetry causes failure, not a fallback-shaped success.
The parent requires all four stages, no selected capability in REQUEST/ACCEPT,
no telemetry STATUS, and no telemetry metadata in the receiver terminal.
Both unmodified Android cores offer v2, so the two-Android self-test is not a
fallback test. Cross-platform fallback execution awaits the Windows owner's
compatible opt-out seam and pinned runner identity.

## V2 identity preparation

The v2 identity functions, event adapter, case dispatch and `inventory` generator
are preparation tooling. Actual Windows examples and the producer/consumer
handoff agreement still require reconciliation. **Four-case execution is not
ready or authorized.** The previous unversioned inventories and
`telemetry-metadata-v1` handoff are not acceptable v2 evidence; no historical
Android or Windows snapshot identifies changed sources automatically.

Generate a declared inventory, without launching Java or .NET:

```powershell
python tools\android-harness.py inventory --inventory-spec <spec.json>
```

The input specification has exactly these fields:

```json
{
  "schema": "redraincast.inventory.v2",
  "kind": "source",
  "root": "C:\\work\\RedrainCast-Windows",
  "scope": {
    "trees": ["src\\RedrainCast.Protocol"],
    "files": ["Directory.Build.props"],
    "childSetRoots": []
  },
  "exclusions": {"directoryNames": ["bin", "obj"]},
  "reparsePolicy": "reject"
}
```

This is a small illustrative scope, not the complete agreed source inventory.
Owners must reconcile every actual scoped/imported/linked input and freeze that
scope before a distinct validation build. The generator does not discover the
entire build graph or freeze SDK/NuGet caches.

Output retains the specification and adds:

- `directories`: every scoped relative directory, including empty directories;
  the inventory root itself is implicit.
- `files`: `{path,size,sha256}` entries for every scoped file.
- `childSets`: `{path,entries:[{name,type}]}` immediate membership, where `type`
  is `file` or `directory`. This detects runtime version candidates without
  claiming to hash unselected versions' contents.

Paths are relative Windows paths, ordinal sorted (UTF-16 code units), with no
escape, alternate separator, duplicate/case collision or reparse traversal.
Declared directory-basename exclusions apply recursively during enumeration.
An explicit scoped input cannot enter an excluded directory. Manifest JSON
rejects duplicate object keys. Keep manifests outside their inventoried trees.
Manifest references are exactly `{path,size,sha256}`, with an absolute path,
serialized byte length and uppercase SHA-256; hash the actual UTF-8 bytes.

`verify_inventory_v2` freshly enumerates the declared scope, compares complete
file and directory membership, and reports exact missing/added/size/hash paths.
Do not silently treat an ignored exclusion or an unlisted empty directory as
equivalent coverage.

### Restricted Windows producer policy

The accepted producer domain is a strict subset, not full Unicode compatibility:
supplied and canonical absolute identity paths, relative path components,
exclusion basenames and enumerated child names must be ASCII. Reject unsupported
names explicitly; never omit, transliterate or normalize them. Use approved local
drives only, not UNC/device paths. Preserve spelling, sort ordinally and reject
ASCII case collisions. Scope and exclusion input arrays must already be sorted.
Child sets still include every immediate entry, including excluded names.

The producer requires the lexical root to match its handle-resolved canonical
path, ignoring case and trailing separators; differing aliases are rejected,
not rewritten. Remote and unknown drives are rejected. Child-set classification
uses no-follow, metadata-only handles and requires disk entries whose attributes
agree with the provider's file/directory type; it does not hash child contents
or recursively inventory child directories. These are additional producer
restrictions, not broader verifier guarantees. In particular, 8.3 alias and
non-disk-entry behavior remain unverified by the synthetic compatibility run.

Stricter rejection of excluded reparse directories is acceptable. Output must
be a new file outside the entire inventory root, without overwriting an existing
file. UTF-8 without BOM and exact serialized byte length/hash remain required.
Creating the final path directly is not atomic publication or an atomic source
snapshot; do not infer either guarantee.

These are scoped policy decisions, not implementation or handoff approval.
Current producer/verifier validation requires the actual producer owner's
explicit stable/hold acknowledgement before a fresh synthetic fixture run.
Local producer tests alone do not establish verifier compatibility.

### Handoff target

`redraincast.telemetry-handoff.v2` has exactly `schema`, `dotnet`, `cwd`,
`android`, `sources`, `bundle`, `runtime`, and `cases`:

- `dotnet` and `cwd`: exact absolute Windows executable and working directory.
- `android`: `{launch, inventories}`. `launch` references the fresh full Android
  launch/dependency manifest; `inventories` references fresh v2 source, bundle
  and runtime inventories. The launch argv/cwd must also match the actual runner.
- `sources`: nonempty array of v2 Windows source inventory references.
- `bundle`: v2 bundle inventory reference. Its scope is `trees:["."]`,
  `files:[]`, `childSetRoots:[]`, without exclusions. Inventory all contents,
  including additional resources; the six application artifacts are required
  **as a subset**, not the only permitted files.
- `runtime`: `{inventories,expected,evidence}`. `expected` has exactly
  `runtimeVersion`, `processArchitecture`, `runtimeDirectory`, `hostfxrPath`;
  `evidence` is `loaded-module`. All selected framework/hostfxr trees and the
  actual host are inventoried. Parent child sets record framework and hostfxr
  version membership. Separate references permit separate installation roots.
- `cases`: four explicit `{id,direction,androidScenario,windowsScenario,expectation}`
  records. Actual Windows scenario names must be confirmed by its owner, not
  inferred from an old bundle. Raw child names remain separate from parent IDs.

The target entry point requires all three externally pinned handoff arguments:
`--windows-handoff`, `--windows-handoff-size`, `--windows-handoff-sha`. It also
requires explicit absolute `--dotnet`, fresh `--windows-bundle`,
`--android-manifest` and `--android-manifest-sha` matching the handoff. No
`--list-runtimes` subprocess or historical host hash substitutes for the v2
runtime inventories. The source/build relationship and timed all-owner freeze
remain external coordinator evidence, not something file hashes establish.

| Case ID | Android scenario | Windows scenario | Expectation / four-stage vector |
| --- | --- | --- | --- |
| `windows-to-android-v2` | `telemetry-v2` | `telemetry-supported` | `negotiated-v2`: T,T,T,T |
| `android-to-windows-v2` | `telemetry-v2` | `telemetry-supported` | `negotiated-v2`: T,T,T,T |
| `windows-to-android-no-offer` | `telemetry-fallback` | `telemetry-fallback` | `no-offer`: F,F,F,F |
| `android-to-windows-declined` | `telemetry-fallback` | `telemetry-fallback` | `offer-declined`: T,F,F,F |

Case `direction` is exactly `windows-to-android` or `android-to-windows`;
`expectation` is exactly `negotiated-v2`, `no-offer`, or `offer-declined`.
All fields are explicit and validated against the case ID; no ID-based inference
fills missing fields. These case directions are not the Windows observer's
`senderToReceiver` / `receiverToSender` wire-flow values.

The no-offer case replaces the previous W-to-A offered-but-declined proposal.
It **does not test** a Windows sender retaining its v2 offer/report worker while
an Android receiver declines. No independent Android receiver policy seam is
implemented or approved here. Reverse fallback needs a real Windows receiver
policy, not a proxy deleting the Android offer.

### Direct handshake mapping

`verify_direct_handshake(child, case)` maps only a completed, parent-owned
`WindowsChild`, not an unbound JSON list or an event's claimed PID. The launch
role, case/run/scenario, exact Popen identity, successful result/exit, terminated
stdout/stderr readers, EOF and absence of output failures must agree. Duplicate
JSON keys and events after the result fail. The returned scope is explicitly
`control-handshake-only`; original observation objects and provenance are kept.

Windows-to-Android requires six ordered observations on one positive local
connection ordinal: legacy `directTelemetry` HELLO write, `directSenderHandshake`
ACK read, ACK validated, REQUEST write, ACCEPT read and ACCEPT validated. Canonical
stages use the writes and validated records, never an uninspected read. Both
the coexisting legacy `directTelemetryEvidence` and the new
`directSenderHandshakeEvidence` must follow the observations, in that order.
The new schema is `redraincast.direct-sender-handshake.v1`, its scope is
`senderControlHandshake`, and its producer fence is `senderRunCompleted`.
The old write-only fence never substitutes for the new fence.

Android-to-Windows requires seven ordered `directReceiverHandshake` observations:
HELLO read/validated, ACK written, REQUEST read/validated/consumed, ACCEPT written.
Validated and consumed REQUEST capabilities must match. Canonical stages use
validated HELLO, written ACK, consumed REQUEST and written ACCEPT. Its separate
schema is `redraincast.direct-receiver-handshake.v1`; exactly one
`directReceiverHandshakeEvidence` must follow, with scope
`receiverControlHandshake` and fence `receiverHandshakeObservationCompletion`.
Its producer-failure latch must be false. The mapper conservatively rejects
additional ordinals, including incomplete preflights; it never stitches casts.

All records have closed key sets and exact endpoint/direction/stage/control/
phase/provenance/validation/issue tuples. Integers exclude booleans and floats;
ordinals are positive int64, capability values positive int32, and timestamps
and counters canonical nonnegative ASCII decimal int64 strings. Zero is valid
for timestamps/counters. Capability null means unobserved, not wire absence.
Only `absent`/`missing` with the prescribed unobserved numeric fields proves
absence. Unsupported capabilities remain present and cannot satisfy clean
fallback. Sender unsupported-version subordinate fields retain actual absent,
null, value or invalid states; receiver unsupported-version subordinate fields
must instead be unobserved. These contracts are not interchangeable.

Every required fence must be retired/drained and complete, unsaturated and
zero-loss. Shared invalid/rejected counters overlap dropped counts; never sum
them or treat legacy and new sender counters as independent evidence. Missing,
duplicate, reordered, cross-ordinal, invalid/rejected or lossy records fail even
if a fence says complete. Ready/configuration flags and support Booleans do not
replace typed evidence.

Full v2 case evaluation remains separately blocked. Receiver-write evidence is
validated separately below; sender local intake is separately opt-in. Neither
endpoint's handshake alone proves STATUS/final/terminal transaction success,
and mapped local evidence is not authorized bilateral validation. No END receipt, remote consumption,
universal cleanup or native playback is inferred from a handshake fence.

The historical read-only Windows source identities used for the handshake
implementation are:

- harness `Program.cs`: SHA256 `5734CBD6BADB5391A139F2176411D97349058D85B1CAFCF8BBDB2D02597422EE`
- harness `README.md`: SHA256 `F99EBC7EAC50AA15359F5F98EE5798841EC91CFB24A88BD39647E1D2CE6A7006`
- harness tests `Program.cs`: SHA256 `5F9E7118111CFEA2C825D4E5AC8DCB2DC09A3F4A924BBC479C53287F4C0E252D`

These are source identities, not executable identities, source freezes or
cross-platform evidence. Unit fixtures are source-derived, not runtime captures.
Focused validation:

```powershell
python -B tools\android-harness-test.py DirectHandshakeMappingTest TelemetryAdapterV2Test ParentContractTest
```

### Direct receiver control-write mapping

`validate_receiver_control_write` validates the separately acknowledged closed
`redraincast.direct-receiver-control-write.v1` schema.
`verify_receiver_control_writes(child, case)` requires a completed parent-owned
receiver child and its independently verified seven-stage handshake. The same
receiver-only observer ordinal must bind every handshake and control-write
record; neither ordinal nor timestamp binds another process or wire session.
Handshake-v1 schemas and their scope are unchanged.

`directReceiverControlWrite` is a receiver-to-sender, locally generated valid
`writeCompleted` observation. STATUS contains only bounded v2 numeric/boolean
metadata: positive int64 sequence, nonnegative int64 time/counters, row counts
0..64 and exact booleans. Python retains integer precision and rejects booleans
and floats as integers. Content-loss counters are preserved separately from
observer-loss counters; zero observer loss does not imply zero content loss.

Terminal STOP, SESSION_END and fatal ERROR projections preserve the exact
`state`/`kind`/`value` fields for final sequence, cleanup and skip. Missing final
sequence, explicit null and a canonical positive decimal-string value remain
distinct. Cleanup false is retained, not defaulted to true or null. Skip values
are preparationTimeout, preparationFailed, unavailable and writeSkipped.
Unobserved/default states, null cleanup/skip, and simultaneous sequence and skip
values are invalid. Setup REJECT and proxy observations are not eligible.
Structurally valid STOP/ERROR/null/skip/cleanup-false records do not satisfy the
successful modeled sender-stop scenario.

Selected telemetry requires contiguous STATUS sequences from 1, exactly the
last STATUS final, then exactly one SESSION_END referencing that final sequence,
with cleanup true and skip absent. Fallback requires no telemetry writes,
established by the actual unselected handshake and a lossless joined fence,
not inferred from a missing observation alone. Writes must follow ACCEPT and
precede the handshake evidence, then exactly one
`directReceiverControlWriteEvidence` follows that handshake evidence.

The separate scope is `receiverControlWrites`; its producer fence is
`receiverControlWriteObservationCompletion`. Enabled observation, actual
producer join, retirement/drain, expectedStagesComplete and complete must all
be true; controlWriteObservationFailed and countSaturated must be false.
All three canonical decimal observer counters must be zero; invalid/rejected
are overlapping subsets of dropped, never summed. The full joined producer
API includes roots, wrappers, actual writes and callbacks, including removed
connections. A failed wrapper remains sticky-incomplete even if its underlying
write later succeeds. Joined/complete/expectedStagesComplete never substitutes
for the parent's actual ordered event checks, intact output, single successful
result, EOF and zero exit. Later output/process failure invalidates proof.
The existing 4096-byte UTF-8 line, event and queue limits remain enforced;
the producer's 8192-byte packet bound is not the emitted line limit.

The returned scope is `receiver-control-writes-only`, retaining the original
typed records. A successful write is not sender admission, peer consumption or
independent cleanup proof. Full v2 evaluation deliberately still fails after
endpoint validation, pending a separately agreed direct sender admitted-control
schema/fence where unavailable and separately authorized bilateral execution
with fresh held identities. Source-derived unit fixtures are not runtime captures.

Final producer-acknowledged, read-only verified source SHA256 identities:

- Windows harness `Program.cs` (60978 bytes): `D41B7957CC1761AEC93ABF5B4893C39D8147A35DD5DF7F7703E5C4BBA561447C`
- harness `README.md` (30813 bytes): `AE5C4FF60DB6E83126C47ADACB3B48F358BFAF468310F121AA3206EF2F582450`
- harness tests `Program.cs` (74425 bytes): `5A9986A1A84A6334BE0E80C94B8B8AE5467335AA17840335556C23400A15752A`
- receiver `ReceiverServer.cs` (101929 bytes): `69313D65AA56C431F3CCF09817D43BDF94423C338256FDB1932D9C139A5E6F16`
- `ReceiverDirectTelemetryProjection.cs` (7479 bytes): `4C6A186B7A775BFE5822A4C53C7B44E2DF2EBECB5C04D108F1E1CE7ACCA942C4`
- `ReceiverDirectTelemetryOperations.cs` (2507 bytes): `CF4B70D1CDC01C5DC46982D807A36296A23F353CC105474433679EB77CB0E601`

Producer validation reports isolated ARM64 builds and direct-only console
checks passed with 133 exact inputs stable, plus 37 observation and 52 related
receiver tests. This is reported local Windows evidence, not an independent
Android run, fresh executable identity, global freeze or interoperability.
Focused adapter validation:

```powershell
python -B tools\android-harness-test.py ReceiverControlWriteMappingTest DirectHandshakeMappingTest TelemetryAdapterV2Test ParentContractTest
```

### Opt-in sender local-intake mapping

The separately acknowledged closed schema is
`redraincast.direct-sender-local-intake.v1`.
`validate_sender_local_intake` checks configuration, local observations and the
endpoint-specific evidence. `verify_sender_local_intake(child, case)` requires
the actual parent-owned sender launch to include the single trailing
`--observe-intake` flag. `WindowsChild` records that explicit launch choice;
an event cannot enable its own observation. Existing invocations, ready,
handshake, receiver and result contracts are unchanged. The interop driver does
not automatically add this flag or enable bilateral execution.

Exactly one `directSenderLocalIntakeConfiguration` must precede the sender
handshake. It has only event/schema/runId/scenario/enabled/sinkBinding, with
enabled true and sinkBinding `sameObserverAsControlObserver`. This declares the
actual harness binding of the fresh helper to the shared control observer, not
admission or completion. The acknowledged producer passes the actual successful
control-connection ordinal into that same helper and recovery reader; independent
ordinals with coincident values cannot substitute.

Each `directSenderLocalIntake` uses the control-write envelope but endpoint
sender, direction receiverToSender, phase consumed, provenance receivedValidated,
validation valid and issue none. The shared payload validator preserves exactly
the acknowledged STATUS numeric/boolean bounds and terminal presence/null/value,
false-cleanup and skip semantics described above. All envelope schemas and
endpoint/fence checks remain separate. Consumed means only the actual local
`AcceptReceiver` returned true and inline observation was admitted; it does not
mean subscriber processing, report persistence, peer consumption or cleanup.
Filtered, false, malformed and unnegotiated traffic cannot invent success.
An exception after internal tracker mutation leaves observation unavailable and
sticky failure, never invented consumption.

The parent independently requires the original six ordered sender handshake
records on one ordinal, then all intake observations after validated ACCEPT
and before the old write fence. The old write fence precedes the new handshake
fence, then exactly one `directSenderLocalIntakeEvidence` follows. Configuration,
all observations and helper-bound evidence must agree with the actual sender
child/run/scenario and its handshake ordinal. No cross-process clock or ordinal
comparison is used. Supported selection requires consumed STATUS 1..N, exactly
the last final, then one SESSION_END with matching positive finalSequence,
cleanup true and skip absent. STOP/fatal ERROR/null/false/skip are valid typed
shapes, not clean sender-stop success. Enabled no-offer/decline requires a
verified unselected handshake, bound successful reader/seal, zero intake events
and lossless observation; missing or disabled observation is not fallback proof.

The evidence scope is `senderLocalTelemetryIntake`, producer fence
`senderIntakeReaderSettlementAndProducerSeal`. observerEnabled,
readerSettlementSucceeded, producerCompleted, retiredAndDrained,
expectedStagesComplete and complete must be true. failed and countSaturated
must be false; all three canonical decimal observer counters must be zero,
with invalid/after-retire overlapping subsets never summed. A null evidence
ordinal truthfully represents an unbound helper but cannot satisfy completion.
The actual ReaderSettlement Task must independently complete successfully;
ProducerCompleted is a computed boolean, not a Task or seal-return shortcut.
Seal timeout, cancelled/faulted reader, projection/intake/cleanup failure or
late/reused binding remains sticky-incomplete even if events later appear.
Actual outer run and shared-sink producers must settle before retirement/drain.
Neither handshake evidence nor a separate observer/fence substitutes.

The mapper returns `sender-local-intake-only` and the original typed records.
Intact output, exactly one successful final result, EOF, zero exit and absence of
later failure remain mandatory. Bounded nonblocking queues and existing line/
event limits still apply. `verify_case_evidence` deliberately refuses full
success after endpoint validation: fresh held source/artifact identities and
separately coordinated explicit bilateral execution are still required.

Final read-only verified sender-intake source identities:

- Windows harness `Program.cs` (68409 bytes): `424B9C64F91A50AC933B23FB72B9F855F10529312D2107A44350DFE5D06B7C5F`
- harness `README.md` (37404 bytes): `79360171FFC67AD6A3CA3797DAE4CED9E404901961CFE0C612D17D0DC4051BC4`
- harness tests `Program.cs` (90255 bytes): `534D30B4EEF029AD93F4A012D48562B8D3C18C2E8B4C9B1ED3357888A262C63A`
- sender `SenderSession.cs` (57682 bytes): `1C43FB45D3C0F4B7E08FC1DF3870FCE01F9D818614AB10975DD560CACBF3553F`
- `RecoverySender.cs` (96815 bytes): `6F2A8CAAC5C9DB59229C3BCF850B407DC211ACBFA78CE6426B0ABA81D81CB335`
- `SenderPostAdmissionObservation.cs` (7218 bytes): `B6FBAE38F471F72D4C67072C891454330A9F98D6B9B7164F25285558CFDFECB7`

Producer reports 88/88 focused local tests and fresh isolated ARM64 harness
builds/direct-only exit 0 with four summary lines, not assertion counts.
The sealed harness report SHA256 is
`61B7B2E2A67B8B26FBC9DDD6B0EB2C5F52EBABEBB673708EA60ED07FDDE3133E`;
134 source input manifests matched. Captured runtime identities describe those
local processes only; the producer V5 testhost-entrypoint trace limitation
remains. None of this is an Android run, global freeze, native playback,
bilateral transaction, remote consumption or full-cleanup proof.
Python fixtures are source-derived with simulated parent completion, not
runtime captures. Focused validation:

```powershell
python -B tools\android-harness-test.py SenderLocalIntakeMappingTest ReceiverControlWriteMappingTest DirectHandshakeMappingTest TelemetryAdapterV2Test ParentContractTest
```

The no-relay requirement is literal: a nonmutating proxy is still ineligible.
Existing forwarded-schema component tests do not establish eligible direct
interoperability. A successful local write does not prove remote consumption.
No cross-run or current-source raw NDJSON is claimed by this preparation.

### Runtime and evidence boundaries

The v2 runtime verifier consumes the actual Windows field names
`runtimeVersion`, `processArchitecture`, `runtimeDirectory`, `hostfxrPath`.
It does not fabricate the legacy `runtimeArchitecture`/`hostFxrPath` fields.
The expected native ARM64 version/path tuple is pinned before launch and the
actual ready evidence must match. Runtimeconfig, installed-version listings,
configuration flags or an old 191-file snapshot do not prove process resolution.
Unavailable loaded-hostfxr evidence fails; host-trace fallback is not enabled.
Inventoried files are not proof that every DLL was loaded; OS dependencies and
undeclared inputs remain external.

Final integration must recheck handoff/manifest byte lengths and hashes,
scoped contents, runtime tuple and the DOTNET/COREHOST/CORECLR/COMPlus
environment fingerprint before/after each case. Environment values are not
exported. Hashes provide byte identity, not owner authorization or signatures.

The legacy Windows camelCase `telemetryHandshake`, `telemetryBatch` and
`telemetryTerminal` component-test projection keeps its records raw.
It is not the eligible direct mapping used by the live v2 driver.
Its four-stage projection checks peer disagreement rather than rewriting it. Unknown or absent required
fields fail explicitly. Batch version 2 is required; terminal field-presence
booleans are not invented skip-reason values. Proxy errors and suppression fail
clean cases. Windows `complete` is disclosed separately, not used as Android's
canonical sequence/cleanup completeness Boolean.

The source-derived Windows schema uses lowercase JSON kinds (`object`, `null`,
etc.) and only `unsupported-version`, `unsupported-parameters`, `invalid`, or
null as `unsupportedReason`. Sender ready uses `telemetryWorkerEnabled`
(configuration only), not `senderTelemetryWorkerEnabled`. These are static
serializer-contract checks, not captured runtime examples. Windows batch version
2 is justified by its strict parser before the serializer emits the version;
Android independently guards wire version 2 before its stored-version parser.

Forwarded observer events prove whole forwarded frames only, never destination
core consumption. `supported:false` alone does not prove a field absent.
Explicit field-presence metadata must remain distinct from version support and
proxy suppression. Do not invent missing version, direction or skip-reason
values. Production telemetry parsing accepts stored versions 1 and 2, so the
Android harness separately requires wire version 2. Matching final sequence and
cleanup are separate from gap/drop disclosures and media-model PTS proofs.
Windows sender END receipt remains unverified/partial unless a real read seam
proves otherwise. No fresh Windows/Android cross-run is authorized by this doc.
