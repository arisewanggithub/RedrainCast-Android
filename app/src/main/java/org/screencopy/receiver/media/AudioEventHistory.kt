package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

internal class AudioEventHistory {
    private data class Event(val ns: Long, val kind: String, val a: Long, val b: Long)
    private val events = ArrayDeque<Event>()
    private var lastRefillNs: Long? = null
    private var lastDumpNs: Long? = null
    private var previousUnderruns: Int? = null
    private var pendingUnderruns = 0L
    private var sequence = 0L
    private var overwritten = 0L
    private val dropped = AtomicLong()
    private val lock = ReentrantLock()
    internal var afterRecordLockForTest: (() -> Unit)? = null

    private fun append(ns: Long, kind: String, a: Long, b: Long) {
        if (events.size == 512) { events.removeFirst(); overwritten++ }
        events.addLast(Event(ns, kind, a, b))
    }

    fun record(ns: Long, kind: String, a: Long, b: Long) {
        if (!lock.tryLock()) { dropped.incrementAndGet(); return }
        try {
            afterRecordLockForTest?.invoke()
            append(ns, kind, a, b)
        } finally { lock.unlock() }
    }

    fun refill(ns: Long, paddingUs: Long, pcmFrames: Int) {
        if (!lock.tryLock()) { dropped.incrementAndGet(); return }
        try {
            if (paddingUs > 5000 && lastRefillNs?.let { ns - it < 5_000_000 } == true) return
            lastRefillNs = ns
            append(ns, "refill", paddingUs, pcmFrames.toLong())
        } finally { lock.unlock() }
    }

    // Underrun accounting and dump are owned by the audio worker.
    fun start(count: Int) { previousUnderruns = count }

    fun dump(ns: Long, count: Int): List<String> = capture(ns, count)?.lines() ?: emptyList()

    fun capture(ns: Long, count: Int): AudioDiagnosticSnapshot? {
        previousUnderruns?.let { pendingUnderruns += (count.toLong() - it).coerceAtLeast(0) }
        previousUnderruns = count
        if (pendingUnderruns == 0L || lastDumpNs?.let { ns - it < 1_000_000_000 } == true)
            return null
        // Defer the dump rather than wait behind a stalled producer; preserve the underrun.
        if (!lock.tryLock()) return null
        return try {
            sequence++
            lastDumpNs = ns
            val value = Dump(sequence, ns, count, pendingUnderruns, overwritten, dropped.get(), events.toList())
            pendingUnderruns = 0
            value
        } finally { lock.unlock() }
    }

    private data class Dump(val sequence: Long, val ns: Long, val count: Int, val underruns: Long,
                            val overwritten: Long, val dropped: Long, val events: List<Event>) : AudioDiagnosticSnapshot {
        override fun lines(): List<String> {
            val result = mutableListOf("event=AUDIO_UNDERRUN_HISTORY id=$sequence mono_ns=$ns" +
                " native_delta=$underruns native_count=$count entries=${events.size}" +
                " overwritten=$overwritten dropped=$dropped")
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
