package dev.redrain.cast.diagnostics

import android.content.Context
import dev.redrain.cast.SharingSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.util.ReflectionHelpers
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@ConscryptMode(ConscryptMode.Mode.OFF)
class DiagnosticListenerRuntimeTest {
    private var sequence = 0
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun drainControlWorker() {
        ReflectionHelpers.getField<ExecutorService>(DiagnosticAccess, "worker")
            .submit {}.get(3, TimeUnit.SECONDS)
    }

    private fun enable(): Int {
        DiagnosticAccess.setEnabled(context, true) {
            DiagnosticIdentity(InetAddress.getLoopbackAddress())
        }
        drainControlWorker()
        assertTrue(DiagnosticAccess.enabled)
        return checkNotNull(DiagnosticAccess.discovery).port
    }

    private fun client(port: Int) = Socket().apply {
        soTimeout = 3000
        connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1000)
    }

    private fun command(client: Socket, op: String, args: JSONObject = JSONObject()): JSONObject {
        val request = JSONObject().put("v", 2).put("id", "r${++sequence}").put("op", op).put("args", args)
        client.outputStream.write((request.toString() + "\n").toByteArray(Charsets.UTF_8))
        client.outputStream.flush()
        return JSONObject(String(checkNotNull(DiagnosticProtocol.readLine(client.inputStream)), Charsets.UTF_8))
            .also { assertTrue(it.toString(), it.getBoolean("ok")) }.getJSONObject("result")
    }

    private fun disconnect(client: Socket) {
        client.shutdownOutput()
        // EOF is sent only after the server has released ownership and run its cleanup.
        assertEquals(-1, client.inputStream.read())
    }

    private fun disable() {
        DiagnosticAccess.setEnabled(context, false)
        drainControlWorker()
    }

    @Test fun savedConsentRestoresAndRevokesListener() {
        val preferences = context.getSharedPreferences(SharingSettings.PREFERENCES, Context.MODE_PRIVATE)
        val identity = { DiagnosticIdentity(InetAddress.getLoopbackAddress()) }
        try {
            disable()
            preferences.edit().remove(SharingSettings.ALLOW_REMOTE_DIAGNOSTICS).commit()
            DiagnosticAccess.initialize(context, identity)
            drainControlWorker()
            assertFalse(DiagnosticAccess.enabled)

            preferences.edit().putBoolean(SharingSettings.ALLOW_REMOTE_DIAGNOSTICS, true).commit()
            DiagnosticAccess.initialize(context, identity)
            drainControlWorker()
            val port = checkNotNull(DiagnosticAccess.discovery).port
            client(port).use { socket ->
                command(socket, "HELLO")
                preferences.edit().putBoolean(SharingSettings.ALLOW_REMOTE_DIAGNOSTICS, false).commit()
                DiagnosticAccess.initialize(context, identity)
                assertEquals(-1, socket.inputStream.read())
            }
            drainControlWorker()
            assertFalse(DiagnosticAccess.enabled)
            assertNull(DiagnosticAccess.discovery)
        } finally {
            preferences.edit().remove(SharingSettings.ALLOW_REMOTE_DIAGNOSTICS).commit()
            disable()
        }
    }

    @Test fun productionHelloDisconnectKeepsConsentGenerationAndListenerUntilExplicitDisable() {
        val port = enable()
        val generation = DiagnosticAccess.consentGeneration
        val disabled = AtomicInteger()
        val observer = DiagnosticAccess.onDisabled(generation) { disabled.incrementAndGet() }
        try {
            client(port).use {
                command(it, "HELLO")
                disconnect(it)
            }

            assertTrue(DiagnosticAccess.enabled)
            assertEquals(generation, DiagnosticAccess.consentGeneration)
            assertEquals(0, disabled.get())
            assertEquals(port, checkNotNull(DiagnosticAccess.discovery).port)
            assertFalse(RemoteDiagnostics.recorder.collecting)
            client(port).use {
                command(it, "HELLO")
                assertEquals("idle", command(it, "STATUS").getString("state"))
                DiagnosticAccess.setEnabled(context, false)
                assertEquals(-1, it.inputStream.read())
            }
            assertFalse(DiagnosticAccess.enabled)
            assertNull(DiagnosticAccess.discovery)
            assertEquals(1, disabled.get())
        } finally {
            observer.close()
            disable()
        }
    }

    @Test fun networkChangeRevokesListenerAndClosesCollectorWithoutRebinding() {
        val valid = AtomicBoolean(true)
        val disabled = CountDownLatch(1)
        DiagnosticAccess.setEnabled(context, true) {
            DiagnosticIdentity(InetAddress.getLoopbackAddress(), isValid = valid::get)
        }

        drainControlWorker()
        val port = checkNotNull(DiagnosticAccess.discovery).port
        val observer = DiagnosticAccess.onDisabled(DiagnosticAccess.consentGeneration) { disabled.countDown() }
        try {
            client(port).use {
                command(it, "HELLO")
                Socket().use { probe ->
                    val address = InetAddress.getLoopbackAddress()
                    probe.reserveDistinctSource(address, port)
                    valid.set(false)
                    assertNull(DiagnosticAccess.discovery)
                    assertTrue(disabled.await(3, TimeUnit.SECONDS))
                    assertEquals(-1, it.inputStream.read())
                    drainControlWorker()
                    assertFalse(DiagnosticAccess.enabled)
                    assertNull(DiagnosticAccess.discovery)
                    probe.assertConnectionRefused(address, port)
                }
            }
        } finally {
            observer.close()
            disable()
        }
    }

    @Test fun multipleAddressBindingsSharePortAndAllCloseOnNetworkChange() {
        val first = InetAddress.getByName("127.0.0.1")
        val second = InetAddress.getByName("127.0.0.2")
        val valid = AtomicBoolean(true)
        val revoked = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val owner = java.util.concurrent.atomic.AtomicReference<DiagnosticListener>()
        val identity = DiagnosticIdentity(first, isValid = valid::get, endpoints = listOf(
            DiagnosticIdentity.Endpoint(first, false), DiagnosticIdentity.Endpoint(second, true)))
        val before = diagnosticAcceptThreads()
        DiagnosticListener(DiagnosticRecorder(), identity, collectorClosed = { disconnected.countDown() }, accessRevoked = {
            owner.get()?.revokeNetwork()
            revoked.countDown()
        }).use { server ->
            val diagnostics = ShutdownDiagnostics(server, before)
            owner.set(server)
            val port = checkNotNull(server.discoveryFor(first)).port
            assertEquals(port, checkNotNull(server.discoveryFor(second)).port)
            Socket(first, port).use { it.soTimeout = 3000; command(it, "HELLO") }
            assertTrue(disconnected.await(3, TimeUnit.SECONDS))
            Socket(second, port).use { it.soTimeout = 3000; command(it, "HELLO") }
            Socket().use { firstProbe -> Socket().use { secondProbe ->
                firstProbe.reserveDistinctSource(first, port)
                secondProbe.reserveDistinctSource(second, port)
                valid.set(false)
                assertNull(server.discoveryFor(first))
                assertNull(server.discoveryFor(second))
                assertTrue(revoked.await(3, TimeUnit.SECONDS))
                firstProbe.assertConnectionRefused(first, port, diagnostics)
                secondProbe.assertConnectionRefused(second, port, diagnostics)
            } }
        }
    }

    @Test fun productionCaptureDisconnectRetainsFrozenFetchAndExplicitDisableClearsAndCloses() {
        val port = enable()
        try {
            val id = client(port).use {
                command(it, "HELLO")
                val capture = command(it, "START", JSONObject().put("target",
                    JSONObject().put("nextSession", true))
                    .put("senderFlags", JSONArray(listOf("session"))).put("receiverFlags", JSONArray(listOf("session")))
                    .put("durationMs", 10000).put("samplePeriodMs", 1000)).getString("pairId")
                assertTrue(RemoteDiagnostics.recorder.collecting)
                disconnect(it)
                capture
            }
            assertTrue(DiagnosticAccess.enabled)
            assertFalse(RemoteDiagnostics.recorder.collecting)
            Socket().use { probe ->
                val address = InetAddress.getLoopbackAddress()
                probe.reserveDistinctSource(address, port)
                client(port).use {
                    command(it, "HELLO")
                    val status = command(it, "STATUS")
                    assertEquals("frozen", status.getString("state"))
                    assertEquals(id, status.getString("pairId"))
                    assertEquals("client_disconnected", status.getString("endReason"))
                    val records = command(it, "FETCH", JSONObject().put("pairId", id)
                        .put("afterSenderSeq", "0").put("afterReceiverSeq", "0").put("limit", 32)).getJSONArray("records")
                    assertTrue(records.length() >= 2)
                    assertFalse(RemoteDiagnostics.recorder.collecting)
                    DiagnosticAccess.setEnabled(context, false)
                    assertEquals(-1, it.inputStream.read())
                }
                drainControlWorker()
                assertFalse(DiagnosticAccess.enabled)
                assertNull(DiagnosticAccess.discovery)
                assertEquals("idle", RemoteDiagnostics.recorder.status().getString("state"))
                assertTrue(RemoteDiagnostics.recorder.status().isNull("captureId"))
                probe.assertConnectionRefused(address, port)
            }
        } finally { disable() }
    }

    @Test fun localBindPublishesEndpointOnlyWhileStillEnabled() {
        for (race in listOf("complete", "disabled", "failed")) {
            val binding = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                DiagnosticAccess.setEnabled(context, true) {
                    binding.countDown()
                    check(release.await(5, TimeUnit.SECONDS)) { "Binding was not released" }
                    if (race == "failed") throw java.io.IOException("Synthetic bind failure")
                    DiagnosticIdentity(InetAddress.getLoopbackAddress())
                }
                assertTrue(binding.await(3, TimeUnit.SECONDS))
                assertTrue(DiagnosticAccess.enabled)
                assertNull(DiagnosticAccess.discovery)
                if (race == "disabled") DiagnosticAccess.setEnabled(context, false)
                release.countDown()
                drainControlWorker()
                if (race == "complete") assertNotNull(DiagnosticAccess.discovery)
                else {
                    assertFalse(DiagnosticAccess.enabled)
                    assertNull(DiagnosticAccess.discovery)
                }
            } finally {
                release.countDown()
                disable()
            }
        }
    }

    @Test fun staleDisableDoesNotCloseNewListenerOrNotifyNewObserver() {
        enable()
        val old = ReflectionHelpers.getField<DiagnosticListener>(DiagnosticAccess, "listener")
        old.close()
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val releaseAccept = CountDownLatch(1)
        val accepting = object : ServerSocket() {
            override fun accept(): Socket {
                entered.countDown()
                check(releaseAccept.await(5, TimeUnit.SECONDS))
                throw SocketException("Synthetic accept exit")
            }
            override fun close() { super.close(); closed.countDown() }
        }
        val deferred = DiagnosticListener(DiagnosticRecorder(), DiagnosticIdentity(InetAddress.getLoopbackAddress()),
            listenerFactory = { accepting }, shutdownTimeoutMs = 3000)
        ReflectionHelpers.setField(DiagnosticAccess, "listener", deferred)
        val oldObserverEntered = CountDownLatch(1)
        val releaseObserver = CountDownLatch(1)
        val oldObserver = DiagnosticAccess.onDisabled(DiagnosticAccess.consentGeneration) {
            oldObserverEntered.countDown()
            check(releaseObserver.await(5, TimeUnit.SECONDS))
        }
        val newNotifications = AtomicInteger()
        val newObserver = AtomicReference<AutoCloseable>()
        val caller = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val disabled = caller.submit { DiagnosticAccess.setEnabled(context, false) }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            DiagnosticAccess.setEnabled(context, true) { DiagnosticIdentity(InetAddress.getLoopbackAddress()) }
            newObserver.set(DiagnosticAccess.onDisabled(DiagnosticAccess.consentGeneration) {
                newNotifications.incrementAndGet()
            })
            releaseAccept.countDown()
            assertTrue(oldObserverEntered.await(3, TimeUnit.SECONDS))
            drainControlWorker()
            assertTrue(DiagnosticAccess.enabled)
            assertNotNull(DiagnosticAccess.discovery)
            releaseObserver.countDown()
            disabled.get(3, TimeUnit.SECONDS)
            drainControlWorker()
            assertTrue(DiagnosticAccess.enabled)
            assertNotNull(DiagnosticAccess.discovery)
            assertEquals(0, newNotifications.get())
        } finally {
            releaseAccept.countDown()
            releaseObserver.countDown()
            oldObserver.close()
            newObserver.get()?.close()
            caller.shutdownNow()
            disable()
        }
    }

    @Test fun staleUnpublishedCleanupFailureDoesNotNotifyNewGeneration() {
        val binding = CountDownLatch(1)
        val releaseBinding = CountDownLatch(1)
        val cleanup = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val notifications = AtomicInteger()
        val observer = AtomicReference<AutoCloseable>()
        try {
            DiagnosticAccess.setEnabled(context, true) {
                binding.countDown()
                check(releaseBinding.await(5, TimeUnit.SECONDS))
                DiagnosticIdentity(InetAddress.getLoopbackAddress(), cleanup = {
                    cleanup.countDown()
                    check(releaseCleanup.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("Synthetic cleanup failure")
                })
            }
            assertTrue(binding.await(3, TimeUnit.SECONDS))
            DiagnosticAccess.setEnabled(context, false)
            releaseBinding.countDown()
            assertTrue(cleanup.await(3, TimeUnit.SECONDS))
            DiagnosticAccess.setEnabled(context, true) { DiagnosticIdentity(InetAddress.getLoopbackAddress()) }
            observer.set(DiagnosticAccess.onDisabled(DiagnosticAccess.consentGeneration) {
                notifications.incrementAndGet()
            })
            releaseCleanup.countDown()
            drainControlWorker()
            assertTrue(DiagnosticAccess.enabled)
            assertNotNull(DiagnosticAccess.discovery)
            assertEquals(0, notifications.get())
        } finally {
            releaseBinding.countDown()
            releaseCleanup.countDown()
            observer.get()?.close()
            disable()
        }
    }

    @Test fun startupFailureDoesNotNotifyObserverForNewGeneration() {
        val binding = CountDownLatch(1)
        val releaseBinding = CountDownLatch(1)
        val reenabled = CountDownLatch(1)
        val notifications = AtomicInteger()
        var oldObserver: AutoCloseable? = null
        var newObserver: AutoCloseable? = null
        try {
            DiagnosticAccess.setEnabled(context, true) {
                binding.countDown()
                check(releaseBinding.await(5, TimeUnit.SECONDS))
                throw java.io.IOException("Synthetic startup failure")
            }
            assertTrue(binding.await(3, TimeUnit.SECONDS))
            val generation = DiagnosticAccess.consentGeneration
            oldObserver = DiagnosticAccess.onDisabled(generation) {
                DiagnosticAccess.setEnabled(context, true) { DiagnosticIdentity(InetAddress.getLoopbackAddress()) }
                reenabled.countDown()
            }
            newObserver = DiagnosticAccess.onDisabled(generation + 1) { notifications.incrementAndGet() }
            assertEquals(1, notifications.get())
            notifications.set(0)
            releaseBinding.countDown()
            assertTrue(reenabled.await(3, TimeUnit.SECONDS))
            drainControlWorker()
            assertTrue(DiagnosticAccess.enabled)
            assertNotNull(DiagnosticAccess.discovery)
            assertEquals(0, notifications.get())
        } finally {
            releaseBinding.countDown()
            oldObserver?.close()
            newObserver?.close()
            disable()
        }
    }
}
