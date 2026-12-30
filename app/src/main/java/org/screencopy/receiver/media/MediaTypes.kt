package org.screencopy.receiver.media

data class VideoFormat(
    val mime: String,
    val width: Int,
    val height: Int,
    val configuration: List<ByteArray>,
    val frameRate: Int,
    val rotation: Int = 0,
    val videoColor: org.screencopy.receiver.protocol.HdrVideoColor? = null,
    val toneMapToSdr: Boolean = false,
    val windowsAv1Sdr: Boolean = false
)

data class AudioFormat(
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val configuration: ByteArray,
    val preSkip: Int = 0,
    val outputGainQ8: Int = 0,
    val sourceClockQualified: Boolean = false,
    val sourcePcmOriginUs: Long? = null,
    val estimatedSourceClock: Boolean = false,
    val windowsEstimatedSourceClock: Boolean = false
)

data class AccessUnit(val ptsUs: Long, val bytes: ByteArray, val keyFrame: Boolean = false, val rotation: Int = 0) {
    internal var diagnosticAudioTiming: dev.redrain.cast.diagnostics.DiagnosticAudioTiming? = null
    internal var diagnosticPacketId = 0L
    @Volatile internal var receiverArrivalNs: Long? = null
        private set
    internal fun markReceiverArrival(atNs: Long) {
        if (receiverArrivalNs == null) receiverArrivalNs = atNs
    }
}

open class PlaybackException(message: String, val code: String = "DECODER_FAILED") : IllegalStateException(message)

enum class QueueLimit { PACKETS, BYTES, PTS }

data class QueuePressure(
    val track: Int,
    val limit: QueueLimit,
    val queuedPackets: Int,
    val queuedBytes: Int,
    val attemptedPackets: Int,
    val attemptedBytes: Long,
    val spanUs: Long,
    val maxPackets: Int,
    val maxBytes: Int,
    val maxSpanUs: Long,
    val waitedMs: Long = 0,
    val detectedAtNs: Long = -1,
    val incomingPtsUs: Long = -1,
    val encodedBytes: Int = -1,
    val retainedDecodedBytes: Int = -1,
    val reservationPressure: Boolean = false
) {
    fun logMessage(): String = "track=$track queue_limit=$limit queued_packets=$queuedPackets queued_bytes=$queuedBytes" +
        " attempted_packets=$attemptedPackets attempted_bytes=$attemptedBytes relative_pts_span_us=$spanUs" +
        " max_packets=$maxPackets max_bytes=$maxBytes max_span_us=$maxSpanUs wait_ms=$waitedMs"
}

class QueueCongestionException internal constructor(val pressure: QueuePressure, internal val expiredIntentionalHold: Boolean) :
    PlaybackException("Playback admission stalled: ${pressure.logMessage()}", "CONGESTION") {
    constructor(pressure: QueuePressure) : this(pressure, false)
}

/** Original source units are microseconds multiplied by the source sample rate. */
data class PlayedAudioCoverage(val startUnits: Long, val endUnits: Long, val sampleRate: Int) {
    init { require(sampleRate > 0 && startUnits >= 0 && endUnits >= startUnits) }
}

/** Duration and byte limits apply as well as a packet count limit. */
class PacketBudget(
    private val maxBytes: Int,
    private val maxDurationUs: Long
) {
    private val entries = ArrayDeque<Pair<Long, Int>>()
    private val minima = ArrayDeque<Long>()
    private val maxima = ArrayDeque<Long>()
    private var bytes = 0

    @Synchronized
    fun add(packet: AccessUnit) {
        pressureLocked(packet)?.let { throw QueueCongestionException(it) }
        addCheckedLocked(packet)
    }

    // TrackWorker owns its budget and calls these methods under its queue monitor.
    internal fun addCheckedLocked(packet: AccessUnit) {
        entries.addLast(packet.ptsUs to packet.bytes.size)
        bytes += packet.bytes.size
        while (minima.isNotEmpty() && minima.last() > packet.ptsUs) minima.removeLast()
        while (maxima.isNotEmpty() && maxima.last() < packet.ptsUs) maxima.removeLast()
        minima.addLast(packet.ptsUs)
        maxima.addLast(packet.ptsUs)
    }

    @Synchronized
    fun pressure(packet: AccessUnit, track: Int = 0, maxPackets: Int = Int.MAX_VALUE, waitedMs: Long = 0,
                 retainedBytes: Int = 0): QueuePressure? =
        pressureLocked(packet, track, maxPackets, waitedMs, retainedBytes)

    internal fun pressureLocked(packet: AccessUnit, track: Int = 0, maxPackets: Int = Int.MAX_VALUE,
                                waitedMs: Long = 0, retainedBytes: Int = 0): QueuePressure? {
        require(packet.ptsUs >= 0) { "Negative presentation timestamp" }
        require(retainedBytes >= 0)
        // Played proof can be invalidated by an earlier FIFO decode. It cannot
        // exempt queued dependencies from the admission duration bound.
        val minimum = minOf(minima.firstOrNull() ?: packet.ptsUs, packet.ptsUs)
        val maximum = maxOf(maxima.firstOrNull() ?: packet.ptsUs, packet.ptsUs)
        val attemptedBytes = bytes.toLong() + retainedBytes + packet.bytes.size
        val limit = when {
            entries.size >= maxPackets -> QueueLimit.PACKETS
            attemptedBytes > maxBytes -> QueueLimit.BYTES
            maximum - minimum > maxDurationUs -> QueueLimit.PTS
            else -> return null
        }
        return QueuePressure(track, limit, entries.size, bytes + retainedBytes, entries.size + 1, attemptedBytes,
            maximum - minimum, maxPackets, maxBytes, maxDurationUs, waitedMs)
    }

    @Synchronized
    fun remove() = removeLocked()

    internal fun removeLocked() {
        val entry = entries.removeFirst()
        bytes -= entry.second
        if (minima.first() == entry.first) minima.removeFirst()
        if (maxima.first() == entry.first) maxima.removeFirst()
    }

    @Synchronized
    fun clear() = clearLocked()

    internal fun clearLocked() { entries.clear(); minima.clear(); maxima.clear(); bytes = 0 }
    internal fun bytesLocked(): Int = bytes
    internal fun spanLocked(): Long = if (entries.isEmpty()) 0 else maxima.first() - minima.first()
}
