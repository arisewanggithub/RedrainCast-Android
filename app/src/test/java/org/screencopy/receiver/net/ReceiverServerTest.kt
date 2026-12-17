package org.screencopy.receiver.net

import android.net.Network
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.protocol.*
import org.screencopy.receiver.ui.ReceiverScreen
import org.screencopy.receiver.ui.ReceiverScreenEvent
import org.screencopy.receiver.ui.ScreenPhase
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ReceiverServerTest {
    @Test fun oversizedDiscoveryAddressListReportsUnavailableAndKeepsManualListenerOpen() {
        val statuses = ConcurrentLinkedQueue<Pair<String, String>>()
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            onStatus = { state, message -> statuses.add(state to message) }).use { server ->
            server.start()
            val addresses = (1..17).map {
                ReceiverDisplayAddress(InetAddress.getByName("192.0.2.$it"), "wlan0", null)
            }
            server.javaClass.getDeclaredField("advertisedAddressSnapshot").apply {
                isAccessible = true
                set(server, addresses)
            }
            server.javaClass.getDeclaredMethod("advertise").apply {
                isAccessible = true
                invoke(server)
            }

            val failure = statuses.single { it.first == "Discovery unavailable" }
            assertTrue(failure.second.contains("exceeds 16 entries"))
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use {
                assertTrue(it.isConnected)
            }
        }
    }

    @Test fun preferredPortIsUsedWhenAvailable() {
        val loopback = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket().use { it.bind(InetSocketAddress(loopback, ReceiverServer.PORT)) }
        } catch (e: IOException) {
            assumeNoException("Preferred port is already in use", e)
        }
        val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
        ReceiverServer.forProtocolTests("Receiver", port = ReceiverServer.PORT, bindAddress = loopback,
            discoveryEnabled = false, onScreenEvent = { events.add(it) }).use { server ->
            server.start()
            assertEquals(54321, server.listeningPort)
            assertEquals(server.listeningPort, StrictJson.decode(server.advertisement()).getInt("port"))
            assertTrue(events.filterIsInstance<ReceiverScreenEvent.Listener>().first().addresses
                .all { it.endsWith(":${server.listeningPort}") })
        }
    }

    @Test fun occupiedPreferredPortFallsBackAndReportsActualPort() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val occupied = ServerSocket()
        try {
            occupied.bind(InetSocketAddress(loopback, ReceiverServer.PORT))
        } catch (e: IOException) {
            occupied.close()
            assumeNoException("Preferred port is already in use", e)
        }
        occupied.use {
            val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
            val diagnostic = AtomicReference<String>()
            val logged = CountDownLatch(1)
            ReceiverServer.forProtocolTests("Receiver", port = ReceiverServer.PORT, bindAddress = loopback,
                discoveryEnabled = false, onScreenEvent = { event -> events.add(event) },
                onDiscoveryDiagnostic = { line ->
                    if (line.startsWith("event=RECEIVER_PREFERRED_PORT_BIND_FAILED ")) {
                        diagnostic.set(line)
                        logged.countDown()
                    }
                }).use { server ->
                server.start()
                assertTrue(logged.await(5, TimeUnit.SECONDS))
                assertTrue(diagnostic.get().contains("tcpPort=54321"))
                assertTrue(server.listeningPort in 1..65535)
                assertNotEquals(ReceiverServer.PORT, server.listeningPort)
                assertEquals(server.listeningPort, StrictJson.decode(server.advertisement()).getInt("port"))
                assertTrue(events.filterIsInstance<ReceiverScreenEvent.Listener>().first().addresses
                    .all { it.endsWith(":${server.listeningPort}") })
                Socket(loopback, server.listeningPort).use { assertTrue(it.isConnected) }
            }
        }
    }

    @Test fun fallbackBindFailurePropagatesAndClosesBothSockets() {
        val failure = IOException("fallback failed")
        val sockets = mutableListOf<ServerSocket>()
        val ports = mutableListOf<Int>()
        ReceiverServer.forProtocolTests("Receiver", port = ReceiverServer.PORT, discoveryEnabled = false,
            listenerFactoryForTests = {
                val socket = object : ServerSocket() {
                    override fun bind(endpoint: SocketAddress, backlog: Int) {
                        ports.add((endpoint as InetSocketAddress).port)
                        if (ports.size == 1) throw IOException("preferred failed")
                        throw failure
                    }
                }
                sockets.add(socket)
                socket
            }).use { server ->
            try {
                server.start()
                fail("Expected fallback bind failure")
            } catch (e: IOException) {
                assertSame(failure, e)
            }
            assertEquals(listOf(ReceiverServer.PORT, 0), ports)
            assertTrue(sockets.all { it.isClosed })
        }
    }

    @Test fun unrelatedBindFailureDoesNotTriggerFallback() {
        val failure = IllegalStateException("unexpected failure")
        val sockets = mutableListOf<ServerSocket>()
        ReceiverServer.forProtocolTests("Receiver", port = ReceiverServer.PORT, discoveryEnabled = false,
            listenerFactoryForTests = {
                object : ServerSocket() {
                    override fun bind(endpoint: SocketAddress, backlog: Int) { throw failure }
                }.also { sockets.add(it) }
            }).use { server ->
            try {
                server.start()
                fail("Expected bind failure")
            } catch (e: IllegalStateException) {
                assertSame(failure, e)
            }
            assertEquals(1, sockets.size)
            assertTrue(sockets.single().isClosed)
        }
    }

    @Test fun receiverAddressesKeepIpv4OrderingAndAppendSortedIpv6Endpoints() {
        val v4a = InetAddress.getByName("192.168.1.3")
        val v4b = InetAddress.getByName("10.0.0.5")
        val v6a = InetAddress.getByName("fe80::1%3")
        val v6b = InetAddress.getByName("2001:db8::1")
        assertTrue(v6a.hostAddress!!.endsWith("%3"))
        val ordered = orderedReceiverAddresses(listOf(v6a, v4a, v6b, v4b, v4a))
        assertEquals(listOf(v4b.hostAddress, v4a.hostAddress, v4a.hostAddress) +
            listOf(v6a.hostAddress, v6b.hostAddress).sorted(), ordered)
        assertEquals("10.0.0.5:1234", receiverEndpoint(v4b.hostAddress!!, 1234))
        assertEquals("[${v6a.hostAddress}]:1234", receiverEndpoint(v6a.hostAddress!!, 1234))
        assertTrue(receiverEndpoint(v6a.hostAddress!!, 1234).endsWith("%3]:1234"))
        assertEquals(listOf(v6a.hostAddress), orderedReceiverAddresses(listOf(v6a)))
        assertTrue(orderedReceiverAddresses(emptyList()).isEmpty())
    }

    @Test fun typedDisplaySnapshotUsesTheExactEligibleAddressesAndTheirNetwork() {
        val addresses = listOf(InetAddress.getByName("192.168.1.3"),
            InetAddress.getByName("2001:db8::1"))
        val iface = ReceiverDisplayInterface("wlan0", false, addresses)
        val network = Mockito.mock(Network::class.java)
        val mappings = addresses.associate { receiverAddressNetworkKey("wlan0", it) to network }
        val metadata = ReceiverDisplayNetworks(addressNetworks = mappings)

        val snapshot = receiverDisplayAddressSnapshot(listOf(iface), metadata)
        assertEquals(receiverDisplayAddresses(listOf(iface), metadata), snapshot.map { it.address.hostAddress })
        assertEquals(addresses.map { it.address.toList() }, snapshot.map { it.address.address.toList() })
        assertTrue(snapshot.all { it.network === network })
    }

    @Test fun receiverDisplayExcludesSoftwareAndVpnButKeepsPhysicalAndCellular() {
        fun item(name: String, address: String, virtual: Boolean = false) =
            ReceiverDisplayInterface(name, virtual, listOf(InetAddress.getByName(address)))
        val interfaces = listOf(
            item("tun3", "10.0.0.1"), item("ifb12", "10.0.0.2"),
            item("dummy9", "10.0.0.3"), item("wg1", "10.0.0.4"),
            item("veth123", "10.0.0.5"), item("vendor-vpn", "10.0.0.6"),
            item("br0", "10.0.0.8"), item("ovnet3", "10.0.0.9"),
            item("unknown-subinterface", "10.0.0.7", virtual = true),
            item("wlan0", "fe80::10%3"), item("wlan0", "192.168.1.3"),
            item("eth0", "10.1.0.1"), item("rmnet_data2", "2001:db8::1", virtual = true),
            item("r_rmnet_data0", "fe80::1%4", virtual = true)
        )
        val expected = orderedReceiverAddresses(listOf("192.168.1.3", "10.1.0.1", "2001:db8::1")
            .map { InetAddress.getByName(it) })
        assertEquals(expected, receiverDisplayAddresses(interfaces, ReceiverDisplayNetworks(vpnInterfaces = setOf("vendor-vpn"))))
    }

    @Test fun receiverDisplayOmitsIpv6LinkLocalWithoutFallback() {
        val linkLocal = listOf("fe80::1%3", "febf::1").map { InetAddress.getByName(it) }
        val onlyLinkLocal = ReceiverDisplayInterface("wlan0", false, linkLocal)
        assertTrue(receiverDisplayAddresses(listOf(onlyLinkLocal), ReceiverDisplayNetworks()).isEmpty())

        val retained = listOf("169.254.1.2", "192.168.1.2", "fd12:3456::1", "2001:db8::2")
            .map { InetAddress.getByName(it) }
        val mixed = ReceiverDisplayInterface("wlan0", false, linkLocal + retained)
        assertEquals(orderedReceiverAddresses(retained), receiverDisplayAddresses(listOf(mixed), ReceiverDisplayNetworks()))
    }

    @Test fun lanIpv6SelectionKeepsOnlyLinkLocalAndPreservesIpv4AndInterfaceExclusions() {
        val linkLocal = InetAddress.getByName("fe80::1%3")
        val upperLinkLocal = InetAddress.getByName("febf::1%3")
        val ipv4 = listOf("10.0.0.1", "169.254.1.2", "192.0.0.9").map { InetAddress.getByName(it) }
        val excluded = listOf("fd12::1", "2001:4860::1", "fec0::1", "::", "::1", "ff02::1",
            "192.0.0.2", "127.0.0.1", "224.1.2.3").map { InetAddress.getByName(it) }
        val addresses = ipv4 + linkLocal + upperLinkLocal + excluded
        val names = setOf("wifi", "wired", "vendor-vpn", "ims", "tun0", "virtual")
        val interfaces = names.map { ReceiverDisplayInterface(it, it == "virtual", addresses) }
        val metadata = ReceiverDisplayNetworks(vpnInterfaces = setOf("vendor-vpn"),
            imsOnlyInterfaces = setOf("ims"), lanInterfaces = names)
        val selected = receiverDisplayAddressSnapshot(interfaces, metadata)
        assertEquals(setOf("wifi", "wired"), selected.map { it.interfaceName }.toSet())
        for (name in listOf("wifi", "wired")) {
            assertEquals((ipv4 + linkLocal + upperLinkLocal).toSet(),
                selected.filter { it.interfaceName == name }.map { it.address }.toSet())
        }
        assertTrue(receiverDisplayAddresses(interfaces, metadata).none { '%' in it })
        assertTrue(receiverDisplayAddresses(
            listOf(ReceiverDisplayInterface("wifi", false, excluded)), metadata).isEmpty())
    }

    @Test fun linkLocalAdvertisementUsesZoneFreeDisplayAndMatchesScopedObservedSource() {
        val network = Mockito.mock(Network::class.java)
        val scoped = InetAddress.getByName("fe80::1%42") as Inet6Address
        val snapshot = receiverDisplayAddressSnapshot(
            listOf(ReceiverDisplayInterface("wifi", false,
                listOf(scoped, InetAddress.getByName("fd12::1"), InetAddress.getByName("2001:4860::1")))),
            ReceiverDisplayNetworks(lanInterfaces = setOf("wifi"),
                addressNetworks = mapOf(receiverAddressNetworkKey("wifi", scoped) to network)))
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false).use { server ->
            server.start()
            server.close()
            server.javaClass.getDeclaredField("advertisedAddressSnapshot").apply {
                isAccessible = true
                set(server, snapshot)
            }
            val bytes = server.advertisement()
            val listed = StrictJson.decode(bytes).getJSONArray("addresses")
            assertEquals(1, listed.length())
            assertEquals(server.displayAddresses(), listOf(listed.getString(0)))
            assertFalse(listed.getString(0).contains('%'))
            assertSame(scoped, server.displayAddressSnapshot().single().address)
            val ingressSource = Inet6Address.getByAddress(null, scoped.address, 7)
            val endpoint = dev.screencopy.sender.Discovery.decode(bytes, ingressSource, network, "sender-wifi", 1).second
            assertEquals(listed.getString(0), endpoint.host)
            assertSame(network, endpoint.network)
            assertEquals("sender-wifi", endpoint.interfaceName)
            assertThrows(IOException::class.java) {
                dev.screencopy.sender.Discovery.decode(bytes, InetAddress.getByName("fe80::2%7"),
                    network, "sender-wifi", 1)
            }
            val invalid = StrictJson.decode(bytes).put("addresses", JSONArray().put(scoped.hostAddress))
            assertThrows(IOException::class.java) {
                dev.screencopy.sender.Discovery.decode(invalid.toString().toByteArray(),
                    ingressSource, network, "sender-wifi", 1)
            }
        }
    }

    @Test fun receiverDisplayFiltersUnusableSpecialIpv4WithoutExcludingReachableExceptions() {
        val hidden = listOf("0.1.2.3", "127.1.2.3", "192.0.0.2", "192.0.0.7", "192.0.0.8",
            "192.0.0.170", "192.0.2.1", "198.51.100.1", "203.0.113.1", "224.1.2.3", "255.255.255.255")
        val retained = listOf("10.0.0.1", "100.64.1.2", "169.254.1.2", "192.0.0.9", "192.0.0.10",
            "192.168.1.1", "198.18.0.1", "8.8.8.8", "2001:4860::1")
        val iface = ReceiverDisplayInterface("cellular", false, (hidden + retained).map { InetAddress.getByName(it) })
        assertEquals(orderedReceiverAddresses(retained.map { InetAddress.getByName(it) }),
            receiverDisplayAddresses(listOf(iface), ReceiverDisplayNetworks()))
    }

    @Test fun receiverDisplayUsesNetworkClassificationWithoutDroppingUnknownInterfaces() {
        fun iface(name: String, address: String, virtual: Boolean = false) =
            ReceiverDisplayInterface(name, virtual, listOf(InetAddress.getByName(address)))
        val interfaces = listOf(iface("ims", "10.0.0.1"), iface("shared", "10.0.0.2"),
            iface("unmatched", "10.0.0.3"), iface("vendor-cell", "10.0.0.4", true))
        val networks = ReceiverDisplayNetworks(imsOnlyInterfaces = setOf("ims"),
            internetCellularInterfaces = setOf("vendor-cell"))
        assertEquals(listOf("10.0.0.2", "10.0.0.3", "10.0.0.4"), receiverDisplayAddresses(interfaces, networks))
    }

    @Test fun temporaryIpv6IsHiddenOnlyWhenStableSameInterfaceScopeAndPrefixExist() {
        fun ip(value: String) = InetAddress.getByName(value) as Inet6Address
        val stable = ip("2001:4860:1234:5678::1")
        val temporary = ip("2001:4860:1234:5678::2")
        val otherPrefix = ip("2001:4860:1234:9999::2")
        val ula = ip("fd12:3456:789a:5678::1")
        val same = listOf(stable, temporary, otherPrefix, ula)
        val iface = ReceiverDisplayInterface("wlan0", false, same)
        fun metadata(ip: Inet6Address, temporary: Boolean, prefix: Int = 64, scope: Int = 0, usable: Boolean = true) =
            ReceiverIpv6Address(ip, prefix, scope, temporary, usable)
        val records = listOf(metadata(stable, false), metadata(temporary, true),
            metadata(otherPrefix, true), metadata(ula, false))
        fun display(addresses: List<ReceiverDisplayInterface>, entries: List<ReceiverIpv6Address>) =
            receiverDisplayAddresses(addresses, ReceiverDisplayNetworks(ipv6Addresses = mapOf("wlan0" to entries)))
        assertEquals(orderedReceiverAddresses(listOf(stable, otherPrefix, ula)), display(listOf(iface), records))
        assertEquals(orderedReceiverAddresses(listOf(temporary)),
            display(listOf(ReceiverDisplayInterface("wlan0", false, listOf(temporary))), records))
        assertEquals(orderedReceiverAddresses(same), display(listOf(iface), emptyList()))
        assertEquals(orderedReceiverAddresses(same),
            display(listOf(iface), records.map { if (it.address == stable) it.copy(scope = 1) else it }))
        assertEquals(orderedReceiverAddresses(same),
            display(listOf(iface), records.map { if (it.address == stable) it.copy(prefixLength = 56) else it }))
        assertEquals(orderedReceiverAddresses(same),
            display(listOf(iface), records.map { if (it.address == stable) it.copy(usable = false) else it }))
        assertEquals(orderedReceiverAddresses(same),
            display(listOf(iface), records + metadata(stable, true)))
        val separate = listOf(ReceiverDisplayInterface("wlan0", false, listOf(temporary)),
            ReceiverDisplayInterface("eth0", false, listOf(stable)))
        assertEquals(orderedReceiverAddresses(listOf(temporary, stable)), display(separate, records))
    }

    @Test fun temporaryIpv6GlobalIsNotHiddenByUlaEvenForBroadPrefix() {
        val global = InetAddress.getByName("2001:4860::2") as Inet6Address
        val ula = InetAddress.getByName("fd12::1") as Inet6Address
        val iface = ReceiverDisplayInterface("wlan0", false, listOf(global, ula))
        val info = listOf(ReceiverIpv6Address(global, 1, 0, true, true),
            ReceiverIpv6Address(ula, 1, 0, false, true))
        assertEquals(orderedReceiverAddresses(iface.addresses),
            receiverDisplayAddresses(listOf(iface), ReceiverDisplayNetworks(ipv6Addresses = mapOf("wlan0" to info))))
    }

    @Test fun telemetryNegotiationSelectsOnlySupportedOfferAndRequest() {
        val capability = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability()
        val scenarios = listOf(
            Triple(capability, capability, true),
            Triple(null, null, false),
            Triple(capability, null, false),
            Triple(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("version", 1), null, false),
            Triple(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("intervalMs", 2000), null, false),
            Triple(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("maxBatchBytes", 8191), null, false)
        )
        for ((offered, selected, expected) in scenarios) ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                val hello = helloPayload()
                if (offered != null) hello.put("sessionTelemetry", offered)
                send(peer, Type.HELLO, hello)
                val response = read(peer)
                assertEquals(Type.HELLO, response.type)
                assertEquals(expected || offered === capability, response.json().has("sessionTelemetry"))
                val request = settings()
                if (selected != null) request.put("sessionTelemetry", selected)
                send(peer, Type.SESSION_REQUEST, request, 77)
                val accept = read(peer)
                assertEquals(Type.SESSION_ACCEPT, accept.type)
                assertEquals(expected, accept.json().has("sessionTelemetry"))
                if (expected) {
                    val actual = accept.json().getJSONObject("sessionTelemetry")
                    assertEquals(2, actual.getInt("version"))
                    assertEquals(1000, actual.getInt("intervalMs"))
                    assertEquals(8192, actual.getInt("maxBatchBytes"))
                }
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                if (expected) {
                    val final = read(peer)
                    assertEquals(Type.STATUS, final.type)
                    assertTrue(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload).final)
                }
                assertEquals(Type.SESSION_END, read(peer).type)
            }
            await { !server.busyForUpdate }
        }
    }

    @Test fun futureTelemetryHelloStillAttachesAndRoutesSessionWithoutTelemetry() {
        for (version in listOf(1, 3)) ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                val future = JSONObject().put("version", version)
                    .put("batching", JSONObject().put("mode", "new"))
                val response = hello(peer, helloPayload().put("sessionTelemetry", future))
                assertFalse(response.json().has("sessionTelemetry"))
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                val acceptance = read(peer)
                assertEquals(Type.SESSION_ACCEPT, acceptance.type)
                assertEquals(77L, acceptance.session)
                assertFalse(acceptance.json().has("sessionTelemetry"))
                MediaSockets.attach(server, acceptance).use {
                    send(peer, Type.PING, JSONObject().put("nonce", 123), 77)
                    val pong = read(peer)
                    assertEquals(Type.PONG, pong.type)
                    assertEquals(77L, pong.session)
                    assertEquals(123, pong.json().getInt("nonce"))
                    send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                    val end = read(peer)
                    assertEquals(Type.SESSION_END, end.type)
                    assertEquals(77L, end.session)
                }
            }
            await { !server.busyForUpdate }
        }
    }

    @Test(timeout = 10000) fun telemetryStreamsAndFinalPrecedesEitherTerminal() {
        for (receiverStops in listOf(false, true)) ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                val capability = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability()
                send(peer, Type.HELLO, helloPayload().put("sessionTelemetry", capability))
                assertTrue(read(peer).json().has("sessionTelemetry"))
                send(peer, Type.SESSION_REQUEST, settings().put("sessionTelemetry", capability), 77)
                assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                dev.redrain.cast.diagnostics.TelemetryRegistry.event("receiver", 77,
                    dev.redrain.cast.diagnostics.DiagnosticKind.RECOVERY.ordinal + 1,
                    dev.redrain.cast.diagnostics.DiagnosticStage.PRESSURE.ordinal, 1, 1, 42,
                    detail = listOf(0, 0, 0, 0, 1), pressure = true)
                val periodic = read(peer)
                assertEquals(Type.STATUS, periodic.type)
                assertTrue(periodic.payload.size <= 8192)
                val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(periodic.payload)
                assertFalse(batch.final)
                assertEquals(42, batch.firstPressure!!.value)
                if (receiverStops) server.disconnect("done")
                else send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                val final = read(peer)
                assertEquals(Type.STATUS, final.type)
                val finalBatch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(final.payload)
                assertTrue(finalBatch.final)
                assertTrue(final.payload.size <= 8192)
                assertTrue(finalBatch.sequence > batch.sequence)
                val terminal = read(peer)
                assertEquals(if (receiverStops) Type.STOP else Type.SESSION_END, terminal.type)
                assertEquals(finalBatch.sequence.toString(), terminal.json().getString("finalSeq"))
                assertTrue(terminal.json().getBoolean("cleanupSucceeded"))
                if (receiverStops) send(peer, Type.SESSION_END, JSONObject().put("reason", "done"), 77)
            }
            await { !server.busyForUpdate }
        }
    }

    @Test fun telemetryNegotiationRejectsMalformedAndUnsolicitedCapabilities() {
        val invalid = listOf<Any>("yes", JSONObject.NULL,
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("intervalMs", "1000"),
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("extra", 1))
        for (value in invalid) ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("sessionTelemetry", value))
                assertEquals(Type.ERROR, read(peer).type)
            }
            assertFalse(server.busyForUpdate)
        }
        for (value in invalid + dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability()) {
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                connect(server).use { peer ->
                    send(peer, Type.HELLO, helloPayload())
                    assertEquals(Type.HELLO, read(peer).type)
                    send(peer, Type.SESSION_REQUEST, settings().put("sessionTelemetry", value), 77)
                    assertEquals(Type.REJECT, read(peer).type)
                }
                await { !server.busyForUpdate }
            }
        }
    }

    @Test fun uncappedCapabilityIsAdvertisedAndZeroFpsCanBeAcceptedWithoutInventingACap() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                val response = hello(peer, helloPayload().put("uncappedFps", true))
                assertTrue(response.json().getBoolean("uncappedFps"))
                val request = settings().apply { getJSONObject("video").put("maxFps", 0) }
                send(peer, Type.SESSION_REQUEST, request, 77)
                assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                assertEquals(Type.SESSION_END, read(peer).type)
            }
            await { !server.busyForUpdate }
        }
    }

    @Test fun malformedUncappedCapabilityFailsBeforeSessionAdmission() {
        for (invalid in listOf("true", 1, JSONObject.NULL)) ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("uncappedFps", invalid))
                val response = read(peer)
                assertEquals(Type.ERROR, response.type)
                assertTrue(response.json().string("message").contains("uncappedFps must be boolean"))
            }
            assertFalse(server.busyForUpdate)
        }
    }

    @Test fun frameAverageAboveKnownContentLightIsRejectedBeforeAccept() {
        ReceiverServer.forProtocolTests("Receiver",
            receiveCapabilities = { ReceiveCapabilities(true, true) }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                assertEquals(Type.HELLO, read(peer).type)
                val color = HdrVideoColor(HdrStaticMetadata(
                    listOf(35400, 14600, 8500, 39850, 6550, 2300, 15635, 16450),
                    1000, 50, 400, 1000)).json()
                send(peer, Type.SESSION_REQUEST, hdrSettings().put("videoColor", color), 77)
                val response = read(peer)
                assertEquals(Type.REJECT, response.type)
                assertEquals("PROTOCOL", response.json().string("code"))
                assertEquals("Invalid HDR luminance metadata", response.json().string("message"))
            }
            await { !server.busyForUpdate }
        }
    }

    @Test fun canonicalMetadataMinimum65535IsAcceptedBut65536IsRejectedBeforeAccept() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/hdr-video.json"))
            .use { StrictJson.decode(it.readBytes()) }
        ReceiverServer.forProtocolTests("Receiver",
            receiveCapabilities = { ReceiveCapabilities(true, true) }).use { server ->
            server.start()
            for (minimum in listOf(65535, 65536)) {
                connect(server).use { peer ->
                    send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                    assertEquals(Type.HELLO, read(peer).type)
                    val color = fixture.obj("videoColor")
                    color.obj("staticMetadata").put("minMasteringTenThousandths", minimum)
                    send(peer, Type.SESSION_REQUEST, hdrSettings().put("videoColor", color), 77)
                    val response = read(peer)
                    if (minimum == 65535) {
                        assertEquals(Type.SESSION_ACCEPT, response.type)
                        assertEquals(65535, HdrVideoColor.parse(response.json().obj("videoColor"))
                            .staticMetadata?.minMasteringTenThousandths)
                        send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                        assertEquals(Type.SESSION_END, read(peer).type)
                    } else {
                        assertEquals(Type.REJECT, response.type)
                        assertEquals("UNSUPPORTED_CONFIG", response.json().string("code"))
                        assertTrue(response.json().string("message").contains("cannot be represented"))
                    }
                }
                await { !server.busyForUpdate }
            }
        }
    }

    @Test fun preparationDeadlineIsCheckedOnReceiptEvenBetweenMaintenanceTicks() {
        fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
        listOf<Int?>(1, 2, null).forEach { version ->
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                connect(server).use { peer ->
                    val payload = helloPayload().apply { version?.let { put("hdrVideoVersion", it) } }
                    send(peer, Type.HELLO, payload)
                    assertEquals(Type.HELLO, read(peer).type)
                    val pool = field(server, "clients").get(server) as ConnectionPool<*>
                    val connection = checkNotNull(pool.snapshot().single())
                    await { field(connection, "phase").get(connection) == "Negotiating" }
                    val timer = field(server, "timer").get(server) as java.util.concurrent.ScheduledExecutorService
                    timer.shutdown()
                    assertTrue(timer.awaitTermination(3, TimeUnit.SECONDS))
                    if (version == 1) {
                        field(connection, "phaseAt").setLong(connection, System.nanoTime() / 1_000_000 - 11000)
                        send(peer, Type.PING, JSONObject().put("nonce", 17))
                        assertEquals(Type.PONG, read(peer).type)
                    }
                    field(connection, "phaseAt").setLong(connection,
                        System.nanoTime() / 1_000_000 - HdrPreparationDeadline.milliseconds(version))
                    // A newly received request must not win the race against the next maintenance tick.
                    send(peer, Type.SESSION_REQUEST, settings(), 77)
                    val error = read(peer)
                    assertEquals(Type.ERROR, error.type)
                    assertEquals("TIMEOUT", error.json().string("code"))
                    assertFalse(server.busyForUpdate)
                }
            }
        }
    }

    @Test fun hdrDiscoveryAndHelloAreAdditiveButSelectionRequiresExplicitSupport() {
        val caps = ReceiveCapabilities(true, true)
        ReceiverServer.forProtocolTests("Receiver", receiveCapabilities = { caps }).use { server ->
            server.start()
            val advertisement = StrictJson.decode(server.advertisement())
            assertEquals(caps, ReceiveCapabilities.parse(advertisement.obj("receiveCapabilities")))
            assertTrue(server.advertisement().size <= 1024)
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, hdrSettings(), 77)
                assertEquals(Type.REJECT, read(peer).type)
            }
            await { !server.busyForUpdate }
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                assertEquals(caps, ReceiveCapabilities.parse(read(peer).json().obj("receiveCapabilities")))
                send(peer, Type.SESSION_REQUEST, hdrSettings(), 78)
                val accepted = read(peer)
                assertEquals(Type.SESSION_ACCEPT, accepted.type)
                assertEquals(HdrVideoColor(), HdrVideoColor.parse(accepted.json().obj("videoColor")))
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 78)
                assertEquals(Type.SESSION_END, read(peer).type)
            }
        }
    }

    @Test fun hdrConfigCannotDropColorAndNativeDisplayLossFailsExplicitly() {
        val caps = java.util.concurrent.atomic.AtomicReference(ReceiveCapabilities(true, true))
        ReceiverServer.forProtocolTests("Receiver", receiveCapabilities = { caps.get() }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                assertEquals(Type.HELLO, read(peer).type)
                send(peer, Type.SESSION_REQUEST, hdrSettings(), 77)
                MediaSockets.attach(server, read(peer)).use { media ->
                    val config = JSONObject().put("codec", "h265").put("width", 3840).put("height", 2160)
                        .put("csd", JSONArray().put(java.util.Base64.getEncoder().encodeToString(HdrVideoTest.configuration())))
                    media.configure(Message.json(Type.STREAM_CONFIG, config, 77, 1, 1))
                    val error = read(peer)
                    assertEquals(Type.ERROR, error.type)
                    assertEquals("UNSUPPORTED_CONFIG", error.json().string("code"))
                }
            }
            await { !server.busyForUpdate }
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                assertEquals(Type.HELLO, read(peer).type)
                send(peer, Type.SESSION_REQUEST, hdrSettings(), 78)
                assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                caps.set(ReceiveCapabilities(true, false))
                server.displayCapabilitiesChanged()
                val error = read(peer)
                assertEquals(Type.ERROR, error.type)
                assertEquals("UNSUPPORTED_CONFIG", error.json().string("code"))
                assertTrue(error.json().string("message").contains("restart casting with SDR"))
            }
        }
    }

    @Test fun changedDisplayBetweenHelloAndSelectionCannotAcceptHdrAndFutureVersionStaysSdr() {
        val caps = java.util.concurrent.atomic.AtomicReference(ReceiveCapabilities(true, true))
        ReceiverServer.forProtocolTests("Receiver", receiveCapabilities = { caps.get() }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                assertEquals(Type.HELLO, read(peer).type)
                caps.set(ReceiveCapabilities(true, null))
                send(peer, Type.SESSION_REQUEST, hdrSettings(), 77)
                assertEquals(Type.REJECT, read(peer).type)
            }
            await { !server.busyForUpdate }
            connect(server).use { peer ->
                hello(peer, helloPayload().put("hdrVideoVersion", 2))
                send(peer, Type.SESSION_REQUEST, settings(), 78)
                val accepted = read(peer)
                assertEquals(Type.SESSION_ACCEPT, accepted.type)
                assertFalse(accepted.json().has("videoColor"))
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 78)
                assertEquals(Type.SESSION_END, read(peer).type)
            }
        }
    }

    private fun hdrSettings() = settings().apply {
        getJSONObject("video").put("codec", "h265")
        put("videoColor", HdrVideoColor().json())
    }

    @Test fun hdrGenerationsReachReadinessWithoutChangingSdrControlOrRetirement() {
        val formats = ConcurrentLinkedQueue<org.screencopy.receiver.media.VideoFormat>()
        val closed = AtomicInteger()
        val firstRetired = java.util.concurrent.CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", receiveCapabilities = { ReceiveCapabilities(true, true) },
            v4RetiredForTests = { track, incarnation ->
                if (track == 1 && incarnation == 1) firstRetired.countDown()
            },
            videoFactory = { format, clock, failure, generation ->
                formats.add(format)
                val decoder = object : org.screencopy.receiver.media.VideoDecoder {
                    override val description = "HDR protocol fixture"
                    override val supportsRenderedStatistics = true
                    override fun dequeueInput() = -1
                    override fun input(index: Int): java.nio.ByteBuffer? = null
                    override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) = Unit
                    override fun dequeueOutput(): org.screencopy.receiver.media.VideoOutput? = null
                    override fun releaseOutput(index: Int, renderAtNs: Long?) = Unit
                    override fun close() { closed.incrementAndGet() }
                }
                org.screencopy.receiver.media.VideoPlayer(format, clock, failure, decoder, generation)
            }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("hdrVideoVersion", 1))
                assertEquals(Type.HELLO, read(peer).type)
                send(peer, Type.SESSION_REQUEST, hdrSettings(), 77)
                MediaSockets.attach(server, read(peer)).use { media ->
                    val config = JSONObject().put("codec", "h265").put("width", 3840).put("height", 2160)
                        .put("csd", JSONArray().put(java.util.Base64.getEncoder().encodeToString(HdrVideoTest.configuration())))
                        .put("videoColor", HdrVideoColor().json())
                    for (generation in 1L..2L) {
                        media.configure(Message.json(Type.STREAM_CONFIG, config, 77, 1, generation)) {
                            if (generation > 1) assertTrue(firstRetired.await(2, TimeUnit.SECONDS))
                        }
                        val ready = read(peer)
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(generation, ready.generation)
                        assertEquals(generation.toInt(), ready.json().integer("incarnation"))
                        assertTrue(ready.json().boolean("ok"))
                    }
                    assertEquals(2, formats.size)
                    formats.forEach { assertEquals(HdrVideoColor(), it.videoColor); assertFalse(it.toneMapToSdr) }
                    send(peer, Type.PING, JSONObject().put("nonce", 123), 77)
                    assertEquals(Type.PONG, read(peer).type)
                    send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                    assertEquals(Type.SESSION_END, read(peer).type)
                }
            }
            await { !server.busyForUpdate }
            assertEquals(2, closed.get())
        }
    }

    @Test fun mediaEofBeforeControlStopDoesNotMisreportAnOrderlySessionAsFailure() {
        val failures = ConcurrentLinkedQueue<org.screencopy.receiver.ui.FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                MediaSockets.attach(server, read(peer)).use { media ->
                    media.video.close()
                    Thread.sleep(100)
                    send(peer, Type.PING, JSONObject().put("nonce", 123), 77)
                    assertEquals(Type.PONG, read(peer).type)
                    Thread.sleep(200)
                    send(peer, Type.STOP, JSONObject().put("reason", "user"), 77)
                    assertEquals(Type.SESSION_END, read(peer).type)
                    assertEquals(-1, peer.inputStream.read())
                }
            }
            await { !server.busyForUpdate }
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test fun mediaEofRetiresOnlyItsIncarnationAndControlStillStopsCleanly() {
        val failures = ConcurrentLinkedQueue<org.screencopy.receiver.ui.FailureDiagnostic>()
        val retired = java.util.concurrent.CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add,
            onDiscoveryDiagnostic = {
                if (it.startsWith("event=V4_LANE_RETIRED track=1 incarnation=1 ")) retired.countDown()
            }).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                val accepted = read(peer)
                MediaSockets.attach(server, accepted).use { media ->
                    media.video.close()
                    assertTrue("Lane retirement must remain bounded", retired.await(2, TimeUnit.SECONDS))
                    send(peer, Type.PING, JSONObject().put("nonce", 123), 77)
                    assertEquals(Type.PONG, read(peer).type)
                    assertTrue(server.busyForUpdate)
                    MediaSockets.connect(server, 77, accepted.json().string("mediaToken"), "video", 2).use {
                        send(peer, Type.STOP, JSONObject().put("reason", "recovered lane"), 77)
                        assertEquals(Type.SESSION_END, read(peer).type)
                    }
                    assertEquals(-1, peer.inputStream.read())
                }
            }
            await { !server.busyForUpdate }
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test fun listeningIsIdleAndOutgoingReservationRejectsIncomingWithoutDecoderSetup() {
        val roles = dev.redrain.cast.RoleOwner()
        val validated = AtomicInteger()
        val released = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", validateRequest = { validated.incrementAndGet() },
            acquireSession = {
                roles.tryAcquire(dev.redrain.cast.RoleOwner.Role.RECEIVE)?.let { lease ->
                    AutoCloseable { roles.release(lease); released.incrementAndGet() }
                }
            }).use { server ->
            server.start()
            assertNull("A listening socket must not own a receiving session", roles.role())
            val sending = roles.acquire(dev.redrain.cast.RoleOwner.Role.SEND)
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                assertEquals("BUSY", read(peer).json().string("code"))
            }
            await { !server.busyForUpdate }
            assertEquals(0, validated.get())
            assertTrue(roles.owns(sending))
            roles.release(sending)
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 78)
                assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                assertEquals(dev.redrain.cast.RoleOwner.Role.RECEIVE, roles.role())
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 78)
                assertEquals(Type.SESSION_END, read(peer).type)
            }
            await { roles.role() == null && !server.busyForUpdate }
            assertEquals(1, released.get())
            assertEquals(1, validated.get())
            connect(server).use { peer -> hello(peer) }
        }
        assertEquals(1, released.get())
    }

    @Test fun failedReceiverPreflightReleasesTheRoleBeforeNextOutgoingAttempt() {
        val roles = dev.redrain.cast.RoleOwner()
        ReceiverServer.forProtocolTests("Receiver",
            validateRequest = { throw ProtocolException("UNSUPPORTED_CONFIG", "fixture unavailable") },
            acquireSession = {
                roles.tryAcquire(dev.redrain.cast.RoleOwner.Role.RECEIVE)?.let { lease ->
                    AutoCloseable { roles.release(lease) }
                }
            }).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                assertEquals(Type.REJECT, read(peer).type)
            }
            await { roles.role() == null && !server.busyForUpdate }
            val sending = roles.acquire(dev.redrain.cast.RoleOwner.Role.SEND)
            roles.release(sending)
        }
    }

    @Test fun resumedDynamicListenerAdvertisesTheSameApplicationIdentityAndActualNewPort() {
        val identity = "c".repeat(32)
        repeat(2) {
            ReceiverServer.forProtocolTests("Receiver", port = 0, instanceId = identity).use { server ->
                server.start()
                val advertisement = StrictJson.decode(server.advertisement())
                assertEquals(identity, advertisement.string("instanceId"))
                assertEquals(server.listeningPort, advertisement.integer("port"))
                assertTrue(server.listeningPort in 1..65535)
                connect(server).use { peer -> hello(peer) }
            }
        }
    }

    @Test fun nonzeroRotationBitsAreRejectedWithoutNegotiationBeforeTrackAdmission() {
        ReceiverServer.forProtocolTests("Receiver", videoFactory = { format, clock, failure, generation ->
            val decoder = object : org.screencopy.receiver.media.VideoDecoder {
                override val description = "Rotation protocol fixture"
                override val supportsRenderedStatistics = true
                override fun dequeueInput() = -1
                override fun input(index: Int): java.nio.ByteBuffer? = null
                override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) = Unit
                override fun dequeueOutput(): org.screencopy.receiver.media.VideoOutput? = null
                override fun releaseOutput(index: Int, renderAtNs: Long?) = Unit
                override fun close() = Unit
            }
            org.screencopy.receiver.media.VideoPlayer(format, clock, failure, decoder, generation)
        }).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                MediaSockets.attach(server, V4Fixtures.readControl(peer)).use { media ->
                    media.configure(Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "h264")
                        .put("width", 640).put("height", 360).put("csd", JSONArray().put("AAAAAWdkACg=")),
                        77, 1, 1))
                    assertEquals(Type.STREAM_READY, V4Fixtures.readControl(peer).type)
                    WireV4.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 77, 1, 1, 1_000_000, 3,
                        byteArrayOf(0, 0, 0, 1, 0x65)))
                    val error = V4Fixtures.readControl(peer)
                    assertEquals(Type.ERROR, error.type)
                    assertEquals("PROTOCOL", error.json().string("code"))
                    assertTrue(error.json().string("message").contains("Video rotation was not negotiated"))
                }
            }
        }
    }

    @Test fun rotationCapabilityIsOptInAndMalformedRequestsFailBeforeNegotiation() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            for (capability in listOf(false, true, "true", JSONObject.NULL)) {
                connect(server).use { peer ->
                    send(peer, Type.HELLO, helloPayload().put("videoRotation", capability))
                    val response = read(peer)
                    if (capability is Boolean) {
                        assertEquals(Type.HELLO, response.type)
                        assertEquals(capability, response.json().opt("videoRotation") == true)
                    } else {
                        assertEquals(Type.ERROR, response.type)
                        assertEquals("PROTOCOL", response.json().getString("code"))
                    }
                }
            }
        }
    }

    @Test fun externalTransportDescriptorsAreRejectedBeforeAcceptanceAndCannotFallBackToTcp() {
        val validated = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", validateRequest = { validated.incrementAndGet() }).use { server ->
            server.start()
            val descriptors = listOf(JSONObject().put("kind", "external"), JSONObject(), JSONObject.NULL, "external", false)
            descriptors.forEachIndexed { index, descriptor ->
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings().put("mediaTransport", descriptor), index + 1L)
                    val rejection = read(peer)
                    assertEquals(Type.REJECT, rejection.type)
                    assertEquals("UNSUPPORTED_CONFIG", rejection.json().string("code"))
                    assertEquals(-1, peer.inputStream.read())
                }
                await { !server.busyForUpdate }
            }
            assertEquals("An external transport must not reach codec validation or acceptance", 0, validated.get())
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 99)
                val accepted = read(peer)
                assertEquals(Type.SESSION_ACCEPT, accepted.type)
                assertFalse(accepted.json().has("mediaTransport"))
                assertEquals(1, validated.get())
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 99)
                assertEquals(Type.SESSION_END, read(peer).type)
            }
        }
    }

    @Test fun listenerScreenShowsActualBoundPortAndRenamedDiscoveryLabel() {
        val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
        val descriptions = ConcurrentLinkedQueue<String>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        val startupLogged = CountDownLatch(1)
        ReceiverServer.forProtocolTests(ReceiverServer.DEFAULT_NAME,
            onListener = { descriptions.add(it) }, onScreenEvent = { events.add(it) },
            onDiscoveryDiagnostic = {
                if (it.startsWith("event=RECEIVER_LISTENER_STARTED ")) {
                    diagnostics.add(it)
                    startupLogged.countDown()
                }
            }).use { server ->
            server.start()
            assertTrue(startupLogged.await(5, TimeUnit.SECONDS))
            val listener = events.filterIsInstance<ReceiverScreenEvent.Listener>().first()
            val expected = server.displayAddresses().map { receiverEndpoint(it, server.listeningPort) }
            assertEquals(expected, listener.addresses)
            assertEquals(expected.joinToString("\n") { it.substringBeforeLast(':') + " : " + it.substringAfterLast(':') },
                ReceiverScreen().reduce(listener).addressText)
            assertTrue(server.listeningPort in 1..65535)
            assertTrue(expected.all { descriptions.first().contains(it) })
            assertTrue(diagnostics.any {
                it.startsWith("event=RECEIVER_LISTENER_STARTED tcpPort=${server.listeningPort} ") &&
                    it.contains("bindAddress=") && it.contains("wildcard=true") &&
                    it.contains("localCandidates=") &&
                    it.contains("displayCandidates=${expected.joinToString(",")}")
            })
            assertEquals("RedrainCast", StrictJson.decode(server.advertisement()).string("name"))
        }
    }

    @Test fun actualCodeFreeHelloAndMultipleCastsUseIndependentPositiveSessionIds() {
        val available = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", { state, _ -> if (state == "Available") available.incrementAndGet() }).use { server ->
            server.start()
            val port = server.listeningPort
            for (session in 1L..2L) {
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings(), session)
                    val accept = read(peer)
                    assertEquals(Type.SESSION_ACCEPT, accept.type)
                    assertEquals(session, accept.session)
                    assertEquals(listOf(1), accept.json().array("tracks").let { array -> (0 until array.length()).map(array::getInt) })
                    send(peer, Type.STOP, JSONObject().put("reason", "user"), session)
                    val end = read(peer)
                    assertEquals(Type.SESSION_END, end.type)
                    assertEquals("user", end.json().string("reason"))
                    assertEquals(-1, peer.inputStream.read())
                }
                await { available.get() >= session.toInt() + 1 }
                assertEquals(port, server.listeningPort)
            }
        }
    }

    @Test fun sameEndpointCanReconnectAfterListenerRestartWithoutHumanIdentity() {
        val first = ReceiverServer.forProtocolTests("Receiver")
        val port = first.use { server ->
            server.start()
            connect(server).use { hello(it) }
            server.listeningPort
        }
        ReceiverServer.forProtocolTests("Renamed screen", port = port).use { server ->
            server.start()
            connect(server).use { peer ->
                val response = hello(peer)
                assertEquals("Renamed screen", response.json().string("name"))
                send(peer, Type.SESSION_REQUEST, settings(), 19)
                assertEquals(Type.SESSION_ACCEPT, read(peer).type)
            }
        }
    }

    @Test fun setupDisconnectAfterOrderlyThreeSocketStopDoesNotReportLostSender() {
        for (exchangeHello in listOf(false, true)) {
            val statuses = ConcurrentLinkedQueue<Pair<String, String>>()
            val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
            ReceiverServer.forProtocolTests("Receiver", { state, detail -> statuses.add(state to detail) },
                onScreenEvent = events::add).use { server ->
                server.start()
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings(), 77)
                    MediaSockets.attach(server, read(peer)).use {
                        send(peer, Type.STOP, JSONObject().put("reason", "user"), 77)
                        assertEquals(Type.SESSION_END, read(peer).type)
                        assertEquals(-1, peer.inputStream.read())
                    }
                }
                await { !server.busyForUpdate }
                connect(server).use { probe ->
                    if (exchangeHello) hello(probe)
                    probe.shutdownOutput()
                    assertEquals(Type.ERROR, read(probe).type)
                    assertEquals(-1, probe.inputStream.read())
                }
                assertFalse(statuses.toString(), statuses.any { it.first.startsWith("Session error:") })
                assertFalse(events.toString(), events.any { it is ReceiverScreenEvent.Problem })
                assertFalse(server.busyForUpdate)
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings(), 78)
                    assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                    send(peer, Type.STOP, JSONObject().put("reason", "done"), 78)
                    assertEquals(Type.SESSION_END, read(peer).type)
                }
            }
        }
    }

    @Test fun malformedUnownedHelloIsRejectedWithoutReplacingReceiverStatus() {
        val statuses = ConcurrentLinkedQueue<Pair<String, String>>()
        ReceiverServer.forProtocolTests("Receiver", { state, detail -> statuses.add(state to detail) }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, helloPayload().put("role", "invalid"))
                val error = read(peer)
                assertEquals(Type.ERROR, error.type)
                assertEquals("PROTOCOL", error.json().string("code"))
                assertEquals(-1, peer.inputStream.read())
            }
            assertFalse(statuses.toString(), statuses.any { it.first.startsWith("Session error:") })
            assertFalse(server.busyForUpdate)
        }
    }

    @Test fun obsoleteHumanCodeFieldsAreIgnoredRatherThanValidatedOrReflected() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            for (oldValue in listOf<Any>(123, true, "not-six-digits", JSONObject.NULL, JSONObject().put("arbitrary", 1))) {
                connect(server).use { peer ->
                    val response = hello(peer, helloPayload().put("code", oldValue).put("sessionCode", oldValue))
                    assertFalse(response.json().has("code"))
                    assertFalse(response.json().has("sessionCode"))
                }
            }
        }
    }

    @Test fun busyCannotReplaceActiveCastAndOwnerCanContinueWithoutAnyCode() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { owner ->
                hello(owner)
                send(owner, Type.SESSION_REQUEST, settings(), 77)
                assertEquals(Type.SESSION_ACCEPT, read(owner).type)
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings(), 78)
                    val busy = read(peer)
                    assertEquals(Type.REJECT, busy.type)
                    assertEquals(78L, busy.session)
                    assertEquals("BUSY", busy.json().string("code"))
                }
                send(owner, Type.PING, JSONObject().put("nonce", 42), 77)
                assertEquals(42, read(owner).json().integer("nonce"))
                assertEquals("busy", StrictJson.decode(server.advertisement()).string("state"))
                send(owner, Type.STOP, JSONObject().put("reason", "done"), 77)
                assertEquals(Type.SESSION_END, read(owner).type)
            }
        }
    }

    @Test fun simultaneousRequestsAcceptExactlyOneSender() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            val barrier = CyclicBarrier(2)
            val threads = Executors.newFixedThreadPool(2)
            val peers = listOf(connect(server), connect(server))
            try {
                val results = peers.mapIndexed { index, peer -> threads.submit<Message> {
                    hello(peer)
                    barrier.await(3, TimeUnit.SECONDS)
                    send(peer, Type.SESSION_REQUEST, settings(), index + 1L)
                    read(peer)
                } }.map { it.get(3, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it.type == Type.SESSION_ACCEPT })
                assertEquals(1, results.count { it.type == Type.REJECT && it.json().string("code") == "BUSY" })
            } finally {
                peers.forEach(Socket::close)
                threads.shutdownNow()
                assertTrue(threads.awaitTermination(3, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun protocolFixtureMaintenanceHasNoPhysicalLanTargetsByDefault() {
        val advertised = CountDownLatch(1)
        val result = AtomicReference<Pair<String, List<ReceiverDisplayAddress>>>()
        val address = InetAddress.getByName("10.23.45.67")
        ReceiverServer.forProtocolTests("Receiver",
            displayInterfacesForTests = { listOf(ReceiverDisplayInterface("fixture0", false, listOf(address))) },
            discoveryAdvertisedForTests = { line, sources ->
                result.set(line to sources)
                advertised.countDown()
            }).use { server ->
            server.start()
            assertTrue("advertisement did not run", advertised.await(5, TimeUnit.SECONDS))
            val (diagnostic, sources) = checkNotNull(result.get())
            assertTrue(diagnostic, diagnostic.contains("event=DISCOVERY_ADVERTISE sources=1 scheduled=0 "))
            assertTrue(diagnostic, diagnostic.contains("packets=0 "))
            assertEquals(listOf(ReceiverDisplayAddress(address, "fixture0", null)), sources)
        }
    }

    @Test fun multicastAdvertisementIncludesTheFullDisplayedAddressList() {
        ReceiverServer.forProtocolTests("Family screen").use { server ->
            server.start()
            val advertisement = StrictJson.decode(server.advertisement())
            assertEquals(setOf("protocol", "version", "name", "port", "state", "instanceId",
                "addresses", "receiveCapabilities"), advertisement.keys().asSequence().toSet())
            assertFalse(checkNotNull(ReceiveCapabilities.parse(advertisement.obj("receiveCapabilities"))).acceptsHdr)
            assertTrue(advertisement.getString("instanceId").matches(Regex("[0-9a-f]{32}")))
            assertEquals(advertisement.getString("instanceId"), StrictJson.decode(server.advertisement()).getString("instanceId"))
            assertEquals("screencopy", advertisement.string("protocol"))
            assertEquals(4, advertisement.integer("version"))
            assertEquals("Family screen", advertisement.string("name"))
            assertEquals(server.listeningPort, advertisement.integer("port"))
            assertEquals("available", advertisement.string("state"))
            val listed = advertisement.getJSONArray("addresses").let { values ->
                (0 until values.length()).map { values.getString(it) }
            }
            assertEquals(server.displayAddresses().map { it.substringBefore('%') }, listed)
            assertTrue(listed.all { '%' !in it && !it.startsWith("[") && !it.endsWith("]") })
            assertTrue(server.advertisement().size <= 1024)
        }
    }

    @Test fun tlsV1V2AndReservedAuthFailBeforeTheRestOfTheHeader() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            val prefixes = listOf(byteArrayOf(0x16, 0x03, 0x01, 0x00) to "PROTOCOL",
                hex("534350590001") to "VERSION", hex("534350590002") to "VERSION",
                hex("534350590003") to "VERSION", hex("5343505900040002") to "PROTOCOL")
            prefixes.forEach { (prefix, code) ->
                connect(server).use { peer ->
                    peer.outputStream.write(prefix)
                    peer.outputStream.flush()
                    val error = read(peer)
                    assertEquals(Type.ERROR, error.type)
                    assertEquals(code, error.json().string("code"))
                    assertEquals(-1, peer.inputStream.read())
                }
            }
        }
    }

    @Test fun helloStillValidatesRoleVersionAndNonemptyName() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            listOf(helloPayload().put("role", "receiver"), helloPayload().put("name", ""),
                helloPayload().put("name", 7), helloPayload().put("name", "x".repeat(81)),
                helloPayload().put("versions", JSONArray().put(2))).forEach { invalid ->
                connect(server).use { peer ->
                    send(peer, Type.HELLO, invalid)
                    assertEquals(Type.ERROR, read(peer).type)
                }
            }
        }
    }

    @Test fun internalSessionIdIsStillRequiredAndRequestCannotPrecedeHello() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 0)
                assertEquals("PROTOCOL", read(peer).json().string("code"))
            }
            connect(server).use { peer ->
                send(peer, Type.SESSION_REQUEST, settings(), 1)
                assertEquals("PROTOCOL", read(peer).json().string("code"))
            }
        }
    }

    @Test fun fragmentedHelloAndCoalescedRequestPingAndStopUseTheRealReader() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                val encoded = ByteArrayOutputStream().also { Wire.write(it, Message.json(Type.HELLO, helloPayload())) }.toByteArray()
                encoded.forEach { peer.outputStream.write(it.toInt() and 255) }
                peer.outputStream.flush()
                assertEquals(Type.HELLO, read(peer).type)
                val coalesced = ByteArrayOutputStream().also {
                    Wire.write(it, Message.json(Type.SESSION_REQUEST, settings(), 23))
                    Wire.write(it, Message.json(Type.PING, JSONObject().put("nonce", 7), 23))
                    Wire.write(it, Message.json(Type.STOP, JSONObject().put("reason", "coalesced"), 23))
                }.toByteArray()
                peer.outputStream.write(coalesced)
                peer.outputStream.flush()
                var response = read(peer)
                if (response.type == Type.SESSION_ACCEPT) response = read(peer)
                if (response.type == Type.PONG) {
                    assertEquals(7, response.json().getInt("nonce"))
                    response = read(peer)
                }
                assertEquals(Type.SESSION_END, response.type)
                assertEquals("coalesced", response.json().string("reason"))
            }
        }
    }

    @Test fun closeAbortsIdleSetupConnectionsAndAllowsImmediatePortRebind() {
        val server = ReceiverServer.forProtocolTests("Receiver")
        server.start()
        val port = server.listeningPort
        val peers = (1..16).map { connect(server) }
        try {
            server.close()
            peers.forEach { peer ->
                assertFalse(peer.isClosed)
                try {
                    assertEquals(-1, peer.inputStream.read())
                } catch (e: SocketException) {
                    // Closing a listener's accepted/backlogged peers may produce reset instead of FIN.
                    if (!e.message.equals("Connection reset", ignoreCase = true) &&
                        !e.message.equals("Connection reset by peer", ignoreCase = true)) throw e
                }
            }
            java.net.ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(port)) }
            ReceiverServer.forProtocolTests("Rebound receiver", port = port).use { rebound ->
                rebound.start()
                assertEquals(port, rebound.listeningPort)
                connect(rebound).use { peer ->
                    assertEquals("Rebound receiver", hello(peer).json().string("name"))
                }
            }
            assertThrows(IllegalStateException::class.java) { server.start() }
        } finally { peers.forEach(Socket::close); server.close() }
    }

    @Test fun unsupportedRequestedSettingsProduceExplicitTerminalRejection() {
        ReceiverServer.forProtocolTests("Receiver", validateRequest = { throw ProtocolException("UNSUPPORTED_CONFIG", "Selected codec unavailable") }).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 22)
                val rejection = read(peer)
                assertEquals(Type.REJECT, rejection.type)
                assertEquals("UNSUPPORTED_CONFIG", rejection.json().string("code"))
                assertEquals(22L, rejection.session)
            }
        }
    }

    @Test fun senderStopAndLostConnectionReturnReadyWithCurrentEndpointsAfterCleanup() {
        for (orderly in listOf(true, false)) {
            val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
            ReceiverServer.forProtocolTests("Receiver", onScreenEvent = events::add).use { server ->
                server.start()
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings(), 90)
                    assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                    assertTrue(events.contains(ReceiverScreenEvent.Connecting))
                    assertFalse(events.contains(ReceiverScreenEvent.FramePresented))
                    if (orderly) {
                        send(peer, Type.STOP, JSONObject().put("reason", "sender"), 90)
                        assertEquals(Type.SESSION_END, read(peer).type)
                        assertEquals(-1, peer.inputStream.read())
                    }
                }
                await { events.count { it == ReceiverScreenEvent.CleanupFinished } >= 2 }
                var state = ReceiverScreen()
                events.forEach { state = state.reduce(it) }
                assertEquals(server.displayAddresses().map { receiverEndpoint(it, server.listeningPort) }, state.addresses)
                assertEquals(if (state.addresses.isEmpty()) ScreenPhase.NOT_READY else ScreenPhase.READY, state.phase)
                assertTrue(state.showWaiting)
                if (!orderly) assertEquals("PROTOCOL", state.problem)
                connect(server).use { peer ->
                    hello(peer)
                    send(peer, Type.SESSION_REQUEST, settings(), 91)
                    assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                }
            }
        }
    }

    @Test fun availabilityCallbackCanArriveAfterNewSessionAdmission() {
        val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
        val beforeCleanup = AtomicReference<(() -> Unit)?>()
        ReceiverServer.forProtocolTests("Receiver", onStatus = { state, _ ->
            if (state == "Available") beforeCleanup.getAndSet(null)?.invoke()
        }, onScreenEvent = events::add).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                beforeCleanup.set {
                    assertFalse(server.busyForUpdate)
                    send(peer, Type.SESSION_REQUEST, settings(), 92)
                    assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                    assertTrue(server.busyForUpdate)
                }
                events.clear()
                server.javaClass.getDeclaredMethod("available").apply { isAccessible = true }.invoke(server)
                assertTrue(server.busyForUpdate)
                assertFalse(server.nativeAdmissionBlocked)
                val delivered = events.toList()
                assertEquals(listOf(ReceiverScreenEvent.Connecting, ReceiverScreenEvent.CleanupFinished), delivered)
            }
        }
    }

    @Test fun positiveInternalSessionAndReadinessChecksStillApplyToMedia() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 23)
                MediaSockets.attach(server, read(peer)).use { media ->
                Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 23, 1, 1, 1_000_000,
                    flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                assertEquals("PROTOCOL", read(peer).json().string("code"))
                }
            }
        }
    }

    @Test fun peerAudioFailureRetainsOriginAndReasonThroughRealReaderAndCleanup() {
        val events = ConcurrentLinkedQueue<ReceiverScreenEvent>()
        val diagnostics = ConcurrentLinkedQueue<org.screencopy.receiver.ui.FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", onScreenEvent = events::add, onFailure = diagnostics::add).use { server ->
            server.start()
            connect(server).use { peer ->
                hello(peer)
                send(peer, Type.SESSION_REQUEST, settings(), 77)
                assertEquals(Type.SESSION_ACCEPT, read(peer).type)
                send(peer, Type.ERROR, JSONObject().put("code", "AUDIO_FAILED")
                    .put("message", "peer-local detail must not be logged").put("fatal", true), 77)
                assertEquals(Type.ERROR, read(peer).type)
                assertEquals(-1, peer.inputStream.read())
            }
            await { events.count { it == ReceiverScreenEvent.CleanupFinished } >= 2 }
            assertEquals(1, diagnostics.size)
            val first = diagnostics.single()
            assertEquals(org.screencopy.receiver.ui.FailureOrigin.PEER, first.origin)
            assertEquals(org.screencopy.receiver.ui.FailureReason.PEER_REPORTED, first.reason)
            assertFalse(first.logMessage().contains("peer-local"))
            var state = ReceiverScreen()
            events.forEach { state = state.reduce(it) }
            assertEquals("AUDIO_FAILED", state.problem)
            assertEquals(org.screencopy.receiver.ui.FailureReason.PEER_REPORTED, state.failureReason)
            assertTrue(state.showWaiting)
        }
    }

    private fun connect(server: ReceiverServer): Socket = Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 3000 }
    private fun hello(peer: Socket, payload: JSONObject = helloPayload()): Message {
        send(peer, Type.HELLO, payload)
        val response = read(peer)
        assertEquals(Type.HELLO, response.type)
        assertEquals(0L, response.session)
        assertEquals(setOf("role", "versions", "name", "uncappedFps", "receiverOptions",
            "streamRecovery", "streamRecoveryVersion", "videoClockVersion", "audioRecoveryCommitRevision"),
            response.json().keys().asSequence().toSet())
        assertEquals("receiver", response.json().string("role"))
        assertEquals(4, response.json().array("versions").getInt(0))
        return response
    }
    private fun helloPayload() = V4Fixtures.hello("sender", "Phone")
    private fun send(peer: Socket, type: Type, json: JSONObject, session: Long = 0) = Wire.write(peer.outputStream, Message.json(type, json, session))
    private fun read(peer: Socket) = V4Fixtures.readControl(peer)
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun settings() = StrictJson.decode(
        """{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""".toByteArray()
    ).also {
        ReceiverOptionProtocol.apply(it, ReceiverOptions(videoQueueLimitMs = 250), videoEnabled = true, audioEnabled = false)
    }
    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < end) Thread.sleep(1)
        assertTrue("Receiver did not complete cleanup", condition())
    }
}
