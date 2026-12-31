package org.screencopy.receiver.media

import dev.redrain.cast.diagnostics.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.lang.reflect.InvocationTargetException

class AudioStartupTimingTest {
    @Test fun audioStartsWithoutVideoAndRemainsStartedAfterThreeSeconds() {
        Fixture(advanceOutput = true).use { f ->
            f.write()
            assertEquals(1, f.played)
            f.pump()
            val before = f.clock.currentUs()
            f.advance(4_000, 0)
            f.clock.checkStartup()
            f.pump()
            assertTrue(f.written > 0)
            assertTrue(checkNotNull(f.clock.currentUs()) > checkNotNull(before))
        }
    }

    @Test fun videoCanSubmitOutputBeforeAnyAudioClockExists() {
        Fixture().use { f ->
            val decoder = VideoDecoderForStartup()
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 50),
                f.clock, { code, detail -> fail("$code: $detail") }, decoder).use { video ->
                video.offer(AccessUnit(5_000_000, byteArrayOf(1), true))
                step.invoke(video)
                step.invoke(video)
                assertEquals(listOf(f.now()), decoder.renderTimes)
                assertEquals(1L, video.videoStatistics().scheduled)
            }
            assertNull(f.clock.currentUs())
        }
    }

    private class VideoDecoderForStartup : VideoDecoder {
        override val description = "Startup test decoder"
        private var output: VideoOutput? = null
        val renderTimes = mutableListOf<Long>()
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(1)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            output = VideoOutput(0, ptsUs, 1, 0)
        }
        override fun dequeueOutput() = output.also { output = null }
        override fun releaseOutput(index: Int, renderAtNs: Long?) { renderAtNs?.let(renderTimes::add) }
        override fun close() {}
    }

    @Test fun resamplerFailureDoesNotPlayOrWrite() {
        Fixture(failResample = true).use { f ->
            try {
                f.write()
                fail("resampler should fail")
            } catch (error: InvocationTargetException) {
                assertTrue(error.cause is IllegalStateException)
            }
            assertEquals(0, f.played)
            assertEquals(0, f.written)
        }
    }

    @Test fun cancelledGateClosesNormallyWithoutClaimingPlaybackStarted() {
        Fixture().use { f ->
            f.clock.mappingObserved = { values, _, _ ->
                if (values[0] == CausalEvidence.Mapping.PREPARE.ordinal.toLong()) f.player.halt()
            }
            f.write()
            assertEquals(0, f.played)
        }
    }

    private class Fixture(
        failResample: Boolean = false,
        advanceOutput: Boolean = false,
    ) : AutoCloseable {
        private var wall = 1_000_000_000L
        private var cpu = 1_000_000L
        private var closed = false
        private var playbackAt = 0L
        var played = 0
        var written = 0
        val clock = PlaybackClock({ wall }) { ms -> advance(ms, 0) }.apply { audioExpected = true }
        val player: AudioPlayer

        init {
            player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), clock,
                { code, detail -> fail("$code: $detail") }, {
                    object : AudioOutput {
                        override val underrunCount = 0
                        override fun play() { advance(3, 1); playbackAt = wall; played++ }
                        override fun pause() {}
                        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                            written += count
                            return count
                        }
                        override fun timing(): AudioOutputTiming {
                            advance(2, 1)
                            val frames = if (advanceOutput && played > 0)
                                minOf(written.toLong() / 2, (wall - playbackAt) * 48000 / 1_000_000_000) else 0
                            return AudioOutputTiming(48000, 5760, written.toLong() / 2,
                                frames, frames, null, AudioClockSource.HEAD_UNAVAILABLE)
                        }
                        override fun setSpeed(speed: Float) {}
                        override fun close() {}
                    }
                }, resamplerFactory = { _, channels ->
                    object : PcmResampler by IdentityPcmResampler(channels) {
                        override fun convert(samples: ShortArray, offsetFrames: Int, frames: Int): ShortArray {
                            advance(40, 4)
                            check(!failResample) { "injected resampler failure" }
                            return samples.copyOfRange(offsetFrames * channels, (offsetFrames + frames) * channels)
                        }
                    }
                }).apply { diagnosticSession = 9890; diagnosticGeneration = 2 }
        }

        fun advance(wallMs: Long, cpuMs: Long) { wall += wallMs * 1_000_000; cpu += cpuMs * 1_000_000 }
        fun now() = wall
        fun write() {
            AudioPlayer::class.java.getDeclaredMethod("write", ShortArray::class.java,
                Long::class.javaPrimitiveType, Int::class.javaObjectType).apply { isAccessible = true }
                .invoke(player, ShortArray(1920), 1_000_000L, null)
        }
        fun pump() {
            AudioPlayer::class.java.getDeclaredMethod("pumpOutput", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(player, false)
        }
        fun closePlayer() {
            if (!closed) {
                closed = true
                player.close()
            }
        }
        override fun close() = closePlayer()
    }
}
