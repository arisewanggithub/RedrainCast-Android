package dev.redrain.cast.diagnostics

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Counts PCM capture reads; these are not receiver playback or silence metrics. */
internal class LiveSenderAudioCounters {
    private val reads = AtomicLong()
    private val bytes = AtomicLong()
    private val empty = AtomicLong()
    private val failures = AtomicLong()
    private val overflow = AtomicBoolean()
    private val contentionDrops = AtomicLong()

    private fun add(target: AtomicLong, value: Long) {
        repeat(4) {
            val before = target.get()
            val next = if (before > Long.MAX_VALUE - value) Long.MAX_VALUE else before + value
            if (target.compareAndSet(before, next)) {
                if (next == Long.MAX_VALUE) overflow.set(true)
                return
            }
        }
        incrementVideoLossCounter(contentionDrops)
    }

    fun record(count: Int) {
        add(reads, 1)
        when {
            count < 0 -> add(failures, 1)
            count == 0 -> add(empty, 1)
            else -> add(bytes, count.toLong())
        }
    }

    fun sample(): JSONObject {
        val total = bytes.get()
        return JSONObject().put("schema", "sender_audio_capture_v1")
            .put("reads", reads.get().toString()).put("bytes", total.toString())
            .put("frames", (total / 4).toString()).put("partialFrameBytes", (total % 4).toInt())
            .put("emptyReads", empty.get().toString()).put("failedReads", failures.get().toString())
            .put("sampleRate", 48000).put("channels", 2).put("bytesPerSample", 2)
            .put("overflow", overflow.get())
            .put("contentionDrops", contentionDrops.get().takeIf { it >= 0 }?.toString() ?: JSONObject.NULL)
            .put("snapshotAtomic", false)
    }
}
