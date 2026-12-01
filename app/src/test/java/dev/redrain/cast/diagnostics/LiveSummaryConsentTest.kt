package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test

class LiveSummaryConsentTest {
    @Test fun unavailableBuildCannotGrantCollectionConsent() {
        val consent = LiveSummaryConsent({ false }) {}
        assertNull(consent.snapshot())
        assertThrows(DiagnosticError::class.java) {
            consent.grant("collector-controlled files", "external retention unknown", true, true)
        }
        assertNull(consent.snapshot())
    }

    @Test fun repeatedSaveDoesNotReplacePermissionOrResetCollectingStatus() {
        val revoked = mutableListOf<Long>()
        val consent = LiveSummaryConsent({ true }) { revoked.add(it) }
        val epoch = consent.grant("destination", "retention", true, true)
        assertTrue(consent.collecting(epoch, true))
        assertEquals(epoch, consent.grant("destination", "retention", true, true))
        assertEquals(LiveSummaryConsent.Snapshot(epoch,
            LiveSummaryConsent.Display("destination", "retention", true)), consent.snapshot())
        assertTrue(revoked.isEmpty())
    }

    @Test fun changingDisclosuresRequiresExplicitRevocation() {
        val consent = LiveSummaryConsent({ true }) {}
        val epoch = consent.grant("destination", "retention", true, true)
        assertThrows(DiagnosticError::class.java) {
            consent.grant("another destination", "retention", true, true)
        }
        assertTrue(consent.allowed(epoch))
        consent.revoke()
        val replacement = consent.grant("another destination", "retention", true, true)
        assertTrue(replacement > epoch)
        assertFalse(consent.allowed(epoch))
        assertTrue(consent.allowed(replacement))
    }

    @Test fun revocationNamesOldEpochEvenIfNewConsentArrivesBeforeCleanup() {
        lateinit var consent: LiveSummaryConsent
        val revoked = mutableListOf<Long>()
        var replacement = 0L
        consent = LiveSummaryConsent({ true }) { oldEpoch ->
            revoked.add(oldEpoch)
            replacement = consent.grant("new destination", "retention", true, true)
        }
        val epoch = consent.grant("destination", "retention", true, true)
        consent.revoke()
        assertEquals(listOf(epoch), revoked)
        assertFalse(consent.allowed(epoch))
        assertTrue(consent.allowed(replacement))
        assertFalse(consent.collecting(epoch, true))
        assertEquals(replacement, consent.snapshot()?.epoch)
    }

    @Test fun lateActiveEventCannotUndoDrainingState() {
        val consent = LiveSummaryConsent({ true }) {}
        val epoch = consent.grant("destination", "retention", true, true)
        val owner = Any()
        val fence = LiveCaptureDisplayFence(consent, epoch) { owner }
        assertTrue(fence.update(LiveSenderCaptureState(owner, 1, "capture",
            LiveSenderCaptureState.State.ACTIVE)))
        assertTrue(fence.update(LiveSenderCaptureState(owner, 1, "capture",
            LiveSenderCaptureState.State.DRAINING)))
        assertFalse(fence.update(LiveSenderCaptureState(owner, 1, "capture",
            LiveSenderCaptureState.State.ACTIVE)))
        assertFalse(checkNotNull(consent.status()).collecting)
    }

    @Test fun oldCaptureRetirementCannotChangeReplacementDisplay() {
        val consent = LiveSummaryConsent({ true }) {}
        val epoch = consent.grant("destination", "retention", true, true)
        val owner = Any()
        val fence = LiveCaptureDisplayFence(consent, epoch) { owner }
        assertTrue(fence.update(LiveSenderCaptureState(owner, 1, "old",
            LiveSenderCaptureState.State.RETIRED)))
        assertTrue(fence.update(LiveSenderCaptureState(owner, 2, "new",
            LiveSenderCaptureState.State.ACTIVE)))
        assertFalse(fence.update(LiveSenderCaptureState(owner, 1, "old",
            LiveSenderCaptureState.State.RETIRED)))
        assertFalse(fence.update(LiveSenderCaptureState(owner, 2, "different",
            LiveSenderCaptureState.State.RETIRED)))
        assertTrue(checkNotNull(consent.status()).collecting)
    }

    @Test fun oldOwnerAndConsentCannotUpdateNewPermission() {
        val consent = LiveSummaryConsent({ true }) {}
        val epoch = consent.grant("destination", "retention", true, true)
        val oldOwner = Any()
        var currentOwner: Any = oldOwner
        val oldFence = LiveCaptureDisplayFence(consent, epoch) { currentOwner }
        currentOwner = Any()
        assertFalse(oldFence.update(LiveSenderCaptureState(oldOwner, 1, "old",
            LiveSenderCaptureState.State.ACTIVE)))
        consent.revoke()
        val replacement = consent.grant("destination", "retention", true, true)
        val newFence = LiveCaptureDisplayFence(consent, replacement) { currentOwner }
        val active = LiveSenderCaptureState(currentOwner, 1, "new", LiveSenderCaptureState.State.ACTIVE)
        assertTrue(newFence.update(active))
        assertFalse(oldFence.update(LiveSenderCaptureState(currentOwner, 2, "late",
            LiveSenderCaptureState.State.RETIRED)))
        assertTrue(checkNotNull(consent.status()).collecting)
    }
}
