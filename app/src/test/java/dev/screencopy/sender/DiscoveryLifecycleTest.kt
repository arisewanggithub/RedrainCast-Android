package dev.screencopy.sender

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.MulticastSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@ConscryptMode(ConscryptMode.Mode.OFF)
class DiscoveryLifecycleTest {
    @Test fun incompleteMetadataPurgesEveryStoppedNetworkBeforePublication() {
        withDiscovery { callback, directory, published, first, second, _ ->
            callback.onAvailable(first)
            callback.onAvailable(second)
            seed(directory, first, second)

            callback.onCapabilitiesChanged(first, wifiCapabilities())

            assertTrue(published.last().isEmpty())
            assertTrue(directory.snapshot(System.nanoTime()).isEmpty())
        }
    }

    @Test fun unknownInterfacePurgesOtherStoppedNetworksBeforePublication() {
        withDiscovery { callback, directory, published, first, second, _ ->
            callback.onAvailable(first)
            callback.onAvailable(second)
            callback.onCapabilitiesChanged(first, wifiCapabilities())
            callback.onCapabilitiesChanged(second, wifiCapabilities())
            callback.onLinkPropertiesChanged(first, properties("unused_discovery1"))
            callback.onLinkPropertiesChanged(second, properties("unused_discovery2"))
            seed(directory, first, second)

            callback.onLinkPropertiesChanged(first, properties(null))

            assertTrue(published.last().isEmpty())
            assertTrue(directory.snapshot(System.nanoTime()).isEmpty())
        }
    }

