package org.screencopy.receiver.media

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.screencopy.receiver.net.ReceiverV4Lanes
import org.screencopy.receiver.net.ReceiverV4OutputProof
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ReceiverV4NativeProofTest {
    @Test fun windowsAv1AndHdrKeepNativeProofOnStartupAndReplacementAndOrdinaryAudioAuthority() {
        val sequence = "0a0e00000024c6abdf3efe2404040410".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val formats = listOf(
            VideoFormat("video/av01", 854, 480, listOf(sequence), 60, windowsAv1Sdr = true),
            VideoFormat("video/hevc", 3840, 2160,
                listOf(org.screencopy.receiver.protocol.HdrVideoTest.configuration()), 60,
                videoColor = org.screencopy.receiver.protocol.HdrVideoColor())
        )
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        for (format in formats) {
            val codec = if (format.windowsAv1Sdr) "av1" else "h265"
            val token = "f".repeat(64)
            val now = AtomicLong(2_000_000_000)
            val presentation = AudioLedPresentation(estimated = true, windowsEstimated = true)
            val lanes = ReceiverV4Lanes(36, token, setOf(1), { 1000 }, presentation)
            val audio = Any()
            presentation.install(2, audio)
            for (incarnation in 1..2) {
                val lease = lanes.claim(Message.json(Type.HELLO, JSONObject().put("role", "media")
                    .put("channel", "video").put("token", token).put("incarnation", incarnation), 36)).lease
                assertTrue(lanes.acknowledged(lease))
                assertTrue(lanes.configure(lease, Message.json(Type.STREAM_CONFIG, JSONObject()
                    .put("incarnation", incarnation).put("codec", codec).put("csd", JSONArray()), 36, 1, 1)))
                val decoder = Decoder()
                val player = VideoPlayer(format, PlaybackClock(now::get), { code, detail -> fail("$code $detail") }, decoder)
                val published = mutableListOf<Message>()
                val proof = ReceiverV4OutputProof(lanes, lease, 1, player, { message, current ->
                    if (current()) published.add(message)
                    true
                }, { fail("Unexpected proof publication failure") })
                try {
                    assertTrue(lanes.install(lease, 1, player))
                    assertNotNull(lanes.ready(lease, 1, player))
                    player.audioLedPresentation = presentation
                    proof.attachVideo(player)
                    val keyPts = 1_000_000L + incarnation * 100_000
                    assertTrue(proof.acceptedVideoKey(keyPts))
                    fun packet(pts: Long, key: Boolean) = AccessUnit(pts,
                        if (format.windowsAv1Sdr) byteArrayOf(0x32, 2, if (key) 0x10 else 0x30, 0)
                        else byteArrayOf(0, 0, 0, 1, if (key) 0x26 else 2, 1, 0x80.toByte()), key)
                    player.offer(packet(keyPts, true))
                    step.invoke(player)
                    step.invoke(player)
                    assertEquals(listOf("stream-recovery-key"), published.map { it.json().getString("state") })
                    assertEquals(listOf(keyPts), decoder.renderSubmitted)
                    decoder.rendered(keyPts, now.get())
                    assertEquals(listOf("stream-recovery-key", "stream-recovery-complete"),
                        published.map { it.json().getString("state") })
                    player.offer(packet(keyPts + 20_000, false))
                    step.invoke(player)
                    step.invoke(player)
                    assertEquals(listOf(keyPts), decoder.renderSubmitted)
                    assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, player.manualAudioHold)
                    val anchorAtNs = now.addAndGet(40_000_000)
                    presentation.publish(audio, PlayedSourcePoint(keyPts + 20_000, anchorAtNs))
                    step.invoke(player)
                    assertEquals(listOf(keyPts), decoder.renderSubmitted)
                    presentation.publish(audio, PlayedSourcePoint(keyPts + 60_000, now.addAndGet(40_000_000)))
                    now.addAndGet(40_000_000)
                    step.invoke(player)
                    assertEquals(listOf(keyPts, keyPts + 20_000), decoder.renderSubmitted)
                    presentation.invalidate(audio)
                    player.offer(packet(keyPts + 40_000, false))
                    step.invoke(player)
                    step.invoke(player)
                    assertEquals(2, decoder.renderSubmitted.size)
                    assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, player.manualAudioHold)
                } finally { player.close() }
            }
        }
    }

    @Test fun longStartupPacketDiscardStillAllowsNativePresentedSourceProof() {
        val session = 35L
        val token = "e".repeat(64)
        val lanes = ReceiverV4Lanes(session, token, setOf(2))
        fun hello(incarnation: Int) = Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", "audio").put("token", token).put("incarnation", incarnation), session)
        val lease = lanes.claim(hello(1)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, Message.json(Type.STREAM_CONFIG, JSONObject()
            .put("incarnation", 1).put("codec", "raw").put("csd", JSONArray()), session, 2, 1)))
        var submitted = 0L
        var presented = 0L
        var qualified = false
        val output = object : AudioOutput {
            override val underrunCount = 0
            override val playbackActive = true
            override fun play() {}
            override fun pause() {}
            override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                submitted += count / 2
                return count
            }
            override fun timing() = AudioOutputTiming(48000, 5760, submitted, presented, presented,
                if (qualified) 0 else null, if (qualified) AudioClockSource.TIMESTAMP else AudioClockSource.HEAD_STALE,
                qualifiedTimestampFrames = presented.takeIf { qualified })
            override fun setSpeed(speed: Float) {}
            override fun close() {}
        }
        val now = AtomicLong(1_000_000_000)
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()),
            PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }.apply { audioExpected = true },
            { code, detail -> fail("$code $detail") }, { output })
        val published = mutableListOf<Message>()
        val proof = ReceiverV4OutputProof(lanes, lease, 1, player, { message, current ->
            if (current()) published.add(message)
            true
        }, { fail("Unexpected proof publication failure") })
        try {
            assertTrue(lanes.install(lease, 1, player))
            assertNotNull(lanes.ready(lease, 1, player))
            proof.attachAudio(player)
            player.offer(AccessUnit(1_000_000, ByteArray(5760 * 4) { 1 }))
            AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            assertEquals(2880L, player.sourceSubmittedFrames)
            assertTrue(published.isEmpty())
            val pump = AudioPlayer::class.java.getDeclaredMethod("pumpOutput", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            presented = 1
            pump.invoke(player, false)
            assertTrue(published.isEmpty())
            qualified = true
            pump.invoke(player, false)
            assertEquals("stream-recovery-complete", published.single().json().getString("state"))
            lanes.claim(hello(2))
            player.onAudibleSource(1_080_000)
            assertEquals(1, published.size)
        } finally { player.close() }
    }

    @Test(timeout = 10000) fun concurrentRenderCannotPublishCompletionBeforeKey() {
        exerciseConcurrentProof(false, false)
    }

    @Test(timeout = 10000) fun failedProofCleanupCannotBlockConcurrentCallbacksAndIsReportedOnce() {
        exerciseConcurrentProof(true, false)
    }

    @Test(timeout = 10000) fun retirementDuringPublicationDropsQueuedProofAndStaleFailure() {
        exerciseConcurrentProof(true, true)
    }

    private fun exerciseConcurrentProof(failPublication: Boolean, retireBeforeRelease: Boolean) {
        val session = 34L
        val token = "d".repeat(64)
        val lanes = ReceiverV4Lanes(session, token, setOf(1))
        val lease = lanes.claim(Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", "video").put("token", token).put("incarnation", 1), session)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, Message.json(Type.STREAM_CONFIG, JSONObject()
            .put("incarnation", 1).put("codec", "h264").put("csd", JSONArray()), session, 1, 1)))
        val decoder = Decoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 60),
            PlaybackClock(), { code, detail -> fail("$code $detail") }, decoder)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val renderStarted = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        val failureEntered = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val published = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            assertTrue(lanes.install(lease, 1, player))
            assertNotNull(lanes.ready(lease, 1, player))
            val proof = ReceiverV4OutputProof(lanes, lease, 1, player, { message, current ->
                val state = message.json().getString("state")
                if (state == "stream-recovery-key") {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                if (current()) {
                    published.add(state)
                    if (failPublication) throw IllegalStateException("Publication failed")
                    true
                } else false
            }, {
                failures.incrementAndGet()
                failureEntered.countDown()
                check(releaseFailure.await(3, TimeUnit.SECONDS))
            })
            proof.attachVideo(player)
            assertTrue(proof.acceptedVideoKey(1_000_000))
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            val decoding = CompletableFuture.runAsync { step.invoke(player); step.invoke(player) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val rendering = CompletableFuture.runAsync {
                renderStarted.countDown()
                decoder.rendered(1_000_000, 2_000_000_000)
                rendered.countDown()
            }
            assertTrue(renderStarted.await(3, TimeUnit.SECONDS))
            assertTrue("blocked publication must not hold the proof monitor",
                rendered.await(1, TimeUnit.SECONDS))
            assertTrue(published.isEmpty())
            if (retireBeforeRelease) {
                lanes.claim(Message.json(Type.HELLO, JSONObject().put("role", "media")
                    .put("channel", "video").put("token", token).put("incarnation", 2), session))
            }
            release.countDown()
            if (failPublication && !retireBeforeRelease) {
                assertTrue(failureEntered.await(2, TimeUnit.SECONDS))
                CompletableFuture.runAsync {
                    player.onDecoded(1_000_000)
                    player.onRendered(1_000_000)
                    player.onRendered(1_020_000)
                }.get(1, TimeUnit.SECONDS)
            }
            releaseFailure.countDown()
            decoding.get(3, TimeUnit.SECONDS)
            rendering.get(3, TimeUnit.SECONDS)
            player.onDecoded(1_000_000)
            player.onRendered(1_020_000)
            assertEquals(if (retireBeforeRelease) emptyList<String>()
                else listOf("stream-recovery-key", "stream-recovery-complete"), published)
            assertEquals(if (failPublication && !retireBeforeRelease) 1 else 0, failures.get())
        } finally { release.countDown(); releaseFailure.countDown(); player.close() }
    }

    @Test fun virtualDiscardCannotProduceAudibleProof() {
        val session = 33L
        val token = "c".repeat(64)
        val lanes = ReceiverV4Lanes(session, token, setOf(2))
        val lease = lanes.claim(Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", "audio").put("token", token).put("incarnation", 1), session)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, Message.json(Type.STREAM_CONFIG, JSONObject()
            .put("incarnation", 1).put("codec", "raw").put("csd", JSONArray()), session, 2, 1)))
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { code, detail -> fail("$code $detail") }, { VirtualDiscardAudioOutput(48000, 2) })
        try {
            assertTrue(lanes.install(lease, 1, player))
            assertNotNull(lanes.ready(lease, 1, player))
            val proof = ReceiverV4OutputProof(lanes, lease, 1, player, { _, _ -> true }, {})
            assertFalse(player.supportsAudibleProof())
            if (dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
                proof.attachAudio(player)
            else assertThrows(IllegalArgumentException::class.java) { proof.attachAudio(player) }
        } finally { player.close() }
    }

    @Test fun installedAndroidRawLaneRequiresTwoNativeAnchorsForOrdinaryVideo() {
        val session = 37L
        val token = "c".repeat(64)
        val startNs = 1_000_000_000L
        val startPts = 2_000_000L
        val policy = AudioLedPresentation(estimated = true, androidEstimated = true)
        val lanes = ReceiverV4Lanes(session, token, setOf(2), presentation = policy)
        val lease = lanes.claim(Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", "audio").put("token", token).put("incarnation", 1), session)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, Message.json(Type.STREAM_CONFIG, JSONObject()
            .put("incarnation", 1).put("codec", "raw").put("csd", JSONArray()), session, 2, 1)))
        val output = object : AudioOutput by VirtualDiscardAudioOutput(48000, 2) {}
        val format = AudioFormat("pcm", 48000, 2, byteArrayOf(), estimatedSourceClock = true)
        testAudioPlayer(format, PlaybackClock(), { code, detail -> fail("$code $detail") }, { output }).use { player ->
            assertTrue(lanes.install(lease, 1, player))
            val video = Any()
            policy.install(1, video)
            val now = startNs + 80_000_000L
            val independent = VideoSchedulingClock(0, now, startNs, startPts)
            policy.publish(player, PlayedSourcePoint(startPts, startNs))
            assertFalse(policy.sourceAvailable(video, now))
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, policy.schedule(startPts, independent, false, false).mode)
            assertTrue(policy.schedule(startPts, independent, true, false).due)
            policy.publish(player, PlayedSourcePoint(startPts + 40_000, startNs + 40_000_000L))
            assertTrue(policy.sourceAvailable(video, now))
            assertTrue(policy.schedule(startPts, independent, false, false).due)
            assertFalse(policy.schedule(startPts + 1, independent, false, false).due)
        }
    }

    @Test(timeout = 15_000) fun audioProofRequiresPresentedSourceAndFencesRetiredPlayer() {
        val session = 32L
        val token = "b".repeat(64)
        val lanes = ReceiverV4Lanes(session, token, setOf(2))
        fun hello(incarnation: Int) = Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", "audio").put("token", token).put("incarnation", incarnation), session)
        val lease = lanes.claim(hello(1)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, Message.json(Type.STREAM_CONFIG, JSONObject()
            .put("incarnation", 1).put("codec", "raw").put("csd", JSONArray()), session, 2, 1)))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val written = CountDownLatch(1)
        val submitted = CountDownLatch(1)
        val unqualifiedObserved = CountDownLatch(1)
        val writtenFrames = AtomicLong()
        val presentedFrames = AtomicLong()
        val qualified = AtomicBoolean()
        val output = object : AudioOutput {
            override val underrunCount = 0
            override val playbackActive = true
            override fun play() {}
            override fun pause() {}
            override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                writtenFrames.addAndGet(count.toLong() / 2)
                return count
            }
            override fun timing(): AudioOutputTiming {
                val presented = minOf(presentedFrames.get(), writtenFrames.get())
                val confirmed = qualified.get()
                if (presented > 0 && !confirmed) unqualifiedObserved.countDown()
                return AudioOutputTiming(48000, 5760, writtenFrames.get(), presented, presented,
                    if (confirmed && presented > 0) 0L else null,
                    if (confirmed && presented > 0) AudioClockSource.TIMESTAMP else AudioClockSource.HEAD_UNAVAILABLE,
                    qualifiedTimestampFrames = presented.takeIf { confirmed && it > 0 })
            }
            override fun setSpeed(speed: Float) {}
            override fun close() {}
        }
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()),
            PlaybackClock().apply { audioExpected = true; audioOwnsPlayback = true },
            { code, detail -> fail("$code $detail") }, { output })
        val published = java.util.concurrent.CopyOnWriteArrayList<Message>()
        val proof = ReceiverV4OutputProof(lanes, lease, 1, player, { message, current ->
            if (current()) { published.add(message); submitted.countDown() }
            true
        }, { fail("Unexpected proof publication failure") })
        try {
            assertTrue(lanes.install(lease, 1, player))
            assertNotNull(lanes.ready(lease, 1, player))
            proof.attachAudio(player)
            player.onFirstSubmitted = { written.countDown() }
            player.start()
            player.offer(AccessUnit(1_000_000, ByteArray(3840)))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(published.isEmpty())
            release.countDown()
            assertTrue(written.await(3, TimeUnit.SECONDS))
            assertTrue("A buffered write is not audible proof", published.isEmpty())
            presentedFrames.set(1)
            assertTrue(unqualifiedObserved.await(3, TimeUnit.SECONDS))
            assertTrue("An unqualified playback head is not audible proof", published.isEmpty())
            qualified.set(true)
            assertTrue(submitted.await(3, TimeUnit.SECONDS))
            assertEquals("stream-recovery-complete", published.single().json().getString("state"))
            lanes.claim(hello(2))
            player.onAudibleSource(1_020_000)
            assertEquals(1, published.size)
        } finally { release.countDown(); player.close() }
    }

    @Test fun decodedPictureProvesKeyButOnlyRealRenderedCallbackCompletes() {
        val session = 31L
        val token = "a".repeat(64)
        val lanes = ReceiverV4Lanes(session, token, setOf(1))
        fun hello(incarnation: Int) = Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", "video").put("token", token).put("incarnation", incarnation), session)
        fun config(incarnation: Int) = Message.json(Type.STREAM_CONFIG, JSONObject()
            .put("incarnation", incarnation).put("codec", "h264").put("csd", JSONArray()), session, 1, 1)
        val lease = lanes.claim(hello(1)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, config(1)))
        val decoder = Decoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 60),
            PlaybackClock(), { code, detail -> fail("$code $detail") }, decoder)
        val published = mutableListOf<Message>()
        val proof = ReceiverV4OutputProof(lanes, lease, 1, player, { message, current ->
            if (current()) published.add(message)
            true
        }, { fail("Unexpected proof publication failure") })
        try {
            assertTrue(lanes.install(lease, 1, player))
            assertNotNull(lanes.ready(lease, 1, player))
            proof.attachVideo(player)
            assertTrue(proof.acceptedVideoKey(1_000_000))
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            step.invoke(player)
            step.invoke(player)
            assertEquals(listOf("stream-recovery-key"), published.map { it.json().getString("state") })
            decoder.rendered(1_000_000, 2_000_000_000)
            assertEquals(listOf("stream-recovery-key", "stream-recovery-complete"),
                published.map { it.json().getString("state") })
            assertEquals("1000000", published.last().json().getString("keyPtsUs"))
            lanes.claim(hello(2))
            decoder.rendered(1_020_000, 2_020_000_000)
            assertEquals(2, published.size)
        } finally { player.close() }
    }

    private class Decoder : VideoDecoder {
        override val description = "v4 proof fixture"
        override val supportsRenderedStatistics = true
        var rendered: (Long, Long) -> Unit = { _, _ -> }
        private var output: VideoOutput? = null
        private val pts = mutableMapOf<Int, Long>()
        val renderSubmitted = mutableListOf<Long>()
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { rendered = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(4096)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            output = VideoOutput(0, ptsUs, size, 0)
            pts[0] = ptsUs
        }
        override fun dequeueOutput(): VideoOutput? = output.also { output = null }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) renderSubmitted.add(checkNotNull(pts[index]))
        }
        override fun close() {}
    }
}
