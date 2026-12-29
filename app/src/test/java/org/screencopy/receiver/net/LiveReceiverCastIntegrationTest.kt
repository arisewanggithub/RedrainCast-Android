package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ReceiverOptions
import org.screencopy.receiver.protocol.StrictJson
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Wire
import org.screencopy.receiver.protocol.V4Fixtures
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LiveReceiverCastIntegrationTest {
    @Test(timeout = 10_000) fun saturatedPrearmQueueDoesNotRejectLiveRegistration() {
        val companion = ReceiverServer.Companion
        val worker = ReceiverServer::class.java.getDeclaredField("livePrearmWorker").apply { isAccessible = true }
            .get(companion) as java.util.concurrent.ThreadPoolExecutor
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pending = Runnable {}
        val access = Access()
        worker.execute { entered.countDown(); check(release.await(8, TimeUnit.SECONDS)) }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.execute(pending)
            server(access).use { server ->
                server.start()
                connect(server).use { peer ->
                    negotiate(peer)
                    assertTrue(access.admitted.await(3, TimeUnit.SECONDS))
                    assertTrue(checkNotNull(access.cast).current())
                }
            }
        } finally {
            worker.remove(pending)
            release.countDown()
        }
    }

    @Test(timeout = 15_000) fun retiredQueuedRegistrationDoesNotDisplaceNextCast() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val first = Access { entered.countDown(); check(resume.await(10, TimeUnit.SECONDS)) }
        val second = Access()
        val third = Access()
        fun start(access: Access) =
            ReceiverServer.forProtocolTests("Receiver", liveCastAccess = access).apply { start() }
        fun awaitRegistrationEnqueue(peer: Socket) {
            send(peer, Type.PING, JSONObject().put("nonce", 42), 77)
            assertEquals(Type.PONG, V4Fixtures.readControl(peer).type)
        }
        fun stop(peer: Socket) {
            send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
            assertEquals(Type.SESSION_END, V4Fixtures.readControl(peer).type)
            assertEquals(-1, peer.inputStream.read())
        }
        try {
            start(first).use { server -> connect(server).use { peer ->
                negotiate(peer)
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                stop(peer)
            } }
            start(second).use { server -> connect(server).use { peer ->
                negotiate(peer)
                awaitRegistrationEnqueue(peer)
                stop(peer)
                assertTrue(second.retired.await(2, TimeUnit.SECONDS))
                assertEquals(1L, second.admissionAttempted.count)
            } }
            start(third).use { server -> connect(server).use { peer ->
                negotiate(peer)
                // Wait for the writer callback to enqueue behind the still-blocked first cast.
                awaitRegistrationEnqueue(peer)
                resume.countDown()
                assertTrue(third.admitted.await(3, TimeUnit.SECONDS))
                stop(peer)
            } }
        } finally { resume.countDown() }
        assertTrue(first.retired.await(3, TimeUnit.SECONDS))
    }

    @Test(timeout = 15_000) fun blockedRegistrationAndSerializedRetirementDoNotDelayPeerStop() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val access = Access { entered.countDown(); check(resume.await(8, TimeUnit.SECONDS)) }
        ReceiverServer.forProtocolTests("Receiver", liveCastAccess = access,
            onFailure = { failures.add(it.code) }).use { server ->
            server.start()
            connect(server).use { peer ->
                negotiate(peer)
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                    assertEquals(Type.SESSION_END, V4Fixtures.readControl(peer).type)
                    assertEquals(-1, peer.inputStream.read())
                    assertTrue(failures.toString(), failures.isEmpty())
                    assertEquals(1L, access.retired.count)
                } finally { resume.countDown() }
                assertTrue(access.retired.await(3, TimeUnit.SECONDS))
                assertNull(access.cast)
            }
        }
    }

    @Test(timeout = 10_000) fun registeredCastIsAlreadyStaleAtWatchdogStatusCallback() {
        val time = AtomicLong(1_000_000_000)
        val access = Access()
        val stillCurrent = AtomicReference<Boolean>()
        val reported = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", liveCastAccess = access, v4ControlTimeForTests = time::get,
            onStatus = { title, _ ->
                if (title == "Session timed out") {
                    stillCurrent.set(checkNotNull(access.cast).current())
                    reported.countDown()
                }
            }).use { server ->
            server.start()
            connect(server).use { peer ->
                negotiate(peer)
                assertTrue(access.admitted.await(3, TimeUnit.SECONDS))
                assertTrue(checkNotNull(access.cast).current())
                val owner = (ReceiverServer::class.java.getDeclaredField("active").apply { isAccessible = true }
                    .get(server) as AtomicReference<*>).get()!!
                time.addAndGet(10_000_000_000)
                owner.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(owner)
                assertTrue(reported.await(2, TimeUnit.SECONDS))
                assertEquals(false, stillCurrent.get())
                assertEquals(-1, peer.inputStream.read())
            }
        }
    }

    private fun negotiate(peer: Socket) {
        send(peer, Type.HELLO, hello(true))
        assertEquals(Type.HELLO, Wire.read(peer.inputStream).type)
        val request = dev.screencopy.sender.Settings().apply { audio = false }.request()
        ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250), true, false)
        send(peer, Type.SESSION_REQUEST, request, 77)
        assertEquals(Type.SESSION_ACCEPT, Wire.read(peer.inputStream).type)
    }

    @Test(timeout = 15_000) fun peerStopBeforeAcceptClaimDoesNotWaitForLiveAdmission() {
        val access = Access()
        val beforeClaim = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val wroteAccept = AtomicBoolean()
        ReceiverServer.forProtocolTests("Receiver", liveCastAccess = access,
            beforeSessionAcceptClaimForTests = {
                beforeClaim.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }, v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.SESSION_ACCEPT) wroteAccept.set(true)
                org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
            }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, hello(true))
                assertEquals(Type.HELLO, Wire.read(peer.inputStream).type)
                val settings = dev.screencopy.sender.Settings().apply { audio = false }.request()
                ReceiverOptionProtocol.apply(settings, ReceiverOptions(videoQueueLimitMs = 250), true, false)
                send(peer, Type.SESSION_REQUEST, settings, 77)
                try {
                    assertTrue(beforeClaim.await(3, TimeUnit.SECONDS))
                    send(peer, Type.STOP, JSONObject().put("reason", "cancel"), 77)
                    assertTrue(access.retired.await(2, TimeUnit.SECONDS))
                } finally { resume.countDown() }
                assertEquals(-1, peer.inputStream.read())
                assertFalse(wroteAccept.get())
                assertEquals(1L, access.admissionAttempted.count)
            }
        }
    }

    private class Access(private val beforeAdmitted: () -> Unit = {}) : LiveReceiverCastAccess {
        private val admissionFence = Any()
        val sealed = AtomicInteger()
        val validated = AtomicInteger()
        val acknowledgements = AtomicInteger()
        val admitted = CountDownLatch(1)
        val admissionAttempted = CountDownLatch(1)
        val retired = CountDownLatch(1)
        @Volatile var cast: LiveReceiverCastAdmission? = null
        override fun accepted(socket: Socket, owner: Any, acceptedNs: Long) =
            object : LiveReceiverCastAccess.Control {
                private var offered = false
                override fun sealFirstMessage() { sealed.incrementAndGet() }
                override fun finishValidatedHello(payload: ByteArray, hello: JSONObject) {
                    validated.incrementAndGet()
                    offered = hello.has("liveSummary")
                }
                override fun helloAcknowledgement(): JSONObject? {
                    acknowledgements.incrementAndGet()
                    return if (offered) JSONObject().put("version", 1).put("port", 43210) else null
                }
                override fun admitted(cast: LiveReceiverCastAdmission) = synchronized(admissionFence) {
                    admissionAttempted.countDown()
                    beforeAdmitted()
                    if (!cast.current()) return
                    this@Access.cast = cast
                    admitted.countDown()
                }
                override fun retire() = synchronized(admissionFence) { retired.countDown() }
            }
    }

    private fun server(access: Access) = ReceiverServer.forProtocolTests("Receiver",
        liveCastAccess = access, bindAddress = InetAddress.getLoopbackAddress(),
        discoveryEnabled = false,
        onDiscoveryDiagnostic = { assertFalse(it.contains("DISCOVERY_ADVERTISE")) })
    private fun connect(server: ReceiverServer) =
        Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 3000 }
    private fun send(peer: Socket, type: Type, fields: JSONObject, session: Long = 0) =
        Wire.write(peer.outputStream, Message.json(type, fields, session))
    private fun hello(offer: Boolean) = V4Fixtures.hello("sender", "Phone").apply {
            if (offer) put("liveSummary", JSONObject().put("version", 1)
                .put("probeNonce", "0123456789abcdef0123456789abcdef"))
        }

    @Test(timeout = 15_000) fun watchdogBeforeAcceptClaimReportsTimeoutWithoutRegisteringLiveCast() {
        val access = Access()
        val beforeClaim = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val now = AtomicLong(1_000_000_000)
        val failure = AtomicReference<org.screencopy.receiver.ui.FailureDiagnostic>()
        val failed = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", liveCastAccess = access,
            v4ControlTimeForTests = now::get, onFailure = { failure.set(it); failed.countDown() },
            beforeSessionAcceptClaimForTests = {
                beforeClaim.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, hello(true))
                assertEquals(Type.HELLO, Wire.read(peer.inputStream).type)
                val settings = dev.screencopy.sender.Settings().apply { audio = false }.request()
                ReceiverOptionProtocol.apply(settings, ReceiverOptions(videoQueueLimitMs = 250), true, false)
                send(peer, Type.SESSION_REQUEST, settings, 77)
                try {
                    assertTrue(beforeClaim.await(3, TimeUnit.SECONDS))
                    val active = ReceiverServer::class.java.getDeclaredField("active").apply { isAccessible = true }
                        .get(server) as AtomicReference<*>
                    val owner = checkNotNull(active.get())
                    now.addAndGet(10_000_000_000)
                    owner.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(owner)
                    assertTrue(failed.await(3, TimeUnit.SECONDS))
                    assertEquals("TIMEOUT", failure.get().code)
                    assertEquals(-1, peer.inputStream.read())
                    assertEquals(1L, access.admissionAttempted.count)
                } finally { resume.countDown() }
            }
        }
    }

    @Test(timeout = 15_000) fun delayedAcceptClaimRegistersOnlyCurrentLiveCasts() {
        for (cancel in listOf(false, true)) {
            val access = Access()
            val beforeClaim = CountDownLatch(1)
            val resume = CountDownLatch(1)
            ReceiverServer.forProtocolTests("Receiver", liveCastAccess = access,
                beforeSessionAcceptClaimForTests = {
                    beforeClaim.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }).use { server ->
                server.start()
                connect(server).use { peer ->
                    send(peer, Type.HELLO, hello(true))
                    assertEquals(Type.HELLO, Wire.read(peer.inputStream).type)
                    val settings = dev.screencopy.sender.Settings().apply { audio = false }.request()
                    ReceiverOptionProtocol.apply(settings, ReceiverOptions(videoQueueLimitMs = 250), true, false)
                    send(peer, Type.SESSION_REQUEST, settings, 77)
                    try {
                        assertTrue(beforeClaim.await(3, TimeUnit.SECONDS))
                        assertFalse(access.admissionAttempted.await(200, TimeUnit.MILLISECONDS))
                        if (cancel) {
                            server.disconnect("test")
                            assertEquals(-1, peer.inputStream.read())
                        }
                    } finally { resume.countDown() }
                    if (cancel) {
                        assertTrue(access.retired.await(3, TimeUnit.SECONDS))
                        assertEquals(1L, access.admissionAttempted.count)
                    } else {
                        assertEquals(Type.SESSION_ACCEPT, Wire.read(peer.inputStream).type)
                        assertTrue(access.admitted.await(3, TimeUnit.SECONDS))
                        assertTrue(checkNotNull(access.cast).current())
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun enabledLiveHooksFollowValidatedHelloAdmissionAndExactRetirementOverLoopback() {
        val access = Access()
        server(access).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, hello(true))
                val ack = Wire.read(peer.inputStream)
                assertEquals(Type.HELLO, ack.type)
                assertEquals(43210, ack.json().getJSONObject("liveSummary").getInt("port"))
                assertEquals(1, access.sealed.get())
                assertEquals(1, access.validated.get())
                assertEquals(1, access.acknowledgements.get())
                val settings = StrictJson.decode(
                    """{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""".toByteArray())
                ReceiverOptionProtocol.apply(settings, ReceiverOptions(videoQueueLimitMs = 250),
                    videoEnabled = true, audioEnabled = false)
                send(peer, Type.SESSION_REQUEST, settings, 77)
                assertEquals(Type.SESSION_ACCEPT, Wire.read(peer.inputStream).type)
                assertTrue(access.admitted.await(3, TimeUnit.SECONDS))
                val cast = checkNotNull(access.cast)
                assertEquals(77L, cast.session)
                assertEquals(64, cast.mediaOwnerToken.length)
                assertTrue(cast.videoEnabled)
                assertFalse(cast.audioEnabled)
                assertEquals(emptyList<Pair<Int, Int>>(), cast.generations())
                assertNull(cast.queue(1))
                assertNull(cast.audio())
                val active = ReceiverServer::class.java.getDeclaredField("active").apply { isAccessible = true }
                    .get(server) as AtomicReference<*>
                val owner = checkNotNull(active.get())
                val lock = checkNotNull(owner.javaClass.getDeclaredField("playbackLock")
                    .apply { isAccessible = true }.get(owner))
                val executor = Executors.newSingleThreadExecutor()
                try {
                    synchronized(lock) {
                        assertEquals(emptyList<Pair<Int, Int>>(),
                            executor.submit<List<Pair<Int, Int>>?> { cast.generations() }.get(2, TimeUnit.SECONDS))
                        assertNull(executor.submit<Any?> { cast.queue(1) }.get(2, TimeUnit.SECONDS))
                    }
                } finally { executor.shutdownNow() }
                send(peer, Type.STOP, JSONObject().put("reason", "done"), 77)
                assertEquals(Type.SESSION_END, Wire.read(peer.inputStream).type)
                assertTrue(access.retired.await(3, TimeUnit.SECONDS))
                assertFalse(cast.current())
                assertNull(cast.generations())
                assertNull(cast.queue(1))
                assertNull(cast.audio())
            }
        }
    }

    @Test fun concurrentTrackPublicationsPreserveBothGenerationOwners() {
        val generations = LiveReceiverGenerations()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val video = executor.submit {
                check(start.await(2, TimeUnit.SECONDS))
                for (generation in 1L..1000L) generations.publishTrack(1, generation)
            }
            val audio = executor.submit {
                check(start.await(2, TimeUnit.SECONDS))
                for (generation in 1L..1000L) generations.publishTrack(2, generation)
            }
            start.countDown()
            video.get(2, TimeUnit.SECONDS)
            audio.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(1 to 1000, 2 to 1000), generations.read { 1000L to 1000L })
            generations.publishTrack(1, Int.MAX_VALUE.toLong() + 1)
            assertEquals(listOf(2 to 1000),
                generations.read { (Int.MAX_VALUE.toLong() + 1) to 1000L })
            assertNull(generations.read { (Int.MAX_VALUE.toLong() + 2) to 1000L })
        } finally { executor.shutdownNow() }
    }

    @Test fun concurrentSiblingPublicationCannotFabricateACommittedGenerationPair() {
        val generations = LiveReceiverGenerations().apply { publish(1, 1) }
        val video = java.util.concurrent.atomic.AtomicLong(1)
        val audio = java.util.concurrent.atomic.AtomicLong(1)
        val videoCommitted = CountDownLatch(1)
        val releaseVideoPublication = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val videoWriter = executor.submit {
                video.set(2)
                videoCommitted.countDown()
                check(releaseVideoPublication.await(3, TimeUnit.SECONDS))
                generations.publishTrack(1, 2)
            }
            val audioWriter = executor.submit {
                check(videoCommitted.await(2, TimeUnit.SECONDS))
                audio.set(2)
                generations.publishTrack(2, 2)
            }
            audioWriter.get(2, TimeUnit.SECONDS)
            assertNull(generations.read { video.get() to audio.get() })
            releaseVideoPublication.countDown()
            videoWriter.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(1 to 2, 2 to 2), generations.read { video.get() to audio.get() })
            var reads = 0
            assertNull(generations.read {
                if (++reads == 2) {
                    video.set(3)
                    generations.publishTrack(1, 3)
                }
                video.get() to audio.get()
            })
            assertEquals(2, reads)
            assertEquals(listOf(1 to 3, 2 to 2), generations.read { video.get() to audio.get() })
        } finally {
            releaseVideoPublication.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun pairedGenerationsRejectUnpublishedOrMixedObservations() {
        val generations = LiveReceiverGenerations()
        assertEquals(emptyList<Pair<Int, Int>>(), generations.read { 0L to 0L })
        generations.publish(1, 1)
        assertEquals(listOf(1 to 1, 2 to 1), generations.read { 1L to 1L })
        assertNull(generations.read { 2L to 1L })
        assertNull(generations.read { 1L to 2L })
        generations.publish(2, 1)
        assertEquals(listOf(1 to 2, 2 to 1), generations.read { 2L to 1L })
        assertNull(generations.read {
            generations.publish(2, 2)
            2L to 2L
        })
        assertEquals(listOf(1 to 2, 2 to 2), generations.read { 2L to 2L })
        generations.publish(0, Int.MAX_VALUE.toLong())
        assertEquals(listOf(2 to Int.MAX_VALUE), generations.read { 0L to Int.MAX_VALUE.toLong() })
        assertNull(generations.read { 0L to (Int.MAX_VALUE.toLong() + 1) })
        generations.publish(Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong())
        assertEquals(listOf(1 to Int.MAX_VALUE, 2 to Int.MAX_VALUE),
            generations.read { Int.MAX_VALUE.toLong() to Int.MAX_VALUE.toLong() })
        generations.publish(Int.MAX_VALUE.toLong() + 1, 1)
        assertEquals(listOf(2 to 1), generations.read { (Int.MAX_VALUE.toLong() + 1) to 1L })
        assertNull(generations.read { Int.MAX_VALUE.toLong() to 1L })
    }

    @Test(timeout = 10_000) fun ordinaryHelloDoesNotAcquireLiveCapabilityAndMalformedHelloCannotValidateIt() {
        val ordinary = Access()
        server(ordinary).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, hello(false))
                val ack = Wire.read(peer.inputStream)
                assertEquals(Type.HELLO, ack.type)
                assertFalse(ack.json().has("liveSummary"))
            }
        }
        val invalid = Access()
        server(invalid).use { server ->
            server.start()
            connect(server).use { peer ->
                send(peer, Type.HELLO, hello(true).put("role", "invalid"))
                assertEquals(Type.ERROR, Wire.read(peer.inputStream).type)
                assertTrue(invalid.retired.await(3, TimeUnit.SECONDS))
                assertEquals(1, invalid.sealed.get())
                assertEquals(0, invalid.validated.get())
                assertEquals(0, invalid.acknowledgements.get())
                assertNull(invalid.cast)
            }
        }
    }
}
