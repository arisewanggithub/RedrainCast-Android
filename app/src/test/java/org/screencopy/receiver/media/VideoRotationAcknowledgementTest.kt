package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class VideoRotationAcknowledgementTest {
    @Test fun delayedLayoutDoesNotReleaseUntilAcknowledgedAndIsRequestedOnlyOnce() {
        val gate = VideoRotationAcknowledgement()
        var requests = 0
        lateinit var acknowledge: () -> Unit
        val prepare: (Int, () -> Boolean, () -> Unit) -> Unit = { _, owns, applied ->
            assertTrue(owns())
            requests++
            acknowledge = applied
        }
        assertFalse(gate.ready(90, 0, { true }, prepare))
        repeat(100) { assertFalse(gate.ready(90, it * 10_000_000L, { true }, prepare)) }
        assertEquals(1, requests)
        acknowledge()
        assertTrue(gate.ready(90, 1_000_000_000, { true }, prepare))
    }

    @Test fun cancelledAndReplacedRequestsCannotAcknowledgeTheCurrentRotation() {
        val gate = VideoRotationAcknowledgement()
        val acknowledgements = mutableListOf<() -> Unit>()
        val owners = mutableListOf<() -> Boolean>()
        val prepare: (Int, () -> Boolean, () -> Unit) -> Unit = { _, owns, applied ->
            owners.add(owns); acknowledgements.add(applied)
        }
        assertFalse(gate.ready(90, 0, { true }, prepare))
        gate.cancel()
        assertFalse(gate.ready(90, 1, { true }, prepare))
        assertFalse(owners[0]())
        acknowledgements[0]()
        assertFalse(gate.ready(90, 2, { true }, prepare))
        assertFalse(gate.ready(180, 3, { true }, prepare))
        assertFalse(owners[1]())
        acknowledgements[1]()
        assertFalse(gate.ready(180, 4, { true }, prepare))
        acknowledgements[2]()
        assertTrue(gate.ready(180, 5, { true }, prepare))
    }

    @Test fun retiredSessionRejectsLateUiWork() {
        val gate = VideoRotationAcknowledgement()
        var alive = true
        lateinit var acknowledge: () -> Unit
        lateinit var owns: () -> Boolean
        val prepare: (Int, () -> Boolean, () -> Unit) -> Unit = { _, current, applied ->
            owns = current; acknowledge = applied
        }
        assertFalse(gate.ready(270, 0, { alive }, prepare))
        alive = false
        assertFalse(owns())
        acknowledge()
        assertFalse(gate.ready(270, 1, { alive }, prepare))
    }

    @Test fun missingLayoutAcknowledgementFailsExplicitlyAtDeadline() {
        val gate = VideoRotationAcknowledgement()
        val prepare: (Int, () -> Boolean, () -> Unit) -> Unit = { _, _, _ -> }
        assertFalse(gate.ready(90, 0, { true }, prepare))
        assertThrows(PlaybackException::class.java) { gate.ready(90, 3_000_000_000, { true }, prepare) }
    }
}
