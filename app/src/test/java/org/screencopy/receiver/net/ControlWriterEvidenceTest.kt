package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ControlWriterEvidenceTest {
    @Test(timeout = 10000) fun helloCompletionAndJoinIncludeUnprojectedWriterAndSuccessfulCallback() {
        for (project in listOf(false, true)) {
            Socket().use { socket ->
                val scope = ReceiverControlObservation()
                val connection = scope.connection(socket)
                val writing = CountDownLatch(1)
                val releaseWrite = CountDownLatch(1)
                val callback = CountDownLatch(1)
                val releaseCallback = CountDownLatch(1)
                val writer = ControlWriter(socket, {
                    callback.countDown()
                    check(releaseCallback.await(3, TimeUnit.SECONDS))
                }, { fail(it) }, writeFrame = { target, message ->
                    writing.countDown()
                    check(releaseWrite.await(3, TimeUnit.SECONDS))
                    if (project) connection.written(target, message)
                }, controlObservation = connection)
                try {
                    writer.offer(Message.json(Type.HELLO, JSONObject(), 0))
                    assertTrue(writing.await(2, TimeUnit.SECONDS))
                    val completed = java.util.concurrent.CompletableFuture.runAsync { writer.awaitHelloWritten(2500) }
                    scope.seal()
                    assertFalse(completed.isDone)
                    assertFalse(scope.completion.isDone)
                    releaseWrite.countDown()
                    assertTrue(callback.await(2, TimeUnit.SECONDS))
                    assertFalse(completed.isDone)
                    assertFalse(scope.completion.isDone)
                    releaseCallback.countDown()
                    completed.get(2, TimeUnit.SECONDS)
                    writer.close()
                    scope.completion.get(2, TimeUnit.SECONDS)
                    assertFalse(scope.failed)
                    assertEquals(project, scope.poll() != null)
                } finally { releaseWrite.countDown(); releaseCallback.countDown(); writer.close() }
            }
        }
    }

    @Test(timeout = 7000) fun helloCompletionFailureAndTimeoutStayFailedAfterLateSuccess() {
        for (writeFails in listOf(false, true)) {
            Socket().use { socket ->
                val scope = ReceiverControlObservation()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val writer = ControlWriter(socket, {}, {}, writeFrame = { _, _ ->
                    entered.countDown()
                    if (writeFails) throw java.io.IOException("modeled HELLO failure")
                    check(release.await(3, TimeUnit.SECONDS))
                }, controlObservation = scope.connection(socket))
                try {
                    writer.offer(Message.json(Type.HELLO, JSONObject(), 0))
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    if (writeFails) assertThrows(java.io.IOException::class.java) { writer.awaitHelloWritten(2000) }
                    else {
                        assertThrows(java.net.SocketTimeoutException::class.java) { writer.awaitHelloWritten(50) }
                        scope.seal()
                        assertFalse(scope.completion.isDone)
                    }
                    release.countDown()
                    writer.close()
                    scope.seal()
                    scope.completion.get(2, TimeUnit.SECONDS)
                    assertTrue(scope.failed)
                } finally { release.countDown(); writer.close() }
            }
        }
    }

    @Test(timeout = 7000) fun replacedWriterWithRunningFatalCallbackRemainsInScopedJoin() {
        Socket().use { oldSocket ->
            Socket().use { newSocket ->
                val scope = ReceiverControlObservation()
                val oldConnection = scope.connection(oldSocket)
                val newConnection = scope.connection(newSocket)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val replacementWritten = CountDownLatch(1)
                val oldWriter = ControlWriter(oldSocket, {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }, { fail(it) }, writeFrame = { socket, message -> oldConnection.written(socket, message) },
                    controlObservation = oldConnection)
                val newWriter = ControlWriter(newSocket, { replacementWritten.countDown() }, { fail(it) },
                    writeFrame = { socket, message -> newConnection.written(socket, message) },
                    controlObservation = newConnection)
                try {
                    oldWriter.offer(Message.json(Type.ERROR, JSONObject().put("fatal", true), 41))
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    newWriter.offer(Message.json(Type.SESSION_ACCEPT, JSONObject(), 42))
                    assertTrue(replacementWritten.await(2, TimeUnit.SECONDS))
                    newWriter.close()
                    scope.seal()
                    assertFalse(scope.completion.isDone)
                    release.countDown()
                    oldWriter.close()
                    scope.completion.get(2, TimeUnit.SECONDS)
                    assertFalse(scope.failed)
                    val records = listOfNotNull(scope.poll(), scope.poll())
                    assertEquals(setOf(oldConnection.ordinal, newConnection.ordinal), records.map { it.ordinal }.toSet())
                } finally { release.countDown(); oldWriter.close(); newWriter.close() }
            }
        }
    }

    @Test(timeout = 7000) fun mutationThenCallbackFailureIsStickyDespiteSuccessfulProjection() {
        Socket().use { socket ->
            val scope = ReceiverControlObservation()
            val connection = scope.connection(socket)
            val committed = java.util.concurrent.atomic.AtomicBoolean()
            val failed = CountDownLatch(1)
            val writer = ControlWriter(socket, {
                committed.set(true)
                throw IllegalArgumentException("modeled after-commit failure")
            }, { failed.countDown() }, writeFrame = { target, message -> connection.written(target, message) },
                controlObservation = connection)
            try {
                writer.offer(Message.json(Type.SESSION_ACCEPT, JSONObject(), 41))
                assertTrue(failed.await(2, TimeUnit.SECONDS))
                scope.seal()
                writer.close()
                scope.completion.get(2, TimeUnit.SECONDS)
                assertTrue(committed.get())
                assertEquals("sessionAccept", scope.poll()?.stage)
                assertTrue(scope.failed)
            } finally { writer.close() }
        }
    }

    @Test(timeout = 7000) fun scopedJoinIncludesSuccessfulWriteCallbackSettlement() {
        Socket().use { socket ->
            val scope = ReceiverControlObservation()
            val connection = scope.connection(socket)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writer = ControlWriter(socket, {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }, { fail(it) }, writeFrame = { target, message -> connection.written(target, message) },
                controlObservation = connection)
            try {
                writer.offer(Message.json(Type.SESSION_ACCEPT, JSONObject(), 41))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                scope.seal()
                assertFalse(scope.completion.isDone)
                assertEquals("sessionAccept", scope.poll()?.stage)
                release.countDown()
                writer.close()
                scope.completion.get(2, TimeUnit.SECONDS)
                assertFalse(scope.failed)
            } finally { release.countDown(); writer.close() }
        }
    }

    @Test(timeout = 7000) fun scopedWriteFailureIsStickyEvenWhenFailureCallbackReturnsNormally() {
        Socket().use { socket ->
            val scope = ReceiverControlObservation()
            val failure = CountDownLatch(1)
            val writer = ControlWriter(socket, {}, { failure.countDown() },
                writeFrame = { _, _ -> throw java.io.IOException("modeled write failure") },
                controlObservation = scope.connection(socket))
            try {
                writer.offer(Message.json(Type.SESSION_ACCEPT, JSONObject(), 41))
                assertTrue(failure.await(2, TimeUnit.SECONDS))
                scope.seal()
                writer.close()
                scope.completion.get(2, TimeUnit.SECONDS)
                assertTrue(scope.failed)
                assertNull(scope.poll())
            } finally { writer.close() }
        }
    }

    @Test(timeout = 7000) fun lateSuccessfulWriteAfterDeadlineCannotClearFailureOrCompleteEarly() {
        Socket().use { socket ->
            val scope = ReceiverControlObservation()
            val connection = scope.connection(socket)
            val entered = CountDownLatch(1)
            val expired = CountDownLatch(1)
            val release = CountDownLatch(1)
            val writer = ControlWriter(socket, {}, {}, writeFrame = { target, message ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                connection.written(target, message)
            }, closeTransport = { expired.countDown() }, controlObservation = connection)
            try {
                assertTrue(writer.offerTerminalTransaction(Type.SESSION_END, null,
                    System.nanoTime() / 1_000_000 + 350,
                    { Message.json(Type.SESSION_END, JSONObject().put("cleanupSucceeded", true), 41) }, bounded = true))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue(expired.await(2, TimeUnit.SECONDS))
                scope.seal()
                assertTrue(scope.failed)
                assertFalse(scope.completion.isDone)
                release.countDown()
                writer.close()
                scope.completion.get(2, TimeUnit.SECONDS)
                assertTrue(scope.failed)
                assertEquals("sessionEnd", scope.poll()?.controlType)
            } finally { release.countDown(); writer.close() }
        }
    }

    private fun assertObserverAccounting(
        writer: ControlWriter,
        lock: Any,
        boundaries: MutableList<Pair<Type, ControlWriter.Boundary>>,
        expected: List<Pair<Type, ControlWriter.Boundary>>
    ) {
        synchronized(lock) {
            val delivered = boundaries.toList()
            val loss = writer.retirementMetrics().snapshot()
            var next = 0
            delivered.forEach { event ->
                while (next < expected.size && expected[next] != event) next++
                assertTrue("Unexpected or out-of-order observer event: $event", next < expected.size)
                next++
            }
            val completed = expected.size.toLong() - loss.dropped - loss.pending
            assertTrue("Invalid observer loss accounting: $loss", loss.dropped >= 0 && loss.pending >= 0)
            // The serial observer can have recorded one callback before completing its pending count.
            assertTrue("Unaccounted observer events: $loss, delivered=$delivered",
                completed >= 0 && completed <= delivered.size && completed >= delivered.size - 1)
        }
    }

    @Test(timeout = 10_000) fun closeDrainsTerminalAdmittedAfterEmptyWriterPoll() {
        val idle = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closedAdmission = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        val writer = ControlWriter(socket, { writes.add(it.type) }, { fail(it) },
            writeFrame = { _, _ -> },
            beforeIdleWaitForTests = {
                idle.countDown()
                check(resume.await(3, TimeUnit.SECONDS))
            }, afterCloseFenceForTests = { closedAdmission.countDown() })
        try {
            assertTrue(idle.await(2, TimeUnit.SECONDS))
            assertTrue(writer.offerTerminalTransaction(Type.SESSION_END, null,
                System.nanoTime() / 1_000_000 + 2000,
                { Message.json(Type.SESSION_END, JSONObject().put("reason", "done"), 41) }))
            val closing = java.util.concurrent.CompletableFuture.runAsync { writer.close() }
            try {
                assertTrue(closedAdmission.await(2, TimeUnit.SECONDS))
            } finally { resume.countDown() }
            closing.get(3, TimeUnit.SECONDS)
            assertEquals(listOf(Type.SESSION_END), writes.toList())
        } finally { resume.countDown(); writer.close(); socket.close() }
    }

    @Test(timeout = 15_000) fun producerPausedBeforeTrackAdmissionIsCountedAtCutoff() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.STOP) stopped.countDown()
        }, { fail(it) }, writeFrame = { _, _ -> }, beforeTrackOffer = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        })
        try {
            val producer = java.util.concurrent.CompletableFuture.runAsync {
                writer.offerTrack(1, Message(Type.STREAM_READY, session = 996, track = 1,
                    generation = 1, payload = byteArrayOf()), { true })
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            writer.fenceTrackPublications()
            assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) },
                prepareFinal = {
                    assertTrue(writer.sealRetirementMetrics().uncertain > 0)
                    null
                }))
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
            release.countDown()
            producer.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(Type.STOP), writes.toList())
        } finally { release.countDown(); writer.close(); socket.close() }
    }

    @Test(timeout = 15_000) fun startedTrackWriteIsNotFalselyCancelledAtCutoff() {
        val session = 997L
        val capture = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true })
        dev.redrain.cast.diagnostics.TelemetryRegistry.beginReceiver(session, capture)
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val socket = Socket()
        val writer = ControlWriter(socket, { if (it.type == Type.STOP) stopped.countDown() }, { fail(it) },
            writeFrame = { _, message ->
                if (message.type == Type.STREAM_READY) {
                    writing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            })
        try {
            writer.offerTrack(1, Message.json(Type.STREAM_READY, JSONObject().put("ok", true), session, 1, 1), { true })
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            writer.fenceTrackPublications()
            assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 5000,
                { Message.json(Type.STOP, JSONObject().put("reason", "done"), session) },
                prepareFinal = {
                    val loss = writer.sealRetirementMetrics()
                    assertTrue(loss.uncertain > 0)
                    assertTrue(capture.setControlRetirementLoss(loss.dropped, loss.pending, loss.uncertain))
                    val final = checkNotNull(capture.requestFinal(true, System.nanoTime() + 1_000_000_000L))
                    val stages = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload).events
                        .filter { it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND }.map { it.stage }
                    assertTrue(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_WRITING.ordinal in stages)
                    assertFalse(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_CANCELLED.ordinal in stages)
                    null
                }))
            release.countDown()
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown(); writer.close(); socket.close()
            dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", capture)
            capture.requestFinal(false, System.nanoTime())
        }
    }

    @Test(timeout = 15_000) fun selectedReadyHandoffsAreCancelledBeforeFinal() {
        for (trackQueue in listOf(false, true)) {
            val session = if (trackQueue) 995L else 994L
            val capture = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true })
            dev.redrain.cast.diagnostics.TelemetryRegistry.beginReceiver(session, capture)
            val selected = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<Type>()
            val socket = Socket()
            val pause = {
                selected.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                Unit
            }
            val writer = ControlWriter(socket, {
                writes.add(it.type)
                if (it.type == Type.STOP) stopped.countDown()
            }, { fail(it) }, writeFrame = { _, _ -> },
                beforeTrackPoll = if (trackQueue) pause else ({}),
                beforeOrdinaryWrite = if (trackQueue) ({}) else pause)
            try {
                val ready = Message.json(Type.STREAM_READY, JSONObject().put("ok", true), session, 1, 1)
                if (trackQueue) writer.offerTrack(1, ready, { true }) else writer.offer(ready)
                assertTrue(selected.await(2, TimeUnit.SECONDS))
                writer.fenceTrackPublications()
                assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                    System.nanoTime() / 1_000_000 + 5000,
                    { Message.json(Type.STOP, JSONObject().put("reason", "done"), session) },
                    prepareFinal = {
                        val loss = writer.sealRetirementMetrics()
                        assertTrue(capture.setControlRetirementLoss(loss.dropped, loss.pending, loss.uncertain))
                        val final = checkNotNull(capture.requestFinal(true, System.nanoTime() + 1_000_000_000L))
                        val parsed = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload)
                        val stages = parsed.events.filter {
                            it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND
                        }.map { it.stage }
                        assertTrue(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_ENQUEUED.ordinal in stages)
                        assertTrue(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_CANCELLED.ordinal in stages)
                        assertNotNull(parsed.controlRetirementLoss)
                        null
                    }))
                release.countDown()
                assertTrue(stopped.await(2, TimeUnit.SECONDS))
                assertEquals(listOf(Type.STOP), writes.toList())
            } finally {
                release.countDown()
                writer.close()
                socket.close()
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", capture)
                capture.requestFinal(false, System.nanoTime())
            }
        }
    }

    @Test(timeout = 15_000) fun blockedOrdinaryObserverDoesNotBlockStopAndFinalReportsOutstanding() {
        val capture = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val socket = Socket()
        val writer = ControlWriter(socket, { if (it.type == Type.STOP) stopped.countDown() }, { fail(it) },
            writeFrame = { _, _ -> }, observed = { message, boundary, _, _, _ ->
                if (message.type == Type.PING && boundary == ControlWriter.Boundary.ENQUEUED) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val retained = writer.retirementMetrics()
            assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) },
                prepareFinal = {
                    val loss = writer.sealRetirementMetrics()
                    assertTrue(loss.pending > 0)
                    assertTrue(capture.setControlRetirementLoss(loss.dropped, loss.pending, loss.uncertain))
                    val final = checkNotNull(capture.requestFinal(true, System.nanoTime() + 1_000_000_000L))
                    val row = checkNotNull(
                        dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload).controlRetirementLoss)
                    assertTrue(row.observerPending > 0)
                    null
                }))
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
                writer.close()
            assertTrue(retained.snapshot().pending > 0)
        } finally {
            release.countDown()
            writer.close()
            socket.close()
        }
    }

    @Test(timeout = 15_000) fun blockedCancellationSubscriberDoesNotDelayStopOrFinalEvidenceAndLossIsObservable() {
        val capture = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true })
        dev.redrain.cast.diagnostics.TelemetryRegistry.beginReceiver(993, capture)
        val writing = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val subscriberEntered = CountDownLatch(1)
        val releaseSubscriber = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val socket = Socket()
        val writer = ControlWriter(socket, { if (it.type == Type.STOP) stopped.countDown() }, { fail(it) },
            writeFrame = { _, message ->
                if (message.type == Type.PING) {
                    writing.countDown()
                    check(releaseWrite.await(5, TimeUnit.SECONDS))
                }
            }, observed = { message, boundary, _, _, _ ->
                if (message.type == Type.STREAM_READY && boundary == ControlWriter.Boundary.CANCELLED) {
                    subscriberEntered.countDown()
                    check(releaseSubscriber.await(5, TimeUnit.SECONDS))
                }
            })
        try {
            writer.offer(Message.json(Type.PING, JSONObject().put("nonce", 1), 993))
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            repeat(64) {
                writer.offer(Message.json(Type.STREAM_READY, JSONObject().put("ok", true), 993, 1, 1))
            }
            val stop = java.util.concurrent.CompletableFuture.supplyAsync {
                writer.offerTerminalTransaction(Type.STOP, null, System.nanoTime() / 1_000_000 + 5000,
                    { Message.json(Type.STOP, JSONObject().put("reason", "done"), 993) },
                    prepareFinal = {
                        val final = checkNotNull(capture.requestFinal(true, System.nanoTime() + 1_000_000_000L))
                        val rows = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload).events
                            .filter { it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND }.map { it.stage }
                        assertTrue(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_ENQUEUED.ordinal in rows)
                        assertTrue(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_CANCELLED.ordinal in rows)
                        null
                    })
            }
            assertTrue(subscriberEntered.await(2, TimeUnit.SECONDS))
            assertTrue(stop.get(2, TimeUnit.SECONDS))
            assertTrue(writer.retirementLoss().first > 0)
            releaseWrite.countDown()
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
        } finally {
            releaseSubscriber.countDown(); releaseWrite.countDown(); writer.close(); socket.close()
            dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", capture)
            capture.requestFinal(false, System.nanoTime())
        }
    }

    @Test fun stalledOrdinaryAdmissionSubscriberDoesNotHoldMonitorOrBlockAnotherProducer() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val events = CopyOnWriteArrayList<Pair<Type, ControlWriter.Boundary>>()
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        lateinit var writer: ControlWriter
        writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.STOP) ended.countDown()
        }, { fail(it) }, writeFrame = { _, _ -> }, observed = { message, boundary, _, _, _ ->
            assertFalse(Thread.holdsLock(writer))
            events.add(message.type to boundary)
            if (message.type == Type.PING && boundary == ControlWriter.Boundary.ENQUEUED) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            java.util.concurrent.CompletableFuture.runAsync {
                writer.offer(Message(Type.PONG, payload = byteArrayOf()))
                assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                    System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) },
                    prepareFinal = {
                        assertFalse(Thread.holdsLock(writer))
                        null
                    }))
            }.get(1, TimeUnit.SECONDS)
            release.countDown()
            assertTrue(ended.await(2, TimeUnit.SECONDS))
            assertEquals(Type.PING, writes.first())
            assertEquals(Type.STOP, writes.last())
        } finally { release.countDown(); writer.close(); socket.close() }
    }

    @Test fun blockedTelemetryCancellationSubscriberLeavesAdmissionMonitorFree() {
        val writing = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val releaseSubscriber = CountDownLatch(1)
        val socket = Socket()
        lateinit var writer: ControlWriter
        writer = ControlWriter(socket, {}, { fail(it) }, writeFrame = { _, _ ->
            writing.countDown()
            check(releaseWrite.await(5, TimeUnit.SECONDS))
        }, observed = { message, boundary, _, _, _ ->
            assertFalse(Thread.holdsLock(writer))
            if (message.type == Type.STATUS && boundary == ControlWriter.Boundary.CANCELLED) {
                entered.countDown()
                check(releaseSubscriber.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            writer.offerTelemetry(Message(Type.STATUS, payload = byteArrayOf()))
            val discarding = java.util.concurrent.CompletableFuture.supplyAsync { writer.discardTelemetry() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            java.util.concurrent.CompletableFuture.runAsync {
                writer.offer(Message(Type.PONG, payload = byteArrayOf()))
            }.get(1, TimeUnit.SECONDS)
            releaseSubscriber.countDown()
            assertTrue(discarding.get(1, TimeUnit.SECONDS))
        } finally { releaseSubscriber.countDown(); releaseWrite.countDown(); writer.close(); socket.close() }
    }

    @Test(timeout = 15_000) fun stalledTrackObservationDoesNotBlockSiblingPublicationOrReplacementFence() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val writes = CopyOnWriteArrayList<Message>()
        val generation = java.util.concurrent.atomic.AtomicLong(1)
        val trackLocks = Array(2) { Any() }
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it)
            delivered.countDown()
        }, { fail(it) }, writeFrame = { _, _ -> }, beforeTrackPoll = {
            if (entered.count > 0) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            synchronized(trackLocks[0]) {
                writer.offerTrack(1, Message(Type.STREAM_READY, track = 1, generation = 1, payload = byteArrayOf()),
                    { generation.get() == 1L })
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val video = executor.submit {
                synchronized(trackLocks[0]) {
                    generation.set(2)
                    writer.offerTrack(1, Message(Type.STREAM_READY, track = 1, generation = 2, payload = byteArrayOf()),
                        { generation.get() == 2L })
                }
            }
            val audio = executor.submit {
                synchronized(trackLocks[1]) {
                    writer.offerTrack(2, Message(Type.STREAM_READY, track = 2, generation = 1, payload = byteArrayOf()), { true })
                }
            }
            video.get(1, TimeUnit.SECONDS)
            audio.get(1, TimeUnit.SECONDS)
            release.countDown()
            assertTrue(delivered.await(3, TimeUnit.SECONDS))
            assertEquals(2, writes.size)
            assertFalse(writes.any { it.track == 1 && it.generation == 1L })
            assertTrue(writes.any { it.track == 1 && it.generation == 2L })
            assertTrue(writes.any { it.track == 2 && it.generation == 1L })
        } finally {
            release.countDown()
            executor.shutdownNow()
            writer.close()
            socket.close()
        }
    }

    @Test(timeout = 15_000) fun stopFencesSelectedAndPendingTrackPublicationsWithoutWaitingForObservation() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.STOP) stopped.countDown()
        }, { fail(it) }, writeFrame = { _, _ -> }, beforeTrackPoll = {
            if (entered.count > 0) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            writer.offerTrack(1, Message(Type.STREAM_READY, track = 1, generation = 1, payload = byteArrayOf()), live::get)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            writer.offerTrack(2, Message(Type.STREAM_READY, track = 2, generation = 1, payload = byteArrayOf()), live::get)
            executor.submit {
                live.set(false)
                writer.fenceTrackPublications()
                writer.offerTerminalTransaction(Type.STOP, null,
                    System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) })
            }.get(1, TimeUnit.SECONDS)
            writer.offerTrack(1, Message(Type.STREAM_READY, track = 1, generation = 2, payload = byteArrayOf()), { true })
            release.countDown()
            assertTrue(stopped.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(Type.STOP), writes.toList())
        } finally {
            release.countDown()
            executor.shutdownNow()
            writer.close()
            socket.close()
        }
    }

    @Test(timeout = 15_000) fun perTrackBacklogIsBoundedAndDoesNotConsumeSiblingCapacity() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val socket = Socket()
        val writer = ControlWriter(socket, { if (it.type == Type.STOP) stopped.countDown() }, { fail(it) },
            writeFrame = { _, message ->
                if (message.type == Type.PING) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(TrackControlQueue.CAPACITY) {
                writer.offerTrack(1, Message(Type.STREAM_READY, track = 1, generation = 1, payload = byteArrayOf()), { true })
            }
            try {
                writer.offerTrack(1, Message(Type.STREAM_READY, track = 1, generation = 1, payload = byteArrayOf()), { true })
                fail("An unconsumed track queue must remain bounded")
            } catch (error: org.screencopy.receiver.media.QueueCongestionException) {
                assertEquals(TrackControlQueue.CAPACITY, error.pressure.queuedPackets)
                assertEquals(40 * TrackControlQueue.CAPACITY, error.pressure.queuedBytes)
            }
            repeat(TrackControlQueue.CAPACITY) {
                writer.offerTrack(2, Message(Type.STREAM_READY, track = 2, generation = 1, payload = byteArrayOf()), { true })
            }
            writer.fenceTrackPublications()
            writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) })
            release.countDown()
            assertTrue(stopped.await(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            writer.close()
            socket.close()
        }
    }

    @Test fun reservedTerminalCancelsFullQueueBeforePreparationWithoutHoldingWriterMonitor() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val cancelled = CopyOnWriteArrayList<Message>()
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.STOP) stopped.countDown()
        }, { fail(it) }, writeFrame = { _, message ->
            if (message.type == Type.PING) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }, observed = { message, boundary, _, _, _ ->
            if (boundary == ControlWriter.Boundary.CANCELLED) cancelled.add(message)
        })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            repeat(64) { writer.offer(Message(Type.STREAM_READY, track = 1, generation = 1, payload = byteArrayOf())) }
            writer.offerTelemetry(Message(Type.STATUS, payload = byteArrayOf()))
            assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) },
                prepareFinal = { discarded ->
                    assertTrue(discarded)
                    val admission = java.util.concurrent.CompletableFuture.supplyAsync {
                        writer.offer(Message(Type.PONG, payload = byteArrayOf()))
                        writer.offerTelemetry(Message(Type.STATUS, payload = byteArrayOf()))
                    }.get(1, TimeUnit.SECONDS)
                    assertEquals(ControlWriter.TelemetryAdmission.REJECTED, admission)
                    Message(Type.STATUS, payload = byteArrayOf())
                }))
            release.countDown()
            assertTrue(stopped.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(Type.PING, Type.STATUS, Type.STOP), writes.toList())
        } finally { release.countDown(); writer.close(); socket.close() }
    }

    @Test fun fatalSupersedesReservedTerminalBeforeFinalPreparationCompletes() {
        val fatal = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.ERROR) fatal.countDown()
        }, { fail(it) }, writeFrame = { _, _ -> })
        try {
            assertFalse(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 5000, { Message(Type.STOP, payload = byteArrayOf()) },
                prepareFinal = {
                    writer.offer(Message.json(Type.ERROR, JSONObject().put("fatal", true)))
                    Message(Type.STATUS, payload = byteArrayOf())
                }))
            assertTrue(fatal.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(Type.ERROR), writes.toList())
        } finally { writer.close(); socket.close() }
    }

    @Test fun fatalFinalWriteTimeoutFailsClosedWithoutAppendingErrorToPartialFrame() {
        val closed = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val closeCallback = CountDownLatch(1)
        val results = CopyOnWriteArrayList<Boolean>()
        val writes = CopyOnWriteArrayList<Type>()
        val socket = object : Socket() {
            override fun close() { super.close(); closed.countDown() }
        }
        val writer = ControlWriter(socket, { writes.add(it.type) }, { failed.countDown() },
            writeFrame = { _, message ->
                if (message.type == Type.STATUS) {
                    check(closed.await(3, TimeUnit.SECONDS))
                    throw java.io.IOException("partial final write interrupted")
                }
            }, closeTransport = {
                closeCallback.countDown()
                socket.close()
            })
        try {
            assertTrue(writer.offerTerminalTransaction(Type.ERROR, Message(Type.STATUS, payload = byteArrayOf()),
                System.nanoTime() / 1_000_000 + 1000,
                { Message.json(Type.ERROR, JSONObject().put("code", "AUDIO_FAILED")
                    .put("message", "original failure").put("fatal", true), 7) }, results::add, bounded = true))
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            assertEquals(0L, closeCallback.count)
            assertEquals(listOf(false), results.toList())
            assertTrue(writes.isEmpty())
            assertTrue(socket.isClosed)
        } finally { socket.close(); writer.close() }
    }

    @Test fun finalTransactionCarriesTelemetryAndMatchingTerminalOverWire() {
        val collector = dev.redrain.cast.diagnostics.SessionTelemetryCollector { 123 }
        collector.event(dev.redrain.cast.diagnostics.TelemetryRow(1, dev.redrain.cast.diagnostics.DiagnosticStage.PRESSURE.ordinal, 1, 1, 123, 42, listOf(0, 0, 0, 0, 1)),
            pressure = true)
        val output = java.io.ByteArrayOutputStream()
        val done = CountDownLatch(1)
        val socket = Socket()
        val writer = ControlWriter(socket, { if (it.type == Type.SESSION_END) done.countDown() }, { fail(it) },
            writeFrame = { _, message -> org.screencopy.receiver.protocol.Wire.write(output, message) })
        try {
            val final = Message(Type.STATUS, session = 7, payload = collector.publish(final = true))
            assertTrue(writer.offerTerminalTransaction(Type.SESSION_END, final,
                System.nanoTime() / 1_000_000 + 5000,
                { delivered -> Message.json(Type.SESSION_END, JSONObject().put("reason", "stop")
                    .put("finalSeq", if (delivered) "1" else JSONObject.NULL), 7) }))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            val input = java.io.ByteArrayInputStream(output.toByteArray())
            val status = dev.screencopy.sender.Wire.read(input)
            val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(status.payload)
            assertTrue(batch.final)
            assertEquals(42, batch.firstPressure!!.value)
            val terminal = dev.screencopy.sender.Wire.read(input)
            assertEquals(dev.screencopy.sender.Wire.SESSION_END, terminal.type)
            assertEquals(batch.sequence.toString(), terminal.json().getString("finalSeq"))
            assertEquals(-1, input.read())
        } finally { writer.close(); socket.close() }
    }

    @Test fun terminalTransactionWritesFinalImmediatelyBeforeEitherTerminal() {
        for (type in listOf(Type.STOP, Type.SESSION_END, Type.ERROR)) {
            val sent = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<Type>()
            val results = CopyOnWriteArrayList<Boolean>()
            val socket = Socket()
            val writer = ControlWriter(socket, {
                writes.add(it.type)
                if (it.type == type) sent.countDown()
            }, { fail(it) }, writeFrame = { _, _ -> })
            try {
                assertTrue(writer.offerTerminalTransaction(type, Message(Type.STATUS, payload = byteArrayOf(1)),
                    System.nanoTime() / 1_000_000 + 5000,
                    { delivered -> Message(type, payload = byteArrayOf(if (delivered) 1 else 0)) }, results::add))
                assertTrue(sent.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(Type.STATUS, type), writes.toList())
                assertEquals(listOf(true), results.toList())
            } finally { writer.close(); socket.close() }
        }
    }

    @Test fun expiredUnstartedFinalIsSkippedButTerminalStillWrites() {
        val sent = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val results = CopyOnWriteArrayList<Boolean>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.STOP) sent.countDown()
        }, { fail(it) }, writeFrame = { _, _ -> }, clock = { 10 })
        try {
            assertTrue(writer.offerTerminalTransaction(Type.STOP, Message(Type.STATUS, payload = byteArrayOf()),
                10, { delivered -> Message(Type.STOP, payload = byteArrayOf(if (delivered) 1 else 0)) }, results::add))
            assertTrue(sent.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(Type.STOP), writes.toList())
            assertEquals(listOf(false), results.toList())
        } finally { writer.close(); socket.close() }
    }

    @Test fun startedFinalTimeoutClosesSocketWithoutWritingTerminal() {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = object : Socket() {
            override fun close() { closed.countDown(); super.close() }
        }
        val writer = ControlWriter(socket, { writes.add(it.type) }, { failed.countDown() }, writeFrame = { _, message ->
            if (message.type == Type.STATUS) {
                started.countDown()
                check(closed.await(5, TimeUnit.SECONDS))
                throw java.io.IOException("socket closed during frame")
            }
        })
        try {
            assertTrue(writer.offerTerminalTransaction(Type.STOP, Message(Type.STATUS, payload = byteArrayOf()),
                System.nanoTime() / 1_000_000 + 5000,
                { Message(Type.STOP, payload = byteArrayOf()) }))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertTrue(closed.await(1, TimeUnit.SECONDS))
            assertTrue(writes.isEmpty())
        } finally { socket.close(); writer.close() }
    }

    @Test fun boundedTerminalTimeoutClosesSocketWithoutReportingSuccess() {
        val closed = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = object : Socket() {
            override fun close() { closed.countDown(); super.close() }
        }
        val writer = ControlWriter(socket, { writes.add(it.type) }, { failed.countDown() }, writeFrame = { _, message ->
            if (message.type == Type.STOP) {
                check(closed.await(3, TimeUnit.SECONDS))
                throw java.io.IOException("terminal interrupted")
            }
        })
        try {
            assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 1000, { Message(Type.STOP, payload = byteArrayOf()) },
                bounded = true))
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            assertTrue(writes.isEmpty())
        } finally { socket.close(); writer.close() }
    }

    @Test fun boundedTransactionClosesAControlWriteAlreadyInFlight() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = object : Socket() {
            override fun close() { closed.countDown(); super.close() }
        }
        val writer = ControlWriter(socket, { writes.add(it.type) }, { failed.countDown() }, writeFrame = { _, message ->
            if (message.type == Type.PING) {
                entered.countDown()
                check(closed.await(3, TimeUnit.SECONDS))
                throw java.io.IOException("control interrupted")
            }
        })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(writer.offerTerminalTransaction(Type.STOP, null,
                System.nanoTime() / 1_000_000 + 1000, { Message(Type.STOP, payload = byteArrayOf()) },
                bounded = true))
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            assertTrue(writes.isEmpty())
        } finally { socket.close(); writer.close() }
    }

    @Test fun stoppingDuringStartedPeriodicTelemetryClosesOnDeadlineWithoutTerminal() {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val results = CopyOnWriteArrayList<Boolean>()
        val writes = CopyOnWriteArrayList<Type>()
        val socket = object : Socket() {
            override fun close() { closed.countDown(); super.close() }
        }
        val writer = ControlWriter(socket, { writes.add(it.type) }, { failed.countDown() }, writeFrame = { _, message ->
            if (message.type == Type.STATUS) {
                started.countDown()
                check(closed.await(5, TimeUnit.SECONDS))
                throw java.io.IOException("socket closed during frame")
            }
        })
        try {
            assertEquals(ControlWriter.TelemetryAdmission.ACCEPTED,
                writer.offerTelemetry(Message(Type.STATUS, payload = byteArrayOf())))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(writer.offerTerminalTransaction(Type.STOP, Message(Type.STATUS, payload = byteArrayOf()),
                System.nanoTime() / 1_000_000 + 5000,
                { Message(Type.STOP, payload = byteArrayOf()) }, results::add))
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(false), results.toList())
            assertTrue(writes.isEmpty())
        } finally { socket.close(); writer.close() }
    }

    @Test fun fatalErrorSupersedesTerminalAfterStartedFinalCompletes() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fatalSent = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.ERROR) fatalSent.countDown()
        }, { fail(it) }, writeFrame = { _, message ->
            if (message.type == Type.STATUS) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            assertTrue(writer.offerTerminalTransaction(Type.STOP, Message(Type.STATUS, payload = byteArrayOf()),
                System.nanoTime() / 1_000_000 + 5000,
                { Message(Type.STOP, payload = byteArrayOf()) }))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            writer.offer(Message.json(Type.ERROR, JSONObject().put("fatal", true)))
            release.countDown()
            assertTrue(fatalSent.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(Type.STATUS, Type.ERROR), writes.toList())
        } finally { release.countDown(); writer.close(); socket.close() }
    }

    @Test fun telemetryIsReplaceableAndDoesNotConsumeOrdinaryQueueCapacity() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(65)
        val writes = CopyOnWriteArrayList<Message>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it)
            if (it.type != Type.PING || it.payload.isNotEmpty()) completed.countDown()
        }, { fail(it) }, writeFrame = { _, message ->
            if (message.type == Type.PING && message.payload.isEmpty()) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(ControlWriter.TelemetryAdmission.ACCEPTED,
                writer.offerTelemetry(Message(Type.STATUS, payload = ByteArray(8192) { 1 })))
            val payload = byteArrayOf(2)
            assertEquals(ControlWriter.TelemetryAdmission.REPLACED,
                writer.offerTelemetry(Message(Type.STATUS, payload = payload)))
            payload[0] = 3
            repeat(64) { writer.offer(Message(Type.PONG, payload = byteArrayOf(1))) }
            release.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            assertEquals(List(64) { Type.PONG } + Type.STATUS, writes.drop(1).map { it.type })
            assertArrayEquals(byteArrayOf(2), writes.last().payload)
        } finally { release.countDown(); writer.close(); socket.close() }
    }

    @Test fun terminalCancelsPendingTelemetryAndRejectsFutureBatches() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Type>()
        val socket = Socket()
        val writer = ControlWriter(socket, {
            writes.add(it.type)
            if (it.type == Type.STOP) stopped.countDown()
        }, { fail(it) }, writeFrame = { _, message ->
            if (message.type == Type.PING) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            writer.offer(Message(Type.PING, payload = byteArrayOf()))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(ControlWriter.TelemetryAdmission.ACCEPTED,
                writer.offerTelemetry(Message(Type.STATUS, payload = byteArrayOf(1))))
            writer.offer(Message(Type.STOP, payload = byteArrayOf()))
            assertEquals(ControlWriter.TelemetryAdmission.REJECTED,
                writer.offerTelemetry(Message(Type.STATUS, payload = byteArrayOf(2))))
            release.countDown()
            assertTrue(stopped.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(Type.PING, Type.STOP), writes.toList())
        } finally { release.countDown(); writer.close(); socket.close() }
    }

    @Test fun telemetryAdmissionEnforcesTypeAndByteLimit() {
        val socket = Socket()
        val writer = ControlWriter(socket, {}, { fail(it) }, writeFrame = { _, _ -> })
        try {
            assertThrows(IllegalArgumentException::class.java) {
                writer.offerTelemetry(Message(Type.STATUS, payload = ByteArray(8193)))
            }
            assertThrows(IllegalArgumentException::class.java) {
                writer.offerTelemetry(Message(Type.PONG, payload = byteArrayOf()))
            }
        } finally { writer.close(); socket.close() }
    }

    @Test fun stopDrainsInitialReadyThroughActualEvidenceCallbackWithoutSchedulerCancellation() {
        val capture = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true })
        dev.redrain.cast.diagnostics.TelemetryRegistry.beginReceiver(992, capture)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = Socket()
        val writer = ControlWriter(socket, {}, { fail(it) }, writeFrame = { _, message ->
            if (message.type == Type.PING) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        try {
            writer.offer(Message.json(Type.PING, JSONObject().put("nonce", 1), 992))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            writer.offer(Message.json(Type.STREAM_READY, JSONObject().put("ok", true), 992, 1, 1))
            writer.offer(Message.json(Type.STOP, JSONObject().put("reason", "user"), 992))
            val final = checkNotNull(capture.requestFinal(true, System.nanoTime() + 1_000_000_000L))
            val stages = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload).events
                .filter { it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND }.map { it.stage }
            assertTrue(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_CANCELLED.ordinal in stages)
            assertFalse(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.RECOVERY_CANCELLED.ordinal in stages)
            assertFalse(dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_WRITTEN.ordinal in stages)
        } finally {
            release.countDown()
            writer.close()
            socket.close()
            dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", capture)
            capture.requestFinal(false, System.nanoTime())
        }
    }

    @Test fun failedReadyWriteHasNoSuccessfulWrittenBoundary() {
        val telemetryWorker = object : java.util.concurrent.ScheduledThreadPoolExecutor(1, { action ->
            Thread(action, "telemetry-evidence-test").apply { isDaemon = true }
        }) {
            override fun scheduleWithFixedDelay(
                command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit
            ): java.util.concurrent.ScheduledFuture<*> =
                super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS)
        }
        val capture = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true }, worker = telemetryWorker)
        dev.redrain.cast.diagnostics.TelemetryRegistry.beginReceiver(993, capture)
        val failed = CountDownLatch(1)
        val observerLock = Any()
        val boundaries = mutableListOf<Pair<Type, ControlWriter.Boundary>>()
        val attempts = CopyOnWriteArrayList<Message>()
        val targets = CopyOnWriteArrayList<Socket>()
        val successes = CopyOnWriteArrayList<Message>()
        val failures = CopyOnWriteArrayList<String>()
        val socket = Socket()
        val ready = Message.json(Type.STREAM_READY, JSONObject().put("ok", true), 993, 2, 12)
        val writer = ControlWriter(socket, successes::add, {
            failures.add(it)
            failed.countDown()
        }, writeFrame = { target, message ->
            targets.add(target)
            attempts.add(message)
            throw java.io.IOException()
        }, observed = { message, boundary, _, _, _ ->
            synchronized(observerLock) { boundaries.add(message.type to boundary) }
        })
        try {
            writer.offer(ready)
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(ready), attempts.toList())
            assertEquals(listOf(socket), targets.toList())
            assertTrue(successes.isEmpty())
            assertEquals(listOf("Control write failed (IOException)"), failures.toList())
            assertThrows(IllegalStateException::class.java) { writer.offer(ready) }
            val final = checkNotNull(capture.requestFinal(true, System.nanoTime() + 1_000_000_000L))
            val stages = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload).events
                .filter { it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND }.map { it.stage }
            assertEquals(listOf(
                dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_ENQUEUED.ordinal,
                dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_WRITING.ordinal,
                dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_WRITE_FAILED.ordinal
            ), stages)
            assertObserverAccounting(writer, observerLock, boundaries, listOf(
                Type.STREAM_READY to ControlWriter.Boundary.ENQUEUED,
                Type.STREAM_READY to ControlWriter.Boundary.WRITING,
                Type.STREAM_READY to ControlWriter.Boundary.FAILED))
        } finally {
            writer.close()
            socket.close()
            dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", capture)
            capture.requestFinal(false, System.nanoTime())
        }
    }

    @Test fun sealedObserverDropsDoNotPreventSuccessfulWrite() {
        val written = CountDownLatch(1)
        val boundaries = CopyOnWriteArrayList<ControlWriter.Boundary>()
        val failures = CopyOnWriteArrayList<String>()
        val socket = Socket()
        val writer = ControlWriter(socket, { written.countDown() }, failures::add,
            writeFrame = { _, _ -> },
            observed = { _, boundary, _, _, _ -> boundaries.add(boundary) })
        try {
            writer.sealRetirementMetrics()
            writer.offer(Message.json(Type.STREAM_READY, JSONObject().put("ok", true), 1, 2, 12))
            assertTrue(written.await(5, TimeUnit.SECONDS))
            val loss = writer.retirementMetrics().snapshot()
            assertEquals(3L, loss.dropped)
            assertEquals(0L, loss.pending)
            assertTrue(boundaries.isEmpty())
            assertTrue(failures.isEmpty())
        } finally { writer.close(); socket.close() }
    }

    @Test fun queuedReadyIsNotReportedWrittenWhilePreviousControlWriteIsBlocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readyWritten = CountDownLatch(1)
        val observerLock = Any()
        val boundaries = mutableListOf<Pair<Type, ControlWriter.Boundary>>()
        val failures = CopyOnWriteArrayList<String>()
        val socket = Socket()
        val writer = ControlWriter(socket, { if (it.type == Type.STREAM_READY) readyWritten.countDown() },
            failures::add, writeFrame = { _, message ->
            if (message.type == Type.PING) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }, observed = { message, boundary, _, _, _ ->
            synchronized(observerLock) { boundaries.add(message.type to boundary) }
        })
        try {
            writer.offer(Message.json(Type.PING, JSONObject().put("nonce", 1), 1))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            writer.offer(Message.json(Type.STREAM_READY, JSONObject().put("ok", true), 1, 2, 12))
            // Admission metadata travels with the bounded queue entry; no subscriber runs on its producer.
            synchronized(observerLock) { assertTrue(boundaries.none { it.first == Type.STREAM_READY }) }
            release.countDown()
            assertTrue(readyWritten.await(5, TimeUnit.SECONDS))
            assertObserverAccounting(writer, observerLock, boundaries, listOf(
                Type.PING to ControlWriter.Boundary.ENQUEUED,
                Type.PING to ControlWriter.Boundary.WRITING,
                Type.PING to ControlWriter.Boundary.WRITTEN,
                Type.STREAM_READY to ControlWriter.Boundary.ENQUEUED,
                Type.STREAM_READY to ControlWriter.Boundary.WRITING,
                Type.STREAM_READY to ControlWriter.Boundary.WRITTEN))
            assertTrue(failures.isEmpty())
        } finally { release.countDown(); writer.close(); socket.close() }
    }
}
