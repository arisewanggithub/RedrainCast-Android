package dev.screencopy.sender

import android.net.Network
import dev.redrain.cast.diagnostics.LiveAndroidNetwork
import dev.redrain.cast.diagnostics.LiveCastNetworkSelection
import dev.redrain.cast.diagnostics.LiveInterfaceAssignment
import dev.redrain.cast.diagnostics.LiveNetworkFacts
import dev.redrain.cast.diagnostics.LiveNetworkInspector
import dev.redrain.cast.diagnostics.LiveNetworkPolicy
import dev.redrain.cast.diagnostics.LivePlatformNetworkBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.net.Socket
import java.util.concurrent.TimeUnit

class LiveCastUdpProviderTest {
    @Test fun matchingDiscoveredAndManualTargetsStillConstructManagedControl() {
        for (manual in listOf(false, true)) {
            val owner = Any()
            val selected = Mockito.mock(LiveCastNetworkSelection::class.java)
            val platform = Mockito.mock(LivePlatformNetworkBinding::class.java)
            Mockito.`when`(selected.claim(owner)).thenReturn(true)
            Mockito.`when`(selected.owns(owner)).thenReturn(true)
            Mockito.`when`(selected.networkHandle).thenReturn(2L)
            Mockito.`when`(selected.platform).thenReturn(platform)
            Mockito.`when`(selected.assignment).thenReturn(LiveInterfaceAssignment("test", 1, 0x7f000001, 1))
            Mockito.`when`(selected.current(Mockito.anyLong())).thenReturn(true)
            val network = if (manual) null else Mockito.mock(Network::class.java).also {
                Mockito.`when`(it.networkHandle).thenReturn(2L)
            }
            val target = ReceiverTarget("127.0.0.1", 27182, network = network)
            val host = object : LiveCastSocketOwner {
                override fun construction() = LiveCastConstructionState(owner, 1, 1, 0, true,
                    Long.MAX_VALUE, probeOptIn = true, permitted = true)
                override fun current(connection: Socket): LiveCastSocketState? = null
            }
            val cache = LiveAndroidNetwork(Mockito.mock(LiveNetworkInspector::class.java), LiveNetworkPolicy { true })
            try {
                val gate = checkNotNull(createLiveCastUdpGate(target, owner, true, host, cache, selected))
                val socket = gate.createControlConnection(System.nanoTime() + TimeUnit.SECONDS.toNanos(5), target)
                assertNotNull(socket)
                checkNotNull(socket).use {
                    assertTrue(it.isBound)
                    val binding = Mockito.mockingDetails(platform).invocations.single {
                        invocation -> invocation.method.name == "bindControl"
                    }
                    assertTrue(binding.arguments[0] === it)
                    gate.retireConnection(it)
                }
            } finally {
                cache.close()
            }
        }
    }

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
