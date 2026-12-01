package dev.screencopy.sender

import dev.redrain.cast.diagnostics.LiveAndroidNetwork
import dev.redrain.cast.diagnostics.LiveNetworkFacts
import dev.redrain.cast.diagnostics.LiveNetworkInspector
import dev.redrain.cast.diagnostics.LiveNetworkPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveCastUdpProviderTest {
    @Test fun capturedOptOutNeverSamplesOwnerPlatformClockOrFailureCallback() {
        var calls = 0
        val inspector = object : LiveNetworkInspector {
            override fun permissionGranted(): Boolean { calls++; error("No platform calls") }
            override fun observations(): List<LiveNetworkFacts> { calls++; error("No platform calls") }
        }
        val networks = LiveAndroidNetwork(inspector, LiveNetworkPolicy { calls++; false })
        val gate = createLiveCastUdpGate(ReceiverTarget("untrusted-discovery-hint", 27182), Any(), false,
            LiveCastSocketOwner { calls++; error("No owner calls") }, networks,
            now = { calls++; error("No clock calls") },
            unavailable = { calls++; error("No failure callbacks") })
        assertNull(gate)
        assertEquals(0, calls)
    }
}
