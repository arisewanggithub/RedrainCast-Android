package dev.redrain.cast.diagnostics

import android.content.Context
import android.util.Log
import dev.redrain.cast.CastState
import dev.redrain.cast.LocalNetworkPermission
import dev.redrain.cast.SendRequests
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.SenderSession
import dev.screencopy.sender.createLiveCastUdpGate
import org.json.JSONObject
import org.screencopy.receiver.net.LiveReceiverCastAccess
import org.screencopy.receiver.net.LiveReceiverCastAdmission
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Composition only: the shared feature gate remains the authority for every native entry. */
internal object LiveSummaryRuntime {
    private val lock = Any()
    private val consent = LiveSummaryConsent(::retireCollection)
    private val probeConsent = LiveCastProbeConsent()
    private val sessions = LiveSenderSessions()
    private val negotiation = LiveOfferNegotiation()
    private val registry = LiveReceiverAdmissionRegistry { System.nanoTime() }
    @Volatile private var permission = false
    @Volatile private var enumerating = false
    @Volatile private var selected: RequestChoice? = null
    @Volatile private var collection: Collection? = null
    @Volatile private var receiverOwner: ReceiverOwner? = null
    @Volatile private var senderOwner: Any? = null
    private var observer: Observer? = null
    private val notifying = AtomicBoolean()
    private val commands = AtomicInteger()
    @Volatile private var collectionCleanup = false
    private val policy = LiveNetworkPolicy { handle ->
        enumerating || selected?.let { !it.retired && it.network.networkHandle == handle } == true ||
            collection?.let { !it.retired && it.network.handle.id == handle } == true
    }
    private val worker by lazy {
        // 32 exact receiver retirements, two cleanups, one notification, two commands and readiness.
        ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(40),
            { task -> Thread(task, "live-summary-runtime").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy())
    }
    private val coordinator by lazy {
        LiveSenderCaptureCoordinator(RemoteDiagnostics.recorder, sessions,
            { collection?.valid() == true }, onCaptureState = { event ->
                val active = collection
                if (active?.displayFence?.update(event) == true) changed()
            })
    }

    private class RequestChoice(
        val request: SendRequests.Request, val token: LiveCastProbeConsent.Selection,
        val network: LiveCastNetworkSelection, val cache: LiveAndroidNetwork
    ) {
        @Volatile var retired = false
        @Volatile var sender: SenderSession? = null
        @Volatile var owner: Any? = null
    }
    private class Collection(val epoch: Long, val network: LiveNetworkLease, val cache: LiveAndroidNetwork,
                             val onError: (Exception) -> Unit) {
        @Volatile var retired = false
        @Volatile var collectorBinding: LiveUdpRuntime.BoundListener? = null
        @Volatile var collector: LiveCollectorListener? = null
        @Volatile var discovery: LiveUdpRuntime.LiveUdpService? = null
        val readinessQueued = AtomicBoolean()
        val failureReported = AtomicBoolean()
        val displayFence = LiveCaptureDisplayFence(consent, epoch) { senderOwner }
        fun valid() = !retired && collection === this && permission && LiveSummaryFeature.available &&
            consent.allowed(epoch) && network.current(System.nanoTime())
    }
    private class ReceiverOwner(val owner: Any, val current: () -> Boolean) {
        @Volatile var stopped = false
        @Volatile var retiring = false
        @Volatile var started = false
        @Volatile var capture: Collection? = null
        @Volatile var binding: LiveUdpRuntime.BoundListener? = null
        @Volatile var lane: LiveReceiverLane? = null
        @Volatile var offer: LiveUdpRuntime.LiveUdpService? = null
        val controls = arrayOfNulls<ReceiverControl>(32)
        fun valid() = !stopped && !retiring && receiverOwner === this && started && current() &&
            capture?.valid() == true
    }
    private class Observer(val owner: Any, val callback: () -> Unit)

