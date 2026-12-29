package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.screencopy.receiver.media.VideoSchedulingClock
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * PTS alone is not an occurrence identifier. Keep a PTS group until a later
 * decoded PTS seals it, and reject groups with duplicate outputs or callbacks.
 */
internal class DiagnosticVideoTiming(val generation: Int) {
    companion object {
        const val LIMIT = 128
        internal const val PUBLICATION_LIMIT = 4096
        internal const val PUBLICATION_ATTEMPTS = 4
    }

    private sealed interface Event {
        data class Decoded(val pts: Long, val delayUs: Long?, val mappingStable: Boolean,
                           val hasAvailability: Boolean, val mapping: Long) : Event
        data class Begin(val token: Token, val pts: Long, val deadline: Long?, val supplied: Long,
                         val mapping: Long, val mappingStable: Boolean, val clock: VideoSchedulingClock?,
                         val scheduleAtNs: Long, val independent: Boolean) : Event
        data class Finish(val token: Token, val success: Boolean) : Event
        data class Callback(val pts: Long, val supplied: Long, val observed: Long, val mapping: Long) : Event
    }
    private class Token { var group: Group? = null }
    private class Node(val event: Event, val previous: Node?)
    private class Publication(val head: Node?, val size: Int, val overflow: Long, val closed: Boolean)
    private val publication = AtomicReference(Publication(null, 0, 0, false))
    private val closeRequested = AtomicBoolean()
    // The sign bit closes registration; the remaining bits count registered calls.
    private val admission = AtomicLong()
    private val registering = AtomicInteger()
    private val registrationLoss = AtomicLong()
    private var registrationUncertain = false
    private val contention = AtomicLong()
    private val fenced = AtomicLong()
    private var publicationOverflow = 0L
    private var publicationDiscarded = 0L
    private var publicationContention = 0L
    private var publicationRegistrationContention = 0L
    private var publicationFenced = 0L
    private var publicationPendingAtSnapshot = 0L
    internal var beforeDrainForTest: (() -> Unit)? = null
    internal var beforePublicationCasForTest: (() -> Unit)? = null
    internal var afterPublicationRegistrationForTest: (() -> Unit)? = null
    internal var beforePublicationRegistrationCasForTest: (() -> Unit)? = null
    internal var beforeAdmissionCloseForTest: (() -> Unit)? = null
    internal var beforeRegistrationLossForTest: (() -> Unit)? = null

    // A single CAS publishes the complete event; snapshot never waits for a producer.
    private fun publish(event: Event): Boolean {
        var registered = false
        registering.incrementAndGet()
        try {
            for (attempt in 0 until PUBLICATION_ATTEMPTS) {
                val state = admission.get()
                if (state < 0) return false
                beforePublicationRegistrationCasForTest?.invoke()
                if (admission.compareAndSet(state, state + 1)) {
                    registered = true
                    break
                }
            }
            if (!registered) {
                beforeRegistrationLossForTest?.invoke()
                registrationLoss.getAndIncrement()
                return false
            }
        } finally {
            registering.decrementAndGet()
        }
        try {
            afterPublicationRegistrationForTest?.invoke()
            if (closeRequested.get()) { fenced.incrementAndGet(); return false }
            repeat(PUBLICATION_ATTEMPTS) {
                val old = publication.get()
                if (old.closed) { fenced.incrementAndGet(); return false }
                val full = old.size == PUBLICATION_LIMIT
                val next = if (full) Publication(old.head, old.size, old.overflow + 1, false)
                    else Publication(Node(event, old.head), old.size + 1, old.overflow, false)
                beforePublicationCasForTest?.invoke()
                if (publication.compareAndSet(old, next)) return !full
            }
            contention.incrementAndGet()
            return false
        } finally {
            admission.decrementAndGet()
        }
    }

