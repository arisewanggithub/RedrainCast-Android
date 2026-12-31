package dev.screencopy.sender

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONArray
import dev.redrain.cast.diagnostics.DiagnosticKind
import dev.redrain.cast.diagnostics.DiagnosticPoint
import dev.redrain.cast.diagnostics.DiagnosticStage
import dev.redrain.cast.diagnostics.IncidentEvidence
import dev.redrain.cast.diagnostics.LiveAndroidNetwork
import dev.redrain.cast.diagnostics.LiveCastNetworkSelection
import dev.redrain.cast.diagnostics.LiveInterfaceAssignment
import dev.redrain.cast.diagnostics.LiveNetworkInspector
import dev.redrain.cast.diagnostics.LiveNetworkPolicy
import dev.redrain.cast.diagnostics.LivePlatformNetworkBinding
import dev.redrain.cast.diagnostics.LiveUnavailableReason
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.OptionalFeatureProtocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SenderSocketTest {
    private val mediaOwners = java.util.concurrent.ConcurrentHashMap<ReceiverLink, SenderV4Tracks>()

    @Test(timeout = 20_000) fun genericCompressedSelectionDoesNotRequirePreparedProducerCapability() {
        for (recovery in listOf(false, true)) {
            for (codec in listOf("opus", "aac")) ServerSocket(0).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { control ->
                        control.soTimeout = 3000
                        Wire.read(control.inputStream)
                        val response = hello().json().apply {
                            if (!recovery) {
                                put("streamRecovery", false)
                                remove("streamRecoveryVersion")
                                remove("videoClockVersion")
                            }
                        }
                        Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                        val request = Wire.read(control.inputStream)
                        assertEquals(Wire.SESSION_REQUEST, request.type)
                        val audio = request.json().getJSONObject("audio")
                        assertEquals(codec, audio.getString("codec"))
                        assertEquals("", audio.getString("encoder"))
                        assertEquals(if (codec == "opus") 256_000 else 320_000, audio.getInt("bitrate"))
                        assertEquals("playback", audio.getString("source"))
                        assertEquals("", audio.getString("codecOptions"))
                        assertFalse(audio.has("audioOrigin"))
                    }
                }
                val target = ReceiverTarget("127.0.0.1", server.localPort)
                legacyLink(target).use { link ->
                    link.connect()
                    assertEquals(recovery, link.streamRecovery)
                    val settings = Settings.from(Settings().apply { audioCodec = codec }.saved().apply {
                        getJSONObject("audio").put("bitrate", 128_000)
                    })
                    val request = settings.request()
                    link.selectSessionTelemetry(request)
                    link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                    assertEquals(codec, settings.audioCodec)
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    private fun legacyLink(target: ReceiverTarget, senderVideoEnabled: Boolean = true) =
        ReceiverLink(target, senderVideoEnabled, null, checkCastBeforeHelloWrite = {})

    private fun assertFirstAttemptAllocation(
        target: ReceiverTarget,
        candidates: List<ReceiverTarget>,
        budgetMs: Long,
        expected: (Long) -> Long
    ) {
        val socket = Mockito.mock(Socket::class.java)
        var allocated = 0
        var atConnect = 0L
        Mockito.doAnswer { invocation ->
            allocated = invocation.getArgument<Int>(1)
            atConnect = System.nanoTime()
            throw SessionCancelledException()
        }.`when`(socket).connect(Mockito.any(java.net.SocketAddress::class.java), Mockito.anyInt())
        legacyLink(target).use { link ->
            link.setConnectionCandidates(candidates)
            ReceiverLink::class.java.getDeclaredField("controlSocket").apply { isAccessible = true }
                .set(link, socket)
            val method = ReceiverLink::class.java.getDeclaredMethod("connectCandidates", java.lang.Long.TYPE)
                .apply { isAccessible = true }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
            val before = System.nanoTime()
            val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                method.invoke(link, deadline)
            }
            assertTrue(error.cause is SessionCancelledException)
            val earliestRemaining = ((deadline - before) / 1_000_000L).coerceAtLeast(1)
            val latestRemaining = ((deadline - atConnect) / 1_000_000L).coerceAtLeast(1)
            assertTrue("budget=$budgetMs allocated=$allocated expected=${expected(latestRemaining)}..${expected(earliestRemaining)}",
                allocated.toLong() in expected(latestRemaining)..expected(earliestRemaining))
        }
    }

    @Test fun singletonAutoReservesHelloWithinRemainingBudget() {
        val target = ReceiverTarget("127.0.0.1", 41001, selection = ReceiverSelection.Auto("receiver"))
        for (budget in listOf(10_000L, 8_000L, 4_000L)) {
            assertFirstAttemptAllocation(target, listOf(target), budget) { remaining ->
                remaining - minOf(2_000L, remaining / 4)
            }
        }
    }

    @Test fun singletonManualAndExplicitKeepFullAttemptBudget() {
        val endpoint = Mockito.mock(Discovery.Endpoint::class.java)
        val manual = ReceiverTarget("127.0.0.1", 41001)
        val explicit = manual.copy(selection = ReceiverSelection.Explicit("receiver", endpoint))
        for (target in listOf(manual, explicit)) {
            assertFirstAttemptAllocation(target, listOf(target), 10_000L) { it }
        }
    }

    @Test fun multipleCandidatesKeepExistingFirstAttemptAllocation() {
        val first = ReceiverTarget("127.0.0.1", 41001, selection = ReceiverSelection.Auto("receiver"))
        val second = ReceiverTarget("127.0.0.1", 41002)
        for (budget in listOf(10_000L, 4_000L)) {
            assertFirstAttemptAllocation(first, listOf(first, second), budget) { remaining ->
                minOf(2_500L, (remaining - minOf(2_000L, remaining / 4)).coerceAtLeast(1) / 2)
            }
        }
    }

    @Test(timeout = 15_000) fun incompatibleLiveNetworkUsesCandidateControlAndReportsUnavailable() {
        val candidateNetwork = Mockito.mock(Network::class.java)
        Mockito.`when`(candidateNetwork.networkHandle).thenReturn(1L)
        val selected = Mockito.mock(LiveCastNetworkSelection::class.java)
        val platform = Mockito.mock(LivePlatformNetworkBinding::class.java)
        val owner = Any()
        Mockito.`when`(selected.claim(owner)).thenReturn(true)
        Mockito.`when`(selected.owns(owner)).thenReturn(true)
        Mockito.`when`(selected.networkHandle).thenReturn(2L)
        Mockito.`when`(selected.platform).thenReturn(platform)
        Mockito.`when`(selected.assignment).thenReturn(LiveInterfaceAssignment("test", 1, 0x7f000001, 1))
        Mockito.`when`(selected.current(Mockito.anyLong())).thenReturn(true)
        val cache = LiveAndroidNetwork(Mockito.mock(LiveNetworkInspector::class.java), LiveNetworkPolicy { true })
        val unavailable = java.util.Collections.synchronizedList(mutableListOf<LiveUnavailableReason>())
        val manager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(manager.getNetworkCapabilities(candidateNetwork))
            .thenReturn(Mockito.mock(NetworkCapabilities::class.java))
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.supplyAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val hello = Wire.read(socket.inputStream).json()
                    Wire.write(socket.outputStream, this.hello())
                    hello
                }
            }
            val target = ReceiverTarget("127.0.0.1", server.localPort, network = candidateNetwork)
            lateinit var link: ReceiverLink
            val host = object : LiveCastSocketOwner {
                override fun construction() = LiveCastConstructionState(owner, 1, 1, 0, true,
                    Long.MAX_VALUE, probeOptIn = true, permitted = true)
                override fun current(connection: Socket) = LiveCastSocketState(connection, owner, 1, 1, 0,
                    true, link.liveNoHelloBytes, Long.MAX_VALUE, probeOptIn = true, permitted = true)
            }
            val gate = checkNotNull(createLiveCastUdpGate(target, owner, true, host, cache, selected,
                unavailable = { unavailable.add(it) }))
            link = ReceiverLink(target, true, gate, checkCastBeforeHelloWrite = {})
            link.use {
                ReceiverLink::class.java.getDeclaredField("networkManager").apply { isAccessible = true }
                    .set(it, manager)
                val fence = ReceiverLink::class.java.getDeclaredField("candidateAttemptFence")
                    .apply { isAccessible = true }.get(it) as CandidateAttemptFence
                fence.networkAvailable(candidateNetwork)
                it.connect()
                assertEquals(target, it.connectedTarget)
            }
            val sent = peer.get(3, TimeUnit.SECONDS)
            assertFalse(sent.has("liveSummary"))
            assertEquals(2, sent.getJSONObject("diagProxy").getInt("version"))
            Mockito.verify(candidateNetwork).bindSocket(Mockito.any(Socket::class.java))
            Mockito.verifyNoInteractions(platform)
            assertEquals(listOf(LiveUnavailableReason.TCP_NETWORK_ASSOCIATION_UNPROVEN), unavailable)
        }
        cache.close()
    }

    @Test(timeout = 15_000) fun automaticConnectionFallsBackBeforeSendingExactlyOneHello() {
        val unavailablePort = ServerSocket(0).use { it.localPort }
        ServerSocket(0).use { receiver ->
            val peer = CompletableFuture.runAsync {
                controlHello(receiver).use { control -> assertEquals(-1, control.inputStream.read()) }
            }
            val first = ReceiverTarget("127.0.0.1", unavailablePort)
            val second = ReceiverTarget("127.0.0.1", receiver.localPort)
            legacyLink(first).use { link ->
                link.setConnectionCandidates(listOf(first, second))
                link.connect()
                assertEquals(second, link.connectedTarget)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 15_000) fun managedFirstAttemptCanFallBackToOrdinaryControl() {
        val unavailablePort = ServerSocket(0).use { it.localPort }
        ServerSocket(0).use { receiver ->
            val peer = CompletableFuture.runAsync {
                controlHello(receiver).use { control -> assertEquals(-1, control.inputStream.read()) }
            }
            val first = ReceiverTarget("127.0.0.1", unavailablePort)
            val second = ReceiverTarget("127.0.0.1", receiver.localPort)
            val managed = Socket().apply { bind(java.net.InetSocketAddress("127.0.0.1", 0)) }
            var prepared: Socket? = null
            val gate = object : LiveCastHelloGate {
                override fun createControlConnection(deadlineNs: Long, candidate: ReceiverTarget) = managed
                override fun prepareHello(connection: Socket) { prepared = connection }
                override fun admitHello(connection: Socket) = dev.redrain.cast.diagnostics.LiveHelloAdmission.Ordinary
                override fun retireConnection(connection: Socket) {}
            }
            ReceiverLink(first, true, gate, checkCastBeforeHelloWrite = {}).use { link ->
                link.setConnectionCandidates(listOf(first, second))
                link.connect()
                assertEquals(second, link.connectedTarget)
                assertTrue(managed.isClosed)
                assertNotSame(managed, prepared)
                assertSame(link.liveControlSocket, prepared)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun protocolRejectionAfterTcpSuccessDoesNotTryAnotherCandidate() {
        ServerSocket(0).use { first ->
            ServerSocket(0).use { second ->
                second.soTimeout = 400
                val peer = CompletableFuture.runAsync {
                    first.accept().use { control ->
                        assertEquals(Wire.HELLO, Wire.read(control.inputStream).type)
                        Wire.write(control.outputStream, Wire.control(Wire.REJECT, 0,
                            Wire.obj("code" to "VERSION", "message" to "unsupported")))
                    }
                }
                val initial = ReceiverTarget("127.0.0.1", first.localPort)
                val fallback = ReceiverTarget("127.0.0.1", second.localPort)
                legacyLink(initial).use { link ->
                    link.setConnectionCandidates(listOf(initial, fallback))
                    assertTrue(assertThrows(IOException::class.java) { link.connect() }.message.orEmpty()
                        .contains("VERSION"))
                }
                peer.get(3, TimeUnit.SECONDS)
                assertThrows(SocketTimeoutException::class.java) { second.accept() }
            }
        }
    }

    @Test(timeout = 20000) fun optionalFeaturesSelectOnlyTheAcceptedCurrentSessionSubsetAndClearOnClose() {
        val names = OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS.toList()
        for ((helloRevision, acceptRevision) in listOf(null to null, 1 to 1, 2 to 1, 1 to 2, 1 to null, null to 1)) {
            ServerSocket(0).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { control ->
                        control.soTimeout = 3000
                        val offer = Wire.read(control.inputStream).json()
                        assertEquals(OptionalFeatureProtocol.DIAGNOSTIC_FEATURES,
                            OptionalFeatureProtocol.supported(offer))
                        val response = hello().json()
                        if (helloRevision != null) response.put("optionalFeatures",
                            org.json.JSONObject().put("version", helloRevision)
                                .put("supported", JSONArray().put(names[0]).put("future.feature.v1")))
                        Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                        val request = Wire.read(control.inputStream)
                        assertEquals(Wire.SESSION_REQUEST, request.type)
                        assertFalse(request.json().has("optionalFeatures"))
                        val acceptance = accepted(false).json()
                        if (acceptRevision != null) acceptance.put("optionalFeatures",
                            org.json.JSONObject().put("version", acceptRevision)
                                .put("supported", JSONArray().put(names[0]).put(names[1]).put("future.feature.v1")))
                        Wire.write(control.outputStream, Wire.control(Wire.SESSION_ACCEPT, session, acceptance))
                        assertEquals(-1, control.inputStream.read())
                    }
                }
                legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    link.connect()
                    val negotiated = if (helloRevision == 1) setOf(names[0]) else emptySet()
                    assertEquals(negotiated, link.negotiatedOptionalFeatures)
                    assertTrue(link.sessionOptionalFeatures.isEmpty())
                    val settings = Settings().apply { audio = false }
                    val request = settings.request()
                    link.selectReceiverOptions(request, settings, playbackStats = false)
                    link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                    link.prepareV4Media(session, link.receive(), settings, MediaBudget(false),
                        requestKeyFrame = {}).use {
                        val selected = if (acceptRevision == 1) negotiated else emptySet()
                        assertEquals(selected, link.sessionOptionalFeatures)
                        link.close()
                        assertTrue(link.negotiatedOptionalFeatures.isEmpty())
                        assertTrue(link.sessionOptionalFeatures.isEmpty())
                    }
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test(timeout = 15000) fun malformedFutureOptionalFeatureHelloFailsBeforeCasting() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    Wire.read(control.inputStream)
                    val response = hello().json().put("optionalFeatures", org.json.JSONObject()
                        .put("version", 2).put("supported", JSONArray().put("same").put("same")))
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                    assertEquals(-1, control.inputStream.read())
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                val error = assertThrows(IOException::class.java) { link.connect() }
                assertTrue(checkNotNull(error.message).startsWith("PROTOCOL:"))
                assertTrue(link.negotiatedOptionalFeatures.isEmpty())
                assertTrue(link.sessionOptionalFeatures.isEmpty())
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 15000) fun malformedFutureOptionalFeatureAcceptanceFailsBeforeMediaAttachment() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    Wire.read(control.inputStream)
                    val response = OptionalFeatureProtocol.apply(hello().json(),
                        OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS)
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                    assertEquals(Wire.SESSION_REQUEST, Wire.read(control.inputStream).type)
                    val acceptance = accepted(false).json().put("optionalFeatures", org.json.JSONObject()
                        .put("version", 2).put("supported", JSONArray().put("same").put("same")))
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_ACCEPT, session, acceptance))
                    assertEquals(-1, control.inputStream.read())
                    server.soTimeout = 100
                    assertThrows(SocketTimeoutException::class.java) { server.accept() }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                val settings = Settings().apply { audio = false }
                val request = settings.request()
                link.selectReceiverOptions(request, settings, playbackStats = false)
                link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                val error = assertThrows(IOException::class.java) {
                    link.prepareV4Media(session, link.receive(), settings, MediaBudget(false),
                        requestKeyFrame = {})
                }
                assertTrue(checkNotNull(error.message).startsWith("PROTOCOL:"))
                assertTrue(link.sessionOptionalFeatures.isEmpty())
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun closeBetweenDeadlineCheckAndSchedulingIsCancellation() {
        lateinit var link: ReceiverLink
        val timer = object : ScheduledThreadPoolExecutor(1) {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
                link.close()
                return super.schedule(command, delay, unit)
            }
        }
        link = ReceiverLink(
            target = ReceiverTarget("127.0.0.1", 1),
            senderVideoEnabled = true,
            offeredHelloGate = null,
            checkCastBeforeHelloWrite = {},
            timer = timer
        )
        try {
            assertThrows(SessionCancelledException::class.java) { link.connect() }
        } finally {
            link.close()
        }
    }

    @Test fun independentVideoClockRejectsUnnegotiatedDualTrackAndLeavesSingleTracksAlone() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    assertEquals(1, Wire.read(socket.inputStream).json().getInt("videoClockVersion"))
                    Wire.write(socket.outputStream, Wire.control(Wire.HELLO, 0,
                        hello().json().apply { remove("videoClockVersion") }))
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                val settings = Settings()
                val error = assertThrows(IOException::class.java) { link.requireVideoClock(settings) }
                assertTrue(checkNotNull(error.message).contains("UNSUPPORTED_CONFIG"))
                settings.audio = false
                link.requireVideoClock(settings)
                settings.audio = true
                settings.video = false
                link.requireVideoClock(settings)
                settings.video = true
                assertThrows(IOException::class.java) { link.requireVideoClock(settings) }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun videoClockAcknowledgementWithoutRecoveryIsRejected() {
        for (value in listOf(1, "1", 0)) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    Wire.read(socket.inputStream)
                    Wire.write(socket.outputStream, Wire.control(Wire.HELLO, 0,
                        hello().json().apply { remove("streamRecovery"); remove("streamRecoveryVersion") }
                            .put("videoClockVersion", value)))
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                assertTrue(assertThrows(IOException::class.java) { link.connect() }.message!!.contains("PROTOCOL"))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun explicitWorkSelectionRejectsOldReceiverBeforeSessionRequestWhileLegacyStillConnects() {
        for (work in listOf(false, true)) ServerSocket(0).use { server ->
            val flags = if (work) setOf("audio.timing", "audio.timing.work") else setOf("audio.timing")
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    val offered = Wire.read(control.inputStream).json().getJSONObject("diagProxy")
                        .getJSONObject("offer").getJSONArray("receiverFlags")
                    assertEquals(flags, (0 until offered.length()).map { offered.getString(it) }.toSet())
                    val oldCapability = org.json.JSONObject().put("version", 2)
                        .put("receiverFlags", JSONArray().put("session").put("audio.timing"))
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
                        hello().json().put("diagProxy", oldCapability)))
                    assertEquals(-1, control.inputStream.read())
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                val claim = dev.redrain.cast.diagnostics.DiagnosticArmRegistry.Claim(
                    "pair", 9, 71, "sender-capture", flags, 100, Long.MAX_VALUE)
                if (!work) link.connectArmed(3000, claim) { 1378 }
                else assertTrue(assertThrows(IOException::class.java) {
                    link.connectArmed(3000, claim) { 1378 }
                }.message!!.contains("UNSUPPORTED_CONFIG"))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun armedHelloSendsRemainingLeaseAndRequiresReceiverCapability() {
        for (supported in listOf(false, true)) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    val offer = Wire.read(control.inputStream).json().getJSONObject("diagProxy")
                        .getJSONObject("offer")
                    assertEquals("71", offer.getString("session"))
                    assertEquals("pair", offer.getString("pairId"))
                    assertEquals("9", offer.getString("armGeneration"))
                    assertEquals(1378, offer.getInt("durationMs"))
                    assertEquals("[\"session\"]", offer.getJSONArray("receiverFlags").toString())
                    val response = hello().json()
                    if (supported) response.put("diagProxy",
                        org.screencopy.receiver.protocol.DiagnosticProxyNegotiation.receiverCapability())
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                val claim = dev.redrain.cast.diagnostics.DiagnosticArmRegistry.Claim(
                    "pair", 9, 71, "sender-capture", setOf("session"), 100, Long.MAX_VALUE)
                if (supported) link.connectArmed(3000, claim) { 1378 }
                else assertTrue(assertThrows(IOException::class.java) {
                    link.connectArmed(3000, claim) { 1378 }
                }.message!!.contains("UNSUPPORTED_CONFIG"))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun armedRequestAndAcceptancePreservePairIdentity() {
        legacyLink(ReceiverTarget("127.0.0.1", 1)).use { link ->
            val claim = dev.redrain.cast.diagnostics.DiagnosticArmRegistry.Claim(
                "pair", 9, 71, "sender-capture", setOf("session"), 100, Long.MAX_VALUE)
            val request = org.json.JSONObject()
            link.selectDiagnosticProxy(request, claim)
            val selected = request.getJSONObject("diagProxy")
            assertEquals(3, selected.length())
            assertEquals(2, selected.getInt("version"))
            assertEquals("pair", selected.getString("pairId"))
            assertEquals("9", selected.getString("armGeneration"))
            val proxy = org.json.JSONObject().put("version", 2).put("pairId", "pair")
                .put("armGeneration", "9").put("laneToken", "a".repeat(64))
                .put("captureId", "receiver-capture").put("clockId", "receiver-clock")
            val acceptance = org.json.JSONObject().put("diagProxy", proxy)
            assertEquals("receiver-capture", link.acceptedDiagnosticProxy(acceptance, claim).captureId)
            proxy.put("armGeneration", "10")
            assertThrows(IOException::class.java) { link.acceptedDiagnosticProxy(acceptance, claim) }
        }
    }

    @Test fun localCancellationClosesControlAndBothOwnedMediaSocketsExactlyOnce() {
        val link = legacyLink(ReceiverTarget("127.0.0.1", 1))
        val sockets = ReceiverLink::class.java.getDeclaredField("sockets").apply { isAccessible = true }
            .get(link) as Array<*>
        val closed = mutableListOf<Int>()
        val control = object : Socket() {
            override fun close() { closed.add(0) }
        }
        ReceiverLink::class.java.getDeclaredField("controlSocket").apply { isAccessible = true }.set(link, control)
        for (lane in 1..2) java.lang.reflect.Array.set(sockets, lane, object : Socket() {
            override fun close() { closed.add(lane) }
        })
        link.close()
        link.close()
        assertEquals(listOf(0, 1, 2), closed)
    }

    private val session = 71L
    private val token = "aB".repeat(32)
    private fun hello(rotation: Boolean? = true, uncapped: Boolean? = null) = Wire.control(Wire.HELLO, 0,
        Wire.obj("role" to "receiver", "versions" to JSONArray().put(4), "name" to "Fixture",
            "streamRecovery" to true, "streamRecoveryVersion" to 2, "videoClockVersion" to 1,
            "audioRecoveryCommitRevision" to org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION,
            "receiverOptions" to org.screencopy.receiver.protocol.ReceiverOptionProtocol.IMPLEMENTED.wireValue()).apply {
            if (rotation != null) put("videoRotation", rotation)
            if (uncapped != null) put("uncappedFps", uncapped)
        })
    private fun accepted(audio: Boolean, value: String = token) = Wire.control(Wire.SESSION_ACCEPT, session,
        Wire.obj("tracks" to JSONArray().put(1).apply { if (audio) put(2) }, "mediaToken" to value,
            "receiverOptions" to org.screencopy.receiver.protocol.ReceiverOptionProtocol.apply(
                org.json.JSONObject(), org.screencopy.receiver.protocol.ReceiverOptions(
                    videoQueueLimitMs = 2000, audioQueueLimitMs = 2000.takeIf { audio }),
                videoEnabled = true, audioEnabled = audio).getJSONObject("receiverOptions")))
    private fun ready(track: Int) = Wire.Message(Wire.STREAM_READY, 0, session, track, 1, -1,
        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray())
    private fun frame(track: Int) = Wire.Message(if (track == 1) Wire.VIDEO_FRAME else Wire.AUDIO_PACKET,
        if (track == 1) 1 else 0, session, track, 1, 123,
        if (track == 1) byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte()) else byteArrayOf(1, 2, 3, 4))

    private fun controlHello(server: ServerSocket, recovery: Boolean = false): Socket {
        val control = server.accept().apply { soTimeout = 3000 }
        val request = Wire.read(control.inputStream)
        assertEquals(Wire.HELLO, request.type)
        assertEquals(0L, request.session)
        assertEquals("sender", request.json().getString("role"))
        assertEquals("RedrainCast", request.json().getString("name"))
        assertEquals("[4]", request.json().getJSONArray("versions").toString())
        assertTrue(request.json().getBoolean("videoRotation"))
        val proxy = request.json().getJSONObject("diagProxy")
        assertEquals(2, proxy.getInt("version"))
        assertFalse(proxy.has("offer"))
        assertFalse(request.json().has("diagnostics"))
        val response = hello().json()
        if (recovery) {
            response.put("streamRecovery", true).put("streamRecoveryVersion",
                org.screencopy.receiver.protocol.StreamRecoveryProtocol.VERSION)
            org.screencopy.receiver.protocol.VideoClockProtocol.offer(response)
        }
        Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
        return control
    }

    private fun mediaHello(server: ServerSocket, channel: String): Socket {
        val media = server.accept().apply { soTimeout = 3000 }
        val request = Wire.read(media.inputStream)
        assertEquals(Wire.HELLO, request.type)
        assertEquals(session, request.session)
        assertEquals("media", request.json().getString("role"))
        assertEquals(channel, request.json().getString("channel"))
        assertEquals(token, request.json().getString("token"))
        assertEquals(1, request.json().getInt("incarnation"))
        Wire.write(media.outputStream, Wire.control(Wire.HELLO, session,
            Wire.obj("channel" to channel, "incarnation" to 1)))
        return media
    }

    private fun negotiate(link: ReceiverLink, audio: Boolean) {
        link.connect()
        link.requireVideoRotation()
        val settings = Settings().apply { this.audio = audio }
        val request = settings.request()
        link.selectReceiverOptions(request, settings, playbackStats = false)
        link.selectVideoClock(request, settings)
        link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
        attachMedia(link, link.receive(), audio)
    }

    private fun lane(link: ReceiverLink, track: Int): SenderV4Lane {
        val owner = checkNotNull(mediaOwners[link])
        val states = SenderV4Tracks::class.java.getDeclaredField("tracks").apply { isAccessible = true }
            .get(owner) as Map<*, *>
        val state = checkNotNull(states[track])
        return state.javaClass.getDeclaredField("transport").apply { isAccessible = true }
            .get(state) as SenderV4Lane
    }

    private fun attachMedia(link: ReceiverLink, acceptance: Wire.Message, audio: Boolean,
                            validated: () -> Unit = {}) {
        val settings = Settings().apply { this.audio = audio }
        val owner = link.prepareV4Media(session, acceptance, settings, MediaBudget(audio),
            requestKeyFrame = {})
        mediaOwners[link] = owner
        try {
            validated()
            for (track in 1..if (audio) 2 else 1) lane(link, track).attach()
        } catch (error: Exception) {
            link.close()
            throw error
        }
    }

    private fun sendMedia(link: ReceiverLink, message: Wire.Message) {
        val lane = lane(link, message.track)
        if (message.type == Wire.STREAM_CONFIG) lane.configure(message.generation, message.json())
        else lane.send(checkNotNull(lane.activeIncarnation), message)
    }

    private fun acceptReady(link: ReceiverLink, message: Wire.Message) {
        assertEquals(Wire.STREAM_READY, message.type)
        assertTrue(lane(link, message.track).ready(message))
    }

    @Test fun uncappedFpsNeedsExplicitReceiverSupportButLegacyPeersStillPermitCaps() {
        for (supported in listOf(null, false, true)) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    val offered = Wire.read(control.inputStream).json()
                    assertTrue(offered.getBoolean("uncappedFps"))
                    assertEquals(2, offered.getJSONObject("sessionTelemetry").getInt("version"))
                    Wire.write(control.outputStream, hello(uncapped = supported))
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                assertFalse(link.sessionTelemetry)
                assertEquals(supported == true, link.uncappedFps)
                link.requireFpsSupport(60)
                if (supported == true) link.requireFpsSupport(0)
                else {
                    val error = assertThrows(IOException::class.java) { link.requireFpsSupport(0) }
                    assertTrue(error.message!!.contains("UNSUPPORTED_CONFIG"))
                    assertTrue(error.message!!.contains("select an explicit Maximum capture FPS"))
                }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun audioOnlyAcknowledgementMustBeOfferedAndMatchExactVersion() {
        data class Case(val videoEnabled: Boolean, val acknowledgement: Any?, val expectedError: String?)
        val cases = listOf(
            Case(false, 1, null),
            Case(false, null, "UNSUPPORTED_CONFIG"),
            Case(false, 2, "UNSUPPORTED_CONFIG"),
            Case(false, "1", "PROTOCOL"),
            Case(true, 1, "PROTOCOL")
        )
        for ((videoEnabled, acknowledgement, expectedError) in cases) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    val offer = Wire.read(control.inputStream).json()
                    assertEquals(!videoEnabled, offer.has("audioOnlyVersion"))
                    if (!videoEnabled) assertEquals(1, offer.getInt("audioOnlyVersion"))
                    val response = hello().json()
                    if (acknowledgement != null) response.put("audioOnlyVersion", acknowledgement)
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                    assertEquals(-1, control.inputStream.read())
                }
            }
            val link = legacyLink(ReceiverTarget("127.0.0.1", server.localPort),
                senderVideoEnabled = videoEnabled)
            try {
                if (expectedError == null) link.connect()
                else {
                    val error = assertThrows(IOException::class.java) { link.connect() }
                    assertTrue(error.toString(), error.toString().contains(expectedError))
                }
            } finally { link.close() }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun sessionTelemetryHelloRequestAndAcceptSelectOnlyExactCapability() {
        val capability = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability()
        for (offered in listOf<org.json.JSONObject?>(capability, null,
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("version", 1),
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("intervalMs", 2000),
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("maxBatchBytes", 8191))) {
            ServerSocket(0).use { server ->
                val selected = offered === capability
                val peer = CompletableFuture.runAsync {
                    server.accept().use { control ->
                        control.soTimeout = 3000
                        val helloRequest = Wire.read(control.inputStream).json()
                        val advertised = helloRequest.getJSONObject("sessionTelemetry")
                        assertEquals(2, advertised.getInt("version"))
                        assertEquals(1000, advertised.getInt("intervalMs"))
                        assertEquals(8192, advertised.getInt("maxBatchBytes"))
                        val response = hello().json()
                        if (offered != null) response.put("sessionTelemetry", offered)
                        Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, response))
                        val request = Wire.read(control.inputStream).json()
                        assertEquals(selected, request.has("sessionTelemetry"))
                        val acceptance = accepted(false).json()
                        if (selected) acceptance.put("sessionTelemetry", capability)
                        Wire.write(control.outputStream, Wire.control(Wire.SESSION_ACCEPT, session, acceptance))
                    }
                }
                legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    link.connect()
                    assertEquals(selected, link.sessionTelemetry)
                    val settings = Settings().apply { audio = false }
                    val request = settings.request()
                    link.selectSessionTelemetry(request)
                    link.selectReceiverOptions(request, settings, playbackStats = false)
                    link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                    assertEquals(selected, link.acceptedSessionTelemetry(link.receive().json()))
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun futureTelemetryHelloStillAttachesAndRoutesSessionWithoutTelemetry() {
        for (version in listOf(1, 3)) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    assertEquals(Wire.HELLO, Wire.read(control.inputStream).type)
                    val future = org.json.JSONObject().put("version", version)
                        .put("batching", org.json.JSONObject().put("mode", "new"))
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
                        hello().json().put("sessionTelemetry", future)))
                    val request = Wire.read(control.inputStream)
                    assertEquals(Wire.SESSION_REQUEST, request.type)
                    assertEquals(session, request.session)
                    assertFalse(request.json().has("sessionTelemetry"))
                    Wire.write(control.outputStream, accepted(false))
                    mediaHello(server, "video").use { video ->
                            val config = Wire.read(video.inputStream)
                            assertEquals(Wire.STREAM_CONFIG, config.type)
                            assertEquals(session, config.session)
                            assertEquals(1, config.track)
                            assertEquals(1, config.json().getInt("incarnation"))
                            server.soTimeout = 100
                            assertThrows(SocketTimeoutException::class.java) { server.accept() }
                            Wire.write(control.outputStream, ready(1))
                            assertEquals(Wire.VIDEO_FRAME, Wire.read(video.inputStream).type)
                            val ping = Wire.read(control.inputStream)
                            assertEquals(Wire.PING, ping.type)
                            assertEquals(session, ping.session)
                            Wire.write(control.outputStream, Wire.control(Wire.PONG, session, Wire.obj("nonce" to 4)))
                            assertEquals(Wire.STOP, Wire.read(control.inputStream).type)
                            Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, session, Wire.obj("reason" to "user")))
                    }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                assertFalse(link.sessionTelemetry)
                val settings = Settings().apply { audio = false }
                val request = settings.request()
                link.selectSessionTelemetry(request)
                link.selectReceiverOptions(request, settings, playbackStats = false)
                assertFalse(request.has("sessionTelemetry"))
                link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                val acceptance = link.receive()
                assertFalse(link.acceptedSessionTelemetry(acceptance.json()))
                attachMedia(link, acceptance, false)
                sendMedia(link, Wire.config(session, 1, 1, Wire.obj("codec" to "h264")))
                acceptReady(link, link.receive())
                sendMedia(link, frame(1))
                link.send(Wire.control(Wire.PING, session, Wire.obj("nonce" to 4)))
                val pong = link.receive()
                assertEquals(Wire.PONG, pong.type)
                assertEquals(session, pong.session)
                link.send(Wire.control(Wire.STOP, session, Wire.obj("reason" to "user")))
                assertEquals(Wire.SESSION_END, link.receive().type)
            }
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun sessionTelemetryRejectsMalformedHelloAndUnsolicitedOrMalformedAcceptance() {
        for (invalid in listOf<Any>("yes", org.json.JSONObject.NULL,
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("intervalMs", "1000"),
            dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability().put("extra", 1))) {
            ServerSocket(0).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { control ->
                        Wire.read(control.inputStream)
                        Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
                            hello().json().put("sessionTelemetry", invalid)))
                    }
                }
                legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    assertThrows(IOException::class.java) { link.connect() }
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync { controlHello(server).use { } }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                assertThrows(IOException::class.java) {
                    link.acceptedSessionTelemetry(org.json.JSONObject().put("sessionTelemetry",
                        dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability()))
                }
                assertThrows(IOException::class.java) {
                    link.acceptedSessionTelemetry(org.json.JSONObject().put("sessionTelemetry", "invalid"))
                }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun uncappedCapabilityRejectsNonBooleanAcknowledgements() {
        for (invalid in listOf("true", 1, org.json.JSONObject.NULL)) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 3000
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0, hello().json().put("uncappedFps", invalid)))
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                val error = assertThrows(IOException::class.java) { link.connect() }
                assertTrue(error.message!!.contains("uncappedFps must be boolean"))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun attachesOnlySelectedV4LanesAndReadiesEachTrackIndependentlyOfItsSibling() {
        for (audio in listOf(false, true)) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                controlHello(server, recovery = audio).use { control ->
                    val request = Wire.read(control.inputStream)
                    assertEquals(Wire.SESSION_REQUEST, request.type)
                    assertEquals(audio, request.json().getJSONObject("audio").getBoolean("enabled"))
                    Wire.write(control.outputStream, accepted(audio))
                    mediaHello(server, "video").use { video ->
                        val sound = if (audio) mediaHello(server, "audio") else null
                        try {
                            val videoConfig = Wire.read(video.inputStream)
                            assertEquals(Wire.STREAM_CONFIG, videoConfig.type)
                            assertEquals(1, videoConfig.track)
                            if (audio) {
                                val audioConfig = Wire.read(checkNotNull(sound).inputStream)
                                assertEquals(Wire.STREAM_CONFIG, audioConfig.type)
                                assertEquals(2, audioConfig.track)
                            } else {
                                server.soTimeout = 150
                                assertThrows(SocketTimeoutException::class.java) { server.accept() }
                            }
                            Wire.write(control.outputStream, ready(1))
                            if (audio) Wire.write(control.outputStream, ready(2))
                            assertEquals(Wire.VIDEO_FRAME, Wire.read(video.inputStream).type)
                            if (audio) assertEquals(Wire.AUDIO_PACKET, Wire.read(checkNotNull(sound).inputStream).type)
                            assertEquals(Wire.PING, Wire.read(control.inputStream).type)
                            Wire.write(control.outputStream, Wire.control(Wire.PONG, session, Wire.obj("nonce" to 4)))
                            assertEquals(Wire.STOP, Wire.read(control.inputStream).type)
                            Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, session, Wire.obj("reason" to "user")))
                        } finally { sound?.close() }
                    }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                negotiate(link, audio)
                for (track in 1..if (audio) 2 else 1) {
                    sendMedia(link, Wire.config(session, track, 1,
                        Wire.obj("codec" to if (track == 1) "h264" else "raw")))
                    assertTrue(assertThrows(IOException::class.java) {
                        sendMedia(link, frame(track))
                    }.message.orEmpty().contains("READY"))
                }
                val first = link.receive()
                assertEquals(1, first.track)
                acceptReady(link, first)
                sendMedia(link, frame(1))
                if (audio) {
                    assertTrue(assertThrows(IOException::class.java) {
                        sendMedia(link, frame(2))
                    }.message.orEmpty().contains("READY"))
                    val second = link.receive()
                    assertEquals(2, second.track)
                    acceptReady(link, second)
                    sendMedia(link, frame(2))
                }
                link.send(Wire.control(Wire.PING, session, Wire.obj("nonce" to 4)))
                assertEquals(Wire.PONG, link.receive().type)
                link.send(Wire.control(Wire.STOP, session, Wire.obj("reason" to "user")))
                assertEquals(Wire.SESSION_END, link.receive().type)
            }
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun firstControlReadIsAttributedWhileMediaAttachmentIsStillPending() {
        for (truncated in listOf(false, true)) ServerSocket(0).use { server ->
            val readStarted = CountDownLatch(1)
            val mediaWaiting = CountDownLatch(1)
            val sendControl = CountDownLatch(1)
            val read = AtomicReference<CompletableFuture<Wire.Message>>()
            val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
            val finished = CountDownLatch(1)
            val capture = dev.redrain.cast.diagnostics.SenderTelemetrySession(false, { reports.add(it) },
                storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
            dev.redrain.cast.diagnostics.TelemetryRegistry.beginSender(session, capture)
            dev.redrain.cast.diagnostics.TelemetryRegistry.event("sender", session,
                DiagnosticKind.RECOVERY.ordinal + 1, DiagnosticStage.PRESSURE.ordinal, 1, 1,
                detail = listOf(0, 0, 0, 0, 1), pressure = true)
            val peer = CompletableFuture.runAsync {
                controlHello(server, recovery = true).use { control ->
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, accepted(false))
                    server.accept().use { video ->
                        video.soTimeout = 3000
                        assertEquals("video", Wire.read(video.inputStream).json().getString("channel"))
                        mediaWaiting.countDown()
                        check(sendControl.await(3, TimeUnit.SECONDS))
                        if (truncated) {
                            val bytes = ByteArrayOutputStream().also { Wire.write(it, ready(1)) }.toByteArray()
                            control.outputStream.write(bytes, 0, 20)
                            control.outputStream.flush()
                            control.shutdownOutput()
                            assertEquals(-1, video.inputStream.read())
                        } else {
                            Wire.write(control.outputStream, ready(1))
                            Wire.write(video.outputStream, Wire.control(Wire.HELLO, session,
                                Wire.obj("channel" to "video", "incarnation" to 1)))
                            assertEquals(-1, video.inputStream.read())
                        }
                    }
                }
            }
            try {
                legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    link.connect()
                    val settings = Settings().apply { audio = false }
                    val request = settings.request()
                    link.selectReceiverOptions(request, settings, playbackStats = false)
                    link.selectVideoClock(request, settings)
                    link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                    val acceptance = link.receive()
                    val attachment = CompletableFuture.runAsync {
                        attachMedia(link, acceptance, false) {
                            val result = CompletableFuture<Wire.Message>()
                            read.set(result)
                            CompletableFuture.runAsync {
                                try { result.complete(link.receive { readStarted.countDown() }) }
                                catch (error: Exception) { result.completeExceptionally(error) }
                            }
                        }
                    }
                    assertTrue(readStarted.await(3, TimeUnit.SECONDS))
                    assertTrue(mediaWaiting.await(3, TimeUnit.SECONDS))
                    assertFalse(attachment.isDone)
                    sendControl.countDown()
                    if (truncated) {
                        assertTrue(assertThrows(ExecutionException::class.java) {
                            read.get().get(3, TimeUnit.SECONDS)
                        }.cause is IOException)
                    } else {
                        assertEquals(Wire.STREAM_READY, read.get().get(3, TimeUnit.SECONDS).type)
                    }
                    if (truncated) assertTrue(assertThrows(ExecutionException::class.java) {
                        attachment.get(3, TimeUnit.SECONDS)
                    }.cause is IOException) else attachment.get(3, TimeUnit.SECONDS)
                }
                peer.get(3, TimeUnit.SECONDS)
                capture.finish()
                assertTrue(finished.await(3, TimeUnit.SECONDS))
                val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                val blocks = report.getJSONObject("sender").getJSONArray("blocks")
                val rows = (0 until blocks.length()).flatMap { i ->
                    val batch = blocks.getJSONArray(i).getJSONObject(1)
                    val parsed = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(batch.toString().toByteArray())
                    parsed.state + parsed.events
                }
                assertEquals(!truncated, rows.any {
                    it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND &&
                        it.stage == IncidentEvidence.Stage.READY_RECEIVED.ordinal
                })
                assertEquals(truncated, rows.any {
                    it.kind == DiagnosticKind.TRANSPORT_HEALTH.ordinal + 1 &&
                        it.stage == DiagnosticStage.FAILED.ordinal
                })
            } finally {
                sendControl.countDown()
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", capture)
                capture.finish()
            }
        }
    }

    @Test fun malformedTokensTracksAndTransportOverridesCloseControlBeforeAnyAttachment() {
        val invalid = listOf(
            accepted(false, ""), accepted(false, "f".repeat(63)), accepted(false, "g".repeat(64)),
            accepted(false, "a".repeat(65)),
            Wire.control(Wire.SESSION_ACCEPT, session, Wire.obj("tracks" to JSONArray().put(1))),
            Wire.control(Wire.SESSION_ACCEPT, session, accepted(false).json().put("tracks", JSONArray().put(1).put(1))),
            Wire.control(Wire.SESSION_ACCEPT, session, accepted(false).json().put("tracks", JSONArray().put("1"))),
            Wire.control(Wire.SESSION_ACCEPT, session, accepted(false).json().put("mediaTransport", "tcp"))
        )
        for (accept in invalid) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                controlHello(server).use { control ->
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, accept)
                    assertEquals(-1, control.inputStream.read())
                    server.soTimeout = 100
                    assertThrows(SocketTimeoutException::class.java) { server.accept() }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                val settings = Settings().apply { audio = false }
                val request = settings.request()
                link.selectReceiverOptions(request, settings, playbackStats = false)
                link.selectVideoClock(request, settings)
                link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                val acceptance = link.receive()
                var validated = false
                assertThrows(Exception::class.java) {
                    attachMedia(link, acceptance, false) { validated = true }
                }
                assertFalse(validated)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun rejectedTokenAndWrongAttachmentAcksCloseEveryOwnedSocket() {
        val replies = listOf(
            Wire.control(Wire.REJECT, session, Wire.obj("code" to "PROTOCOL", "message" to "Bad media token")),
            Wire.control(Wire.HELLO, session, Wire.obj("channel" to "audio", "incarnation" to 1)),
            Wire.control(Wire.HELLO, session + 1, Wire.obj("channel" to "video", "incarnation" to 1))
        )
        for (reply in replies) ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                controlHello(server).use { control ->
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, accepted(false))
                    server.accept().use { video ->
                        video.soTimeout = 2000
                        assertEquals(token, Wire.read(video.inputStream).json().getString("token"))
                        Wire.write(video.outputStream, reply)
                        assertEquals(-1, video.inputStream.read())
                        assertEquals(-1, control.inputStream.read())
                    }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                assertEquals("PROTOCOL", assertThrows(ProtocolException::class.java) { negotiate(link, false) }.code)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun closingDuringSecondAttachmentInterruptsPendingReadAndReleasesBothMediaSockets() {
        ServerSocket(0).use { server ->
            val attaching = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                controlHello(server).use { control ->
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, accepted(true))
                    mediaHello(server, "video").use { video ->
                        server.accept().use { audio ->
                            audio.soTimeout = 2000
                            assertEquals("audio", Wire.read(audio.inputStream).json().getString("channel"))
                            attaching.countDown()
                            assertEquals(-1, audio.inputStream.read())
                            assertEquals(-1, video.inputStream.read())
                            assertEquals(-1, control.inputStream.read())
                        }

                    }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                val work = CompletableFuture.runAsync { negotiate(link, true) }
                assertTrue(attaching.await(2, TimeUnit.SECONDS))
                link.close()
                assertTrue(assertThrows(ExecutionException::class.java) { work.get(2, TimeUnit.SECONDS) }.cause is IOException)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun rejectedAudioAttachmentAlsoReleasesPreviouslyAttachedVideoAndControl() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                controlHello(server).use { control ->
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, accepted(true))
                    mediaHello(server, "video").use { video ->
                        server.accept().use { audio ->
                            audio.soTimeout = 2000
                            assertEquals("audio", Wire.read(audio.inputStream).json().getString("channel"))
                            Wire.write(audio.outputStream, Wire.control(Wire.REJECT, session,
                                Wire.obj("code" to "PROTOCOL", "message" to "Audio token rejected")))
                            assertEquals(-1, audio.inputStream.read())
                            assertEquals(-1, video.inputStream.read())
                            assertEquals(-1, control.inputStream.read())
                        }
                    }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                assertEquals("PROTOCOL", assertThrows(ProtocolException::class.java) { negotiate(link, true) }.code)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun controlHeartbeatAndStopRemainIndependentOfBlockedVideoWriter() {
        ServerSocket(0).use { server ->
            val videoStarted = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                controlHello(server).use { control ->
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, accepted(false))
                    mediaHello(server, "video").use { video ->
                        video.receiveBufferSize = 1024
                            assertEquals(Wire.STREAM_CONFIG, Wire.read(video.inputStream).type)
                            Wire.write(control.outputStream, ready(1))
                            val header = ByteArray(40)
                            java.io.DataInputStream(video.inputStream).readFully(header)
                            assertEquals(Wire.VIDEO_FRAME, java.nio.ByteBuffer.wrap(header).getShort(6).toInt())
                            assertEquals(Wire.MAX_VIDEO, java.nio.ByteBuffer.wrap(header).getInt(8))
                            videoStarted.countDown()
                            assertTrue(videoStarted.await(2, TimeUnit.SECONDS))
                            assertEquals(Wire.PING, Wire.read(control.inputStream).type)
                            Wire.write(control.outputStream, Wire.control(Wire.PONG, session, Wire.obj("nonce" to 1)))
                            assertEquals(Wire.STOP, Wire.read(control.inputStream).type)
                            Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, session, Wire.obj("reason" to "user")))
                    }
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                negotiate(link, false)
                sendMedia(link, Wire.config(session, 1, 1, Wire.obj("codec" to "h264")))
                acceptReady(link, link.receive())
                val write = CompletableFuture.runAsync {
                    sendMedia(link, frame(1).copy(payload = ByteArray(Wire.MAX_VIDEO)))
                }
                assertTrue(videoStarted.await(2, TimeUnit.SECONDS))
                assertFalse("The selected video write must still be physically blocked", write.isDone)
                link.send(Wire.control(Wire.PING, session, Wire.obj("nonce" to 1)))
                assertEquals(Wire.PONG, link.receive().type)
                link.send(Wire.control(Wire.STOP, session, Wire.obj("reason" to "user")))
                assertEquals(Wire.SESSION_END, link.receive().type)
                link.close()
                try { write.get(2, TimeUnit.SECONDS) }
                catch (error: ExecutionException) { assertTrue(error.cause is IOException) }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun absentWindowsRotationCapabilityIsAnExplicitUnsupportedConfiguration() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    Wire.read(socket.inputStream)
                    Wire.write(socket.outputStream, hello(null))
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                link.connect()
                assertTrue(assertThrows(IOException::class.java) { link.requireVideoRotation() }
                    .message.orEmpty().startsWith("UNSUPPORTED_CONFIG"))
                assertThrows(IOException::class.java) { link.send(frame(1)) }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun absoluteHelloDeadlineCannotBeExtendedByTrickledBytes() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                try {
                    server.accept().use { socket ->
                        Wire.read(socket.inputStream)
                        val bytes = ByteArrayOutputStream().also { Wire.write(it, hello()) }.toByteArray()
                        for (byte in bytes) {
                            socket.outputStream.write(byte.toInt())
                            Thread.sleep(20)
                        }
                    }
                } catch (_: IOException) { }
            }
            legacyLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                assertThrows(SocketTimeoutException::class.java) { link.connect(150) }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }
}
