package dev.redrain.cast.diagnostics

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface LiveNativeListener : AutoCloseable {
    val identity: Any
    fun isOpen(): Boolean
    fun accept(deadlineNs: Long, current: () -> Boolean): LiveNativeDuplex?
    override fun close()
}

internal interface LiveNativeDuplex : AutoCloseable {
    val identity: Any
    val listenerIdentity: Any?
    val localAddress: Long get() = 0
    val localPort: Int get() = 0
    val remoteAddress: Long get() = 0
    val remotePort: Int get() = 0
    fun isOpen(): Boolean
    /** -1 is actual EOF; zero is an idle bounded slice, not successful frame completion. */
    fun read(target: ByteArray, offset: Int, length: Int, deadlineNs: Long, current: () -> Boolean): Int
    fun write(bytes: ByteArray, offset: Int, length: Int, deadlineNs: Long, current: () -> Boolean): Int
    fun write(bytes: ByteArray, deadlineNs: Long, current: () -> Boolean) {
        var offset = 0
        while (offset < bytes.size) {
            if (!current() || !isOpen() || System.nanoTime() >= deadlineNs)
                throw InterruptedIOException("Diagnostic write expired")
            val written = write(bytes, offset, bytes.size - offset, deadlineNs, current)
            if (written < 0 || written > bytes.size - offset)
                throw InterruptedIOException("Invalid diagnostic write result")
            offset += written
        }
    }
    override fun close()
}

/**
 * Revocation is immediate; an in-flight bounded operation retains the original resource until
 * release. A late close cannot close a newly allocated descriptor with the same numeric fd.
 */
internal class LiveNativeLifetime<T : Any>(private val resource: T, private val cleanup: (T) -> Unit) {
    private val fence = Any()
    private var retired = false
    private var cleaned = false
    private var borrowers = 0

    fun isOpen(): Boolean = synchronized(fence) { !retired }
    fun borrow(): Borrow<T>? = synchronized(fence) {
        if (retired) return@synchronized null
        borrowers++
        Borrow(resource) { release() }
    }

    fun close() {
        val dispose = synchronized(fence) {
            retired = true
            if (borrowers != 0 || cleaned) false else { cleaned = true; true }
        }
        if (dispose) cleanup(resource)
    }

    private fun release() {
        val dispose = synchronized(fence) {
            borrowers--
            if (!retired || borrowers != 0 || cleaned) false else { cleaned = true; true }
        }
        if (dispose) cleanup(resource)
    }