    fun decoded(pts: Long, delayUs: Long?, mappingStable: Boolean = true,
                hasAvailability: Boolean = true, mapping: Long = 0) {
        publish(Event.Decoded(pts, delayUs, mappingStable, hasAvailability, mapping))
    }

    fun begin(pts: Long, deadline: Long?, supplied: Long, mapping: Long,
              mappingStable: Boolean = true, clock: VideoSchedulingClock? = null,
              scheduleAtNs: Long = supplied, independent: Boolean = true): Any? {
        val token = Token()
        return token.takeIf {
            publish(Event.Begin(token, pts, deadline, supplied, mapping, mappingStable, clock, scheduleAtNs, independent))
        }
    }

    fun finish(token: Any?, success: Boolean) {
        (token as? Token)?.let { publish(Event.Finish(it, success)) }
    }

    fun callback(pts: Long, supplied: Long, observed: Long, mapping: Long) {
        publish(Event.Callback(pts, supplied, observed, mapping))
    }

    // Retirement closes admission immediately; the reserved recorder slot owns the
    // tracker until its diagnostic control lane evaluates the final metadata.
    fun retire(): DiagnosticMetadata {
        closeAdmission()
        return RetiredSnapshot(this, publication.get().size)
    }

    private fun closeAdmission(): Boolean {
        if (closeRequested.compareAndSet(false, true)) {
            beforeAdmissionCloseForTest?.invoke()
            admission.getAndAdd(Long.MIN_VALUE)
        }
        // A competing snapshot reports an unavailable fence rather than waiting
        // for the elected closer to perform its atomic operation.
        return admission.get() < 0
    }

    private object FencePendingSnapshot : DiagnosticMetadata {
        override fun json(): JSONObject = JSONObject().put("schema", "video_frame_timing")
            .put("snapshotError", true).put("retirementFencePending", true)
    }

    private class RetiredSnapshot(private val timing: DiagnosticVideoTiming,
                                  private val queuedAtRetirement: Int) : DiagnosticMetadata {
        override fun json(): JSONObject = try {
            timing.snapshot(true).json()
        } catch (_: Exception) {
            JSONObject().put("schema", "video_frame_timing")
                .put("snapshotError", true)
                .put("snapshotErrorQueuedEvents", queuedAtRetirement.toString())
        }
    }

    private fun takeBatch(final: Boolean): Publication? {
        while (true) {
            val old = publication.get()
            if (old.closed && !final) return null
            if (publication.compareAndSet(old, Publication(null, 0, 0, old.closed || final))) return old
        }
    }

    private fun drain(final: Boolean) {
        val batch = takeBatch(final) ?: return
        val pending = admission.get() and Long.MAX_VALUE
        val registrationPending = registering.get()
        val lost = contention.get()
        val fenceLoss = fenced.get()
        val registrationLost = registrationLoss.get()
        registrationUncertain = final && registrationPending != 0
        val newLoss = lost != publicationContention || fenceLoss != publicationFenced ||
            registrationLost != publicationRegistrationContention
        publicationContention = lost
        publicationFenced = fenceLoss
        publicationRegistrationContention = registrationLost
        publicationPendingAtSnapshot = pending
        if (batch.overflow != 0L || newLoss || final && pending != 0L) {
            // Once any event is lost, the whole batch and all open correlations are unsafe:
            // a missing duplicate or completion must not manufacture a matched frame.
            publicationOverflow += batch.overflow
            publicationDiscarded += batch.size
            groups.forEach {
                it.unsafe = true
                it.publicationLost = true
                if (it.pending) { it.pending = false; incomplete++ }
                refresh(it)
            }
            previousCallback = null
            previousSchedule = null
            return
        }
        val events = ArrayDeque<Event>(batch.size)
        var node = batch.head
        while (node != null) {
            events.addFirst(node.event)
            node = node.previous
        }
        events.forEach { event ->
            when (event) {
                is Event.Decoded -> recordDecoded(event.pts, event.delayUs, event.mappingStable,
                    event.hasAvailability, event.mapping)
                is Event.Begin -> event.token.group = recordBegin(event.pts, event.deadline, event.supplied,
                    event.mapping, event.mappingStable, event.clock, event.scheduleAtNs, event.independent)
                is Event.Finish -> recordFinish(event.token.group, event.success)
                is Event.Callback -> recordCallback(event.pts, event.supplied, event.observed, event.mapping)
            }
        }
    }