    fun choices(context: Context): List<LiveNetworkChoice> {
        if (!LiveSummaryFeature.available) return emptyList()
        permission = LocalNetworkPermission.granted(context)
        if (!permission) { permissionChanged(context); return emptyList() }
        val cache = network(context) ?: return emptyList()
        if (selected != null || collection != null || collectionCleanup) return cache.availableChoices()
        // Enumeration is an explicit UI operation, never permission to bind or route a socket.
        synchronized(lock) {
            if (enumerating) return emptyList()
            enumerating = true
        }
        return try {
            ready(cache.refresh())
            cache.availableChoices()
        } finally { enumerating = false }
    }

    fun selectRequest(context: Context, id: Long, target: ReceiverTarget, networkHandle: Long,
                      acknowledgedRisk: Boolean) {
        if (!LiveSummaryFeature.available) throw DiagnosticError("STATE_UNAVAILABLE")
        if (!acknowledgedRisk || !LocalNetworkPermission.granted(context))
            throw DiagnosticError("PERMISSION_REQUIRED")
        val request = CastState.requests.snapshot()?.takeIf {
            it.id == id && !it.adopted && it.target == target
        } ?: throw DiagnosticError("SESSION_ENDED")
        val cache = network(context) ?: throw DiagnosticError("STATE_UNAVAILABLE")
        val lease = cache.currentLeases().singleOrNull { it.handle.id == networkHandle &&
            it.current(System.nanoTime()) } ?: throw DiagnosticError("STATE_UNAVAILABLE")
        val proof = LiveCastNetworkSelection.issue(lease) ?: throw DiagnosticError("STATE_UNAVAILABLE")
        synchronized(lock) {
            if (selected != null || CastState.requests.snapshot() != request) {
                proof.retire()
                throw DiagnosticError("BUSY")
            }
            probeConsent.select(target, acknowledgedRisk)
            val token = probeConsent.capture(target) ?: run {
                proof.retire()
                throw DiagnosticError("STATE_UNAVAILABLE")
            }
            permission = true
            selected = RequestChoice(request, token, proof, cache)
        }
    }

    fun configureSender(context: Context, sender: SenderSession, request: SendRequests.Request,
                        onError: (Exception) -> Unit) {
        if (!LiveSummaryFeature.available) return
        permissionChanged(context)
        val choice = synchronized(lock) {
            selected?.takeIf { !it.retired && it.sender == null && request.adopted &&
                it.request.id == request.id && it.request.target == request.target &&
                it.request.settings == request.settings && CastState.requests.snapshot() == request
            }?.also { it.sender = sender }
        } ?: return
        fun permitted() = !choice.retired && selected === choice && permission &&
            choice.network.current(System.nanoTime()) &&
            probeConsent.allowed(choice.token, request.target)
        try {
            val events = (LiveAndroidNetwork.android(context.applicationContext, policy)
                as? LiveBindingResult.Ready)?.value?.second ?: throw DiagnosticError("STATE_UNAVAILABLE")
            ready(events.start())
            if (!permitted()) throw DiagnosticError("STATE_UNAVAILABLE")
            sender.configureLive(sessions, { target, owner, host ->
                if (!permitted() || target != request.target) null
                else {
                    choice.owner = owner
                    senderOwner = owner
                    createLiveCastUdpGate(target, owner, true, host, choice.cache,
                        selectedNetwork = choice.network, unavailable = {
                            if (!choice.retired && selected === choice)
                                report(onError, DiagnosticError("STATE_UNAVAILABLE"))
                        })
                }
            }, { choice.request.id }, probeOptIn = { permitted() }, permitted = { permitted() })
        } catch (error: Exception) {
            finishRequest(request.id, sender)
            report(onError, error)
        }
    }

    fun finishRequest(id: Long, sender: SenderSession? = null) {
        val old = synchronized(lock) {
            selected?.takeIf { it.request.id == id && (sender == null || it.sender === sender) }?.also {
                it.retired = true
                it.network.retire() // Routing of an already handed-off cast is never changed.
                selected = null
                probeConsent.revoke()
                if (senderOwner === it.owner) {
                    senderOwner = null
                    collection?.let { active -> consent.collecting(active.epoch, false) }
                }
            }
        } ?: return
        old.owner?.let(sessions::retireOwner)
        changed()
    }

