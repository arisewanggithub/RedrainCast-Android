package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import org.screencopy.receiver.protocol.ProtocolException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SenderV4LaneTest {
    private val session = 19L
    private val token = "a".repeat(64)
    private fun server() = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private fun ack(hello: Message) = Message.json(Type.HELLO,
        Wire.obj("channel" to hello.json().getString("channel"),
            "incarnation" to hello.json().getInt("incarnation")), session)
    private fun ready(track: Int, incarnation: Int, generation: Int) =
        Wire.Message(Wire.STREAM_READY, 0, session, track, generation, -1,
            Wire.obj("ok" to true, "incarnation" to incarnation).toString().toByteArray())

    @Test fun stoppedAdmissionRejectsDirectAttachWithoutOpeningSocket() {
        server().use { server ->
            server.soTimeout = 200
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token).use { lane ->
                lane.stopAttachments()
                assertThrows(SenderV4Lane.StopCancelled::class.java) { lane.attach() }
                assertThrows(SocketTimeoutException::class.java) { server.accept() }
                assertNull(lane.activeIncarnation)
            }
        }
    }

    @Test fun malformedAckReadBeforeStopRemainsProtocolFailureDuringCancellation() {
        server().use { server ->
            val helloRead = CountDownLatch(1)
            val sendAck = CountDownLatch(1)
            val validating = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val retired = CompletableFuture<Exception>()
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val hello = WireV4.read(socket.inputStream)
                    helloRead.countDown()
                    check(sendAck.await(3, TimeUnit.SECONDS))
                    WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                        Wire.obj("channel" to "audio", "incarnation" to hello.json().getInt("incarnation")), session))
                    assertEquals(-1, socket.inputStream.read())
                }
                server.soTimeout = 200
                assertThrows(SocketTimeoutException::class.java) { server.accept() }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token).use { lane ->
                lane.start(onAttached = { fail("Malformed acknowledgement accepted") },
                    onRetired = { _, error -> retired.complete(error) })
                try {
                    assertTrue(helloRead.await(2, TimeUnit.SECONDS))
                    val current = SenderV4Lane::class.java.getDeclaredField("current").apply { isAccessible = true }
                    val connection = checkNotNull((current.get(lane) as java.util.concurrent.atomic.AtomicReference<*>).get())
                    val identityField = connection.javaClass.getDeclaredField("identity").apply { isAccessible = true }
                    val identity = org.mockito.Mockito.spy(identityField.get(connection) as org.screencopy.receiver.protocol.LaneV4)
                    org.mockito.Mockito.doAnswer {
                        validating.countDown()
                        check(resume.await(3, TimeUnit.SECONDS))
                        it.callRealMethod()
                    }.`when`(identity).requireAcknowledgement(org.mockito.Mockito.any(Message::class.java)
                        ?: Message.json(Type.HELLO, Wire.obj(), session))
                    identityField.set(connection, identity)
                    sendAck.countDown()
                    assertTrue(validating.await(2, TimeUnit.SECONDS))
                    lane.stopAttachments()
                } finally {
                    sendAck.countDown()
                    resume.countDown()
                }
                assertTrue(retired.get(2, TimeUnit.SECONDS) is ProtocolException)
                lane.close()
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun stopCompletesAlreadyStartedHelloButCancelsItsAckAndJoinsOwner() {
        server().use { server ->
            val partial = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val received = CompletableFuture<Message>()
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 2000
                    received.complete(WireV4.read(socket.inputStream))
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token,
                writeFrame = { output, message ->
                    val bytes = java.io.ByteArrayOutputStream().also { WireV4.write(it, message) }.toByteArray()
                    output.write(bytes, 0, bytes.size / 2)
                    output.flush()
                    partial.countDown()
                    check(resume.await(3, TimeUnit.SECONDS))
                    output.write(bytes, bytes.size / 2, bytes.size - bytes.size / 2)
                    output.flush()
                }).use { lane ->
                val pending = CompletableFuture.supplyAsync { lane.attach() }
                try {
                    assertTrue(partial.await(2, TimeUnit.SECONDS))
                    lane.stopAttachments()
                } finally { resume.countDown() }
                val failure = assertThrows(ExecutionException::class.java) { pending.get(2, TimeUnit.SECONDS) }
                assertTrue(failure.cause is SenderV4Lane.StopCancelled)
                assertEquals(Type.HELLO, received.get(2, TimeUnit.SECONDS).type)
                lane.close()
                assertNull(lane.activeIncarnation)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun boundedJoinFailureRetainsStartedHelloAndReportsCleanupFailure() {
        server().use { server ->
            val partial = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    assertEquals(Type.HELLO, WireV4.read(socket.inputStream).type)
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token,
                writeFrame = { output, message ->
                    val bytes = java.io.ByteArrayOutputStream().also { WireV4.write(it, message) }.toByteArray()
                    output.write(bytes, 0, 1)
                    output.flush()
                    partial.countDown()
                    check(resume.await(3, TimeUnit.SECONDS))
                    output.write(bytes, 1, bytes.size - 1)
                    output.flush()
                }).use { lane ->
                val pending = CompletableFuture.supplyAsync { lane.attach() }
                try {
                    assertTrue(partial.await(2, TimeUnit.SECONDS))
                    val error = assertThrows(IOException::class.java) {
                        lane.close(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100))
                    }
                    assertTrue(error.message!!.contains("ownership retained"))
                    assertFalse(pending.isDone)
                } finally { resume.countDown() }
                assertThrows(ExecutionException::class.java) { pending.get(2, TimeUnit.SECONDS) }
                lane.close()
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun malformedAcknowledgementIsFatalAndNotRetried() {
        server().use { server ->
            server.soTimeout = 400
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val hello = WireV4.read(socket.inputStream)
                    WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                        Wire.obj("channel" to "audio", "incarnation" to hello.json().getInt("incarnation")), session))
                }
                assertThrows(SocketTimeoutException::class.java) { server.accept() }
            }
            val failed = CompletableFuture<Exception>()
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token,
                retryMinMillis = 1, retryMaxMillis = 10).use { lane ->
                lane.start(onAttached = { fail("Malformed acknowledgement accepted") },
                    onRetired = { _, error -> failed.complete(error) })
                assertTrue(failed.get(3, TimeUnit.SECONDS) is ProtocolException)
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun onlyValidProtocolErrorOnReplacementIsProvisional() {
        data class Case(val previous: Int, val responseSession: Long, val code: String,
                        val detail: String, val fatal: Boolean, val provisional: Boolean, val extra: Boolean = false)
        val retired = "Unknown or retired media session"
        val cases = listOf(
            Case(1, session, "PROTOCOL", retired, true, true),
            Case(0, session, "PROTOCOL", retired, true, false),
            Case(1, session + 1, "PROTOCOL", retired, true, false),
            Case(1, session, "PROTOCOL", "Invalid media token", true, true),
            Case(1, session, "INTERNAL", retired, true, false),
            Case(1, session, "PROTOCOL", retired, false, false),
            Case(1, session, "PROTOCOL", "x".repeat(2049), true, false),
            Case(1, session, "PROTOCOL", retired, true, false, extra = true)
        )
        for (case in cases) for (track in 1..2) server().use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    WireV4.read(socket.inputStream)
                    val body = Wire.obj("code" to case.code, "message" to case.detail, "fatal" to case.fatal)
                    if (case.extra) body.put("track", 1)
                    WireV4.write(socket.outputStream, Message.json(Type.ERROR, body, case.responseSession))
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, track, token,
                initialIncarnation = case.previous).use { lane ->
                val error = assertThrows(Exception::class.java) { lane.attach() }
                if (case.provisional) {
                    assertTrue(error is MediaAdmissionRejection)
                    val outcome = SessionOutcome()
                    assertTrue(outcome.record(error, SessionOutcome.Origin.RECEIVER_WRITE))
                    assertEquals("PROTOCOL", outcome.terminal(session, false).json().getString("code"))
                    val stopped = SessionOutcome()
                    stopped.requestStop()
                    assertTrue(stopped.record(error, SessionOutcome.Origin.RECEIVER_WRITE))
                    assertSame(error, stopped.failure)
                }
                else assertTrue(error is ProtocolException)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun blockedAudioAcknowledgementDoesNotDelayVideoAndStopClosesOnlyThatLane() {
        server().use { server ->
            val audioEntered = CountDownLatch(1)
            val audioClosed = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { audio ->
                    val audioHello = WireV4.read(audio.inputStream)
                    assertEquals("audio", audioHello.json().getString("channel"))
                    audioEntered.countDown()
                    server.accept().use { video ->
                        val hello = WireV4.read(video.inputStream)
                        WireV4.write(video.outputStream, ack(hello))
                        val config = WireV4.read(video.inputStream)
                        assertEquals(7L, config.generation)
                        assertEquals(1, config.json().getInt("incarnation"))
                        assertEquals(-1, audio.inputStream.read())
                        audioClosed.countDown()
                        assertEquals(-1, video.inputStream.read())
                    }
                }
            }
            val target = ReceiverTarget("127.0.0.1", server.localPort)
            SenderV4Lane(target, session, 2, token).use { audio ->
                val pending = CompletableFuture.supplyAsync { audio.attach() }
                assertTrue(audioEntered.await(2, TimeUnit.SECONDS))
                assertThrows(IOException::class.java) { audio.configure(1, Wire.obj("codec" to "raw")) }
                SenderV4Lane(target, session, 1, token).use { video ->
                    assertEquals(1, video.attach().incarnation)
                    video.configure(7, Wire.obj("codec" to "h264"))
                    assertFalse(video.isReady(7))
                    assertTrue(video.ready(ready(1, 1, 7)))
                    audio.close()
                    assertTrue(audioClosed.await(2, TimeUnit.SECONDS))
                    assertTrue(video.isReady(7))
                    assertThrows(ExecutionException::class.java) { pending.get(2, TimeUnit.SECONDS) }
                }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun readyAfterPeerReadsConfigIsDeferredUntilLocalWriteCompletes() {
        server().use { server ->
            val configuration = CompletableFuture<Message>()
            val finishWrite = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val hello = WireV4.read(socket.inputStream)
                    WireV4.write(socket.outputStream, ack(hello))
                    configuration.complete(WireV4.read(socket.inputStream))
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token,
                writeFrame = { output, message ->
                    WireV4.write(output, message)
                    if (message.type == Type.STREAM_CONFIG)
                        check(finishWrite.await(3, TimeUnit.SECONDS))
                }).use { lane ->
                lane.attach()
                val writing = CompletableFuture.runAsync { lane.configure(7, Wire.obj("codec" to "h264")) }
                val message = ready(1, 1, 7)
                try {
                    assertEquals(Type.STREAM_CONFIG, configuration.get(3, TimeUnit.SECONDS).type)
                    assertFalse(lane.ready(message))
                    assertFalse(lane.isReady(7))
                    assertNull(lane.pendingReady())
                } finally {
                    finishWrite.countDown()
                }
                writing.get(3, TimeUnit.SECONDS)
                assertFalse(lane.isReady(7))
                val pending = checkNotNull(lane.pendingReady())
                assertArrayEquals(message.payload, pending.payload)
                assertTrue(lane.ready(pending))
                assertTrue(lane.isReady(7))
                assertNull(lane.pendingReady())
                assertFalse(lane.ready(message))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun lostAcknowledgementRetiresSocketAndRetryUsesHigherIncarnationWithStaleReadyFenced() {
        server().use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { lost ->
                    assertEquals(1, WireV4.read(lost.inputStream).json().getInt("incarnation"))
                    assertEquals(-1, lost.inputStream.read())
                }
                server.accept().use { replacement ->
                    val hello = WireV4.read(replacement.inputStream)
                    assertEquals(2, hello.json().getInt("incarnation"))
                    WireV4.write(replacement.outputStream, ack(hello))
                    assertEquals(7L, WireV4.read(replacement.inputStream).generation)
                    assertEquals(-1, replacement.inputStream.read())
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token, 500).use { lane ->
                assertThrows(SocketTimeoutException::class.java) { lane.attach() }
                assertNull(lane.activeIncarnation)
                assertEquals(2, lane.attach().incarnation)
                lane.configure(7, Wire.obj("codec" to "h264"))
                assertFalse(lane.ready(ready(1, 1, 7)))
                assertFalse(lane.ready(ready(1, 2, 6)))
                assertFalse(lane.isReady(7))
                assertTrue(lane.ready(ready(1, 2, 7)))
                assertFalse(lane.retire(1))
                assertTrue(lane.isReady(7))
                assertTrue(lane.retire(2))
                assertFalse(lane.ready(ready(1, 2, 7)))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun managedLaneRetriesBeyondFixedAttemptLimitThenConfiguresExactNewIdentity() {
        server().use { server ->
            val peer = CompletableFuture.runAsync {
                for (attempt in 1..5) server.accept().use { lost ->
                    assertEquals(attempt, WireV4.read(lost.inputStream).json().getInt("incarnation"))
                }
                server.accept().use { replacement ->
                    val hello = WireV4.read(replacement.inputStream)
                    assertEquals(6, hello.json().getInt("incarnation"))
                    WireV4.write(replacement.outputStream, ack(hello))
                    assertEquals(7L, WireV4.read(replacement.inputStream).generation)
                    assertEquals(-1, replacement.inputStream.read())
                }
            }
            val attached = CountDownLatch(1)
            val retired = AtomicInteger()
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token,
                timeoutMillis = 2000, retryMinMillis = 1, retryMaxMillis = 10).use { lane ->
                lane.start(onAttached = {
                    assertEquals(6, it.incarnation)
                    lane.configure(7, Wire.obj("codec" to "h264"))
                    attached.countDown()
                }, onRetired = { incarnation, _ ->
                    assertEquals(retired.incrementAndGet(), incarnation)
                })
                assertTrue(attached.await(3, TimeUnit.SECONDS))
                assertEquals(5, retired.get())
                assertTrue(lane.ready(ready(1, 6, 7)))
                assertThrows(IOException::class.java) { lane.configure(8, Wire.obj("codec" to "h264")) }
                assertTrue(lane.isReady(7))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun managedLanePausesReconnectsWhileItsNativeSourceIsUnavailable() {
        server().use { server ->
            server.soTimeout = 150
            val sourceReady = java.util.concurrent.atomic.AtomicBoolean(false)
            val sourceReleased = CountDownLatch(1)
            val attached = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                assertTrue(sourceReleased.await(2, TimeUnit.SECONDS))
                server.accept().use { socket ->
                    val hello = WireV4.read(socket.inputStream)
                    WireV4.write(socket.outputStream, ack(hello))
                    attached.await(2, TimeUnit.SECONDS)
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token,
                timeoutMillis = 1000, retryMinMillis = 1, retryMaxMillis = 10).use { lane ->
                lane.start(onAttached = { attached.countDown() }, onRetired = { _, _ -> },
                    canAttach = { sourceReady.get() })
                assertThrows(SocketTimeoutException::class.java) { server.accept() }
                sourceReady.set(true)
                sourceReleased.countDown()
                assertTrue(attached.await(2, TimeUnit.SECONDS))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun queuedConfigHasOneWriterAndMediaRequiresReadyAndFreshKeyWithCapturedReceipt() {
        server().use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    WireV4.write(socket.outputStream, ack(WireV4.read(socket.inputStream)))
                    val config = WireV4.read(socket.inputStream)
                    assertEquals(Type.STREAM_CONFIG, config.type)
                    assertEquals(7L, config.generation)
                    val key = WireV4.read(socket.inputStream)
                    assertEquals(Type.VIDEO_FRAME, key.type)
                    assertEquals(1, key.flags)
                    val delta = WireV4.read(socket.inputStream)
                    assertEquals(Type.VIDEO_FRAME, delta.type)
                    assertEquals(0, delta.flags)
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token).use { lane ->
                val identity = lane.attach()
                val expected = SenderV4Lane.WriteReceipt(1, identity.incarnation, 7)
                assertEquals(expected, lane.send(identity.incarnation, Wire.config(session, 1, 7,
                    Wire.obj("codec" to "h264", "incarnation" to identity.incarnation))))
                val key = Wire.Message(Wire.VIDEO_FRAME, 1, session, 1, 7, 1_000_000,
                    byteArrayOf(0, 0, 0, 1, 0x65, 1))
                val delta = key.copy(flags = 0, pts = 1_020_000)
                assertThrows(IOException::class.java) { lane.send(identity.incarnation, key) }
                assertTrue(lane.ready(ready(1, identity.incarnation, 7)))
                assertThrows(IOException::class.java) { lane.send(identity.incarnation, delta) }
                assertEquals(expected, lane.send(identity.incarnation, key))
                assertEquals(expected, lane.send(identity.incarnation, delta))
                assertTrue(lane.retire(identity.incarnation))
                assertThrows(IOException::class.java) { lane.send(identity.incarnation, delta) }
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }
}
