package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ReceiverOptions
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.V4Fixtures
import org.screencopy.receiver.protocol.Wire
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SetupTraceIntegrationTest {
    private fun records(connection: JSONObject): List<JSONObject> =
        connection.getJSONArray("records").let { array -> (0 until array.length()).map(array::getJSONObject) }
    private fun latest(): JSONObject = SetupTraces.snapshot().getJSONArray("connections").let {
        it.getJSONObject(it.length() - 1)
    }

    @Test(timeout = 10000) fun realPreadmissionReaderAndWriterRetroResolveSetupPingWithoutPrearm() {
        val pongWritten = CountDownLatch(1)
        val acceptWritten = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            bindAddress = InetAddress.getLoopbackAddress(),
            controlObservedForTests = { message, boundary ->
                if (boundary == "WRITTEN") when (message.type) {
                    Type.PONG -> pongWritten.countDown()
                    Type.SESSION_ACCEPT -> acceptWritten.countDown()
                    else -> Unit
                }
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                peer.soTimeout = 3000
                Wire.write(peer.outputStream, Message.json(Type.HELLO, V4Fixtures.hello("sender", "PrivateName")))
                assertEquals(Type.HELLO, V4Fixtures.readControl(peer).type)
                Wire.write(peer.outputStream, Message.json(Type.PING, JSONObject().put("nonce", 132)))
                assertEquals(Type.PONG, V4Fixtures.readControl(peer).type)
                assertTrue(pongWritten.await(3, TimeUnit.SECONDS))
                val before = latest()
                assertEquals("OPEN", before.getString("terminal"))
                assertFalse(before.getBoolean("requestKnown"))
                assertTrue(records(before).all { it.isNull("sessionMatchesRequest") })
                val request = JSONObject(
                    """{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250),
                    videoEnabled = true, audioEnabled = false)
                val session = 6843910567891234L
                Wire.write(peer.outputStream, Message.json(Type.SESSION_REQUEST, request, session))
                val response = V4Fixtures.readControl(peer)
                assertEquals(response.json().toString(), Type.SESSION_ACCEPT, response.type)
                assertTrue(acceptWritten.await(3, TimeUnit.SECONDS))
                val after = latest()
                assertEquals(before.getLong("connection"), after.getLong("connection"))
                assertEquals("ACCEPT_WRITTEN", after.getString("terminal"))
                val all = records(after)
                assertTrue(all.filter { it.getInt("type") == Type.PING.number ||
                    it.getInt("type") == Type.PONG.number }.all {
                    it.getBoolean("sessionIsZero") && !it.getBoolean("sessionMatchesRequest")
                })
                val accept = all.single { it.getInt("type") == Type.SESSION_ACCEPT.number &&
                    it.getString("stage") == "WIRE_COMPLETE" }
                assertTrue(accept.getBoolean("sessionMatchesRequest"))
                assertFalse(accept.getBoolean("sessionIsZero"))
                val stages = all.filter { it.getLong("frame") == accept.getLong("frame") }
                    .map { it.getString("stage") }
                assertEquals(listOf("ENQUEUE_BEGIN", "ENQUEUE_COMPLETE", "WIRE_BEGIN", "WIRE_COMPLETE"), stages)
                assertFalse(after.toString().contains(session.toString()))
                assertFalse(after.toString().contains("PrivateName"))
            }
        }
    }

    @Test(timeout = 10000) fun concurrentOrdinaryTelemetryAndTrackQueuesKeepCorrelationAndWriteReturnBoundary() {
        val trace = SetupTraces.open(System.nanoTime()) as SetupTraces.Connection
        trace.received(Message.json(Type.SESSION_REQUEST, JSONObject(), 77))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val otherWrites = CountDownLatch(3)
        val acceptWritten = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        Socket().use { socket ->
            val writer = ControlWriter(socket, {
                if (it.type == Type.SESSION_ACCEPT) acceptWritten.countDown()
                else if (it.type != Type.HELLO) otherWrites.countDown()
            }, { fail(it) }, writeFrame = { _, message ->
                if (message.type == Type.HELLO) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
            }, setupTrace = trace)
            try {
                writer.offer(Message.json(Type.HELLO, JSONObject()))
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                val ordinary = pool.submit { writer.offer(Message.json(Type.PING, JSONObject(), 88)) }
                val telemetry = pool.submit {
                    writer.offerTelemetry(Message.json(Type.STATUS, JSONObject().put("secret", "private-payload"), 77))
                }
                ordinary.get(3, TimeUnit.SECONDS)
                telemetry.get(3, TimeUnit.SECONDS)
                assertTrue(writer.offerTrack(1, Message.json(Type.STREAM_READY, JSONObject(), 77, 1, 1), { true }))
                val pending = records(trace.json())
                assertTrue(pending.none { it.getString("stage") == "WIRE_COMPLETE" })
                assertTrue(trace.json().getBoolean("inProgress"))
                release.countDown()
                assertTrue(otherWrites.await(3, TimeUnit.SECONDS))
                writer.offer(Message.json(Type.SESSION_ACCEPT, JSONObject(), 77))
                assertTrue(acceptWritten.await(3, TimeUnit.SECONDS))
                writer.close()
                val all = records(trace.json())
                for (type in listOf(Type.HELLO, Type.PING, Type.STATUS, Type.STREAM_READY, Type.SESSION_ACCEPT)) {
                    val frame = all.filter { it.getInt("type") == type.number }
                    assertEquals(1, frame.map { it.getLong("frame") }.distinct().size)
                    assertEquals(setOf("ENQUEUE_BEGIN", "ENQUEUE_COMPLETE", "WIRE_BEGIN", "WIRE_COMPLETE"),
                        frame.map { it.getString("stage") }.toSet())
                }
                assertFalse(all.single { it.getInt("type") == Type.PING.number &&
                    it.getString("stage") == "WIRE_COMPLETE" }.getBoolean("sessionMatchesRequest"))
                assertFalse(trace.json().toString().contains("private-payload"))
            } finally { release.countDown(); writer.close(); pool.shutdownNow() }
        }
    }

    @Test(timeout = 10000) fun actualWireFailureAndDirectTransactionAreNotConfusedWithLaterCallbackFailure() {
        for (failWire in listOf(true, false)) {
            val trace = SetupTraces.open(System.nanoTime()) as SetupTraces.Connection
            val failed = CountDownLatch(1)
            Socket().use { socket ->
                val writer = ControlWriter(socket, {}, { failed.countDown() }, writeFrame = { _, _ ->
                    if (failWire) throw IOException("private-token-address-path")
                }, setupTrace = trace, afterFrameWrite = { _, _ ->
                    if (!failWire) throw IOException("private-callback-error")
                })
                try {
                    assertTrue(writer.offerTerminalTransaction(Type.ERROR, null,
                        System.nanoTime() / 1_000_000 + 2000,
                        { Message.json(Type.ERROR, JSONObject().put("fatal", true)) }))
                    assertTrue(failed.await(3, TimeUnit.SECONDS))
                    writer.close()
                    val snapshot = trace.json()
                    assertEquals(if (failWire) "WRITE_FAILED" else "ERROR_WRITTEN", snapshot.getString("terminal"))
                    val all = records(snapshot)
                    assertEquals(listOf("DIRECT_WRITE", "WIRE_BEGIN", if (failWire) "WIRE_FAILED" else "WIRE_COMPLETE"),
                        all.map { it.getString("stage") })
                    assertEquals(1, all.map { it.getLong("frame") }.distinct().size)
                    assertFalse(snapshot.toString().contains("private-"))
                } finally { writer.close() }
            }
        }
    }

    @Test(timeout = 10000) fun invalidAndIncompleteFramesHaveExplicitUntypedReadFailures() {
        val readFailure = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            onDiscoveryDiagnostic = { if (it.contains("UNOWNED_CONNECTION_FAILURE")) readFailure.countDown() })
            .use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                    peer.outputStream.write(byteArrayOf(0x53, 0x43))
                    peer.shutdownOutput()
                    assertTrue(readFailure.await(3, TimeUnit.SECONDS))
                    val failure = records(latest()).single { it.getString("stage") == "READ_FAILED" }
                    assertTrue(failure.isNull("type"))
                    assertTrue(failure.isNull("sessionIsZero"))
                    assertEquals("EOF_OR_TRUNCATED", failure.getString("failure"))
                }
            }
    }

    @Test(timeout = 10000) fun postWireReadCallbackFailureDoesNotInventReadFailure() {
        val clockCalls = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            v4ControlTimeForTests = {
                if (clockCalls.incrementAndGet() == 2) throw IOException("modeled post-read callback failure")
                System.nanoTime()
            }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                    peer.soTimeout = 3000
                    Wire.write(peer.outputStream, Message.json(Type.HELLO, V4Fixtures.hello("sender", "Phone")))
                    val response = V4Fixtures.readControl(peer)
                    assertEquals(Type.ERROR, response.type)
                    assertEquals("modeled post-read callback failure", response.json().getString("message"))
                    val snapshot = latest()
                    val all = records(snapshot)
                    assertEquals(Type.HELLO.number, all.single {
                        it.getString("stage") == "READ_COMPLETE"
                    }.getInt("type"))
                    assertTrue(all.none { it.getString("stage") == "READ_FAILED" })
                    val local = all.single { it.getString("stage") == "SETUP_FAILED" }
                    assertEquals("LOCAL", local.getString("direction"))
                    assertEquals("IO", local.getString("failure"))
                    assertFalse(snapshot.toString().contains("modeled post-read callback failure"))
                }
            }
    }

    @Test fun boundedRetentionTruncationPrivacyAndTerminalSurviveSaturation() {
        repeat(SetupTraces.CONNECTIONS + 2) {
            val trace = SetupTraces.open(System.nanoTime() - 9_000_000_000_000_000_000L) as SetupTraces.Connection
            repeat(SetupTraces.RECORDS + 7) {
                trace.setupFailed(java.io.EOFException("sensitive-secret-192.0.2.1"))
            }
            trace.received(Message.json(Type.SESSION_REQUEST, JSONObject().put("token", "do-not-export"), 934532178901234L))
            trace.finish(SetupTrace.Terminal.CONNECTION_CLOSED)
            trace.received(Message.json(Type.PING, JSONObject()))
        }
        val snapshot = SetupTraces.snapshot()
        val connections = snapshot.getJSONArray("connections")
        assertEquals(SetupTraces.CONNECTIONS, connections.length())
        repeat(connections.length()) {
            val connection = connections.getJSONObject(it)
            assertEquals(SetupTraces.RECORDS, records(connection).size)
            assertEquals(8, connection.getInt("droppedRecords"))
            assertTrue(connection.getBoolean("truncated"))
            assertFalse(connection.getBoolean("inProgress"))
            assertEquals(0, connection.getInt("pendingRecords"))
            assertEquals("CONNECTION_CLOSED", connection.getString("terminal"))
        }
        val json = snapshot.toString()
        assertFalse(json.contains("sensitive"))
        assertFalse(json.contains("192.0.2.1"))
        assertFalse(json.contains("do-not-export"))
        assertFalse(json.contains("934532178901234"))
        val bytes = json.toByteArray(Charsets.UTF_8).size
        assertTrue(bytes < SetupTraceProvider.MAX_SNAPSHOT_BYTES)
        println("SETUP_TRACE_SATURATED_JSON_BYTES=$bytes EVENTS=${SetupTraces.CONNECTIONS * SetupTraces.RECORDS}")
    }
}