    private class Group(val pts: Long) {
        var outputs = 0
        var releases = 0
        var pending = false
        var success = false
        var deadline: Long? = null
        var supplied = 0L
        var mapping = 0L
        var callbacks = 0
        var callbackAt = 0L
        var observedAt = 0L
        var callbackMapping = 0L
        var callbackSequence = 0L
        var availabilityNs: Long? = null
        var availabilityMapping = 0L
        var sealed = false
        var unsafe = false
        var publicationLost = false
        var scheduleSequence = 0L
        var clock: VideoSchedulingClock? = null
        var scheduleAtNs = 0L
        var mappingStable = true
        var schedulingOccurrence: Occurrence? = null
        var callbackOccurrence: Occurrence? = null
    }

    private class Range {
        var count = 0L
        var min = Long.MAX_VALUE
        var max = Long.MIN_VALUE
        fun add(value: Long) { count++; min = minOf(min, value); max = maxOf(max, value) }
        fun snapshot() = longArrayOf(count, min, max)
        fun copy() = Range().also { it.count = count; it.min = min; it.max = max }
    }

    private val groups = ArrayDeque<Group>()
    private val availability = Range()
    private val clamp = Range()
    private var scheduleSequence = 0L

    private data class ScheduleExample(val pts: Long, val deadline: Long?, val supplied: Long,
                                       val scheduleAt: Long, val mapping: Long, val mappingStable: Boolean,
                                       val clock: VideoSchedulingClock?)
    private data class PairExample(val delta: Long, val previous: ScheduleExample, val current: ScheduleExample)
    private class Occurrence(val pts: Long, val deadline: Long?, val atNs: Long, val mapping: Long,
                             val sequence: Long, val scheduling: ScheduleExample? = null) {
        var valid = false
        var retired = false
    }
    private class Pair(val previous: Occurrence, val current: Occurrence, val callback: Boolean)
    private val pairs = ArrayDeque<Pair>()
    private var previousCallback: Occurrence? = null
    private var previousSchedule: Occurrence? = null
    private fun example(g: Group) = ScheduleExample(g.pts, g.deadline, g.supplied, g.scheduleAtNs,
        g.mapping, g.mappingStable, g.clock)
    private var firstPts: Long? = null
    private var evictedThrough: Long? = null
    private var closed = false
    private var missing = 0L
    private var unmatched = 0L
    private var evicted = 0L
    private var failed = 0L
    private var noClock = 0L
    private var mappingChanged = 0L
    private var futureCallbacks = 0L
    private var callbackSequence = 0L
    private var incomplete = 0L
    private var outsideWindowCallbacks = 0L

    private class Correlations {
        var matched = 0L
        var unmatched = 0L
        var ambiguous = 0L
        var mappingChanged = 0L
        var ranges = Array(9) { Range() }
        var lastScheduleSequence = 0L
        var latestSchedule: ScheduleExample? = null
        var minimum: PairExample? = null
        var maximum: PairExample? = null
        var worstMagnitude = -1L
        var exemplar: Array<Long?>? = null
        var exemplarClock: ScheduleExample? = null
        fun copy() = Correlations().also {
            it.matched = matched; it.unmatched = unmatched; it.ambiguous = ambiguous
            it.mappingChanged = mappingChanged; it.ranges = Array(ranges.size) { n -> ranges[n].copy() }
            it.latestSchedule = latestSchedule; it.lastScheduleSequence = lastScheduleSequence
            it.minimum = minimum; it.maximum = maximum; it.worstMagnitude = worstMagnitude
            it.exemplar = exemplar; it.exemplarClock = exemplarClock
        }
    }
    private var committed = Correlations()

