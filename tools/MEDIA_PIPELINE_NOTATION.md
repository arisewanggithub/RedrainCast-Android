# Media pipeline notation

Use plain text and arrows when discussing a media path. Keep it readable in
chat, Markdown, logs and diffs without a renderer. This is a notation guide,
not a new protocol or a claim that the paths are synchronized.

## Symbols

| Symbol | Meaning |
|---|---|
| `[name]` | A processing component: capture, codec, writer, scheduler or output. |
| `Qn: name` | A stable queue ID plus a short name, e.g. `Q1: encoded audio packet queue`. |
| `A -> B` | Normal flow: A hands data or work to B. The arrow is not proof of an immediate call or a lock. |
| `A --label--> B` | Annotate a flow, e.g. `--PTS-->`, `--bounded wait-->` or `--nonblocking-->`. |
| `A -.-> B` | Observation, diagnostic publication or control signal; not media flow. |
| `A -x-> B` | An explicit drop, rejection or stopped path. Add a short reason. |
| `Qn: name {n}` | Optional occupancy or limit; specify units and whether it is current or maximum. |
| `Qn: name (waiting)` | Optional state when it matters; distinguish waiting from in-flight work. |

Use short names and put units next to numbers: `Q5: decoded PCM FIFO {50 ms target}`,
`Q5: decoded PCM FIFO {240 frames}`, `Q1: encoded audio packet queue {8 MiB max}`.
Do not mix frame, byte and
time units as though they were interchangeable. A target is not an actual
occupancy or a hard ceiling. `N/A` means unknown, not zero. Use `0` only for
an observed or explicitly defined zero.

Q1–Q6 below are documentation IDs for the receiver audio path, matching the
flowchart style shown in discussion. The letter `Q` means queue/storage, not
quality or a protocol field. Use `Q1`–`Q6` in logs and discussions only when
the meaning below is clear; add the label on first use. They are not a shared
global numbering scheme for video: use `VQ1`, `VQ2`, etc. for video and
`SQ1`/`SQ2` for sender queues.

## Sender audio and video

These are simplified paths for the Android projection sender. The sender and
receiver are separate processes/roles; arrows between them identify transport,
not a shared in-process queue.

```text
[Android playback capture] -> [AudioRecord]
  -> [raw PCM packetizer / AAC or Opus encoder] -> SQ1: sender audio
  -> [sender audio lane writer] -> [TCP audio]

[Android display / projection] -> [GPU capture / renderer]
  -> [video encoder] -> SQ2: sender video
  -> [sender video lane writer] -> [TCP video]

[sender control / recovery] -.-> [audio lane writer]
[sender control / recovery] -.-> [video lane writer]
```

For raw PCM, the Android sender aggregates capture reads into bounded 20 ms
packets; it is not claiming that every capture read is a wire packet. The
sender's audio and video queues are independent; control is a separate lane.

## Receiver audio

```text
TCP receive
  |
  v
Receiver protocol parsing / validation
  |
  v
[ Q1: encoded audio packet queue ] <-- TrackWorker
  |    limits: packets / bytes / PTS span
  |    full: admission waits or pressure/recovery occurs
  |
  +-- PCM / Opus --> decode to PCM samples
  |
  +-- AAC --------> [ Q2: waiting/input held by MediaCodec ]
                     |
                     v
                    AAC output PCM
  |
  v
PCM samples
  |
  v
Startup trim / recovery trim / A/V start gate
  |
  +-- recovery only: [ Q3: pending + recoveryAudio decoded PCM ]
  |                  bounded retained decoded audio while waiting for recovery boundary
  |
  v
FFmpeg PCM resampler / drift compensation
  (staged corrections decided after Q5 refill/trim)
  |
  +-- [ Q4: resampler source/history FIFO and native filter delay ]
  |    maps resampled output back to original source samples
  |
  v
[ Q5: decoded PCM regulator queue ] <-- main audio-latency queue
  |    target: 50 ms; startup limit: 60 ms
  |    playing limit: ~115 ms at 50 ms target (110% + 60 ms)
  |
  +-- overflow: discard oldest PCM frames when limit is exceeded
  |
  v
[ Q6: native AudioTrack buffer/padding ]
  |    native timing / output progress
  |
  v
AudioTrack / device playback
```

