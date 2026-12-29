package org.screencopy.receiver.media

/** Video uses its own source-PTS anchor and monotonic clock, independent of audio output. */
internal class VideoSchedulingTimeline(private val nanoTime: () -> Long = System::nanoTime) {
    private var basePtsUs: Long? = null
    private var baseNs = 0L
    private var lastPositionUs: Long? = null

    @Synchronized fun anchorVideo(ptsUs: Long) {
        require(ptsUs >= 0)
        if (basePtsUs == null) {
            basePtsUs = ptsUs
            baseNs = nanoTime()
        }
    }

    @Synchronized fun schedule(ptsUs: Long): VideoSchedulingClock {
        require(ptsUs >= 0)
        val now = nanoTime()
        val raw = basePtsUs?.let { it + (now - baseNs) / 1000 }
        val position = raw?.let { maxOf(it, lastPositionUs ?: it) }
        if (position != null) lastPositionUs = position
        return VideoSchedulingClock(position?.let { ptsUs - it }, now, 0L, position, baseNs.takeIf { position != null })
    }

    fun revision(): Long = 0L
}
