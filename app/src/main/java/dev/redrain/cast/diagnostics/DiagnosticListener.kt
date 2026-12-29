package dev.redrain.cast.diagnostics

import android.content.Context
import dev.redrain.cast.LocalNetworkPermission
import dev.redrain.cast.SharingSettings
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal fun writeDiagnosticResponse(response: JSONObject, protocol: DiagnosticProtocol,
                                     allowed: () -> Boolean, write: (ByteArray) -> Unit): Boolean {
    if (!protocol.beforeWrite(response)) return false
    val bytes = (response.toString() + "\n").toByteArray(Charsets.UTF_8)
    if (!allowed()) return false
    write(bytes)
    return protocol.beforeWrite(response)
}

/** Separate plain TCP sockets and budgets; never uses a casting executor, timer or socket. */
internal class DiagnosticListener(
    private val recorder: DiagnosticRecorder, private val identity: DiagnosticIdentity,
    private val collectorClosed: () -> Unit = {},
    private val accessAllowed: () -> Boolean = { true },
    private val accessRevoked: () -> Unit = {},
    private val discoveryPort: Int? = null,
    armRegistry: DiagnosticArmRegistry? = null,
    private val protocolClock: () -> Long = System::nanoTime,
    private val listenerFactory: () -> ServerSocket = { ServerSocket() },
    private val shutdownTimeoutMs: Long = 1000
) : AutoCloseable {
    constructor(context: Context, recorder: DiagnosticRecorder,
        identity: DiagnosticIdentity = DiagnosticIdentity.android(context), accessRevoked: () -> Unit) :
        this(recorder, identity, accessAllowed = {
            LocalNetworkPermission.granted(context.applicationContext)
        }, accessRevoked = accessRevoked, discoveryPort = DiagnosticEndpointResponder.PORT)
    private val closed = AtomicBoolean()
    private val ready = AtomicBoolean()
    private val pending = AtomicInteger()
    private val connected = AtomicBoolean()
    private val registry = armRegistry ?: if (recorder === RemoteDiagnostics.recorder) DiagnosticAccess.arms
        else DiagnosticArmRegistry(recorder)
    private class Peer(val transport: Socket) { val reason = AtomicReference<String?>(null) }
    private val sockets = ConcurrentHashMap<Socket, Peer>()
    private val workers = Executors.newFixedThreadPool(3)
    private val timer = Executors.newScheduledThreadPool(2)
    private val listeners = mutableListOf<ServerSocket>()
    private val acceptLock = Object()
    private var activeAccepts = 0
    // A socket can leave accept before it acquires the admission lock.
    private val pendingAdmission = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Socket, Boolean>())
    private val acceptCloseFailure = AtomicReference<java.io.IOException?>()
    private var cleanupComplete = false
    private var executorsStopped = false
    private val endpointResponders = mutableMapOf<InetAddress, DiagnosticEndpointResponder>()
    internal val endpointDiscoveryPort: Int? get() =
        endpointResponders.values.firstOrNull()?.localPort?.takeIf { it > 0 }
    val discoveryStatus: String get() = identity.endpoints.joinToString(", ") {
        "${it.address.hostAddress}: ${if ((endpointResponders[it.address]?.localPort ?: -1) > 0) "available" else "unavailable"}"
    } + " (UDP 27184)"
    val endpoint: String
    val discovery: org.screencopy.receiver.protocol.DiagnosticDiscovery?
        get() {
            val listener = listeners.firstOrNull() ?: return null
            val port = listener.localPort
            return if (port in 1..65535 && ready.get() && !closed.get() &&
                listeners.all { !it.isClosed && it.isBound } && allowed())
                org.screencopy.receiver.protocol.DiagnosticDiscovery(port, 2) else null
        }
    fun discoveryFor(address: InetAddress) = if (identity.endpoints.any { it.address == address }) discovery else null
    val collectorConnected: Boolean get() = connected.get()
    private fun allowed() = accessAllowed() && identity.valid()

    init {
        try {
            require(identity.endpoints.isNotEmpty())
            for (binding in identity.endpoints) {
                val listener = listenerFactory()
                listeners.add(listener)
                listener.bind(InetSocketAddress(binding.address, listeners.first().localPort.coerceAtLeast(0)), 3)
                if (discoveryPort != null) {
                    try {
                        endpointResponders[binding.address] = DiagnosticEndpointResponder(
                            binding.address, discoveryPort, { discovery }, vpn = binding.vpn)
                    } catch (e: java.io.IOException) {
                        android.util.Log.w("RemoteDiagnostics", "Unicast diagnostic discovery unavailable", e)
                    }
                }
            }
            endpoint = identity.endpoints.joinToString(", ") { "${it.address.hostAddress}:${listeners.first().localPort}" }
            ready.set(true)
            timer.scheduleWithFixedDelay({
                if (!closed.get()) {
                    if (allowed()) {
                        recorder.tick()
                        registry.tick()
                    } else accessRevoked()
                }
            }, 100, 100, TimeUnit.MILLISECONDS)
            listeners.forEach { listener ->
                Thread({ accept(listener) }, "remote-diagnostics-accept").apply { isDaemon = true; start() }
            }
        } catch (e: Exception) {
            workers.shutdownNow(); timer.shutdownNow()
            listeners.forEach { try { it.close() } catch (_: java.io.IOException) {} }
            endpointResponders.values.forEach { it.close() }
            identity.close()
            throw e
        }
    }

    private fun accept(listener: ServerSocket) {
        while (true) {
            val started = synchronized(acceptLock) {
                if (closed.get()) false else { activeAccepts++; true }
            }
            if (!started) return
            var transport: Socket? = null
            var failed = false
            try {
                transport = listener.accept()
            } catch (_: java.io.IOException) {
                failed = !closed.get()
            } finally {
                synchronized(acceptLock) {
                    transport?.let {
                        if (closed.get()) {
                            try { it.close() } catch (e: java.io.IOException) {
                                acceptCloseFailure.compareAndSet(null, e)
                            }
                        } else pendingAdmission.add(it)
                    }
                    activeAccepts--
                    acceptLock.notifyAll()
                }
            }
            if (failed) {
                try { revokeNetwork() } catch (e: IllegalStateException) {
                    android.util.Log.e("RemoteDiagnostics", "Diagnostic listener cleanup incomplete", e)
                } finally { accessRevoked() }
                return
            }
            transport?.let {
                try { admit(it) } finally { synchronized(acceptLock) { pendingAdmission.remove(it) } }
            }
        }
    }

    internal fun admit(transport: Socket) {
        val admitted = synchronized(this) {
            if (closed.get()) false
            else if (pending.incrementAndGet() > 2) {
                pending.decrementAndGet()
                false
            } else {
                sockets[transport] = Peer(transport)
                true
            }
        }
        if (!admitted) {
            try { transport.close() } catch (_: java.io.IOException) {}
            return
        }
        try { workers.execute { serve(transport) } }
        catch (_: java.util.concurrent.RejectedExecutionException) {
            pending.decrementAndGet()
            closePeer(transport)
        }
    }
    private fun closePeer(socket: Socket) {
        try { socket.close() } catch (_: java.io.IOException) {}
        finally { synchronized(this) { sockets.remove(socket) } }
    }

    private fun deadline(socket: Socket, ms: Long, reason: String? = null,
                         protocol: DiagnosticProtocol? = null): ScheduledFuture<*> {
        val ownership = protocol?.ownership()
        return timer.schedule({
            val peer = sockets[socket]
            if (reason != null) peer?.reason?.compareAndSet(null, reason)
            try { peer?.transport?.close() } catch (_: java.io.IOException) {}
            if (reason != null && !closed.get()) protocol?.disconnected(ownership, reason)
        }, ms, TimeUnit.MILLISECONDS)
    }

    private fun serve(socket: Socket) {
        var acquired = false
        var pendingReleased = false
        var watchdog: ScheduledFuture<*>? = null
        var protocol: DiagnosticProtocol? = null
        try {
            socket.soTimeout = 5000
            socket.sendBufferSize = 16384
            watchdog = deadline(socket, 5000)
            val current = DiagnosticProtocol(recorder, clock = protocolClock, acquire = {
                val accepted = !closed.get() && allowed() && connected.compareAndSet(false, true)
                if (accepted) acquired = true
                accepted
            }, registry = registry, livePermitted = { !closed.get() && allowed() }).also { protocol = it }
            while (!closed.get()) {
                val bytes = DiagnosticProtocol.readLine(socket.inputStream) ?: break
                if (!allowed()) { accessRevoked(); break }
                val response = try { current.handle(bytes) } catch (e: IllegalArgumentException) {
                    break
                } catch (_: DiagnosticDeliveryExhausted) {
                    break
                }
                if (current.ready && !pendingReleased) {
                    watchdog.cancel(false)
                    pending.decrementAndGet(); pendingReleased = true
                    socket.soTimeout = 0
                }
                val writeDeadline = deadline(socket, 2000, if (acquired) "slow_client" else null, current)
                try {
                    if (!writeDiagnosticResponse(response, current, { !closed.get() && allowed() }) {
                            socket.outputStream.write(it)
                            socket.outputStream.flush()
                        }) break
                } finally { writeDeadline.cancel(false) }
                if (current.closing) break
            }
        } catch (_: java.io.IOException) {
            // A peer disconnect is expected and cannot affect casting.
        } catch (e: Exception) {
            if (!closed.get()) android.util.Log.e("RemoteDiagnostics", "Diagnostic listener failure", e)
            if (acquired && !closed.get()) protocol?.disconnected(protocol?.ownership(), "internal_error")
        } finally {
            watchdog?.cancel(false)
            if (!pendingReleased) pending.decrementAndGet()
            try {
                protocol?.closeLiveRecords()
                if (acquired) {
                    if (!closed.get()) protocol?.disconnected(protocol?.ownership(),
                        sockets[socket]?.reason?.get() ?: "client_disconnected")
                    connected.set(false)
                    collectorClosed()
                }
            } finally {
                closePeer(socket)
            }
        }
    }

    @Synchronized internal fun initiateNetworkRevocation() {
        if (closed.compareAndSet(false, true)) {
            registry.revoke()
            endpointResponders.values.forEach { it.close() }
            listeners.forEach { try { it.close() } catch (_: java.io.IOException) {} }
            sockets.values.forEach { try { it.transport.close() } catch (_: java.io.IOException) {} }
            sockets.clear()
            synchronized(acceptLock) {
                pendingAdmission.forEach {
                    try { it.close() } catch (e: java.io.IOException) {
                        acceptCloseFailure.compareAndSet(null, e)
                    }
                }
            }
            cleanupComplete = true
        }
        check(cleanupComplete) { "Diagnostic network cleanup incomplete" }
    }

    /** A successful return includes accept exit; timeout is reported and interrupts are preserved. */
    internal fun awaitNetworkRevocation() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownTimeoutMs)
        var interrupted = false
        try {
            synchronized(acceptLock) {
                while (activeAccepts > 0) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) throw IllegalStateException("Diagnostic accept shutdown timed out")
                    try {
                        TimeUnit.NANOSECONDS.timedWait(acceptLock, remaining)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            }
            acceptCloseFailure.get()?.let {
                throw IllegalStateException("Diagnostic accepted socket cleanup failed", it)
            }
        } finally {
            try {
                synchronized(this) {
                    if (!executorsStopped) {
                        // Stop after waiting: the caller may itself be a timer or worker thread.
                        workers.shutdownNow(); timer.shutdownNow()
                        executorsStopped = true
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }

    fun revokeNetwork() {
        initiateNetworkRevocation()
        awaitNetworkRevocation()
    }

    override fun close() {
        revokeNetwork()
        identity.close()
    }
}

/** Runtime access is independent of Activity/overlay lifetime. */
object DiagnosticAccess {
    internal val arms = DiagnosticArmRegistry(RemoteDiagnostics.recorder)
    private val worker = Executors.newSingleThreadExecutor()
    internal fun dispatch(action: () -> Unit) { worker.execute(action) }
    private class DisableObserver(val generation: Long, val callback: () -> Unit)
    private val disableObservers = java.util.concurrent.CopyOnWriteArrayList<DisableObserver>()
    fun onDisabled(generation: Long, observer: () -> Unit): AutoCloseable {
        val registration = DisableObserver(generation, observer)
        disableObservers.add(registration)
        if (!enabled || generation != epoch) observer()
        return AutoCloseable { disableObservers.remove(registration) }
    }
    @Volatile private var listener: DiagnosticListener? = null
    @Volatile var enabled = false
        private set
    @Volatile var state = "Disabled"
        private set
    val discovery: org.screencopy.receiver.protocol.DiagnosticDiscovery?
        get() = if (enabled) listener?.discovery else null
    const val warning = "Anyone who can reach these LAN or VPN endpoints can read bounded diagnostic metadata and start, end or clear diagnostic captures while enabled (or frozen for up to 120 seconds after a capture ends). An explicitly armed cast collects receiver evidence through the sender without a receiver settings change. Traffic is unencrypted and unauthenticated. No media contents or casting controls are exposed. Enable only on trusted networks; disable after use."
    val status: String get() = if (!enabled) state else listener?.let {
        "LAN / VPN TCP endpoints:\n${it.endpoint}\nAccess: no pairing or authentication\n" +
            "Unicast discovery: ${it.discoveryStatus}\n" +
            "Collector: ${if (it.collectorConnected) "connected" else "not connected"}\n" +
            "Capture: ${if (RemoteDiagnostics.recorder.collecting) "collecting" else "inactive/frozen"}"
    } ?: state
    @Volatile private var epoch = 0L
    val consentGeneration: Long get() = epoch

    fun initialize(context: Context) {
        initialize(context) { DiagnosticIdentity.android(context.applicationContext) }
    }

    internal fun initialize(context: Context, identity: () -> DiagnosticIdentity) =
        setEnabled(context, SharingSettings.remoteDiagnosticsAllowed(context), identity = identity)

    fun setEnabled(context: Context, allow: Boolean) {
        setEnabled(context, allow) { DiagnosticIdentity.android(context.applicationContext) }
    }

    internal fun setEnabled(context: Context, allow: Boolean,
        expectedGeneration: Long? = null,
        identity: () -> DiagnosticIdentity) {
        val granted = LocalNetworkPermission.granted(context)
        val next = allow && granted
        var revokedListener: DiagnosticListener? = null
        var observers = emptyList<DisableObserver>()
        val generation = synchronized(this) {
            if (expectedGeneration != null && expectedGeneration != epoch) return
            if (next == enabled) {
                if (allow && !granted) state = "Unavailable: local network permission required"
                return
            }
            ++epoch
            enabled = next
            if (!next) {
                // Gates close synchronously. Socket/key cleanup is independent of the UI/media lanes.
                arms.revoke()
                revokedListener = listener
                revokedListener?.initiateNetworkRevocation()
                observers = disableObservers.toList()
                state = "Disabling diagnostic listeners…"
            } else state = "Starting diagnostic listeners…"
            epoch
        }
        try {
            revokedListener?.awaitNetworkRevocation()
            if (!next) synchronized(this) {
                if (generation == epoch && !enabled) state = "Disabled"
            }
        } catch (e: IllegalStateException) {
            android.util.Log.e("RemoteDiagnostics", "Diagnostic listener cleanup incomplete", e)
            synchronized(this) {
                if (generation == epoch && !enabled) state = "Unavailable: diagnostic network cleanup incomplete"
            }
        }
        if (!next) observers.filter { it in disableObservers }.forEach { it.callback() }
        val application = context.applicationContext
        worker.execute {
            if (generation != epoch) return@execute
            try {
                listener?.close(); listener = null
            } catch (e: IllegalStateException) {
                android.util.Log.e("RemoteDiagnostics", "Diagnostic listener cleanup incomplete", e)
                val failed = synchronized(this) {
                    if (generation == epoch) {
                        enabled = false; state = "Unavailable: diagnostic network cleanup incomplete"
                        true
                    } else false
                }
                if (failed) disableObservers.filter { it.generation == generation }.forEach { it.callback() }
                return@execute
            }
            if (enabled && next && generation == epoch) {
                try {
                    val created = DiagnosticListener(application, RemoteDiagnostics.recorder, identity(), accessRevoked = {
                        setEnabled(application, false, generation) { DiagnosticIdentity.android(application) }
                    })
                    val published = synchronized(this) {
                        if (enabled && generation == epoch) {
                            RemoteDiagnostics.recorder.grantConsent()
                            listener = created; state = "Enabled"
                            android.util.Log.i("RemoteDiagnostics",
                                "event=DIAGNOSTIC_LISTENER_STARTED endpoint=${created.endpoint} version=2 access=lan role=local")
                            true
                        } else false
                    }
                    if (!published) created.close()
                } catch (e: Exception) {
                    android.util.Log.e("RemoteDiagnostics", "Could not enable diagnostic listener", e)
                    val failed = synchronized(this) {
                        if (generation == epoch) {
                            enabled = false; state = "Unavailable: check local network permission and LAN / VPN IPv4 interfaces"
                            true
                        } else false
                    }
                    if (failed) disableObservers.filter { it.generation == generation }.forEach { it.callback() }
                }
            }
        }
    }
}
