package dev.redrain.cast.capture

import org.junit.Assert.*
import org.junit.Test

class CaptureRetentionTest {
    private class Fixture {
        val errors = mutableListOf<String>()
        val statuses = mutableListOf<String>()
        val scheduled = mutableListOf<() -> Unit>()
        var failDelete = false
        var failStatus = false
        var failSchedule = false
        var mediaPresent = true
        var purges = 0
        val retention = CaptureRetention({
            purges++
            if (failDelete) throw IllegalStateException("sensitive exception must not be logged")
            mediaPresent = false
        }, { _, state ->
            if (failStatus) throw IllegalStateException("sensitive status exception")
            statuses.add(state)
        }, { task ->
            if (failSchedule) throw java.util.concurrent.RejectedExecutionException("private context")
            scheduled.add(task)
            AutoCloseable {}
        }, errors::add)
    }

    @Test fun failedExpiryReportsAndLatchesWithoutLosingDeleteRetryOwnership() {
        val fixture = Fixture()
        val retention = fixture.retention
        retention.completed("owner", "COMPLETE")
        fixture.failDelete = true
        fixture.scheduled.single().invoke()
        assertTrue(retention.cleanupFailed)
        assertEquals("owner", retention.token)
        assertTrue(fixture.mediaPresent)
        assertEquals("CLEANUP_FAILED", fixture.statuses.last())
        assertEquals(listOf("CLEANUP_FAILED"), fixture.errors)
        assertEquals("CLEANUP_FAILED", assertThrows(CaptureFailure::class.java) {
            retention.purge()
        }.code)
        assertTrue(retention.cleanupFailed)
        assertEquals("owner", retention.token)
        fixture.failDelete = false
        retention.purge()
        assertFalse(retention.cleanupFailed)
        assertNull(retention.token)
        assertFalse(fixture.mediaPresent)
    }

    @Test fun completionStatusAndSchedulingFailuresPurgeOrLatchAndReportBothFailures() {
        for (failStatus in listOf(false, true)) for (failDelete in listOf(false, true)) {
            val fixture = Fixture().apply {
                this.failStatus = failStatus
                failSchedule = !failStatus
                this.failDelete = failDelete
            }
            fixture.retention.completed("owner", "COMPLETE")
            assertTrue(fixture.errors.contains(if (failStatus) "STATUS_FAILED" else "EXPIRY_SCHEDULE_FAILED"))
            assertTrue(fixture.purges >= 1)
            assertEquals(failDelete, fixture.mediaPresent)
            assertEquals(failDelete, fixture.retention.cleanupFailed)
            assertEquals(if (failDelete) "owner" else null, fixture.retention.token)
            assertEquals(failDelete, fixture.errors.contains("CLEANUP_FAILED"))
            assertTrue(fixture.scheduled.isEmpty())
            fixture.failDelete = false
            fixture.failStatus = false
            fixture.retention.purge()
            assertFalse(fixture.retention.cleanupFailed)
            assertNull(fixture.retention.token)
            assertTrue(fixture.errors.all { it in setOf("STATUS_FAILED", "EXPIRY_SCHEDULE_FAILED", "CLEANUP_FAILED") })
        }
    }

    @Test fun expiryStatusFailureAlsoCleansItsPartialWriteAndLatchesIfThatCleanupFails() {
        val errors = mutableListOf<String>()
        lateinit var expire: () -> Unit
        var purges = 0
        var failDelete = true
        val retention = CaptureRetention({
            purges++
            if (purges > 1 && failDelete) throw IllegalStateException()
        }, { _, state ->
            if (state == "EXPIRED") throw IllegalStateException()
        }, { task -> expire = task; AutoCloseable {} }, errors::add)
        retention.completed("owner", "COMPLETE")
        expire()
        assertEquals(2, purges)
        assertTrue(retention.cleanupFailed)
        assertEquals("owner", retention.token)
        assertEquals(listOf("STATUS_FAILED", "CLEANUP_FAILED"), errors)
        failDelete = false
        retention.purge()
        assertFalse(retention.cleanupFailed)
    }

    @Test fun staleCancelledExpiryCannotPurgeLaterCaptureEvenWhenTokenIsReused() {
        val fixture = Fixture()
        fixture.retention.completed("owner", "COMPLETE")
        val stale = fixture.scheduled.single()
        fixture.retention.purge()
        fixture.retention.completed("owner", "COMPLETE")
        fixture.mediaPresent = true
        stale()
        assertTrue(fixture.mediaPresent)
        assertEquals("owner", fixture.retention.token)
        assertFalse(fixture.retention.cleanupFailed)
    }
}
