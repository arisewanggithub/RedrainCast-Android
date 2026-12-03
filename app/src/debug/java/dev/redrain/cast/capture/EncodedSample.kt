package dev.redrain.cast.capture

import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFormat
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class CaptureFailure(val code: String) : IllegalStateException(code)

internal interface SampleSink {
    fun start(format: VideoFormat, rotation: Int)
    fun write(bytes: ByteArray, ptsUs: Long, key: Boolean)
    fun finish(durationUs: Long)
    fun discard()
}

/** One video-lane producer; the independent writer owns all parsing, muxing and disk work. */
internal class EncodedSample(
    val durationUs: Long,
    private val armedNs: Long,
    private val sink: SampleSink,
    private val format: VideoFormat,
    private val byteLimit: Long = MAX_BYTES,
    private val queueBytes: Long = QUEUE_BYTES,
    private val queuePackets: Int = 64,
    private val packetLimit: Int = 9000
) {
    companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
        const val QUEUE_BYTES = 8L * 1024 * 1024
        const val MAX_FRAME_BYTES = 2 * 1024 * 1024
        const val KEY_WAIT_NS = 15_000_000_000L
        const val RECORDING_GRACE_NS = 5_000_000_000L
    }

    private val queue = ConcurrentLinkedQueue<AccessUnit>()
    private val retainedBytes = AtomicLong()
    private val retainedPackets = AtomicInteger()
    private val failure = AtomicReference<String?>()
    private val totalBytes = AtomicLong()
    private val totalPackets = AtomicInteger()
    @Volatile var done = false
        private set
    var result: String? = null
        private set
    @Volatile private var firstPts = -1L
    private var lastPts = -1L
    private var firstNs = 0L
    private var rotation = -1
    private var config: Map<Int, ByteArray>? = null
    private val codec get() = if (format.mime == "video/avc") "h264" else "h265"

    init { require(durationUs in 1_000_000..30_000_000) }

    fun fail(code: String) { failure.compareAndSet(null, code) }

    fun offer(packet: AccessUnit, receivedNs: Long) {
        if (done || failure.get() != null) return
        if (receivedNs - armedNs >= durationUs * 1000 + KEY_WAIT_NS + RECORDING_GRACE_NS) {
            fail("OPT_IN_EXPIRED")
            return
        }
        if (firstPts < 0 && receivedNs - armedNs >= KEY_WAIT_NS) {
            fail("KEYFRAME_TIMEOUT_NO_REQUEST_AVAILABLE")
            return
        }
        if (totalPackets.incrementAndGet() > packetLimit) { fail("FRAME_COUNT_LIMIT"); return }
        val size = packet.bytes.size
        if (size == 0 || size > MAX_FRAME_BYTES) { fail("FRAME_LIMIT"); return }
        if (totalBytes.addAndGet(size.toLong()) > byteLimit) { fail("BYTE_LIMIT"); return }
        if (retainedPackets.incrementAndGet() > queuePackets) {
            retainedPackets.decrementAndGet()
            fail("QUEUE_OVERFLOW")
            return
        }
        if (retainedBytes.addAndGet(size.toLong()) > queueBytes) {
            retainedBytes.addAndGet(-size.toLong())
            retainedPackets.decrementAndGet()
            fail("QUEUE_OVERFLOW")
            return
        }
        // Receiver payloads are immutable after construction; retain rather than copy on ingress.
        queue.offer(packet)
        if (done || failure.get() != null) queue.remove(packet)
    }

    fun pump(nowNs: Long) {
        if (done) return
        try {
            failure.get()?.let { throw CaptureFailure(it) }
            if (firstPts < 0 && nowNs - armedNs >= KEY_WAIT_NS)
                throw CaptureFailure("KEYFRAME_TIMEOUT_NO_REQUEST_AVAILABLE")
            if (firstPts >= 0 && nowNs - firstNs >= durationUs * 1000 + RECORDING_GRACE_NS)
                throw CaptureFailure("STREAM_TIMEOUT")
            if (config == null) config = configuration(format)
            // Bound each turn so control commands and cancellation cannot starve behind traffic.
            repeat(queuePackets) {
                failure.get()?.let { throw CaptureFailure(it) }
                val packet = queue.poll() ?: return
                retainedBytes.addAndGet(-packet.bytes.size.toLong())
                retainedPackets.decrementAndGet()
                if (packet.ptsUs < 0) throw CaptureFailure("INVALID_PTS")
                if (firstPts < 0 && !packet.keyFrame) return@repeat
                if (firstPts >= 0) {
                    if (packet.ptsUs <= lastPts || packet.ptsUs - lastPts > 1_000_000)
                        throw CaptureFailure("UNSUPPORTED_PTS")
                    if (packet.ptsUs - firstPts >= durationUs) {
                        sink.finish(durationUs)
                        failure.get()?.let { throw CaptureFailure(it) }
                        done = true
                        result = "COMPLETE"
                        clear()
                        return
                    }
                }
                if (packet.rotation !in listOf(0, 90, 180, 270))
                    throw CaptureFailure("INVALID_ROTATION")
                if (firstPts >= 0 && rotation != packet.rotation)
                    throw CaptureFailure("ROTATION_CHANGED")
                val units = nals(packet.bytes)
                val expected = checkNotNull(config)
                for (nal in units) {
                    val type = type(nal, codec)
                    if (codec == "h264" && type in setOf(2, 3, 4, 13, 14, 15, 20, 21))
                        throw CaptureFailure("UNSUPPORTED_AVC_EXTENSION")
                    if (type in expected && !nal.contentEquals(expected.getValue(type)))
                        throw CaptureFailure("CONFIGURATION_CHANGED")
                }
                val idr = units.any {
                    val type = type(it, codec)
                    if (codec == "h264") type == 5 else type == 19 || type == 20
                }
                if (packet.keyFrame && !idr) throw CaptureFailure("UNSUPPORTED_RANDOM_ACCESS")
                if (firstPts < 0) {
                    if (!idr) throw CaptureFailure("INVALID_KEYFRAME")
                    firstPts = packet.ptsUs
                    firstNs = nowNs
                    rotation = packet.rotation
                    sink.start(format, rotation)
                }
                sink.write(packet.bytes, packet.ptsUs - firstPts, idr)
                lastPts = packet.ptsUs
            }
        } catch (error: Exception) {
            result = (error as? CaptureFailure)?.code ?: "MUXER_FAILED"
            done = true
            try { sink.discard() } catch (_: Exception) { result = "CLEANUP_FAILED" }
            clear()
        }
    }

    private fun clear() { queue.clear() }

    internal fun queuedPacketsForTests() = queue.size
}

