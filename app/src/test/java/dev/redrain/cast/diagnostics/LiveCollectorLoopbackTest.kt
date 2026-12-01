package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real ephemeral IPv4 loopback TCP, not Android Os/Network binding or production Ready proof. */
class LiveCollectorLoopbackTest {
    private class JvmDuplex(private val channel: SocketChannel) : LiveNativeDuplex {
        override val identity: Any = this
        override val listenerIdentity: Any? = null
        override fun isOpen() = channel.isOpen
        override fun read(
            target: ByteArray, offset: Int, length: Int, deadlineNs: Long, current: () -> Boolean
        ): Int {
            while (true) {
                checkCurrent(deadlineNs, current)
                val count = channel.read(ByteBuffer.wrap(target, offset, minOf(length, 3)))
                if (count != 0) return count
                await(channel, SelectionKey.OP_READ, deadlineNs, current)
            }
        }
        override fun write(
            bytes: ByteArray, offset: Int, length: Int, deadlineNs: Long, current: () -> Boolean
        ): Int {
            while (true) {
                checkCurrent(deadlineNs, current)
                val count = channel.write(ByteBuffer.wrap(bytes, offset, minOf(length, 3)))
                if (count != 0) return count
                await(channel, SelectionKey.OP_WRITE, deadlineNs, current)
            }
        }
        override fun close() { channel.close() }
    }

    private class Pair(val client: JvmDuplex, val server: JvmDuplex) : AutoCloseable {
        override fun close() {
            try { client.close() } finally { server.close() }
        }
        companion object {
            fun open(): Pair {
                val listener = ServerSocketChannel.open()
                var client: SocketChannel? = null
                var accepted: SocketChannel? = null
                try {
                    listener.configureBlocking(false)
                    val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                    listener.bind(InetSocketAddress(loopback, 0), 1)
                    val deadline = System.nanoTime() + 2_000_000_000L
                    val connection = SocketChannel.open().also { client = it }
                    connection.configureBlocking(false)
                    if (!connection.connect(listener.localAddress)) {
                        while (!connection.finishConnect())
                            await(connection, SelectionKey.OP_CONNECT, deadline) { connection.isOpen }
                    }
                    while (accepted == null) {
                        checkCurrent(deadline) { listener.isOpen }
                        accepted = listener.accept()
                        if (accepted == null)
                            await(listener, SelectionKey.OP_ACCEPT, deadline) { listener.isOpen }
                    }
                    val child = checkNotNull(accepted)
                    child.configureBlocking(false)
                    return Pair(JvmDuplex(connection), JvmDuplex(child))
                } catch (error: Throwable) {
                    try { client?.close() } finally { accepted?.close() }
                    throw error
                } finally {
                    listener.close()
                }
            }
        }
    }

