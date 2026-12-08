package dev.screencopy.sender

import dev.redrain.cast.diagnostics.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioPacketTiming
import org.screencopy.receiver.protocol.StrictJson
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class MediaBudgetTest {
    @Test fun shuffledDuplicateOpusExtremaRemainAccurateAfterDequeueAndFlush() {
        val mux = MediaBudget(false, true) { 1_000_000_000L }
        configure(mux, 2, 1)
        mux.endWrite(checkNotNull(mux.pollLane(2, 1)))
        mux.ready(2, 1)
        val packets = listOf(300_000L, 100_000L, 300_000L, 200_000L).mapIndexed { index, pts ->
            frame(2, 1, pts, index + 1).also(mux::offer)
        }
        assertEquals(200_000L, mux.queuedSpanUs(2))
        assertEquals(10, mux.queuedBytes())
        val pressure = checkNotNull(mux.tryOfferMedia(frame(2, 1, 700_001, 3)))
        assertEquals(200_000L, pressure.queuedSpanUs)
        assertEquals(600_001L, pressure.attemptedSpanUs)
        assertEquals(10, pressure.trackBytes)
        for ((index, span) in listOf(200_000L, 100_000L, 0L).withIndex()) {
            assertSame(packets[index], mux.pollLane(2, 1))
            mux.endWrite(packets[index])
            assertEquals(span, mux.queuedSpanUs(2))
        }
        assertSame(packets.last(), mux.pollLane(2, 1))
        mux.beginWrite(packets.last())
        mux.offer(frame(2, 1, 150_000, 5))
        mux.offer(frame(2, 1, 250_000, 6))
        mux.discardMediaForRecovery(2)
        assertEquals(0, mux.queuedBytes())
        assertEquals(0L, mux.queuedSpanUs(2))
        assertTrue(mux.isCurrentWrite(packets.last()))
        mux.endWrite(packets.last())
        configure(mux, 2, 2)
        mux.offer(frame(2, 2, 900_000, 7))
        assertEquals(7, mux.queuedBytes())
        mux.finish(Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user")))
        assertEquals(0, mux.queuedBytes())
        assertEquals(0L, mux.queuedSpanUs(2))
    }

    @Test fun v4LaneReplayFencesStaleReadyAndWriteCompletion() {
        val mux = MediaBudget(true, { 1_000_000_000L }, 1)
        mux.enableV4()
        mux.registerV4Source(1, 1)
        fun config(incarnation: Int) = Wire.config(1, 1, 1,
            Wire.obj("codec" to "h264", "incarnation" to incarnation))
        assertThrows(IllegalStateException::class.java) { mux.offer(config(1)) }
        assertThrows(IllegalStateException::class.java) { mux.pollLane(1, 1) }
        mux.attachV4(1, 1, config(1))
        val firstConfig = checkNotNull(mux.takeV4(1, 1))
        assertTrue(mux.beginWriteV4(1, 1, firstConfig))
        assertTrue(mux.endWriteV4(1, 1, firstConfig))
        assertTrue(mux.readyV4(1, 1, 1))
        val old = frame(1, 1, 100, 8)
        mux.offer(old)
        assertSame(old, mux.takeV4(1, 1))
        assertTrue(mux.beginWriteV4(1, 1, old))
        assertTrue(mux.retireV4(1, 1))
        mux.attachV4(1, 2, config(2))
        val replay = checkNotNull(mux.takeV4(1, 2))
        assertEquals(1, replay.generation)
        assertEquals(2, replay.json().getInt("incarnation"))
        assertTrue(mux.beginWriteV4(1, 2, replay))
        assertFalse(mux.endWriteV4(1, 1, old))
        assertFalse(mux.retireV4(1, 1))
        assertFalse(mux.readyV4(1, 1, 1))
        assertNull(mux.takeV4(1, 1))
        assertTrue(mux.endWriteV4(1, 2, replay))
        assertTrue(mux.readyV4(1, 2, 1))
        assertThrows(IllegalArgumentException::class.java) { mux.attachV4(1, 2, config(2)) }
        val fresh = frame(1, 1, 200, 8)
        mux.offer(fresh)
        assertSame(fresh, mux.takeV4(1, 2))
        mux.finish(Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user")))
        assertFalse(mux.retireV4(1, 2))
        assertThrows(SessionCancelledException::class.java) { mux.readyV4(1, 2, 1) }
    }

    @Test fun v4RetiredStartedWritesRetainTerminalFenceUntilTheirExactCompletion() {
        val mux = MediaBudget(true, { 1_000_000_000L }, 1)
        mux.enableV4()
        val started = (1..2).map { track ->
            mux.registerV4Source(track, 1)
            mux.attachV4(track, 1, Wire.config(1, track, 1,
                Wire.obj("codec" to if (track == 1) "h264" else "raw", "incarnation" to 1)))
            checkNotNull(mux.takeV4(track, 1)).also {
                assertTrue(mux.beginWriteV4(track, 1, it))
                assertTrue(mux.retireV4(track, 1))
            }
        }
        val stop = Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user"))
        mux.finish(stop, drainStartedMedia = true)
        assertNull(mux.pollLane(0, 1))
        assertFalse(mux.endWriteV4(1, 1, started[0].copy()))
        assertNull(mux.pollLane(0, 1))
        assertFalse(mux.endWriteV4(1, 1, started[0]))
        assertNull(mux.pollLane(0, 1))
        assertFalse(mux.endWriteV4(2, 1, started[1]))
        assertSame(stop, mux.pollLane(0, 1))
    }

    @Test fun v4AudioRetirementPreservesBoundedPrerollAheadOfReplay() {
        val mux = MediaBudget(true, { 1_000_000_000L }, 1)
        mux.enableV4()
        mux.registerV4Source(2, 1)
        val audioConfig = Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2)
        val timing = AudioPacketTiming.fromConfig(audioConfig)
        val held = frame(2, 1, 1_000_000, 3840)
        assertNull(mux.holdRecoveryAudio(held, timing))
        fun config(incarnation: Int) = Wire.config(1, 2, 1,
            Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2, "incarnation" to incarnation))
        mux.attachV4(2, 1, config(1))
        assertTrue(mux.retireV4(2, 1))
        mux.attachV4(2, 2, config(2))
        val replay = checkNotNull(mux.takeV4(2, 2))
        assertEquals(Wire.STREAM_CONFIG, replay.type)
        assertTrue(mux.beginWriteV4(2, 2, replay))
        assertTrue(mux.endWriteV4(2, 2, replay))
        assertTrue(mux.readyV4(2, 2, 1))
        assertEquals(RecoveryAudioCoverage.READY, mux.releaseRecoveryAudio(1_000_000, timing))
        assertSame(held, mux.takeV4(2, 2))
    }

    @Test fun v4RetirementWakesOnlyItsOldLaneWaiter() {
        val mux = MediaBudget(true, { 1_000_000_000L }, 1)
        mux.enableV4()
        mux.registerV4Source(1, 1)
        mux.registerV4Source(2, 1)
        fun config(track: Int) = Wire.config(1, track, 1,
            Wire.obj("codec" to if (track == 1) "h264" else "raw", "incarnation" to 1))
        mux.attachV4(1, 1, config(1))
        val videoConfig = checkNotNull(mux.takeV4(1, 1))
        assertTrue(mux.endWriteV4(1, 1, videoConfig))
        assertTrue(mux.readyV4(1, 1, 1))
        val entered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val waiting = executor.submit<Wire.Message?> {
                entered.countDown()
                mux.pollV4(1, 1, 0)
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            mux.attachV4(2, 1, config(2))
            assertNotNull(mux.takeV4(2, 1))
            assertTrue(mux.retireV4(1, 1))
            assertNull(waiting.get(2, TimeUnit.SECONDS))
        } finally {
            mux.finish(Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user")))
            executor.shutdownNow()
        }
    }

    @Test fun liveQueueSamplesOnlyWhenRequested() {
        val now = AtomicLong(100)
        val mux = MediaBudget(true, now::get, 1).apply { diagnosticSession = 811 }
        val source = checkNotNull(mux.liveQueueSource(2))
        configure(mux, 2, 1)
        assertNull(source.latest())
        val request = source.request()
        mux.pollLane(2, 1)
        val sample = checkNotNull(source.latest())
        assertEquals(request, sample.requestId)
        assertEquals(1, sample.generation)
        assertEquals(1, sample.entries)
        assertNull(sample.bytes)
        now.incrementAndGet()
        mux.endWrite()
        assertSame(sample, source.latest())
    }
    private class TelemetryFixture : AutoCloseable {
        private val worker = object : ScheduledThreadPoolExecutor(1, { action ->
            Thread(action, "media-budget-telemetry-test").apply { isDaemon = true }
        }) {
            lateinit var periodic: Runnable
            override fun scheduleWithFixedDelay(
                command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit
            ): ScheduledFuture<*> {
                periodic = command
                return super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS)
            }
        }
        private val writes = ArrayList<ByteArray>()
        private val finished = CountDownLatch(1)
        val now = AtomicLong(1_000_000_000L)
        private val owner = SenderTelemetrySession(false, { writes.add(it) }, clock = now::get,
            worker = worker, storageExecutor = Executor { it.run() }, onFinished = finished::countDown)
        val mux = MediaBudget(true, now::get, 1).apply { diagnosticSession = 811 }

        init {
            TelemetryRegistry.beginSender(811, owner)
            TelemetryRegistry.event("sender", 811, DiagnosticKind.RECOVERY.ordinal + 1,
                DiagnosticStage.PRESSURE.ordinal, 1, 1, detail = listOf(0, 0, 0, 0, 1), pressure = true)
        }

        fun tick() { worker.submit(worker.periodic).get(2, TimeUnit.SECONDS) }

        fun finish(): List<SessionTelemetryProtocol.Batch> {
            TelemetryRegistry.end("sender", owner)
            assertTrue(owner.finish())
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            val blocks = StrictJson.decode(writes.last()).getJSONObject("sender").getJSONArray("blocks")
            return (0 until blocks.length()).map {
                SessionTelemetryProtocol.parse(blocks.getJSONArray(it).getJSONObject(1).toString().toByteArray(), "sender")
            }
        }

        override fun close() {
            TelemetryRegistry.end("sender", owner)
            owner.finish()
            worker.shutdown()
        }
    }

    private fun queueEvidence(batch: SessionTelemetryProtocol.Batch, track: Int) =
        batch.state.single { it.kind == TelemetryRow.EVIDENCE_KIND &&
            it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal && it.track == track }

    private fun queueMetrics(batch: SessionTelemetryProtocol.Batch, track: Int) =
        batch.state.single { it.kind == DiagnosticKind.entries.size + 1 &&
            it.stage == DiagnosticStage.SAMPLE.ordinal && it.track == track }

    @Test fun periodicAndFinalTelemetryTrackQueueAndWriterTransitionsWithinOneInterval() {
        TelemetryFixture().use { telemetry ->
            val mux = telemetry.mux
            configure(mux, 1, 1)
            val config = checkNotNull(mux.pollLane(1, 1))
            mux.endWrite(config)
            mux.ready(1, 1)
            configure(mux, 2, 1)
            mux.endWrite(checkNotNull(mux.pollLane(2, 1)))
            mux.ready(2, 1)
            val message = frame(1, 1, 10, 17)
            mux.offer(message)
            telemetry.tick()
            assertSame(message, mux.pollLane(1, 1))
            telemetry.tick()
            telemetry.now.addAndGet(10_000_000)
            mux.beginWrite(message)
            telemetry.tick()
            telemetry.now.addAndGet(20_000_000)
            mux.endWrite(message)
            telemetry.tick()
            configure(mux, 1, 2)
            telemetry.tick()
            mux.endWrite(checkNotNull(mux.pollLane(1, 1)))
            mux.ready(1, 2)
            telemetry.tick()
            val batches = telemetry.finish()
            assertEquals(7, batches.size)
            assertEquals(listOf(1L, 17L, 0L), queueEvidence(batches[0], 1).detail.take(3))
            assertEquals(listOf(0L, 0L, 0L), queueEvidence(batches[1], 1).detail.take(3))
            assertEquals(telemetry.now.get() - 20_000_000, queueEvidence(batches[2], 1).detail[5])
            assertEquals(listOf(1L, 17L), queueMetrics(batches[2], 1).detail.subList(6, 8))
            assertEquals(2, queueEvidence(batches[4], 1).generation)
            assertEquals(0L, queueEvidence(batches[4], 1).detail[4])
            for (batch in batches.takeLast(2)) {
                val evidence = queueEvidence(batch, 1)
                val metrics = queueMetrics(batch, 1)
                assertEquals(2, evidence.generation)
                assertEquals(listOf(0L, 0L, 0L, -1L, 1L, -1L, 20L), evidence.detail)
                assertEquals(listOf(0L, 0L, -1L, 20L), metrics.detail.subList(6, 10))
            }
            assertTrue(batches.last().final)
        }
    }

    @Test fun recoveryDiscardTrimAndTeardownPublishClearedQueuesAndWriter() {
        TelemetryFixture().use { telemetry ->
            val mux = telemetry.mux
            for (track in 1..2) {
                configure(mux, track, 1)
                mux.endWrite(checkNotNull(mux.pollLane(track, 1)))
                mux.ready(track, 1)
            }
            val timing = AudioPacketTiming("raw")
            mux.discardMediaForRecovery(2)
            assertNull(mux.holdRecoveryAudio(frame(2, 1, 0, 4), timing))
            assertNull(mux.holdRecoveryAudio(frame(2, 1, 600_001, 4), timing))
            telemetry.tick()
            assertEquals(RecoveryAudioCoverage.WAITING, mux.releaseRecoveryAudio(700_000, timing))
            telemetry.tick()
            mux.offer(frame(2, 1, 700_001, 4))
            mux.discardMediaForRecovery(2)
            telemetry.tick()
            val video = frame(1, 1, 0, 7)
            mux.offer(video)
            assertSame(video, mux.pollLane(1, 1))
            mux.beginWrite(video)
            mux.offer(frame(1, 1, 1, 3))
            mux.offer(frame(2, 1, 700_002, 4))
            mux.finish(Wire.control(Wire.SESSION_END, 1, Wire.obj("reason" to "test")))
            telemetry.tick()
            telemetry.now.addAndGet(5_000_000)
            mux.endWrite(video)
            val batches = telemetry.finish()
            assertEquals(5, batches.size)
            assertEquals(listOf(1L, 4L), queueEvidence(batches[0], 2).detail.take(2))
            for (batch in batches.subList(1, 3))
                assertEquals(listOf(0L, 0L, 0L, -1L), queueEvidence(batch, 2).detail.take(4))
            assertEquals(0L, queueEvidence(batches[3], 1).detail[0])
            assertEquals(1L, queueMetrics(batches[3], 1).detail[6])
            assertEquals(0L, queueEvidence(batches[3], 2).detail[0])
            assertEquals(-1L, queueEvidence(batches.last(), 1).detail[5])
            assertEquals(listOf(0L, 0L, -1L, 5L), queueMetrics(batches.last(), 1).detail.subList(6, 10))
            assertEquals(listOf(0L, 0L, 0L, -1L), queueEvidence(batches.last(), 2).detail.take(4))
        }
    }

    @Test fun orderlyTerminalWaitsForBothSelectedMediaFramesAndDropsUnsentFrames() {
        val mux = MediaBudget(true)
        val started = (1..2).map { track ->
            configure(mux, track, 1)
            mux.pollLane(track, 1)?.let(mux::endWrite)
            mux.ready(track, 1)
            frame(track, 1, 0, 10).also { mux.offer(it) }
        }
        for (message in started) {
            assertSame(message, mux.pollLane(message.track, 1))
            mux.beginWrite(message)
            mux.offer(frame(message.track, 1, 1, 20))
        }
        val terminal = Wire.control(Wire.SESSION_END, 1, Wire.obj("reason" to "user"))
        mux.finish(terminal, drainStartedMedia = true)
        assertEquals(0, mux.queuedBytes())
        assertNull(mux.pollLane(0, 1))
        mux.endWrite(started[0])
        assertNull("Completing video cannot cancel started audio", mux.pollLane(0, 1))
        mux.endWrite(started[1])
        assertSame(terminal, mux.pollLane(0, 1))
        assertNull(mux.pollLane(1, 1))
        assertNull(mux.pollLane(2, 1))
        assertThrows(SessionCancelledException::class.java) { mux.offer(frame(1, 1, 2, 1)) }
    }

    private fun frame(track: Int, generation: Int, pts: Long, size: Int) =
        Wire.Message(if (track == 1) Wire.VIDEO_FRAME else Wire.AUDIO_PACKET, 0, 1, track, generation, pts, ByteArray(size))
    private fun configure(mux: MediaBudget, track: Int, generation: Int) =
        mux.offer(Wire.config(1, track, generation, Wire.obj("codec" to if (track == 1) "h264" else "opus")))

    @Test fun audioOnlyReadinessDoesNotWaitForVideoAndRejectsDisabledTrackTraffic() {
        val now = AtomicLong(1_000_000_000L)
        val mux = MediaBudget(withVideo = false, withAudio = true, clock = now::get)
        configure(mux, 2, 1)
        val config = checkNotNull(mux.pollLane(2, 1))
        mux.endWrite(config)
        mux.ready(2, 1)
        assertTrue(mux.allReady())
        val audio = frame(2, 1, 0, 8)
        mux.offer(audio)
        assertSame(audio, mux.pollLane(2, 1))
        assertThrows(IOException::class.java) { configure(mux, 1, 1) }
        assertThrows(IOException::class.java) { mux.offer(frame(1, 1, 0, 8)) }
    }

    @Test fun independentWriterCompletionCannotEraseAnotherTracksCongestionEvidence() {
        for (blockedTrack in 1..2) {
            val now = AtomicLong(1_000_000_000L)
            val mux = MediaBudget(true, now::get, 1)
            for (track in 1..2) {
                configure(mux, track, 1)
                val config = checkNotNull(mux.pollLane(track, 1))
                mux.endWrite(config)
                mux.ready(track, 1)
            }
            val blocked = frame(blockedTrack, 1, 0, 17)
            mux.offer(blocked)
            assertSame(blocked, mux.pollLane(blockedTrack, 1))
            val otherTrack = 3 - blockedTrack
            val other = frame(otherTrack, 1, 0, 3)
            mux.offer(other)
            assertSame(other, mux.pollLane(otherTrack, 1))
            now.set(1_010_000_000L)
            mux.beginWrite(blocked)
            now.set(1_020_000_000L)
            mux.beginWrite(other)
            now.set(1_030_000_000L)
            mux.endWrite(other)
            val ping = Wire.control(Wire.PING, 1, Wire.obj("nonce" to 7))
            mux.offer(ping)
            assertSame(ping, mux.pollLane(0, 1))
            now.set(1_040_000_000L)
            mux.beginWrite(ping)
            now.set(1_050_000_000L)
            mux.endWrite(ping)
            mux.offer(frame(blockedTrack, 1, 100_000, 1))
            mux.offer(frame(blockedTrack, 1, 600_000, 1))
            now.set(1_200_000_000L)
            val failure = assertThrows(SenderCongestionException::class.java) {
                mux.offer(frame(blockedTrack, 1, 600_001, 1))
            }.snapshot
            assertEquals(SenderLimit.PTS_SPAN, failure.limit)
            assertEquals(500_001L, failure.attemptedSpanUs)
            assertEquals(if (blockedTrack == 1) SenderQueue.VIDEO else SenderQueue.AUDIO, failure.writerQueue)
            assertEquals(17, failure.writerBytes)
            assertEquals(190L, failure.writerMs)
            assertEquals(200L, failure.writerAdmittedAgeMs)
            assertEquals(0L, failure.lastWriteMs)
            mux.endWrite(blocked)
        }
    }

    @Test fun allTracksMustBeReadyAndThenFair() {
        val mux = MediaBudget(true)
        configure(mux, 1, 1); configure(mux, 2, 1)
        assertEquals(Wire.STREAM_CONFIG, mux.poll(1)?.type); assertEquals(Wire.STREAM_CONFIG, mux.poll(1)?.type)
        mux.offer(frame(1, 1, 1, 10)); mux.offer(frame(1, 1, 2, 10)); mux.offer(frame(2, 1, 1, 10))
        mux.ready(1, 1); assertNull(mux.poll(1)); mux.ready(2, 1)
        assertEquals(1, mux.poll(1)?.track); assertEquals(2, mux.poll(1)?.track); assertEquals(1, mux.poll(1)?.track)
        assertEquals(0, mux.queuedBytes())
    }
    @Test fun rotationDrainsOldGenerationAndKeepsAudioReady() {
        val mux = MediaBudget(true)
        configure(mux, 1, 1); configure(mux, 2, 1)
        mux.poll(1); mux.poll(1); mux.ready(1, 1); mux.ready(2, 1)
        mux.offer(frame(1, 1, 10, 5)); configure(mux, 1, 2)
        mux.offer(frame(1, 2, 20, 5)); mux.offer(frame(2, 1, 20, 5))
        assertEquals(Wire.VIDEO_FRAME, mux.poll(1)?.type); assertEquals(Wire.AUDIO_PACKET, mux.poll(1)?.type)
        val config = checkNotNull(mux.poll(1))
        assertEquals(2, config.generation); assertEquals(Wire.STREAM_CONFIG, config.type)
        assertNull(mux.poll(1)); mux.ready(1, 2); assertEquals(2, mux.poll(1)?.generation)
        assertTrue(mux.allReady()); assertThrows(IOException::class.java) { mux.ready(1, 1) }
    }
    @Test fun exactBytesAndDurationLimits() {
        val mux = MediaBudget(false)
        configure(mux, 1, 1); mux.poll(1); mux.ready(1, 1)
        mux.offer(frame(1, 1, 0, 4 * 1024 * 1024)); mux.offer(frame(1, 1, 500_000, 4 * 1024 * 1024))
        assertEquals(8 * 1024 * 1024, mux.queuedBytes())
        assertThrows(IOException::class.java) { mux.offer(frame(1, 1, 500_000, 1)) }
        val duration = MediaBudget(false)
        configure(duration, 1, 1); duration.poll(1)
        duration.offer(frame(1, 1, 0, 1)); duration.offer(frame(1, 1, 500_000, 1))
        assertThrows(IOException::class.java) { duration.offer(frame(1, 1, 500_001, 1)) }
    }
    @Test fun exactTrackByteBudgetsCannotConsumeEachOthersCapacity() {
        val mux = MediaBudget(true, System::nanoTime, 1)
        for (track in 1..2) {
            configure(mux, track, 1)
            mux.pollLane(track, 1); mux.endWrite()
            mux.ready(track, 1)
        }
        repeat(2) { index -> mux.offer(frame(1, 1, index.toLong(), 4 * 1024 * 1024)) }
        repeat(2) { index -> mux.offer(frame(2, 1, index.toLong(), 256 * 1024)) }
        assertEquals(8 * 1024 * 1024 + 512 * 1024, mux.queuedBytes())
        for ((track, bytes) in listOf(1 to 8 * 1024 * 1024, 2 to 512 * 1024)) {
            val pressure = checkNotNull(mux.tryOfferMedia(frame(track, 1, 2, 1)))
            assertEquals(SenderLimit.MEDIA_BYTES, pressure.limit)
            assertEquals(if (track == 1) SenderQueue.VIDEO else SenderQueue.AUDIO, pressure.queue)
            assertEquals(bytes, pressure.bytes)
            assertEquals(bytes, pressure.byteCap)
        }
        mux.discardMediaForRecovery(2)
        assertEquals(8 * 1024 * 1024, mux.queuedBytes())
        assertNull(mux.tryOfferMedia(frame(2, 1, 2, 4)))
    }

    @Test fun configurationPressureIsIsolatedFromOtherTrackAndControl() {
        for (blockedTrack in 1..2) {
            val mux = MediaBudget(true, System::nanoTime, 1)
            repeat(64) { configure(mux, blockedTrack, it + 1) }
            val failure = assertThrows(SenderCongestionException::class.java) {
                configure(mux, blockedTrack, 65)
            }.snapshot
            assertEquals(SenderLimit.CONTROL_COUNT, failure.limit)
            assertEquals(64, failure.count)

            val other = if (blockedTrack == 1) 2 else 1
            configure(mux, other, 1)
            val ping = Wire.control(Wire.PING, 1, Wire.obj("nonce" to 1))
            mux.offer(ping)
            assertSame(ping, mux.pollLane(0, 1))
            assertEquals(other, mux.pollLane(other, 1)?.track)

            mux.finish(Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user")))
            assertEquals(Wire.STOP, mux.pollLane(0, 1)?.type)
            assertNull(mux.pollLane(blockedTrack, 1))
        }
    }

    @Test fun blockedTrackQueueDoesNotBlockOtherTrackOrControl() {
        for (blockedTrack in 1..2) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockOnce = AtomicBoolean(true)
            val clock = {
                if (Thread.currentThread().name == "blocked-budget" && blockOnce.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                1_000_000_000L
            }
            val mux = MediaBudget(true, clock, 1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val stalled = executor.submit {
                    Thread.currentThread().name = "blocked-budget"
                    configure(mux, blockedTrack, 1)
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val other = 3 - blockedTrack
                val progressed = executor.submit<Int> {
                    configure(mux, other, 1)
                    val ping = Wire.control(Wire.PING, 1, Wire.obj("nonce" to 1))
                    mux.offer(ping)
                    check(mux.pollLane(0, 1) === ping)
                    checkNotNull(mux.poll(1)).track
                }
                assertEquals(other, progressed.get(2, TimeUnit.SECONDS).toInt())
                release.countDown()
                stalled.get(2, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test fun stopFencesBothTracksWithoutWaitingForBlockedLane() {
        for (blockedTrack in 1..2) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockOnce = AtomicBoolean(true)
            val clock = {
                if (Thread.currentThread().name == "blocked-budget-stop" && blockOnce.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                1_000_000_000L
            }
            val mux = MediaBudget(true, clock, 1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                configure(mux, 3 - blockedTrack, 1)
                val stalled = executor.submit {
                    Thread.currentThread().name = "blocked-budget-stop"
                    assertThrows(SessionCancelledException::class.java) { configure(mux, blockedTrack, 1) }
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val terminal = Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user"))
                executor.submit { mux.finish(terminal) }.get(2, TimeUnit.SECONDS)
                assertSame(terminal, mux.pollLane(0, 1))
                assertNull(mux.pollLane(3 - blockedTrack, 1))
                assertThrows(SessionCancelledException::class.java) {
                    configure(mux, 3 - blockedTrack, 2)
                }
                release.countDown()
                stalled.get(2, TimeUnit.SECONDS)
                assertNull(mux.pollLane(blockedTrack, 1))
                assertEquals(0, mux.queuedBytes())
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test fun orderlyStopWaitsForBlockedLaneRetirementWithoutBlockingStopCaller() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clock = {
            if (Thread.currentThread().name == "blocked-orderly") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            1_000_000_000L
        }
        val mux = MediaBudget(true, clock, 1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val stalled = executor.submit {
                Thread.currentThread().name = "blocked-orderly"
                assertThrows(SessionCancelledException::class.java) { configure(mux, 1, 1) }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val terminal = Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user"))
            executor.submit { mux.finish(terminal, drainStartedMedia = true) }.get(2, TimeUnit.SECONDS)
            assertNull(mux.pollLane(0, 1))
            release.countDown()
            stalled.get(2, TimeUnit.SECONDS)
            assertSame(terminal, mux.pollLane(0, 1))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun staleWriteCompletionCannotClearNewerLaneWrite() {
        for (track in 1..2) {
            val mux = MediaBudget(true, System::nanoTime, 1)
            for (enabled in 1..2) {
                configure(mux, enabled, 1)
                mux.endWrite(checkNotNull(mux.pollLane(enabled, 1)))
                mux.ready(enabled, 1)
            }
            val old = frame(track, 1, 0, 4)
            val current = frame(track, 1, 1, 4)
            mux.offer(old); assertSame(old, mux.pollLane(track, 1)); mux.beginWrite(old)
            mux.offer(current); assertSame(current, mux.pollLane(track, 1)); mux.beginWrite(current)
            val terminal = Wire.control(Wire.STOP, 1, Wire.obj("reason" to "user"))
            mux.finish(terminal, drainStartedMedia = true)
            mux.endWrite(old)
            assertNull(mux.pollLane(0, 1))
            mux.endWrite(current)
            assertSame(terminal, mux.pollLane(0, 1))
        }
    }

    @Test fun staleWriteCannotPublishNewerTrackProgress() {
        for (track in 1..2) {
            val mux = MediaBudget(withVideo = track == 1, withAudio = track == 2)
            configure(mux, track, 1)
            mux.endWrite(checkNotNull(mux.pollLane(track, 1)))
            mux.ready(track, 1)
            val old = frame(track, 1, 0, 4)
            val current = frame(track, 1, 1, 4)
            mux.offer(old); assertSame(old, mux.pollLane(track, 1)); mux.beginWrite(old)
            mux.offer(current); assertSame(current, mux.pollLane(track, 1)); mux.beginWrite(current)
            mux.markForwarded(old)
            assertFalse(mux.allForwarding())
            mux.markForwarded(current)
            assertTrue(mux.allForwarding())
            mux.endWrite(current)
        }
    }

    @Test fun configurationBytePressureIsIsolatedFromOtherTrackAndControl() {
        for (blockedTrack in 1..2) {
            val mux = MediaBudget(true, System::nanoTime, 1)
            fun largeConfig(generation: Int) = Wire.config(1, blockedTrack, generation,
                Wire.obj("codec" to if (blockedTrack == 1) "h264" else "opus", "padding" to "x".repeat(65_000)))
            repeat(4) { mux.offer(largeConfig(it + 1)) }
            val failure = assertThrows(SenderCongestionException::class.java) {
                mux.offer(largeConfig(5))
            }.snapshot
            assertEquals(SenderLimit.CONTROL_BYTES, failure.limit)

            val other = if (blockedTrack == 1) 2 else 1
            configure(mux, other, 1)
            val ping = Wire.control(Wire.PING, 1, Wire.obj("nonce" to 1))
            mux.offer(ping)
            assertSame(ping, mux.pollLane(0, 1))
            assertEquals(other, mux.pollLane(other, 1)?.track)
        }
    }

    @Test fun controlQueuePressureDoesNotConsumeConfigurationCapacity() {
        val mux = MediaBudget(true, System::nanoTime, 1)
        repeat(64) { mux.offer(Wire.control(Wire.PING, 1, Wire.obj("nonce" to it))) }
        val failure = assertThrows(SenderCongestionException::class.java) {
            mux.offer(Wire.control(Wire.PING, 1, Wire.obj("nonce" to 64)))
        }.snapshot
        assertEquals(SenderLimit.CONTROL_COUNT, failure.limit)
        for (track in 1..2) {
            configure(mux, track, 1)
            assertEquals(track, mux.pollLane(track, 1)?.track)
        }
    }

    @Test fun restartWaitsForPreviousVideoReadinessAndWritesWithoutBlockingAudio() {
        val mux = MediaBudget(true, System::nanoTime, 1_000_000L)
        configure(mux, 1, 1); configure(mux, 2, 1)
        mux.poll(1); mux.endWrite(); mux.poll(1); mux.endWrite()
        mux.ready(2, 1)
        val old = frame(1, 1, 1_000_000, 187755)
        mux.offer(old)
        val executor = Executors.newSingleThreadExecutor()
        val waiting = CountDownLatch(1)
        try {
            val drained = executor.submit { waiting.countDown(); mux.awaitVideoDrain() }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            assertNull(mux.poll(1))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { drained.get(20, TimeUnit.MILLISECONDS) }
            mux.ready(1, 1)
            assertSame(old, mux.poll(1))
            assertThrows(java.util.concurrent.TimeoutException::class.java) { drained.get(20, TimeUnit.MILLISECONDS) }
            mux.beginWrite(old)
            assertThrows(java.util.concurrent.TimeoutException::class.java) { drained.get(20, TimeUnit.MILLISECONDS) }
            mux.endWrite()
            drained.get(2, TimeUnit.SECONDS)

            val audio = frame(2, 1, 1_000_000, 4)
            mux.offer(audio)
            mux.awaitVideoDrain()
            assertSame(audio, mux.poll(1)); mux.endWrite()
            configure(mux, 1, 2); mux.offer(frame(1, 2, 1_726_606, 88074))
            assertEquals(0L, mux.queuedSpanUs(1))
            assertEquals(88074, mux.queuedBytes())
            assertEquals(2, mux.poll(1)?.generation); mux.endWrite()
            assertNull(mux.poll(1)); mux.ready(1, 2)
            assertEquals(1_726_606L, mux.poll(1)?.pts)
        } finally { executor.shutdownNow() }
    }
    @Test fun rotationGapStillCountsTowardTheUnchangedWholeTrackSpanLimitWithoutADrain() {
        val mux = MediaBudget(false, System::nanoTime, 1_000_000L)
        configure(mux, 1, 1); mux.poll(1); mux.ready(1, 1)
        val old = frame(1, 1, 1_000_000, 187755)
        val resumed = frame(1, 2, 1_726_606, 88074)
        mux.offer(old); configure(mux, 1, 2)
        val error = assertThrows(SenderCongestionException::class.java) { mux.offer(resumed) }
        assertEquals(SenderLimit.PTS_SPAN, error.snapshot.limit)
        assertEquals(726_606L, error.snapshot.attemptedSpanUs)
        assertEquals(187755, mux.queuedBytes())
        assertSame(old, mux.poll(1))
        assertEquals(2, mux.poll(1)?.generation)
        assertNull(mux.poll(1))
        mux.ready(1, 2)
        mux.offer(resumed)
        assertEquals(0L, mux.queuedSpanUs(1))
    }
    @Test fun stoppingWakesAnEncoderRestartWaitingForReadiness() {
        val mux = MediaBudget(false)
        configure(mux, 1, 1); mux.poll(1); mux.endWrite()
        val executor = Executors.newSingleThreadExecutor()
        val waiting = CountDownLatch(1)
        try {
            val drained = executor.submit { waiting.countDown(); mux.awaitVideoDrain() }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            mux.finish(Wire.control(Wire.SESSION_END, 1, Wire.obj("reason" to "test")))
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                drained.get(2, TimeUnit.SECONDS)
            }
            assertTrue(error.cause is SessionCancelledException)
        } finally { executor.shutdownNow() }
    }
    @Test fun stopCannotMissRestartWaiterBetweenReadinessCheckAndWait() {
        val mux = MediaBudget(false)
        configure(mux, 1, 1); mux.poll(1); mux.endWrite()
        val checked = CountDownLatch(1)
        val release = CountDownLatch(1)
        mux.beforeVideoDrainWaitForTest = {
            checked.countDown()
            check(release.await(2, TimeUnit.SECONDS))
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val drained = executor.submit { mux.awaitVideoDrain() }
            assertTrue(checked.await(2, TimeUnit.SECONDS))
            mux.finish(Wire.control(Wire.SESSION_END, 1, Wire.obj("reason" to "test")))
            release.countDown()
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                drained.get(2, TimeUnit.SECONDS)
            }
            assertTrue(error.cause is SessionCancelledException)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
    @Test fun encoderRestartDrainFailsExplicitlyAfterTenSecondsWithoutDiscardingMedia() {
        val mux = MediaBudget(false)
        configure(mux, 1, 1); mux.poll(1); mux.endWrite(); mux.ready(1, 1)
        val old = frame(1, 1, 1_000_000, 10)
        mux.offer(old)
        val started = System.nanoTime()
        val error = assertThrows(IOException::class.java) { mux.awaitVideoDrain() }
        assertTrue(System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(10))
        assertTrue(error.message!!.startsWith("CONGESTION:"))
        assertEquals(10, mux.queuedBytes())
        assertSame(old, mux.poll(1))
    }
    @Test fun interruptingAnEncoderRestartPreservesQueuedMedia() {
        val mux = MediaBudget(false)
        configure(mux, 1, 1); mux.poll(1); mux.endWrite(); mux.ready(1, 1)
        val old = frame(1, 1, 1_000_000, 10)
        mux.offer(old)
        val waiting = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val thread = Thread {
            waiting.countDown()
            try { mux.awaitVideoDrain() }
            catch (e: InterruptedException) { interrupted.countDown() }
        }
        thread.start()
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            thread.interrupt()
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertSame(old, mux.poll(1))
            assertEquals(0, mux.queuedBytes())
        } finally { thread.interrupt(); thread.join(2000) }
    }
    @Test fun controlsPrioritizedAndBounded() {
        val mux = MediaBudget(false)
        repeat(64) { mux.offer(Wire.control(Wire.PING, 1, Wire.obj("nonce" to it))) }
        assertThrows(IOException::class.java) { mux.offer(Wire.control(Wire.PING, 1, Wire.obj("nonce" to 65))) }
        assertEquals(Wire.PING, mux.poll(1)?.type)
    }

    @Test fun oldReadyCannotEraseNextGenerationDeadline() {
        var time = 1L
        val mux = MediaBudget(false) { time }
        configure(mux, 1, 1); configure(mux, 1, 2)
        assertEquals(1, mux.poll(1)?.generation)
        mux.ready(1, 1)
        assertEquals(2, mux.poll(1)?.generation)
        time += 9_999_999_999L
        assertNull(mux.expiredTrack())
        time++
        assertEquals(1, mux.expiredTrack())
        assertThrows(IOException::class.java) { mux.ready(1, 1) }
        assertEquals(1, mux.expiredTrack())
        mux.ready(1, 2)
        assertNull(mux.expiredTrack())
    }

    @Test fun audioReadinessDoesNotClearVideoRestartDeadline() {
        var time = 1L
        val mux = MediaBudget(true) { time }
        configure(mux, 1, 1); configure(mux, 2, 1)
        mux.poll(1); mux.poll(1); mux.ready(1, 1); mux.ready(2, 1)
        configure(mux, 1, 2); mux.poll(1)
        mux.offer(frame(2, 1, 100, 3))
        assertEquals(2, mux.poll(1)?.track)
        time += 10_000_000_000L
        assertEquals(1, mux.expiredTrack())
    }

    @Test fun wakingConcurrentConfigWriterRetainsItsNewDeadline() {
        val time = AtomicLong(1)
        val mux = MediaBudget(false, time::get)
        configure(mux, 1, 1); configure(mux, 1, 2)
        mux.poll(1)
        val waiting = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val nextConfig = executor.submit<Wire.Message?> { waiting.countDown(); mux.poll(2000) }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            mux.ready(1, 1)
            assertEquals(2, nextConfig.get(2, TimeUnit.SECONDS)?.generation)
            time.addAndGet(10_000_000_000L)
            assertEquals(1, mux.expiredTrack())
        } finally { executor.shutdownNow() }
    }

    @Test fun readinessWakeIsPublishedAfterLaneLockIsReleased() {
        val time = AtomicLong(1)
        val mux = MediaBudget(false, time::get)
        configure(mux, 1, 1); configure(mux, 1, 2)
        assertEquals(1, mux.poll(1)?.generation)
        val signalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        mux.afterLaneSignalForTest = {
            if (Thread.currentThread().name == "blocked-ready") {
                signalled.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            val readiness = executor.submit {
                Thread.currentThread().name = "blocked-ready"
                mux.ready(1, 1)
            }
            assertTrue(signalled.await(2, TimeUnit.SECONDS))
            val nextConfig = executor.submit<Wire.Message?> {
                waiting.countDown()
                mux.poll(2000)
            }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            release.countDown()
            readiness.get(2, TimeUnit.SECONDS)
            assertEquals(2, nextConfig.get(2, TimeUnit.SECONDS)?.generation)
            time.addAndGet(10_000_000_000L)
            assertEquals(1, mux.expiredTrack())
        } finally {
            release.countDown()
            mux.afterLaneSignalForTest = null
            executor.shutdownNow()
        }
    }
}
