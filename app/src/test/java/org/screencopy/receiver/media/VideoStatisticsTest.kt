package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class VideoStatisticsTest {
    @Test fun rejectedAdmissionDoesNotPublishMetadataOrCountLateUntilSuccessfulRetry() {
        var now = 1_000_000_000L
        val pts = 1_000_000L
        val decoder = Decoder()
        val demand = java.util.concurrent.atomic.AtomicLong(1)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 60),
            PlaybackClock({ now }), { code, detail -> fail("$code $detail") }, decoder).apply {
            useStatisticsDemand(demand)
            audioLedPresentation = AudioLedPresentation().also { it.install(1, this) }
        }
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        val late = VideoPlayer::class.java.getDeclaredField("lateRendered").apply { isAccessible = true }
        try {
            player.offer(AccessUnit(pts, byteArrayOf(1), true))
            step.invoke(player)
            now += 300_000_000L
            player.presentationOwnerCurrent = { false }
            step.invoke(player)
            assertEquals(0L, player.videoStatistics().scheduled)
            assertEquals(0L, late.getLong(player))
            decoder.rendered(pts, now)
            assertNull("A callback must not match rejected pending metadata", player.videoPathStatistics().presentation)

            // Drop the synthetic callback's duplicate-PTS marker before exercising a real retry.
            demand.set(3)
            player.presentationOwnerCurrent = { true }
            decoder.onRelease = { decoder.rendered(pts, now) }
            step.invoke(player)
            assertEquals(1L, player.videoStatistics().scheduled)
            assertEquals(1L, late.getLong(player))
            assertEquals(VideoPresentationOutput.Sdr, player.videoPathStatistics().presentation!!.output)
        } finally { player.close() }
    }

    @Test fun hiddenCallbacksKeepPlaybackProofButDoNotUpdatePanelAndReopenDoesNotReusePath() {
        val decoder = Decoder()
        val demand = java.util.concurrent.atomic.AtomicLong(1)
        var playbackCallbacks = 0
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 60),
            PlaybackClock(), { code, detail -> fail("$code $detail") }, decoder)
            .apply { useStatisticsDemand(demand); onRendered = { playbackCallbacks++ } }
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            assertTrue(decoder.demand())
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            step.invoke(player)
            step.invoke(player)
            decoder.rendered(1_000_000, 2_000_000_000)
            assertNotNull(player.videoPathStatistics().presentation)
            demand.set(2)
            assertFalse(decoder.demand())
            decoder.rendered(1_020_000, 2_020_000_000)
            assertEquals(2, playbackCallbacks)
            assertEquals(1L, player.videoStatistics().rendered)
            demand.set(3)
            assertTrue(decoder.demand())
            assertNull(player.videoStatistics().renderedPtsUs)
            assertEquals(VideoPathStatistics(null, null), player.videoPathStatistics())
            decoder.rendered(1_020_000, 2_040_000_000)
            assertEquals(3, playbackCallbacks)
            assertEquals(2L, player.videoStatistics().rendered)
            assertNull(player.videoPathStatistics().presentation)
        } finally { player.close() }
    }

    @Test fun scheduledReleaseIsNotAnActualPresentationAndRetiredCallbacksDoNotCount() {
        val decoder = Decoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 60),
            PlaybackClock(), { code, detail -> fail("$code $detail") }, decoder).apply { statisticsEnabled = true }
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            step.invoke(player)
            step.invoke(player)
            val scheduled = player.videoStatistics()
            assertEquals(1L, scheduled.decoded)
            assertEquals(1L, scheduled.scheduled)
            assertEquals(0L, scheduled.rendered)
            assertNull(scheduled.renderedPtsUs)
            assertNull(player.videoPathStatistics().presentation)
            decoder.rendered(1_000_000, 2_000_000_000)
            assertEquals(1L, player.videoStatistics().rendered)
            assertEquals(1_000_000L, player.videoStatistics().renderedPtsUs)
            assertEquals(2_000_000_000L, player.videoStatistics().renderedAtNs)
            assertEquals(VideoPresentationOutput.Sdr, player.videoPathStatistics().presentation!!.output)
        } finally { player.close() }
        decoder.rendered(1_020_000, 2_020_000_000)
        assertEquals(1L, player.videoStatistics().rendered)
        assertEquals(2_000_000_000L, player.videoStatistics().renderedAtNs)
        assertEquals(VideoPathStatistics(null, null), player.videoPathStatistics())
    }

    private class Decoder : VideoDecoder {
        override val description = "statistics fixture"
        override val supportsRenderedStatistics = true
        var rendered: (Long, Long) -> Unit = { _, _ -> }
        var onRelease: () -> Unit = {}
        var demand: () -> Boolean = { false }
        private var output: VideoOutput? = null
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { rendered = listener }
        override fun statisticsDemand(enabled: () -> Boolean) { demand = enabled }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(16)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            output = VideoOutput(0, ptsUs, size, 0, VideoPathStatistics(
                DecodedVideoStatistics(VideoStreamFormat.Sdr, VideoTransfer.Bt709, "Main", 8),
                VideoPresentationStatistics(VideoPresentationOutput.Sdr)))
        }
        override fun dequeueOutput(): VideoOutput? = output.also { output = null }
        override fun releaseOutput(index: Int, renderAtNs: Long?) { if (renderAtNs != null) onRelease() }
        override fun close() {}
    }
}