    fun receiver(context: Context, owner: Any, current: () -> Boolean): LiveReceiverCastAccess? {
        if (!LiveSummaryFeature.available) return null
        permissionChanged(context)
        val state = synchronized(lock) {
            receiverOwner?.let {
                return if (it.owner === owner && !it.stopped && !it.retiring) access(it) else null
            }
            ReceiverOwner(owner, current).also { receiverOwner = it }
        }
        return access(state)
    }

    private fun access(state: ReceiverOwner) = object : LiveReceiverCastAccess {
        override fun accepted(socket: Socket, owner: Any, acceptedNs: Long): LiveReceiverCastAccess.Control? {
            val capture = state.capture ?: return null
            if (!state.valid() || state.binding == null || !capture.valid()) return null
            // Host invokes after accept, outside its locks. Socket endpoint access may query the
            // kernel here; no refresh/inspector/Binder call occurs on this or later HELLO callbacks.
            val endpoint = (capture.cache.receiverEndpoint(socket, owner, acceptedNs)
                as? LiveBindingResult.Ready)?.value ?: return null
            if (endpoint.network !== capture.network) return null
            val control = synchronized(negotiation.fence) {
                if (!state.valid()) return null
                val index = state.controls.indexOfFirst { it == null }
                if (index < 0) return null
                val accepted = negotiation.accept(endpoint.tuple) ?: return null
                ReceiverControl(state, capture, endpoint, accepted).also { state.controls[index] = it }
            }
            return control
        }
    }

    fun receiverStarted(owner: Any) {
        val state = receiverOwner?.takeIf { it.owner === owner && !it.stopped } ?: return
        state.started = true
        val capture = collection ?: return
        if (!command { startReceiver(state, capture) }) logUnavailable()
    }

    fun receiverStopped(owner: Any) {
        val state = synchronized(lock) {
            receiverOwner?.takeIf { it.owner === owner }?.also {
                it.stopped = true
            }
        } ?: return
        retireReceiver(state)
    }

    fun grantCollection(context: Context, networkHandle: Long, destination: String, retention: String,
                        acknowledgedDelegation: Boolean, acknowledgedRisk: Boolean,
                        onError: (Exception) -> Unit) {
        if (!LiveSummaryFeature.available) {
            report(onError, DiagnosticError("STATE_UNAVAILABLE"))
            return
        }
        if (!LocalNetworkPermission.granted(context)) {
            permissionChanged(context)
            report(onError, DiagnosticError("PERMISSION_REQUIRED"))
            return
        }
        try {
            permission = true
            val cache = network(context) ?: throw DiagnosticError("STATE_UNAVAILABLE")
            val lease = cache.currentLeases().singleOrNull {
                it.handle.id == networkHandle && it.current(System.nanoTime())
            } ?: throw DiagnosticError("STATE_UNAVAILABLE")
            val capture = synchronized(lock) {
                if (collection != null || collectionCleanup) throw DiagnosticError("BUSY")
                val epoch = consent.grant(destination, retention, acknowledgedDelegation, acknowledgedRisk)
                Collection(epoch, lease, cache, onError).also { collection = it }
            }
            changed()
            if (!command {
                try {
                    val events = (LiveAndroidNetwork.android(context.applicationContext, policy)
                        as? LiveBindingResult.Ready)?.value?.second
                        ?: throw DiagnosticError("STATE_UNAVAILABLE")
                    ready(events.start())
                    startCollection(capture)
                }
                catch (error: Exception) {
                    failCollection(capture, error)
                }
            }) {
                revokeCollection(capture.epoch)
                throw DiagnosticError("BUSY")
            }
        } catch (error: Exception) { report(onError, error) }
    }

    fun revokeCollection(epoch: Long? = null) {
        val revoke = synchronized(lock) {
            val current = consent.snapshot() ?: return
            if (epoch != null && epoch != current.epoch) return
            collection?.takeIf { it.epoch == current.epoch }?.retired = true
            true
        }
        if (revoke) consent.revoke()
    }

