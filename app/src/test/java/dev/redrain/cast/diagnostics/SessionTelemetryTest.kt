package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.StrictJson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SessionTelemetryTest {
    @Test fun senderQueuePublicationUsesLastCoherentStateDuringConcurrentUpdate() {
        val collector = SessionTelemetryCollector { 900 }
        val source = SenderQueueState(2)
        source.update(1, 2, 30, 40, 50, 60, true, true, 70, 80, 90, 100, 200)
        collector.senderQueueState(source)
        fun rows() = SessionTelemetryProtocol.parse(collector.publish()).state.associateBy { it.kind }
        val first = rows()
        val evidence = first.getValue(TelemetryRow.EVIDENCE_KIND)
        val metrics = first.getValue(DiagnosticKind.entries.size + 1)
        assertEquals(listOf(2L, 30L, 40L, 50L, 1L, 80L, 100L), evidence.detail)
        assertEquals(listOf(2L, 1024L, 30L, 200L, 60L, 1L, 1L, 70L, 90L, 100L), metrics.detail)
        val version = SenderQueueState::class.java.getDeclaredField("version").apply { isAccessible = true }
        version.setLong(source, version.getLong(source) + 1)
        assertEquals(first, rows())
        version.setLong(source, version.getLong(source) + 1)
        source.update(2, 0, 0, 0, -1, -1, false, false, 0, -1, -1, 110, 200)
        collector.senderQueueState(source)
        val latest = rows().getValue(TelemetryRow.EVIDENCE_KIND)
        assertEquals(2, latest.generation)
        assertEquals(listOf(0L, 0L, 0L, -1L, 0L, -1L, 110L), latest.detail)
    }

    private fun row(value: Long = 1, detail: List<Long> = emptyList()) =
        TelemetryRow(1, 2, 1, 1, 100, value, detail)

    @Test fun retirementLossHasReservedSpaceEvenWhenFinalIsSaturated() {
        val collector = SessionTelemetryCollector { Long.MAX_VALUE }
        repeat(64) { collector.state(it, row(it.toLong(), List(15) { Long.MIN_VALUE })) }
        repeat(128) { collector.event(row(it.toLong(), List(15) { Long.MAX_VALUE })) }
        val loss = ControlRetirementLoss(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        val payload = collector.publish(final = true, controlRetirementLoss = loss)
        assertTrue(payload.size <= SessionTelemetryProtocol.MAX_BATCH_BYTES)
        val result = SessionTelemetryProtocol.parse(payload, "receiver")
        assertEquals(loss, result.controlRetirementLoss)
        assertEquals(ControlRetirementLoss.MARKER, result.events.first().value)
        assertTrue(result.events.size <= 64)
        assertNotEquals(DiagnosticBuild.MARKER, ControlRetirementLoss.MARKER)
        val root = StrictJson.decode(payload)
        assertEquals(setOf("state", "message", "version", "seq", "atNs", "final", "current",
            "events", "firstPressure", "firstFailure", "dropped", "coalesced", "omitted", "unsent"),
            root.keys().asSequence().toSet())
        assertNull(SessionTelemetryProtocol.parse(SessionTelemetryCollector().publish(final = true),
            "receiver").controlRetirementLoss)
    }

    @Test fun retirementLossRejectsMalformedOrMisplacedRows() {
        val payload = SessionTelemetryCollector { 1 }.publish(final = true,
            controlRetirementLoss = ControlRetirementLoss(1, 2, 3))
        fun root() = StrictJson.decode(payload)
        fun reject(json: JSONObject, role: String = "receiver") {
            assertThrows(ProtocolException::class.java) {
                SessionTelemetryProtocol.parse(json.toString().toByteArray(Charsets.UTF_8), role)
            }
        }
        reject(root(), "sender")
        reject(root().put("final", false))
        reject(root().apply {
            val events = getJSONArray("events")
            getJSONArray("current").put(events.getJSONArray(0))
            events.remove(0)
        })
        reject(root().apply { getJSONArray("events").put(getJSONArray("events").getJSONArray(0)) })
        reject(root().apply { getJSONArray("events").getJSONArray(0).put(2, 1) })
        reject(root().apply { getJSONArray("events").getJSONArray(0).put(3, 1) })
        reject(root().apply { getJSONArray("events").getJSONArray(0).getJSONArray(6).put(0, "-1") })
        reject(root().apply { getJSONArray("events").getJSONArray(0).getJSONArray(6).put(0, "01") })
        reject(root().apply { getJSONArray("events").getJSONArray(0).getJSONArray(6).remove(2) })
    }

    @Test fun compactQueueObservationsCoalesceWithOriginalGenerationAndTimestamp() {
        val collector = SessionTelemetryCollector { 900 }
        collector.receiverQueueObservation(ReceiverQueueObservation(
            DiagnosticStage.ADMITTED, 1, 10, 100, 8, DiagnosticReason.NONE))
        collector.receiverQueueObservation(ReceiverQueueObservation(
            DiagnosticStage.REJECTED, 2, 20, 200, 16, DiagnosticReason.CAPACITY))
        val batch = SessionTelemetryProtocol.parse(collector.publish(final = true))
        val value = batch.state.single()
        assertEquals(2, value.generation)
        assertEquals(20L, value.atNs)
        assertEquals(200L, value.value)
        assertEquals(DiagnosticStage.REJECTED.ordinal, value.stage)
        assertEquals(listOf(16L, -1, DiagnosticReason.CAPACITY.ordinal.toLong(),
            DiagnosticPoint.QUEUE.ordinal.toLong(), 0), value.detail)
        assertEquals(1, batch.coalesced)
    }

    @Test fun delayedQueueObservationCannotReplaceNewerBoundary() {
        val collector = SessionTelemetryCollector { 900 }
        collector.receiverQueueObservation(ReceiverQueueObservation(
            DiagnosticStage.COMPLETE, 1, 200, 200, 0, DiagnosticReason.NONE, 2))
        collector.receiverQueueObservation(ReceiverQueueObservation(
            DiagnosticStage.ADMITTED, 1, 100, 100, 8, DiagnosticReason.NONE, 1))
        val batch = SessionTelemetryProtocol.parse(collector.publish(final = true))
        assertEquals(DiagnosticStage.COMPLETE.ordinal, batch.state.single().stage)
        assertEquals(200L, batch.state.single().value)
        assertEquals(1L, batch.coalesced)
    }

    @Test fun rowSizeValidationMatchesDecimalEncodingAtBoundaries() {
        fun encodedSize(value: Long, detail: List<Long>) =
            16 + "1".length * 3 + Int.MAX_VALUE.toString().length + Long.MAX_VALUE.toString().length +
                value.toString().length + detail.sumOf { it.toString().length + 3 }
        fun checkSize(value: Long, detail: List<Long>) {
            val expected = encodedSize(value, detail)
            if (expected <= 512) {
                TelemetryRow(1, 2, 1, Int.MAX_VALUE, Long.MAX_VALUE, value, detail)
            } else {
                assertThrows(IllegalArgumentException::class.java) {
                    TelemetryRow(1, 2, 1, Int.MAX_VALUE, Long.MAX_VALUE, value, detail)
                }
            }
        }
        val atLimit = List(20) { if (it < 4) Long.MIN_VALUE else Long.MAX_VALUE }
        val aboveLimit = List(20) { if (it < 5) Long.MIN_VALUE else Long.MAX_VALUE }
        assertEquals(512, encodedSize(Long.MIN_VALUE, atLimit))
        assertEquals(513, encodedSize(Long.MIN_VALUE, aboveLimit))
        checkSize(Long.MIN_VALUE, atLimit)
        checkSize(Long.MIN_VALUE, aboveLimit)
        val values = mutableListOf(0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)
        var power = 1L
        repeat(19) {
            values.addAll(listOf(power - 1, power, power + 1, -power + 1, -power, -power - 1))
            if (it < 18) power *= 10
        }
        values.forEach { value ->
            checkSize(value, List(20) { if (it < 10) Long.MIN_VALUE else value })
            checkSize(value, List(20) { value })
        }
    }

    @Test fun delayedQueueStateCannotReplaceNewerState() {
        val collector = SessionTelemetryCollector { 900 }
        fun snapshot(count: Int, at: Long) = ReceiverQueueSnapshot(
            2, 1, count, count * 10, count * 100L, null, 48, 1000, at, at, at)
        collector.receiverQueueState(snapshot(0, 200))
        collector.receiverQueueState(snapshot(1, 100))
        val batch = SessionTelemetryProtocol.parse(collector.publish(final = true))
        val evidence = batch.state.single { it.kind == TelemetryRow.EVIDENCE_KIND &&
            it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal }
        assertEquals(0L, evidence.detail[0])
        assertEquals(2L, batch.coalesced)
    }

    @Test fun queueStateMaterializationDoesNotBlockNewerQueueSnapshots() {
        val collector = SessionTelemetryCollector { 900 }
        fun snapshot(generation: Int, count: Int) = ReceiverQueueSnapshot(
            2, generation, count, count * 10, count * 100L, 10, 48, 1000, 2_000_010, 20, 21)
        collector.receiverQueueState(snapshot(1, 1))
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val first = AtomicBoolean(true)
        collector.beforeQueueRowForTest = {
            if (first.compareAndSet(true, false)) {
                reading.countDown()
                check(resume.await(3, TimeUnit.SECONDS))
            }
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val publishing = executor.submit<ByteArray> { collector.publish() }
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            executor.submit { collector.receiverQueueState(snapshot(2, 2)) }.get(2, TimeUnit.SECONDS)
            resume.countDown()
            val firstBatch = SessionTelemetryProtocol.parse(publishing.get(3, TimeUnit.SECONDS))
            val evidence = firstBatch.state.single { it.kind == TelemetryRow.EVIDENCE_KIND &&
                it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal }
            assertEquals(1, evidence.generation)
            assertEquals(listOf(1L, 10L, 100L, 10L), evidence.detail)
            val latest = SessionTelemetryProtocol.parse(collector.publish(final = true))
            val latestEvidence = latest.state.single { it.kind == TelemetryRow.EVIDENCE_KIND &&
                it.stage == IncidentEvidence.Stage.QUEUE_STATE.ordinal }
            val latestMetric = latest.state.single { it.kind == DiagnosticKind.entries.size + 1 &&
                it.stage == DiagnosticStage.SAMPLE.ordinal }
            assertEquals(2, latestEvidence.generation)
            assertEquals(listOf(2L, 20L, 200L, 10L), latestEvidence.detail)
            assertEquals(2, latestMetric.generation)
            assertEquals(200L, latestMetric.value)
            assertEquals(listOf(2L, 48L, 20L, 1000L, 2L), latestMetric.detail)
            assertEquals(2L, latest.coalesced)
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun boundedPublicationRetainsFirstCausesAcrossOverflow() {
        val collector = SessionTelemetryCollector { 123 }
        repeat(64) { collector.state(it, row(it.toLong(), List(15) { Long.MIN_VALUE })) }
        repeat(128) { collector.event(row(it.toLong(), List(15) { Long.MAX_VALUE })) }
        collector.event(row(999).copy(stage = DiagnosticStage.PRESSURE.ordinal, detail = listOf(0, 0, 0, 0, 1)), pressure = true)
        collector.event(row(1000).copy(stage = DiagnosticStage.FAILED.ordinal, detail = listOf(0, 0, 0, 0, 1)), failure = true)
        val bytes = collector.publish()
        assertTrue(bytes.size <= 8192)
        val batch = SessionTelemetryProtocol.parse(bytes)
        assertEquals(999, batch.firstPressure!!.value)
        assertEquals(1000, batch.firstFailure!!.value)
        assertTrue(batch.dropped >= 66)
        assertTrue(batch.omitted > 0)
        assertTrue(batch.state.size <= 64)
        assertTrue(batch.events.isNotEmpty())
        assertTrue(batch.events.size <= 64)
        val next = SessionTelemetryProtocol.parse(collector.publish(final = true))
        assertEquals(2, next.sequence)
        assertTrue(next.final)
        assertEquals(999, next.firstPressure!!.value)
        assertTrue(next.omitted >= batch.omitted)
    }

    @Test fun coalescingUnsentAndDefensiveCopiesAreAccounted() {
        val collector = SessionTelemetryCollector { 3 }
        val detail = mutableListOf(4L, 0, 0, 0, 1)
        val value = row(detail = detail).copy(stage = DiagnosticStage.PRESSURE.ordinal)
        collector.state(0, value)
        collector.state(0, value)
        collector.event(value, pressure = true)
        detail[0] = 9
        collector.publicationUnsent()
        val result = SessionTelemetryProtocol.parse(collector.publish())
        assertEquals(1, result.coalesced)
        assertEquals(1, result.unsent)
        assertEquals(listOf(4L, 0, 0, 0, 1), result.state.single().detail)
        assertEquals(listOf(4L, 0, 0, 0, 1), result.firstPressure!!.detail)
    }

    @Test fun concurrentPressureCaptureAndAnchorChooseTheSameTrigger() {
        val collector = SessionTelemetryCollector { 123 }
        collector.causal.record(TelemetryRow(CausalEvidence.KIND, CausalEvidence.Stage.BUILD.ordinal,
            2, 1, 50, 0, listOf(38, -1, CausalEvidence.LAYOUT)))
        repeat(128) { collector.event(row(it.toLong())) }
        val firstPublished = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val normalPublished = CountDownLatch(1)
        val firstGate = AtomicBoolean(true)
        collector.afterFaultPublicationForTest = {
            if (firstGate.compareAndSet(true, false)) {
                firstPublished.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
            }
        }
        val details = mutableListOf(0L, 0, 0, 0, 1)
        val first = row(901, details).copy(stage = DiagnosticStage.PRESSURE.ordinal)
        val second = first.copy(track = 2, generation = 2, atNs = 200, value = 902)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val firstEvent = executor.submit { collector.event(first, pressure = true) }
            assertTrue(firstPublished.await(2, TimeUnit.SECONDS))
            details[0] = 9
            val secondEvent = executor.submit {
                collector.event(row(903))
                normalPublished.countDown()
                collector.event(second, pressure = true)
            }
            assertTrue("Ordinary ingress must not wait for fault capture",
                normalPublished.await(2, TimeUnit.SECONDS))
            secondEvent.get(2, TimeUnit.SECONDS)
            val batch = SessionTelemetryProtocol.parse(collector.publish())
            val anchor = checkNotNull(batch.firstPressure)
            val capture = batch.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.CAPTURE.ordinal }
            assertEquals(first.value, anchor.value)
            assertEquals(first.generation, anchor.generation)
            assertEquals(anchor.generation, capture.generation)
            assertEquals(anchor.atNs, capture.atNs)
            assertEquals(anchor.track.toLong(), capture.detail[4])
            assertEquals(listOf(0L, 0, 0, 0, 1), anchor.detail)
            assertEquals(66L, batch.dropped)
            assertNull(batch.firstFailure)
            releaseFirst.countDown()
            firstEvent.get(2, TimeUnit.SECONDS)
            val repeated = SessionTelemetryProtocol.parse(collector.publish(final = true))
            assertEquals(anchor, repeated.firstPressure)
            assertEquals(capture, repeated.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.CAPTURE.ordinal })
        } finally {
            releaseFirst.countDown()
            executor.shutdownNow()
            collector.afterFaultPublicationForTest = null
        }
    }

    @Test fun earlierFailureCaptureDoesNotPreventIndependentFirstPressureSelection() {
        val collector = SessionTelemetryCollector { 123 }
        collector.causal.record(TelemetryRow(CausalEvidence.KIND, CausalEvidence.Stage.BUILD.ordinal,
            2, 1, 50, 0, listOf(38, -1, CausalEvidence.LAYOUT)))
        val failure = TelemetryRow(DiagnosticKind.SESSION.ordinal + 1, DiagnosticStage.FAILED.ordinal,
            2, 1, 100, 0, listOf(0, 0, 0, 0, 1))
        val pressure = row(902, listOf(0, 0, 0, 0, 1)).copy(
            stage = DiagnosticStage.PRESSURE.ordinal, generation = 2, atNs = 200)
        collector.event(failure, failure = true)
        collector.event(pressure, pressure = true, causalGeneration = 7)
        collector.event(pressure.copy(generation = 3, atNs = 300), pressure = true)
        val batch = SessionTelemetryProtocol.parse(collector.publish())
        val capture = batch.events.single { it.kind == CausalEvidence.KIND &&
            it.stage == CausalEvidence.Stage.CAPTURE.ordinal }
        assertEquals(failure, batch.firstFailure)
        assertEquals(pressure, batch.firstPressure)
        assertEquals(failure.generation, capture.generation)
        assertEquals(failure.atNs, capture.atNs)
        assertEquals(failure.track.toLong(), capture.detail[4])
    }

    @Test fun racingFailureAndPressurePublishOneCoherentFirstCapture() {
        val collector = SessionTelemetryCollector { 123 }
        collector.causal.record(TelemetryRow(CausalEvidence.KIND, CausalEvidence.Stage.BUILD.ordinal,
            2, 1, 50, 0, listOf(38, -1, CausalEvidence.LAYOUT)))
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        collector.afterFaultPublicationForTest = {
            if (first.compareAndSet(true, false)) {
                held.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
        }
        val failure = TelemetryRow(DiagnosticKind.SESSION.ordinal + 1, DiagnosticStage.FAILED.ordinal,
            2, 1, 100, 0, listOf(0, 0, 0, 0, 1))
        val pressure = row(902, listOf(0, 0, 0, 0, 1)).copy(
            stage = DiagnosticStage.PRESSURE.ordinal, generation = 2, atNs = 200)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val failing = executor.submit { collector.event(failure, failure = true) }
            assertTrue(held.await(2, TimeUnit.SECONDS))
            executor.submit { collector.event(pressure, pressure = true) }.get(2, TimeUnit.SECONDS)
            val batch = SessionTelemetryProtocol.parse(collector.publish())
            val capture = batch.events.single { it.kind == CausalEvidence.KIND &&
                it.stage == CausalEvidence.Stage.CAPTURE.ordinal }
            assertEquals(failure, batch.firstFailure)
            assertEquals(pressure, batch.firstPressure)
            assertEquals(failure.generation, capture.generation)
            assertEquals(failure.atNs, capture.atNs)
            assertEquals(failure.track.toLong(), capture.detail[4])
            release.countDown()
            failing.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun latestCleanupStateSurvivesCrowdedFinalPublication() {
        val collector = SessionTelemetryCollector { 3 }
        repeat(63) { collector.state(it, row(it.toLong(), List(20) { Long.MIN_VALUE })) }
        collector.state(63, row(1000))
        collector.state(63, row(1001))
        val final = SessionTelemetryProtocol.parse(collector.publish(final = true))
        assertTrue(final.omitted > 0)
        assertTrue(final.state.any { it.value == 1001L })
    }

    @Test fun staleOperationCompletionCannotClearNewGeneration() {
        val collector = SessionTelemetryCollector { 123 }
        fun op(stage: DiagnosticStage, generation: Int, id: Long) =
            TelemetryRow(DiagnosticKind.AUDIO_OUTPUT.ordinal + 1, stage.ordinal, 2, generation, 100, 1_000_000,
                listOf(64, -1, 0, DiagnosticPoint.WRITE.ordinal.toLong(), id))
        collector.operation(0, op(DiagnosticStage.BEGIN, 1, 1))
        collector.operation(0, op(DiagnosticStage.BEGIN, 2, 2))
        collector.operation(0, op(DiagnosticStage.COMPLETE, 1, 1))
        assertEquals(2, SessionTelemetryProtocol.parse(collector.publish()).state.single().generation)
        collector.operation(0, op(DiagnosticStage.COMPLETE, 2, 2))
        assertTrue(SessionTelemetryProtocol.parse(collector.publish()).state.isEmpty())
    }

    @Test fun operationCompletionMatchesIdAndKnownGeneration() {
        val collector = SessionTelemetryCollector { 123 }
        fun op(stage: DiagnosticStage, generation: Int, id: Long) =
            TelemetryRow(DiagnosticKind.TRANSPORT_HEALTH.ordinal + 1, stage.ordinal, 1, generation, 100, -1,
                listOf(-1, -1, 0, DiagnosticPoint.READ.ordinal.toLong(), id))
        fun inFlight() = SessionTelemetryProtocol.parse(collector.publish()).state

        collector.operation(10, op(DiagnosticStage.BEGIN, 0, 10), unknownGeneration = true)
        collector.operation(10, op(DiagnosticStage.COMPLETE, 3, 9))
        assertEquals(10, inFlight().single().detail[4])
        collector.operation(10, op(DiagnosticStage.COMPLETE, 3, 10))
        assertTrue(inFlight().isEmpty())
        collector.operation(10, op(DiagnosticStage.BEGIN, 0, 11), unknownGeneration = true)
        collector.operation(10, op(DiagnosticStage.FAILED, 4, 11))
        assertTrue(inFlight().isEmpty())
        collector.operation(10, op(DiagnosticStage.BEGIN, 2, 12))
        collector.operation(10, op(DiagnosticStage.COMPLETE, 3, 12))
        assertEquals(2, inFlight().single().generation)
        collector.operation(10, op(DiagnosticStage.COMPLETE, 2, 12))
        assertTrue(inFlight().isEmpty())
        collector.operation(10, op(DiagnosticStage.BEGIN, 0, 13))
        collector.operation(10, op(DiagnosticStage.COMPLETE, 1, 13))
        assertEquals(0, inFlight().single().generation)
    }

    @Test fun staleRecoveryCompletionCannotClearNewerTrackOperation() {
        val collector = SessionTelemetryCollector { 123 }
        fun op(stage: DiagnosticStage, generation: Int, point: DiagnosticPoint, id: Long) =
            TelemetryRow(DiagnosticKind.RECOVERY.ordinal + 1, stage.ordinal, 1, generation, id * 100, 0,
                listOf(0, 0, 0, point.ordinal.toLong(), id))
        val retire = op(DiagnosticStage.BEGIN, 1, DiagnosticPoint.RECOVERY_RETIRE, 10)
        val construct = op(DiagnosticStage.BEGIN, 2, DiagnosticPoint.RECOVERY_CONSTRUCT, 11)
        collector.operation(6, retire)
        collector.operation(6, construct)
        collector.operation(6, retire.copy(stage = DiagnosticStage.COMPLETE.ordinal))
        collector.operation(6, construct.copy(stage = DiagnosticStage.FAILED.ordinal, generation = 1))
        assertEquals(construct, SessionTelemetryProtocol.parse(collector.publish()).state.single())
        collector.operation(6, construct.copy(stage = DiagnosticStage.COMPLETE.ordinal))
        assertTrue(SessionTelemetryProtocol.parse(collector.publish()).state.isEmpty())
    }

    @Test fun futureCapabilitySchemasAreUnsupportedButMalformedVersionsStillReject() {
        fun supported(capability: JSONObject) =
            SessionTelemetryProtocol.supported(JSONObject().put("sessionTelemetry", capability))

        assertFalse(supported(JSONObject().put("version", 3)))
        assertFalse(supported(JSONObject().put("version", 3).put("newField", JSONObject().put("mode", "batch"))
            .put("intervalMs", "different schema")))
        for (invalid in listOf<Any>("2", 2.0, 0, -1, 2147483648L, JSONObject.NULL)) {
            assertThrows(ProtocolException::class.java) {
                supported(JSONObject().put("version", invalid).put("newField", true))
            }
        }
        assertThrows(ProtocolException::class.java) { supported(JSONObject().put("newField", true)) }
        for (invalid in listOf(
            JSONObject().put("version", 2),
            SessionTelemetryProtocol.capability().put("extra", true),
            SessionTelemetryProtocol.capability().put("intervalMs", 0),
            SessionTelemetryProtocol.capability().put("maxBatchBytes", -1),
            SessionTelemetryProtocol.capability().put("maxBatchBytes", "8192"))) {
            assertThrows(ProtocolException::class.java) { supported(invalid) }
        }
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.supported(StrictJson.decode(
                """{"sessionTelemetry":{"version":2,"version":2,"newField":true}}""".toByteArray()))
        }
    }

    @Test fun capabilityAndStrictPayloadValidation() {
        assertFalse(SessionTelemetryProtocol.supported(JSONObject()))
        assertTrue(SessionTelemetryProtocol.supported(JSONObject().put("sessionTelemetry",
            SessionTelemetryProtocol.capability())))
        assertFalse(SessionTelemetryProtocol.supported(JSONObject().put("sessionTelemetry",
            SessionTelemetryProtocol.capability().put("version", 1))))
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.supported(JSONObject().put("sessionTelemetry",
                SessionTelemetryProtocol.capability().put("intervalMs", "1000")))
        }
        val valid = SessionTelemetryCollector { 123 }.publish().toString(Charsets.UTF_8)
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.parse(valid.replace("\"version\":2", "\"version\":2,\"version\":2")
                .toByteArray())
        }
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.parse(ByteArray(8193))
        }
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.parse(byteArrayOf(0xc3.toByte(), 0x28))
        }
        val paddedCollector = SessionTelemetryCollector { 123 }
        paddedCollector.event(row())
        val padded = paddedCollector.publish().toString(Charsets.UTF_8)
            .replace("\"events\":[[", "\"events\":[[" + " ".repeat(512))
        assertTrue(padded.contains(" ".repeat(512)))
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.parse(padded.toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) { row(detail = List(21) { 0 }) }
    }

    @Test fun telemetryRowLimitCountsOriginalWhitespaceAtBoundary() {
        val collector = SessionTelemetryCollector { 123 }
        collector.event(row())
        val payload = collector.publish().toString(Charsets.UTF_8)
        val root = StrictJson.decode(payload.toByteArray(Charsets.UTF_8),
            trackSizes = false, trackArraySizes = true)
        val rowSize = StrictJson.encodedSize(root.getJSONArray("events").getJSONArray(0))
        fun padded(size: Int) = payload.replace("\"events\":[[",
            "\"events\":[[" + " ".repeat(size - rowSize)).toByteArray(Charsets.UTF_8)
        assertEquals(1, SessionTelemetryProtocol.parse(padded(512)).events.size)
        assertThrows(ProtocolException::class.java) { SessionTelemetryProtocol.parse(padded(513)) }
    }

    @Test fun anchorsRejectWrongStageKindShapeAndRole() {
        fun encoded(anchor: TelemetryRow, pressure: Boolean): ByteArray {
            val collector = SessionTelemetryCollector { 123 }
            collector.event(anchor, pressure = pressure, failure = !pressure)
            return collector.publish()
        }
        val valid = TelemetryRow(DiagnosticKind.RECOVERY.ordinal + 1, DiagnosticStage.PRESSURE.ordinal,
            1, 1, 100, 8, listOf(0, 1, 2, 3, 4, 5, 6, 7, 8))
        assertEquals(valid, SessionTelemetryProtocol.parse(encoded(valid, true), "receiver").firstPressure)
        for (invalid in listOf(valid.copy(stage = DiagnosticStage.CONFIG.ordinal),
            valid.copy(kind = DiagnosticKind.SESSION.ordinal + 1),
            valid.copy(detail = listOf(0, 1, 2)))) {
            assertThrows(ProtocolException::class.java) {
                SessionTelemetryProtocol.parse(encoded(invalid, true), "receiver")
            }
        }
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.parse(encoded(valid, true), "sender")
        }
        assertThrows(ProtocolException::class.java) {
            SessionTelemetryProtocol.parse(encoded(valid.copy(stage = DiagnosticStage.FAILED.ordinal), false), "receiver")
        }
    }

    @Test fun exportPressureDictionaryMatchesProductionTelemetryRows() {
        val sender = TelemetryRow(DiagnosticKind.RECOVERY.ordinal + 1, DiagnosticStage.PRESSURE.ordinal,
            1, 1, 100, 99, (0L..18L).toList())
        val receiver = sender.copy(track = 2, detail = (0L..8L).toList())
        val history = TelemetryHistory(true)
        val senderCollector = SessionTelemetryCollector { 123 }
        val receiverCollector = SessionTelemetryCollector { 123 }
        senderCollector.event(sender, pressure = true)
        receiverCollector.event(receiver, pressure = true)
        history.accept(TelemetryHistory.Endpoint.SENDER, senderCollector.publish(), 123)
        history.accept(TelemetryHistory.Endpoint.RECEIVER, receiverCollector.publish(), 123)
        val report = TelemetryReport.encode(checkNotNull(history.finish(123))).toString(Charsets.UTF_8)
        val exported = JSONObject(IncidentSummary.export(report))
        val vocabulary = exported.getJSONObject("vocabulary")
        val layouts = vocabulary.getJSONArray("telemetryPressureLayouts")
        for ((index, row) in listOf(sender, receiver).withIndex()) {
            val layout = layouts.getJSONObject(index)
            assertEquals(row.kind, layout.getInt("kind"))
            assertEquals(row.stage, layout.getInt("stage"))
            val fields = layout.getJSONArray("details")
            assertEquals(row.detail.size, fields.length())
            assertTrue(fields.getString(0).startsWith("limit("))
            val role = if (index == 0) "sender" else "receiver"
            val encoded = exported.getJSONObject(role).getJSONArray("blocks").getJSONArray(0)
                .getJSONObject(1).getJSONArray("firstPressure").getJSONArray(6)
            val decoded = (0 until fields.length()).associate { fields.getString(it) to encoded.getString(it).toLong() }
            if (index == 0) {
                assertEquals(1L, decoded["ptsUs"])
                assertEquals(2L, decoded["count"])
                assertEquals(18L, decoded["lastWriteMs"])
            } else {
                assertEquals(1L, decoded["queuedPackets"])
                assertEquals(7L, decoded["maxSpanUs"])
                assertEquals(8L, decoded["waitedMs"])
            }
        }
        val legacy = vocabulary.getJSONArray("eventLayouts")
        assertEquals(17, legacy.getJSONObject(0).getInt("detailCount"))
        assertEquals(8, legacy.getJSONObject(1).getInt("detailCount"))
    }
}
