package org.screencopy.receiver.media

import dev.screencopy.sender.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.net.MediaSockets
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PlaybackStatisticsPipelineTest {
    @Test(timeout = 15_000) fun typedSnapshotsFollowRealMediaLanesGenerationHideAndStopWithoutNativeQueries() = stream(false)
    @Test(timeout = 15_000) fun negotiatedStatisticsSurviveRecoveryKeyCompletionAndNativeEpochReplacement() = stream(true)
    @Test(timeout = 15_000) fun samplingAndPublicationContinueWhileDecoderAndPlaybackQueueLocksAreBlocked() =
        stream(false, blocked = true)
    @Test(timeout = 15_000) fun advancedGenerationNeverPublishesRetiringVideoWorkerAsCurrent() =
        stream(false, mismatchedGeneration = true)
    @Test(timeout = 15_000) fun successfulNativeRetirementDuringStopSnapshotDoesNotReportCleanupFailure() =
        stream(false, settleOnSnapshot = true)

    private fun stream(hiddenReplacementStatistics: Boolean, blocked: Boolean = false,
        mismatchedGeneration: Boolean = false, settleOnSnapshot: Boolean = false) {
        val failures = ConcurrentLinkedQueue<String>()
        val statuses = ConcurrentLinkedQueue<String>()
        val clocks = ConcurrentLinkedQueue<PlaybackClock>()
        val workers = ConcurrentLinkedQueue<VideoPlayer>()
        val nativeEntered = CountDownLatch(1)
        val nativeRelease = CountDownLatch(if (blocked) 1 else 0)
        val firstRetired = CountDownLatch(1)
        val finalRetired = CountDownLatch(1)
        val releaseRetirement = CountDownLatch(1)
        val holdRetirement = AtomicBoolean()
        ReceiverServer.forProtocolTests("Receiver", supportsPlaybackStatistics = true,
            onFailure = { failures.add(it.logMessage()) },
            onStatus = { phase, detail -> statuses.add("$phase: $detail") },
            v4RetiredForTests = { track, incarnation ->
                if (track == 1 && incarnation == 1) firstRetired.countDown()
                if (track == 1 && incarnation == 2) finalRetired.countDown()
            },
            videoFactory = { format, clock, failed, generation ->
                clocks.add(clock)
                VideoPlayer(format, clock, failed, Decoder(nativeEntered, nativeRelease) {
                    if (generation == 2L && holdRetirement.get())
                        check(releaseRetirement.await(3, TimeUnit.SECONDS))
                }, generation).also { workers.add(it) }
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                peer.soTimeout = 4000
                val completed = mutableSetOf<Long>()
                fun send(type: Type, json: JSONObject, session: Long = 73) =
                    Wire.write(peer.outputStream, Message.json(type, json, session))
                fun expect(type: Type): Message {
                    while (true) {
                        val packet = V4Fixtures.readControl(peer)
                        if (packet.type == Type.STATUS) {
                            assertTrue(packet.json().getString("state") in listOf(StreamRecoveryProtocol.KEY, StreamRecoveryProtocol.COMPLETE))
                            assertEquals(1, packet.json().getInt("track"))
                            assertEquals(packet.json().getInt("generation"), packet.json().getInt("incarnation"))
                            if (packet.json().getString("state") == StreamRecoveryProtocol.COMPLETE)
                                completed.add(packet.json().getLong("generation"))
                            continue
                        }
                        assertEquals(type, packet.type)
                        return packet
                    }
                }
                send(Type.HELLO, V4Fixtures.hello("sender", "stats fixture"), 0)
                assertTrue(ReceiverOptionProtocol.capabilities(expect(Type.HELLO).json()).playbackStats)
                send(Type.SESSION_REQUEST, ReceiverOptionProtocol.apply(
                    Settings().apply { audio = false }.request(),
                    ReceiverOptions(playbackStats = true, videoQueueLimitMs = 250)))
                MediaSockets.attach(server, expect(Type.SESSION_ACCEPT)).use { media ->
                    fun configure(generation: Long): Long {
                        media.configure(Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "h264").put("width", 640).put("height", 360)
                                .put("csd", JSONArray().put("AAAAAWdC")), 73, 1, generation)) {
                            if (generation > 1) assertTrue(firstRetired.await(2, TimeUnit.SECONDS))
                        }
                        expect(Type.STREAM_READY)
                        val pts = maxOf(1_000_000 + generation * 20_000,
                            clocks.last().currentUs() ?: 0)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 73, 1, generation,
                            pts, 1, byteArrayOf(0, 0, 0, 1, 0x65, 1)))
                        return pts
                    }
                    server.showPlaybackStatistics(true)
                    val firstPts = configure(1)
                    await { server.playbackStatistics?.input?.video?.rendered == 1L }
                    val first = checkNotNull(server.playbackStatistics)
                    assertEquals(1L, first.input.generation)
                    assertEquals(6L, first.input.videoBytes)
                    assertEquals(1L, first.input.receivedVideo)
                    assertEquals(firstPts, first.input.video?.renderedPtsUs)
                    assertEquals(640, first.input.encodedWidth)
                    assertNotNull(first.input.videoLastPacketAgeMs)
                    assertTrue(checkNotNull(first.input.videoLastPacketAgeMs) >= 0)
                    assertNull(first.input.audioLastPacketAgeMs)
                    assertEquals(0, first.input.videoQueue?.entries)
                    assertNull(first.input.videoQueue?.oldestAgeMs)
                    assertNull(first.input.audio)
                    if (mismatchedGeneration) {
                        val activeField = server.javaClass.getDeclaredField("active").apply { isAccessible = true }
                        val connection = checkNotNull((activeField.get(server) as AtomicReference<*>).get())
                        val generation = connection.javaClass.getDeclaredField("videoGeneration").apply { isAccessible = true }
                        val video = connection.javaClass.getDeclaredField("video").apply { isAccessible = true }
                        val sample = connection.javaClass.getDeclaredMethod("sampleStatistics", Long::class.javaPrimitiveType)
                            .apply { isAccessible = true }
                        val originalVideo = video.get(connection)
                        try {
                            video.set(connection, null)
                            assertNull("A retired worker's publication must not survive its removal",
                                server.playbackStatistics)
                            video.set(connection, originalVideo)
                            generation.setLong(connection, 2)
                            sample.invoke(connection, System.nanoTime() / 1_000_000)
                            val during = server.playbackStatistics
                            assertTrue("An old worker must not be published under the new generation",
                                during == null || during.input.video == null)
                            assertTrue("Old video dimensions must not be attributed to the new generation",
                                during == null || during.input.encodedWidth == null)
                        } finally {
                            generation.setLong(connection, 1)
                            video.set(connection, originalVideo)
                        }
                    }
                    if (blocked) {
                        assertTrue(nativeEntered.await(2, TimeUnit.SECONDS))
                        assertSamplingWithoutProducerLocks(server, first)
                        nativeRelease.countDown()
                    }
                    server.showPlaybackStatistics(false)
                    assertNull(server.playbackStatistics)
                    server.showPlaybackStatistics(true)
                    await { server.playbackStatistics != null }
                    assertNull(checkNotNull(server.playbackStatistics).rxFps)
                    assertNull(checkNotNull(server.playbackStatistics).input.video?.renderedPtsUs)
                    if (hiddenReplacementStatistics) server.showPlaybackStatistics(false)
                    val nextPts = configure(2)
                    await { workers.last().videoStatistics().scheduled >= 1 }
                    val expectedPts = if (hiddenReplacementStatistics) {
                        assertEquals(0L, workers.last().videoStatistics().rendered)
                        assertNull(workers.last().panelQueueStatistics())
                        server.showPlaybackStatistics(true)
                        await { server.playbackStatistics?.input?.generation == 2L }
                        assertNull(checkNotNull(server.playbackStatistics).input.video?.renderedPtsUs)
                        assertNull(checkNotNull(server.playbackStatistics).presentedFps)
                        val freshPts = maxOf(nextPts + 20_000, (clocks.last().currentUs() ?: 0) + 20_000)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 73, 1, 2,
                            freshPts, 1, byteArrayOf(0, 0, 0, 1, 0x65, 1)))
                        freshPts
                    } else nextPts
                    await { server.playbackStatistics?.input?.let { it.generation == 2L && it.video?.rendered == 1L } == true }
                    val next = checkNotNull(server.playbackStatistics)
                    assertEquals(2L, next.input.generation)
                    assertEquals(1L, next.input.video?.rendered)
                    assertEquals(expectedPts, next.input.video?.renderedPtsUs)
                    assertSame(clocks.first(), clocks.last())
                    if (settleOnSnapshot) {
                        val active = server.javaClass.getDeclaredField("active").apply { isAccessible = true }
                        val connection = checkNotNull((active.get(server) as AtomicReference<*>).get())
                        val field = connection.javaClass.getDeclaredField("v4OutstandingAttempts").apply { isAccessible = true }
                        val attempts = Mockito.spy(field.get(connection) as ConcurrentHashMap.KeySetView<*, *>)
                        val snapshotStarted = AtomicBoolean()
                        Mockito.doAnswer { invocation ->
                            if (snapshotStarted.compareAndSet(false, true)) {
                                assertEquals(1, attempts.size)
                                releaseRetirement.countDown()
                                check(finalRetired.await(2, TimeUnit.SECONDS))
                                assertTrue(attempts.isEmpty())
                            }
                            invocation.callRealMethod()
                        }.`when`(attempts).iterator()
                        field.set(connection, attempts)
                        holdRetirement.set(true)
                    }
                    try {
                        send(Type.STOP, JSONObject().put("reason", "statistics complete"))
                        expect(Type.SESSION_END)
                        assertEquals(setOf(1L, 2L), completed)
                        assertNull(server.playbackStatistics)
                        if (settleOnSnapshot) assertEquals(0L, finalRetired.count)
                    } finally {
                        releaseRetirement.countDown()
                    }
                }
            }
            assertTrue("failures=$failures statuses=${statuses.toList().takeLast(6)}", failures.isEmpty())
        }
    }

    @Test(timeout = 15_000) fun unrequestedStatisticsNeverEnableWorkerEvenIfVisibilityIsRequested() {
        val workers = ConcurrentLinkedQueue<VideoPlayer>()
        ReceiverServer.forProtocolTests("Receiver", supportsPlaybackStatistics = true,
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(CountDownLatch(0), CountDownLatch(0)), generation)
                    .also { it.statisticsEnabled = true; workers.add(it) }
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                peer.soTimeout = 4000
                fun send(type: Type, json: JSONObject, session: Long = 73) =
                    Wire.write(peer.outputStream, Message.json(type, json, session))
                fun expect(type: Type): Message {
                    while (true) {
                        val packet = V4Fixtures.readControl(peer)
                        assertEquals(type, packet.type)
                        return packet
                    }
                }
                send(Type.HELLO, V4Fixtures.hello("sender", "no stats"), 0)
                expect(Type.HELLO)
                send(Type.SESSION_REQUEST, ReceiverOptionProtocol.apply(
                    Settings().apply { audio = false }.request(), ReceiverOptions(videoQueueLimitMs = 250)))
                MediaSockets.attach(server, expect(Type.SESSION_ACCEPT)).use { media ->
                    server.showPlaybackStatistics(true)
                    media.configure(Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "h264").put("width", 640).put("height", 360)
                            .put("csd", JSONArray().put("AAAAAWdC")), 73, 1, 1))
                    expect(Type.STREAM_READY)
                    Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 73, 1, 1,
                        1_000_000, 1, byteArrayOf(0, 0, 0, 1, 0x65, 1)))
                    await { workers.peek()?.videoStatistics()?.scheduled == 1L }
                    val worker = checkNotNull(workers.peek())
                    assertFalse(server.playbackStatisticsRequested)
                    assertNull(server.playbackStatistics)
                    assertEquals(0L, worker.videoStatistics().rendered)
                    assertNull(worker.panelQueueStatistics())
                }
            }
        }
    }

    private fun await(ready: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!ready() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue("Statistics snapshot not ready", ready())
    }

    private fun assertSamplingWithoutProducerLocks(server: ReceiverServer, first: PlaybackStatisticsSnapshot) {
        fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            checkNotNull(it.get(owner))
        }
        val active = field(server, "active") as AtomicReference<*>
        val connection = checkNotNull(active.get())
        val video = field(connection, "video")
        val monitor = TrackWorker::class.java.getDeclaredField("monitor").let {
            it.isAccessible = true
            checkNotNull(it.get(video))
        }
        val locks = listOf(field(connection, "playbackLock"), monitor,
            field(video, "pathStatistics"), field(connection, "controlStatistics"))
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun hold(index: Int) {
            if (index == locks.size) {
                held.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            } else synchronized(locks[index]) { hold(index + 1) }
        }
        val blocker = Thread({ hold(0) }, "stats-test-blocked-media-locks")
        val executor = Executors.newSingleThreadExecutor()
        try {
            blocker.start()
            assertTrue(held.await(2, TimeUnit.SECONDS))
            val sampledAt = checkNotNull(first.sampledAtMs) + 1000
            val sampled = executor.submit<PlaybackStatisticsSnapshot?> {
                val method = connection.javaClass.getDeclaredMethod("sampleStatistics", Long::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(connection, sampledAt)
                server.playbackStatistics
            }.get(500, TimeUnit.MILLISECONDS)
            assertNotNull(sampled)
            assertEquals(sampledAt, sampled?.sampledAtMs)
            assertEquals(0.0, sampled?.presentedFps)
            assertTrue(checkNotNull(sampled?.input?.videoLastPacketAgeMs) >= 1000)
            assertTrue(checkNotNull(sampled?.input?.controlAgeMs) >= 1000)
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    private class Decoder(
        private val nativeEntered: CountDownLatch,
        private val nativeRelease: CountDownLatch,
        private val onClose: () -> Unit = {}
    ) : VideoDecoder {
        override val description = "fake rendered-callback fixture"
        override val supportsRenderedStatistics = true
        private var callback: (Long, Long) -> Unit = { _, _ -> }
        private var output: VideoOutput? = null
        private var pts = 0L
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { callback = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(32)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            pts = ptsUs
            output = VideoOutput(0, ptsUs, size, 0)
        }
        override fun dequeueOutput(): VideoOutput? = output.also { output = null }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) {
                callback(pts, renderAtNs)
                nativeEntered.countDown()
                check(nativeRelease.await(5, TimeUnit.SECONDS))
            }
        }
        override fun close() = onClose()
    }
}