    fun permissionChanged(context: Context) {
        if (!LiveSummaryFeature.available) return
        permission = LocalNetworkPermission.granted(context)
        if (!permission) {
            selected?.let { finishRequest(it.request.id, it.sender) }
            revokeCollection()
        }
    }

    fun consentSnapshot(): LiveSummaryConsent.Snapshot? = consent.snapshot()

    fun testIdentityDisplay(): String {
        if (collection?.valid() != true) return "Test identity unavailable; collection permission is required."
        val sender = try {
            val cast = sessions.admitted()
            if (sessions.endpoint(cast, System.nanoTime()) == null) throw DiagnosticError("STATE_UNAVAILABLE")
            sessions.identity(cast, RemoteDiagnostics.recorder.clockId).json()
        }
        catch (_: DiagnosticError) { null }
        if (sender != null) return "Current sender test identity (not authentication):\n$sender"
        val state = receiverOwner ?: return "No current test cast identity."
        return synchronized(negotiation.fence) {
            val current = state.controls.filterNotNull().mapNotNull { it.testIdentity() }.singleOrNull()
            current?.let { "Current receiver test identity (not authentication):\n$it" }
                ?: "No unique current test cast identity."
        }
    }

    val display: String
        get() {
            val snapshot = consent.snapshot() ?: return if (DiagnosticAccess.enabled)
                "Live summaries unavailable" else ""
            if (!LiveSummaryFeature.available) return "Live summaries unavailable"
            val active = collection
            return if (active?.valid() != true || active.collector?.ready != true)
                "Live summaries inactive — incomplete evidence"
            else if (snapshot.display.collecting) "Live summaries active — incomplete evidence"
            else "Live summaries inactive — incomplete evidence"
        }

    fun observeDisplay(owner: Any, changed: () -> Unit): AutoCloseable {
        val value = Observer(owner, changed)
        synchronized(lock) { observer = value }
        return AutoCloseable { synchronized(lock) { if (observer === value) observer = null } }
    }

    private fun network(context: Context): LiveAndroidNetwork? =
        (LiveAndroidNetwork.android(context.applicationContext, policy) as? LiveBindingResult.Ready)?.value?.first

    private fun startCollection(capture: Collection) {
        if (!capture.valid()) throw DiagnosticError("PERMISSION_REQUIRED")
        // Refresh only on the diagnostic worker. A changed generation cannot reroute this consent.
        ready(capture.cache.refresh())
        if (!capture.valid()) throw DiagnosticError("STATE_UNAVAILABLE")
        val deadline = Math.addExact(System.nanoTime(), 5_000_000_000L)
        val bound = ready(LiveNativeIo.bindListener(capture, capture.network,
            LiveListenerRole.SENDER_COLLECTOR, 0, capture.epoch, deadline, capture::valid,
            Math.addExact(System.nanoTime(), 120_000_000_000L)))
        capture.collectorBinding = bound
        if (!capture.valid()) throw DiagnosticError("PERMISSION_REQUIRED")
        val engine = coordinator
        capture.collector = LiveCollectorListener(listOf(bound.ready), capture::valid,
            protocol = { acceptedNs, valid -> engine.protocol(acceptedNs, valid, capture::valid) },
            onReady = { collectorReady(capture, bound, deadline) },
            onUnavailable = {
                if (!capture.retired && collection === capture && consent.allowed(capture.epoch))
                    failCollection(capture, DiagnosticError("STATE_UNAVAILABLE"))
            })
    }

    private fun collectorReady(capture: Collection, bound: LiveUdpRuntime.BoundListener, deadline: Long) {
        if (!capture.valid() || !capture.readinessQueued.compareAndSet(false, true)) return
        // Constructor callbacks may precede return. This command runs on the same serial worker
        // after startCollection has published the returned collector; it never guesses readiness.
        if (!submit {
            if (capture.valid()) try { startDiscovery(capture, bound, deadline) }
            catch (error: Exception) { failCollection(capture, error) }
        }) failCollection(capture, DiagnosticError("BUSY"))
    }

