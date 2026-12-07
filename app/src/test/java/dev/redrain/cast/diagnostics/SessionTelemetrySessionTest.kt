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

    @Test fun receiverBridgeValidatesBatchesAndFencesQueuedBatchOnRevocation() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("receiver", 900)
        val permitted = AtomicBoolean(true)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 900, permitted::get,
            setOf("audio.queue"), LiveTrackApplicability("enabled", "enabled"), null, null)
        val requests = java.util.concurrent.LinkedBlockingQueue<org.json.JSONObject>()
        val bridge = SenderLiveDiagnosticBridge(900, permitted::get, { requests.offer(it) })
        try {
            repeat(100) {
                recorder.observe("receiver", 900, DiagnosticKind.AUDIO_QUEUE, DiagnosticStage.ADMITTED)
            }
            bridge.fetch(0, null, 0)
            val request = checkNotNull(requests.poll(2, TimeUnit.SECONDS))
            val result = source.page(0, null, 0)
            val batch = result.getJSONObject("batch")
            val count = batch.getInt("count")
            val response = org.json.JSONObject().put("state", "session-live-diagnostic")
                .put("message", "metadata").put("run", request.getString("run"))
                .put("requestId", request.getString("requestId")).put("result", result)
            batch.put("count", count + 1)
            assertFalse(bridge.accept(response))
            batch.put("count", count)
            assertTrue(bridge.accept(response))
            permitted.set(false)
            assertEquals("SESSION_ENDED",
                assertThrows(DiagnosticError::class.java) { bridge.fetch(0, null, 0) }.code)
        } finally { bridge.close(); source.cleanup() }
    }

    @Test fun receiverBridgeValidatesAndDeliversSummaryCatchupLoss() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("receiver", 901)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 901, { true },
            setOf("audio.queue"), LiveTrackApplicability("enabled", "enabled"), null, null)
        val requests = java.util.concurrent.LinkedBlockingQueue<org.json.JSONObject>()
        val bridge = SenderLiveDiagnosticBridge(901, { true }, { requests.offer(it) })
        try {
            repeat(100) {
                recorder.observe("receiver", 901, DiagnosticKind.AUDIO_QUEUE, DiagnosticStage.ADMITTED)
            }
            now += 5_000_000_000L
            assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
            val request = checkNotNull(requests.poll(2, TimeUnit.SECONDS))
            val result = source.chunk(0, null, 0)
            val response = org.json.JSONObject().put("state", "session-live-diagnostic")
                .put("message", "metadata").put("run", request.getString("run"))
                .put("requestId", request.getString("requestId")).put("result", result)
            val skipped = result.getString("selectionSkipped")
            result.put("selectionSkipped", "9223372036854775807")
            assertFalse(bridge.accept(response))
            result.put("selectionSkipped", skipped)
            assertTrue(bridge.accept(response))
            assertEquals(skipped, bridge.fetch(0, null, 0).getString("selectionSkipped"))
        } finally { bridge.close(); source.cleanup() }
    }

    @Test fun simultaneousPrearmAndCollectorAttachShareOneBridge() {
        val sender = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
        val arm = LiveSenderPrearm()
        val allowed = AtomicBoolean(true)
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled"),
            startCoverage = "prearmed") { null }
        sender.bindLivePrearm(arm)
        try {
            val attempts = (1..2).map {
                val firstCheck = AtomicBoolean(true)
                executor.submit<SenderLiveDiagnosticBridge> {
                    sender.openLiveDiagnostics(937, arm) {
                        if (firstCheck.compareAndSet(true, false)) {
                            barrier.await(3, TimeUnit.SECONDS)
                        }
                        allowed.get()
                    }
                }
            }
            val winner = attempts[0].get(3, TimeUnit.SECONDS)
            assertSame(winner, attempts[1].get(3, TimeUnit.SECONDS))
            allowed.set(false)
            try {
                sender.openLiveDiagnostics(937, arm) { false }
                fail("Revoked collector must not reuse the bridge")
            } catch (error: DiagnosticError) {
                assertEquals("SESSION_ENDED", error.code)
            }
            try {
                sender.openLiveDiagnostics(937, LiveSenderPrearm()) { true }
                fail("A different arm must not reuse the bridge")
            } catch (error: DiagnosticError) {
                assertEquals("SESSION_ENDED", error.code)
            }
        } finally {
            allowed.set(false)
            arm.cancel()
            executor.shutdownNow()
            sender.finish()
        }
    }

    @Test fun prearmDoesNotReuseAnUnrelatedBridge() {
        val sender = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
        val arm = LiveSenderPrearm()
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled"),
            startCoverage = "prearmed") { null }
        sender.bindLivePrearm(arm)
        try {
            sender.openLiveDiagnostics(938) { true }
            try {
                sender.openLiveDiagnostics(938, arm) { true }
                fail("An unarmed bridge must not be reused")
            } catch (error: DiagnosticError) {
                assertEquals("BUSY", error.code)
            }
        } finally {
            arm.cancel()
            sender.finish()
        }
    }

    @Test fun replacementDuringPrearmAttachCannotPublishOldBridge() {
        val sender = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
        val successor = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
        val arm = LiveSenderPrearm()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled"),
            startCoverage = "prearmed") { null }
        sender.bindLivePrearm(arm)
        TelemetryRegistry.beginSender(939, sender)
        try {
            val handle = checkNotNull(TelemetryRegistry.liveSession(arm) { arm.owner.get() })
            val attempt = executor.submit<String> {
                try {
                    sender.openLiveDiagnostics(939, arm) {
                        entered.countDown()
                        release.await(3, TimeUnit.SECONDS)
                        handle.current()
                    }
                    "unexpected"
                } catch (error: DiagnosticError) { error.code }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            TelemetryRegistry.beginSender(940, successor)
            release.countDown()
            assertEquals("SESSION_ENDED", attempt.get(3, TimeUnit.SECONDS))
            assertFalse(handle.current())
            assertFalse(sender.liveDiagnosticsCurrent())
        } finally {
            release.countDown()
            arm.cancel()
            executor.shutdownNow()
            TelemetryRegistry.end("sender", sender)
            TelemetryRegistry.end("sender", successor)
            sender.finish()
            successor.finish()
        }
    }

    @Test fun prearmAttachFinishingAfterRetirementPreservesOnlyAuthorizedTail() {
        for (outcome in listOf("retained", "revoked", "replaced")) {
            val sender = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
            val successor = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
            val arm = LiveSenderPrearm()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val tailClosed = CountDownLatch(1)
            val checks = java.util.concurrent.atomic.AtomicInteger()
            val executor = Executors.newSingleThreadExecutor()
            sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled"),
                startCoverage = "prearmed") { null }
            sender.bindLivePrearm(arm)
            TelemetryRegistry.beginSender(942, sender)
            try {
                val handle = checkNotNull(TelemetryRegistry.liveSession(arm) { arm.owner.get() })
                val opening = executor.submit<SenderLiveDiagnosticBridge> {
                    sender.openLiveDiagnostics(942, arm) {
                        if (checks.incrementAndGet() == 2) {
                            entered.countDown()
                            release.await(3, TimeUnit.SECONDS)
                        }
                        handle.current()
                    }
                }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                val winner = handle.openRecords(arm)
                assertTrue(sender.installLiveTail { tailClosed.countDown() })
                TelemetryRegistry.end("sender", sender)
                sender.finish()
                when (outcome) {
                    "revoked" -> arm.cancel()
                    "replaced" -> TelemetryRegistry.beginSender(943, successor)
                }
                release.countDown()
                if (outcome == "retained") {
                    assertSame(winner, opening.get(3, TimeUnit.SECONDS))
                    assertTrue(handle.current())
                    assertEquals(1L, tailClosed.count)
                    handle.closeRecords(winner)
                    assertEquals(0L, tailClosed.count)
                } else {
                    try {
                        opening.get(3, TimeUnit.SECONDS)
                        fail("$outcome must fence the opening")
                    } catch (error: java.util.concurrent.ExecutionException) {
                        assertEquals("SESSION_ENDED", (error.cause as DiagnosticError).code)
                    }
                    assertFalse(handle.current())
                }
            } finally {
                release.countDown()
                arm.cancel()
                executor.shutdownNow()
                TelemetryRegistry.end("sender", sender)
                TelemetryRegistry.end("sender", successor)
                sender.finish()
                successor.finish()
            }
        }
    }

    @Test fun receiverTailDeliversAcceptedChunkAndHonorsCancellation() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("receiver", 901)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 901, { true },
            setOf("session"), LiveTrackApplicability("disabled", "disabled"), null, null)
        recorder.observe("receiver", 901, DiagnosticKind.SESSION, DiagnosticStage.ADMITTED)
        val permitted = AtomicBoolean(true)
        val requests = java.util.concurrent.LinkedBlockingQueue<org.json.JSONObject>()
        val bridge = SenderLiveDiagnosticBridge(901, permitted::get, { requests.offer(it) })
        try {
            assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
            val request = checkNotNull(requests.poll(2, TimeUnit.SECONDS))
            val response = org.json.JSONObject().put("state", "session-live-diagnostic")
                .put("message", "metadata").put("run", request.getString("run"))
                .put("requestId", request.getString("requestId")).put("result", source.chunk(0, null, 0))
            assertTrue(bridge.accept(response))
            assertEquals("available", bridge.fetch(0, null, 0).getString("status"))
            assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
            val next = checkNotNull(requests.poll(2, TimeUnit.SECONDS))
            response.put("requestId", next.getString("requestId"))
            assertTrue(bridge.accept(response))
            permitted.set(false)
            try { bridge.fetch(0, null, 0); fail("Cancelled tail must not be delivered") }
            catch (error: DiagnosticError) { assertEquals("SESSION_ENDED", error.code) }
        } finally { bridge.close(); source.cleanup() }
    }

    @Test fun unavailableReceiverPrearmIsReportedWithoutRetiringSender() {
        val sender = SenderTelemetrySession(true, {}, storageExecutor = Executor { it.run() })
        try {
            sender.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled"),
                startCoverage = "unavailable") { null }
            try {
                sender.openLiveDiagnostics(8) { true }
                fail("Unavailable receiver prearm must not silently attach late")
            } catch (error: DiagnosticError) {
                assertEquals("PREARM_UNAVAILABLE", error.code)
            }
            assertTrue(sender.liveActive())
        } finally { sender.finish() }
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

    @Test fun liveReceiverSnapshotsAreBoundedAndFencedToExactSenderOwner() {
        val worker = ManualWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val allowed = AtomicBoolean(true)
        val sender = SenderTelemetrySession(true, {}, worker = worker, storageExecutor = direct,
            onFinished = finished::countDown)
        val replacement = SenderTelemetrySession(true, {}, storageExecutor = direct)
        worker.execute { entered.countDown(); release.await() }
        TelemetryRegistry.beginSender(811, sender)
        try {
            await(entered)
            val handle = checkNotNull(TelemetryRegistry.liveReceiver(811, allowed::get))
            assertNull(TelemetryRegistry.liveReceiver(812, allowed::get))
            assertNull(handle.latest(0))
            val peer = SessionTelemetryCollector { 1 }
            val first = peer.publish()
            assertTrue(sender.acceptPeer(first))
            assertFalse(sender.acceptPeer(first))
            assertTrue(sender.acceptPeer(peer.publish()))
            assertTrue(sender.acceptPeer(peer.publish()))
            val latest = checkNotNull(handle.latest(1))
            assertEquals(3L, latest.sequence)
            assertEquals(1L, latest.sequenceGap)
            assertEquals(1L, latest.stagingDropped)
            assertTrue(latest.payload.size <= SessionTelemetryProtocol.MAX_BATCH_BYTES)
            latest.payload.fill(0)
            assertEquals(3L, SessionTelemetryProtocol.parse(checkNotNull(handle.latest(1)).payload).sequence)
            assertNull(handle.latest(3))

            allowed.set(false)
            assertFalse(handle.current())
            assertNull(handle.latest(0))
            allowed.set(true)
            TelemetryRegistry.beginSender(811, replacement)
            assertFalse(handle.current())
            assertNull(handle.latest(0))
        } finally {
            TelemetryRegistry.end("sender", sender)
            TelemetryRegistry.end("sender", replacement)
            release.countDown()
            sender.finish()
            replacement.finish()
            await(finished)
            worker.shutdownNow()
        }
    }

    @Test fun slowLiveConsumerDoesNotBlockPeerAdmissionAndFinishFencesHandle() {
        val worker = ManualWorker()
        val finished = CountDownLatch(1)
        val sender = SenderTelemetrySession(true, {}, worker = worker, storageExecutor = direct,
            onFinished = finished::countDown)
        val blocked = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val consumer = Executors.newSingleThreadExecutor()
        TelemetryRegistry.beginSender(813, sender)
        try {
            val handle = checkNotNull(TelemetryRegistry.liveReceiver(813) {
                if (blocked.get()) { entered.countDown(); release.await() }
                true
            })
            blocked.set(true)
            val reading = consumer.submit<SenderTelemetrySession.LivePeerSnapshot?> { handle.latest(0) }
            await(entered)
            assertTrue(sender.acceptPeer(SessionTelemetryCollector { 1 }.publish()))
            assertTrue(sender.finish())
            blocked.set(false)
            assertFalse(handle.current())
            release.countDown()
            assertNull(reading.get(2, TimeUnit.SECONDS))
            await(finished)
            assertNull(handle.latest(0))
        } finally {
            release.countDown()
            consumer.shutdownNow()
            TelemetryRegistry.end("sender", sender)
            sender.finish()
            worker.shutdownNow()
        }
    }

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
            assertNull(sender.livePeer(0))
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
        val reader = Executors.newSingleThreadExecutor { action -> Thread(action, "telemetry-test-reader") }
        val sender = SenderTelemetrySession(true, {}, clock = {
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
            assertFalse(sender.acceptPeer(payload))
            release.countDown()
            assertTrue(result.get(2, TimeUnit.SECONDS))
            await(finished)
            assertNull(sender.livePeer(0))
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
