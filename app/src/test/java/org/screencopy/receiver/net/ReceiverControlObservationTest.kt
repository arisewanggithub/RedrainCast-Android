package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReceiverControlObservationTest {
    @Test fun historicalConnectionsAndWriterRootsMustAllActuallyFinish() {
        val scope = ReceiverControlObservation()
        val oldReader = checkNotNull(scope.producer())
        val oldWriter = checkNotNull(scope.producer())
        val replacement = checkNotNull(scope.producer())
        scope.seal()
        oldReader.close()
        replacement.close()
        assertFalse(scope.completion.isDone)
        assertFalse(scope.retire())
        oldWriter.close()
        oldWriter.close()
        assertTrue(scope.completion.isDone)
        assertTrue(scope.failed)
        assertTrue(scope.retire())
    }

    @Test(timeout = 5000) fun cancellingRunningDeadlineCannotJoinItsExecutingCallback() {
        val scope = ReceiverControlObservation()
        val executor = Executors.newSingleThreadScheduledExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val future = scope.schedule(executor, 0, TimeUnit.MILLISECONDS) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            future.cancel(false)
            scope.seal()
            assertFalse(scope.completion.isDone)
            release.countDown()
            scope.completion.get(2, TimeUnit.SECONDS)
            assertFalse(scope.failed)
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun pendingCancelledDeadlineReleasesOnlyItsOwnRootAndRejectedSchedulingFails() {
        val scope = ReceiverControlObservation()
        val executor = Executors.newSingleThreadScheduledExecutor()
        val root = checkNotNull(scope.producer())
        val future = scope.schedule(executor, 1, TimeUnit.DAYS) { fail("Cancelled task executed") }
        assertTrue(future.cancel(false))
        scope.seal()
        assertFalse(scope.completion.isDone)
        root.close()
        assertTrue(scope.completion.isDone)
        assertFalse(scope.failed)
        executor.shutdown()
        val rejected = ReceiverControlObservation()
        assertThrows(java.util.concurrent.RejectedExecutionException::class.java) {
            rejected.schedule(executor, 0, TimeUnit.MILLISECONDS) {}
        }
        rejected.seal()
        assertTrue(rejected.completion.isDone)
        assertTrue(rejected.failed)
    }

    @Test fun capabilityPreservesSelectionAndDoesNotInspectUnsupportedVersionFields() {
        val absent = ReceiverControlObservation.capability(JSONObject(), false)
        assertEquals("absent", absent.outcome)
        assertEquals(false, absent.selected)
        val unsupported = ReceiverControlObservation.capability(JSONObject("""{"sessionTelemetry":{
            "version":17,"intervalMs":"private-uninspected","maxBatchBytes":false}}"""), null)
        assertEquals("unsupportedVersion", unsupported.outcome)
        assertEquals(17, unsupported.version.value)
        assertEquals("unobserved", unsupported.intervalMs.state)
        val selected = ReceiverControlObservation.capability(
            JSONObject().put("sessionTelemetry", SessionTelemetryProtocol.capability()), true)
        assertEquals("supported", selected.outcome)
        assertEquals(true, selected.selected)
        assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
            ReceiverControlObservation.capability(JSONObject("""{"sessionTelemetry":null}"""), false)
        }
    }

    @Test fun terminalRetainsAbsentNullFalseSkipAndCanonicalDecimalTypes() {
        val absent = ReceiverControlObservation.terminal(JSONObject())
        assertEquals("absent", absent.finalSequence.state)
        val explicit = ReceiverControlObservation.terminal(
            JSONObject("""{"finalSeq":null,"cleanupSucceeded":false,"finalSkipReason":"UNAVAILABLE"}"""))
        assertEquals("null", explicit.finalSequence.state)
        assertEquals(false, explicit.cleanupSucceeded.value)
        assertEquals("UNAVAILABLE", explicit.finalSkipReason.value)
        assertEquals("8", ReceiverControlObservation.terminal(JSONObject("""{"finalSeq":"8"}""")).finalSequence.value)
        listOf("""{"finalSeq":8}""", """{"finalSeq":"08"}""", """{"finalSeq":"0"}""",
            """{"cleanupSucceeded":null}""", """{"finalSkipReason":"secret"}""",
            """{"finalSeq":"1","finalSkipReason":"UNAVAILABLE"}""").forEach { body ->
            assertThrows(Exception::class.java) { ReceiverControlObservation.terminal(JSONObject(body)) }
        }
    }

    @Test fun actualSocketBindingOverflowInvalidAndAfterRetirementAreStickyLossSubsets() {
        Socket().use { socket ->
            Socket().use { other ->
                val scope = ReceiverControlObservation(1) { 123L }
                val root = checkNotNull(scope.producer())
                val connection = scope.connection(socket)
                val message = Message.json(Type.SESSION_END, JSONObject().put("finalSeq", "1"), 1)
                connection.written(other, message)
                assertEquals(1L, scope.invalidObservationCount)
                connection.written(socket, message)
                connection.written(socket, message)
                assertEquals(2L, scope.droppedCount)
                scope.seal()
                root.close()
                assertTrue(scope.retire())
                val record = checkNotNull(scope.poll())
                assertEquals(connection.ordinal, record.ordinal)
                assertEquals(123L, record.localAtNs)
                assertEquals("1", record.terminal?.finalSequence?.value)
                assertTrue(scope.retiredAndDrained)
                connection.written(socket, message)
                assertNull(scope.producer())
                assertEquals(2L, scope.rejectedAfterRetireCount)
                assertEquals(4L, scope.droppedCount)
                assertTrue(scope.failed)
            }
        }
    }

    @Test fun projectionFailureAndProtocolRejectionNeverMasqueradeAsEmptySuccess() {
        Socket().use { socket ->
            val scope = ReceiverControlObservation()
            val root = checkNotNull(scope.producer())
            val connection = scope.connection(socket)
            connection.written(socket, Message.json(Type.SESSION_END, JSONObject().put("finalSeq", 1), 1))
            connection.rejected("sessionRequest", Type.SESSION_REQUEST)
            scope.seal()
            root.close()
            assertTrue(scope.completion.isDone)
            assertTrue(scope.failed)
            assertEquals(1L, scope.invalidObservationCount)
            assertEquals("protocolRejection", scope.poll()?.issue)
        }
    }
}