    private class Work : LiveSenderWork {
        private val timer = ScheduledThreadPoolExecutor(1).apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }
        override fun schedule(delayNs: Long, action: () -> Unit): LiveSenderWork.Ticket {
            val task = timer.schedule(action, delayNs, TimeUnit.NANOSECONDS)
            return object : LiveSenderWork.Ticket { override fun cancel() { task.cancel(false) } }
        }
        override fun sample(action: () -> Unit) = throw AssertionError("Unexpected sample")
        override fun lane(action: () -> Unit) = throw AssertionError("Unexpected lane")
        override fun reader(action: () -> Unit) = throw AssertionError("Unexpected reader")
        override fun cleanup(action: () -> Unit) = throw AssertionError("Unexpected cleanup")
        override fun close() {
            timer.shutdownNow()
            assertTrue("Bounded timer cleanup", timer.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    private val noAttach = object : LiveCastAttachment {
        override fun attach(deadlineNs: Long, expected: LiveCastIdentity): LiveCaptureSession =
            throw AssertionError("Unexpected attach")
        override fun enqueueFinalSample(capture: LiveCaptureSession) = throw AssertionError("Unexpected sample")
        override fun enqueueReceiverStop(capture: LiveCaptureSession) = throw AssertionError("Unexpected STOP")
        override fun detached(capture: LiveCaptureSession) {}
    }

    @Test(timeout = 10_000) fun ephemeralCollectorLfResponsesAndEofRetireOnlyTheirConnection() {
        val worker = Executors.newSingleThreadExecutor()
        Pair.open().use { pair ->
            try {
                val completed = AtomicInteger()
                val task = worker.submit {
                    val valid = { pair.server.isOpen() }
                    LiveCollectorNativeSession(pair.server,
                        LiveCollectorProtocol("clock", noAttach, valid), valid, System::nanoTime,
                        {}, { completed.incrementAndGet() }).run()
                }
                val deadline = System.nanoTime() + 3_000_000_000L
                val hello = request("hello", "HELLO", JSONObject().put("liveSummary", true))
                pair.client.write(hello + request("1", "PING"), deadline) { pair.client.isOpen() }
                assertEquals("HELLO", JSONObject(String(readLf(pair.client, deadline), Charsets.UTF_8)).getString("op"))
                val ping = JSONObject(String(readLf(pair.client, deadline), Charsets.UTF_8))
                assertTrue(ping.getJSONObject("result").getBoolean("alive"))
                pair.client.close()
                task.get(3, TimeUnit.SECONDS)
                assertFalse(pair.server.isOpen())
                assertEquals(1, completed.get())
                Pair.open().use { successor ->
                    pair.server.close()
                    val until = System.nanoTime() + 1_000_000_000L
                    successor.client.write(byteArrayOf(42), until) { successor.client.isOpen() }
                    val byte = ByteArray(1)
                    assertEquals(1, successor.server.read(byte, 0, 1, until) { successor.server.isOpen() })
                    assertEquals(42.toByte(), byte[0])
                }
            } finally {
                worker.shutdownNow()
            }
        }
        assertTrue("Bounded reader cleanup", worker.awaitTermination(2, TimeUnit.SECONDS))
    }

    @Test(timeout = 10_000) fun ephemeralSenderHandshakeAndLengthFramesRejectActualPartialEof() {
        val worker = Executors.newSingleThreadExecutor()
        Pair.open().use { pair ->
            Work().use { work ->
                val lane = LiveNativeSenderLane(pair.client, work, System::nanoTime) { pair.client.isOpen() }
                try {
                    val ack = LiveSummaryWire.encodeHandshake(1, 9, JSONObject().put("role", "diagnostic-live")
                        .put("version", 1).put("state", "reserved").put("pairId", "pair").put("captureEpoch", "1"))
                    val ready = LiveSummaryWire.encodeLengthFrame(JSONObject().put("v", 1).put("type", "READY")
                        .put("session", "9").put("pairId", "pair").put("captureEpoch", "1")
                        .put("captureId", "receiver").put("clockId", "receiver_clock").put("leaseMs", 60000)
                        .put("bootstrap", JSONObject().put("kind", "late_attach").put("attachedNs", "1")
                            .put("tracks", JSONObject.NULL).put("trackApplicability",
                                LiveTrackApplicability("enabled", "disabled").json())))
                    val deadline = System.nanoTime() + 3_000_000_000L
                    val task = worker.submit {
                        try {
                            pair.server.write(ack + ready + byteArrayOf(0, 0, 0, 5, 123), deadline) {
                                pair.server.isOpen()
                            }
                        } finally { pair.server.close() }
                    }
                    assertEquals("reserved", LiveSummaryWire.decodeHandshake(lane.readHandshake(deadline), 9)
                        .payload.getString("state"))
                    val value = LiveSummaryWire.decodeLengthFrame(lane.readFrame(deadline))
                    val mask = LiveSummaryWire.validateReady(value,
                        LiveSummaryWire.Binding("pair", 1, 9, "receiver", "receiver_clock", "receiver"))
                    assertEquals("enabled", mask.video)
                    try { lane.readFrame(deadline); fail("Declared payload is incomplete at EOF") }
                    catch (_: IOException) {}
                    task.get(3, TimeUnit.SECONDS)
                } finally {
                    lane.close()
                    worker.shutdownNow()
                }
            }
        }
        assertTrue("Bounded writer cleanup", worker.awaitTermination(2, TimeUnit.SECONDS))
    }

    private fun request(id: String, op: String, args: JSONObject = JSONObject()) =
        (JSONObject().put("v", 2).put("id", id).put("op", op).put("args", args).toString() + "\n")
            .toByteArray(Charsets.UTF_8)

    private fun readLf(duplex: LiveNativeDuplex, deadline: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val byte = ByteArray(1)
        while (output.size() <= 16_384) {
            val count = duplex.read(byte, 0, 1, deadline) { duplex.isOpen() }
            if (count < 0) throw IOException("Unexpected response EOF")
            if (count == 0) continue
            if (byte[0] == 10.toByte()) return output.toByteArray()
            output.write(byte[0].toInt() and 255)
        }
        throw IOException("Oversized response")
    }

    private companion object {
        fun checkCurrent(deadline: Long, current: () -> Boolean) {
            if (!current() || System.nanoTime() >= deadline)
                throw InterruptedIOException("Loopback deadline or cancellation")
        }
        fun await(channel: SelectableChannel, operation: Int, deadline: Long, current: () -> Boolean) {
            Selector.open().use { selector ->
                channel.register(selector, operation)
                while (true) {
                    checkCurrent(deadline, current)
                    val remaining = deadline - System.nanoTime()
                    if (selector.select(maxOf(1L, minOf(100L, remaining / 1_000_000L))) > 0) return
                }
            }
        }
    }
}
