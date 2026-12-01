package dev.redrain.cast.diagnostics

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/** Telemetry v2 only. Values identify provenance, not another diagnostic vocabulary. */
internal object CausalEvidence {
    val KIND = TelemetryRow.EVIDENCE_KIND + 1
    const val LAYOUT = 1L
    enum class Stage {
        BUILD, WORKER, SERVICE, OUTPUT, INPUT, MAPPING, START, TRIM, CAPTURE
    }
    enum class Mapping { VIDEO_ANCHOR, PREPARE, RECOVERY_BEGIN, RECOVERY_END, VIDEO_RELEASE, AUDIO_ATTACH, PACKET, DETACH, ANCHOR }
    enum class Output { CALL_BEGIN, CALL_END, CALL_FAILED, POSITION_ENTER, POSITION_LOCKED, TIMESTAMP_BEGIN, TIMESTAMP_END, HEAD_BEGIN, HEAD_END, UNDERRUN_BEGIN, UNDERRUN_END }
    val phases = listOf("STEP", "STARTUP_CHECK", "STARTUP_OUTPUT_WAIT", "OPUS_DECODE", "PCM_DECODE",
        "AAC_INPUT", "AAC_FORMAT", "AAC_OUTPUT", "STARTUP_TRIM", "STARTUP_SYNC", "OUTPUT_START",
        "SOURCE_MAP", "OUTPUT_CLOCK", "OUTPUT_WRITE", "PCM_RESAMPLE", "PCM_COMPENSATION", "UNDERRUN_CHECK",
        "THREAD_START", "THREAD_PREPARE")

    fun fields(stage: Int): List<String> = when (Stage.entries[stage]) {
        Stage.BUILD -> listOf("versionCode", "sourceRevision;-1 unavailable", "layoutRevision")
        Stage.WORKER -> listOf("phase", "phaseBeginNs", "stepBeginNs", "stepEndNs",
            "lastDequeueNs", "lastDequeuePtsUs", "firstSlowBeginNs", "firstSlowEndNs",
            "firstSlowWallNs", "firstSlowCpuNs", "firstSlowKind", "maxSlowBeginNs", "maxSlowEndNs",
            "maxSlowWallNs", "maxSlowCpuNs", "maxSlowKind", "slowIntervals")
        Stage.SERVICE -> listOf("windowBeginNs", "steps", "slowStepsGe5ms", "maxRefillGapNs",
            "gapPreviousPaddingUs", "gapPcmFrames", "gapArrivalAgeUs", "minimumPaddingUs",
            "minimumPaddingPcmFrames", "zeroWrites", "silenceFrames", "silenceEpisodes",
            "starvationSamples", "queuedStarvationSamples", "totalUnderruns", "windowUnderruns",
            "firstAnomalyNs", "counterResets")
        Stage.OUTPUT -> listOf("boundary", "operationId", "point", "callBeginNs", "lastCompleteNs",
            "lastDurationNs", "maxDurationNs", "zeroWrites", "partialWrites", "firstZeroNs",
            "firstPartialNs", "outputObservedNs", "submittedFrames", "consumedFrames", "presentedFrames",
            "timestampAgeUs", "clockSource", "underruns", "lastOutputProgressNs", "lastCompletePoint")
        Stage.INPUT -> listOf("lastArrivalNs", "lastArrivalPtsUs", "lastArrivalDeltaNs",
            "lastPtsDeltaUs", "expectedPacketUs", "firstDiscontinuityNs", "firstDiscontinuityStepUs",
            "maxPtsStepUs", "maxArrivalGapNs", "burstPackets", "arrivals", "lastAdmitNs",
            "lastAdmitPtsUs", "lastDequeueNs", "lastDequeuePtsUs")
        Stage.MAPPING -> listOf("reason", "oldRevision", "newRevision", "oldBasePtsUs", "oldBaseNs",
            "newBasePtsUs", "newBaseNs", "oldMode", "newMode", "oldPositionFloorUs",
            "newPositionFloorUs", "audioObservationPtsUs", "audioObservationNs", "flags", "audioObservationSequence",
            "oldAudioObservationPtsUs", "oldAudioObservationNs", "packetBeforeOffsetUs", "packetAfterOffsetUs",
            "packetCorrectionSequence;0 unavailable")
        Stage.START -> listOf("operationId", "decision", "mode", "targetPtsUs", "positionUs",
            "delayUs;int64-min unavailable", "revision", "flags", "waitedUs", "releasedVideoPtsUs",
            "rawPtsUs", "effectiveTrimCutoffUs", "trimReason;-1 none")
        Stage.TRIM -> listOf("reason:0 startup,1 recovery,2 recoveryRefresh,3 clockPrepare,4 playedAudio", "rawPtsUs",
            "trimmedPtsUs", "cutoffUs", "clockPositionUs", "rawFrames", "trimmedFrames")
        Stage.CAPTURE -> listOf("layoutRevision", "availableStageMask", "omittedLaterTransitions",
            "laterTransitionSequence", "triggerTrack")
    }