    private fun startDiscovery(capture: Collection, bound: LiveUdpRuntime.BoundListener, deadline: Long) {
        if (!capture.valid() || capture.collectorBinding !== bound || capture.collector?.ready != true)
            throw DiagnosticError("STATE_UNAVAILABLE")
        capture.discovery = ready(LiveUdpRuntime.startDiscovery(capture, capture.cache, { assignment ->
            if (capture.valid() && assignment == capture.network.assignment && capture.collector?.ready == true)
                LiveUdpRuntime.DiscoveryOwnerSnapshot(capture, bound.ready, capture.epoch, true, true)
            else null
        }, deadline, { logUnavailable() }))
        receiverOwner?.takeIf { it.started && !it.stopped }?.let { startReceiver(it, capture) }
        changed()
    }

    private fun startReceiver(state: ReceiverOwner, capture: Collection) {
        if (!capture.valid() || state.stopped || state.retiring || receiverOwner !== state ||
            !state.started || !state.current())
            return
        if (state.lane != null) return
        state.capture = capture
        val deadline = Math.addExact(System.nanoTime(), 5_000_000_000L)
        try {
            val bound = ready(LiveNativeIo.bindListener(state, capture.network, LiveListenerRole.RECEIVER_LANE,
                0, capture.epoch, deadline, state::valid,
                Math.addExact(System.nanoTime(), 120_000_000_000L)))
            state.binding = bound
            if (!state.valid()) throw DiagnosticError("STATE_UNAVAILABLE")
            val lane = LiveReceiverLane(registry) { System.nanoTime() }
            state.lane = lane
            if (!lane.start { LiveReceiverLane.BoundListener(bound.listener, bound.ready) })
                throw DiagnosticError("STATE_UNAVAILABLE")
            state.offer = ready(LiveUdpRuntime.startOffer(state, capture.cache, negotiation, { tuple ->
                synchronized(negotiation.fence) {
                    state.controls.firstOrNull { it != null && it.endpoint.tuple.same(tuple) && !it.retired }
                        ?.ownerSnapshot()
                }
            }, { assignment ->
                if (state.valid() && assignment == capture.network.assignment && lane.readyProof != null)
                    LiveUdpRuntime.ReceiverOwnerSnapshot(bound.ready, capture.epoch, true) else null
            }, deadline, { logUnavailable() }))
        } catch (error: Exception) {
            retireReceiver(state)
            throw error
        }
    }