internal fun configuration(format: VideoFormat): Map<Int, ByteArray> {
    if (format.mime !in listOf("video/avc", "video/hevc") || format.videoColor != null || format.toneMapToSdr)
        throw CaptureFailure("UNSUPPORTED_FORMAT")
    if (format.configuration.sumOf { it.size.toLong() } > 256 * 1024)
        throw CaptureFailure("CONFIGURATION_LIMIT")
    val codec = if (format.mime == "video/avc") "h264" else "h265"
    val expected = if (codec == "h264") setOf(7, 8) else setOf(32, 33, 34)
    val units = format.configuration.flatMap(::nals)
    if (units.size != expected.size || units.map { type(it, codec) }.toSet() != expected)
        throw CaptureFailure("UNSUPPORTED_CONFIGURATION")
    return units.associateBy { type(it, codec) }
}

internal fun type(nal: ByteArray, codec: String): Int {
    if (nal.isEmpty() || nal[0].toInt() and 128 != 0 ||
        codec == "h265" && (nal.size < 2 || nal[1].toInt() and 7 == 0))
        throw CaptureFailure("INVALID_NAL")
    if (codec == "h265" && (nal[0].toInt() and 1 != 0 || nal[1].toInt() and 0xf8 != 0))
        throw CaptureFailure("UNSUPPORTED_HEVC_LAYER")
    return if (codec == "h264") nal[0].toInt() and 31 else (nal[0].toInt() ushr 1) and 63
}

internal fun nals(bytes: ByteArray): List<ByteArray> {
    fun prefix(i: Int): Int = when {
        i + 3 <= bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte() -> 3
        i + 4 <= bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() &&
            bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte() -> 4
        else -> 0
    }
    if (prefix(0) == 0) throw CaptureFailure("UNSUPPORTED_BITSTREAM")
    val result = ArrayList<ByteArray>()
    var start = prefix(0)
    var i = start
    fun add(end: Int) {
        var trimmed = end
        while (trimmed > start && bytes[trimmed - 1] == 0.toByte()) trimmed--
        if (trimmed == start || result.size >= 1024) throw CaptureFailure("INVALID_NAL")
        result.add(bytes.copyOfRange(start, trimmed))
    }
    while (i < bytes.size) {
        val length = prefix(i)
        if (length == 0) { i++; continue }
        add(i)
        start = i + length
        i = start
    }
    add(bytes.size)
    return result
}