    class Borrow<T : Any> internal constructor(val value: T, private val release: () -> Unit) : AutoCloseable {
        private var released = false
        override fun close() {
            val dispose = synchronized(this) { if (released) false else { released = true; true } }
            if (dispose) release()
        }
    }
}

    internal class LiveNativePublication<T : Any>(private val cleanup: (T) -> Unit) {
        private val fence = Any()
        private var cancelled = false
        private var handedOff = false
        private var handedValue: T? = null
        private var value: T? = null
        fun publish(candidate: T) {
            val rejected = synchronized(fence) {
                if (value === candidate || handedOff && handedValue === candidate) return
                if (cancelled || handedOff || value != null) true else { value = candidate; false }
            }
            if (rejected) cleanup(candidate)
        }
        fun take(): T? = synchronized(fence) {
            if (cancelled || handedOff) return@synchronized null
            value?.also { handedOff = true; handedValue = it; value = null }
        }
        fun cancel() {
            val owned = synchronized(fence) {
                cancelled = true
                if (handedOff) null else value.also { value = null }
            }
            owned?.let(cleanup)
        }
    }

    internal data class LiveControlOwnerStamp(
        val owner: Any, val ownerGeneration: Long, val policyGeneration: Long,
        val cancellationGeneration: Long, val castViable: Boolean,
        val probeOptIn: Boolean, val permitted: Boolean,
    ) {
        fun same(other: LiveControlOwnerStamp) = owner === other.owner &&
            ownerGeneration == other.ownerGeneration && policyGeneration == other.policyGeneration &&
            cancellationGeneration == other.cancellationGeneration && castViable && other.castViable &&
            probeOptIn && other.probeOptIn && permitted && other.permitted
    }

    internal class LiveManagedControlProof private constructor(
        internal val socket: Socket,
        internal val selection: LiveCastNetworkSelection,
        private val origin: LiveControlOwnerStamp,
        private val currentOwner: (Socket) -> LiveControlOwnerStamp?,
    ) {
        @Volatile private var retired = false
        fun current(connection: Any, owner: Any, nowNs: Long): Boolean {
            val state = try { currentOwner(socket) } catch (_: Exception) { null }
            if (retired || connection !== socket || owner !== origin.owner || state == null ||
                !origin.same(state) || !selection.owns(owner) || !selection.current(nowNs) ||
                socket.isClosed || !socket.isConnected) {
                retired = true
                return false
            }
            return true
        }
        fun retire() { retired = true }
        companion object {
            internal fun issue(receipt: Any, current: (Socket) -> LiveControlOwnerStamp?): LiveManagedControlProof? =
                LiveNativeIo.takeControlReceipt(receipt)?.let {
                    LiveManagedControlProof(it.socket, it.selection, it.origin, current)
                }
        }
    }

    internal data class LiveCreatedControl(val socket: Socket, val proof: LiveManagedControlProof)

    internal class LiveNativeListenerBinding private constructor(
        val listener: LiveNativeListener,
        val network: LiveNetworkLease,
        val port: Int,
        val role: LiveListenerRole,
        val generation: Long,
    ) {
        fun current(nowNs: Long) = listener.isOpen() && network.current(nowNs)
        fun claim(owner: Any) = LiveNativeIo.claimListener(listener, owner)
        companion object {
            internal fun issue(listener: LiveNativeListener): LiveNativeListenerBinding? =
                LiveNativeIo.takeListenerReceipt(listener)?.let {
                    LiveNativeListenerBinding(listener, it.network, it.port, it.role, it.generation)
                }
        }
    }

    /** Public APIs only. This object never creates any resource before the shared readiness gate. */
    internal object LiveNativeIo {
        private val resourceGeneration = AtomicLong()
        private val roleFence = Any()
        private data class RoleOwner(val owner: Any, var count: Int)
        private val roles = arrayOfNulls<RoleOwner>(2)
        private val receiptFence = Any()
        private var controlReceipt: Pair<Any, ControlReceipt>? = null
        internal data class ControlReceipt(
            val socket: Socket, val selection: LiveCastNetworkSelection, val origin: LiveControlOwnerStamp,
        )
        internal data class ListenerReceipt(
            val network: LiveNetworkLease, val port: Int, val role: LiveListenerRole, val generation: Long,
        )
        private val worker by lazy {
            ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
                { runnable -> Thread(runnable, "live-native-create").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy())
        }

        internal fun takeControlReceipt(receipt: Any): ControlReceipt? = synchronized(receiptFence) {
            val current = controlReceipt ?: return@synchronized null
            if (current.first !== receipt) return@synchronized null
            controlReceipt = null
            current.second
        }
        internal fun takeListenerReceipt(listener: LiveNativeListener): ListenerReceipt? =
            (listener as? NativeListener)?.takeReceipt()
        internal fun claimListener(listener: LiveNativeListener, owner: Any): Boolean =
            (listener as? NativeListener)?.claim(owner) == true

        fun createControlConnection(
            selection: LiveCastNetworkSelection, origin: LiveControlOwnerStamp, deadlineNs: Long,
            currentConstruction: () -> LiveControlOwnerStamp?,
            currentOwner: (Socket) -> LiveControlOwnerStamp?,
        ): LiveBindingResult<LiveCreatedControl> {
            return create(deadlineNs, {
                selection.current(System.nanoTime()) && selection.owns(origin.owner) &&
                    currentConstruction()?.let { origin.same(it) } == true
            }, { it: LiveCreatedControl -> it.proof.retire(); it.socket.close() }) {
                var socket: Socket? = null
                try {
                    val created = Socket()
                    socket = created
                    created.reuseAddress = false
                    selection.platform.bindControl(created, System.nanoTime())
                    if (!selection.current(System.nanoTime()) || System.nanoTime() >= deadlineNs ||
                        currentConstruction()?.let { origin.same(it) } != true)
                        throw InterruptedIOException("Control construction retired")
                    created.bind(InetSocketAddress(liveInet4(selection.assignment.address), 0))
                    if (created.isConnected || created.reuseAddress ||
                        liveIpv4(created.localAddress) != selection.assignment.address || created.localPort !in 1..65535)
                        throw IOException("Managed control binding is unverified")
                    val receipt = Any()
                    synchronized(receiptFence) {
                        check(controlReceipt == null)
                        controlReceipt = receipt to ControlReceipt(created, selection, origin)
                    }
                    val proof = LiveManagedControlProof.issue(receipt, currentOwner)
                        ?: throw IOException("Missing managed control receipt")
                    LiveCreatedControl(created, proof).also { socket = null }
                } finally { socket?.close() }
            }
        }

        fun bindListener(owner: Any, network: LiveNetworkLease, role: LiveListenerRole, port: Int,
                         listenerGeneration: Long, deadlineNs: Long, current: () -> Boolean,
                         expiryNs: Long): LiveBindingResult<LiveUdpRuntime.BoundListener> {
            val platform = network.platformBinding()
                ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
            return create(deadlineNs, { current() && platform.current(System.nanoTime()) },
                { it: LiveUdpRuntime.BoundListener -> it.ready.retire(); it.listener.close() }) {
                if (port !in 0..65535 || listenerGeneration <= 0)
                    throw IOException("Invalid listener request")
                val index = role.ordinal
                synchronized(roleFence) {
                    val existing = roles[index]
                    if (existing != null && (existing.owner !== owner || existing.count >= 4))
                        throw IOException("Listener owner busy")
                    if (existing == null) roles[index] = RoleOwner(owner, 1) else existing.count++
                }
                var fd: FileDescriptor? = null
                var native: NativeListener? = null
                var transferred = false
                val release: () -> Unit = {
                    synchronized(roleFence) {
                        val currentOwner = roles[index]
                        if (currentOwner != null && currentOwner.owner === owner) {
                            currentOwner.count--
                            if (currentOwner.count == 0) roles[index] = null
                        }
                    }
                }
                try {
                    val allocated = streamDescriptor()
                    fd = allocated
                    platform.bindDescriptor(allocated, System.nanoTime())
                    if (!current() || !platform.current(System.nanoTime()) || System.nanoTime() >= deadlineNs)
                        throw InterruptedIOException("Listener construction retired")
                    Os.bind(allocated, liveInet4(network.assignment.address), port)
                    if (!current() || !platform.current(System.nanoTime()) || System.nanoTime() >= deadlineNs)
                        throw InterruptedIOException("Listener construction retired")
                    Os.listen(allocated, 2)
                    val local = endpoint(Os.getsockname(allocated))
                    if (local.first != network.assignment.address || local.second !in 1..65535 ||
                        (port != 0 && local.second != port)) throw IOException("Listener endpoint changed")
                    val generation = nextGeneration()
                    val listener = NativeListener(allocated, network, local.second, role, generation, release)
                    native = listener
                    fd = null
                    val binding = LiveNativeListenerBinding.issue(listener)
                        ?: throw IOException("Listener receipt unavailable")
                    val ready = ReadyLiveListener.fromNative(binding, System.nanoTime(), expiryNs)
                        ?: throw IOException("Listener expired")
                    transferred = true
                    LiveUdpRuntime.BoundListener(listener, ready)
                } finally {
                    if (!transferred) {
                        if (native != null) native.close()
                        else {
                            try { fd?.let { Os.close(it) } } finally { release() }
                        }
                    }
                }
            }
        }

        fun connect(selection: LiveCastNetworkSelection, address: Long, port: Int, deadlineNs: Long,
                    current: () -> Boolean): LiveBindingResult<LiveNativeDuplex> {
            return create(deadlineNs, { current() && selection.current(System.nanoTime()) },
                { it: LiveNativeDuplex -> it.close() }) {
                if (!selection.network.unicast(address) || port !in 1..65535)
                    throw IOException("Diagnostic endpoint is invalid")
                var fd: FileDescriptor? = null
                try {
                    val allocated = streamDescriptor()
                    fd = allocated
                    selection.platform.bindDescriptor(allocated, System.nanoTime())
                    if (!current() || !selection.current(System.nanoTime()) || System.nanoTime() >= deadlineNs)
                        throw InterruptedIOException("Diagnostic connect retired")
                    Os.bind(allocated, liveInet4(selection.assignment.address), 0)
                    try { Os.connect(allocated, liveInet4(address), port) }
                    catch (error: ErrnoException) {
                        if (error.errno != OsConstants.EINPROGRESS) throw error
                        while (current() && selection.current(System.nanoTime()) && System.nanoTime() < deadlineNs) {
                            if (poll(allocated, OsConstants.POLLOUT, deadlineNs, current, { true })) break
                        }
                    }
                    if (!current() || System.nanoTime() >= deadlineNs) throw InterruptedIOException("Connect expired")
                    // getpeername proves established peer state; writable readiness alone is not success.
                    val remote = endpoint(Os.getpeername(allocated))
                    val local = endpoint(Os.getsockname(allocated))
                    if (remote != (address to port) || local.first != selection.assignment.address)
                        throw IOException("Diagnostic connection is unverified")
                    NativeDuplex(allocated, selection.network, null, local, remote).also { fd = null }
                } finally { fd?.let { Os.close(it) } }
            }
        }

        private fun <T : Any> create(deadlineNs: Long, current: () -> Boolean, cleanup: (T) -> Unit,
                                     construct: () -> T): LiveBindingResult<T> {
            if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
            val publication = LiveNativePublication(cleanup)
            var completed = false
            val future = try {
                if (!current() || System.nanoTime() >= deadlineNs)
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
                worker.submit(Runnable {
                    if (current() && System.nanoTime() < deadlineNs) publication.publish(construct())
                })
            } catch (_: Exception) { return LiveBindingResult.Unavailable(LiveUnavailableReason.BIND_FAILED) }
            try {
                val remaining = Math.subtractExact(deadlineNs, System.nanoTime())
                if (remaining <= 0) throw TimeoutException()
                future.get(remaining, TimeUnit.NANOSECONDS)
                if (!current() || System.nanoTime() >= deadlineNs)
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
                val value = publication.take() ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
                completed = true
                return LiveBindingResult.Ready(value)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            } catch (_: LinkageError) {
                return LiveBindingResult.Unavailable(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
            } catch (_: Exception) {
                return LiveBindingResult.Unavailable(LiveUnavailableReason.BIND_FAILED)
            } finally {
                if (!completed) {
                    publication.cancel()
                    future.cancel(true)
                    (future as? Runnable)?.let { worker.remove(it) }
                }
            }
        }

        private fun nextGeneration(): Long {
            val next = try { resourceGeneration.updateAndGet { Math.incrementExact(it) } }
            catch (_: ArithmeticException) { throw IOException("Native generation exhausted") }
            if (next <= 0) throw IOException("Native generation exhausted")
            return next
        }

        private fun streamDescriptor(): FileDescriptor {
            val descriptor = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
            try {
                Os.fcntlInt(descriptor, OsConstants.F_SETFL,
                    Os.fcntlInt(descriptor, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
                Os.fcntlInt(descriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
                Os.setsockoptInt(descriptor, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 0)
                // Official NDK asm-generic/socket.h SO_REUSEPORT=15; SDK exposes no Os constant/getter.
                // This private fresh descriptor has no mutable external handle; setters fail closed.
                Os.setsockoptInt(descriptor, OsConstants.SOL_SOCKET, 15, 0)
                return descriptor
            } catch (error: Throwable) {
                Os.close(descriptor)
                throw error
            }
        }

        private fun endpoint(address: java.net.SocketAddress): Pair<Long, Int> {
            val inet = address as? InetSocketAddress ?: throw IOException("IPv4 endpoint required")
            return (liveIpv4(inet.address) ?: throw IOException("IPv4 endpoint required")) to inet.port
        }

        private fun poll(fd: FileDescriptor, operation: Int, deadlineNs: Long,
                         current: () -> Boolean, open: () -> Boolean): Boolean {
            if (!current() || !open()) throw InterruptedIOException("Diagnostic owner retired")
            if (System.nanoTime() >= deadlineNs) return false
            val remaining = Math.subtractExact(deadlineNs, System.nanoTime())
            if (remaining <= 0) return false
            val ms = minOf(100L, remaining / 1_000_000 + if (remaining % 1_000_000 == 0L) 0 else 1).toInt()
            val item = StructPollfd().also { it.fd = fd; it.events = operation.toShort() }
            val count = Os.poll(arrayOf(item), maxOf(1, ms))
            if (!current() || !open()) throw InterruptedIOException("Diagnostic owner retired")
            if (System.nanoTime() >= deadlineNs) return false
            if (item.revents.toInt() and OsConstants.POLLERR != 0)
                throw IOException("Diagnostic descriptor error")
            if (operation == OsConstants.POLLOUT && item.revents.toInt() and OsConstants.POLLHUP != 0)
                throw IOException("Diagnostic peer closed")
            return count > 0 && item.revents.toInt() and (operation or OsConstants.POLLHUP) != 0
        }

        private class NativeListener(
            descriptor: FileDescriptor, private val network: LiveNetworkLease, private val port: Int,
            private val role: LiveListenerRole, private val generation: Long, release: () -> Unit,
        ) : LiveNativeListener {
            private val lifetime = LiveNativeLifetime(descriptor) {
                try { Os.close(it) } finally { release() }
            }
            private val accepting = AtomicBoolean()
            private var receiptIssued = false
            @Volatile private var claimedOwner: Any? = null
            override val identity: Any get() = this
            override fun isOpen() = lifetime.isOpen()
            @Synchronized fun takeReceipt(): ListenerReceipt? {
                if (receiptIssued || !isOpen()) return null
                receiptIssued = true
                return ListenerReceipt(network, port, role, generation)
            }
            @Synchronized fun claim(owner: Any): Boolean {
                if (claimedOwner != null || !isOpen()) return false
                claimedOwner = owner
                return true
            }
            override fun accept(deadlineNs: Long, current: () -> Boolean): LiveNativeDuplex? {
                val owner = claimedOwner ?: return null
                if (!accepting.compareAndSet(false, true)) return null
                try {
                    val borrowed = lifetime.borrow() ?: return null
                    try {
                        val valid = { claimedOwner === owner && current() && network.current(System.nanoTime()) }
                        if (!poll(borrowed.value, OsConstants.POLLIN, deadlineNs, valid, lifetime::isOpen)) return null
                        if (!valid() || !isOpen() || System.nanoTime() >= deadlineNs) return null
                        val source = InetSocketAddress(liveInet4(network.assignment.address), 0)
                        val accepted = try { Os.accept(borrowed.value, source) }
                        catch (error: ErrnoException) { if (error.errno == OsConstants.EAGAIN) return null else throw error }
                        var owned = true
                        try {
                            Os.fcntlInt(accepted, OsConstants.F_SETFL,
                                Os.fcntlInt(accepted, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
                            Os.fcntlInt(accepted, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
                            val local = endpoint(Os.getsockname(accepted))
                            val remote = endpoint(Os.getpeername(accepted))
                            if (!valid() || !isOpen() || System.nanoTime() >= deadlineNs ||
                                local != (network.assignment.address to port) ||
                                !network.unicast(remote.first) || remote.second !in 1..65535)
                                throw IOException("Accepted diagnostic endpoint changed")
                            return NativeDuplex(accepted, network, identity, local, remote).also { owned = false }
                        } finally { if (owned) Os.close(accepted) }
                    } finally { borrowed.close() }
                } finally { accepting.set(false) }
            }
            override fun close() { claimedOwner = null; lifetime.close() }
        }

        private class NativeDuplex(
            descriptor: FileDescriptor, private val network: LiveNetworkLease,
            override val listenerIdentity: Any?, local: Pair<Long, Int>, remote: Pair<Long, Int>,
        ) : LiveNativeDuplex {
            private val lifetime = LiveNativeLifetime(descriptor) { Os.close(it) }
            private val reading = AtomicBoolean()
            private val writing = AtomicBoolean()
            override val identity: Any get() = this
            override val localAddress = local.first
            override val localPort = local.second
            override val remoteAddress = remote.first
            override val remotePort = remote.second
            override fun isOpen() = lifetime.isOpen()
            override fun read(target: ByteArray, offset: Int, length: Int, deadlineNs: Long,
                              current: () -> Boolean): Int = transfer(target, offset, length, deadlineNs, current, true)
            override fun write(bytes: ByteArray, offset: Int, length: Int, deadlineNs: Long,
                               current: () -> Boolean): Int = transfer(bytes, offset, length, deadlineNs, current, false)
            private fun transfer(bytes: ByteArray, offset: Int, length: Int, deadlineNs: Long,
                                 current: () -> Boolean, read: Boolean): Int {
                require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
                if (length == 0) return 0
                val operation = if (read) reading else writing
                if (!operation.compareAndSet(false, true)) return 0
                try {
                    val borrowed = lifetime.borrow() ?: throw InterruptedIOException("Diagnostic closed")
                    try {
                        val valid = { current() && network.current(System.nanoTime()) }
                        if (!poll(borrowed.value, if (read) OsConstants.POLLIN else OsConstants.POLLOUT,
                                deadlineNs, valid, lifetime::isOpen)) return 0
                        if (!valid() || !isOpen() || System.nanoTime() >= deadlineNs) return 0
                        val count = try {
                            if (read) Os.read(borrowed.value, bytes, offset, length)
                            else Os.write(borrowed.value, bytes, offset, length)
                        } catch (error: ErrnoException) {
                            if (error.errno == OsConstants.EAGAIN) return 0 else throw error
                        }
                        if (!valid() || !isOpen() || System.nanoTime() >= deadlineNs)
                            throw InterruptedIOException("Diagnostic owner or deadline changed")
                        if (count !in 0..length) throw IOException("Invalid native byte count")
                        return if (read && count == 0) -1 else count
                    } finally { borrowed.close() }
                } finally { operation.set(false) }
            }
            override fun close() { lifetime.close() }
        }
    }
