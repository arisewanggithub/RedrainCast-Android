package org.screencopy.receiver.net

import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.SenderV4Lane
import dev.screencopy.sender.Wire as SenderWire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ReceiverV4LanesTest {
    private val session = 19L
    private val token = "a".repeat(64)
    private fun hello(track: Int, incarnation: Int, claimToken: String = token, owner: Long = session) =
        Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", if (track == 1) "video" else "audio")
            .put("token", claimToken).put("incarnation", incarnation), owner)
    private fun config(track: Int, incarnation: Int, generation: Long, codec: String = "h264") =
        Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", codec)
            .put("csd", JSONArray()).put("incarnation", incarnation), session, track, generation)
    private fun configured(registry: ReceiverV4Lanes, track: Int, incarnation: Int, generation: Long) =
        registry.claim(hello(track, incarnation)).lease.also {
            assertNotNull(registry.acknowledgement(it))
            assertTrue(registry.acknowledged(it))
            assertTrue(registry.configure(it, config(track, incarnation, generation)))
        }
    private fun ready(registry: ReceiverV4Lanes, lease: ReceiverV4Lanes.Lease, generation: Long, worker: Any) {
        assertTrue(registry.install(lease, generation, worker))
        lease.identity.requireReady(checkNotNull(registry.ready(lease, generation, worker)), generation)
    }
    private fun frame(track: Int, generation: Long) = Message(
        if (track == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET,
        session, track, generation, 10, if (track == 1) 1 else 0, byteArrayOf(1, 2))

    @Test fun replacementFencesSameSourceCallbacksWithoutWaitingForOldWorkerOrSibling() {
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2))
        val old = configured(registry, 1, 1, 7)
        val oldWorker = Any()
        ready(registry, old, 7, oldWorker)
        val audio = configured(registry, 2, 1, 3)
        val audioWorker = Any()
        ready(registry, audio, 3, audioWorker)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val claim = registry.claim(hello(1, 2))
        assertSame(old, claim.replaced?.lease)
        assertSame(oldWorker, claim.replaced?.worker)
        val retiring = CompletableFuture.runAsync {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(registry.current(old, 7, oldWorker))
            assertFalse(registry.accepts(old, frame(1, 7), oldWorker))
            assertFalse(registry.configure(old, config(1, 1, 7)))
            assertNull(registry.ready(old, 7, oldWorker))
            assertTrue(registry.decodedRecoveryKey(old, 7, oldWorker, 10, 10, true).isEmpty())
            assertNull(registry.disable(old))
            assertTrue(registry.accepts(audio, frame(2, 3), audioWorker))
            val submitted = registry.audiblySubmitted(audio, 3, audioWorker, 10).single()
            assertEquals(1, submitted.incarnation)
            assertEquals(ReceiverV4Lanes.Proof.COMPLETE, submitted.proof)
            assertTrue(registry.acknowledged(claim.lease))
            assertTrue(registry.configure(claim.lease, config(1, 2, 7)))
            val replacement = Any()
            ready(registry, claim.lease, 7, replacement)
            assertTrue(registry.accepts(claim.lease, frame(1, 7), replacement))
            assertFalse(registry.current(claim.lease, 7, oldWorker))
            val key = registry.decodedRecoveryKey(claim.lease, 7, replacement, 10, 10, true).single()
            assertEquals(2, key.incarnation)
            assertEquals(7L, key.sourceGeneration)
            assertTrue(registry.decodedRecoveryKey(claim.lease, 7, replacement, 10, 10, true).isEmpty())
            assertEquals(ReceiverV4Lanes.Proof.COMPLETE,
                registry.presented(claim.lease, 7, replacement, 10).single().proof)
        } finally { release.countDown(); retiring.get(2, TimeUnit.SECONDS) }
    }

    @Test fun rejectedClaimsDoNotPoisonOwnershipAndConfigurationReplayIsImmutable() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val first = configured(registry, 1, 1, 7)
        assertThrows(ProtocolException::class.java) { registry.claim(hello(2, 1)) }
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 2, "b".repeat(64))) }
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 2, owner = session + 1)) }
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 1)) }
        assertTrue(registry.current(first, 7))
        val second = registry.claim(hello(1, 2)).lease
        assertTrue(registry.acknowledged(second))
        assertThrows(ProtocolException::class.java) { registry.configure(second, config(1, 2, 6)) }
        assertThrows(ProtocolException::class.java) { registry.configure(second, config(1, 2, 7, "av1")) }
        val replay = config(1, 2, 7).let {
            it.copy(payload = it.json().put("recoveryPtsUs", "10").toString().toByteArray())
        }
        assertTrue(registry.configure(second, replay))
        replay.payload.fill(0)
        val snapshot = checkNotNull(registry.configuration(second))
        assertEquals("h264", snapshot.json().getString("codec"))
        snapshot.payload.fill(0)
        assertEquals("h264", checkNotNull(registry.configuration(second)).json().getString("codec"))
        assertThrows(ProtocolException::class.java) { registry.configure(second, config(1, 2, 8)) }
        assertNotNull(registry.disable(second))
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 3)) }
    }

    @Test fun presentationAndProtectedDecodingAreDistinctAndDeadlinesRetireOnlyAffectedAttempt() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val video = configured(registry, 1, 1, 7)
        val worker = Any()
        ready(registry, video, 7, worker)
        val audio = configured(registry, 2, 1, 1)
        val audible = Any()
        ready(registry, audio, 1, audible)
        assertEquals(ReceiverV4Lanes.Proof.COMPLETE,
            registry.audiblySubmitted(audio, 1, audible, 0).single().proof)
        assertTrue(registry.presented(video, 7, worker, 10).isEmpty())
        assertTrue(registry.decodedRecoveryKey(video, 7, worker, 10, 10, false).isEmpty())
        now = 10_000
        assertEquals(video, registry.expire(now).single().lease)
        assertTrue(registry.current(audio, 1, audible))
        val replay = configured(registry, 1, 2, 7)
        val replayWorker = Any()
        ready(registry, replay, 7, replayWorker)
        assertEquals(ReceiverV4Lanes.Proof.KEY,
            registry.decodedRecoveryKey(replay, 7, replayWorker, 10, 10, true).single().proof)
        now = 20_000
        assertEquals(replay, registry.expire(now).single().lease)
        val max = registry.claim(hello(1, Int.MAX_VALUE)).lease
        assertTrue(registry.exhausted(1))
        assertNotNull(registry.retire(max))
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 3)) }
        assertEquals(audio, registry.stop().single().lease)
        assertFalse(registry.current(audio, 1, audible))
    }

    @Test fun stopFencesConstructionAndAllLateProofsWithoutWaitingForFactory() {
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2))
        val lease = configured(registry, 1, 1, 7)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val creating = CompletableFuture.supplyAsync {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            val worker = Any()
            registry.install(lease, 7, worker)
        }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertEquals(lease, registry.stop().single().lease)
            assertNull(registry.acknowledgement(lease))
            assertTrue(registry.presented(lease, 7, Any(), 10).isEmpty())
            assertThrows(ProtocolException::class.java) { registry.claim(hello(2, 1)) }
            release.countDown()
            assertFalse(creating.get(1, TimeUnit.SECONDS))
        } finally { release.countDown(); creating.get(2, TimeUnit.SECONDS) }
    }

    @Test(timeout = 15_000) fun senderAndReceiverWireInteroperateAcrossSameSourceIncarnationReplay() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val readies = Array(2) { CompletableFuture<Message>() }
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 3000
            val peer = CompletableFuture.runAsync {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val lease = registry.claim(WireV4.read(socket.inputStream)).lease
                        WireV4.write(socket.outputStream, checkNotNull(registry.acknowledgement(lease)))
                        assertTrue(registry.acknowledged(lease))
                        assertTrue(registry.configure(lease, WireV4.read(socket.inputStream)))
                        val worker = Any()
                        assertTrue(registry.install(lease, 7, worker))
                        readies[index].complete(checkNotNull(registry.ready(lease, 7, worker)))
                        assertTrue(registry.accepts(lease, WireV4.read(socket.inputStream), worker))
                        assertEquals(index + 1,
                            registry.decodedRecoveryKey(lease, 7, worker, 10, 10, true).single().incarnation)
                        assertEquals(ReceiverV4Lanes.Proof.COMPLETE,
                            registry.presented(lease, 7, worker, 10).single().proof)
                        assertEquals(-1, socket.inputStream.read())
                        registry.retire(lease)
                    }
                }
            }
            try {
                SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token).use { sender ->
                    repeat(2) { index ->
                        val identity = sender.attach()
                        sender.configure(7, JSONObject().put("codec", "h264").put("csd", JSONArray()))
                        val ready = readies[index].get(2, TimeUnit.SECONDS)
                        assertTrue(sender.ready(SenderWire.Message(SenderWire.STREAM_READY, 0,
                            ready.session, ready.track, ready.generation.toInt(), ready.ptsUs, ready.payload)))
                        val receipt = sender.send(identity.incarnation, SenderWire.Message(
                            SenderWire.VIDEO_FRAME, 1, session, 1, 7, 10, byteArrayOf(1, 2)))
                        assertEquals(identity.incarnation, receipt.incarnation)
                        assertEquals(7, receipt.sourceGeneration)
                        assertTrue(sender.retire(identity.incarnation))
                    }
                }
                peer.get(3, TimeUnit.SECONDS)
            } finally { registry.stop() }
        }
    }
}
