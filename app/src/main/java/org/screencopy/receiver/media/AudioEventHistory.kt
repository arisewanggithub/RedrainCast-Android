package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class AudioEventHistory {
    private data class Event(val ns: Long, val kind: String, val a: Long, val b: Long)
    // Only the changed page and outer array are copied before atomic publication.
    private data class State(
        val pages: Array<Array<Event?>>, val next: Long, val lastRefillNs: Long?,
        val lastQueueSequence: Long?, val overwritten: Long
    )
    private val state = AtomicReference(State(Array(16) { arrayOfNulls<Event>(32) }, 0, null, null, 0))
    private var lastDumpNs: Long? = null
    private var previousUnderruns: Int? = null
    private var pendingUnderruns = 0L
    private var sequence = 0L
    private val dropped = AtomicLong()
    internal var beforeRecordPublicationForTest: (() -> Unit)? = null

    private fun append(ns: Long, kind: String, a: Long, b: Long,
                       queueSequence: Long? = null, refill: Boolean = false) {
        repeat(4) {
            val previous = state.get()
            if (queueSequence != null && previous.lastQueueSequence?.let { queueSequence <= it } == true) {
                dropped.incrementAndGet()
                return
            }
            if (refill && a > 5000 && previous.lastRefillNs?.let { ns - it < 5_000_000 } == true) return
            val index = (previous.next and 511).toInt()
            val pages = previous.pages.copyOf()
            val page = pages[index / 32].copyOf()
            val overwritten = previous.overwritten + if (page[index % 32] == null) 0 else 1
            page[index % 32] = Event(ns, kind, a, b)
            pages[index / 32] = page
            val updated = State(pages, previous.next + 1, if (refill) ns else previous.lastRefillNs,
                queueSequence ?: previous.lastQueueSequence, overwritten)
            beforeRecordPublicationForTest?.invoke()
            if (state.compareAndSet(previous, updated)) return
        }
        dropped.incrementAndGet()
    }

    fun record(ns: Long, kind: String, a: Long, b: Long) = append(ns, kind, a, b)

    fun recordQueue(queueSequence: Long, ns: Long, kind: String, a: Long, b: Long) =
        append(ns, kind, a, b, queueSequence = queueSequence)

    fun refill(ns: Long, paddingUs: Long, pcmFrames: Int) =
        append(ns, "refill", paddingUs, pcmFrames.toLong(), refill = true)

    // Underrun accounting and dump are owned by the audio worker.
    fun start(count: Int) { previousUnderruns = count }

    fun dump(ns: Long, count: Int): List<String> = capture(ns, count)?.lines() ?: emptyList()

    fun capture(ns: Long, count: Int): AudioDiagnosticSnapshot? {
        previousUnderruns?.let { pendingUnderruns += (count.toLong() - it).coerceAtLeast(0) }
        previousUnderruns = count
        if (pendingUnderruns == 0L || lastDumpNs?.let { ns - it < 1_000_000_000 } == true)
            return null
        sequence++
        lastDumpNs = ns
        val value = Dump(sequence, ns, count, pendingUnderruns, dropped.get(), state.get())
        pendingUnderruns = 0
        return value
    }

    private data class Dump(val sequence: Long, val ns: Long, val count: Int, val underruns: Long,
                            val dropped: Long, val state: State) : AudioDiagnosticSnapshot {
        override fun lines(): List<String> {
            val size = minOf(state.next, 512L).toInt()
            val first = state.next - size
            val events = List(size) { offset ->
                val index = ((first + offset) and 511).toInt()
                checkNotNull(state.pages[index / 32][index % 32])
            }
            val result = mutableListOf("event=AUDIO_UNDERRUN_HISTORY id=$sequence mono_ns=$ns" +
                " native_delta=$underruns native_count=$count entries=${events.size}" +
                " overwritten=${state.overwritten} dropped=$dropped")
            // Separate bounded records avoid Android logcat's per-message truncation.
            events.chunked(8).forEachIndexed { index, chunk ->
                result.add("event=AUDIO_HISTORY id=$sequence part=$index data=" + chunk.joinToString(";") {
                    "${(it.ns - ns) / 1000},${it.kind},${it.a},${it.b}"
                })
            }
            return result
        }
    }
}