    private class ReceiverControl(
        private val state: ReceiverOwner, private val capture: Collection,
        val endpoint: LiveReceiverEndpointProof, private val accepted: LiveAcceptedConnection
    ) : LiveReceiverCastAccess.Control {
        @Volatile var retired = false
        @Volatile private var sourceOwner: AtomicBoolean? = null
        private var negotiated: LiveNegotiatedCastProof? = null
        private var identity: LivePeerIdentity? = null
        private var admitted: LiveReceiverAdmissionRegistry.OwnerHandle? = null
        private fun valid() = !retired && state.valid() && state.capture === capture &&
            endpoint.current(System.nanoTime())
        fun testIdentity(): JSONObject? {
            val handle = admitted ?: return null
            val peer = identity ?: return null
            return if (valid() && registry.identityCurrent(handle, peer))
                LiveCastIdentity(handle.session, peer).json() else null
        }
        fun ownerSnapshot(): LiveUdpRuntime.ReceiverOwnerSnapshot? =
            state.binding?.takeIf { valid() && state.lane?.readyProof != null }?.let {
                LiveUdpRuntime.ReceiverOwnerSnapshot(it.ready, capture.epoch, true)
            }
        private fun current(now: Long): LiveReceiverFence? {
            val bound = state.binding ?: return null
            return if (valid()) LiveReceiverFence.fromEndpoint(endpoint, bound.ready, capture.epoch, true, now)
            else null
        }
        override fun sealFirstMessage() { negotiation.sealCompleteHello(accepted) }
        override fun finishValidatedHello(payload: ByteArray, hello: JSONObject) {
            synchronized(negotiation.fence) {
                val now = System.nanoTime()
                val current = current(now) ?: return
                val ready = state.binding?.ready ?: return
                negotiated = negotiation.finishValidatedHello(accepted, payload, hello, true, now, current, ready)
                if (negotiated != null) {
                    val offer = hello.getJSONObject("liveSummary")
                    identity = LivePeerIdentity.issue(LiveSummaryWire.identifier(offer.opt("senderClockId")),
                        checkNotNull(LiveUdpCodec.offeredNonce(offer)), RemoteDiagnostics.recorder.clockId)
                }
            }
        }
        override fun helloAcknowledgement(): JSONObject? = synchronized(negotiation.fence) {
            val now = System.nanoTime()
            val current = current(now) ?: return@synchronized null
            val peer = identity ?: return@synchronized null
            negotiated?.acknowledgement(now, current)?.put("identity", peer.json())
        }
        override fun admitted(cast: LiveReceiverCastAdmission) {
            try { synchronized(negotiation.fence) {
                if (!valid() || admitted != null) return
                val ready = state.binding?.ready ?: return
                val listener = state.lane?.readyProof ?: return
                val proof = negotiated ?: return
                val peer = identity ?: return
                if (proof.acknowledgement(System.nanoTime(), current(System.nanoTime()) ?: return) == null)
                    return
                val source = LiveReceiverRecorderProducer(RemoteDiagnostics.recorder,
                    { if (valid() && cast.current()) cast.audio()?.let(::playerLiveAudioSource) else null },
                    { track -> if (valid() && cast.current()) cast.queue(track)?.liveQueueSource() else null })
                val producer = object : LiveReceiverAdmissionRegistry.Producer {
                    override fun reserve(owner: LiveReceiverAdmissionRegistry.AdmittedOwner,
                                         captureOwner: AtomicBoolean): Any {
                        synchronized(negotiation.fence) {
                            if (!valid() || !cast.current()) throw DiagnosticError("SESSION_ENDED")
                            sourceOwner = captureOwner
                        }
                        return source.reserve(owner, captureOwner)
                    }
                    override fun commit(reservation: Any, owner: LiveReceiverAdmissionRegistry.AdmittedOwner,
                                        captureOwner: AtomicBoolean, nowNs: Long):
                        LiveReceiverAdmissionRegistry.Source = synchronized(negotiation.fence) {
                        if (!valid() || !cast.current() || sourceOwner !== captureOwner ||
                            !captureOwner.get() || identity !== peer || owner.identity != peer)
                            throw DiagnosticError("SESSION_ENDED")
                        source.commit(reservation, owner, captureOwner, nowNs)
                    }
                    override fun releaseExact(reservation: Any) = source.releaseExact(reservation)
                }
                admitted = registry.registerAdmitted(LiveReceiverAdmissionRegistry.AdmittedOwner(
                    cast, endpoint.tuple.owner, endpoint.tuple.socket, cast.session, cast.mediaOwnerToken,
                    LiveTrackApplicability(if (cast.videoEnabled) "enabled" else "disabled",
                        if (cast.audioEnabled) "enabled" else "disabled"),
                    { if (valid() && cast.current()) cast.generations()?.map {
                        LiveReceiverAdmissionRegistry.Generation(it.first, it.second)
                    } else null }, producer, listener,
                    LiveReceiverAdmissionRegistry.castProof(ready, proof, listener),
                    peer, { valid() && cast.current() }))
            } } catch (error: Exception) { invalidateDiagnostics(); logUnavailable(error) }
        }
        fun invalidateDiagnostics() {
            synchronized(negotiation.fence) {
                sourceOwner?.set(false)
                identity = null
                negotiated?.retire()
                negotiated = null
                negotiation.retire(accepted)
            }
        }
        override fun retire() {
            val handle = synchronized(negotiation.fence) {
                if (retired) return
                retired = true
                sourceOwner?.set(false)
                identity = null
                negotiated?.retire()
                negotiated = null
                negotiation.retire(accepted)
                admitted.also { admitted = null }
            }
            if (!submit {
                try { handle?.let(registry::revoke) }
                finally {
                    synchronized(negotiation.fence) {
                        for (index in state.controls.indices)
                            if (state.controls[index] === this) state.controls[index] = null
                    }
                }
            }) logUnavailable()
        }
    }