| ID | What it holds | What it does not mean |
|---|---|---|
| Q1 | Waiting encoded packets in `TrackWorker` | Dequeued codec work is no longer here. |
| Q2 | AAC waiting/input held by `MediaCodec` | Not receiver-queued encoded packets or output PCM. |
| Q3 | Pending and recovery-retained decoded PCM | Not the steady-state regulator FIFO; shares the input budget. |
| Q4 | Resampler source/history and native filter delay | Not native AudioTrack padding; source mapping is retained here. |
| Q5 | Decoded/resampled PCM waiting for output | Not native padding or encoded packets; adaptive target applies here. |
| Q6 | Native AudioTrack buffer/padding | Not Q5 or an application queue; native timing may be unavailable. |

- The adaptive target changes the desired FIFO depth; it does not increase
  encoded-admission capacity or native AudioTrack capacity.
- `Q5 -> [output refill]` is a pull by the audio worker; it
  does not mean video or UI waits for that operation.
- A diagnostic observer can be shown separately from media flow. It must not
  imply a lock or a synchronous call on playback.

```text
[receiver arrival + packet PTS] -.-> [jitter estimator]
[jitter estimator] -.-> [diagnostics only]
[Q5 after confirmed native writes] --> [pressure controller]
[native-head progress + recent PCM activity] -.-> [pressure controller]
[pressure controller] -.-> [adaptive target]
[adaptive target] -.-> Q5: decoded PCM FIFO
```

## Receiver video

```text
TCP receive
  |
  v
[VQ1: encoded video packet queue] <-- TrackWorker
  |
  v
[VQ2: waiting packet / codec input handoff]
  |
  v
[MediaCodec decode]
  |
  v
[VQ3: decoded picture / held output]
  |
  v
[video scheduling]
  |
  v
[Surface / renderer]

[control / recovery] -.-> [VideoPlayer worker]
```

VQ IDs are documentation labels, not a claim that every stage is an independent
application queue. VQ2 is a single waiting packet or codec input handoff;
VQ3 is decoded output held for scheduling, not an encoded backlog. Decoded
pictures may be replaced by newer eligible pictures; queued compressed
dependencies are not equivalent to decoded output. A successful scheduling
submission is not proof that the compositor physically displayed it.

## End-to-end sketch

```text
[sender capture / encode] -> SQ2: sender video -> [TCP video] -> VQ1: receiver encoded video
  -> [decode] -> [held picture] -> [schedule] -> [Surface]

[sender capture / encode] -> SQ1: sender audio -> [TCP audio] -> Q1: receiver encoded audio
  -> [decode / resample] -> Q5: decoded PCM -> [refill] -> Q6: AudioTrack

[sender control] -.-> [receiver control]
[receiver control] -.-> [video recovery]
[receiver control] -.-> [audio recovery]
```

This sketch intentionally omits protocol details and codec-specific buffering.
When the question is about a pause, loss or click, label the exact stage
where a packet, decoded frame, native write or presentation observation was
seen. Do not infer that a stage happened merely because it is drawn here.

## Independent tracks and diagnostics

```text
[sender] -> [TCP video] -> VQ1: encoded video -> [VideoPlayer worker]
[sender] -> [TCP audio] -> Q1: encoded audio -> [AudioPlayer worker]
[sender] -> [TCP control] -> [control reader / writer]

[VideoPlayer worker] -.-> [video observations]
[AudioPlayer worker] -.-> [audio observations]
[video observations] -.-> [statistics sampler]
[audio observations] -.-> [statistics sampler]
```

Draw separate arrows for separate lanes. Do not draw an arrow from video to
audio merely because the two tracks share a cast; shared control is not a
cross-track media queue. If a path actually waits, label it explicitly
(`--bounded wait-->`); otherwise use a normal flow or diagnostic arrow.

## Useful detail to include

When debugging, annotate the boundary where evidence is observed:

```text
[sender packets] -> Q1: encoded audio {waiting; 0 packets}
  -> [decode] -> Q5: decoded PCM FIFO {0 frames}
  -> Q6: AudioTrack {native padding: 5 ms}
```

Identify whether each number came from a queue snapshot, a packet event, a
decoder event, native timing or a UI sample. A short snapshot does not prove
the state held throughout an interval. Keep source PTS, receiver arrival time
and native presentation time separate; do not treat them as one clock.