    private fun recordDecoded(pts: Long, delayUs: Long?, mappingStable: Boolean,
                              hasAvailability: Boolean, mapping: Long) {
        if (closed) return
        val first = firstPts ?: pts.also { firstPts = it }
        groups.forEach {
            if (it.pts < pts) {
                it.sealed = true
                refresh(it)
            }
        }
        val group = find(pts) ?: add(pts).also { it.unsafe = pts <= first }
        group.outputs++
        refresh(group)
        if (!hasAvailability) return
        if (!mappingStable) mappingChanged++
        else if (delayUs == null) noClock++
        else difference(0, delayUs)?.let(::nanos)?.let {
            group.availabilityNs = it
            group.availabilityMapping = mapping
            availability.add(it)
        }
    }

    private fun recordBegin(pts: Long, deadline: Long?, supplied: Long, mapping: Long,
                            mappingStable: Boolean, clock: VideoSchedulingClock?,
                            scheduleAtNs: Long, independent: Boolean): Group? {
        if (closed) return null
        val group = find(pts) ?: add(pts).also { it.unsafe = true }
        group.releases++
        group.pending = true
        group.deadline = if (mappingStable) deadline else null
        if (independent) {
            if (!mappingStable) mappingChanged++
            else if (deadline == null) noClock++
        }
        group.supplied = supplied
        group.mapping = mapping
        group.mappingStable = mappingStable
        group.clock = clock
        group.scheduleAtNs = scheduleAtNs
        group.scheduleSequence = if (independent) ++scheduleSequence else 0
        if (independent && group.releases == 1) {
            val occurrence = Occurrence(pts, group.deadline, scheduleAtNs, mapping,
                group.scheduleSequence, example(group))
            group.schedulingOccurrence = occurrence
            link(previousSchedule, occurrence, false)
            previousSchedule = occurrence
        } else previousSchedule = null
        refresh(group)
        return group
    }

    private fun recordFinish(group: Group?, success: Boolean) {
        group ?: return
        if (closed || group.publicationLost || !groups.contains(group)) return
        group.pending = false
        if (success) {
            group.success = true
            group.deadline?.let { difference(group.supplied, it)?.let(clamp::add) }
        } else {
            failed++
            group.success = false
        }
        refresh(group)
    }

    private fun recordCallback(pts: Long, supplied: Long, observed: Long, mapping: Long) {
        if (closed) return
        callbackSequence++
        if (observed < supplied) futureCallbacks++
        val group = find(pts)
        if (group == null) {
            unmatched++
            if (evictedThrough?.let { pts <= it } == true) outsideWindowCallbacks++
            previousCallback = null
            return
        }
        if (!group.pending && !group.success) {
            group.unsafe = true
            unmatched++
            refresh(group)
            previousCallback = null
            return
        }
        group.callbacks++
        group.callbackAt = supplied
        group.observedAt = observed
        group.callbackMapping = mapping
        group.callbackSequence = callbackSequence
        if (group.callbacks == 1) {
            val occurrence = Occurrence(pts, group.deadline, supplied, group.mapping, callbackSequence)
            group.callbackOccurrence = occurrence
            link(previousCallback, occurrence, true)
            previousCallback = occurrence
        } else previousCallback = null
        refresh(group)
    }

    private fun refresh(g: Group) {
        val valid = g.sealed && !g.pending && g.success && !g.unsafe && g.outputs == 1 && g.releases == 1
        g.schedulingOccurrence?.valid = valid
        g.callbackOccurrence?.valid = valid && g.callbacks == 1 && g.deadline != null &&
            g.observedAt >= g.callbackAt &&
            g.mapping == g.callbackMapping && difference(g.callbackAt, checkNotNull(g.deadline)) != null &&
            difference(g.observedAt, g.callbackAt) != null
    }