    @Test fun vanishedLiveInterfacePurgesOnlyItsNetworkAndRetiresWorker() {
        val errors = mutableListOf<String>()
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val live = multicastInterface()
            interfaces.`when`<NetworkInterface> {
                NetworkInterface.getByName("test0")
            }.thenReturn(live)
            interfaces.`when`<NetworkInterface> {
                NetworkInterface.getByName("test1")
            }.thenReturn(live)
            withDiscovery(errors) { callback, directory, published, first, second, discovery ->
                prepare(callback, first, second)
                seed(directory, first, second)
                callback.onCapabilitiesChanged(second, wifiCapabilities())
                assertEquals(2, published.last().single().endpoints.size)

                val state = field<Map<Network, Any>>(discovery, "states").getValue(first)
                val workers = field<MutableMap<Any, Any>>(state, "workers")
                val key = construct("WorkerKey", "test0", Discovery.AddressFamily.IPV4)
                val socket = Mockito.mock(MulticastSocket::class.java)
                val worker = construct("ReceiveWorker", discovery, state, key, live, socket,
                    Mockito.mock(DiscoverySocket::class.java))
                workers[key] = worker
                interfaces.`when`<NetworkInterface> {
                    NetworkInterface.getByName("test0")
                }.thenReturn(null)

                callback.onCapabilitiesChanged(first, wifiCapabilities())

                assertEquals(listOf(second), published.last().single().endpoints.map { it.network })
                assertEquals(listOf(second),
                    directory.snapshot(System.nanoTime()).single().endpoints.map { it.network })
                assertTrue(workers.isEmpty())
                assertFalse(field<Boolean>(worker, "running"))
                Mockito.verify(socket).close()
                assertEquals(1, errors.size)
            }
        }
    }

    @Test fun failedLiveLookupOnSameSignaturePurgesBeforePublicationAndCanRecover() {
        val errors = mutableListOf<String>()
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val live = multicastInterface()
            interfaces.`when`<NetworkInterface> {
                NetworkInterface.getByName("test0")
            }.thenThrow(SocketException("Interface disappeared"))
            interfaces.`when`<NetworkInterface> {
                NetworkInterface.getByName("test1")
            }.thenReturn(live)
            withDiscovery(errors) { callback, directory, published, first, second, _ ->
                prepare(callback, first, second)
                assertTrue(published.last().isEmpty())
                assertEquals(1, errors.size)
                seed(directory, first, second)

                callback.onLinkPropertiesChanged(first, properties("test0"))

                assertEquals(listOf(second), published.last().single().endpoints.map { it.network })
                assertEquals(2, errors.size)
                interfaces.`when`<NetworkInterface> {
                    NetworkInterface.getByName("test0")
                }.thenReturn(live)
                seed(directory, first, second)
                callback.onLinkPropertiesChanged(first, properties("test0"))
                assertEquals(2, published.last().single().endpoints.size)
                assertEquals(2, errors.size)
            }
        }
    }

    @Test fun changedInterfaceIndexRetiresAndQuarantinesOnlyAffectedNetwork() {
        val errors = mutableListOf<String>()
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val original = multicastInterface()
            val replacement = multicastInterface(2)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test0") }
                .thenReturn(original)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test1") }
                .thenReturn(original)
            withDiscovery(errors) { callback, directory, published, first, second, discovery ->
                prepare(callback, first, second)
                val state = field<Map<Network, Any>>(discovery, "states").getValue(first)
                val currentProperties = properties("test0", "192.0.2.10")
                setField(state, "properties", currentProperties)
                setField(state, "signature", "test0:${currentProperties.linkAddresses.joinToString()}")
                val workers = field<MutableMap<Any, Any>>(state, "workers")
                val key = construct("WorkerKey", "test0", Discovery.AddressFamily.IPV4)
                val socket = Mockito.mock(MulticastSocket::class.java)
                val worker = construct("ReceiveWorker", discovery, state, key, original, socket,
                    Mockito.mock(DiscoverySocket::class.java))
                workers[key] = worker
                seed(directory, first, second)

                callback.onCapabilitiesChanged(second, wifiCapabilities())
                assertTrue(field<Boolean>(worker, "running"))
                assertTrue(workers[key] === worker)
                assertEquals(2, published.last().single().endpoints.size)
                Mockito.verify(socket, Mockito.never()).close()

                interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test0") }
                    .thenReturn(replacement)
                val packet = DiscoverySocket.Packet(byteArrayOf(), InetAddress.getByName("192.0.2.1"), 1)
                var admitted = false
                val result = admitDiscoveryPacket(field(discovery, "lock"), packet, 1,
                    Discovery.AddressFamily.IPV4,
                    { field<Boolean>(worker, "running") && workers[key] === worker },
                    {
                        callback.onCapabilitiesChanged(second, wifiCapabilities())
                        "decoded"
                    }, { admitted = true })

                assertEquals(null, result)
                assertFalse(admitted)
                assertTrue(workers.isEmpty())
                assertFalse(field<Boolean>(worker, "running"))
                Mockito.verify(socket).close()
                assertEquals(listOf(second), published.last().single().endpoints.map { it.network })
                assertEquals(listOf(second),
                    directory.snapshot(System.nanoTime()).single().endpoints.map { it.network })
                assertEquals(1, errors.size)

                callback.onLinkPropertiesChanged(first, currentProperties)
                callback.onLinkPropertiesChanged(first, properties("test0", "192.0.2.11"))
                callback.onCapabilitiesChanged(first, wifiCapabilities())
                assertTrue(workers.isEmpty())
                assertEquals(listOf(second), published.last().single().endpoints.map { it.network })
                assertEquals(1, errors.size)

                callback.onLost(first)
                callback.onAvailable(first)
                callback.onCapabilitiesChanged(first, wifiCapabilities())
                callback.onLinkPropertiesChanged(first, properties("test0"))
                seed(directory, first, second)
                callback.onCapabilitiesChanged(second, wifiCapabilities())
                assertEquals(2, published.last().single().endpoints.size)
            }
        }
    }

    @Test fun changedAddressCallbackChecksSavedInterfaceIndexBeforeRetiringWorkers() {
        val errors = mutableListOf<String>()
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val original = multicastInterface()
            val replacement = multicastInterface(2)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test0") }
                .thenReturn(original)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test1") }
                .thenReturn(original)
            withDiscovery(errors) { callback, directory, published, first, second, discovery ->
                prepare(callback, first, second)
                val state = field<Map<Network, Any>>(discovery, "states").getValue(first)
                val currentProperties = properties("test0", "192.0.2.10")
                setField(state, "properties", currentProperties)
                setField(state, "signature", "test0:${currentProperties.linkAddresses.joinToString()}")
                val workers = field<MutableMap<Any, Any>>(state, "workers")
                val key = construct("WorkerKey", "test0", Discovery.AddressFamily.IPV4)
                val socket = Mockito.mock(MulticastSocket::class.java)
                val worker = construct("ReceiveWorker", discovery, state, key, original, socket,
                    Mockito.mock(DiscoverySocket::class.java))
                workers[key] = worker
                seed(directory, first, second)
                interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test0") }
                    .thenReturn(replacement)

                callback.onLinkPropertiesChanged(first, properties("test0", "192.0.2.11"))

                assertTrue(field<Boolean>(state, "interfaceIdentityLost"))
                assertTrue(workers.isEmpty())
                assertFalse(field<Boolean>(worker, "running"))
                Mockito.verify(socket).close()
                assertEquals(listOf(second), published.last().single().endpoints.map { it.network })
                assertEquals(listOf(second),
                    directory.snapshot(System.nanoTime()).single().endpoints.map { it.network })
                assertEquals(1, errors.size)

                callback.onLinkPropertiesChanged(first, properties("test0", "192.0.2.12"))
                assertTrue(field<Boolean>(state, "interfaceIdentityLost"))
                assertEquals(listOf(second), published.last().single().endpoints.map { it.network })
                assertEquals(1, errors.size)
            }
        }
    }

    @Test fun changedAddressCallbackWithSameInterfaceIndexRemainsEligible() {
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val original = multicastInterface()
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test0") }
                .thenReturn(original)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("test1") }
                .thenReturn(original)
            withDiscovery { callback, directory, _, first, second, discovery ->
                prepare(callback, first, second)
                val state = field<Map<Network, Any>>(discovery, "states").getValue(first)
                val currentProperties = properties("test0", "192.0.2.10")
                setField(state, "properties", currentProperties)
                setField(state, "signature", "test0:${currentProperties.linkAddresses.joinToString()}")
                val workers = field<MutableMap<Any, Any>>(state, "workers")
                val key = construct("WorkerKey", "test0", Discovery.AddressFamily.IPV4)
                val socket = Mockito.mock(MulticastSocket::class.java)
                val worker = construct("ReceiveWorker", discovery, state, key, original, socket,
                    Mockito.mock(DiscoverySocket::class.java))
                workers[key] = worker
                seed(directory, first, second)

                callback.onLinkPropertiesChanged(first, properties("test0", "192.0.2.11"))

                assertFalse(field<Boolean>(state, "interfaceIdentityLost"))
                assertFalse(field<Boolean>(worker, "running"))
                Mockito.verify(socket).close()
                seed(directory, first, second)
                callback.onCapabilitiesChanged(first, wifiCapabilities())
                assertEquals(2, directory.snapshot(System.nanoTime()).single().endpoints.size)
            }
        }
    }

    private fun multicastInterface(index: Int = 1): NetworkInterface =
        Mockito.mock(NetworkInterface::class.java).also {
            Mockito.`when`(it.supportsMulticast()).thenReturn(true)
            Mockito.`when`(it.index).thenReturn(index)
        }

    private fun prepare(callback: ConnectivityManager.NetworkCallback, first: Network, second: Network) {
        callback.onAvailable(first)
        callback.onAvailable(second)
        callback.onCapabilitiesChanged(first, wifiCapabilities())
        callback.onCapabilitiesChanged(second, wifiCapabilities())
        callback.onLinkPropertiesChanged(first, properties("test0"))
        callback.onLinkPropertiesChanged(second, properties("test1"))
    }

    private fun construct(name: String, vararg arguments: Any): Any =
        Discovery::class.java.declaredClasses.single { it.simpleName == name }
            .declaredConstructors.single().let {
                it.isAccessible = true
                it.newInstance(*arguments)
            }

    private fun withDiscovery(
        errors: MutableList<String> = mutableListOf(),
        test: (
            ConnectivityManager.NetworkCallback, ReceiverDirectory,
            MutableList<List<Discovery.ReceiverGroup>>, Network, Network, Discovery
        ) -> Unit
    ) {
        val published = mutableListOf<List<Discovery.ReceiverGroup>>()
        val discovery = Discovery(RuntimeEnvironment.getApplication(), { published.add(it) }, { errors.add(it) })
        try {
            val callback = field<ConnectivityManager.NetworkCallback>(discovery, "networkCallback")
            val directory = field<ReceiverDirectory>(discovery, "directory")
            test(callback, directory, published, Mockito.mock(Network::class.java),
                Mockito.mock(Network::class.java), discovery)
        } finally {
            discovery.close()
        }
    }

    private inline fun <reified T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(owner) as T
        }

    private fun setField(owner: Any, name: String, value: Any) {
        owner.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.set(owner, value)
        }
    }

    private fun wifiCapabilities(): NetworkCapabilities =
        Mockito.mock(NetworkCapabilities::class.java).also {
            Mockito.`when`(it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true)
        }

    private fun properties(interfaceName: String?, address: String? = null): LinkProperties =
        Mockito.mock(LinkProperties::class.java).also {
            Mockito.`when`(it.interfaceName).thenReturn(interfaceName)
            val addresses = if (address == null) emptyList() else listOf(
                Mockito.mock(LinkAddress::class.java).also { link ->
                    Mockito.`when`(link.address).thenReturn(InetAddress.getByName(address))
                })
            Mockito.`when`(it.linkAddresses).thenReturn(addresses)
        }

    private fun seed(directory: ReceiverDirectory, first: Network, second: Network) {
        val now = System.nanoTime()
        listOf(first, second).forEachIndexed { index, network ->
            val endpoint = Discovery.Endpoint("192.0.2.${index + 1}", 27183, network,
                "test$index", Discovery.AddressFamily.IPV4, now)
            val receiver = Discovery.ReceiverGroup("0123456789abcdef0123456789abcdef",
                "Receiver", "available", null, null, listOf(endpoint))
            directory.update(receiver, endpoint)
        }
        assertEquals(2, directory.snapshot(now).single().endpoints.size)
    }
}
