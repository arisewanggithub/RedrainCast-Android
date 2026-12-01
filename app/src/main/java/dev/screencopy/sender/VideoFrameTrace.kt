package dev.screencopy.sender

import java.io.Writer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

internal enum class VideoFrameStage {
    CAPTURE_CALLBACK, CAPTURE_ACQUIRED, CAPTURE_FILTERED, SUBMIT_BEGIN, SUBMIT_END,
    ENCODED, SINK_RETURNED, WRITE_BEGIN, WRITE_END
}

internal data class VideoFrameEvent(
    val sequence: Int, val atNs: Long, val stage: VideoFrameStage, val ptsUs: Long, val generation: Int
)

internal data class VideoFrameSnapshot(
    val session: Long, val startedNs: Long, val stoppedNs: Long, val reason: String,
    val capacity: Int, val dropped: Int, val events: List<VideoFrameEvent>
) {
    fun writeTo(writer: Writer) {
        writer.appendLine("""{"kind":"header","session":$session,"frequency":1000000000,"startedNs":$startedNs,"capacity":$capacity}""")
        for (event in events) writer.appendLine(
            """{"kind":"event","sequence":${event.sequence},"atNs":${event.atNs},"stage":"${event.stage}","ptsUs":${event.ptsUs},"generation":${event.generation}}""")
        writer.appendLine("""{"kind":"summary","reason":"$reason","stoppedNs":$stoppedNs,"events":${events.size},"dropped":$dropped,"windowComplete":${reason == "duration" && dropped == 0}}""")
    }
}

internal class VideoFrameTrace(
    private val enabled: Boolean,
    private val session: Long,
    private val now: () -> Long = System::nanoTime,
    private val capacity: Int = 16_384,
    private val durationNs: Long = 30_000_000_000
) {
    companion object {
        const val LONG_DURATION_NS = 600_000_000_000L
        const val LONG_CAPACITY = 1_440_000
    }

    private data class Stop(val reason: String, val atNs: Long)
    private sealed interface Entry {
        data class Event(val atNs: Long, val stage: VideoFrameStage, val ptsUs: Long,
                         val generation: Int) : Entry
        data object Excluded : Entry
    }

    private val events = AtomicReferenceArray<Entry?>(if (enabled) capacity.coerceAtLeast(0) else 0)
    private val startedNs = AtomicReference<Long?>()
    // The sign bit closes admission and the remaining bits count pre-close reservations.
    private val reservations = AtomicLong()
    private val stop = AtomicReference<Stop?>()
    private val published = AtomicBoolean()
    internal var afterReservationForTest: (() -> Unit)? = null
    internal var beforeSnapshotForTest: (() -> Unit)? = null

    init { require(capacity > 0 && durationNs > 0) }

    fun record(stage: VideoFrameStage, ptsUs: Long = -1, generation: Int = 0) {
        if (!enabled || stop.get() != null || published.get()) return
        val existing = startedNs.get()
        val start: Long
        val at: Long
        if (existing == null) {
            val candidate = now()
            if (startedNs.compareAndSet(null, candidate)) {
                start = candidate
                at = candidate
            } else {
                start = checkNotNull(startedNs.get())
                at = now()
            }
        } else {
            start = existing
            at = now()
        }
        val index = reservations.getAndIncrement()
        if (index < 0) return
        afterReservationForTest?.invoke()
        if (index >= capacity) {
            stop.compareAndSet(null, Stop("capacity", at))
            return
        }
        val terminal = stop.get()
        val entry = when {
            terminal != null && at > terminal.atNs -> Entry.Excluded
            at - start >= durationNs -> {
                stop.compareAndSet(null, Stop("duration", at))
                Entry.Excluded
            }
            else -> Entry.Event(at, stage, ptsUs, generation)
        }
        events.set(index.toInt(), entry)
    }

    fun takeCompleted(force: Boolean = false): VideoFrameSnapshot? {
        if (!enabled || published.get()) return null
        val initialStart = startedNs.get()
        if (initialStart == null && !force) return null
        val at = now()
        if (stop.get() == null) {
            val reason = if (initialStart != null && at - initialStart >= durationNs) "duration"
                else if (force) "session_end" else return null
            stop.compareAndSet(null, Stop(reason, at))
        }
        if (!published.compareAndSet(false, true)) return null
        val count = reservations.getAndAdd(Long.MIN_VALUE).coerceAtLeast(0)
        val start = startedNs.get() ?: return null
        val terminal = checkNotNull(stop.get())
        if (start > terminal.atNs) return null
        beforeSnapshotForTest?.invoke()
        val admitted = minOf(count, capacity.toLong()).toInt()
        var lost = (count - admitted).coerceAtMost(Int.MAX_VALUE.toLong())
        val captured = ArrayList<Entry.Event>(admitted)
        for (index in 0 until admitted) {
            // A reservation still unpublished at retirement is counted as lost.
            when (val entry = events.getAndSet(index, null)) {
                is Entry.Event -> captured.add(entry)
                Entry.Excluded -> Unit
                null -> lost = (lost + 1).coerceAtMost(Int.MAX_VALUE.toLong())
            }
        }
        val ordered = captured.sortedBy { it.atNs }.mapIndexed { index, event ->
            VideoFrameEvent(index, event.atNs, event.stage, event.ptsUs, event.generation)
        }
        return VideoFrameSnapshot(session, start, terminal.atNs, terminal.reason, capacity, lost.toInt(), ordered)
    }
}
