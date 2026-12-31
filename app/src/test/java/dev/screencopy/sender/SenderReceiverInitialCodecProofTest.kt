package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.*
import org.screencopy.receiver.net.ReceiverV4Lanes
import org.screencopy.receiver.net.ReceiverV4OutputProof
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.AudioRecoveryCommit
import org.screencopy.receiver.protocol.Configuration
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Request
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class SenderReceiverInitialCodecProofTest {
    @Test(timeout = 15000) fun initialOpusPreservesPreSkipAndCompletesAfterOutputWrite() = initialProof()
    @Test(timeout = 25000) fun initialOpusProofReachesLiveSenderOverLoopback() = loopback()

    @Test fun initialCompressedProofRacingWriteWaitsForWriteCompletion() {
        for (codec in listOf("opus")) {
            val now = AtomicLong(1_000_000_000)
            val budget = MediaBudget(true, now::get, 1)
            val sender = StreamRecoverySenderV4(61, budget, now::get,
                withVideo = false, withAudio = true, retireLane = { _, _, reason -> fail(reason) })
            sender.attached(2, 1)
            sender.config(2, 1, CodecConfig.audio(codec, header()))
            val config = checkNotNull(budget.takeV4(2, 1))
            assertTrue(budget.endWriteV4(2, 1, config))
            val pts = listOf(920_000L, 940_000L, 960_000L, 980_000L, 1_000_000L)
            val bytes = byteArrayOf(0xf8.toByte())
            pts.forEachIndexed { index, timestamp ->
                sender.packet(Wire.Message(Wire.AUDIO_PACKET, 0, 61, 2, 1, timestamp, bytes,
                    encoderStart = index == 0))
            }
            val nonce = "b".repeat(32)
            assertTrue(sender.ready(2, 1, 1, nonce))
            writeCommit(sender, budget, 61)
            val first = checkNotNull(budget.takeV4(2, 1))
            assertTrue(budget.beginWriteV4(2, 1, first))
            val proof = first.pts
            assertTrue(sender.completed(2, 1, 1, proof, nonce))
            assertFalse(sender.isActive(2))
            assertThrows(java.io.IOException::class.java) { sender.completed(2, 1, 1, proof + 1, nonce) }
            WireV4.write(ByteArrayOutputStream(),
                Message(Type.AUDIO_PACKET, 61, 2, 1, first.pts, first.flags, first.payload))
            assertTrue(budget.markForwardedV4(2, 1, first))
            assertTrue(sender.written(2, 1, first))
            assertTrue(sender.isActive(2))
            assertTrue(budget.endWriteV4(2, 1, first))
        }
    }

    private fun writeCommit(sender: StreamRecoverySenderV4, budget: MediaBudget, session: Long): Message {
        val commit = checkNotNull(budget.pollLane(0, 0))
        assertEquals(Wire.AUDIO_RECOVERY_COMMIT, commit.type)
        assertNull(budget.takeV4(2, commit.json().getInt("incarnation")))
        budget.beginWrite(commit)
        val message = Message(Type.AUDIO_RECOVERY_COMMIT, session, 2, commit.generation.toLong(),
            commit.pts, commit.flags, commit.payload)
        WireV4.write(ByteArrayOutputStream(), message)
        assertTrue(sender.audioCommitWritten(commit))
        budget.endWrite(commit)
        return message
    }

    private fun initialProof() {
        val now = AtomicLong(1_000_000_000)
        val session = 61L
        val budget = MediaBudget(true, now::get, 1)
        val retired = ConcurrentLinkedQueue<String>()
        val sender = StreamRecoverySenderV4(session, budget, now::get,
            withVideo = false, withAudio = true, retireLane = { _, _, reason -> retired.add(reason) })
        sender.attached(2, 1)
        sender.config(2, 1, CodecConfig.audio("opus", header()))
        val wireConfig = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.endWriteV4(2, 1, wireConfig))
        assertFalse(wireConfig.json().has("recoveryPtsUs"))

        val pts = listOf(920_000L, 940_000L, 960_000L, 980_000L, 1_000_000L)
        val packet = byteArrayOf(0xf8.toByte())
        pts.forEachIndexed { index, timestamp ->
            sender.packet(Wire.Message(Wire.AUDIO_PACKET, 0, session, 2, 1, timestamp, packet,
                encoderStart = index == 0))
        }

        val receiver = ReceiverV4Lanes(session, "a".repeat(64), setOf(2))
        val lease = receiver.claim(Message.json(Type.HELLO, Wire.obj("role" to "media", "channel" to "audio",
            "token" to "a".repeat(64), "incarnation" to 1), session)).lease
        assertTrue(receiver.acknowledged(lease))
        assertTrue(receiver.configure(lease, Message.json(Type.STREAM_CONFIG, wireConfig.json(), session, 2, 1)))
        val format = Configuration.audio(wireConfig.json(), Request("h264", "opus", 60, "test"))
        assertEquals(312, format.preSkip)
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val proof = CountDownLatch(1)
        val frames = AtomicLong()
        val firstSample = AtomicInteger(Int.MIN_VALUE)
        val output = object : AudioOutput {
            override val underrunCount = 0
            override val playbackActive = true
            override fun play() {}
            override fun pause() {}
            override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                if (count > 0) firstSample.compareAndSet(Int.MIN_VALUE, samples[offset].toInt())
                writeEntered.countDown()
                check(releaseWrite.await(3, TimeUnit.SECONDS))
                frames.addAndGet(count / 2L)
                return count
            }
            override fun timing(): AudioOutputTiming {
                val value = frames.get()
                return AudioOutputTiming(48000, 5760, value, value, value, 0, AudioClockSource.HEAD_UNAVAILABLE)
            }
            override fun setSpeed(speed: Float) {}
            override fun close() {}
        }
        val player = testAudioPlayer(format, PlaybackClock().apply {
            audioExpected = true; audioOwnsPlayback = true
        }, { code, detail -> throw AssertionError("$code: $detail") }, { output },
            opusFactory = { object : OpusPacketDecoder {
                override fun decode(packet: ByteArray) = ShortArray(1920) { (it / 2).toShort() }
                override fun close() {}
            } })
        val proofPts = AtomicLong(-1)
        val failure = AtomicReference<Throwable>()
        try {
            assertTrue(receiver.install(lease, 1, player))
            player.armDeferredCommit(10_000)
            val ready = checkNotNull(receiver.ready(lease, 1, player))
            val nonce = AudioRecoveryCommit.requireReady(ready.json())
            WireV4.write(ByteArrayOutputStream(), ready)
            assertTrue(receiver.readyWritten(ready))
            assertTrue(sender.ready(2, 1, 1, nonce))
            val commitMessage = writeCommit(sender, budget, session)
            val commit = AudioRecoveryCommit.parse(commitMessage)
            checkNotNull(receiver.validateCommit(lease, commitMessage, player) {
                assertTrue(player.applyAudioCommit(commit))
            }).join()
            assertThrows(java.io.IOException::class.java) {
                sender.completed(2, 1, 1, pts.first(), nonce)
            }
            val submitted = mutableListOf<Wire.Message>()
            while (true) {
                val next = budget.takeV4(2, 1) ?: break
                assertTrue(budget.beginWriteV4(2, 1, next))
                WireV4.write(ByteArrayOutputStream(),
                    Message(Type.AUDIO_PACKET, session, 2, 1, next.pts, next.flags, next.payload))
                assertTrue(budget.markForwardedV4(2, 1, next))
                assertTrue(sender.written(2, 1, next))
                assertTrue(budget.endWriteV4(2, 1, next))
                submitted.add(next)
            }
            assertEquals(pts, submitted.map { it.pts })
            assertThrows(java.io.IOException::class.java) {
                sender.completed(2, 1, 1, pts.first() - 1, nonce)
            }
            ReceiverV4OutputProof(receiver, lease, 1, player, { message, current ->
                if (current()) {
                    try {
                        val value = message.json().getLong("audioPtsUs")
                        proofPts.set(value)
                        assertEquals(nonce, message.json().getString("readyNonce"))
                        assertTrue(sender.completed(2, 1, 1, value, nonce))
                    } catch (error: Throwable) {
                        failure.set(error)
                    } finally { proof.countDown() }
                }
                true
            }, { failure.set(AssertionError("proof publication failed")); proof.countDown() }).attachAudio(player)
            player.start()
            submitted.forEach {
                assertTrue(receiver.accepts(lease,
                    Message(Type.AUDIO_PACKET, session, 2, 1, it.pts, it.flags, it.payload), player))
                player.offer(AccessUnit(it.pts, it.payload))
            }
            assertTrue(writeEntered.await(3, TimeUnit.SECONDS))
            assertFalse(sender.isActive(2))
            assertEquals(1L, proof.count)
            assertEquals(312, firstSample.get())
            releaseWrite.countDown()
            assertTrue(proof.await(3, TimeUnit.SECONDS))
            assertNull(failure.get()?.toString(), failure.get())
            assertEquals(pts.first(), proofPts.get())
            assertTrue(sender.isActive(2))
            assertTrue(retired.toString(), retired.isEmpty())
            assertTrue(sender.retired(2, 1))
            now.set(2_000_000_000)
            sender.attached(2, 2)
            val retryConfig = checkNotNull(budget.takeV4(2, 2))
            assertFalse(retryConfig.json().has("recoveryPtsUs"))
            assertTrue(budget.endWriteV4(2, 2, retryConfig))
            val retryPts = listOf(2_000_000L, 2_020_000L, 2_040_000L, 2_060_000L, 2_080_000L)
            retryPts.forEach { sender.packet(Wire.Message(Wire.AUDIO_PACKET, 0, session, 2, 1, it, packet,
                encoderStart = false)) }
            val retryNonce = "c".repeat(32)
            assertTrue(sender.ready(2, 2, 1, retryNonce))
            val retryCommit = AudioRecoveryCommit.parse(
                writeCommit(sender, budget, session))
            assertEquals(AudioRecoveryCommit.Bootstrap.MIDSTREAM, retryCommit.bootstrap)
            while (true) {
                val next = budget.takeV4(2, 2) ?: break
                assertTrue(budget.beginWriteV4(2, 2, next))
                WireV4.write(ByteArrayOutputStream(),
                    Message(Type.AUDIO_PACKET, session, 2, 1, next.pts, next.flags, next.payload))
                assertTrue(budget.markForwardedV4(2, 2, next))
                assertTrue(sender.written(2, 2, next))
                assertTrue(budget.endWriteV4(2, 2, next))
            }
            assertFalse(sender.completed(2, 1, 1, proofPts.get(), nonce))
            assertThrows(java.io.IOException::class.java) {
                sender.completed(2, 2, 1, retryCommit.recoveryPtsUs, nonce)
            }
            assertThrows(java.io.IOException::class.java) {
                sender.completed(2, 2, 1, retryCommit.recoveryPtsUs + 1, retryNonce)
            }
            assertTrue(sender.completed(2, 2, 1, retryCommit.recoveryPtsUs, retryNonce))
            assertTrue(sender.isActive(2))
        } finally {
            releaseWrite.countDown()
            player.close()
        }
    }

    private fun loopback() {
        val sourceQueued = CountDownLatch(1)
        val streaming = CountDownLatch(1)
        val proofWritten = CountDownLatch(1)
        val retired = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val base = AtomicLong()
        val proofPts = AtomicLong(-1)
        val statuses = ConcurrentLinkedQueue<String>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        val backend = Mockito.mock(ProjectionCapture::class.java)
        val unusedSink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(backend)
            .validate(Mockito.any(Settings::class.java) ?: Settings())
        Mockito.doAnswer {
            try {
                val session = it.getArgument<Long>(1)
                val sink = it.getArgument<ScrcpyAdapter.Sink>(2)
                sink.config(2, 1, CodecConfig.audio("opus", header()))
                val start = System.nanoTime() / 1000 + 1_000_000
                base.set(start)
                val duration = 20_000L
                val bytes = byteArrayOf(0xf8.toByte())
                repeat(6) { index ->
                    sink.packet(Wire.Message(Wire.AUDIO_PACKET, 0, session, 2, 1, start + index * duration, bytes,
                        encoderStart = index == 0))
                }
            } finally { sourceQueued.countDown() }
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> if (track == 2 && incarnation == 1) retired.countDown() },
            onDiscoveryDiagnostic = { diagnostics.add(it) }, controlObservedForTests = { message, boundary ->
                if (boundary == "WRITTEN" && message.type == Type.STATUS &&
                    message.json().optString("state") == "stream-recovery-complete" &&
                    message.json().optInt("track") == 2) {
                    proofPts.set(message.json().getLong("audioPtsUs"))
                    proofWritten.countDown()
                }
            }, audioFactory = { format, clock, failed ->
                try {
                    check(sourceQueued.await(5, TimeUnit.SECONDS))
                    assertEquals(312, format.preSkip)
                    testAudioPlayer(format, clock, failed, { ImmediateOutput() },
                        opusFactory = { object : OpusPacketDecoder {
                            override fun decode(packet: ByteArray) = ShortArray(1920) { (it / 2).toShort() }
                            override fun close() {}
                        } })
                } catch (error: Throwable) {
                    diagnostics.add("audio factory: $error ${error.stackTrace.joinToString(" <- ")}")
                    throw error
                }
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply {
                video = false
            }, ReceiverTarget("127.0.0.1", receiver.listeningPort),
                status = { statuses.add(it); if (it == "Streaming") streaming.countDown() },
                finished = { finished.countDown() }, diagnostic = { diagnostics.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend })
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val thread = Thread(sender, "initial-opus-loopback-test").apply { start() }
            try {
                val active = streaming.await(8, TimeUnit.SECONDS)
                assertTrue("statuses=$statuses diagnostics=$diagnostics", active)
                assertTrue(proofWritten.await(3, TimeUnit.SECONDS))
                assertEquals(base.get(), proofPts.get())
                sender.stop()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertTrue("native audio attempt did not retire", retired.await(5, TimeUnit.SECONDS))
                assertFalse(statuses.toString(), statuses.any { it.startsWith("Error:") })
            } finally {
                sourceQueued.countDown()
                sender.stop()
                thread.join(5000)
            }
            assertFalse(thread.isAlive)
        }
    }

    private class ImmediateOutput : AudioOutput {
        private val frames = AtomicLong()
        override val underrunCount = 0
        override val playbackActive = true
        override fun play() {}
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            frames.addAndGet(count / 2L)
            return count
        }
        override fun timing(): AudioOutputTiming {
            val value = frames.get()
            return AudioOutputTiming(48000, 5760, value, value, value, 0,
                AudioClockSource.TIMESTAMP, qualifiedTimestampFrames = value)
        }
        override fun setSpeed(speed: Float) {}
        override fun close() {}
    }

    private fun header() = byteArrayOf(
        79, 112, 117, 115, 72, 101, 97, 100, 1, 2, 0x38, 0x01, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0
    )

}
