package dev.redrain.cast.diagnostics

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

internal fun incrementVideoLossCounter(value: AtomicLong, attempts: Int = 4) {
    repeat(attempts) {
        val before = value.get()
        if (before < 0) return
        val next = if (before == Long.MAX_VALUE) -1L else before + 1
        if (value.compareAndSet(before, next)) return
    }
    value.set(-1L)
}

/**
 * Capture-local counters. Readers sample on the diagnostic lane; media producers
 * never allocate per frame or wait for the reader.
 */
internal class LiveVideoCounters(private val clock: () -> Long) {
    private class Generation(val number: Int, val startedNs: Long, val replacedEarlier: Boolean) {
        val counts = AtomicLongArray(DiagnosticVideoStage.entries.size)
        val invalid = AtomicLongArray(DiagnosticVideoStage.entries.size)
        val contention = AtomicLong()
        val overflow = AtomicLong()
    }

    private val current = AtomicReference<Generation?>()
    private val replacements = AtomicLong()
    // A failed promotion can belong to a generation newer than current; retain it across replacements.
    private val generationContention = AtomicLong()
    private var previous: Generation? = null
    private var previousCounts: LongArray? = null
    private var previousFromNs: Long? = null
    private var previousAtNs: Long? = null

    fun record(generation: Int, stage: DiagnosticVideoStage, count: Long) {
        if (generation <= 0 || count <= 0) return
        var state = current.get()
        for (attempt in 0 until 4) {
            if (state != null && generation <= state.number) break
            val replacement = Generation(generation, clock(), state != null)
            if (current.compareAndSet(state, replacement)) {
                if (state != null) incrementVideoLossCounter(replacements)
                state = replacement
            } else {
                state = current.get()
            }
        }
        val selected = state ?: return
        if (selected.number < generation) {
            incrementVideoLossCounter(generationContention)
            return
        }
        if (selected.number != generation) return
        val index = stage.ordinal
        repeat(4) {
            val before = selected.counts.get(index)
            if (before > Long.MAX_VALUE - count) {
                selected.invalid.set(index, 1)
                incrementVideoLossCounter(selected.overflow)
                return
            }
            if (selected.counts.compareAndSet(index, before, before + count)) return
        }
        incrementVideoLossCounter(selected.contention)
    }

    private fun known(value: Long): Any = if (value < 0) JSONObject.NULL else value.toString()

    /** Each counter is read between sampledFromNs and sampledThroughNs, not at a claimed common instant. */
    fun sample(): JSONObject? {
        val state = current.get() ?: return null
        val from = clock()
        val counts = LongArray(state.counts.length()) { state.counts.get(it) }
        val through = clock()
        val prior = previous
        val baseline = previousCounts
        val sameGeneration = prior === state && baseline != null
        val generationDrops = generationContention.get()
        val clockValid = liveQueueAgeNs(from, state.startedNs) != null &&
            liveQueueAgeNs(through, from) != null &&
            (!sameGeneration || previousAtNs?.let { liveQueueAgeNs(from, it) != null } == true)
        val stages = JSONObject()
        for (stage in DiagnosticVideoStage.entries) {
            val value = counts[stage.ordinal]
            if (state.invalid.get(stage.ordinal) != 0L) {
                stages.put(stage.name.lowercase(), JSONObject.NULL)
            } else if (value != 0L || sameGeneration && baseline!![stage.ordinal] != 0L) {
                stages.put(stage.name.lowercase(), (value - if (sameGeneration) baseline!![stage.ordinal] else 0).toString())
            }
        }
        val result = JSONObject().put("generation", state.number)
            .put("baselineFromNs", if (clockValid) (if (sameGeneration) previousFromNs else state.startedNs).toString() else JSONObject.NULL)
            .put("baselineThroughNs", if (clockValid) (if (sameGeneration) previousAtNs else state.startedNs).toString() else JSONObject.NULL)
            .put("sampledFromNs", if (clockValid) from.toString() else JSONObject.NULL)
            .put("sampledThroughNs", if (clockValid) through.toString() else JSONObject.NULL)
            .put("partial", !sameGeneration || !clockValid)
            .put("previousGenerationTailUnknown", prior != null && !sameGeneration)
            .put("replacements", known(replacements.get()))
            .put("unsampledEarlierGenerationUnknown", prior == null && state.replacedEarlier)
            .put("concurrentGenerationChange", current.get() !== state)
            .put("contentionDrops", known(state.contention.get()))
            .put("counterOverflow", known(state.overflow.get()))
            .put("stages", stages)
        if (generationDrops != 0L) {
            result.put("generationContentionDrops", known(generationDrops))
                .put("generationCoverageUnknown", true)
        }
        if (!clockValid) result.put("generationCoverageUnknown", true)
        previous = state
        previousCounts = if (clockValid) counts else null
        previousFromNs = from
        previousAtNs = through
        return result
    }
}
