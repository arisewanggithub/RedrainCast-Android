package dev.screencopy.sender

import dev.redrain.cast.diagnostics.LiveHelloAdmission
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.Collections

class LiveCastHelloWriteTest {
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val connection = Any()
    private fun ordinary() = JSONObject().put("role", "sender").put("name", "RedrainCast")

    @Test fun diagnosticControlSocketReadDoesNotWaitForLifecycleLockAndCloseRetiresTransferredSocket() {
        val created = Socket()
        var retired: Socket? = null
        val gate = object : LiveCastHelloGate {
            override fun createControlConnection(deadlineNs: Long, candidate: ReceiverTarget) = created
            override fun prepareHello(connection: Socket) {}
            override fun admitHello(connection: Socket) = LiveHelloAdmission.Ordinary
            override fun retireConnection(connection: Socket) { retired = connection }
        }
        val link = ReceiverLink(ReceiverTarget("127.0.0.1", 1), true, gate,
            checkCastBeforeHelloWrite = {})
        val prepare = ReceiverLink::class.java.getDeclaredMethod("prepareControlConnection", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val old = link.liveControlSocket
        prepare.invoke(link, Long.MAX_VALUE)
        assertTrue(old.isClosed)
        assertSame(created, link.liveControlSocket)
        val lock = checkNotNull(ReceiverLink::class.java.getDeclaredField("controlLifecycle")
            .apply { isAccessible = true }.get(link))
        val executor = Executors.newSingleThreadExecutor()
        try {
            synchronized(lock) {
                assertSame(created, executor.submit<Socket> { link.liveControlSocket }.get(2, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
            link.close()
        }
        assertSame(created, retired)
        assertTrue(created.isClosed)
    }

    @Test fun ordinaryControlWritesUseTransferredSocket() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val created = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            server.accept().use { peer ->
                peer.soTimeout = 2000
                val gate = object : LiveCastHelloGate {
                    override fun createControlConnection(deadlineNs: Long, candidate: ReceiverTarget) = created
                    override fun prepareHello(connection: Socket) {}
                    override fun admitHello(connection: Socket) = LiveHelloAdmission.Ordinary
                    override fun retireConnection(connection: Socket) {}
                }

                ReceiverLink(ReceiverTarget("127.0.0.1", server.localPort), true, gate,
                    checkCastBeforeHelloWrite = {}).use { link ->
                    ReceiverLink::class.java.getDeclaredMethod("prepareControlConnection", Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(link, Long.MAX_VALUE)
                    link.send(Wire.control(Wire.HELLO, 0, ordinary()))
                    assertEquals(Wire.HELLO, Wire.read(peer.inputStream).type)
                }
            }
        }
    }

    @Test fun closeDuringControlConstructionRetiresUntransferredSocket() {
        val created = Socket()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = Collections.synchronizedList(mutableListOf<Socket>())
        val gate = object : LiveCastHelloGate {
            override fun createControlConnection(deadlineNs: Long, candidate: ReceiverTarget): Socket {
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
                return created
            }
            override fun prepareHello(connection: Socket) {}
            override fun admitHello(connection: Socket) = LiveHelloAdmission.Ordinary
            override fun retireConnection(connection: Socket) { retired.add(connection) }
        }
        val link = ReceiverLink(ReceiverTarget("127.0.0.1", 1), true, gate,
            checkCastBeforeHelloWrite = {})
        val executor = Executors.newSingleThreadExecutor()
        try {
            val prepare = ReceiverLink::class.java.getDeclaredMethod("prepareControlConnection", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val result = executor.submit<Throwable?> {
                runCatching { prepare.invoke(link, Long.MAX_VALUE) }.exceptionOrNull()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val original = link.liveControlSocket
            link.close()
            release.countDown()
            val error = result.get(2, TimeUnit.SECONDS)
            assertTrue(error is java.lang.reflect.InvocationTargetException && error.cause is SessionCancelledException)
            assertTrue(original.isClosed)
            assertTrue(created.isClosed)
            assertEquals(listOf(original, created), retired)
        } finally {
            release.countDown()
            link.close()
            executor.shutdownNow()
        }
    }

    @Test fun ordinaryAdmissionPreservesBaseWireBytes() {
        val fields = ordinary()
        val expected = ByteArrayOutputStream().also { Wire.write(it, Wire.control(Wire.HELLO, 0, fields)) }
        val actual = ByteArrayOutputStream()
        writeCastHello(connection, fields, {}, { LiveHelloAdmission.Ordinary }) { Wire.write(actual, it) }
        assertArrayEquals(expected.toByteArray(), actual.toByteArray())
    }

    @Test fun offerUsesOnlyFreshConnectionFieldsAndDoesNotMutateBase() {
        val fields = ordinary()
        val bytes = ByteArrayOutputStream()
        writeCastHello(connection, fields, {}, { LiveHelloAdmission.Offered(connection, nonce) }) { Wire.write(bytes, it) }
        val hello = Wire.read(ByteArrayInputStream(bytes.toByteArray())).json()
        assertEquals(nonce, hello.getJSONObject("liveSummary").getString("probeNonce"))
        assertEquals(1, hello.getJSONObject("liveSummary").getInt("version"))
        assertFalse(fields.has("liveSummary"))
        val replacement = ByteArrayOutputStream()
        writeCastHello(Any(), fields, {}, { LiveHelloAdmission.Ordinary }) { Wire.write(replacement, it) }
        assertFalse(Wire.read(ByteArrayInputStream(replacement.toByteArray())).json().has("liveSummary"))
    }

    @Test fun staleMutableOfferCannotLeakIntoReplacementOrdinaryHello() {
        val fields = ordinary().put("liveSummary", JSONObject().put("version", 1).put("probeNonce", nonce))
        val bytes = ByteArrayOutputStream()
        writeCastHello(Any(), fields, {}, { LiveHelloAdmission.Ordinary }) { Wire.write(bytes, it) }
        assertFalse(Wire.read(ByteArrayInputStream(bytes.toByteArray())).json().has("liveSummary"))
        assertEquals(nonce, fields.getJSONObject("liveSummary").getString("probeNonce"))
    }

    @Test fun cancellationAfterPreparationPreventsOrdinaryAdmissionAndAllBytes() {
        val fields = ordinary()
        val bytes = ByteArrayOutputStream()
        var admitted = false
        assertThrows(SessionCancelledException::class.java) {
            writeCastHello(connection, fields, { throw SessionCancelledException() }, {
                admitted = true
                LiveHelloAdmission.Ordinary
            }) { Wire.write(bytes, it) }
        }
        assertFalse(admitted)
        assertEquals(0, bytes.size())
    }

    @Test fun deadlineFailureAndNonviableDecisionWriteNothing() {
        val bytes = ByteArrayOutputStream()
        assertThrows(SocketTimeoutException::class.java) {
            writeCastHello(connection, ordinary(), { throw SocketTimeoutException("TIMEOUT") },
                { LiveHelloAdmission.Offered(connection, nonce) }) { Wire.write(bytes, it) }
        }
        assertThrows(SessionCancelledException::class.java) {
            writeCastHello(connection, ordinary(), {}, { LiveHelloAdmission.CastNotViable }) { Wire.write(bytes, it) }
        }
        assertEquals(0, bytes.size())
    }

    @Test fun admittedOfferCannotBeReplayedOrUsedOnAReplacementConnection() {
        val admission = LiveHelloAdmission.Offered(connection, nonce)
        val first = ByteArrayOutputStream()
        writeCastHello(connection, ordinary(), {}, { admission }) { Wire.write(first, it) }
        assertTrue(Wire.read(ByteArrayInputStream(first.toByteArray())).json().has("liveSummary"))
        for (socket in listOf(connection, Any())) {
            val bytes = ByteArrayOutputStream()
            writeCastHello(socket, ordinary(), {}, { admission }) { Wire.write(bytes, it) }
            assertFalse(Wire.read(ByteArrayInputStream(bytes.toByteArray())).json().has("liveSummary"))
        }
        val wrongConnection = ByteArrayOutputStream()
        writeCastHello(Any(), ordinary(), {}, { LiveHelloAdmission.Offered(connection, nonce) }) {
            Wire.write(wrongConnection, it)
        }
        assertFalse(Wire.read(ByteArrayInputStream(wrongConnection.toByteArray())).json().has("liveSummary"))
    }
}
