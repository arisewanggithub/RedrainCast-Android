package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AudioIsolationTest {
    private class Output : AudioOutput {
        var frames = 0L
        val closed = CountDownLatch(1)
        override val underrunCount = 0
        override fun play() {}
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            frames += count / 2
            return count
        }
        override fun timing() = AudioOutputTiming(48000, 5760, frames, frames, frames,
            null, AudioClockSource.HEAD_UNAVAILABLE)
        override fun setSpeed(speed: Float) {}
        override fun close() { closed.countDown() }
    }

    @Test fun queueDropUsesRealQueueAndWorkerRetiresOnNormal() {
        val output = Output()
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { code, detail -> fail("$code: $detail") }, { output })
        val applied = CountDownLatch(1)
        try {
            AudioPlayer::class.java.getDeclaredField("firstPtsUs").apply { isAccessible = true }.set(player, 1L)
            assertNull(player.tryOffer(AccessUnit(10, ByteArray(4))))
            assertTrue(player.requestIsolationMode(AudioPlayer.IsolationMode.QUEUE_DROP, { true }, 1, {
                assertTrue(it); applied.countDown()
            }))
            AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            assertTrue(applied.await(1, TimeUnit.SECONDS))
            val snapshot = checkNotNull(player.isolationSnapshot())
            assertEquals(1L, snapshot.dequeued)
            assertEquals(4L, snapshot.dequeuedBytes)
            assertEquals(1, snapshot.boundaryQueue)
            assertFalse(player.supportsCompressedIsolation())
            repeat(256) { index -> assertNull(player.tryOffer(AccessUnit(20L + index, ByteArray(4)))) }
            assertEquals(QueueLimit.PACKETS, checkNotNull(player.tryOffer(AccessUnit(300, ByteArray(4)))).limit)
            assertTrue(player.requestIsolationMode(AudioPlayer.IsolationMode.NORMAL, { true }, 2, { assertTrue(it) }))
            player.start()
            assertTrue(output.closed.await(3, TimeUnit.SECONDS))
        } finally {
            player.close()
        }
        assertTrue(player.workerRetirementComplete)
    }

    @Test fun opusDecodeDropInvokesRealDecoderAndDiscardsDecodedPcm() {
        val output = Output()
        val decodes = AtomicInteger()
        val player = testAudioPlayer(AudioFormat("opus", 48000, 2, byteArrayOf()), PlaybackClock(),
            { code, detail -> fail("$code: $detail") }, { output },
            opusFactory = { object : OpusPacketDecoder {
                override fun decode(packet: ByteArray): ShortArray {
                    decodes.incrementAndGet()
                    return ShortArray(1920)
                }
                override fun close() {}
            } })
        try {
            AudioPlayer::class.java.getDeclaredField("firstPtsUs").apply { isAccessible = true }.set(player, 1L)
            assertTrue(player.requestIsolationMode(AudioPlayer.IsolationMode.DECODE_DROP, { true }, 1, { assertTrue(it) }))
            assertNull(player.tryOffer(AccessUnit(1_000_000, byteArrayOf(1))))
            AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            val snapshot = checkNotNull(player.isolationSnapshot())
            assertEquals(1, decodes.get())
            assertEquals(1L, snapshot.decoded)
            assertEquals(3840L, snapshot.decodedBytes)
            assertEquals(0L, player.sourceSubmittedFrames)
        } finally {
            player.close()
        }
    }
}
