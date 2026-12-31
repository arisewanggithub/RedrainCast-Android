package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.StrictJson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SessionTelemetrySessionTest {
    @Test fun delayedQueuePublisherCannotWriteIntoReplacementOwner() {
        val old = ReceiverTelemetrySession({ true })
        val replacement = ReceiverTelemetrySession({ true })
        try {
            TelemetryRegistry.beginReceiver(13991, old)
            val publisher = checkNotNull(TelemetryRegistry.receiverQueuePublisher(13991))
            TelemetryRegistry.beginReceiver(13991, replacement)
            publisher.publish(2, 1, 1, 10, 0, null, 48, 1000, 100)
            TelemetryRegistry.end("receiver", replacement)
            val deadline = System.nanoTime() + 1_000_000_000L
            val batch = SessionTelemetryProtocol.parse(checkNotNull(replacement.requestFinal(true, deadline)).payload)
            assertTrue(batch.state.none { it.kind == TelemetryRow.EVIDENCE_KIND &&
                it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal })
        } finally {
            TelemetryRegistry.end("receiver", replacement)
            old.requestFinal(false, System.nanoTime() + 1_000_000_000L)
            replacement.requestFinal(false, System.nanoTime() + 1_000_000_000L)
        }
    }

    @Test fun retiredSenderDoesNotMutatePreviouslyPublishedQueueState() {
        val finished = CountDownLatch(1)
        val sender = SenderTelemetrySession(false, {}, storageExecutor = Executor { it.run() },
            onFinished = finished::countDown)
        val state = SenderQueueState(2)
        fun update(generation: Int) = sender.senderQueueState(state, generation, 1, 10, 0,
            20, 0, true, false, 0, -1, -1, 0, 100)
        update(1)
        val before = checkNotNull(state.row(50))
        assertTrue(sender.finish())
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        update(2)
        assertEquals(before, state.row(50))
    }

    private class ManualWorker : ScheduledThreadPoolExecutor(1, { action ->
        Thread(action, "telemetry-test").apply { isDaemon = true }
    }) {
        private lateinit var periodic: Runnable

        override fun scheduleWithFixedDelay(
            command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit
        ): ScheduledFuture<*> {
            periodic = command
            return super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS)
        }

        fun tick() {
            submit(periodic).get(2, TimeUnit.SECONDS)
        }
    }

    private fun row(value: Long) = TelemetryRow(1, DiagnosticStage.PRESSURE.ordinal, 1, 1, 1, value, listOf(0, 0, 0, 0, 1))
    private fun failure(value: Long) = TelemetryRow(1, DiagnosticStage.FAILED.ordinal, 1, 1, 1, value, listOf(0, 0, 0, 0, 1))
    private fun await(latch: CountDownLatch) = assertTrue(latch.await(2, TimeUnit.SECONDS))
    private val direct = Executor { it.run() }

    @Test fun peerAndTerminalAdmissionDoNotWaitForLifecycleGate() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val sender = SenderTelemetrySession(true, {}, worker = worker, storageExecutor = direct,
            onFinished = finished::countDown)
        val reader = Executors.newSingleThreadExecutor()
        val gate = SenderTelemetrySession::class.java.getDeclaredField("gate").apply {
            isAccessible = true
        }.get(sender)
        try {
            val payload = SessionTelemetryCollector { 1 }.publish(final = true)
            synchronized(gate) {
                assertTrue(reader.submit<Boolean> { sender.acceptPeer(payload) }.get(2, TimeUnit.SECONDS))
                assertTrue(reader.submit<Boolean> { sender.terminal(1, true) }.get(2, TimeUnit.SECONDS))
            }
            assertFalse(sender.acceptPeer(payload))
            assertTrue(sender.finish())
            await(finished)
        } finally {
            reader.shutdownNow()
            sender.finish()
            worker.shutdownNow()
        }
    }

    @Test fun peerTickDrainsWithoutAdmissionSchedulingAndRejectsOlderSequences() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = { 1 }, worker = worker,
            storageExecutor = direct, onFinished = finished::countDown)
        try {
            val peer = SessionTelemetryCollector { 1 }
            peer.event(row(42), pressure = true)
            val first = peer.publish()
            val second = peer.publish()
            assertTrue(sender.acceptPeer(second))
            second.fill(0)
            assertFalse(sender.acceptPeer(first))
            worker.tick()
            assertEquals(1, writes.size)
            assertEquals("1", StrictJson.decode(writes.single()).getJSONObject("receiver")
                .getString("missingPublications"))
            assertTrue(sender.acceptPeer(peer.publish(final = true)))
            assertTrue(sender.terminal(3, true))
            assertFalse(sender.terminal(3, true))
            assertTrue(sender.finish())
            await(finished)
            assertTrue(StrictJson.decode(writes.last()).getBoolean("receiverComplete"))
        } finally {
            sender.finish()
            worker.shutdownNow()
        }
    }

    @Test fun retirementDrainsPreviouslyAdmittedPeerAndRejectsLateInput() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val reader = Executors.newSingleThreadExecutor { action -> Thread(action, "telemetry-test-reader") }
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = {
            if (Thread.currentThread().name == "telemetry-test-reader") {
                entered.countDown()
                release.await()
            }
            1
        }, worker = worker, storageExecutor = direct, onFinished = finished::countDown)
        try {
            val peer = SessionTelemetryCollector { 1 }.apply { event(row(42), pressure = true) }
            val payload = peer.publish(final = true)
            val result = reader.submit<Boolean> { sender.acceptPeer(payload) }
            await(entered)
            assertTrue(sender.terminal(1, true))
            assertTrue(sender.finish())
            assertFalse(sender.acceptPeer(payload))
            release.countDown()
            assertTrue(result.get(2, TimeUnit.SECONDS))
            await(finished)
            val report = StrictJson.decode(writes.last())
            assertTrue(report.getBoolean("final"))
            assertTrue(report.getBoolean("receiverComplete"))
            val blocks = report.getJSONObject("receiver").getJSONArray("blocks")
            val final = SessionTelemetryProtocol.parse(blocks.getJSONArray(blocks.length() - 1)
                .getJSONObject(1).toString().toByteArray(), "receiver")
            assertTrue(final.final)
            assertEquals(42L, final.firstPressure?.value)
            val exported = org.json.JSONObject(IncidentSummary.export(report.toString()))
            assertTrue(exported.getBoolean("receiverComplete"))
            assertEquals(blocks.toString(), exported.getJSONObject("receiver").getJSONArray("blocks").toString())
        } finally {
            release.countDown()
            reader.shutdownNow()
            sender.finish()
            worker.shutdownNow()
        }
    }

    @Test fun terminalFencesNewPeersWhileWaitingForInFlightPeerPublication() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val reader = Executors.newSingleThreadExecutor { action -> Thread(action, "telemetry-test-reader") }
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = {
            if (Thread.currentThread().name == "telemetry-test-reader") {
                entered.countDown()
                release.await()
            }
            1
        }, worker = worker, storageExecutor = direct, onFinished = finished::countDown)
        try {
            val peer = SessionTelemetryCollector { 1 }
            val final = peer.publish(final = true)
            val result = reader.submit<Boolean> { sender.acceptPeer(final) }
            await(entered)
            assertTrue(sender.terminal(1, true, outcome = failure(77), failure = true))
            assertFalse(sender.terminal(1, true))
            assertFalse(sender.acceptPeer(final))
            worker.tick()
            assertTrue(writes.isEmpty())
            release.countDown()
            assertTrue(result.get(2, TimeUnit.SECONDS))
            assertTrue(sender.finish())
            await(finished)
            val report = StrictJson.decode(writes.last())
            assertTrue(report.getBoolean("receiverComplete"))
            val blocks = report.getJSONObject("sender").getJSONArray("blocks")
            val batch = blocks.getJSONArray(blocks.length() - 1).getJSONObject(1)
            assertEquals("77", batch.getJSONArray("firstFailure").getString(5))
        } finally {
            release.countDown()
            reader.shutdownNow()
            sender.finish()
            worker.shutdownNow()
        }
    }

    @Test fun peerResumingAfterFinalQuiescenceFailureIsNotAccepted() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failures = AtomicLong()
        val reader = Executors.newSingleThreadExecutor { action -> Thread(action, "telemetry-test-reader") }
        val sender = SenderTelemetrySession(true, {}, failed = { failures.incrementAndGet() }, clock = {
            if (Thread.currentThread().name == "telemetry-test-reader") {
                entered.countDown()
                release.await()
            }
            1
        }, worker = worker, storageExecutor = direct, onFinished = finished::countDown)
        try {
            val payload = SessionTelemetryCollector { 1 }.publish()
            val result = reader.submit<Boolean> { sender.acceptPeer(payload) }
            await(entered)
            assertTrue(sender.finish())
            await(finished)
            assertEquals(1L, failures.get())
            assertNull(sender.peerStagingDropped())
            release.countDown()
            assertFalse(result.get(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            reader.shutdownNow()
            sender.finish()
            worker.shutdownNow()
        }
    }

    @Test fun peerWorkerFailureFencesAdmissionAndReportsUnknownLoss() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val failures = AtomicLong()
        val sender = SenderTelemetrySession(true, {}, failed = { failures.incrementAndGet() },
            clock = { -1 }, worker = worker, storageExecutor = direct, onFinished = finished::countDown)
        try {
            val peer = SessionTelemetryCollector { 1 }
            assertTrue(sender.acceptPeer(peer.publish()))
            worker.tick()
            assertEquals(1L, failures.get())
            assertNull(sender.peerStagingDropped())
            assertFalse(sender.acceptPeer(peer.publish()))
            assertFalse(sender.terminal(null, true))
            assertTrue(sender.finish())
            await(finished)
        } finally {
            sender.finish()
            worker.shutdownNow()
        }
    }

    @Test fun receiverRetainsCutoffOnlyInFinalAndTreatsMissingAsUnknown() {
        val worker = ManualWorker()
        val offered = ArrayList<ByteArray>()
        val receiver = ReceiverTelemetrySession({ offered.add(it); true }, worker = worker)
        worker.tick()
        assertNull(SessionTelemetryProtocol.parse(offered.single(), "receiver").controlRetirementLoss)
        assertTrue(receiver.setControlRetirementLoss(2, 3, 4))
        assertFalse(receiver.setControlRetirementLoss(5, 6, 7))
        val final = checkNotNull(receiver.requestFinal(true, System.nanoTime() + 1_000_000_000))
        assertEquals(ControlRetirementLoss(2, 3, 4),
            SessionTelemetryProtocol.parse(final.payload, "receiver").controlRetirementLoss)
        assertFalse(receiver.setControlRetirementLoss(1, 1, 1))
    }

    @Test fun registryPreservesVideoAndAudioTransportSamplesInSameInterval() {
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(false, { writes.add(it) }, storageExecutor = direct,
            onFinished = finished::countDown)
        TelemetryRegistry.beginSender(811, sender)
        try {
            TelemetryRegistry.video("sender", 811, 1, DiagnosticVideoStage.QUEUE_REMOVED, 100, 10)
            TelemetryRegistry.observe("sender", 811, DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.COMPLETE,
                2, 1, 7, 200, 20, -1, DiagnosticReason.NONE, DiagnosticPoint.WRITE)
            TelemetryRegistry.event("sender", 811, DiagnosticKind.RECOVERY.ordinal + 1,
                DiagnosticStage.PRESSURE.ordinal, 1, 1, detail = listOf(0, 0, 0, 0, 1), pressure = true)
            assertTrue(sender.finish())
            await(finished)
            val blocks = StrictJson.decode(writes.last()).getJSONObject("sender").getJSONArray("blocks")
            val batch = SessionTelemetryProtocol.parse(blocks.getJSONArray(blocks.length() - 1)
                .getJSONObject(1).toString().toByteArray())
            assertTrue(batch.state.any { it.kind == 0 &&
                it.stage == DiagnosticVideoStage.QUEUE_REMOVED.ordinal && it.value == 100L })
            assertTrue(batch.state.any { it.kind == DiagnosticKind.AUDIO_TRANSPORT.ordinal + 1 &&
                it.track == 2 && it.value == 200L && it.detail[3] == DiagnosticPoint.WRITE.ordinal.toLong() })
        } finally {
            TelemetryRegistry.end("sender", sender)
            sender.finish()
        }
    }

    @Test fun transportOperationSurvivesWithoutRemoteCapture() {
        val receiver = ReceiverTelemetrySession({ true })
        TelemetryRegistry.beginReceiver(13992, receiver)
        try {
            val operations = TelemetryRegistry.operationIds.transport("receiver", 13992, includeAudio = true)
            assertTrue(operations.audio > 0)
            assertTrue(operations.health > operations.audio)
            PassiveObservations.observe("receiver", 13992, DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.BEGIN,
                2, 0, operations.audio, point = DiagnosticPoint.READ)
            val final = checkNotNull(receiver.requestFinal(true, System.nanoTime() + 1_000_000_000L))
            val batch = SessionTelemetryProtocol.parse(final.payload, "receiver")
            assertTrue(batch.state.any { it.kind == DiagnosticKind.AUDIO_TRANSPORT.ordinal + 1 &&
                it.stage == DiagnosticStage.BEGIN.ordinal && it.track == 2 && it.detail[4] == operations.audio })
        } finally {
            TelemetryRegistry.end("receiver", receiver)
            receiver.requestFinal(false, System.nanoTime() + 1_000_000_000L)
        }
    }

    @Test fun receiverPublishesBoundedAndAccountsUnsentBeforeFinal() {
        val now = AtomicLong(1)
        val worker = ManualWorker()
        val offered = ArrayList<ByteArray>()
        val receiver = ReceiverTelemetrySession({ bytes ->
            offered.add(bytes)
            offered.size != 1
        }, clock = now::get, worker = worker)
        receiver.state(0, row(5))
        repeat(128) { receiver.event(row(it.toLong())) }
        receiver.event(row(999), pressure = true)
        worker.tick()
        receiver.publicationUnsent()
        worker.tick()
        assertEquals(2, offered.size)
        assertTrue(offered.all { it.size <= SessionTelemetryProtocol.MAX_BATCH_BYTES })
        val periodic = SessionTelemetryProtocol.parse(offered.last())
        assertEquals(2, periodic.unsent)
        assertEquals(999, periodic.firstPressure!!.value)
        assertTrue(periodic.dropped > 0)
        val final = receiver.requestFinal(false, 1_000_000_001)!!
        assertEquals(3, final.sequence)
        assertFalse(final.cleanupSucceeded)
        assertTrue(SessionTelemetryProtocol.parse(final.payload).final)
        assertNull(receiver.requestFinal(true, 1_000_000_001))
        receiver.event(failure(1000), failure = true)
        assertNull(SessionTelemetryProtocol.parse(final.payload).firstFailure)
    }

    @Test fun blockedSubscriberDoesNotBlockFaultProducersOrRetirement() {
        val worker = ManualWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val receiver = ReceiverTelemetrySession({
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            false
        }, worker = worker)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val publishing = executor.submit { worker.tick() }
            await(entered)
            executor.submit {
                repeat(130) { receiver.event(row(it.toLong())) }
                receiver.event(row(999), pressure = true)
            }.get(2, TimeUnit.SECONDS)
            release.countDown()
            publishing.get(2, TimeUnit.SECONDS)
            val final = checkNotNull(receiver.requestFinal(true, System.nanoTime() + 1_000_000_000))
            val batch = SessionTelemetryProtocol.parse(final.payload)
            assertEquals(999L, batch.firstPressure!!.value)
            assertTrue(batch.dropped > 0)
            assertEquals(1L, batch.unsent)
            receiver.event(row(1000), pressure = true)
            assertNull(receiver.requestFinal(true, System.nanoTime() + 1_000_000_000))
        } finally {
            release.countDown()
            executor.shutdownNow()
            worker.shutdownNow()
        }
    }

    @Test fun senderDoesNotPublishFinalWhileAnAdmittedProducerIsStillActive() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val detail = object : AbstractList<Long>() {
            override val size = 5
            override fun get(index: Int): Long {
                if (block.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                return if (index == 4) 1 else 0
            }
        }
        val pressure = row(9).copy(detail = detail)
        val writes = ArrayList<ByteArray>()
        val failures = ArrayList<Exception>()
        val sender = SenderTelemetrySession(false, { writes.add(it) }, failed = { failures.add(it) },
            storageExecutor = direct, onFinished = finished::countDown)
        val executor = Executors.newSingleThreadExecutor()
        try {
            block.set(true)
            val producer = executor.submit { sender.event(pressure, pressure = true) }
            await(entered)
            assertTrue(sender.finish())
            await(finished)
            assertTrue(writes.isEmpty())
            assertTrue(failures.any { it.message == "Telemetry producer still active at finish" })
            release.countDown()
            producer.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
            sender.finish()
        }
    }

    @Test fun receiverSkipsUnstartedFinalWhenPreparationDeadlineExpires() {
        val worker = ManualWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val receiver = ReceiverTelemetrySession({ fail("unexpected telemetry"); true }, worker = worker)
        worker.execute {
            entered.countDown()
            release.await()
        }
        try {
            await(entered)
            val result = receiver.requestFinalResult(true, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20))
            assertNull(result.batch)
            assertEquals(ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT, result.reason)
            assertEquals(ReceiverTelemetrySession.PreparationPhase.QUEUED, result.phase)
            assertEquals(0, result.activeProducers)
        } finally {
            release.countDown()
            worker.shutdown()
        }
    }

    @Test fun receiverReportsPublishingPhaseWhenFinalPreparationTimesOut() {
        val entered = CountDownLatch(1)
        val receiver = ReceiverTelemetrySession({ true }, beforeFinal = {
            entered.countDown()
            CountDownLatch(1).await()
        })
        val result = receiver.requestFinalResult(true, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100))
        assertEquals(0, entered.count)
        assertEquals(ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT, result.reason)
        assertEquals(ReceiverTelemetrySession.PreparationPhase.PUBLISHING, result.phase)
        assertTrue(result.elapsedNs > 0)
    }

    @Test fun normalAndUnsupportedCastWritesNothingAndRejectsLateInput() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(false, { writes.add(it) }, clock = { 1 }, worker = worker,
            storageExecutor = direct, onFinished = finished::countDown)
        assertFalse(sender.acceptPeer(SessionTelemetryCollector { 1 }.publish()))
        sender.state(0, row(4))
        worker.tick()
        assertTrue(sender.finish())
        await(finished)
        assertTrue(writes.isEmpty())
        assertFalse(sender.finish())
        assertFalse(sender.terminal(null, true))
    }

    @Test fun stagedOverflowPreservesCumulativeCauseAndFinalWithExplicitGap() {
        val worker = ManualWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = { 1 }, worker = worker,
            storageExecutor = direct, onFinished = finished::countDown)
        worker.execute { entered.countDown(); release.await() }
        try {
            await(entered)
            val peer = SessionTelemetryCollector { 1 }
            peer.event(row(42), pressure = true)
            assertTrue(sender.acceptPeer(peer.publish()))
            assertTrue(sender.acceptPeer(peer.publish()))
            assertTrue(sender.acceptPeer(peer.publish(final = true)))
            assertEquals(1L, sender.peerStagingDropped())
            assertFalse(sender.acceptPeer(peer.publish()))
            assertTrue(sender.terminal(3, true))
            assertTrue(sender.finish())
        } finally {
            release.countDown()
        }
        await(finished)
        assertEquals(1, writes.size)
        assertTrue(writes.single().size <= TelemetryReport.MAX_BYTES)
        val report = StrictJson.decode(writes.single())
        assertTrue(report.getBoolean("final"))
        assertTrue(report.getBoolean("receiverComplete"))
        val receiver = report.getJSONObject("receiver")
        assertEquals("1", receiver.getString("missingPublications"))
        val blocks = receiver.getJSONArray("blocks")
        assertEquals("42", blocks.getJSONArray(0).getJSONObject(1)
            .getJSONArray("firstPressure").getString(5))
    }

    @Test fun revisionsCloseWindowAndCleanupFailureIsIncomplete() {
        val now = AtomicLong(1)
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = now::get, worker = worker,
            storageExecutor = direct, onFinished = finished::countDown)
        sender.event(row(7), pressure = true)
        worker.tick()
        now.set(10_000_000_001L)
        worker.tick()
        assertEquals(2, writes.size)
        assertFalse(StrictJson.decode(writes[0]).getBoolean("windowClosed"))
        assertTrue(StrictJson.decode(writes[1]).getBoolean("windowClosed"))
        val peer = SessionTelemetryCollector(now::get)
        assertTrue(sender.acceptPeer(peer.publish(final = true)))
        assertTrue(sender.terminal(1, false))
        assertTrue(sender.finish())
        await(finished)
        assertEquals(3, writes.size)
        val report = StrictJson.decode(writes.last())
        assertTrue(report.getBoolean("final"))
        assertFalse(report.getBoolean("receiverComplete"))
        assertFalse(report.getJSONObject("receiver").getBoolean("cleanupSucceeded"))
    }

    @Test fun cleanupFailureAloneTriggersReportAndInvalidPeerIsRejected() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = { 1 }, worker = worker,
            storageExecutor = direct, onFinished = finished::countDown)
        assertThrows(ProtocolException::class.java) { sender.acceptPeer(ByteArray(8193)) }
        assertThrows(ProtocolException::class.java) {
            sender.acceptPeer(byteArrayOf(0xc3.toByte(), 0x28))
        }
        assertTrue(sender.terminal(null, false))
        assertTrue(sender.finish())
        await(finished)
        assertTrue(writes.size in 1..2)
        val report = StrictJson.decode(writes.last())
        assertTrue(report.getBoolean("final"))
        assertFalse(report.getBoolean("receiverComplete"))
    }

    @Test fun terminalFailureOutcomeIsRetainedWithoutAnEarlierTrigger() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val writes = ArrayList<ByteArray>()
        val sender = SenderTelemetrySession(true, { writes.add(it) }, clock = { 1 }, worker = worker,
            storageExecutor = direct, onFinished = finished::countDown)
        assertTrue(sender.terminal(null, true, outcome = failure(77), failure = true))
        assertTrue(sender.finish())
        await(finished)
        val report = StrictJson.decode(writes.last())
        val blocks = report.getJSONObject("sender").getJSONArray("blocks")
        val batch = blocks.getJSONArray(blocks.length() - 1).getJSONObject(1)
        assertEquals("77", batch.getJSONArray("firstFailure").getString(5))
        assertFalse(report.getBoolean("receiverComplete"))
    }
}
