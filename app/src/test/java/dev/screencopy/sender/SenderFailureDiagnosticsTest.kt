package dev.screencopy.sender

import android.content.Context
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.mockito.Mockito
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class SenderFailureDiagnosticsTest {
    private fun started(id: Int) = """sender_session_started {"session":"$id","timestamp_ms":"100"}"""
    private fun failure(id: Int, summary: String) =
        """sender_session_failure {"session":"$id","timestamp_ms":"200","phase":"STREAMING","summary":"$summary"}"""

    @Test fun queuedPersistencePreservesSessionAndFirstFailureOrdering() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("sender-diagnostics", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val firstBatch = CountDownLatch(5)
        val completed = CountDownLatch(9)
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val visible = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val writer = SenderDiagnosticWriter({ owner, line ->
            try {
                SenderFailureStore.recordDiagnostic(owner, line)
                visible.add(SenderFailureStore.read(owner))
            } finally {
                firstBatch.countDown()
                completed.countDown()
            }
        }, errors::add)
        try {
            listOf(started(1), failure(1, "first"), started(2), failure(2, "second"),
                failure(2, "duplicate")).forEach { writer.submit(context, it) }
            assertTrue(firstBatch.await(3, TimeUnit.SECONDS))
            assertEquals(2L, prefs.getLong("currentSessionId", -1))
            assertEquals(2L, prefs.getLong("lastSessionFailureId", -1))
            assertTrue(checkNotNull(prefs.getString("lastSessionFailure", null)).contains("second"))
            assertFalse(checkNotNull(SenderFailureStore.read(context)).contains("duplicate"))
            listOf(started(3), failure(2, "stale"), failure(3, "third"),
                failure(3, "duplicate")).forEach { writer.submit(context, it) }
            assertTrue(completed.await(3, TimeUnit.SECONDS))
            assertTrue(errors.isEmpty())
            assertTrue(checkNotNull(visible[2]).startsWith("Previous sender session failure"))
            assertTrue(checkNotNull(visible[5]).contains("second"))
            assertTrue(checkNotNull(visible[6]).contains("second"))
            assertEquals(3L, prefs.getLong("lastSessionFailureId", -1))
            assertTrue(checkNotNull(SenderFailureStore.read(context)).contains("third"))
            assertFalse(checkNotNull(SenderFailureStore.read(context)).contains("duplicate"))
        } finally {
            writer.shutdown()
            prefs.edit().clear().commit()
        }
    }

    @Test fun rejectedStartIsPersistedBeforeLaterAcceptedFailureWithoutChangingSessionFilters() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("sender-diagnostics", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val failureStored = CountDownLatch(1)
        val thirdStored = CountDownLatch(1)
        val staleStored = CountDownLatch(1)
        val filtersChecked = CountDownLatch(2)
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val writes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val firstStart = started(1)
        val firstFailure = failure(1, "previous")
        val secondStart = started(2)
        val secondFailure = failure(2, "first accepted")
        val thirdStart = started(3)
        val thirdFailure = failure(3, "next session")
        val writer = SenderDiagnosticWriter({ owner, line ->
            when (line) {
                firstStart -> {
                    firstEntered.countDown()
                    check(releaseFirst.await(3, TimeUnit.SECONDS))
                }
                firstFailure -> {
                    secondEntered.countDown()
                    check(releaseSecond.await(3, TimeUnit.SECONDS))
                }
            }
            SenderFailureStore.recordDiagnostic(owner, line)
            writes.add(line)
            if (line == secondFailure) failureStored.countDown()
            if (line == thirdFailure) thirdStored.countDown()
            if (line == failure(2, "stale")) staleStored.countDown()
            if (line == failure(2, "stale") || line == failure(3, "duplicate")) filtersChecked.countDown()
        }, errors::add, 1)
        try {
            writer.submit(context, firstStart)
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            writer.submit(context, firstFailure)
            writer.submit(context, secondStart)
            assertEquals(listOf("diagnostic_store=QUEUE_FULL"), errors)
            releaseFirst.countDown()
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
            writer.submit(context, secondFailure)
            writer.submit(context, thirdStart)
            releaseSecond.countDown()
            assertTrue(failureStored.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(firstStart, firstFailure, secondStart, secondFailure), writes)
            assertEquals(2L, prefs.getLong("currentSessionId", -1))
            assertEquals(2L, prefs.getLong("lastSessionFailureId", -1))
            assertTrue(checkNotNull(SenderFailureStore.read(context)).contains("first accepted"))
            writer.submit(context, thirdFailure)
            assertTrue(thirdStored.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(firstStart, firstFailure, secondStart, secondFailure, thirdStart, thirdFailure), writes)
            assertEquals(3L, prefs.getLong("currentSessionId", -1))
            assertEquals(3L, prefs.getLong("lastSessionFailureId", -1))
            // Separate admissions avoid intentional capacity-one overflow while checking store filters.
            writer.submit(context, failure(2, "stale"))
            assertTrue(staleStored.await(3, TimeUnit.SECONDS))
            writer.submit(context, failure(3, "duplicate"))
            assertTrue(filtersChecked.await(3, TimeUnit.SECONDS))
            assertEquals(List(2) { "diagnostic_store=QUEUE_FULL" }, errors)
            assertTrue(checkNotNull(SenderFailureStore.read(context)).contains("next session"))
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            writer.shutdown()
            prefs.edit().clear().commit()
        }
    }

    @Test fun diagnosticWriterDoesNotWaitForStorageAndReportsBoundedOverflow() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val writes = java.util.Collections.synchronizedList(mutableListOf<String>())
        val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
        val writer = SenderDiagnosticWriter({ _, line ->
            if (line == "start") {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            writes.add(line)
            delivered.countDown()
        }, errors::add, 1)
        val context = Mockito.mock(Context::class.java)
        try {
            writer.submit(context, "start")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            writer.submit(context, "failure")
            writer.submit(context, "overflow")
            assertEquals(listOf("diagnostic_store=QUEUE_FULL"), errors)
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("start", "failure"), writes)
        } finally {
            release.countDown()
            writer.shutdown()
        }
    }

    @Test fun sanitizationRetainsCodeAndCauseButNeverPrivateMessagesOrStackFilenames() {
        val privateText = "tcp://private-peer.invalid/media"
        val root = SocketTimeoutException(privateText).apply {
            stackTrace = arrayOf(
                StackTraceElement("dev.screencopy.sender.ReceiverLink", "send", privateText, 108),
                StackTraceElement("private.peer.Secret", "send", privateText, 9))
        }
        val original = IOException("CAPTURE_FAILED: $privateText", root)
        val safe = SenderFailureDiagnostics.sanitize(original)
        assertEquals("CAPTURE_FAILED: Sender failure stage=SESSION root=TIMEOUT category=TIMEOUT", safe.message)
        assertSame(original, safe.cause)
        val chain = SenderFailureDiagnostics.chain(original)
        assertEquals(listOf("sender_failure_cause depth=0 type=IO", "sender_failure_cause depth=1 type=TIMEOUT"),
            SenderFailureDiagnostics.causes(chain))
        val stack = SenderFailureDiagnostics.stack(chain).joinToString()
        assertTrue(stack.contains("ReceiverLink.send line=108"))
        assertFalse(stack.contains(privateText))
        assertFalse(stack.contains("private.peer.Secret"))
    }

    @Test fun cancellationIdentityAndBoundedCyclicCauseChainsRemainSafe() {
        val cancel = SessionCancelledException()
        assertSame(cancel, SenderFailureDiagnostics.sanitize(cancel))
        val first = IOException("CAPTURE_FAILED: first")
        val second = IOException("second", first)
        first.initCause(second)
        assertEquals(2, SenderFailureDiagnostics.chain(first).size)
        assertTrue(SenderFailureDiagnostics.sanitize(first).message!!.contains("chain_truncated=true"))
        var deep = IOException("private")
        repeat(20) { deep = IOException("private", deep) }
        val chain = SenderFailureDiagnostics.chain(deep)
        assertEquals(8, chain.size)
        assertTrue(SenderFailureDiagnostics.stack(chain).size <= 12)
        assertTrue(SenderFailureDiagnostics.sanitize(deep).message!!.contains("chain_truncated=true"))
    }
}
