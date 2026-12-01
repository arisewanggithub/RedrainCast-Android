package org.screencopy.receiver.ui

import org.junit.Assert.*
import org.junit.Test

class LatestVideoRotationTest {
    @Test fun newSessionResetsWithoutRotationAndRejectsLateOldUpdates() {
        val ui = ArrayDeque<() -> Unit>()
        val updates = LatestVideoRotation(ui::addLast)
        var oldCurrent = true
        var rotation = 0
        val old = updates.beginSession({ true }) { rotation = 0 }
        updates.offerSession({ oldCurrent }) { rotation = 90 }
        ui.removeFirst().invoke()
        assertEquals(90, rotation)
        oldCurrent = false
        updates.endSession(old)
        val next = updates.beginSession({ true }) { rotation = 0 }
        updates.offerSession({ oldCurrent }) { rotation = 180 }
        updates.endSession(old)
        ui.removeFirst().invoke()
        assertEquals(0, rotation)
        assertTrue(updates.hasSession())
        updates.endSession(next)
    }

    @Test fun newSessionResetDoesNotEraseLatestQueuedRotation() {
        val ui = ArrayDeque<() -> Unit>()
        val updates = LatestVideoRotation(ui::addLast)
        var current = true
        var rotation = 270
        val old = updates.beginSession({ true }) { rotation = 0 }
        updates.offerSession({ current }) { rotation = 180 }
        current = false
        updates.endSession(old)
        updates.beginSession({ true }) { rotation = 0 }
        updates.offerSession({ true }) { rotation = 90 }
        updates.offerSession({ current }) { rotation = 270 }
        assertEquals(1, ui.size)
        ui.removeFirst().invoke()
        assertEquals(90, rotation)
    }

    @Test fun rotationOfferedWhileResetIsCheckedWinsWithoutApplyingReset() {
        val ui = ArrayDeque<() -> Unit>()
        val applied = mutableListOf<Int>()
        val updates = LatestVideoRotation(ui::addLast)
        var firstCheck = true
        updates.beginSession({
            if (firstCheck) {
                firstCheck = false
                updates.offerSession({ true }) { applied.add(90) }
            }
            true
        }) { applied.add(0) }
        ui.removeFirst().invoke()
        assertTrue(applied.isEmpty())
        ui.removeFirst().invoke()
        assertEquals(listOf(90), applied)
    }

    @Test fun callbackAfterSessionEndCannotReviveGeometryEvenIfItsPredicateClaimsCurrent() {
        val ui = ArrayDeque<() -> Unit>()
        val updates = LatestVideoRotation(ui::addLast)
        val applied = mutableListOf<Int>()
        val owner = updates.beginSession({ true }) { applied.add(0) }
        updates.endSession(owner)
        updates.offerSession({ true }) { applied.add(90) }
        ui.removeFirst().invoke()
        assertTrue(applied.isEmpty())
    }

    @Test fun retiredQueuedGenerationFallsBackToNewSessionReset() {
        val ui = ArrayDeque<() -> Unit>()
        val updates = LatestVideoRotation(ui::addLast)
        var rotation = 270
        var generationCurrent = true
        updates.beginSession({ true }) { rotation = 0 }
        updates.offerSession({ generationCurrent }) { rotation = 90 }
        generationCurrent = false
        ui.removeFirst().invoke()
        assertEquals(0, rotation)
        assertTrue(ui.isEmpty())
    }

    @Test fun delayedUiCoalescesRapidRotationsIntoOneLatestUpdate() {
        val ui = ArrayDeque<() -> Unit>()
        val applied = mutableListOf<Int>()
        val updates = LatestVideoRotation(ui::addLast)
        repeat(1000) { turn ->
            updates.offer({ true }) { applied.add(turn % 4 * 90) }
        }
        assertEquals(1, ui.size)
        assertTrue(applied.isEmpty())
        ui.removeFirst().invoke()
        assertEquals(listOf(270), applied)
        assertTrue(ui.isEmpty())
    }

    @Test fun retiredSessionOrGenerationCannotApplyOrReplaceTheCurrentGeometry() {
        for (replacement in listOf(2L to 1L, 1L to 2L)) {
            val ui = ArrayDeque<() -> Unit>()
            val applied = mutableListOf<Int>()
            val updates = LatestVideoRotation(ui::addLast)
            var active = 1L to 1L
            val previous = active
            updates.offer({ active == previous }) { applied.add(0) }
            active = replacement
            updates.offer({ active == replacement }) { applied.add(90) }
            updates.offer({ active == previous }) { applied.add(180) }
            assertEquals(1, ui.size)
            ui.removeFirst().invoke()
            assertEquals(listOf(90), applied)

            updates.offer({ active == replacement }) { applied.add(270) }
            active = 3L to 3L
            ui.removeFirst().invoke()
            assertEquals(listOf(90), applied)
        }
    }

    @Test fun ownershipChangeDuringOfferCannotOverwriteANewerGeneration() {
        val ui = ArrayDeque<() -> Unit>()
        val applied = mutableListOf<Int>()
        val updates = LatestVideoRotation(ui::addLast)
        var generation = 1
        updates.offer({
            if (generation == 1) {
                generation = 2
                updates.offer({ generation == 2 }) { applied.add(90) }
            }
            generation == 1
        }) { applied.add(0) }
        assertEquals(1, ui.size)
        ui.removeFirst().invoke()
        assertEquals(listOf(90), applied)
        assertTrue(ui.isEmpty())
    }

    @Test fun updateDuringApplicationAndListenerReplacementKeepOneQueuedTask() {
        val ui = ArrayDeque<() -> Unit>()
        val applied = mutableListOf<Int>()
        val updates = LatestVideoRotation(ui::addLast)
        updates.offer({ true }) {
            applied.add(0)
            updates.offer({ true }) { applied.add(90) }
            assertTrue(ui.isEmpty())
        }
        ui.removeFirst().invoke()
        assertEquals(1, ui.size)
        updates.clear()
        updates.offer({ true }) { applied.add(180) }
        assertEquals(1, ui.size)
        ui.removeFirst().invoke()
        assertEquals(listOf(0, 180), applied)
        assertTrue(ui.isEmpty())
    }
}
