package dev.screencopy.sender

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioRecoveryCommit
import org.screencopy.receiver.protocol.AudioTrackFailure
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.LinkedBlockingQueue

class DeferredAudioSenderTest {
    private fun config(codec: String) = if (codec == "aac")
        CodecConfig.audio(codec, byteArrayOf(0x11, 0x90.toByte()))
    else CodecConfig.audio(codec, "OpusHead".toByteArray() +
        byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0))

    @Test fun senderControlHandshakeRejectsMissingOrCoercedRevisionAcknowledgement() {
        for (value in listOf(null, "false", "2.0", "2e0", "\"2\"", "1", "2")) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        assertEquals(2, WireV4.read(socket.inputStream).json().getInt("audioRecoveryCommitRevision"))
                        val ack = org.screencopy.receiver.protocol.V4Fixtures.hello("receiver", "Fixture")
                        val text = if (value == null) ack.apply { remove("audioRecoveryCommitRevision") }.toString()
                            else ack.toString().replace("\"audioRecoveryCommitRevision\":2",
                                "\"audioRecoveryCommitRevision\":$value")
                        WireV4.write(socket.outputStream, Message(Type.HELLO,
                            payload = text.toByteArray()))
                    }
                }
                ReceiverLink.v4Control(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    if (value == "2") {
                        link.connect()
                        assertTrue(link.streamRecovery)
                    } else assertTrue(assertThrows(IOException::class.java) { link.connect() }.message?.startsWith("VERSION:") == true)
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun initialAndUnsuccessfulAttachRetryUseOrdinaryCommitWithoutSourceMapping() {
        for ((codec, failedAttach) in listOf("aac", "opus").flatMap { codec ->
            listOf(codec to false, codec to true)
        }) {
            val incarnation = if (failedAttach) 2 else 1
            val now = AtomicLong(1_000_000_000)
            val budget = MediaBudget(true, now::get, 1)
            val retired = mutableListOf<String>()
            val recovery = StreamRecoverySenderV4(19, budget, now::get,
                retireLane = { _, _, reason -> retired.add(reason) })
            val original = config(codec)
            recovery.config(2, 1, original)
            recovery.attached(2, 1)
            val first = checkNotNull(budget.takeV4(2, 1))
            assertEquals(AudioRecoveryCommit.MODE, first.json().getString("audioRecovery"))
            assertFalse(first.json().has("recoveryPtsUs"))
            assertEquals(original.toString(), first.json().apply {
                remove("incarnation"); remove("audioRecovery")
            }.toString())
            budget.endWriteV4(2, 1, first)
            if (failedAttach) {
                recovery.retired(2, 1)
                recovery.attached(2, incarnation)
                val retry = checkNotNull(budget.takeV4(2, incarnation))
                assertEquals(1, retry.generation)
                assertEquals(AudioRecoveryCommit.MODE, retry.json().getString("audioRecovery"))
                assertFalse(retry.json().has("recoveryPtsUs"))
                assertFalse(retry.json().has("recoveryOrigin"))
                assertFalse(retry.json().has("recoveryCauseName"))
                assertEquals(original.toString(), retry.json().apply {
                    remove("incarnation"); remove("audioRecovery")
                }.toString())
                budget.endWriteV4(2, incarnation, retry)
            }
            val nonce = "b".repeat(32)
            val firstAu = Wire.Message(Wire.AUDIO_PACKET, 0, 19, 2, 1,
                now.get() / 1000, byteArrayOf(0xf8.toByte(), 1, 2), encoderStart = true)
            recovery.packet(firstAu)
            assertTrue(recovery.ready(2, incarnation, 1, nonce))
            val commit = checkNotNull(budget.pollLane(0, 0))
            val parsed = AudioRecoveryCommit.parse(Message(Type.AUDIO_RECOVERY_COMMIT, 19, 2, 1,
                commit.pts, commit.flags, commit.payload))
            assertEquals(AudioRecoveryCommit.Bootstrap.INITIAL, parsed.bootstrap)
            assertEquals(firstAu.pts, parsed.recoveryPtsUs)
            assertNull("No media admission before the actual control write", budget.takeV4(2, incarnation))
            budget.beginWrite(commit)
            WireV4.write(java.io.ByteArrayOutputStream(), Message(Type.AUDIO_RECOVERY_COMMIT,
                19, 2, 1, commit.pts, commit.flags, commit.payload))
            assertTrue(recovery.audioCommitWritten(commit))
            budget.endWrite(commit)
            val written = checkNotNull(budget.takeV4(2, incarnation))
            assertSame(firstAu, written)
            assertTrue(budget.beginWriteV4(2, incarnation, written))
            assertThrows(IOException::class.java) { recovery.completed(2, incarnation, 1, firstAu.pts, "c".repeat(32)) }
            assertTrue(recovery.completed(2, incarnation, 1, firstAu.pts, nonce))
            assertFalse(recovery.isActive(2))
            WireV4.write(java.io.ByteArrayOutputStream(), Message(Type.AUDIO_PACKET,
                19, 2, 1, written.pts, written.flags, written.payload))
            assertTrue(budget.markForwardedV4(2, incarnation, written))
            assertTrue(recovery.written(2, incarnation, written))
            assertTrue(budget.endWriteV4(2, incarnation, written))
            assertTrue(recovery.isActive(2))
            assertTrue(retired.isEmpty())
            recovery.retired(2, incarnation)
            recovery.packet(firstAu.copy(pts = firstAu.pts + 20_000, encoderStart = false))
            recovery.attached(2, incarnation + 1)
            val resumedConfig = checkNotNull(budget.takeV4(2, incarnation + 1))
            budget.endWriteV4(2, incarnation + 1, resumedConfig)
            assertTrue(recovery.ready(2, incarnation + 1, 1, "c".repeat(32)))
            val resume = checkNotNull(budget.pollLane(0, 0))
            assertEquals("midstream", resume.json().getString("bootstrap"))
            assertFalse(recovery.written(2, incarnation, written))
            assertFalse(recovery.completed(2, incarnation, 1, firstAu.pts, nonce))
            budget.beginWrite(resume)
            WireV4.write(java.io.ByteArrayOutputStream(), Message(Type.AUDIO_RECOVERY_COMMIT,
                19, 2, 1, resume.pts, resume.flags, resume.payload))
            assertTrue(recovery.audioCommitWritten(resume))
            budget.endWrite(resume)
            val failing = checkNotNull(budget.takeV4(2, incarnation + 1))
            assertTrue(budget.beginWriteV4(2, incarnation + 1, failing))
            assertTrue(recovery.completed(2, incarnation + 1, 1, failing.pts, "c".repeat(32)))
            assertFalse(recovery.isActive(2))
            recovery.retired(2, incarnation + 1)
            assertFalse(recovery.written(2, incarnation + 1, failing))
            assertFalse(recovery.isActive(2))
        }
    }

    @Test fun unknownCompressedEncoderStartFailsAudioWithoutCommittingOrDisablingVideo() {
        for (codec in listOf("aac", "opus")) {
            val now = { 1_000_000_000L }
            val budget = MediaBudget(true, now, 1)
            val retired = mutableListOf<Triple<Int, Int, String>>()
            val recovery = StreamRecoverySenderV4(19, budget, now,
                retireLane = { track, incarnation, reason -> retired.add(Triple(track, incarnation, reason)) })
            recovery.config(2, 1, config(codec))
            recovery.attached(2, 1)
            budget.endWriteV4(2, 1, checkNotNull(budget.takeV4(2, 1)))
            assertTrue(recovery.ready(2, 1, 1, "b".repeat(32)))
            val unknown = Wire.Message(Wire.AUDIO_PACKET, 0, 19, 2, 1,
                now() / 1000, byteArrayOf(0xf8.toByte(), 1, 2))
            val error = assertThrows(IOException::class.java) { recovery.packet(unknown) }
            assertEquals("AUDIO_FAILED: Compressed audio encoder-start identity is unknown", error.message)
            assertEquals(Triple(2, 1, error.message), retired.single())
            assertFalse(recovery.isActive(2))
            assertNull(budget.pollLane(0, 20))
            assertNull(budget.takeV4(2, 1))
            recovery.attached(2, 2)
            assertNull(budget.takeV4(2, 2))

            recovery.config(1, 1, Wire.obj("codec" to "h264"))
            recovery.attached(1, 1)
            budget.endWriteV4(1, 1, checkNotNull(budget.takeV4(1, 1)))
            assertTrue(recovery.ready(1, 1, 1))
            recovery.packet(Wire.Message(Wire.VIDEO_FRAME, 1, 19, 1, 1,
                now() / 1000, byteArrayOf(0, 0, 0, 1, 0x65)))
            assertEquals(Wire.VIDEO_FRAME, checkNotNull(budget.takeV4(1, 1)).type)
        }
    }

    @Test fun firstActualConfigOnReplacementSocketIsAlsoDeferred() {
        val budget = MediaBudget(false, true, { 1_000_000_000L })
        val recovery = StreamRecoverySenderV4(19, budget, withVideo = false,
            retireLane = { _, _, _ -> })
        recovery.attached(2, 1)
        recovery.retired(2, 1)
        recovery.attached(2, 2)
        recovery.config(2, 1, config("opus"))
        assertEquals(AudioRecoveryCommit.MODE,
            checkNotNull(budget.takeV4(2, 2)).json().getString("audioRecovery"))
    }

    @Test fun audioAggregateDeadlineSurvivesDetachedRetriesAndDoesNotDisableVideo() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = mutableListOf<Triple<Int, Int, String>>()
        val recovery = StreamRecoverySenderV4(19, budget, now::get,
            retireLane = { track, inc, reason -> retired.add(Triple(track, inc, reason)) })
        recovery.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        recovery.attached(2, 1)
        now.addAndGet(4_000_000_000)
        recovery.retired(2, 1)
        recovery.attached(2, 2)
        now.addAndGet(4_000_000_000)
        recovery.retired(2, 2)
        now.addAndGet(2_000_000_000)
        assertTrue(recovery.checkDeadline(2))
        assertEquals(1, retired.size)
        assertTrue(retired.single().third.startsWith("TIMEOUT:"))
        recovery.attached(2, 3)
        assertNull(budget.takeV4(2, 3))
        recovery.config(1, 1, Wire.obj("codec" to "h264"))
        recovery.attached(1, 1)
        val config = checkNotNull(budget.takeV4(1, 1))
        budget.endWriteV4(1, 1, config)
        assertTrue(recovery.ready(1, 1, 1))
        recovery.packet(Wire.Message(Wire.VIDEO_FRAME, 1, 19, 1, 1,
            now.get() / 1000, byteArrayOf(0, 0, 0, 1, 0x65)))
        assertEquals(Wire.VIDEO_FRAME, checkNotNull(budget.takeV4(1, 1)).type)
    }

    @Test fun earlyReadyIsRetainedUntilRealConfigWriteSuccessAndDiscardedOnFailure() {
        for (failWrite in listOf(false, true)) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                server.soTimeout = 3000
                val configBytes = CountDownLatch(1)
                val release = CountDownLatch(1)
                val peer = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val hello = WireV4.read(socket.inputStream)
                        WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                            Wire.obj("channel" to "audio", "incarnation" to hello.json().getInt("incarnation")), 19))
                        assertEquals(Type.STREAM_CONFIG, WireV4.read(socket.inputStream).type)
                        assertEquals(-1, socket.inputStream.read())
                    }
                }
                SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), 19, 2, "a".repeat(64),
                    writeFrame = { output, message ->
                        WireV4.write(output, message)
                        if (message.type == Type.STREAM_CONFIG) {
                            configBytes.countDown()
                            check(release.await(3, TimeUnit.SECONDS))
                            if (failWrite) throw IOException("injected CONFIG flush failure")
                        }
                    }).use { sender ->
                    val identity = sender.attach()
                    val write = CompletableFuture.runAsync { sender.configure(1,
                        Wire.obj("codec" to "raw", "csd" to JSONArray())) }
                    try {
                        assertTrue(configBytes.await(2, TimeUnit.SECONDS))
                        val ready = Wire.Message(Wire.STREAM_READY, 0, 19, 2, 1, -1,
                            Wire.obj("ok" to true, "incarnation" to identity.incarnation).toString().toByteArray())
                        assertFalse(sender.ready(ready))
                        assertFalse(sender.isReady(1))
                        assertNull(sender.pendingReady())
                        release.countDown()
                        if (failWrite) {
                            assertThrows(java.util.concurrent.ExecutionException::class.java) {
                                write.get(2, TimeUnit.SECONDS)
                            }
                            assertNull(sender.pendingReady())
                            assertFalse(sender.isReady(1))
                        } else {
                            write.get(2, TimeUnit.SECONDS)
                            assertTrue(sender.ready(checkNotNull(sender.pendingReady())))
                            assertTrue(sender.isReady(1))
                        }
                    } finally { release.countDown() }
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun terminalFencesPendingConfigWithoutDeliberatelyTruncatingStartedFrame() {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val received = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 4000
                        WireV4.read(socket.inputStream)
                        WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                            Wire.obj("channel" to "audio", "incarnation" to 1), 19))
                        assertEquals(Type.STREAM_CONFIG, WireV4.read(socket.inputStream).type)
                        assertEquals(-1, socket.inputStream.read())
                    }
                }
                SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), 19, 2, "a".repeat(64),
                    writeFrame = { output, message ->
                        if (message.type == Type.STREAM_CONFIG) {
                            started.countDown()
                            check(release.await(3, TimeUnit.SECONDS))
                        }
                        WireV4.write(output, message)
                    }).use { sender ->
                    sender.attach()
                    val writing = CompletableFuture.runAsync {
                        sender.configure(1, Wire.obj("codec" to "raw"))
                    }
                    try {
                        assertTrue(started.await(2, TimeUnit.SECONDS))
                        val terminal = sender.terminateAudio(SenderV4Lane.AudioUnavailable("AUDIO_FAILED", "mapping"),
                            AudioTrackFailure("AUDIO_FAILED", "peer mapping", 1, 1))
                        assertTrue(terminal.changed)
                        assertNull("pre-READY failure has no legal positive issuer identity", terminal.identity)
                        assertFalse(sender.isReady(1))
                        release.countDown()
                        assertThrows(java.util.concurrent.ExecutionException::class.java) {
                            writing.get(3, TimeUnit.SECONDS)
                        }
                        assertFalse(sender.ready(Wire.Message(Wire.STREAM_READY, 0, 19, 2, 1, -1,
                            Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray())))
                        assertThrows(SenderV4Lane.AudioUnavailable::class.java) { sender.attach() }
                    } finally { release.countDown() }
                }
                received.get(3, TimeUnit.SECONDS)
            }
        }

    @Test fun bothPermanentMediaHelloRejectionsAreAudioLocalNotProtocolFailures() {
            for (code in listOf("AUDIO_FAILED", "TIMEOUT")) {
                ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                    val peer = CompletableFuture.runAsync {
                        server.accept().use { socket ->
                            WireV4.read(socket.inputStream)
                            WireV4.write(socket.outputStream, Message.json(Type.ERROR,
                                Wire.obj("code" to code, "message" to "audio unavailable", "fatal" to true), 19))
                        }
                    }
                    SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), 19, 2, "a".repeat(64)).use { sender ->
                        val failure = assertThrows(SenderV4Lane.AudioUnavailable::class.java) { sender.attach() }
                        assertEquals(code, failure.code)
                        assertFalse(isV4ProtocolFailure(failure))
                    }
                    peer.get(3, TimeUnit.SECONDS)
                }
            }
        }

    @Test fun peerTerminalHasNoEchoOrSessionAbortAndVideoKeepsWriting() {
            val configs = LinkedBlockingQueue<Message>()
            val frames = LinkedBlockingQueue<Message>()
            val unavailable = LinkedBlockingQueue<String>()
            val failure = LinkedBlockingQueue<Exception>()
            val videoConfigWritten = CountDownLatch(1)
            val finishVideoConfig = CountDownLatch(1)
            val keyRequested = CountDownLatch(1)
            val sockets = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
            ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
                val peers = java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<Void>>()
                val accept = CompletableFuture.runAsync {
                    repeat(2) {
                        val socket = server.accept()
                        sockets.add(socket)
                        peers.add(CompletableFuture.runAsync {
                            socket.use {
                                socket.soTimeout = 5000
                                val hello = WireV4.read(socket.inputStream)
                                val channel = hello.json().getString("channel")
                                WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                                    Wire.obj("channel" to channel, "incarnation" to hello.json().getInt("incarnation")), 19))
                                configs.add(WireV4.read(socket.inputStream))
                                if (channel == "video") repeat(2) { frames.add(WireV4.read(socket.inputStream)) }
                                assertEquals(-1, socket.inputStream.read())
                            }
                        })
                    }
                }
                val budget = MediaBudget(true)
                try {
                    SenderV4Tracks(19, ReceiverTarget("127.0.0.1", server.localPort), "a".repeat(64),
                        budget, true, true, requestKeyFrame = { keyRequested.countDown() }, onFailure = { failure.add(it) },
                        onTrackUnavailable = { unavailable.add(it) }).use { tracks ->
                        val states = SenderV4Tracks::class.java.getDeclaredField("tracks")
                            .apply { isAccessible = true }.get(tracks) as Map<*, *>
                        val videoState = checkNotNull(states[1])
                        val transport = videoState.javaClass.getDeclaredField("transport")
                            .apply { isAccessible = true }.get(videoState) as SenderV4Lane
                        val writeFrame: (java.io.OutputStream, Message) -> Unit = { output, message ->
                            WireV4.write(output, message)
                            if (message.type == Type.STREAM_CONFIG) {
                                videoConfigWritten.countDown()
                                check(finishVideoConfig.await(3, TimeUnit.SECONDS))
                            }
                        }
                        SenderV4Lane::class.java.getDeclaredField("writeFrame")
                            .apply { isAccessible = true }.set(transport, writeFrame)
                        tracks.config(1, 1, Wire.obj("codec" to "h264"))
                        tracks.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
                        tracks.start()
                        val pending = listOf(checkNotNull(configs.poll(3, TimeUnit.SECONDS)),
                            checkNotNull(configs.poll(3, TimeUnit.SECONDS)))
                        val video = pending.single { it.track == 1 }
                        val audio = pending.single { it.track == 2 }
                        try {
                            assertTrue(videoConfigWritten.await(2, TimeUnit.SECONDS))
                            assertEquals(1L, keyRequested.count)
                            assertFalse(tracks.ready(Wire.Message(Wire.STREAM_READY, 0, 19, 1, 1, -1,
                                Wire.obj("ok" to true, "incarnation" to video.json().getInt("incarnation")).toString().toByteArray())))
                            assertEquals("Early READY must not request a key before CONFIG completes", 1L, keyRequested.count)
                        } finally {
                            finishVideoConfig.countDown()
                        }
                        assertTrue("Replayed READY must request a key", keyRequested.await(3, TimeUnit.SECONDS))
                        fun frame(key: Boolean) = Wire.Message(Wire.VIDEO_FRAME, if (key) 1 else 0, 19, 1, 1,
                            System.nanoTime() / 1000, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41))
                        tracks.packet(frame(true))
                        val key = checkNotNull(frames.poll(3, TimeUnit.SECONDS))
                        for (state in listOf("stream-recovery-key", "stream-recovery-complete"))
                            tracks.status(Wire.control(Wire.STATUS, 19, Wire.obj("state" to state,
                                "track" to 1, "generation" to 1, "incarnation" to 1, "keyPtsUs" to key.ptsUs.toString())))
                        val error = AudioTrackFailure("AUDIO_FAILED", "unverified mapping", 1,
                            audio.json().getInt("incarnation")).message(19)
                        val incoming = Wire.Message(Wire.ERROR, 0, 19, 0, 0, -1, error.payload)
                        assertTrue(tracks.unavailable(incoming))
                        assertFalse(tracks.unavailable(incoming))
                        assertNotNull(unavailable.poll(2, TimeUnit.SECONDS))
                        assertNull("peer failure must never be echoed", budget.pollLane(0, 1))
                        assertTrue(failure.isEmpty())
                        assertTrue(tracks.isActive(1))
                        tracks.packet(frame(false))
                        assertEquals(Type.VIDEO_FRAME, checkNotNull(frames.poll(3, TimeUnit.SECONDS)).type)
                    }
                    accept.get(3, TimeUnit.SECONDS)
                    peers.forEach { it.get(3, TimeUnit.SECONDS) }
                } finally { sockets.forEach { it.close() } }
            }
    }
}
