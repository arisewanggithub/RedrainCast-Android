package dev.screencopy.sender

import dev.redrain.cast.diagnostics.SenderTelemetrySession
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class SenderIntakeObservationTest {
    private class Fixture(capacity: Int = 256, selected: Boolean = true) {
        val scope = SenderIntakeObservation(capacity) { 123L }
        val socket = Mockito.mock(Socket::class.java).also {
            Mockito.`when`(it.isConnected).thenReturn(true)
        }
        val helper = Mockito.mock(SenderTelemetrySession::class.java)
        init {
            scope.startProducer()
            scope.bind(socket, helper, selected, 41, true)
            scope.reserveReader()
            scope.enterReader(socket, helper)
        }
        fun end() { scope.endReader(true); scope.endProducer(true) }
        fun terminal(json: JSONObject = JSONObject("""{"finalSeq":"1","cleanupSucceeded":true}""")) =
            Wire.control(Wire.SESSION_END, 41, json)
    }

    @Test(timeout = 6000) fun noEvidenceUntilActualAdmissionReturnsAndBothLifetimesSettle() {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val admission = CompletableFuture.runAsync {
                f.scope.status(f.socket, f.helper, status()) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    true
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertNull(f.scope.poll())
            assertFalse(f.scope.readerSettlementSucceeded)
            release.countDown()
            admission.get(2, TimeUnit.SECONDS)
            assertEquals(1L, f.scope.poll()?.status?.sequence)
            f.scope.endReader(true)
            assertTrue(f.scope.readerSettlementSucceeded)
            assertFalse(f.scope.producerCompleted)
            f.scope.endProducer(true)
            assertTrue(f.scope.producerCompleted)
            assertTrue(f.scope.retire())
            assertFalse(f.scope.failed)
        } finally { release.countDown() }
    }

    @Test fun falseAndMutationThenThrowNeverEmitSuccessfulAdmission() {
        for (throws in listOf(false, true)) {
            val f = Fixture()
            var mutated = false
            val action = {
                mutated = true
                if (throws) throw IllegalStateException("modeled after-commit failure")
                false
            }
            if (throws) assertThrows(IllegalStateException::class.java) {
                f.scope.status(f.socket, f.helper, status(), action)
            } else assertFalse(f.scope.status(f.socket, f.helper, status(), action))
            assertTrue(mutated)
            f.end()
            assertTrue(f.scope.failed)
            assertNull(f.scope.poll())
        }
    }

    @Test fun actualSocketHelperAndSessionBindingsAreNotInterchangeable() {
        for (different in 0..2) {
            val f = Fixture()
            var called = false
            val socket = if (different == 0) Mockito.mock(Socket::class.java) else f.socket
            val helper = if (different == 1) Mockito.mock(SenderTelemetrySession::class.java) else f.helper
            val message = if (different == 2) status().copy(session = 42) else status()
            f.scope.status(socket, helper, message) { called = true; true }
            assertTrue(called)
            assertTrue(f.scope.failed)
            assertEquals(1L, f.scope.invalidObservationCount)
            assertNull(f.scope.poll())
        }
    }

    @Test fun observerOverflowDoesNotChangeAdmissionAndLateSuccessStaysFailed() {
        val f = Fixture(1)
        assertTrue(f.scope.status(f.socket, f.helper, status()) { true })
        assertTrue(f.scope.terminal(f.socket, f.helper, f.terminal()) { true })
        assertEquals(1L, f.scope.droppedCount)
        assertTrue(f.scope.failed)
        f.end()
        assertTrue(f.scope.retire())
        assertNotNull(f.scope.poll())
        assertTrue(f.scope.retiredAndDrained)
        assertTrue(f.scope.status(f.socket, f.helper, status()) { true })
        assertEquals(1L, f.scope.rejectedAfterRetireCount)
        assertEquals(2L, f.scope.droppedCount)
        assertTrue(f.scope.failed)
    }

    @Test fun rawTerminalPresenceFalseAndSkipSurviveOnlySuccessfulAdmission() {
        for (json in listOf(JSONObject(), JSONObject("""{"finalSeq":null,"cleanupSucceeded":false,
            "finalSkipReason":"UNAVAILABLE","mediaToken":"never-export"}"""))) {
            val f = Fixture()
            f.scope.terminal(f.socket, f.helper, f.terminal(json)) { true }
            val terminal = checkNotNull(f.scope.poll()?.terminal)
            assertEquals(if (json.has("finalSeq")) "null" else "absent", terminal.finalSequence.state)
            if (json.has("cleanupSucceeded")) {
                assertEquals(false, terminal.cleanupSucceeded.value)
                assertEquals("UNAVAILABLE", terminal.finalSkipReason.value)
            }
            assertFalse(f.scope.failed)
        }
    }

    @Test fun unselectedZeroAdmissionRequiresActualSelectionAndSettledReaderNotMissingEvents() {
        val f = Fixture(selected = false)
        assertFalse(f.scope.terminal(f.socket, f.helper, f.terminal(JSONObject())) { false })
        f.end()
        assertTrue(f.scope.selectionValidated)
        assertEquals(false, f.scope.selected)
        assertTrue(f.scope.readerSettlementSucceeded)
        assertTrue(f.scope.producerCompleted)
        assertTrue(f.scope.retire())
        assertNull(f.scope.poll())
        assertFalse(f.scope.failed)
        val missing = SenderIntakeObservation()
        missing.startProducer()
        missing.endProducer(true)
        assertFalse(missing.readerSettlementSucceeded)
        assertFalse(missing.selectionValidated)
        assertFalse(missing.retire())
        assertTrue(missing.failed)
    }

    @Test fun completionCopiesCannotSubstituteForActualReaderOrOuterRunSettlement() {
        val f = Fixture()
        f.scope.readerSettlement.complete(null)
        f.scope.producerSettlement.complete(null)
        assertFalse(f.scope.readerSettlementSucceeded)
        assertFalse(f.scope.producerCompleted)
        f.scope.endProducer(false)
        assertFalse(f.scope.readerSettlementSucceeded)
        assertFalse(f.scope.retire())
        assertTrue(f.scope.failed)
        f.scope.endReader(true)
        assertTrue(f.scope.failed)
    }

    @Test fun projectionFailureAfterSuccessfulAdmissionIsStickyAndNoSuccessShapedFallback() {
        val f = Fixture()
        assertTrue(f.scope.terminal(f.socket, f.helper,
            f.terminal(JSONObject("""{"finalSeq":7,"cleanupSucceeded":true}"""))) { true })
        f.end()
        assertTrue(f.scope.failed)
        assertEquals(1L, f.scope.invalidObservationCount)
        assertNull(f.scope.poll())
    }

    companion object {
        fun status() = Wire.control(Wire.STATUS, 41, JSONObject("""{"state":"session-telemetry",
            "message":"metadata","version":2,"seq":"1","atNs":"100","final":true,
            "current":[],"events":[],"firstPressure":null,"firstFailure":null,
            "dropped":"0","coalesced":"0","omitted":"0","unsent":"0"}"""))
    }
}
