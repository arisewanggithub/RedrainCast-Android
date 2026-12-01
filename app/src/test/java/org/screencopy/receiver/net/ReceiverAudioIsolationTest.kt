package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverAudioIsolationTest {
    private class Output : AudioOutput {
        override val underrunCount = 0
        override fun play() {}
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int) = count
        override fun timing() = AudioOutputTiming(48000, 5760, 0, 0, 0, null,
            AudioClockSource.HEAD_UNAVAILABLE)
        override fun setSpeed(speed: Float) {}
        override fun close() {}
    }

    @Test fun pcmDoesNotOfferCompressedDecodeDrop() {
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { code, detail -> fail("$code: $detail") }, { Output() }).apply { diagnosticGeneration = 1 }
        val timer = ScheduledThreadPoolExecutor(1)
        try {
            val controller = ReceiverAudioIsolation(9, { true }, { player }, { worker, _ -> worker === player },
                { 1 }, { true }, { true }, { _, _, _ -> true }, { _, _ -> false }, timer)
            val result = controller.setMode(command(1, "DECODE_DROP"))
            assertEquals("unsupported", result.getString("status"))
            assertTrue(result.getString("detail").contains("PCM"))
            assertFalse(player.isolationActive())
        } finally {
            timer.shutdownNow()
            player.close()
        }
    }

    @Test fun predecodeStatusReportsMeasuredQueueDropsButNotDecoderOrLiveOfferCounts() {
        for (cut in listOf("RECEIVE_DROP", "QUEUE_DROP")) {
            val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
                { code, detail -> fail("$code: $detail") }, { Output() }).apply { diagnosticGeneration = 1 }
            val timer = ScheduledThreadPoolExecutor(1)
            try {
                val controller = ReceiverAudioIsolation(9, { true }, { player }, { worker, _ -> worker === player },
                    { 1 }, { true }, { true }, { _, _, _ -> true }, { _, _ -> false }, timer)
                AudioPlayer::class.java.getDeclaredField("firstPtsUs").apply { isAccessible = true }.set(player, 1L)
                assertNull(player.tryOffer(AccessUnit(10, ByteArray(4))))
                assertEquals("accepted", controller.setMode(command(1, cut)).getString("status"))
                AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
                val ingress = checkNotNull(player.isolationIngress)
                val packet = AccessUnit(20, ByteArray(4))
                ingress.validated(packet)
                ingress.completed(admission = true, intentional = false)
                var status = controller.status()
                assertEquals(1L, status.getLong("queueDequeuedUnits"))
                assertEquals(4L, status.getLong("queueDequeuedBytes"))
                assertEquals(1L, status.getLong("queueIntentionalDisposals"))
                assertTrue(status.isNull("decodedBuffers"))
                assertTrue(status.isNull("decodedDiscardAttempts"))
                assertTrue(status.isNull("aacOutputBuffers"))
                assertTrue(status.isNull("pendingQueueOffers"))
                ingress.validated(packet)
                status = controller.status()
                assertEquals(1L, status.getLong("queueAdmissions"))
                assertTrue(status.isNull("pendingQueueOffers"))
            } finally {
                timer.shutdownNow()
                player.close()
            }
        }
    }

    @Test fun decodeDropDoesNotReportUnmeasuredDequeuesOrInapplicableAacCounters() {
        val player = testAudioPlayer(AudioFormat("opus", 48000, 2, byteArrayOf()), PlaybackClock(),
            { code, detail -> fail("$code: $detail") }, { Output() },
            opusFactory = { object : OpusPacketDecoder {
                override fun decode(packet: ByteArray) = ShortArray(1920)
                override fun close() {}
            } }).apply { diagnosticGeneration = 1 }
        val timer = ScheduledThreadPoolExecutor(1)
        try {
            val controller = ReceiverAudioIsolation(9, { true }, { player }, { worker, _ -> worker === player },
                { 1 }, { true }, { true }, { _, _, _ -> true }, { _, _ -> false }, timer)
            AudioPlayer::class.java.getDeclaredField("firstPtsUs").apply { isAccessible = true }.set(player, 1L)
            assertEquals("accepted", controller.setMode(command(1, "DECODE_DROP")).getString("status"))
            assertNull(player.tryOffer(AccessUnit(1_000_000, byteArrayOf(1))))
            AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            val status = controller.status()
            assertEquals(1L, status.getLong("decodedBuffers"))
            assertEquals(3840L, status.getLong("decodedPcmBytes"))
            assertEquals(1L, status.getLong("decodedDiscardAttempts"))
            assertEquals(0L, status.getLong("queueIntentionalDisposals"))
            for (field in listOf("queueDequeuedUnits", "queueDequeuedBytes", "firstDequeuedSourcePtsUs",
                "lastDequeuedSourcePtsUs", "lastDequeueLocalProgressAtNs", "maxDequeueLocalProgressGapNs",
                "aacOutputBuffers", "aacReleaseAttempts", "pendingQueueOffers")) {
                assertTrue("$field should be unknown", status.isNull(field))
            }
        } finally {
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10000) fun lateWorkerRetirementStillRecoversAfterNormalTimeout() {
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { code, detail -> fail("$code: $detail") }, { Output() }).apply { diagnosticGeneration = 1 }
        val timer = ScheduledThreadPoolExecutor(1)
        val proof = AtomicBoolean()
        val requested = CountDownLatch(1)
        val observed = CountDownLatch(1)
        val controller = ReceiverAudioIsolation(9, { true }, { player }, { worker, _ -> worker === player },
            { 1 }, { true }, { true }, { worker, generation, epoch ->
                assertSame(player, worker)
                assertTrue(worker.workerRetirementComplete)
                assertEquals(1L, generation)
                assertEquals(1L, epoch)
                requested.countDown()
                true
            }, { _, _ ->
                if (proof.get()) { observed.countDown(); true } else false
            }, timer)
        try {
            AudioPlayer::class.java.getDeclaredField("firstPtsUs").apply { isAccessible = true }.set(player, 1L)
            assertEquals("accepted", controller.setMode(command(1, "QUEUE_DROP")).getString("status"))
            AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            assertEquals("QUEUE_DROP", controller.status().getString("effectiveMode"))
            controller.restore(99)
            assertEquals("QUEUE_DROP", controller.status().getString("effectiveMode"))
            val deadline = controller.status().getString("leaseDeadlineNs").toLong()
            assertEquals(deadline, controller.setMode(command(1, "QUEUE_DROP"))
                .getJSONObject("metrics").getString("leaseDeadlineNs").toLong())
            ReceiverAudioIsolation::class.java.getDeclaredMethod("leaseExpired", Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType).apply { isAccessible = true }.invoke(controller, 1L, deadline)
            assertTrue(controller.status().getBoolean("pending"))
            ReceiverAudioIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 3L)
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertFalse(controller.status().getBoolean("pending"))
            player.start()
            assertTrue(requested.await(3, TimeUnit.SECONDS))
            assertEquals("UNKNOWN", controller.status().getString("effectiveMode"))
            proof.set(true)
            assertTrue(observed.await(3, TimeUnit.SECONDS))
            timer.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals("NORMAL", controller.status().getString("effectiveMode"))
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertTrue(controller.status().getBoolean("normalRecoveryConfirmed"))
        } finally {
            timer.shutdownNow()
            player.close()
        }
    }

    private fun command(sequence: Long, cut: String) = JSONObject().put("session", "9")
        .put("sequence", sequence.toString()).put("track", 2).put("cut", cut)
}