    /**
     * Eight independently timestamped checkpoints and the generation's first gate decision,
     * an immutable first-fault copy, and bounded subsequent mapping/start transitions.
     */
    class Cache {
        private sealed interface Checkpoint {
            val generation: Int
            val atNs: Long
            fun row(value: Long): TelemetryRow
        }
        private data class RowCheckpoint(val original: TelemetryRow) : Checkpoint {
            override val generation get() = original.generation
            override val atNs get() = original.atNs
            override fun row(value: Long) = if (value == original.value) original else original.copy(value = value)
        }
        private class ProgressCheckpoint(val stage: Stage, override val generation: Int,
                                         override val atNs: Long, val values: LongArray) : Checkpoint {
            override fun row(value: Long) = TelemetryRow(KIND, stage.ordinal, 2, generation, atNs,
                value, values.toList())
        }
        private data class Frozen(val generation: Int, val atNs: Long, val track: Int,
                                  val checkpoints: List<Checkpoint>, val firstStart: TelemetryRow?)
        private data class Faults(val frozen: Frozen? = null, val pressure: TelemetryRow? = null,
                                  val failure: TelemetryRow? = null)
        data class Publication(val pressure: TelemetryRow?, val failure: TelemetryRow?,
                               val rows: List<TelemetryRow>)
        private val latest = AtomicReferenceArray<Checkpoint?>(8)
        private val faults = AtomicReference(Faults())
        private val firstStart = AtomicReference<TelemetryRow?>()
        private val transitions = AtomicReferenceArray<TelemetryRow?>(6)
        private val sequence = AtomicLong()
        private val omitted = AtomicLong()
        private val dropped = AtomicLong()
        fun dropped(): Long = dropped.get()

        fun record(row: TelemetryRow) {
            require(row.kind == KIND && row.stage in 0..7 && row.value == 0L)
            val immutable = row.copy(detail = row.detail.toList())
            val index = row.stage
            val checkpoint = RowCheckpoint(immutable)
            var updated = false
            for (attempt in 0 until 4) {
                val old = latest.get(index)
                if (old != null && (old.generation > row.generation ||
                        old.generation == row.generation && old.atNs > row.atNs)) {
                    if (faults.get().frozen != null && row.stage in listOf(Stage.MAPPING.ordinal, Stage.START.ordinal)) {
                        sequence.incrementAndGet()
                        omitted.incrementAndGet()
                    }
                    return
                }
                if (latest.compareAndSet(index, old, checkpoint)) {
                    updated = true
                    break
                }
            }
            if (!updated) { dropped.incrementAndGet(); return }
            if (row.stage == Stage.START.ordinal) {
                var settled = false
                for (attempt in 0 until 4) {
                    val old = firstStart.get()
                    if (old != null && old.generation >= row.generation ||
                        firstStart.compareAndSet(old, immutable.copy(value = 4))) {
                        settled = true
                        break
                    }
                }
                if (!settled) dropped.incrementAndGet()
            }
            if (faults.get().frozen != null && row.stage in listOf(Stage.MAPPING.ordinal, Stage.START.ordinal)) {
                sequence.incrementAndGet()
                val value = immutable.copy(value = 2)
                val slot = if (row.stage == Stage.MAPPING.ordinal) 0 else 2
                transitions.compareAndSet(slot, null, value)
                if (row.stage == Stage.MAPPING.ordinal) {
                    val reasonSlot = when (row.detail.firstOrNull()) {
                        Mapping.DETACH.ordinal.toLong() -> 4
                        Mapping.PREPARE.ordinal.toLong() -> 5
                        else -> null
                    }
                    reasonSlot?.let { transitions.compareAndSet(it, null, value) }
                }
                var settled = false
                for (attempt in 0 until 4) {
                    val previous = transitions.get(slot + 1)
                    if (previous != null && previous.atNs > value.atNs) {
                        omitted.incrementAndGet()
                        settled = true
                        break
                    }
                    if (transitions.compareAndSet(slot + 1, previous, value)) {
                        if (previous != null && previous != transitions.get(slot) &&
                            previous != transitions.get(4) && previous != transitions.get(5))
                            omitted.incrementAndGet()
                        settled = true
                        break
                    }
                }
                if (!settled) omitted.incrementAndGet()
            }
        }

