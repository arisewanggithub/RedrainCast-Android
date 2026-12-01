package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class LiveNativeIoTest {
    private class Resource(val numericLabel: Int)

    @Test fun closeRevokesImmediatelyButRetainsBorrowedExactResourceUntilRelease() {
        val closed = ArrayList<Resource>()
        val original = Resource(7)
        val lifetime = LiveNativeLifetime(original) { closed.add(it) }
        val borrowed = lifetime.borrow()!!
        lifetime.close()
        assertFalse(lifetime.isOpen())
        assertNull(lifetime.borrow())
        assertTrue(closed.isEmpty())
        val replacement = Resource(7)
        val next = LiveNativeLifetime(replacement) { closed.add(it) }
        borrowed.close()
        borrowed.close()
        lifetime.close()
        assertEquals(listOf(original), closed)
        assertTrue(next.isOpen())
        next.close()
        assertEquals(listOf(original, replacement), closed)
    }

    @Test fun lateCancellationOrDuplicatePublicationNeverClosesHandedOffControlResource() {
        val closed = ArrayList<Resource>()
        val publication = LiveNativePublication<Resource> { closed.add(it) }
        val control = Resource(8)
        publication.publish(control)
        publication.publish(control)
        assertTrue(closed.isEmpty())
        assertSame(control, publication.take())
        publication.cancel()
        publication.publish(control)
        assertTrue(closed.isEmpty())
        val unpublished = Resource(9)
        publication.publish(unpublished)
        assertEquals(listOf(unpublished), closed)
        assertNull(publication.take())
    }

    @Test fun cancelledConstructionDisposesOnlyItsLateUnpublishedResource() {
        val closed = ArrayList<Resource>()
        val publication = LiveNativePublication<Resource> { closed.add(it) }
        publication.cancel()
        val abandoned = Resource(10)
        publication.publish(abandoned)
        assertEquals(listOf(abandoned), closed)
        assertNull(publication.take())
        publication.cancel()
        assertEquals(listOf(abandoned), closed)
    }

    @Test fun callerImplementedNativeListenerCannotMintRealBindingProvenance() {
        val fake = object : LiveNativeListener {
            override val identity = Any()
            override fun isOpen() = true
            override fun accept(deadlineNs: Long, current: () -> Boolean): LiveNativeDuplex? =
                error("No native I/O in fixtures")
            override fun close() = Unit
        }
        assertNull(LiveNativeListenerBinding.issue(fake))
    }
}

/** Real JVM TCP only: no Android Network/Os, fixed ports, discovery, or advertisement. */
class LiveNativeLoopbackTest {
    private fun connectedPair(block: (Socket, Socket) -> Unit) {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket().use { listener ->
            listener.reuseAddress = false
            listener.bind(InetSocketAddress(loopback, 0), 1)
            listener.soTimeout = 750
            Socket().use { client ->
                client.connect(listener.localSocketAddress, 750)
                client.soTimeout = 750
                listener.accept().use { peer ->
                    peer.soTimeout = 750
                    block(client, peer)
                }
            }
        }
    }

    @Test(timeout = 5000) fun retirementRetainsRealTcpUntilLastBorrowReleases() {
        connectedPair { client, peer ->
            val lifetime = LiveNativeLifetime(client) { it.close() }
            val borrowed = lifetime.borrow()!!
            try {
                lifetime.close()
                assertFalse(lifetime.isOpen())
                assertFalse(client.isClosed)
                borrowed.value.getOutputStream().write(37)
                assertEquals(37, peer.getInputStream().read())
            } finally {
                borrowed.close()
                lifetime.close()
            }
            assertTrue(client.isClosed)
            assertEquals(-1, peer.getInputStream().read())
        }
    }

    @Test(timeout = 5000) fun publicationCancellationCannotCloseHandedOffRealTcp() {
        connectedPair { client, peer ->
            val publication = LiveNativePublication<Socket> { it.close() }
            publication.publish(client)
            val handedOff = publication.take()!!
            publication.cancel()
            publication.publish(client)
            assertFalse(handedOff.isClosed)
            handedOff.getOutputStream().write(53)
            assertEquals(53, peer.getInputStream().read())
            peer.getOutputStream().write(71)
            assertEquals(71, handedOff.getInputStream().read())
        }
    }
}
