package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramSocket

class LiveAndroidNetworkTest {
    private class Handle(override val id: Long) : LiveNetworkHandle {
        override val identity: Any = Any()
        override fun bindUdp(socket: DatagramSocket) = error("No network I/O in fixtures")
    }

    private class Inspector(var facts: List<LiveNetworkFacts>) : LiveNetworkInspector {
        var permission = true
        override fun permissionGranted() = permission
        override fun observations() = facts
    }

    private fun facts(id: Long = 1, index: Int = 2, address: Long = 0x0a000002) = LiveNetworkFacts(
        Handle(id), "if$index", index, true, false, true,
        listOf(LiveIpv4Fact(address, 24)), setOf(address))

    private fun leases(cache: LiveAndroidNetwork) =
        (cache.refreshObserved() as LiveBindingResult.Ready<List<LiveNetworkLease>>).value

    @Test fun repeatedObservationAndPolicyChurnRetainPhysicalAssignmentGeneration() {
        val inspector = Inspector(listOf(facts()))
        var allowed = true
        val cache = LiveAndroidNetwork(inspector, LiveNetworkPolicy { allowed })
        val first = leases(cache).single()
        assertSame(first, leases(cache).single())
        allowed = false
        assertTrue(leases(cache).isEmpty())
        assertFalse(first.current(10))
        allowed = true
        val replacement = leases(cache).single()
        assertNotSame(first, replacement)
        assertEquals(first.assignment, replacement.assignment)
    }

    @Test fun permissionRevocationCannotReviveOldLeaseOrRegrantPhysicalGeneration() {
        val inspector = Inspector(listOf(facts()))
        val cache = LiveAndroidNetwork(inspector, LiveNetworkPolicy { true })
        val first = leases(cache).single()
        inspector.permission = false
        assertEquals(LiveUnavailableReason.PERMISSION_REQUIRED,
            (cache.refreshObserved() as LiveBindingResult.Unavailable).reason)
        inspector.permission = true
        val renewed = leases(cache).single()
        assertFalse(first.current(30))
        assertEquals(first.assignment, renewed.assignment)
        assertTrue(renewed.current(30))
        assertTrue(renewed.current(20))
    }

    @Test fun changedInterfaceAndLostHandleRequireNewPhysicalGeneration() {
        val inspector = Inspector(listOf(facts()))
        val cache = LiveAndroidNetwork(inspector, LiveNetworkPolicy { true })
        val first = leases(cache).single()
        inspector.facts = listOf(facts(index = 3))
        val changed = leases(cache).single()
        assertFalse(first.current(1))
        assertNotEquals(first.assignment.networkGeneration, changed.assignment.networkGeneration)
        cache.lost(1)
        assertFalse(changed.current(2))
        assertNotEquals(changed.assignment.networkGeneration,
            leases(cache).single().assignment.networkGeneration)
    }

    @Test fun ambiguousMembershipAndIneligibleInterfacesFailClosed() {
        for (invalid in listOf(facts().copy(nonVpn = false), facts().copy(interfaceUp = false),
            facts().copy(loopback = true), facts().copy(interfaceAddresses = emptySet()))) {
            val cache = LiveAndroidNetwork(Inspector(listOf(invalid)), LiveNetworkPolicy { true })
            assertTrue(leases(cache).isEmpty())
        }
        val cache = LiveAndroidNetwork(Inspector(listOf(facts(), facts(id = 2, index = 3))),
            LiveNetworkPolicy { true })
        assertTrue(leases(cache).isEmpty())
    }

    @Test fun selectionIsBoundedAndPrefixBroadcastsAreNeverUnicast() {
        val cache = LiveAndroidNetwork(Inspector((1L..5L).map {
            facts(it, it.toInt() + 1, 0x0a000000 + it)
        }), LiveNetworkPolicy { true })
        val selected = leases(cache)
        assertEquals(4, selected.size)
        val lease = selected.first()
        assertFalse(lease.unicast(0x0a000000))
        assertFalse(lease.unicast(0x0a0000ff))
        assertFalse(lease.unicast(0xe0000001))
        assertTrue(lease.unicast(0x0a000064))
    }

    @Test fun closingObservationOwnerPermanentlyRevokesItsLeases() {
        val cache = LiveAndroidNetwork(Inspector(listOf(facts())), LiveNetworkPolicy { true })
        val lease = leases(cache).single()
        cache.close()
        assertFalse(lease.current(1))
        assertEquals(LiveUnavailableReason.RETIRED,
            (cache.refreshObserved() as LiveBindingResult.Unavailable).reason)
    }
}