    private fun link(previous: Occurrence?, current: Occurrence, callback: Boolean) {
        if (previous != null && current.sequence == previous.sequence + 1 && current.pts > previous.pts &&
            current.mapping == previous.mapping && current.deadline != null && previous.deadline != null)
            pairs.addLast(Pair(previous, current, callback))
    }

    private fun accumulatePair(pair: Pair, totals: Correlations) {
        val p = pair.previous
        val g = pair.current
        if (!p.valid || !g.valid) return
        val ptsNs = difference(g.pts, p.pts)?.let(::nanos) ?: return
        val deadlineNs = difference(checkNotNull(g.deadline), checkNotNull(p.deadline)) ?: return
        val r = totals.ranges
        if (pair.callback) {
            val callbackNs = difference(g.atNs, p.atNs) ?: return
            r[2].add(ptsNs); r[3].add(deadlineNs); r[4].add(callbackNs)
            difference(callbackNs, ptsNs)?.let(r[5]::add)
            difference(callbackNs, deadlineNs)?.let(r[6]::add)
        } else difference(deadlineNs, ptsNs)?.let { delta ->
            r[7].add(delta)
            val example = PairExample(delta, checkNotNull(p.scheduling), checkNotNull(g.scheduling))
            if (totals.minimum?.let { delta < it.delta } != false) totals.minimum = example
            if (totals.maximum?.let { delta > it.delta } != false) totals.maximum = example
        }
    }

    private fun find(pts: Long): Group? = groups.firstOrNull { it.pts == pts }
    private fun add(pts: Long): Group {
        if (groups.size == LIMIT) {
            val old = groups.removeFirst()
            evicted++
            if (old.pending) incomplete++
            else {
                if (old.sealed) {
                    accumulateSchedule(old, committed)
                    accumulateCallback(old, committed)
                }
                if (old.success && old.callbacks == 0 && !old.publicationLost) missing++
                else if (!old.sealed && (old.success || old.callbacks > 0)) incomplete++
            }
            evictedThrough = maxOf(evictedThrough ?: old.pts, old.pts)
            old.schedulingOccurrence?.retired = true
            old.callbackOccurrence?.retired = true
            // An adjacency stays reversible until both endpoints leave the duplicate-detection window.
            val iterator = pairs.iterator()
            while (iterator.hasNext()) {
                val pair = iterator.next()
                if (pair.previous.retired && pair.current.retired) {
                    accumulatePair(pair, committed)
                    iterator.remove()
                }
            }
        }
        return Group(pts).also {
            if (evictedThrough?.let { watermark -> pts <= watermark } == true) it.unsafe = true
            groups.addLast(it)
        }
    }

    private fun accumulateSchedule(g: Group, totals: Correlations) {
        val r = totals.ranges
        val newer = g.scheduleSequence > totals.lastScheduleSequence
        if (newer) totals.lastScheduleSequence = g.scheduleSequence
        if (g.success && !g.unsafe && g.outputs == 1 && g.releases == 1) {
            if (newer) totals.latestSchedule = example(g)
            g.clock?.let { c ->
                difference(g.scheduleAtNs, c.readAtNs)?.let(r[8]::add)
            }
        }
    }

