package org.screencopy.receiver.media

/** One media-lane writer; readers only see complete, rate-limited publications. */
internal class VideoIsolationIngress(
    val epoch: Long,
    val mode: VideoPlayer.IsolationMode,
    private val format: VideoFormat,
    private var keySeen: Boolean,
    private var validatedPtsUs: Long
) {
    private val hdrAdmission = format.videoColor?.let { HdrBitstream.Admission(format) }
    fun validate(packet: AccessUnit) {
        if (!keySeen && !packet.keyFrame) throw PlaybackException("Video input FIRST_KEYFRAME")
        if (packet.ptsUs < 0 || packet.ptsUs < validatedPtsUs)
            throw PlaybackException("Video input INPUT_PTS")
        VideoPlayer.requireSupportedRotation(format.videoColor != null, packet.rotation)
        hdrAdmission?.validate(packet.bytes)
        keySeen = true
        validatedPtsUs = packet.ptsUs
    }

    internal data class Snapshot(
        val epoch: Long, val atNs: Long, val units: Long, val bytes: Long,
        val admitted: Long, val rejected: Long, val disposed: Long,
        val firstPtsUs: Long, val lastPtsUs: Long, val maxPtsGapUs: Long,
        val lastProgressNs: Long, val maxProgressGapNs: Long,
        val validationErrors: Long, val staleUnits: Long,
        val transitionOverlap: Boolean
    )
    @Volatile private var requested = true
    @Volatile private var published: Snapshot? = null
    private var units = 0L
    private var bytes = 0L
    private var admitted = 0L
    private var rejected = 0L
    private var disposed = 0L
    private var firstPts = -1L
    private var lastPts = -1L
    private var maxPtsGap = 0L
    private var lastProgress = 0L
    private var maxProgressGap = 0L
    private var publishedAt = 0L
    private var validationErrors = 0L
    private var staleUnits = 0L
    private var transitionOverlap = false

    fun snapshot(): Snapshot? {
        requested = true
        return published
    }

    fun validated(packet: AccessUnit) {
        val now = System.nanoTime()
        if (units > 0) {
            maxPtsGap = maxOf(maxPtsGap, packet.ptsUs - lastPts)
            maxProgressGap = maxOf(maxProgressGap, (now - lastProgress).coerceAtLeast(0))
        } else firstPts = packet.ptsUs
        units++
        bytes += packet.bytes.size
        lastPts = packet.ptsUs
        lastProgress = now
    }

    fun completed(admission: Boolean?, intentional: Boolean, stale: Boolean = false) {
        if (admission == true) admitted++
        if (admission == false) rejected++
        if (intentional) disposed++
        if (stale) staleUnits++
        publish()
    }

    fun stale() { staleUnits++; publish() }
    fun failed() { validationErrors++; publish(force = true) }
    fun overlap() { transitionOverlap = true }

    private fun publish(force: Boolean = false) {
        val now = System.nanoTime()
        if (force || requested && (published == null || now - publishedAt >= 1_000_000_000L)) {
            published = Snapshot(epoch, now, units, bytes, admitted, rejected, disposed,
                firstPts, lastPts, maxPtsGap, lastProgress, maxProgressGap,
                validationErrors, staleUnits, transitionOverlap)
            publishedAt = now
            requested = false
        }
    }
}
