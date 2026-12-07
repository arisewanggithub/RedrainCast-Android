package org.screencopy.receiver.media

internal data class AudioIsolationSnapshot(
    val epoch: Long, val atNs: Long, val mode: String,
    val dequeued: Long, val dequeuedBytes: Long,
    val firstDequeuedPtsUs: Long?, val lastDequeuedPtsUs: Long?,
    val lastDequeueNs: Long?, val maxDequeueGapNs: Long,
    val decoded: Long, val decodedBytes: Long, val firstDecodedPtsUs: Long?,
    val lastDecodedPtsUs: Long?, val lastDecodedNs: Long?, val maxDecodedGapNs: Long,
    val aacOutputs: Long, val aacConfiguration: Long, val aacEmpty: Long,
    val aacReleaseAttempts: Long, val aacReleaseSuccesses: Long, val aacReleaseFailures: Long,
    val boundaryQueue: Int, val boundaryHeld: Boolean, val pendingQueue: Int,
    val rawPcmPreparedUnits: Long, val rawPcmOutputDiscardedFrames: Long,
    val codecDecodedUnits: Long, val codecOutputDiscardedFrames: Long
)

/** One receive-lane writer; readers only see complete, rate-limited publications. */
internal class AudioIsolationIngress(val epoch: Long, val mode: AudioPlayer.IsolationMode,
                                     private val changed: (() -> Unit)? = null) {
    internal data class Snapshot(
        val atNs: Long, val units: Long, val bytes: Long, val admitted: Long,
        val rejected: Long, val disposed: Long, val stale: Long, val errors: Long,
        val firstPtsUs: Long?, val lastPtsUs: Long?, val lastProgressNs: Long?,
        val maxProgressGapNs: Long
    )
    @Volatile private var requested = true
    @Volatile private var published: Snapshot? = null
    @Volatile private var overlapping = false
    private var units = 0L
    private var bytes = 0L
    private var admitted = 0L
    private var rejected = 0L
    private var disposed = 0L
    private var stale = 0L
    private var errors = 0L
    private var firstPts = -1L
    private var lastPts = -1L
    private var lastAt = 0L
    private var maxAtGap = 0L
    private var publishedAt = Long.MIN_VALUE

    fun snapshot(): Snapshot? { requested = true; return published }
    fun publishedSnapshot(): Snapshot? = published
    fun overlap() {
        if (!overlapping) {
            overlapping = true
            changed?.invoke()
        }
    }
    fun hasOverlap() = overlapping
    fun validated(packet: AccessUnit) {
        val at = System.nanoTime()
        if (units == 0L) firstPts = packet.ptsUs
        else maxAtGap = maxOf(maxAtGap, (at - lastAt).coerceAtLeast(0))
        units++
        bytes += packet.bytes.size
        lastPts = packet.ptsUs
        lastAt = at
    }
    fun completed(admission: Boolean?, intentional: Boolean, staleUnit: Boolean = false) {
        if (admission == true) admitted++
        if (admission == false) rejected++
        if (intentional) disposed++
        if (staleUnit) stale++
        publish()
    }
    fun stale() { stale++; publish() }
    fun failed() { errors++; publish(force = true) }
    private fun publish(force: Boolean = false) {
        val at = System.nanoTime()
        if (force || requested && (publishedAt == Long.MIN_VALUE || at - publishedAt >= 1_000_000_000L)) {
            published = Snapshot(at, units, bytes, admitted, rejected, disposed, stale, errors,
                firstPts.takeIf { it >= 0 }, lastPts.takeIf { it >= 0 },
                lastAt.takeIf { units > 0 }, maxAtGap)
            publishedAt = at
            requested = changed != null
            changed?.invoke()
        }
    }
}
