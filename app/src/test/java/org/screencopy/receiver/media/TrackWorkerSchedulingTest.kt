package org.screencopy.receiver.media

import dev.redrain.cast.MediaThreadDiagnostic
import dev.redrain.cast.MediaThreadRole
import dev.redrain.cast.diagnostics.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TrackWorkerSchedulingTest {
    @Test fun trackedBudgetIncludesReservationsOnceAndKeepsIndependentPeakAcrossReleaseAndSamples() {
        val demand = java.util.concurrent.atomic.AtomicLong(1)
        val worker = object : TrackWorker("tracked-budget", 20, { _, _ -> fail("not started") }, 2,
            maxPackets = 4, maxSpanUs = 100) {
            fun dequeue() = next()
            fun reserve(bytes: Int) = reserveInputBytes(bytes)
            fun decoded(bytes: Int) = retainDecodedInput(bytes)
            fun releaseReservation(bytes: Int) = releaseInputReservation(bytes)
            fun releaseDecoded(bytes: Int) = releaseDecodedInput(bytes)
            fun clear() = clearInputRetention()
            override fun step() {}
            override fun release() {}
        }.also { it.useStatisticsDemand(demand); it.diagnosticSession = 70; it.diagnosticGeneration = 3 }
        try {
            assertNull(worker.panelQueueStatistics())
            assertTrue(worker.reserve(8))
            val reserved = checkNotNull(worker.panelQueueStatistics())
            assertEquals(0, reserved.entries)
            assertEquals(0, reserved.bytes)
            assertEquals(8, reserved.trackedBytes)
            assertEquals(8, reserved.peakTrackedBytes)
            assertNull(worker.tryOffer(AccessUnit(20, ByteArray(4))))
            worker.decoded(6)
            val retained = checkNotNull(worker.panelQueueStatistics())
            assertEquals(1, retained.entries)
            assertEquals(4, retained.bytes)
            assertEquals(12, retained.trackedBytes)
            assertEquals(12, retained.peakTrackedBytes)
            assertEquals(4, retained.peakBytes)
            worker.releaseReservation(2)
            val partlyReleased = checkNotNull(worker.panelQueueStatistics())
            assertEquals(10, partlyReleased.trackedBytes)
            assertEquals(12, partlyReleased.peakTrackedBytes)
            assertEquals(10, checkNotNull(worker.panelQueueStatistics()).peakTrackedBytes)
            assertEquals(20L, worker.dequeue()?.ptsUs)
            val dequeued = checkNotNull(worker.panelQueueStatistics())
            assertEquals(0, dequeued.entries)
            assertEquals(0, dequeued.bytes)
            assertEquals(6, dequeued.trackedBytes)
            assertEquals(10, dequeued.peakTrackedBytes)
            worker.releaseDecoded(6)
            val released = checkNotNull(worker.panelQueueStatistics())
            assertEquals(0, released.trackedBytes)
            assertEquals(6, released.peakTrackedBytes)
            assertTrue(worker.reserve(20))
            assertEquals(20, checkNotNull(worker.panelQueueStatistics()).peakTrackedBytes)
            worker.clear()
            val cleared = checkNotNull(worker.panelQueueStatistics())
            assertEquals(0, cleared.trackedBytes)
            assertEquals(20, cleared.peakTrackedBytes)
            assertEquals(0, checkNotNull(worker.panelQueueStatistics()).peakTrackedBytes)
            demand.set(2)
            assertTrue(worker.reserve(3))
            assertEquals(0, worker.queueStatistics().trackedBytes)
            demand.set(3)
            assertNull(worker.panelQueueStatistics())
            worker.releaseReservation(3)
            assertEquals(0, checkNotNull(worker.panelQueueStatistics()).trackedBytes)
        } finally { worker.close() }
    }

    @Test fun bothTracksPublishIndependentQueuePeaksResetAtPanelSamplesAndSeparatePressure() {
        for (track in listOf(1, 2)) {
            val demand = java.util.concurrent.atomic.AtomicLong(1)
            val worker = object : TrackWorker("panel-peaks-$track", 20, { _, _ -> fail("not started") }, track,
                maxPackets = 4, maxSpanUs = 100) {
                fun dequeue() = next()
                override fun step() {}
                override fun release() {}
            }.also { it.useStatisticsDemand(demand); it.diagnosticSession = 70; it.diagnosticGeneration = 3 }
            try {
                assertNull(worker.panelQueueStatistics())
                assertNull(worker.tryOffer(AccessUnit(20, ByteArray(2))))
                assertNull(worker.tryOffer(AccessUnit(10, ByteArray(8))))
                assertNull(worker.tryOffer(AccessUnit(90, ByteArray(3))))
                assertEquals(20L, worker.dequeue()?.ptsUs)
                assertNull(worker.tryOffer(AccessUnit(100, ByteArray(1))))
                assertEquals(10L, worker.dequeue()?.ptsUs)
                val pressure = checkNotNull(worker.tryOffer(AccessUnit(90, ByteArray(20))))
                assertEquals(QueueLimit.BYTES, pressure.limit)
                val first = checkNotNull(worker.panelQueueStatistics())
                assertEquals(2, first.entries)
                assertEquals(4, first.bytes)
                assertEquals(10L, first.spanUs)
                assertEquals(3, first.peakEntries)
                assertEquals(13, first.peakBytes)
                assertEquals(90L, first.peakSpanUs)
                assertEquals(pressure, first.lastPressure)
                assertTrue(first.lastRejected)
                assertEquals(2, checkNotNull(first.lastPressure).queuedPackets)
                assertEquals(3, checkNotNull(first.lastPressure).attemptedPackets)
                assertEquals(90L, checkNotNull(first.lastPressure).incomingPtsUs)
                val reset = checkNotNull(worker.panelQueueStatistics())
                assertEquals(2, reset.peakEntries)
                assertEquals(4, reset.peakBytes)
                assertEquals(10L, reset.peakSpanUs)
                assertEquals(pressure, reset.lastPressure)
                assertEquals(90L, worker.dequeue()?.ptsUs)
                assertEquals(100L, worker.dequeue()?.ptsUs)
                val drained = checkNotNull(worker.panelQueueStatistics())
                assertEquals(0, drained.entries)
                assertEquals(2, drained.peakEntries)
                assertEquals(10L, drained.peakSpanUs)
                worker.diagnosticGeneration = 4
                assertNull(worker.panelQueueStatistics())
                assertNull(worker.tryOffer(AccessUnit(0, ByteArray(1))))
                val fenced = checkNotNull(worker.panelQueueStatistics())
                assertEquals(1, fenced.peakEntries)
                assertEquals(0L, fenced.peakSpanUs)
                assertNull(fenced.lastPressure)
                demand.set(2)
                assertNull(worker.tryOffer(AccessUnit(1, ByteArray(1))))
                assertNull(worker.panelQueueStatistics())
                demand.set(3)
                assertNull(worker.panelQueueStatistics())
                assertNull(worker.tryOffer(AccessUnit(2, ByteArray(1))))
                val reopened = checkNotNull(worker.panelQueueStatistics())
                assertEquals(3, reopened.peakEntries)
                assertEquals(3, reopened.peakBytes)
                assertEquals(2L, reopened.peakSpanUs)
            } finally { worker.close() }
        }
    }

    @Test fun transientAdmissionPressureIsNotLabeledRejectedAndDoesNotCountIncomingAsQueued() {
        val worker = object : TrackWorker("panel-pressure", 3, { _, _ -> fail("not started") }, 2) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
        }.also { it.statisticsEnabled = true }
        try {
            assertNull(worker.tryOffer(AccessUnit(10, ByteArray(3))))
            val waiting = Thread {
                try { worker.offer(AccessUnit(11, ByteArray(2))) }
                catch (error: Throwable) { fail(error.toString()) }
            }
            val pressureSeen = CountDownLatch(1)
            worker.afterAdmissionPressureForTest = { pressureSeen.countDown() }
            waiting.start()
            assertTrue(pressureSeen.await(3, TimeUnit.SECONDS))
            val pressure = checkNotNull(worker.panelQueueStatistics())
            assertEquals(1, pressure.entries)
            assertEquals(3, pressure.bytes)
            assertEquals(1, pressure.peakEntries)
            assertFalse(pressure.lastRejected)
            assertEquals(2, checkNotNull(pressure.lastPressure).attemptedPackets)
            assertEquals(10L, worker.dequeue()?.ptsUs)
            waiting.join(3000)
            assertFalse(waiting.isAlive)
            assertEquals(1, checkNotNull(worker.panelQueueStatistics()).entries)
            assertFalse(checkNotNull(worker.panelQueueStatistics()).lastRejected)
        } finally { worker.close() }
    }

    @Test fun holdStartingAtFirstPressureRetainsAndAdmitsTheSameAccessUnitOnce() {
        val admissions = mutableListOf<AccessUnit>()
        val worker = object : TrackWorker("manual-hold-race", 3, { _, _ -> fail("not started") }, 1) {
            fun dequeue() = next()
            override fun packetEvent(kind: String, packet: AccessUnit, queued: Int, sequence: Long, atNs: Long) {
                if (kind == "admit") admissions.add(packet)
            }
            override fun step() {}
            override fun release() {}
        }.also { it.statisticsEnabled = true }
        try {
            val queued = AccessUnit(10, ByteArray(3))
            val pending = AccessUnit(11, ByteArray(2))
            var held = false
            var checks = 0
            assertNull(worker.tryOfferWaitingOnPressure(queued, -1) { _, _ ->
                checks++
                held
            })
            assertEquals(0, checks)
            worker.afterAdmissionPressureForTest = { au ->
                assertSame(pending, au)
                assertFalse(checkNotNull(worker.panelQueueStatistics()).lastRejected)
                assertSame(queued, worker.dequeue())
            }
            assertFalse(held)
            assertNull(worker.tryOfferWaitingOnPressure(pending, -1) { _, _ ->
                assertEquals(1, ++checks)
                held = true // The presentation worker enters its hold as the reader finds pressure.
                held
            })
            assertSame(pending, worker.dequeue())
            assertNull(worker.dequeue())
            assertEquals(listOf(queued, pending), admissions)
            assertEquals(1, checks)
        } finally { worker.close() }
    }

    @Test fun heldAdmissionDoesNotRetryAfterItsOriginalDeadlineEvenIfCapacityClears() {
        var hold = true
        var checks = 0
        var now = 0L
        val worker = object : TrackWorker("expired-hold", 3, { _, _ -> fail("not started") }, 1) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
            override fun admissionNowNs() = now
            override fun causalNowNs(): Long {
                // Audio resumes just after the deadline decision but before the rejection is returned.
                if (checks == 2) hold = false
                return super.causalNowNs()
            }
        }
        try {
            val queued = AccessUnit(1, ByteArray(3))
            val pending = AccessUnit(2, ByteArray(1))
            assertNull(worker.tryOffer(queued))
            var pressureChecks = 0
            worker.afterAdmissionPressureForTest = { au ->
                assertSame(pending, au)
                if (++pressureChecks == 1) now = TimeUnit.MILLISECONDS.toNanos(249)
                else {
                    assertEquals(2, pressureChecks)
                    now = TimeUnit.MILLISECONDS.toNanos(250)
                    assertSame(queued, worker.dequeue())
                }
            }
            val error = assertThrows(QueueCongestionException::class.java) {
                worker.tryOfferWaitingOnPressure(pending, -1) { deadline, expired ->
                    assertEquals(TimeUnit.MILLISECONDS.toNanos(250), deadline)
                    assertEquals(++checks == 2, expired)
                    hold
                }
            }
            assertEquals(2, checks)
            assertEquals(2, pressureChecks)
            assertFalse(hold)
            assertTrue(error.expiredIntentionalHold)
            assertEquals(250L, error.pressure.waitedMs)
            assertEquals(QueueLimit.BYTES, error.pressure.limit)
            assertEquals(3, error.pressure.queuedBytes)
            assertEquals(3, error.pressure.encodedBytes)
            assertNull(worker.dequeue())
        } finally { worker.close() }
    }

    @Test fun delayedRetryAdmitsTheSameAuAfterTheHoldAndPressureClear() {
        val worker = object : TrackWorker("resolved-hold", 3, { _, _ -> fail("not started") }, 1) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
        }
        try {
            val admission = ManualAudioAdmission()
            val queued = AccessUnit(1, ByteArray(3))
            val pending = AccessUnit(2, ByteArray(1))
            admission.publish(AudioLedPresentation.Mode.WAIT_AUDIO)
            assertNull(worker.tryOffer(queued))
            worker.afterAdmissionPressureForTest = { au ->
                assertSame(pending, au)
                assertSame(queued, worker.dequeue())
                admission.publish(null)
                assertFalse(CountDownLatch(1).await(275, TimeUnit.MILLISECONDS))
            }
            assertNull(worker.tryOfferWaitingOnPressure(pending, -1, admission::holdAtPressure))
            assertSame(pending, worker.dequeue())
            assertNull(worker.dequeue())
        } finally { worker.close() }
    }

    @Test fun inFlightPublicationCannotRegressPanelWindowOrOldPeaks() {
        for (initialAdmission in listOf(false, true)) {
            val session = if (initialAdmission) 142L else 141L
            val telemetry = ReceiverTelemetrySession({ true })
            TelemetryRegistry.beginReceiver(session, telemetry)
            val captured = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val worker = object : TrackWorker("panel-window-$session", 3, { _, _ -> fail("not started") }, 2) {
                override fun step() {}
                override fun release() {}
            }.also { it.statisticsEnabled = true; it.diagnosticSession = session; it.diagnosticGeneration = 3 }
            val field = TrackWorker::class.java.getDeclaredField("queueObservation").apply { isAccessible = true }
            fun observation() = (field.get(worker) as AtomicReference<*>).get()!!
            fun window(): Long = observation().javaClass.getDeclaredField("window").apply { isAccessible = true }
                .getLong(observation())
            fun sequence(): Long = observation().javaClass.getDeclaredField("sequence").apply { isAccessible = true }
                .getLong(observation())
            val admission = Thread {
                try { checkNotNull(worker.tryOffer(AccessUnit(12, ByteArray(4)))) }
                catch (error: Throwable) { failure.compareAndSet(null, error) }
            }
            try {
                if (initialAdmission) assertNull(worker.tryOffer(AccessUnit(10, ByteArray(1))))
                assertEquals(if (initialAdmission) 1L else 0L, sequence())
                worker.afterRejectionReservationForTest = {
                    captured.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                admission.start()
                assertTrue(captured.await(3, TimeUnit.SECONDS))
                if (initialAdmission) assertEquals(1, checkNotNull(worker.panelQueueStatistics()).entries)
                else assertNull(worker.panelQueueStatistics())
                assertEquals(1L, window())
                release.countDown()
                admission.join(3000)
                assertFalse(admission.isAlive)
                assertNull(failure.get())
                assertEquals(1L, window())
                assertEquals(if (initialAdmission) 1 else 0, worker.queueStatistics().entries)
                assertEquals(if (initialAdmission) 1 else 0, worker.queueStatistics().peakEntries)
                assertTrue(worker.queueStatistics().lastRejected)
                assertEquals(12L, checkNotNull(worker.queueStatistics().lastPressure).incomingPtsUs)
                assertNull(worker.tryOffer(AccessUnit(11, ByteArray(1))))
                assertEquals(if (initialAdmission) 2 else 1, worker.queueStatistics().peakEntries)
                assertEquals(1L, window())
            } finally {
                release.countDown()
                if (admission.state != Thread.State.NEW) admission.join(3000)
                worker.close()
                TelemetryRegistry.end("receiver", telemetry)
                telemetry.requestFinal(false, System.nanoTime())
            }
        }
    }

    @Test fun liveQueuePublishesRequestedCoherentStateWithoutPerPacketSnapshots() {
        val worker = object : TrackWorker("live-queue", 100, { _, _ -> fail("not started") }, 2) {
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 42; it.diagnosticGeneration = 3 }
        try {
            val source = worker.liveQueueSource()
            assertNull(worker.tryOffer(AccessUnit(1, ByteArray(3))))
            assertNull(source.latest())
            val request = source.request()
            assertNull(worker.tryOffer(AccessUnit(2, ByteArray(4))))
            val sample = checkNotNull(source.latest())
            assertEquals(request, sample.requestId)
            assertEquals(42, sample.session)
            assertEquals(3, sample.generation)
            assertEquals(2, sample.entries)
            assertEquals(7, sample.bytes)
            assertNotNull(sample.oldestAtNs)
            assertNull(worker.tryOffer(AccessUnit(3, ByteArray(5))))
            assertSame(sample, source.latest())
        } finally { worker.close() }
    }
    @Test fun delayedAdmissionCallbackDoesNotBlockDequeueAndCarriesQueueOrder() {
        val admissionEntered = CountDownLatch(1)
        val releaseAdmission = CountDownLatch(1)
        val dequeueAttempted = CountDownLatch(1)
        val dequeueDone = CountDownLatch(1)
        val events = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        val failure = AtomicReference<Throwable>()
        val worker = object : TrackWorker("ordered-history", 10, { _, _ -> fail("not started") }, 2) {
            fun dequeue() = next()
            override fun packetEvent(kind: String, packet: AccessUnit, queued: Int, sequence: Long, atNs: Long) {
                if (kind == "admit") {
                    admissionEntered.countDown()
                    check(releaseAdmission.await(3, TimeUnit.SECONDS))
                }
                events.add("$kind:${packet.ptsUs}:$queued" to sequence)
            }
            override fun step() {}
            override fun release() {}
        }
        val packet = AccessUnit(12, ByteArray(1))
        val admission = Thread {
            try { check(worker.tryOffer(packet) == null) }
            catch (error: Throwable) { failure.compareAndSet(null, error) }
        }
        val dequeue = Thread {
            try {
                dequeueAttempted.countDown()
                check(worker.dequeue() == packet)
            } catch (error: Throwable) { failure.compareAndSet(null, error) }
            finally { dequeueDone.countDown() }
        }
        try {
            admission.start()
            assertTrue(admissionEntered.await(3, TimeUnit.SECONDS))
            dequeue.start()
            assertTrue(dequeueAttempted.await(3, TimeUnit.SECONDS))
            assertTrue(dequeueDone.await(3, TimeUnit.SECONDS))
        } finally {
            releaseAdmission.countDown()
            admission.join(3000)
            if (dequeue.state != Thread.State.NEW) dequeue.join(3000)
            worker.close()
        }
        assertNull(failure.get())
        assertFalse(admission.isAlive)
        assertFalse(dequeue.isAlive)
        assertEquals(listOf("dequeue:12:0", "admit:12:1"), events.map { it.first })
        assertTrue(events[1].second < events[0].second)
    }

    @Test fun delayedRejectionCommitKeepsPreDequeueCheckpointWithoutBlockingDequeue() {
        val telemetry = ReceiverTelemetrySession({ true })
        TelemetryRegistry.beginReceiver(139, telemetry)
        val detecting = CountDownLatch(1)
        val releaseDetection = CountDownLatch(1)
        val dequeueAttempted = CountDownLatch(1)
        val dequeueDone = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val worker = object : TrackWorker("ordered-freeze", 1, { _, _ -> fail("not started") }, 2) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 139; it.diagnosticGeneration = 3 }
        val rejected = AtomicReference<QueuePressure>()
        val admission = Thread {
            try { rejected.set(checkNotNull(worker.tryOffer(AccessUnit(11, ByteArray(1))))) }
            catch (error: Throwable) { failure.compareAndSet(null, error) }
        }
        val dequeue = Thread {
            try {
                dequeueAttempted.countDown()
                checkNotNull(worker.dequeue())
            } catch (error: Throwable) { failure.compareAndSet(null, error) }
            finally { dequeueDone.countDown() }
        }
        try {
            assertNull(worker.tryOffer(AccessUnit(10, ByteArray(1))))
            worker.afterRejectionReservationForTest = {
                detecting.countDown()
                check(releaseDetection.await(3, TimeUnit.SECONDS))
            }
            admission.start()
            assertTrue(detecting.await(3, TimeUnit.SECONDS))
            dequeue.start()
            assertTrue(dequeueAttempted.await(3, TimeUnit.SECONDS))
            assertTrue(dequeueDone.await(3, TimeUnit.SECONDS))
            releaseDetection.countDown()
            admission.join(3000)
            dequeue.join(3000)
            assertNull(failure.get())
            assertFalse(admission.isAlive)
            assertFalse(dequeue.isAlive)
            TelemetryRegistry.end("receiver", telemetry)
            val batch = SessionTelemetryProtocol.parse(checkNotNull(
                telemetry.requestFinal(true, System.nanoTime() + 1_000_000_000L)).payload)
            val input = batch.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.INPUT.ordinal && it.value == 1L }
            assertEquals(11L, input.detail[1])
            assertEquals(-1L, input.detail[13])
            assertEquals(-1L, input.detail[14])
            val capture = batch.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.CAPTURE.ordinal }
            assertEquals(rejected.get().detectedAtNs, capture.atNs)
        } finally {
            releaseDetection.countDown()
            admission.join(3000)
            if (dequeue.state != Thread.State.NEW) dequeue.join(3000)
            worker.close()
            TelemetryRegistry.end("receiver", telemetry)
            telemetry.requestFinal(false, System.nanoTime())
        }
    }

    @Test fun reorderedQueueStatisticsAndReservationsFollowFifoChanges() {
        val worker = object : TrackWorker("queue-snapshot", 20, { _, _ -> fail("not started") }, 2,
            maxPackets = 5, maxSpanUs = 100) {
            fun dequeue() = next()
            fun reserve(bytes: Int) = reserveInputBytes(bytes)
            fun releaseReservation(bytes: Int) = releaseInputReservation(bytes)
            override fun step() {}
            override fun release() {}
        }.also { it.statisticsEnabled = true }
        try {
            listOf(50L, 10, 90, 10).forEach { assertNull(worker.tryOffer(AccessUnit(it, ByteArray(3)))) }
            assertEquals(12, worker.queueStatistics().bytes)
            assertEquals(80L, worker.queueStatistics().spanUs)
            assertTrue(worker.reserve(8))
            assertEquals(QueueLimit.BYTES, worker.tryOffer(AccessUnit(50, ByteArray(1)))?.limit)
            assertEquals(50L, worker.dequeue()?.ptsUs)
            assertEquals(10L, worker.dequeue()?.ptsUs)
            assertEquals(80L, worker.queueStatistics().spanUs)
            assertEquals(90L, worker.dequeue()?.ptsUs)
            assertEquals(0L, worker.queueStatistics().spanUs)
            worker.releaseReservation(8)
            assertNull(worker.tryOffer(AccessUnit(110, ByteArray(1))))
            assertEquals(100L, worker.queueStatistics().spanUs)
            assertEquals(QueueLimit.PTS, worker.tryOffer(AccessUnit(111, ByteArray(1)))?.limit)
        } finally { worker.close() }
    }

    @Test fun nonRecoveryAdmissionClaimsTransientPressureBeforeSuccessfulRetry() {
        val timing = DiagnosticAudioTiming()
        val checking = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val worker = object : TrackWorker("timing-transient", 1, { _, _ -> fail("not started") }, 2) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 137; it.diagnosticGeneration = 3 }
        fun packet(pts: Long) = AccessUnit(pts, ByteArray(1)).also {
            it.diagnosticAudioTiming = timing
            it.diagnosticPacketId = timing.packetId()
        }
        try {
            assertNull(worker.tryOffer(packet(1)))
            worker.afterAdmissionPressureForTest = { checking.countDown() }
            Thread {
                try {
                    check(checking.await(3, TimeUnit.SECONDS))
                    worker.dequeue()
                } finally { drained.countDown() }
            }.start()
            worker.offer(packet(2))
            assertTrue(drained.await(3, TimeUnit.SECONDS))
            assertEquals(QueueLimit.BYTES.ordinal, checkNotNull(timing.firstPressure()).reason)
        } finally { worker.close() }
    }

    @Test fun decodedByteReservationClaimsMarkerOnInitialFailure() {
        val recorder = RemoteDiagnostics.recorder
        recorder.revoke()
        recorder.unrestricted()
        val worker = object : TrackWorker("timing-reservation", 1, { _, _ -> fail("not started") }, 2) {
            fun reserve(bytes: Int) = reserveInputBytes(bytes)
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 138; it.diagnosticGeneration = 4 }
        try {
            recorder.grantConsent()
            recorder.sessionStarted("receiver", 138)
            recorder.start("receiver", 138, setOf("audio.timing"), 10000, 100)
            assertFalse(worker.reserve(2))
            val marker = checkNotNull(recorder.audioTiming(138)?.firstPressure())
            assertEquals(DiagnosticAudioTiming.RESERVATION_BYTES, marker.reason)
            assertEquals(4, marker.generation)
        } finally {
            try { worker.close() } finally {
                try { recorder.revoke() } finally { recorder.sessionEnded("receiver", 138) }
            }
        }
    }

    @Test fun audioTimingRetainsInitialPressureWhenRetrySucceeds() {
        val timing = DiagnosticAudioTiming()
        val worker = object : TrackWorker("timing-pressure", 1, { _, _ -> fail("not started") }, 2) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 137; it.diagnosticGeneration = 3 }
        fun packet(pts: Long) = AccessUnit(pts, ByteArray(1)).also {
            it.diagnosticAudioTiming = timing
            it.diagnosticPacketId = timing.packetId()
        }
        try {
            val first = packet(1)
            val second = packet(2)
            assertNull(worker.tryOffer(first))
            assertEquals(QueueLimit.BYTES, checkNotNull(worker.tryOffer(second)).limit)
            val marker = checkNotNull(timing.firstPressure())
            assertEquals(137L, marker.session)
            assertEquals(3, marker.generation)
            assertEquals(QueueLimit.BYTES.ordinal, marker.reason)
            assertEquals(first, worker.dequeue())
            assertNull(worker.tryOffer(second))
            assertEquals(marker, timing.firstPressure())
            val events = timing.drain(DiagnosticAudioTiming.CAPACITY)
            assertTrue(events.any { it.packetId == first.diagnosticPacketId &&
                it.type == DiagnosticAudioTiming.DEQUEUED })
            assertEquals(listOf(DiagnosticAudioTiming.ADMISSION_CHECK, DiagnosticAudioTiming.ADMISSION_PRESSURE,
                DiagnosticAudioTiming.ADMISSION_CHECK, DiagnosticAudioTiming.ADMITTED),
                events.filter { it.packetId == second.diagnosticPacketId }.map { it.type })
        } finally { worker.close() }
    }

    @Test fun retainedDecodedInputSharesTheEncodedByteCapWithoutRelaxingItsPtsLimit() {
        val worker = object : TrackWorker("retained-input", 10, { _, _ -> fail("not started") }, 2) {
            fun retain(bytes: Int) = reserveInputBytes(bytes).also { if (it) retainDecodedInput(bytes) }
            fun discard(bytes: Int) = releaseDecodedInput(bytes)
            fun reservation(bytes: Int) = reservationPressure(bytes)
            override fun step() {}
            override fun release() {}
        }
        try {
            assertTrue(worker.retain(8))
            assertNull(worker.tryOffer(AccessUnit(0, ByteArray(2))))
            assertFalse(worker.retain(1))
            val pressure = checkNotNull(worker.tryOffer(AccessUnit(1, ByteArray(1))))
            assertEquals(QueueLimit.BYTES, pressure.limit)
            assertEquals(10, pressure.queuedBytes)
            assertEquals(11L, pressure.attemptedBytes)
            assertEquals(1L, pressure.incomingPtsUs)
            assertEquals(2, pressure.encodedBytes)
            assertEquals(8, pressure.retainedDecodedBytes)
            assertTrue(pressure.detectedAtNs > 0)
            val reservation = checkNotNull(worker.reservation(1))
            assertEquals(QueueLimit.BYTES, reservation.limit)
            assertEquals(11L, reservation.attemptedBytes)
            assertEquals(2, reservation.encodedBytes)
            assertEquals(8, reservation.retainedDecodedBytes)
            assertTrue(reservation.reservationPressure)
            worker.discard(8)
            assertNull(worker.tryOffer(AccessUnit(250_000, ByteArray(1))))
            assertEquals(QueueLimit.PTS, checkNotNull(
                worker.tryOffer(AccessUnit(250_001, ByteArray(1)))).limit)
        } finally { worker.close() }
    }

    @Test fun rejectionFreezesAlreadyPublishedCausalCheckpointsAtDetection() {
        val telemetry = ReceiverTelemetrySession({ true })
        TelemetryRegistry.beginReceiver(136, telemetry)
        val worker = object : TrackWorker("reject-freeze", 1, { _, _ -> fail("not started") }, 2) {
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 136; it.diagnosticGeneration = 3 }
        try {
            val old = LongArray(17) { 1 }
            val newer = LongArray(17) { 2 }
            TelemetryRegistry.causal(136, CausalEvidence.Stage.WORKER, 3, *old, atNs = 1)
            assertNull(worker.tryOffer(AccessUnit(10, ByteArray(1))))
            val rejected = checkNotNull(worker.tryOffer(AccessUnit(11, ByteArray(1))))
            TelemetryRegistry.causal(136, CausalEvidence.Stage.WORKER, 3, *newer, atNs = rejected.detectedAtNs + 1)
            TelemetryRegistry.end("receiver", telemetry)
            val batch = SessionTelemetryProtocol.parse(checkNotNull(
                telemetry.requestFinal(true, System.nanoTime() + 1_000_000_000L)).payload)
            val frozen = batch.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.WORKER.ordinal && it.value == 1L }
            assertEquals(old.toList(), frozen.detail)
            val capture = batch.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.CAPTURE.ordinal }
            assertEquals(rejected.detectedAtNs, capture.atNs)
            val snapshot = batch.state.single { it.kind == DiagnosticKind.AUDIO_QUEUE.ordinal + 1 &&
                it.stage == DiagnosticStage.REJECTED.ordinal }
            assertEquals(rejected.detectedAtNs, snapshot.atNs)
            assertEquals(11L, snapshot.value)
            assertEquals(listOf(1L, 0L, 1L, 2L, 1L, QueueLimit.BYTES.ordinal.toLong()), snapshot.detail)
        } finally {
            worker.close()
            TelemetryRegistry.end("receiver", telemetry)
            telemetry.requestFinal(false, System.nanoTime())
        }
    }

    @Test fun queueAdmitThenDequeuePublishesEmptyDuringIdleAndFinal() {
        val published = CountDownLatch(1)
        val periodic = AtomicReference<ByteArray>()
        val telemetry = ReceiverTelemetrySession({ bytes -> periodic.set(bytes); published.countDown(); true })
        TelemetryRegistry.beginReceiver(135, telemetry)
        val worker = object : TrackWorker("telemetry-queue", 1024, { _, _ -> fail("not started") }, 2) {
            fun dequeue() = next()
            override fun step() {}
            override fun release() {}
        }.also { it.diagnosticSession = 135; it.diagnosticGeneration = 1 }
        fun assertEmpty(batch: SessionTelemetryProtocol.Batch) {
            val queue = batch.state.single { it.kind == TelemetryRow.EVIDENCE_KIND &&
                it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal && it.track == 2 }
            assertEquals(listOf(0L, 0L, 0L, -1L), queue.detail)
            val metrics = batch.state.single { it.kind == DiagnosticKind.entries.size + 1 && it.track == 2 }
            assertEquals(0L, metrics.detail[0])
        }
        try {
            worker.offer(AccessUnit(10_000, ByteArray(100)))
            assertNotNull(worker.dequeue())
            assertTrue(published.await(3, TimeUnit.SECONDS))
            assertEmpty(SessionTelemetryProtocol.parse(periodic.get()))
            worker.close()
            TelemetryRegistry.end("receiver", telemetry)
            assertEmpty(SessionTelemetryProtocol.parse(checkNotNull(
                telemetry.requestFinal(true, System.nanoTime() + 1_000_000_000L)).payload))
        } finally {
            worker.close()
            TelemetryRegistry.end("receiver", telemetry)
            telemetry.requestFinal(false, System.nanoTime() + 1_000_000_000L)
        }
    }

    @Test fun busyWorkersDoNotCrowdOutReadyMilestones() {
        val telemetry = ReceiverTelemetrySession({ true })
        TelemetryRegistry.beginReceiver(134, telemetry)
        val busy = CountDownLatch(2)
        val blocked = CountDownLatch(1)
        val workers = (1..2).map { track ->
            val loops = AtomicInteger()
            object : TrackWorker("telemetry-storm-$track", 1024, { _, _ -> fail("worker failure") }, track) {
                override fun step() {
                    if (loops.incrementAndGet() == 512) {
                        busy.countDown()
                        blocked.await()
                    }
                }
                override fun release() {}
            }.also { it.diagnosticSession = 134; it.diagnosticGeneration = 1 }
        }
        try {
            workers.forEach { it.start() }
            assertTrue(busy.await(2, TimeUnit.SECONDS))
            val ready = org.screencopy.receiver.protocol.Message.json(
                org.screencopy.receiver.protocol.Type.STREAM_READY, org.json.JSONObject(), 134, 1, 1)
            org.screencopy.receiver.net.ControlWriter.observeReadyBoundary(
                ready, org.screencopy.receiver.net.ControlWriter.Boundary.WRITTEN)
            workers.forEach { it.close() }
            TelemetryRegistry.end("receiver", telemetry)
            val batch = SessionTelemetryProtocol.parse(checkNotNull(
                telemetry.requestFinal(true, System.nanoTime() + 1_000_000_000L)).payload)
            assertEquals(0L, batch.dropped)
            assertTrue(batch.events.any { it.kind == TelemetryRow.EVIDENCE_KIND &&
                it.stage == IncidentEvidence.Stage.READY_WRITTEN.ordinal })
            assertEquals(setOf(1, 2), batch.state.filter { it.kind == TelemetryRow.EVIDENCE_KIND &&
                it.stage == IncidentEvidence.Stage.WORKER_END.ordinal }.map { it.track }.toSet())
        } finally {
            blocked.countDown()
            workers.forEach { it.close() }
            TelemetryRegistry.end("receiver", telemetry)
            telemetry.requestFinal(false, System.nanoTime() + 1_000_000_000L)
        }
    }

    @Test fun automaticQueueSamplesBothTracksWithoutStatisticsOrLiveDiagnostics() {
        RemoteDiagnostics.recorder.revoke()
        val telemetry = ReceiverTelemetrySession({ true })
        TelemetryRegistry.beginReceiver(133, telemetry)
        val workers = (1..2).map { track ->
            object : TrackWorker("telemetry-$track", 1024, { _, _ -> fail("not started") }, track) {
                override fun step() {}
                override fun release() {}
            }.also { it.diagnosticSession = 133; it.diagnosticGeneration = 1 }
        }
        try {
            workers.forEachIndexed { index, worker -> worker.offer(AccessUnit(10_000L + index, ByteArray(100))) }
            workers.forEach { it.close() }
            TelemetryRegistry.end("receiver", telemetry)
            val final = checkNotNull(telemetry.requestFinal(true, System.nanoTime() + 1_000_000_000L))
            val state = SessionTelemetryProtocol.parse(final.payload).state
            val rows = state.filter {
                it.kind == TelemetryRow.EVIDENCE_KIND &&
                    it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal
            }
            assertEquals(setOf(1, 2), rows.map { it.track }.toSet())
            rows.forEach {
                assertEquals(listOf(0L, 0L, 0L, -1L), it.detail)
            }
            val metrics = state.filter {
                it.kind == DiagnosticKind.entries.size + 1 && it.stage == DiagnosticStage.SAMPLE.ordinal
            }
            assertEquals(setOf(1, 2), metrics.map { it.track }.toSet())
            metrics.forEach {
                assertEquals(listOf(0L, 48L, 0L, 1024L, -1L), it.detail)
            }
            assertFalse(RemoteDiagnostics.recorder.collecting)
        } finally {
            workers.forEach { it.close() }
            TelemetryRegistry.end("receiver", telemetry)
            telemetry.requestFinal(false, System.nanoTime() + 1_000_000_000L)
        }
    }

    @Test fun setupRunsOnceOnEachWorkerBeforeServicingAndRetirementStillReleases() {
        val creator = Thread.currentThread()
        val workers = mutableSetOf<Thread>()
        repeat(2) {
            val calls = AtomicInteger()
            val setupThread = AtomicReference<Thread>()
            val serviced = CountDownLatch(1)
            val blocked = CountDownLatch(1)
            val released = AtomicInteger()
            val errors = ConcurrentLinkedQueue<String>()
            val worker = object : TrackWorker("scheduled-track-$it", 1024,
                { code, detail -> errors.add("$code: $detail") }, prepareThread = {
                    calls.incrementAndGet()
                    setupThread.set(Thread.currentThread())
                }) {
                override fun step() {
                    assertEquals(1, calls.get())
                    assertSame(setupThread.get(), Thread.currentThread())
                    serviced.countDown()
                    blocked.await()
                }
                override fun release() { released.incrementAndGet() }
            }
            assertEquals(0, calls.get())
            try {
                worker.start()
                assertTrue(serviced.await(2, TimeUnit.SECONDS))
            } finally { worker.close() }
            assertNotSame(creator, setupThread.get())
            assertTrue(workers.add(setupThread.get()))
            assertEquals(1, calls.get())
            assertEquals(1, released.get())
            assertTrue(errors.toString(), errors.isEmpty())
        }
    }

    @Test fun unexpectedSetupFailureUsesExistingFailureChannelAndDoesNotService() {
        val failed = CountDownLatch(1)
        val errors = ConcurrentLinkedQueue<String>()
        val steps = AtomicInteger()
        val releases = AtomicInteger()
        val worker = object : TrackWorker("failed-scheduling", 1024,
            { code, detail -> errors.add("$code: $detail"); failed.countDown() },
            prepareThread = { throw IllegalArgumentException("invalid scheduling request") }) {
            override fun step() { steps.incrementAndGet() }
            override fun release() { releases.incrementAndGet() }
        }
        try {
            worker.start()
            assertTrue(failed.await(2, TimeUnit.SECONDS))
        } finally { worker.close() }
        assertEquals(0, steps.get())
        assertEquals(1, releases.get())
        assertEquals(listOf("DECODER_FAILED: Playback failed: invalid scheduling request"), errors.toList())
    }

    @Test fun priorityReadbackDenialWarnsButDoesNotPreventMediaServicing() {
        val warnings = ConcurrentLinkedQueue<String>()
        val errors = ConcurrentLinkedQueue<String>()
        val serviced = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val worker = object : TrackWorker("denied-scheduling", 1024,
            { code, detail -> errors.add("$code: $detail") }, prepareThread = {
                MediaThreadDiagnostic.report(MediaThreadRole.AUDIO,
                    { throw SecurityException() }, {}, warnings::add)
            }) {
            override fun step() { serviced.countDown(); blocked.await() }
            override fun release() {}
        }
        try {
            worker.start()
            assertTrue(serviced.await(2, TimeUnit.SECONDS))
        } finally { worker.close() }
        assertEquals(1, warnings.size)
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test fun closingAnUnstartedWorkerDoesNotApplyPriorityOnTheClosingThread() {
        val setups = AtomicInteger()
        val releases = AtomicInteger()
        val worker = object : TrackWorker("unstarted-scheduling", 1024,
            { _, _ -> fail("Worker was not started") }, prepareThread = { setups.incrementAndGet() }) {
            override fun step() { fail("Worker was not started") }
            override fun release() { releases.incrementAndGet() }
        }
        worker.close()
        assertEquals(0, setups.get())
        assertEquals(1, releases.get())
    }
}