        fun recordProgress(stage: Stage, generation: Int, atNs: Long, values: LongArray) {
            require(generation >= 0 && atNs >= 0)
            require(stage == Stage.INPUT && values.size == 15 || stage == Stage.WORKER && values.size == 17)
            // Freeze retains this immutable checkpoint; row encoding happens on the consumer.
            val checkpoint = ProgressCheckpoint(stage, generation, atNs, values.copyOf())
            val index = stage.ordinal
            repeat(4) {
                val old = latest.get(index)
                if (old != null && (old.generation > generation ||
                        old.generation == generation && old.atNs > atNs)) return
                if (latest.compareAndSet(index, old, checkpoint)) return
            }
            dropped.incrementAndGet()
        }

        fun freeze(generation: Int, atNs: Long, track: Int = 2) {
            if (faults.get().frozen != null) return
            val frozen = snapshot(generation, atNs, track)
            // Each successful update fills at least one of the three immutable fields.
            repeat(3) {
                val old = faults.get()
                if (old.frozen != null) return
                if (faults.compareAndSet(old, old.copy(frozen = frozen))) return
            }
            if (faults.get().frozen == null) dropped.incrementAndGet()
        }

        fun fault(row: TelemetryRow, pressure: Boolean, failure: Boolean, generation: Int) {
            val frozen = if (faults.get().frozen == null) snapshot(generation, row.atNs, row.track) else null
            repeat(3) {
                val old = faults.get()
                val next = Faults(old.frozen ?: frozen, old.pressure ?: if (pressure) row else null,
                    old.failure ?: if (failure) row else null)
                if (next == old || faults.compareAndSet(old, next)) return
            }
            // A successful competitor must have filled a previously empty field.
            // Three fields mean the final state must now contain all requested fields.
            val current = faults.get()
            check(current.frozen != null && (!pressure || current.pressure != null) &&
                (!failure || current.failure != null))
        }

        private fun snapshot(generation: Int, atNs: Long, track: Int) =
            Frozen(generation, atNs, track, (0 until latest.length()).mapNotNull { latest.get(it) },
                firstStart.get())

        fun publication(): Publication {
            val value = faults.get()
            return Publication(value.pressure, value.failure, rows(value.frozen))
        }

        fun rows(): List<TelemetryRow> = rows(faults.get().frozen)

        private fun rows(frozen: Frozen?): List<TelemetryRow> {
            val checkpoints = if (frozen != null)
                frozen.checkpoints.map { it.row(1) } + listOfNotNull(frozen.firstStart)
            else (0 until latest.length()).mapNotNull { latest.get(it)?.row(0) } + listOfNotNull(firstStart.get())
            if (checkpoints.isEmpty()) return emptyList()
            val later = if (frozen == null) emptyList() else
                (0 until transitions.length()).mapNotNull { transitions.get(it) }.distinct().sortedBy { it.atNs }
            val mask = checkpoints.fold(0L) { mask, row -> mask or (1L shl row.stage) }
            return checkpoints + later + TelemetryRow(KIND, Stage.CAPTURE.ordinal, 2,
                frozen?.generation ?: 0, frozen?.atNs ?: 0, 3,
                listOf(LAYOUT, mask, omitted.get(), sequence.get(), frozen?.track?.toLong() ?: -1))
        }
    }
}