    private fun accumulateCallback(g: Group, totals: Correlations) {
        val r = totals.ranges
        when {
            g.unsafe || g.outputs != 1 || g.releases > 1 || g.callbacks > 1 -> {
                if (g.releases > 0 || g.callbacks > 0) {
                    totals.ambiguous++
                }
            }
            !g.success -> {
                if (g.callbacks > 0) totals.unmatched++
            }
            g.callbacks == 0 -> Unit
            g.observedAt < g.callbackAt -> Unit
            g.deadline == null -> Unit
            g.mapping != g.callbackMapping -> { totals.mappingChanged++ }
            else -> {
                val deadline = checkNotNull(g.deadline)
                val error = difference(g.callbackAt, deadline)
                val observation = difference(g.observedAt, g.callbackAt)
                if (error == null || observation == null) return
                totals.matched++
                r[0].add(error)
                r[1].add(observation)
                val magnitude = if (error == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(error)
                if (magnitude > totals.worstMagnitude) {
                    totals.worstMagnitude = magnitude
                    totals.exemplar = arrayOf(g.pts, deadline, g.supplied, g.callbackAt, g.observedAt,
                        g.availabilityNs.takeIf { g.availabilityMapping == g.mapping })
                    totals.exemplarClock = example(g)
                }
            }
        }
    }

    private fun correlations(): Correlations {
        val totals = committed.copy()
        val eligible = groups.filter { it.sealed && !it.pending }
        eligible.forEach { accumulateSchedule(it, totals); accumulateCallback(it, totals) }
        pairs.forEach { accumulatePair(it, totals) }
        return totals
    }

    @Synchronized fun snapshot(final: Boolean): DiagnosticMetadata {
        beforeDrainForTest?.invoke()
        val finalize = final || closeRequested.get()
        if (finalize && !closeAdmission()) return FencePendingSnapshot
        if (!closed) drain(finalize)
        if (finalize && !closed) {
            committed = correlations()
            // The final PTS is deliberately not sealed: more equal-PTS outputs may exist.
            groups.forEach {
                if (it.pending) incomplete++
                else if (it.success && it.callbacks == 0 && !it.publicationLost) missing++
                else if (it.sealed) Unit
                else if (it.callbacks > 0 || it.releases > 0) {
                    if (it.unsafe || it.outputs != 1 || it.releases > 1 || it.callbacks > 1) committed.ambiguous++
                    else if (!it.success && it.callbacks > 0) committed.unmatched++
                    else incomplete++
                }
            }
            groups.clear()
            pairs.clear()
            previousCallback = null
            previousSchedule = null
            closed = true
        }
        val totals = correlations()
        val pending = groups.count { it.pending || it.success && it.callbacks == 0 && !it.publicationLost }
        val counts = longArrayOf(totals.matched, missing, pending.toLong(), unmatched + totals.unmatched,
            totals.ambiguous, evicted, incomplete, failed, noClock, mappingChanged + totals.mappingChanged,
            futureCallbacks, outsideWindowCallbacks, publicationOverflow, publicationDiscarded,
            publicationContention, publicationRegistrationContention, publicationFenced, publicationPendingAtSnapshot)
        val ranges = arrayOf(availability.snapshot(), clamp.snapshot()) + totals.ranges.map { it.snapshot() }
        return Snapshot(counts, ranges, totals.exemplar?.clone(), totals.exemplarClock, totals.latestSchedule,
            totals.minimum, totals.maximum, registrationUncertain)
    }

    private class Snapshot(private val counts: LongArray, private val ranges: Array<LongArray>,
                           private val exemplar: Array<Long?>?, private val exemplarClock: ScheduleExample?,
                           private val latestSchedule: ScheduleExample?, private val minimum: PairExample?,
                           private val maximum: PairExample?, private val uncertain: Boolean) : DiagnosticMetadata {
        override fun json(): JSONObject {
            val json = JSONObject().put("schema", "video_frame_timing").put("capacity", LIMIT)
                .put("publicationCapacity", PUBLICATION_LIMIT)
                .put("snapshotError", false)
            val names = arrayOf("matched", "missing", "pending", "unmatched", "ambiguous", "evicted",
                "incomplete", "releaseFailed", "clockUnavailable", "mappingChanged", "futureCallbacks",
                "outsideWindowCallbacks", "publicationOverflow", "publicationDiscarded",
                "publicationContention", "publicationRegistrationContention", "publicationFenced",
                "publicationPendingAtSnapshot")
            names.forEachIndexed { index, name ->
                if (name == "publicationRegistrationContention" && uncertain) {
                    // Unregistered attempts cannot be fenced without registering them;
                    // a caller may still be between exhausting CAS and recording loss.
                    json.put(name, JSONObject.NULL)
                    json.put("publicationRegistrationContentionLowerBound", "${counts[index]}")
                } else json.put(name, "${counts[index]}")
            }
            val rangeNames = arrayOf("decodedMinusDeadline", "suppliedMinusDeadline", "callbackMinusDeadline",
                "observedMinusCallback", "ptsCadence", "deadlineCadence", "callbackCadence",
                "callbackCadenceMinusPts", "callbackCadenceMinusDeadline", "deadlineCadenceMinusPts",
                "clockReadToSchedule")
            rangeNames.forEachIndexed { index, name ->
                val range = ranges[index]
                json.put(name, JSONObject().put("count", "${range[0]}")
                    .put("minNs", if (range[0] == 0L) JSONObject.NULL else "${range[1]}")
                    .put("maxNs", if (range[0] == 0L) JSONObject.NULL else "${range[2]}"))
            }
            val example = exemplar?.let { values ->
                JSONObject().apply {
                    arrayOf("ptsUs", "deadlineNs", "releaseNs", "callbackNs", "observedNs",
                        "decodedMinusDeadlineNs").forEachIndexed { index, name ->
                        put(name, values[index]?.toString() ?: JSONObject.NULL)
                    }
                }
            }
            json.put("worstCallbackErrorExample", example ?: JSONObject.NULL)
            example?.put("scheduling", schedulingJson(exemplarClock))
            json.put("latestSchedulingExample", schedulingJson(latestSchedule))
            json.put("minimumDeadlineCadenceExample", pairJson(minimum))
            json.put("maximumDeadlineCadenceExample", pairJson(maximum))
            json.put("correlationsComplete", !uncertain)
            if (uncertain) {
                json.put("matched", JSONObject.NULL)
                rangeNames.forEach { json.put(it, JSONObject.NULL) }
                arrayOf("worstCallbackErrorExample", "latestSchedulingExample",
                    "minimumDeadlineCadenceExample", "maximumDeadlineCadenceExample")
                    .forEach { json.put(it, JSONObject.NULL) }
            }
            return json
        }

        private fun pairJson(pair: PairExample?): Any = pair?.let {
            JSONObject().put("deadlineCadenceMinusPtsNs", "${it.delta}")
                .put("previous", schedulingJson(it.previous)).put("current", schedulingJson(it.current))
        } ?: JSONObject.NULL

        private fun schedulingJson(example: ScheduleExample?): Any = example?.let { e ->
            JSONObject().apply {
                put("mappingStable", e.mappingStable)
                fun field(name: String, value: Long?) { put(name, value?.toString() ?: JSONObject.NULL) }
                field("ptsUs", e.pts)
                field("deadlineNs", e.deadline)
                field("releaseNs", e.supplied)
                field("scheduleAtNs", e.scheduleAt)
                field("mappingRevision", e.mapping)
                put("clock", e.clock?.let { c ->
                    JSONObject().apply {
                        fun value(name: String, number: Long?) { put(name, number?.toString() ?: JSONObject.NULL) }
                        value("readAtNs", c.readAtNs)
                        value("mappingRevision", c.mappingRevision)
                        value("delayUs", c.delayUs)
                        value("positionUs", c.positionUs)
                    }
                } ?: JSONObject.NULL)
            }
        } ?: JSONObject.NULL
    }

    private fun difference(a: Long, b: Long): Long? =
        try { Math.subtractExact(a, b) } catch (_: ArithmeticException) { null }
    private fun nanos(us: Long): Long? =
        try { Math.multiplyExact(us, 1000L) } catch (_: ArithmeticException) { null }
}
