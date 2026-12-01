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
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LiveReceiverCastIntegrationTest {
    private class Access : LiveReceiverCastAccess {
        val sealed = AtomicInteger()
        val validated = AtomicInteger()
        val acknowledgements = AtomicInteger()
        val admitted = CountDownLatch(1)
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
                override fun admitted(cast: LiveReceiverCastAdmission) {
                    this@Access.cast = cast
                    admitted.countDown()
                }
                override fun retire() { retired.countDown() }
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
    private fun hello(offer: Boolean) = JSONObject().put("role", "sender")
        .put("versions", JSONArray().put(3)).put("name", "Phone")
        .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue()).apply {
            if (offer) put("liveSummary", JSONObject().put("version", 1)
                .put("probeNonce", "0123456789abcdef0123456789abcdef"))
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
