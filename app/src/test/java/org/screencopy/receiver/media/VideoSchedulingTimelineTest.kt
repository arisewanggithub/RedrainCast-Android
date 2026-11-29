package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class VideoSchedulingTimelineTest {
    @Test fun firstVideoPtsOwnsTheMonotonicAnchor() {
        val now = AtomicLong(1_000_000_000)
        val video = VideoSchedulingTimeline(now::get)
        video.anchorVideo(2_000_000)
        assertEquals(2_000_000L, video.schedule(2_000_000).positionUs)
        now.addAndGet(100_000_000)
        assertEquals(2_100_000L, video.schedule(2_200_000).positionUs)
        assertEquals(100_000L, video.schedule(2_200_000).delayUs)
    }

    @Test fun schedulingDoesNotObserveOrWaitForAnAudioClock() {
        val now = AtomicLong(0)
        val video = VideoSchedulingTimeline(now::get)
        video.anchorVideo(1_000_000)
        now.addAndGet(20_000_000)
        assertEquals(1_020_000L, video.schedule(1_020_000).positionUs)
        now.addAndGet(30_000_000)
        assertEquals(1_050_000L, video.schedule(1_020_000).positionUs)
        assertEquals(-30_000L, video.schedule(1_020_000).delayUs)
    }

    @Test fun earlierTimestampsAndClockRegressionNeverRewindTheVideoPosition() {
        val now = AtomicLong(0)
        val video = VideoSchedulingTimeline(now::get)
        video.anchorVideo(1_000_000)
        now.addAndGet(50_000_000)
        assertEquals(1_050_000L, video.schedule(1_060_000).positionUs)
        assertEquals(1_050_000L, video.schedule(1_040_000).positionUs)
        now.set(10_000_000)
        assertEquals(1_050_000L, video.schedule(1_060_000).positionUs)
    }

    @Test fun laterAnchorRequestsCannotRebaseAnActiveTimeline() {
        val now = AtomicLong(0)
        val video = VideoSchedulingTimeline(now::get)
        video.anchorVideo(4_000_000)
        now.addAndGet(2_000_000)
        video.anchorVideo(9_000_000)
        assertEquals(4_002_000L, video.schedule(4_100_000).positionUs)
    }
}
