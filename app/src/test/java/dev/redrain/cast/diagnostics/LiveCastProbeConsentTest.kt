package dev.redrain.cast.diagnostics

import dev.screencopy.sender.ReceiverTarget
import org.junit.Assert.*
import org.junit.Test

class LiveCastProbeConsentTest {
    private val first = ReceiverTarget("192.0.2.1", 1234)
    private val second = ReceiverTarget("192.0.2.2", 1234)

    @Test fun selectionIsDefaultOffAndRequiresSeparateRiskAcknowledgement() {
        val consent = LiveCastProbeConsent { true }
        assertNull(consent.capture(first))
        assertThrows(DiagnosticError::class.java) { consent.select(first, false) }
        assertNull(consent.capture(first))
        consent.select(first, true)
        val captured = checkNotNull(consent.capture(first))
        assertNull(consent.capture(first))
        assertTrue(consent.allowed(captured, first))
        assertNull(consent.capture(second))
        assertNull(consent.capture(first.copy(port = 1235)))
    }

    @Test fun choiceCannotLeakToALaterCastAfterAnotherTargetConsumesIt() {
        val consent = LiveCastProbeConsent { true }
        consent.select(first, true)
        assertNull(consent.capture(second))
        assertNull(consent.capture(first))
    }

    @Test fun replacingSelectionFencesPreviouslyCapturedCastEvenForSameTarget() {
        val consent = LiveCastProbeConsent { true }
        consent.select(first, true)
        val captured = checkNotNull(consent.capture(first))
        consent.select(first, true)
        assertFalse(consent.allowed(captured, first))
        assertTrue(consent.allowed(checkNotNull(consent.capture(first)), first))
        consent.select(second, true)
        assertNull(consent.capture(first))
        assertFalse(consent.allowed(captured, first))
    }

    @Test fun revocationDoesNotReviveOldSelectionOnRegrant() {
        val consent = LiveCastProbeConsent { true }
        consent.select(first, true)
        val captured = checkNotNull(consent.capture(first))
        consent.revoke()
        assertNull(consent.capture(first))
        assertFalse(consent.allowed(captured, first))
        consent.select(first, true)
        assertFalse(consent.allowed(captured, first))
    }

    @Test fun unavailableFeatureCannotGrantOrAuthorizeAProbe() {
        var available = false
        val consent = LiveCastProbeConsent { available }
        assertThrows(DiagnosticError::class.java) { consent.select(first, true) }
        available = true
        consent.select(first, true)
        val captured = checkNotNull(consent.capture(first))
        available = false
        assertNull(consent.capture(first))
        assertFalse(consent.allowed(captured, first))
        available = true
        assertNull(consent.capture(first))
        assertFalse(consent.allowed(captured, first))
    }
}