    private fun retireCollection(epoch: Long) {
        val old = synchronized(lock) {
            collection?.takeIf { it.epoch == epoch }?.also {
                it.retired = true
                it.collectorBinding?.ready?.retire()
                it.discovery?.stop(it)
                collectionCleanup = true
                collection = null
            }
        } ?: return
        receiverOwner?.takeIf { it.capture === old }?.let(::retireReceiver)
        // The coordinator invalidates its capture synchronously and dispatches diagnostic cleanup.
        coordinator.revoke()
        if (!submit {
            try {
                old.discovery?.stop(old)
                old.collector?.close()
            } finally {
                try { old.collectorBinding?.listener?.close() }
                finally { collectionCleanup = false }
            }
        }) logUnavailable()
        changed()
    }

    private fun retireReceiver(state: ReceiverOwner) {
        synchronized(negotiation.fence) {
            if (state.stopped) state.controls.filterNotNull().forEach { it.retire() }
            if (state.retiring) return
            state.retiring = true
            state.capture = null
            state.binding?.ready?.retire()
            state.offer?.stop(state)
            // Local consent/listener loss invalidates diagnostic proofs, not admitted cast
            // registration. Only the actual host cast/server retirement revokes its owner handle.
            state.controls.filterNotNull().forEach { it.invalidateDiagnostics() }
        }
        if (!submit {
            try {
                state.offer?.stop(state)
                state.lane?.close()
            } finally {
                try { state.binding?.listener?.close() }
                finally {
                    state.offer = null
                    state.lane = null
                    state.binding = null
                    synchronized(lock) {
                        if (state.stopped && receiverOwner === state) receiverOwner = null
                        state.retiring = false
                    }
                }
            }
        }) logUnavailable()
    }

    private fun changed() {
        if (!LiveSummaryFeature.available || !notifying.compareAndSet(false, true)) return
        if (!submit {
            notifying.set(false)
            val callback = synchronized(lock) { observer }
            try { callback?.callback?.invoke() } catch (error: Exception) { logUnavailable(error) }
        }) { notifying.set(false); logUnavailable() }
    }
    private fun submit(action: () -> Unit): Boolean = try {
        worker.execute { try { action() } catch (error: Exception) { logUnavailable(error) } }
        true
    } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    private fun command(action: () -> Unit): Boolean {
        while (true) {
            val count = commands.get()
            if (count >= 2) return false
            if (commands.compareAndSet(count, count + 1)) break
        }
        if (submit { try { action() } finally { commands.decrementAndGet() } }) return true
        commands.decrementAndGet()
        return false
    }
    private fun <T> ready(value: LiveBindingResult<T>): T = when (value) {
        is LiveBindingResult.Ready -> value.value
        is LiveBindingResult.Unavailable -> throw DiagnosticError("STATE_UNAVAILABLE")
    }
    private fun report(callback: (Exception) -> Unit, error: Exception) {
        logUnavailable(error)
        try { callback(error) } catch (callbackError: Exception) { logUnavailable(callbackError) }
    }
    private fun failCollection(capture: Collection, error: Exception) {
        if (!capture.failureReported.compareAndSet(false, true)) return
        revokeCollection(capture.epoch)
        report(capture.onError, error)
    }
    private fun logUnavailable(error: Exception? = null) {
        if (error == null) Log.w("RemoteDiagnostics", "Live summary unavailable")
        else Log.w("RemoteDiagnostics", "Live summary unavailable", error)
    }
}
