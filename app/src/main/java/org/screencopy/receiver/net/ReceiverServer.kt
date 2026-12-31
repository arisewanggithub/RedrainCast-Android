package org.screencopy.receiver.net

import android.media.MediaCodecList
import android.net.Network
import dev.redrain.cast.diagnostics.*
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.lifecycle.ResourceSlot
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.PlaybackClock
import org.screencopy.receiver.media.PlaybackException
import org.screencopy.receiver.media.QueueCongestionException
import org.screencopy.receiver.media.QueueLimit
import org.screencopy.receiver.media.QueuePressure
import org.screencopy.receiver.media.AudioRecoveryStatistics
import org.screencopy.receiver.media.AudioOutputPreparationException
import org.screencopy.receiver.media.OutputPreparationDiagnostic
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.TrackWorker
import org.screencopy.receiver.media.TrackStoppedException
import org.screencopy.receiver.media.VideoPlaybackException
import org.screencopy.receiver.media.VideoDiagnostic
import org.screencopy.receiver.media.VideoFormat
import org.screencopy.receiver.media.PlaybackStatisticsInput
import org.screencopy.receiver.media.PlaybackStatisticsSampler
import org.screencopy.receiver.media.PlaybackStatisticsSnapshot
import org.screencopy.receiver.media.ControlStatistics
import org.screencopy.receiver.protocol.*
import org.screencopy.receiver.protocol.array
import org.screencopy.receiver.protocol.boolean
import org.screencopy.receiver.protocol.integer
import org.screencopy.receiver.protocol.protocolRequire
import org.screencopy.receiver.protocol.string
import org.screencopy.receiver.ui.ReceiverScreenEvent
import org.screencopy.receiver.ui.FailureDiagnostic
import org.screencopy.receiver.ui.FailureOrigin
import org.screencopy.receiver.ui.ReceiverOrientationException
import org.screencopy.receiver.ui.VideoPresentation
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal fun orderedReceiverAddresses(addresses: List<InetAddress>): List<String> =
    addresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.sorted() +
        addresses.filterIsInstance<Inet6Address>().mapNotNull { it.hostAddress }.sorted()

internal fun receiverEndpoint(address: String, port: Int): String =
    if (':' in address) "[$address]:$port" else "$address:$port"

internal data class ReceiverDisplayInterface(
    val name: String, val isVirtual: Boolean, val addresses: List<InetAddress>
)

internal data class ReceiverDisplayAddress(
    val address: InetAddress, val interfaceName: String, val network: Network?
) {
    val displayHost: String get() {
        val host = checkNotNull(address.hostAddress)
        return if (address is Inet6Address && address.isLinkLocalAddress) host.substringBefore('%') else host
    }
}

data class ReceiverDisplayNetworks(
    val vpnInterfaces: Set<String> = emptySet(),
    val imsOnlyInterfaces: Set<String> = emptySet(),
    val internetCellularInterfaces: Set<String> = emptySet(),
    val ipv6Addresses: Map<String, List<ReceiverIpv6Address>> = emptyMap(),
    val addressNetworks: Map<String, Network> = emptyMap(),
    val lanInterfaces: Set<String> = emptySet()
)

data class ReceiverIpv6Address(
    val address: Inet6Address, val prefixLength: Int, val scope: Int,
    val temporary: Boolean, val usable: Boolean
)

private val softwareInterfaceName = Regex(
    "^(?:(?:tun|tap|ifb|dummy|veth|virbr|vnet|vboxnet|docker|br-|wg|tailscale|ovnet|ip6tnl|ip6gre|gretap|gre|sit|ip_vti|ip6_vti|clat|v4-).*|br[0-9]+)$",
    RegexOption.IGNORE_CASE
)
private val cellularInterfaceName = Regex("^(?:r_)?rmnet.*|^ccmni.*|^pdp.*|^wwan.*", RegexOption.IGNORE_CASE)

internal fun receiverDisplayAddresses(
    interfaces: List<ReceiverDisplayInterface>, networks: ReceiverDisplayNetworks
): List<String> = receiverDisplayAddressSnapshot(interfaces, networks).map { it.displayHost }

internal fun receiverDisplayAddressSnapshot(
    interfaces: List<ReceiverDisplayInterface>, networks: ReceiverDisplayNetworks
): List<ReceiverDisplayAddress> {
    val selected = interfaces.filter {
        it.name !in networks.vpnInterfaces && it.name !in networks.imsOnlyInterfaces &&
            !softwareInterfaceName.matches(it.name) &&
            (!it.isVirtual || it.name in networks.internetCellularInterfaces || cellularInterfaceName.matches(it.name))
    }.flatMap { iface ->
        val lan = iface.name in networks.lanInterfaces
        val metadata = networks.ipv6Addresses[iface.name].orEmpty()
            .groupBy { it.address }.mapValues { (_, entries) -> entries.distinct().singleOrNull() }
        val stable = iface.addresses.mapNotNull { metadata[it] }.filter {
            !it.temporary && it.usable && !it.address.isLinkLocalAddress &&
                !it.address.isLoopbackAddress && !it.address.isAnyLocalAddress && !it.address.isMulticastAddress
        }
        iface.addresses.filterNot { address ->
            val info = metadata[address]
            (address is Inet6Address && if (lan) !address.isLinkLocalAddress else address.isLinkLocalAddress) ||
                (address is Inet4Address && unusableDisplayIpv4(address)) ||
                (info != null && info.temporary && stable.any { equivalentIpv6Prefix(info, it) })
        }.map { address ->
            ReceiverDisplayAddress(address, iface.name, networks.addressNetworks[
                receiverAddressNetworkKey(iface.name, address)])
        }
    }
    return selected.sortedWith(compareBy<ReceiverDisplayAddress> {
        if (it.address is Inet4Address) 0 else 1
    }.thenBy { it.address.hostAddress })
}

internal fun receiverAddressNetworkKey(interfaceName: String, address: InetAddress): String =
    interfaceName + ":" + address.address.joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun equivalentIpv6Prefix(a: ReceiverIpv6Address, b: ReceiverIpv6Address): Boolean {
    if (a.scope != b.scope || a.prefixLength != b.prefixLength || a.prefixLength !in 1..128) return false
    val first = a.address.address
    val second = b.address.address
    val firstUla = (first[0].toInt() and 0xfe) == 0xfc
    val secondUla = (second[0].toInt() and 0xfe) == 0xfc
    if (firstUla != secondUla) return false
    val bytes = a.prefixLength / 8
    if ((0 until bytes).any { first[it] != second[it] }) return false
    val bits = a.prefixLength % 8
    return bits == 0 || ((first[bytes].toInt() xor second[bytes].toInt()) and (0xff shl (8 - bits))) == 0
}

private fun unusableDisplayIpv4(address: Inet4Address): Boolean {
    val bytes = address.address.map { it.toInt() and 0xff }
    val (a, b, c, d) = bytes
    // RFC 7335 reserves 192.0.0.0/29 for non-routed IPv4 continuity interfaces.
    // The remaining IETF protocol assignments are not usable destinations, except .9 and .10.
    return a == 0 || a == 127 || a >= 224 ||
        (a == 192 && b == 0 && c == 0 && d != 9 && d != 10) ||
        (a == 192 && b == 0 && c == 2) ||
        (a == 198 && b == 51 && c == 100) ||
        (a == 203 && b == 0 && c == 113)
}

private data class AudioWrittenProof(
    val lease: ReceiverV4Lanes.Lease, val generation: Long, val owner: AudioPlayer,
    val epoch: Long, val kind: String, val ptsUs: String, val readyNonce: String?,
    val audioOrigin: String?, val audioOriginEpoch: String?
)
private data class VideoWrittenIdentity(
    val proof: Triple<ReceiverV4Lanes.Lease, Long, VideoPlayer>, val keyPtsUs: String
)
private data class AudioRecoveryAttribution(val requested: Int, val statistics: AudioRecoveryStatistics,
    val replacement: Int? = null)

/**
 * Protocol v3 uses one control socket and token-bound video/audio sockets, including an idle audio
 * socket when audio is disabled. Readiness, liveness and session controls always use control.
 *
 * Callbacks run on receiver threads. Presentation startup must synchronously acquire a UI-owned
 * orientation lease; its close restores only that session. Video size is the encoded raster size.
 * Rotation callbacks carry a predicate the UI must recheck before applying queued presentation work.
 * Unnegotiated rotation defaults to zero, as required for the Windows sender's logical raster.
 */
class ReceiverServer private constructor(
    name: String,
    private val surface: Surface?,
    private val onStatus: (String, String) -> Unit,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onListener: (String) -> Unit,
    private val port: Int,
    private val videoOutput: ResourceSlot<VideoPlayer>,
    private val validateRequest: (Request) -> Unit,
    private val onScreenEvent: (ReceiverScreenEvent) -> Unit,
    private val onFailure: (FailureDiagnostic) -> Unit,
    private val onPresentationStart: (ReceiverOrientation) -> AutoCloseable,
    private val videoFactory: ((VideoFormat, PlaybackClock, (String, String) -> Unit, Long) -> VideoPlayer)?,
    private val audioFactory: ((AudioFormat, PlaybackClock, (String, String) -> Unit) -> AudioPlayer)? = null,
    private val videoFactoryWithQueueLimit: ((VideoFormat, PlaybackClock, (String, String) -> Unit, Long, Long) -> VideoPlayer)? = null,
    private val audioFactoryWithQueueLimit: ((AudioFormat, PlaybackClock, (String, String) -> Unit, Long) -> AudioPlayer)? = null,
    private val clockFactory: () -> PlaybackClock = ::PlaybackClock,
    private val discoveryDiagnosticSubscriber: (String) -> Unit = {},
    private val onVideoRotation: (Int, () -> Boolean) -> Unit = { _, _ -> },
    private val acquireSession: (() -> AutoCloseable?)? = null,
    private val instanceId: String = UUID.randomUUID().toString().replace("-", ""),
    private val onFramePresented: (() -> Boolean) -> Unit = {},
    private val supportsPlaybackStatistics: Boolean = false,
    private val receiveCapabilities: () -> org.screencopy.receiver.protocol.ReceiveCapabilities = {
        org.screencopy.receiver.protocol.ReceiveCapabilities()
    },
    private val videoSurface: ((VideoFormat) -> Surface)? = null,
    private val nativeHdrSurfaceAvailable: () -> Boolean = { false },
    private val windowsAv1DecoderAvailable: () -> Boolean = {
        org.screencopy.receiver.media.WindowsAv1Video.decoderAvailable()
    },
    private val timeMilliseconds: () -> Long = { System.nanoTime() / 1_000_000 },
    private val controlWrite: (Socket, Message) -> Unit = { target, message -> Wire.write(target.outputStream, message) },
    private val v4ControlWrite: (Socket, Message) -> Unit = { target, message -> WireV4.write(target.outputStream, message) },
    // Legacy delegation injection is reachable only through forProtocolTests, never the app constructor.
    private val diagnosticDiscovery: (InetAddress) -> DiagnosticDiscovery? = { null },
    private val diagnosticSessionAccess: org.screencopy.receiver.protocol.DiagnosticSessionAccess? = null,
    private val proxyRecorder: DiagnosticRecorder = RemoteDiagnostics.recorder,
    private val proxyLaneReceived: (Long) -> Unit = {},
    private val proxyBeforeRead: () -> Unit = {},
    private val proxyBeforeReady: () -> Unit = {},
    private val proxyBeforeFetch: () -> Unit = {},
    private val proxyAfterRetirement: () -> Unit = {},
    private val proxyBeforeRetirementFlush: () -> Unit = {},
    private val proxyAfterFatalError: () -> Unit = {},
    private val proxyRetirementNow: () -> Long = System::nanoTime,
    private val proxyBudgetFactory: () -> DiagnosticDeliveryBudget = ::DiagnosticDeliveryBudget,
    private val proxyAfterOrdinaryCleanupFence: () -> Unit = {},
    private val proxyTerminalWritten: ((Long) -> Unit)? = null,
    private val incidentSave: () -> ((String, JSONObject) -> Unit) = { { _, _ -> } },
    private val beforeMediaValidation: (Int) -> Unit = {},
    private val afterMediaAdmission: (Int) -> Unit = {},
    private val onAudioSubmitted: (Long, Long, Long) -> Unit = { _, _, _ -> },
    private val videoClockImplemented: Boolean = VideoClockProtocol.IMPLEMENTED,
    private val liveCastAccess: LiveReceiverCastAccess? = null,
    private val bindAddress: InetAddress? = null,
    private val discoveryEnabled: Boolean = true,
    private val discoveryMaintenanceForTests: () -> Unit = {},
    private val discoveryAdvertisedForTests: (String, List<ReceiverDisplayAddress>) -> Unit = { _, _ -> },
    private val controlObservedForTests: (Message, String) -> Unit = { _, _ -> },
    private val v4AudioReadyOwnerForTests: ((Message, AudioPlayer) -> Unit)? = null,
    private val beforeSessionAcceptClaimForTests: () -> Unit = {},
    private val controlQueuedForTests: ((Message) -> Unit)? = null,
    private val beforeTrackPollForTests: () -> Unit = {},
    private val beforeVideoConstructionForTests: (Long) -> Unit = {},
    private val videoConstructionRejectedForTests: (Long) -> Unit = {},
    private val protocolVersion: Int = WireV4.VERSION,
    private val v4ControlTime: () -> Long = System::nanoTime,
    private val v4RetiredForTests: (Int, Int) -> Unit = { _, _ -> },
    private val livePrearmPreparedForTests: () -> Unit = {},
    private val livePrearmPreparingForTests: () -> Unit = {},
    private val controlObservation: ReceiverControlObservation? = null,
    private val controlRequestReadForTests: () -> Unit = {},
    private val configurationBoundaryForTests: (String, Long, Boolean) -> Unit = { _, _, _ -> },
    private val displayNetworks: () -> ReceiverDisplayNetworks = { ReceiverDisplayNetworks() },
    private val displayInterfacesForTests: (() -> List<ReceiverDisplayInterface>)? = null,
    private val listenerFactory: () -> ServerSocket = ::ServerSocket
) : AutoCloseable {
    init {
        require(protocolVersion == WireV4.VERSION) { "Only protocol V4 is supported" }
    }

    private fun now() = timeMilliseconds()
    private fun onDiscoveryDiagnostic(line: String) {
        ReceiverDiagnosticReports.dispatcher.publish(line, discoveryDiagnosticSubscriber)
    }
    private data class ProxyRetirement(val reason: String, val succeeded: Boolean, val fenceNs: Long)
    private data class VideoProofCandidate(val generation: Long, val ptsUs: Long)
    private data class MediaValidationSnapshot(
        val settings: Request, val worker: TrackWorker?, val generation: Long,
        val audioEpoch: Long, val videoFormat: VideoFormat?, val audioFormat: AudioFormat?, val timing: AudioPacketTiming?,
        val recovering: Boolean, val awaitingKey: Boolean, val audioAdmitted: Boolean,
        val retiredAudioGeneration: Long, val clock: PlaybackClock
    )
    private enum class FatalWork { NOT_STARTED, RUNNING, RETIRED, FAILED }
    constructor(
        name: String, surface: Surface,
        onStatus: (String, String) -> Unit, onVideoSize: (Int, Int) -> Unit,
        onListener: (String) -> Unit,
        port: Int = PORT, videoOutput: ResourceSlot<VideoPlayer> = ResourceSlot(),
        onScreenEvent: (ReceiverScreenEvent) -> Unit = {},
        onPresentationStart: (ReceiverOrientation) -> AutoCloseable = {
            if (it != ReceiverOrientation.AUTO) throw ReceiverOrientationException()
            AutoCloseable {}
        },
        onVideoRotation: (Int, () -> Boolean) -> Unit = { _, _ -> },
        acquireSession: (() -> AutoCloseable?)? = null,
        instanceId: String = UUID.randomUUID().toString().replace("-", ""),
        onFramePresented: (() -> Boolean) -> Unit = {},
        supportsPlaybackStatistics: Boolean = false,
        receiveCapabilities: () -> org.screencopy.receiver.protocol.ReceiveCapabilities = {
            org.screencopy.receiver.protocol.ReceiveCapabilities()
        },
        videoSurface: ((VideoFormat) -> Surface)? = null,
        nativeHdrSurfaceAvailable: () -> Boolean = { false },
        incidentSave: () -> ((String, JSONObject) -> Unit) = { { _, _ -> } },
        onAudioSubmitted: (Long, Long, Long) -> Unit = { _, _, _ -> },
        @Suppress("UNUSED_PARAMETER") liveCastAccess: LiveReceiverCastAccess? = null,
        displayNetworks: () -> ReceiverDisplayNetworks = { ReceiverDisplayNetworks() }
    ) : this(name, surface, onStatus, onVideoSize, onListener, port, videoOutput, ::validateCapabilities, onScreenEvent,
        { android.util.Log.e("ScreenCopyReceiver", it.logMessage()) }, onPresentationStart, null,
        discoveryDiagnosticSubscriber = { android.util.Log.i("ScreenCopyReceiver", it) }, onVideoRotation = onVideoRotation,
        acquireSession = acquireSession, instanceId = instanceId, onFramePresented = onFramePresented,
        supportsPlaybackStatistics = supportsPlaybackStatistics, receiveCapabilities = receiveCapabilities,
        videoSurface = videoSurface, nativeHdrSurfaceAvailable = nativeHdrSurfaceAvailable,
        // The legacy UDP v1 hook needs a synchronous pre-HELLO negotiation fence. Keep it
        // test-only rather than allowing diagnostic work to delay accept, control or Stop.
        incidentSave = incidentSave, onAudioSubmitted = onAudioSubmitted, displayNetworks = displayNetworks)

    private val name = name.take(80)
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val active = AtomicReference<Connection?>()
    private val diagnosticTail = AtomicReference<ReceiverDiagnosticTail?>()
    private val lastControlRetirement = AtomicReference<Triple<Long, Long, ControlObserverMetrics>?>()
    internal fun controlRetirementMetrics(connectionId: Long, session: Long): ControlObserverMetrics.Snapshot? =
        lastControlRetirement.get()?.takeIf { it.first == connectionId && it.second == session }?.third?.snapshot()
    val busyForUpdate: Boolean get() = active.get() != null
    val playbackStatisticsRequested: Boolean get() = active.get()?.statisticsRequested() == true
    val playbackStatisticsPending: Boolean get() = active.get()?.statisticsPending() == true
    fun audioOnlySessionActive(): Boolean = active.get()?.isAudioOnly() == true
    fun audioSubmissionCurrent(connectionId: Long, session: Long, audioEpoch: Long): Boolean =
        active.get()?.audioSubmissionCurrent(connectionId, session, audioEpoch) == true
    private data class StatisticsPublication(val snapshot: PlaybackStatisticsSnapshot,
        val video: VideoPlayer?, val audio: AudioPlayer?, val visibilityEpoch: Long)
    @Volatile private var statisticsPublication: StatisticsPublication? = null
    val playbackStatistics: PlaybackStatisticsSnapshot?
        get() = statisticsPublication?.takeIf {
            statisticsDemand.get() == it.visibilityEpoch && active.get()?.statisticsCurrent(it.snapshot.input.session,
                it.snapshot.input.generation, it.snapshot.input.audioEpoch, it.video, it.audio) == true
        }?.snapshot
    private val statisticsDemand = AtomicLong(0)
    @Synchronized fun showPlaybackStatistics(visible: Boolean) {
        val old = statisticsDemand.get()
        if ((old and 1L != 0L) != visible) {
            statisticsDemand.set(old + 1)
            statisticsPublication = null
            active.get()?.resetStatistics()
        }
        if (visible && statisticsTask == null && !statisticsTimer.isShutdown) {
            statisticsTask = statisticsTimer.scheduleWithFixedDelay(
                {
                    val owner = active.get()
                    if (owner?.statisticsRequested() == true) owner.sampleStatistics(now())
                    else showPlaybackStatistics(false)
                }, 0, 1, TimeUnit.SECONDS)
        } else if (!visible) {
            statisticsTask?.cancel(false)
            statisticsTask = null
        }
    }
    private val clients = ConnectionPool<Connection>({ it.abort() })
    private val proxyWriter = java.util.concurrent.ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue())
    private val proxyCloser = java.util.concurrent.ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(1), { task ->
            Thread(task, "diagnostic-lane-closer").apply { isDaemon = true }
        })
    private val timer = Executors.newSingleThreadScheduledExecutor()
    // shutdownNow can remove accepted timer tasks, so retain discard work until it runs or shutdown drains it.
    private val proxyDiscardLock = Any()
    private val pendingProxyDiscards = mutableSetOf<Runnable>()
    private var drainingProxyDiscards = false
    private val statisticsTimer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Receiver-statistics")
    }
    private var statisticsTask: java.util.concurrent.ScheduledFuture<*>? = null
    private var listener: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var advertisedAddressSnapshot: List<ReceiverDisplayAddress>? = null
    @Volatile private var networkSignature = ""
    private var displaySignature = ""
    private var visibleSignature = ""
    private var ticks = 0
    private var lastNativeAdmissionBlocked = false
    private val advertisementPackets = AtomicLong()
    private val connectionIds = AtomicLong()
    private var lastMaintenanceWarning = 0L
    val listeningPort: Int get() = checkNotNull(listener).localPort
    val nativeAdmissionBlocked: Boolean get() =
        active.get() == null && ReceiverV4NativeAttempts.process.occupied()

    fun start() {
        require(port in 0..65535) { "TCP port must be between 0 and 65535" }
        require(name.isNotEmpty() && name.none { it.code < 32 }) { "Receiver name must be nonempty without control characters" }
        require(instanceId.matches(Regex("[A-Fa-f0-9]{32}"))) { "Receiver instance ID must be 32 hexadecimal characters" }
        check(started.compareAndSet(false, true)) { "Create a new receiver for each listener startup" }
        running.set(true)
        try {
            listener = listenerFactory()
            checkNotNull(listener).apply {
                reuseAddress = true
                try {
                    bind(InetSocketAddress(bindAddress, port), 32)
                } catch (e: IOException) {
                    if (port != PORT) throw e
                    ReceiverDiagnosticReports.dispatcher.publishStartup(
                        "event=RECEIVER_PREFERRED_PORT_BIND_FAILED tcpPort=$port exception=${e.javaClass.simpleName}",
                        discoveryDiagnosticSubscriber)
                    close()
                    listener = listenerFactory()
                    checkNotNull(listener).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(bindAddress, 0), 32)
                    }
                }
            }
            val selectedAddresses = refreshDisplayAddressSnapshot()
            val addresses = addresses()
            networkSignature = addresses.filterNot { ':' in it }.joinToString()
            displaySignature = addresses.joinToString()
            visibleSignature = displaySnapshotSignature(selectedAddresses)
            lastNativeAdmissionBlocked = nativeAdmissionBlocked
            val observationProducer = controlObservation?.producer()
            acceptThread = Thread({
                try { acceptConnections() }
                catch (error: Throwable) { controlObservation?.fail(); throw error }
                finally { observationProducer?.close() }
            }, "ScreenCopy-listener").also { it.start() }
            timer.scheduleWithFixedDelay({ maintenance() }, 0, 1, TimeUnit.SECONDS)
            publishListener()
            available()
            val boundAddress = checkNotNull(listener).inetAddress
            ReceiverDiagnosticReports.dispatcher.publishStartup("event=RECEIVER_LISTENER_STARTED tcpPort=$listeningPort " +
                "bindAddress=${boundAddress.hostAddress} wildcard=${boundAddress.isAnyLocalAddress} " +
                "localCandidates=${addresses.joinToString(",") { receiverEndpoint(it, listeningPort) }} " +
                "displayCandidates=${displayAddresses().joinToString(",") { receiverEndpoint(it, listeningPort) }}",
                discoveryDiagnosticSubscriber)
        } catch (e: Exception) {
            onDiscoveryDiagnostic("event=RECEIVER_LISTENER_START_FAILED exception=${e.javaClass.simpleName}")
            try { close() } catch (cleanup: Exception) { e.addSuppressed(cleanup) }
            throw e
        }
    }

    fun addresses(): List<String> = orderedReceiverAddresses(interfaces().flatMap { it.inetAddresses.toList() })

    private fun computeDisplayAddressSnapshot(): List<ReceiverDisplayAddress> =
        receiverDisplayAddressSnapshot(displayInterfacesForTests?.invoke() ?: interfaces().map {
            ReceiverDisplayInterface(it.name, it.isVirtual, it.inetAddresses.toList())
        }, displayNetworks())

    internal fun displayAddressSnapshot(): List<ReceiverDisplayAddress> =
        advertisedAddressSnapshot ?: computeDisplayAddressSnapshot()

    private fun refreshDisplayAddressSnapshot(): List<ReceiverDisplayAddress> =
        computeDisplayAddressSnapshot().toList().also { advertisedAddressSnapshot = it }

    private fun displaySnapshotSignature(snapshot: List<ReceiverDisplayAddress>) =
        snapshot.joinToString("|") {
            "${it.interfaceName}:${it.address.hostAddress}:${it.network}"
        }

    internal fun displayAddresses(): List<String> =
        displayAddressSnapshot().map { it.displayHost }

    fun disconnect(reason: String) { active.get()?.requestStop(reason) }

    fun displayCapabilitiesChanged() { active.get()?.checkHdrOutput() }

    private fun acceptConnections() {
        try {
            while (running.get()) {
                val socket = checkNotNull(listener).accept()
                val connection = Connection(socket, System.nanoTime())
                connection.prepareLive()
                val observationProducer = controlObservation?.producer()
                val submitted = try {
                    clients.submit(connection) {
                        try { connection.run() }
                        catch (error: Throwable) { controlObservation?.fail(); throw error }
                        finally { observationProducer?.close() }
                    }
                } catch (error: Throwable) {
                    observationProducer?.close()
                    throw error
                }
                if (!submitted) {
                    connection.admissionRejected()
                    observationProducer?.close()
                    if (running.get()) onStatus("Connection limit reached", "At most 32 incoming connections are allowed. Wait and retry.")
                }
            }
        } catch (e: IOException) {
            if (running.get()) {
                controlObservation?.fail()
                onStatus("Listener failed", "${e.javaClass.simpleName}: close and reopen receiver to retry")
                onScreenEvent(ReceiverScreenEvent.ListenerStopped)
                onScreenEvent(ReceiverScreenEvent.Problem("LISTENER"))
            }
        }
    }

    private fun maintenance() {
        if (!running.get()) return
        var stage = "SESSIONS"
        try {
            clients.snapshot().forEach { it.tick() }
            if (ticks++ % 2 == 0) {
                stage = "INTERFACES"
                val addresses = addresses()
                val signature = addresses.filterNot { ':' in it }.joinToString()
                val currentDisplaySignature = addresses.joinToString()
                val currentVisibleSignature = displaySnapshotSignature(refreshDisplayAddressSnapshot())
                if (signature != networkSignature) {
                    networkSignature = signature
                    disconnect("Receiver network changed; reconnect using its current address")
                }
                if (currentDisplaySignature != displaySignature || currentVisibleSignature != visibleSignature) {
                    displaySignature = currentDisplaySignature
                    visibleSignature = currentVisibleSignature
                    publishListener()
                    if (active.get() == null) available()
                }
                stage = "ADMISSION"
                val blocked = nativeAdmissionBlocked
                if (blocked != lastNativeAdmissionBlocked) {
                    if (blocked) onScreenEvent(ReceiverScreenEvent.AdmissionBlocked)
                    else if (active.get() == null) available()
                    lastNativeAdmissionBlocked = blocked
                }
                stage = "ADVERTISEMENT"
                discoveryMaintenanceForTests()
                if (discoveryEnabled) advertise()
            }
        } catch (e: Exception) {
            val now = System.nanoTime()
            if (lastMaintenanceWarning == 0L || now - lastMaintenanceWarning >= 10_000_000_000L) {
                onDiscoveryDiagnostic("event=DISCOVERY_MAINTENANCE_FAILED stage=$stage exception=${e.javaClass.simpleName} running=${running.get()}")
                lastMaintenanceWarning = now
            }
            onStatus("Network maintenance error", "${e.message ?: e.javaClass.simpleName}. Manual connection may still be available; reopen receiver if it persists.")
            onScreenEvent(ReceiverScreenEvent.Notice("DISCOVERY"))
        }
    }

    private fun advertise() {
        val selected = displayAddressSnapshot()
        if (selected.isEmpty()) {
            if (ticks % 10 == 1)
                onDiscoveryAdvertisementDiagnostic("event=DISCOVERY_ADVERTISE sources=0 scheduled=0 udpPort=$DISCOVERY_PORT packets=${advertisementPackets.get()}", selected)
            return
        }
        if (selected.size > MAX_ADVERTISEMENT_ADDRESSES) {
            discoveryFailure("Discovery address list exceeds $MAX_ADVERTISEMENT_ADDRESSES entries; automatic offers disabled.")
            return
        }
        val bytes = try { advertisement(selected) }
        catch (error: Exception) {
            discoveryFailure(error.message ?: "Discovery advertisement could not be encoded.")
            return
        }
        var scheduled = 0
        for (source in selected) {
            val network = source.network
            if (network == null) {
                onDiscoveryDiagnostic("event=DISCOVERY_SOURCE_UNAVAILABLE address=${source.address.hostAddress.substringBefore('%')} " +
                    "interface=${source.interfaceName} reason=network-metadata-missing")
                continue
            }
            try {
                timer.schedule({
                    if (!running.get()) return@schedule
                    try {
                        if (!listenerServes(source.address))
                            throw IOException("The TCP listener does not serve this address family")
                        sendMulticastAdvertisement(source, network, bytes)
                        advertisementPackets.incrementAndGet()
                    } catch (error: Exception) {
                        onDiscoveryDiagnostic("event=DISCOVERY_SOURCE_FAILED address=${source.address.hostAddress.substringBefore('%')} " +
                            "interface=${source.interfaceName} exception=${error.javaClass.simpleName}")
                    }
                }, ThreadLocalRandom.current().nextLong(251), TimeUnit.MILLISECONDS)
                scheduled++
            } catch (error: RejectedExecutionException) {
                if (running.get()) throw error
            }
        }
        if (ticks % 10 == 1)
            onDiscoveryAdvertisementDiagnostic("event=DISCOVERY_ADVERTISE sources=${selected.size} scheduled=$scheduled udpPort=$DISCOVERY_PORT " +
                "packets=${advertisementPackets.get()} busy=${active.get() != null || ReceiverV4NativeAttempts.process.occupied()}", selected)
    }

    private fun onDiscoveryAdvertisementDiagnostic(line: String, selected: List<ReceiverDisplayAddress>) {
        onDiscoveryDiagnostic(line)
        discoveryAdvertisedForTests(line, selected)
    }

    private fun sendMulticastAdvertisement(source: ReceiverDisplayAddress, network: Network, bytes: ByteArray) {
        val address = source.address
        val group = if (address is Inet4Address) IPV4_DISCOVERY_GROUP else IPV6_DISCOVERY_GROUP
        val networkInterface = NetworkInterface.getByName(source.interfaceName)
            ?: throw IOException("Discovery interface is unavailable")
        if (!networkInterface.supportsMulticast())
            throw IOException("Discovery interface does not support multicast")
        MulticastSocket(null).use { socket ->
            socket.reuseAddress = true
            network.bindSocket(socket)
            socket.bind(InetSocketAddress(address, 0))
            socket.networkInterface = networkInterface
            socket.timeToLive = 1
            socket.send(java.net.DatagramPacket(bytes, bytes.size, InetSocketAddress(group, DISCOVERY_PORT)))
            if (dev.redrain.cast.BuildConfig.DEBUG) {
                val family = if (address is Inet4Address) "IPV4" else "IPV6"
                android.util.Log.d("ScreenCopyReceiver",
                    "event=DISCOVERY_SOURCE_SENT actualLocal=${socket.localAddress.hostAddress.substringBefore('%')}:${socket.localPort} " +
                        "network=$network interface=${source.interfaceName} group=${group.hostAddress} " +
                        "family=$family instanceId=$instanceId port=$listeningPort")
            }
        }
    }

    private fun listenerServes(address: InetAddress): Boolean {
        val bound = checkNotNull(listener).inetAddress
        return bound.isAnyLocalAddress || bound.address.size == address.address.size
    }

    private fun discoveryFailure(message: String) {
        onDiscoveryDiagnostic("event=DISCOVERY_ADVERTISEMENT_UNAVAILABLE reason=${message.replace('\n', ' ')}")
        onStatus("Discovery unavailable", message)
    }

    internal fun advertisement(): ByteArray = advertisement(displayAddressSnapshot())

    private fun advertisement(selected: List<ReceiverDisplayAddress>): ByteArray {
        check(selected.size <= MAX_ADVERTISEMENT_ADDRESSES) {
            "Discovery address list exceeds $MAX_ADVERTISEMENT_ADDRESSES entries; automatic offers disabled."
        }
        val addresses = JSONArray()
        selected.forEach { addresses.put(it.address.hostAddress.substringBefore('%')) }
        val bytes = JSONObject().put("protocol", "screencopy").put("version", protocolVersion)
            .put("name", name).put("port", listeningPort)
            .put("instanceId", instanceId)
            .put("addresses", addresses)
            .put("receiveCapabilities", receiveCapabilities().json())
            .put("state", if (active.get() == null && !ReceiverV4NativeAttempts.process.occupied()) "available" else "busy")
            .toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_ADVERTISEMENT_BYTES) {
            "Discovery advertisement exceeds $MAX_ADVERTISEMENT_BYTES bytes; automatic offers disabled."
        }
        return bytes
    }

    private fun publishListener() {
        if (!running.get()) return
        val endpoints = addresses().map { receiverEndpoint(it, listeningPort) }
        val visibleEndpoints = displayAddresses().map { receiverEndpoint(it, listeningPort) }
        if (running.get()) onScreenEvent(ReceiverScreenEvent.Listener(visibleEndpoints))
        if (running.get()) onListener("$name\n" +
            endpoints.joinToString("\n").ifEmpty { "No local network; connect Wi-Fi or Ethernet (TCP $listeningPort)" } +
            "\nUnencrypted trusted-LAN TCP.")
    }

    private fun available() {
        if (running.get()) {
            if (nativeAdmissionBlocked) {
                onScreenEvent(ReceiverScreenEvent.AdmissionBlocked)
                return
            }
            onStatus("Available", "Select this screen's IP address on the sender. Surface ready; audio starts only when requested.")
            onScreenEvent(ReceiverScreenEvent.CleanupFinished)
        }
    }

    override fun close() {
        try {
        synchronized(active) {
            active.get()?.fencePresentation()
            running.set(false)
        }
        diagnosticTail.getAndSet(null)?.close()
        onDiscoveryDiagnostic("event=RECEIVER_LISTENER_STOPPED")
        statisticsTimer.shutdownNow()
        val errors = mutableListOf<Exception>()
        fun cleanup(action: () -> Unit) {
            try { action() } catch (e: Exception) { errors.add(e) }
        }
        cleanup { listener?.close() }
        cleanup { clients.close() }
        timer.shutdownNow()
        proxyWriter.shutdown()
        proxyCloser.shutdown()
        cleanup {
            acceptThread?.join(2000)
            check(acceptThread?.isAlive != true) { "Listener thread did not terminate after socket close" }
        }
        cleanup { check(clients.awaitTermination(5, TimeUnit.SECONDS)) { "Session cleanup timed out; reopen the app before receiving" } }
        cleanup { check(proxyWriter.awaitTermination(5, TimeUnit.SECONDS)) { "Diagnostic writer did not terminate" } }
        cleanup { active.get()?.receiverDestroyed() }
        val discards = synchronized(proxyDiscardLock) {
            drainingProxyDiscards = true
            pendingProxyDiscards.toList()
        }
        discards.forEach { discard -> cleanup { discard.run() } }
        cleanup { check(timer.awaitTermination(2, TimeUnit.SECONDS)) { "Network cleanup timed out" } }
        cleanup { check(statisticsTimer.awaitTermination(2, TimeUnit.SECONDS)) { "Statistics cleanup timed out" } }
        lastControlRetirement.set(null)
        if (errors.isNotEmpty()) throw IllegalStateException("Receiver cleanup failed; reopen the app", errors.first()).also {
            errors.drop(1).forEach(it::addSuppressed)
        }
        } catch (error: Throwable) {
            controlObservation?.fail()
            throw error
        } finally { controlObservation?.seal() }
    }

    private inner class Connection(private val socket: Socket, private val socketAcceptedNs: Long) {
        private val setupTrace = SetupTraces.open(socketAcceptedNs)
        private val controlEvidence = controlObservation?.connection(socket)
        private var evidenceHandshakeStage: String? = null
        @Volatile private var recoveryObservationProducer: ReceiverControlObservation.Producer? = null
        private val connectionId = connectionIds.incrementAndGet()
        private val liveControl = AtomicReference<LiveReceiverCastAccess.Control?>()
        private var pendingLiveAdmission: Runnable? = null
        private var admittingLive: LiveReceiverCastAccess.Control? = null
        private var retireAfterLiveAdmission = false
        private fun registerLiveCastAfterAccept() {
            val control = liveControl.get() ?: return
            val settings = request ?: return
            val registration = Runnable {
                synchronized(liveControl) {
                    pendingLiveAdmission = null
                    if (liveControl.get() !== control || !liveCastCurrent()) return@Runnable
                    admittingLive = control
                }
                try {
                    if (liveCastCurrent()) control.admitted(LiveReceiverCastAdmission(session, mediaToken,
                        settings.videoEnabled, settings.audioCodec != null, ::liveCastCurrent,
                        ::liveGenerationObservation, { liveWorker(2) as? AudioPlayer }, ::liveWorker))
                } catch (error: Exception) {
                    liveFailure("ADMITTED", error)
                    detachLiveControl()
                } finally {
                    val retire = synchronized(liveControl) {
                        admittingLive = null
                        retireAfterLiveAdmission.also { retireAfterLiveAdmission = false }
                    }
                    if (retire) retireLiveControl(control)
                }
            }
            try {
                synchronized(liveControl) {
                    if (liveControl.get() !== control || !liveCastCurrent()) return
                    pendingLiveAdmission = registration
                    try { liveAdmissionWorker.execute(registration) }
                    catch (error: java.util.concurrent.RejectedExecutionException) {
                        pendingLiveAdmission = null
                        throw error
                    }
                }
            } catch (error: java.util.concurrent.RejectedExecutionException) {
                liveFailure("ADMITTED", error)
            }
        }
        private val liveFirstMessage = AtomicBoolean()
        fun prepareLive() {
            if (!LiveSummaryFeature.available || liveCastAccess == null) return
            try { liveControl.set(liveCastAccess.accepted(socket, this, socketAcceptedNs)) }
            catch (error: Exception) { liveFailure("ACCEPT", error) }
        }
        private fun liveFailure(stage: String, error: Exception) {
            onDiscoveryDiagnostic("event=LIVE_RECEIVER_UNAVAILABLE stage=$stage error=${error.javaClass.simpleName} nonfatal=true")
        }
        private fun retireLive() {
            if (video?.isWorkerThread() != true && audio?.isWorkerThread() != true) {
                videoIsolation.get()?.restore()
                audioIsolation.get()?.restore()
            }
            detachLiveControl()
        }

        private fun detachLiveControl() {
            val control = synchronized(liveControl) {
                val current = liveControl.getAndSet(null) ?: return
                pendingLiveAdmission?.let { liveAdmissionWorker.remove(it) }
                pendingLiveAdmission = null
                if (admittingLive === current) {
                    // Production retire() shares the registry's admission monitor.
                    retireAfterLiveAdmission = true
                    return
                }
                current
            }
            retireLiveControl(control)
        }

        private fun retireLiveControl(control: LiveReceiverCastAccess.Control) {
            try { control.retire() }
            catch (error: Exception) { liveFailure("RETIRE", error) }
        }
        private inline fun <T> withLive(stage: String, unavailable: T,
                                       action: (LiveReceiverCastAccess.Control) -> T): T {
            val control = liveControl.get() ?: return unavailable
            return try { action(control) }
            catch (error: Exception) {
                liveFailure(stage, error)
                retireLive()
                unavailable
            }
        }
        private var helloReceivedNs = -1L
        private var helloValidatedNs = -1L
        private var helloReplyQueuedNs = -1L
        private var requestReceivedNs = -1L
        private var ownerAdmittedNs = -1L
        private var proxyCaptureStartedNs = -1L
        @Volatile private var proxyOffer: DiagnosticProxyNegotiation.Offer? = null
        @Volatile private var proxyCaptureId: String? = null
        private var proxyLaneToken: String? = null
        private val proxyGate = AtomicBoolean()
        private val proxyCaptureGate = AtomicBoolean()
        private val proxyControlClosed = AtomicBoolean()
        private val proxyDiscardScheduled = AtomicBoolean()
        private val proxyLaneCloseStarted = AtomicBoolean()
        private val proxyRetirementCloseScheduled = AtomicBoolean()
        private val proxyRetirement = AtomicReference<ProxyRetirement?>()
        @Volatile private var proxyOrdinaryRetirementComplete = false
        @Volatile private var proxyLane: Connection? = null
        @Volatile private var proxyReady = false
        @Volatile private var proxyWritingReady = false
        private val proxyReadyPublished = CountDownLatch(1)
        @Volatile private var diagnosticLane = false
        private val proxyWake = java.util.concurrent.ArrayBlockingQueue<Unit>(1)
        private val proxyControls = java.util.concurrent.ArrayBlockingQueue<JSONObject>(8)
        private var sessionLease: AutoCloseable? = null
        private var v4Lifetime: ReceiverV4Lifetime? = null
        @Volatile private var writer: ControlWriter? = null
        @Volatile private var lastRead = now()
        @Volatile private var lastV4ControlRead = v4ControlTime()
        @Volatile private var lastWrite = now()
        @Volatile private var phaseAt = now()
        @Volatile private var phase = "Setup"
        @Volatile private var session = 0L
        private var diagnosticsNegotiated = false
        private var negotiatedOptionalFeatures = emptySet<String>()
        @Volatile private var sessionOptionalFeatures = emptySet<String>()
        private var telemetryOffered = false
        @Volatile private var telemetryNegotiated = false
        @Volatile private var telemetry: ReceiverTelemetrySession? = null
        private var liveDiagnosticsOffered = false
        private var liveDiagnosticsNegotiated = false
        private var liveTailOffered = false
        private var liveTailNegotiated = false
        private val liveTailReserved = AtomicBoolean()
        @Volatile private var liveTailDetached = false
        @Volatile private var liveDiagnosticBridge: ReceiverLiveDiagnosticBridge? = null
        private val videoIsolation = AtomicReference<ReceiverVideoIsolation?>()
        private val v4VideoProof = AtomicReference<Triple<ReceiverV4Lanes.Lease, Long, VideoPlayer>?>()
        private val v4VideoIdentity = AtomicReference<VideoWrittenIdentity?>()
        private val v4AudioProof = AtomicReference<AudioWrittenProof?>()
        private val audioIsolation = AtomicReference<ReceiverAudioIsolation?>()
        private val isolationCoordinator = AtomicReference<ReceiverIsolationCoordinator?>()
        private val inspectionPublication = IsolationInspectionPublication(::samplePassiveIsolationInspection)
        private fun isolationChanged() {
            if (dev.redrain.cast.BuildConfig.DEBUG &&
                OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT in sessionOptionalFeatures)
                inspectionPublication.changed()
        }
        private val livePrearmOpen = AtomicBoolean(true)
        private val livePrearmLock = Any()
        private var livePrearm: DiagnosticRecorder.PreparedReceiver? = null
        private var livePrearmOffer: String? = null
        private var livePrearmRequested: String? = null
        private var livePrearmBound = false
        private val livePrearmCancelled = AtomicBoolean()
        private val diagnosticEnded = AtomicBoolean()
        private var diagnosticAcceptanceOrder = 0L
        private fun registerDelegatedDiagnostics() {
            val access = diagnosticSessionAccess ?: return
            access.supersedePrevious(diagnosticAcceptanceOrder)
            val settings = request ?: return
            val requested = settings.diagnosticRequested && diagnosticsNegotiated
            fun unavailable() {
                if (requested && delegatedDiagnosticCurrent()) diagnosticReport("unavailable")
                onDiscoveryDiagnostic("event=DIAGNOSTIC_START_UNAVAILABLE nonfatal=true")
            }
            val queued = ReceiverDiagnosticReports.dispatcher.publishAdmission {
                try {
                    if (delegatedDiagnosticCurrent()) access.admitted(session, requested,
                        ::delegatedDiagnosticCurrent, ::diagnosticReport)
                } catch (_: Exception) { unavailable() }
            }
            if (!queued) unavailable()
        }

        private fun delegatedDiagnosticCurrent() = running.get() && active.get() === this &&
            sessionAccepted && accepted && !stopping.get() && !terminalError &&
            connectionError.get() == null && !socket.isClosed && !diagnosticEnded.get()

        private fun diagnosticReport(state: String) {
            if (!running.get() || active.get() !== this || !accepted || socket.isClosed || stopping.get() ||
                terminalError || connectionError.get() != null) return
            try {
                val endpoint = if (state == "unavailable") null else diagnosticDiscovery(socket.localAddress)
                val publishedState = if (state in setOf("enabled", "local", "frozen") && endpoint == null)
                    "unavailable" else state
                send(Type.STATUS, JSONObject().put("state", "diagnostics").put("message", publishedState)
                    .put("diagnostic", org.screencopy.receiver.protocol.DiagnosticDelegation.result(
                        publishedState, session, endpoint)))
            } catch (_: Exception) {
                onDiscoveryDiagnostic("event=DIAGNOSTIC_STATUS_UNAVAILABLE nonfatal=true")
            }
        }
        private fun diagnosticEnd() {
            val access = diagnosticSessionAccess ?: return
            diagnosticEnded.set(true)
            if (!sessionAccepted || active.get() !== this) return
            try { access.ended(session) }
            catch (_: Exception) {
                onDiscoveryDiagnostic("event=DIAGNOSTIC_END_UNAVAILABLE nonfatal=true")
            }
        }
        private var senderName = ""
        private val stopping = AtomicBoolean(false)
        fun fencePresentation() { v4Lanes?.presentation?.stop() }
        @Volatile private var stopAt = 0L
        @Volatile private var stopWrittenAt: Long? = null
        private val stopWritten = CountDownLatch(1)
        @Volatile private var readStartedAt: Long? = null
        @Volatile private var receiverStopRequested = false
        private val orderlyStop: Boolean get() =
            receiverStopRequested && streamRecovery &&
                (if (protocolVersion == WireV4.VERSION) sessionAccepted else accepted) &&
                stopping.get() && !terminalError
        private val playbackError = AtomicReference<String?>()
        private val firstFailure = AtomicReference<FailureDiagnostic?>()
        private val connectionError = AtomicReference<Pair<String, String>?>()
        private fun recordControlFailure(code: String, detail: String): Boolean = synchronized(active) {
            if (!running.get() || stopping.get() && !sessionAccepted) return@synchronized false
            fencePresentation()
            connectionError.compareAndSet(null, code to detail)
        }

        private fun checkControlFailure() {
            if (running.get() && !stopping.get())
                connectionError.get()?.let { (code, detail) -> throw ProtocolException(code, detail) }
        }
        private val mediaDisconnect = AtomicReference<Pair<Exception, Long>?>()
        private val fatalWork = AtomicReference(FatalWork.NOT_STARTED)
        private val fatalNativePending = AtomicBoolean()
        private val resourceRetirementFailed = AtomicBoolean()
        private val retirementLock = Any()
        private var controlCleanupStarted = false
        private val controlCleanupFinished = CountDownLatch(1)
        private var retirementFailed = false
        private var ownershipReleased = false
        private var ordinaryStopInProgress = false
        private val fatalReply = AtomicReference<Pair<String, String>?>()
        private val fatalTerminalClaimed = AtomicBoolean()
        private val fatalAdmissionLock = Any()
        private var fatalCleanupDeadline: java.util.concurrent.ScheduledFuture<*>? = null
        private val playbackLock = Any()
        private val trackPlaybackState = Array(3) { Any() }
        private val pendingV4LaneCompletions = ThreadLocal<MutableList<CompletableFuture<Boolean>>>()
        // Nested media/playback/fatal fences drain only after the outermost lock scope returns.
        private inline fun <T> withLaneCompletions(block: () -> T): T {
            if (pendingV4LaneCompletions.get() != null) return block()
            val pending = mutableListOf<CompletableFuture<Boolean>>()
            pendingV4LaneCompletions.set(pending)
            try { return block() } finally {
                pendingV4LaneCompletions.remove()
                pending.forEach { it.complete(false) }
            }
        }
        private inline fun <T> withMediaLock(block: () -> T): T =
            withLaneCompletions { synchronized(mediaLock) { block() } }
        private inline fun <T> withRetirementLock(block: () -> T): T =
            withLaneCompletions { synchronized(retirementLock) { block() } }
        private inline fun <T> withPlaybackOperation(track: Int, block: () -> T): T =
            withLaneCompletions { synchronized(trackPlaybackOperations[track]) { block() } }
        private fun configurationBoundary(stage: String, track: Int, generation: Long) {
            configurationBoundaryForTests(stage, generation, Thread.holdsLock(trackPlaybackOperations[track]) ||
                Thread.holdsLock(playbackLock) || Thread.holdsLock(trackPlaybackState[track]) ||
                Thread.holdsLock(mediaLock) || Thread.holdsLock(retirementLock))
        }
        // Session fences take both lanes in order; independent track work never takes the session lock.
        private inline fun <T> withPlaybackLock(block: () -> T): T =
            withLaneCompletions { synchronized(playbackLock) {
                synchronized(trackPlaybackState[1]) {
                    synchronized(trackPlaybackState[2]) {
                        block()
                    }
                }
            } }
        private inline fun <T> withTrackLock(track: Int, block: () -> T): T =
            if (videoClockNegotiated) withLaneCompletions { synchronized(trackPlaybackState[track]) { block() } }
            else withPlaybackLock(block)
        private val trackPlaybackOperations = Array(3) { Any() }
        private val trackControlPublications = Array(3) { Any() }
        private fun offerTrackControl(track: Int, message: Message, current: () -> Boolean,
                                      admitted: () -> Unit = {}, onWritten: () -> Unit = {},
                                      onWriteCompleted: ((Long) -> Unit)? = null,
                                      guardWriteClaim: ((() -> Boolean) -> Boolean)? = null): Boolean {
            var queuedWriter: ControlWriter? = null
            val queued = withLaneCompletions { synchronized(trackControlPublications[track]) {
                writer?.let { target ->
                    queuedWriter = target
                    target.offerTrackWithWritten(track, message, current, admitted, onWritten, onWriteCompleted,
                        guardWriteClaim)
                } ?: false
            } }
            if (queued) checkNotNull(queuedWriter).queueAdmittedForTests(message)
            return queued
        }
        private val recoveryExecutor = Executors.newSingleThreadExecutor()
        private val recoveryScheduler = TrackRecoveryScheduler(::now, observed = { track, generation, state, delayMs ->
            TelemetryRegistry.evidence("receiver", session, track, generation, when (state) {
                TrackRecoveryScheduler.State.QUEUED -> IncidentEvidence.Stage.RECOVERY_QUEUED
                TrackRecoveryScheduler.State.RUNNING -> IncidentEvidence.Stage.RECOVERY_RUNNING
                TrackRecoveryScheduler.State.CANCELLED -> IncidentEvidence.Stage.RECOVERY_CANCELLED
            }, delayMs)
        })
        private var controlWriteOperation = 0L
        @Volatile private var playbackClock: PlaybackClock? = null
        private val clock: PlaybackClock get() = checkNotNull(playbackClock)
        @Volatile private var video: VideoPlayer? = null
            set(value) { field = value; isolationChanged() }
        @Volatile private var audio: AudioPlayer? = null
            set(value) { field = value; isolationChanged() }
        @Volatile private var audioV4Lease: ReceiverV4Lanes.Lease? = null
            set(value) { field = value; isolationChanged() }
        private var presentation: AutoCloseable? = null
        @Volatile private var request: Request? = null
        private var tracks: TrackState? = null
        private val localTracks = arrayOfNulls<TrackState>(3)
        private val initiallyReady = Array(3) { AtomicBoolean() }
        private fun trackState(track: Int): TrackState =
            checkNotNull(if (videoClockNegotiated) localTracks[track] else tracks)
        private fun trackInitiallyReady(track: Int): Boolean =
            if (videoClockNegotiated) initiallyReady[track].get() else tracksReady
        private var requestSummary = ""
        private var actualVideo = ""
        private var actualAudio = "Audio disabled explicitly"
        private var decoderDescription = ""
        @Volatile private var terminalError = false
        private var controlReadFailureState: Pair<Boolean, Boolean>? = null

        private fun snapshotTerminalFailure() = synchronized(active) {
            val stoppingOrderly = orderlyStop
            fencePresentation()
            terminalError = true
            stoppingOrderly to sessionAccepted
        }
        private var initializingTrack = 0
        private val framePresented = AtomicBoolean(false)
        @Volatile private var tracksReady = false
            set(value) { field = value; isolationChanged() }
        @Volatile private var videoGeneration = 0L
            set(value) { field = value; isolationChanged() }
        private var videoRotation = false
        private var hdrVideoVersion: Int? = null
        private var streamRecovery = false
        private var videoClockNegotiated = false
        private var audioLedNegotiated = false
        private var compressedAudioLedNegotiated = false
        private var estimatedAudioLedNegotiated = false
        private var windowsEstimatedAudioLedNegotiated = false
        private fun usableWindowsVideoCombinations(): Set<String> =
            VideoClockProtocol.windowsCombinations(windowsEstimatedAudioLedNegotiated,
                windowsEstimatedAudioLedNegotiated && windowsAv1DecoderAvailable(),
                hdrVideoVersion == 1, receiveCapabilities(), nativeHdrSurfaceAvailable())
        private var negotiatedOptions = ReceiverOptionCapabilities()
        private var audioOnlyNegotiated = false
        fun checkHdrOutput() {
            val caps = receiveCapabilities()
            val toneMapped = activeVideoFormat?.toneMapToSdr == true
            if (request?.videoColor != null && (!caps.acceptsHdr ||
                caps.nativeHdrAvailable != true && !toneMapped ||
                request?.windowsEstimatedAudioLed == true && !nativeHdrSurfaceAvailable()))
                mediaFailed(ProtocolException("UNSUPPORTED_CONFIG",
                    "HDR display output became unavailable; restart casting with SDR"))
        }

        private fun validateHdrOutput(format: VideoFormat): VideoFormat {
            if (format.videoColor == null) return format
            val caps = receiveCapabilities()
            protocolRequire(caps.acceptsHdr, "HDR output is unavailable; restart casting with SDR", "UNSUPPORTED_CONFIG")
            protocolRequire(request?.windowsEstimatedAudioLed != true ||
                caps.nativeHdrAvailable == true && nativeHdrSurfaceAvailable(),
                "Windows HDR10 requires an available native HDR surface; restart casting with SDR", "UNSUPPORTED_CONFIG")
            return format.copy(toneMapToSdr = caps.nativeHdrAvailable != true)
        }
        private val statisticsSampler = PlaybackStatisticsSampler()
        private val receivedVideo = AtomicLong()
        private val receivedAudio = AtomicLong()
        private val videoPayload = AtomicLong()
        private val audioPayload = AtomicLong()
        @Volatile private var lastVideoPacketAt: Long? = null
        @Volatile private var lastAudioPacketAt: Long? = null
        @Volatile private var actualRotation: Pair<VideoPlayer, Int>? = null
        private val controlStatistics = ControlStatistics(now())
        fun resetStatistics() {
            statisticsSampler.reset()
            if (active.get() === this) statisticsPublication = null
        }
        fun statisticsCurrent(id: Long, generation: Long, epoch: Long,
                              sampledVideo: VideoPlayer?, sampledAudio: AudioPlayer?): Boolean =
            session == id && videoGeneration == generation && audioEpoch == epoch && accepted &&
                video === sampledVideo && audio === sampledAudio &&
                (request?.videoEnabled != true || sampledVideo?.generation == generation) &&
                !stopping.get() && !terminalError && firstFailure.get() == null &&
                request?.receiverOptions?.playbackStats == true
        fun statisticsRequested(): Boolean = accepted && !stopping.get() && !terminalError &&
            firstFailure.get() == null && request?.receiverOptions?.playbackStats == true
        fun isAudioOnly(): Boolean = request?.videoEnabled == false
        fun audioSubmissionCurrent(id: Long, sessionId: Long, epoch: Long): Boolean {
            val player = audio
            val lease = audioV4Lease
            return active.get() === this && connectionId == id && session == sessionId && request?.videoEnabled == false &&
                epoch == audioEpoch && accepted && !stopping.get() && !terminalError &&
                firstFailure.get() == null && (protocolVersion != WireV4.VERSION ||
                    player != null && lease != null && v4Lanes?.current(lease, audioGeneration, player) == true &&
                    audio === player && audioV4Lease === lease)
        }
        fun statisticsPending(): Boolean = !accepted && !stopping.get() && !terminalError &&
            firstFailure.get() == null
        @Volatile private var videoRecovering = false
            set(value) { field = value; isolationChanged() }
        @Volatile private var audioRecovering = false
            set(value) { field = value; isolationChanged() }
        private val recovering: Boolean get() = videoRecoveryAt > 0 || audioRecoveryAt > 0
        private var awaitingRecoveryKey = false
        @Volatile private var videoRecoveryAt = 0L
            set(value) { field = value; isolationChanged() }
        @Volatile private var audioRecoveryAt = 0L
            set(value) { field = value; isolationChanged() }
        private val lastAudioRecovery = AtomicReference<AudioRecoveryAttribution?>()
        private var recoveryFormat: AudioFormat? = null
        @Volatile private var activeVideoFormat: VideoFormat? = null
        @Volatile private var activeAudioFormat: AudioFormat? = null
        @Volatile private var recoveryKeyPts: Long? = null
        private var audioRecoveryAdmitted = false
        private var audioRecoveryCutoff = 0L
        private var keyProvedGeneration = 0L
        private var completedGeneration = 0L
        private var completedAudioEpoch = 0L
        @Volatile private var audioGeneration = 0L
            set(value) { field = value; isolationChanged() }
        private val liveGenerations = LiveReceiverGenerations()
        private fun liveCastCurrent(): Boolean =
            running.get() && connectionError.get() == null &&
                active.get() === this && sessionAccepted && accepted && !stopping.get() &&
                !terminalError && firstFailure.get() == null && !socket.isClosed

        private fun isolationWorkerCurrent(owner: VideoPlayer): Boolean =
            active.get() === this && sessionAccepted && accepted && !stopping.get() &&
                !terminalError && firstFailure.get() == null && video === owner &&
                videoGeneration == owner.generation && owner.diagnosticGeneration.toLong() == videoGeneration &&
                (protocolVersion != WireV4.VERSION || v4VideoProofCurrent(owner))

        private fun v4VideoProofCurrent(owner: VideoPlayer): Boolean {
            val proof = v4VideoProof.get() ?: return false
            return liveCastCurrent() && video === owner && proof.third === owner &&
                proof.second == videoGeneration && v4Lanes?.current(proof.first, proof.second, owner) == true
        }

        private fun v4AudioProofCurrent(owner: AudioPlayer): Boolean {
            val proof = v4AudioProof.get() ?: return false
            return liveCastCurrent() && audio === owner && audioV4Lease === proof.lease &&
                proof.owner === owner && proof.generation == audioGeneration && proof.epoch == audioEpoch &&
                v4Lanes?.current(proof.lease, proof.generation, owner) == true
        }

        private fun v4VideoDiagnosticReady(): Boolean {
            val owner = video
            return liveCastCurrent() && owner != null && tracksReady && !videoRecovering &&
                videoRecoveryAt == 0L && v4VideoProofCurrent(owner)
        }

        private fun v4AudioDiagnosticReady(): Boolean {
            val owner = audio
            return liveCastCurrent() && owner != null && trackInitiallyReady(2) &&
                !audioRecovering && audioRecoveryAt == 0L && v4AudioProofCurrent(owner)
        }

        private fun samplePassiveIsolationInspection(): Pair<JSONObject, () -> Boolean>? {
            if (protocolVersion != WireV4.VERSION || !liveCastCurrent() ||
                OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT !in sessionOptionalFeatures)
                return null
            val settings = request ?: return null
            val features = sessionOptionalFeatures
            val videoOwner = video
            val audioOwner = audio
            val videoGen = videoGeneration
            val audioGen = audioGeneration
            val epoch = audioEpoch
            val videoIsRecovering = videoRecovering
            val audioIsRecovering = audioRecovering
            val videoRecoveryStartedAt = videoRecoveryAt
            val audioRecoveryStartedAt = audioRecoveryAt
            val videoInitiallyReady = trackInitiallyReady(1)
            val audioInitiallyReady = trackInitiallyReady(2)
            val bothTracksReady = tracksReady
            val videoProof = v4VideoProof.get()
            val videoIdentity = v4VideoIdentity.get()
            val audioProof = v4AudioProof.get()
            val leases = videoProof?.first to audioV4Lease
            val videoController = videoIsolation.get()
            val audioController = audioIsolation.get()
            val coordinator = isolationCoordinator.get()
            val videoState = videoController?.passiveStatus()
            val audioState = audioController?.passiveStatus()
            val shared = coordinator?.passiveStatus()
            val videoReady = videoOwner != null && videoIdentity?.proof === videoProof &&
                v4VideoProofCurrent(videoOwner)
            val audioReady = audioOwner != null && v4AudioProofCurrent(audioOwner)
            val videoLeaseCurrent = videoOwner != null && leases.first != null &&
                videoProof?.third === videoOwner && v4Lanes?.current(leases.first!!, videoGen, videoOwner) == true
            val audioLeaseCurrent = audioOwner != null && leases.second != null &&
                v4Lanes?.current(leases.second!!, audioGen, audioOwner) == true
            fun initial(ready: Boolean) = JSONObject()
                .put("revision", "0")
                .put("mode", if (ready) "NORMAL" else "UNKNOWN")
                .put("targetMode", if (ready) "NORMAL" else "UNKNOWN")
                .put("transition", if (ready) "idle" else "unavailable")
                .put("experimentSequence", JSONObject.NULL).put("experimentCut", JSONObject.NULL)
                .put("leaseDeadlineNs", JSONObject.NULL)
                .put("leaseRemainingMs", JSONObject.NULL).put("coverage", "unknown")
                .put("coverageEpoch", JSONObject.NULL)
                .put("normalRecoveryConfirmed", false)
            val videoStatus = videoState?.first ?: initial(videoReady && tracksReady &&
                !videoRecovering && videoRecoveryAt == 0L)
            val audioStatus = audioState?.first ?: initial(audioReady && trackInitiallyReady(2) &&
                !audioRecovering && audioRecoveryAt == 0L)
            fun owner(lease: ReceiverV4Lanes.Lease?, generation: Long, localEpoch: Long?): Any =
                if (lease == null || generation !in 1..Int.MAX_VALUE.toLong()) JSONObject.NULL else JSONObject()
                    .put("generation", generation.toInt()).put("incarnation", lease.identity.incarnation)
                    .put("epoch", localEpoch?.toString() ?: JSONObject.NULL)
            fun eligibility(id: String, enabled: Boolean, supported: Boolean, ready: Boolean): String = when {
                id !in features -> "unsupported"
                !enabled -> "unavailable"
                !supported -> "unsupported"
                !ready -> "unavailable"
                else -> "eligible"
            }
            val videoReadyForCut = videoReady && tracksReady && videoStatus.optString("mode") == "NORMAL" &&
                streamRecovery && !videoRecovering && videoRecoveryAt == 0L
            val videoEligibility = JSONObject()
                .put("receiveDrop", eligibility("diagnostic.video.receiveDrop.v1", videoOwner != null, true, videoReadyForCut))
                .put("queueDrop", eligibility("diagnostic.video.queueDrop.v1", videoOwner != null, true, videoReadyForCut))
                .put("decodeDrop", eligibility("diagnostic.video.decodeDrop.v1", videoOwner != null,
                    OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_KEY_REQUEST in features, videoReadyForCut))
            val audioEligible = audioOwner?.isolationCodec == "pcm" && audioOwner.supportsIsolationOutputFence()
            val audioReadyForCut = audioReady && trackInitiallyReady(2) && audioStatus.optString("mode") == "NORMAL" &&
                streamRecovery && videoClockNegotiated && !audioRecovering && audioRecoveryAt == 0L
            val audioEligibility = JSONObject()
                .put("receiveDrop", eligibility("diagnostic.audio.receiveDrop.v1", audioOwner != null, audioEligible, audioReadyForCut))
                .put("queueDrop", eligibility("diagnostic.audio.queueDrop.v1", audioOwner != null, audioEligible, audioReadyForCut))
                .put("outputDrop", eligibility("diagnostic.audio.outputDrop.v1", audioOwner != null, audioEligible, audioReadyForCut))
            val videoProofKind = if (videoReady && videoStatus.optString("mode") == "NORMAL")
                "video-complete-written" else "none"
            val videoProofIdentity = if (videoProofKind != "none")
                JSONObject().put("session", session.toString())
                    .put("generation", checkNotNull(videoProof).second.toInt())
                    .put("incarnation", videoProof.first.identity.incarnation)
                    .put("keyPtsUs", checkNotNull(videoIdentity).keyPtsUs) else JSONObject.NULL
            val videoRestored = videoStatus.optBoolean("normalRecoveryConfirmed") && videoProofKind != "none"
            val videoTrack = videoStatus.put("track", 1)
                .put("normalRecoveryConfirmed", videoRestored)
                .put("owner", owner(leases.first.takeIf { videoLeaseCurrent }, videoGen, null))
                .put("eligibility", videoEligibility)
                .put("currentProof", videoProofKind).put("currentProofIdentity", videoProofIdentity)
                .put("normalProof", if (videoRestored) videoProofKind else "none")
                .put("normalProofIdentity", if (videoRestored) videoProofIdentity else JSONObject.NULL)
            val audioProofKind = if (audioReady && audioStatus.optString("mode") == "NORMAL")
                audioProof?.kind ?: "none" else "none"
            val audioProofIdentity = if (audioProofKind != "none") {
                val proof = checkNotNull(audioProof)
                JSONObject().put("session", session.toString()).put("generation", proof.generation.toInt())
                    .put("incarnation", proof.lease.identity.incarnation).put("epoch", proof.epoch.toString())
                    .put("audioPtsUs", proof.ptsUs).put("readyNonce", proof.readyNonce ?: JSONObject.NULL)
                    .put("audioOrigin", proof.audioOrigin ?: JSONObject.NULL)
                    .put("audioOriginEpoch", proof.audioOriginEpoch ?: JSONObject.NULL)
            } else JSONObject.NULL
            val audioRestored = audioStatus.optBoolean("normalRecoveryConfirmed") && audioProofKind != "none"
            val audioTrack = audioStatus.put("track", 2)
                .put("normalRecoveryConfirmed", audioRestored)
                .put("codec", audioOwner?.isolationCodec ?: JSONObject.NULL)
                .put("owner", owner(leases.second.takeIf { audioLeaseCurrent }, audioGen, epoch.takeIf { audioOwner != null }))
                .put("eligibility", audioEligibility)
                .put("currentProof", audioProofKind).put("currentProofIdentity", audioProofIdentity)
                .put("normalProof", if (audioRestored) audioProofKind else "none")
                .put("normalProofIdentity", if (audioRestored) audioProofIdentity else JSONObject.NULL)
            val published = shared?.first
            val selected = when (published?.track) { 1 -> videoStatus; 2 -> audioStatus; else -> null }
            val active = published != null && published.experiment > 0 &&
                selected?.optString("experimentSequence") == published.experiment.toString()
            if (active && selected?.optString("experimentCut") != published?.cut ||
                !active && (videoStatus.opt("experimentSequence") !== JSONObject.NULL ||
                    audioStatus.opt("experimentSequence") !== JSONObject.NULL)) return null
            val experiment = if (!active) JSONObject.NULL else JSONObject()
                .put("sequence", published!!.experiment.toString()).put("track", published.track)
                .put("cut", published.cut).put("transition", selected!!.getString("transition"))
                .put("leaseDeadlineNs", selected.opt("leaseDeadlineNs"))
                .put("leaseRemainingMs", selected.opt("leaseRemainingMs"))
            val result = JSONObject().put("status", "available").put("version", 1)
                .put("session", session.toString())
                .put("acceptedFeatures", JSONArray(features.sorted()))
                .put("sequence", (published?.sequence ?: 0).toString())
                .put("experiment", experiment).put("tracks", JSONArray().put(videoTrack).put(audioTrack))
            val fence = {
                liveCastCurrent() && request === settings && sessionOptionalFeatures == features &&
                    video === videoOwner && audio === audioOwner && videoGeneration == videoGen &&
                    audioGeneration == audioGen && audioEpoch == epoch && audioV4Lease === leases.second &&
                    videoRecovering == videoIsRecovering && audioRecovering == audioIsRecovering &&
                    videoRecoveryAt == videoRecoveryStartedAt && audioRecoveryAt == audioRecoveryStartedAt &&
                    trackInitiallyReady(1) == videoInitiallyReady && trackInitiallyReady(2) == audioInitiallyReady &&
                    tracksReady == bothTracksReady &&
                    v4VideoProof.get() === videoProof && v4VideoIdentity.get() === videoIdentity &&
                    v4AudioProof.get() === audioProof &&
                    (videoOwner != null && videoIdentity?.proof === videoProof &&
                        v4VideoProofCurrent(videoOwner)) == videoReady &&
                    (audioOwner != null && v4AudioProofCurrent(audioOwner)) == audioReady &&
                    (videoOwner != null && leases.first != null && videoProof?.third === videoOwner &&
                        v4Lanes?.current(leases.first!!, videoGen, videoOwner) == true) == videoLeaseCurrent &&
                    (audioOwner != null && leases.second != null &&
                        v4Lanes?.current(leases.second!!, audioGen, audioOwner) == true) == audioLeaseCurrent &&
                    videoIsolation.get() === videoController && audioIsolation.get() === audioController &&
                    isolationCoordinator.get() === coordinator &&
                    (videoState?.second?.invoke() ?: true) && (audioState?.second?.invoke() ?: true) &&
                    (shared?.second?.invoke() ?: true)
            }
            return if (fence()) result to fence else null
        }

        private fun liveRecordCurrent(): Boolean =
            liveCastCurrent() || liveTailReserved.get() && !terminalError && !socket.isClosed &&
                (active.get() === this || liveTailDetached && active.get() == null &&
                    diagnosticTail.get()?.current() == true)

        private fun reserveLiveTail() {
            if (liveTailNegotiated && liveDiagnosticBridge?.isOpen() == true && !terminalError)
                liveTailReserved.set(true)
        }

        private fun createLiveDiagnosticBridge(prepared: DiagnosticRecorder.PreparedReceiver?):
            ReceiverLiveDiagnosticBridge {
            lateinit var created: ReceiverLiveDiagnosticBridge
            val ownedIsolation = AtomicReference<Pair<Int, Long>?>()
            fun videoController(): ReceiverVideoIsolation =
                checkNotNull(videoIsolation.updateAndGet { existing -> existing ?: ReceiverVideoIsolation(
                    session, ::liveCastCurrent, { liveWorker(1) as? VideoPlayer }, ::isolationWorkerCurrent,
                    recover = ::recoverIsolationVideo,
                    recovered = { previous ->
                        withTrackLock(1) {
                            protocolVersion != WireV4.VERSION && liveCastCurrent() &&
                                videoGeneration > previous && video?.generation == videoGeneration &&
                                !videoRecovering && videoRecoveryAt == 0L && keyProvedGeneration == videoGeneration
                        }
                    },
                    predecodeSupported = { streamRecovery && !videoRecovering && videoRecoveryAt == 0L },
                    normalReady = {
                        if (protocolVersion == WireV4.VERSION) v4VideoDiagnosticReady() else withTrackLock(1) {
                            liveCastCurrent() && video != null && tracksReady &&
                                !videoRecovering && videoRecoveryAt == 0L
                        }
                    }, reportFailure = { line ->
                        try { recoveryExecutor.execute { onDiscoveryDiagnostic(line) } }
                        catch (_: java.util.concurrent.RejectedExecutionException) { }
                    }, cutSupported = { cut ->
                        protocolVersion != WireV4.VERSION || when (cut) {
                            "RECEIVE_DROP" -> "diagnostic.video.receiveDrop.v1" in sessionOptionalFeatures
                            "QUEUE_DROP" -> "diagnostic.video.queueDrop.v1" in sessionOptionalFeatures
                            "DECODE_DROP" -> "diagnostic.video.decodeDrop.v1" in sessionOptionalFeatures &&
                                OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_KEY_REQUEST in sessionOptionalFeatures
                            else -> false
                        }
                    }, v4Handoff = protocolVersion == WireV4.VERSION,
                    passiveReady = ::v4VideoDiagnosticReady,
                    requestKeyFrame = { owner, fence ->
                        val proof = v4VideoProof.get()
                        if (proof == null || proof.third !== owner || !isolationWorkerCurrent(owner)) false
                        else try {
                            offerTrackControl(1, Message.json(Type.STATUS, JSONObject()
                                .put("state", "diagnostic-video-key-request").put("message", "Isolation decoder flush")
                                .put("track", 1).put("generation", proof.second.toInt())
                                .put("incarnation", proof.first.identity.incarnation), session),
                                current = { fence() && v4VideoProof.get() === proof &&
                                    isolationWorkerCurrent(owner) })
                        } catch (_: QueueCongestionException) { false }
                    }, stateChanged = ::isolationChanged) })
            fun audioController(): ReceiverAudioIsolation =
                checkNotNull(audioIsolation.updateAndGet { existing -> existing ?: ReceiverAudioIsolation(
                    session, ::liveCastCurrent, { liveWorker(2) as? AudioPlayer },
                    workerCurrent = { owner, epoch ->
                        liveCastCurrent() && audio === owner && audioEpoch == epoch &&
                            owner.diagnosticGeneration.toLong() == audioGeneration &&
                            (protocolVersion != WireV4.VERSION || audioV4Lease?.let {
                                v4Lanes?.current(it, audioGeneration, owner)
                            } == true)
                    }, epoch = { audioEpoch },
                    supported = { streamRecovery && videoClockNegotiated && !audioRecovering && audioRecoveryAt == 0L },
                    normalReady = {
                        if (protocolVersion == WireV4.VERSION) v4AudioDiagnosticReady() else withTrackLock(2) {
                            liveCastCurrent() && audio != null && trackInitiallyReady(2) &&
                                !audioRecovering && audioRecoveryAt == 0L
                        }
                    }, recover = ::recoverIsolationAudio,
                    recovered = { previousGeneration, previousEpoch ->
                        withTrackLock(2) {
                            liveCastCurrent() && audioGeneration > previousGeneration && audioEpoch > previousEpoch &&
                                audio != null && !audioRecovering && audioRecoveryAt == 0L &&
                                completedAudioEpoch == audioEpoch
                        }
                    }, v4Handoff = protocolVersion == WireV4.VERSION,
                    cutSupported = { cut ->
                        when (cut) {
                            "RECEIVE_DROP" -> "diagnostic.audio.receiveDrop.v1" in sessionOptionalFeatures
                            "QUEUE_DROP" -> "diagnostic.audio.queueDrop.v1" in sessionOptionalFeatures
                            "OUTPUT_DROP" -> "diagnostic.audio.outputDrop.v1" in sessionOptionalFeatures
                            else -> false
                        }
                    }, incarnation = { owner ->
                        audioV4Lease?.takeIf { audio === owner }?.identity?.incarnation ?: 0
                    }, passiveReady = ::v4AudioDiagnosticReady, stateChanged = ::isolationChanged) })
            val isolation = checkNotNull(isolationCoordinator.updateAndGet { existing ->
                existing ?: ReceiverIsolationCoordinator(session, ::liveCastCurrent,
                setVideo = { command, expectedExperiment ->
                    videoController().setMode(command, expectedExperiment)
                }, videoStatus = { videoController().status() },
                restoreVideo = { videoController().restore(it) },
                setAudio = { command, expectedExperiment ->
                    if (protocolVersion == WireV4.VERSION && command.opt("cut") == "DECODE_DROP")
                        JSONObject().put("status", "error").put("code", "UNSUPPORTED")
                    else audioController().setMode(command, expectedExperiment)
                }, audioStatus = { audioController().status() },
                restoreAudio = { audioController().restore(it) },
                videoOutcome = { videoController().experimentOutcome(it) },
                audioOutcome = { audioController().experimentOutcome(it) }, stateChanged = ::isolationChanged)
            })
            created = ReceiverLiveDiagnosticBridge(
                { liveDiagnosticBridge === created && liveRecordCurrent() },
                {
                    if (prepared != null) {
                        AdmittedLiveDiagnosticSource.adoptReceiver(RemoteDiagnostics.recorder, session,
                            prepared, { liveDiagnosticBridge === created && liveRecordCurrent() })
                    } else {
                        val settings = checkNotNull(request)
                        AdmittedLiveDiagnosticSource.attach(RemoteDiagnostics.recorder, session,
                            { liveDiagnosticBridge === created && liveRecordCurrent() },
                            DiagnosticRecorder.capabilities.getValue("receiver"),
                            LiveTrackApplicability(if (settings.videoEnabled) "enabled" else "disabled",
                                if (settings.audioCodec != null) "enabled" else "disabled"),
                            { (liveWorker(2) as? AudioPlayer)?.let(::PlayerLiveAudioSource) },
                            { track -> liveWorker(track)?.liveQueueSource() })
                    }
                },
                { result, fence ->
                    val message = Message.json(Type.STATUS, result, session)
                    if (liveTailDetached) {
                        if (fence() && diagnosticTail.get()?.current() == true) {
                            if (protocolVersion == WireV4.VERSION) WireV4.write(socket.outputStream, message)
                            else Wire.write(socket.outputStream, message)
                        }
                    } else checkNotNull(writer).offer(message, fence)
                },
                initialFence = { prepared?.owner?.set(false) },
                initialCleanup = {
                    prepared?.let { RemoteDiagnostics.recorder.retireLiveCapture(it.capture.id, it.owner) }
                }, prearmed = prepared != null,
                setVideoMode = { command ->
                    val result = isolation.setMode(command)
                    if (result.opt("status") == "accepted" && command.opt("cut") != "NORMAL") {
                        val track = command.opt("track") as? Int
                        val sequence = (command.opt("sequence") as? String)?.toLongOrNull()
                        if (track != null && sequence != null) {
                            ownedIsolation.set(track to sequence)
                            if (!created.isOpen()) isolation.restore(track, sequence)
                        }
                    }
                    result
                },
                restoreVideoMode = { ownedIsolation.get()?.let { isolation.restore(it.first, it.second) } })
            liveDiagnosticBridge = created
            isolationChanged()
            return created
        }

        private fun handoffLiveTail(): Boolean {
            val bridge = liveDiagnosticBridge ?: return false
            if (!liveTailReserved.get() || terminalError || socket.isClosed || !running.get()) return false
            lateinit var tail: ReceiverDiagnosticTail
            tail = ReceiverDiagnosticTail(socket, session, bridge,
                { running.get() && diagnosticTail.get() === tail &&
                    (active.get() == null || active.get() === this) },
                { if (protocolVersion == WireV4.VERSION) WireV4.read(socket.inputStream)
                  else Wire.read(socket.inputStream) },
                { diagnosticTail.compareAndSet(tail, null) })
            if (!diagnosticTail.compareAndSet(null, tail)) return false
            liveTailDetached = true
            if (tail.start()) return true
            liveTailDetached = false
            tail.close()
            return false
        }

        private fun liveGenerationObservation(): List<Pair<Int, Int>>? {
            if (!liveCastCurrent()) return null
            return liveGenerations.read { videoGeneration to audioGeneration }?.takeIf { liveCastCurrent() }
        }

        private fun liveWorker(track: Int): TrackWorker? {
            if (!liveCastCurrent()) return null
            val generation = when (track) { 1 -> videoGeneration; 2 -> audioGeneration; else -> return null }
            val worker = when (track) { 1 -> video; else -> audio } ?: return null
            return worker.takeIf {
                generation in 1..Int.MAX_VALUE.toLong() && it.diagnosticGeneration.toLong() == generation &&
                    (if (track == 1) video === it && videoGeneration == generation
                    else audio === it && audioGeneration == generation) && liveCastCurrent()
            }
        }
        @Volatile private var retiredAudioGeneration = 0L
        private var audioPacketTiming: AudioPacketTiming? = null
        @Volatile private var retiredVideoThrough = 0L
        @Volatile private var audioEpoch = 0L
            set(value) { field = value; isolationChanged() }
        @Volatile private var retiredAudioThrough = 0L
        private val mediaLock = Any()
        private val mediaAttached = CountDownLatch(1)
        private val mediaChannels = arrayOfNulls<Connection>(2)
        private val v4NativeAttempts = java.util.concurrent.ConcurrentHashMap<ReceiverV4Lanes.Lease, ReceiverV4NativeAttempts.Attempt>()
        private val v4OutstandingAttempts = java.util.concurrent.ConcurrentHashMap.newKeySet<ReceiverV4NativeAttempts.Attempt>()
        private val v4RetirementExecutors = Array(3) { track ->
            Executors.newSingleThreadExecutor { action ->
                Thread(action, "receiver-v4-retire-$track").apply { isDaemon = true }
            }
        }
        private val mediaToken = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        @Volatile private var v4Lanes: ReceiverV4Lanes? = null
        @Volatile private var accepted = false
        // Media EOF revokes routing, not the admitted control session's final-telemetry contract.
        @Volatile private var sessionAccepted = false
        @Volatile private var mediaOwner: Connection? = null
        private var mediaTrack = 0
        @Volatile private var mediaLaneLease: ReceiverV4Lanes.Lease? = null
        @Volatile private var mediaV4Proof: ReceiverV4OutputProof? = null
        @Volatile private var v4NativeInstalled = false
        private val v4RecoveryRequested = AtomicBoolean()
        private val v4MediaWriteGate = Any()
        private var v4MediaAckWriting = false
        private var v4MediaCloseAfterWrite = false
        @Volatile private var v4MediaAckWriteAt: Long? = null

        private fun closeV4AudioTransport() {
            val close = synchronized(v4MediaWriteGate) {
                if (v4MediaAckWriting) {
                    v4MediaCloseAfterWrite = true
                    false
                } else true
            }
            if (close) closeTransport()
        }

        private fun attachMedia(hello: Message): Connection {
            session = hello.session
            val json = hello.json()
            val channel = json.string("channel", 16)
            protocolRequire(channel == "video" || channel == "audio", "Expected video or audio channel")
            val token = json.string("token", 64)
            val owner = active.get() ?: throw ProtocolException("PROTOCOL", "Unknown or retired media session")
            if (owner.proxyWritingReady && !owner.proxyReady) {
                val remaining = owner.requestReceivedNs + 5_000_000_000L - System.nanoTime()
                if (remaining > 0) owner.proxyReadyPublished.await(remaining, TimeUnit.NANOSECONDS)
            }
            protocolRequire(active.get() === owner && owner.accepted && !owner.stopping.get() &&
                hello.session == owner.session && token == owner.mediaToken,
                "Unknown or retired media session")
            var claim: ReceiverV4Lanes.Claim? = null
            var replacedConnection: Connection? = null
            val preparedClaim = if (protocolVersion == WireV4.VERSION)
                checkNotNull(owner.v4Lanes).prepareClaim(hello) else null
            try {
                owner.withMediaLock {
                    if (preparedClaim != null)
                        claim = checkNotNull(owner.v4Lanes).claim(preparedClaim, owner.pendingV4LaneCompletions.get())
                    val admittedClaim = claim
                    protocolRequire(active.get() === owner && owner.accepted && !owner.stopping.get() &&
                        hello.session == owner.session && token == owner.mediaToken &&
                        (owner.proxyOffer == null || owner.proxyReady) &&
                        (admittedClaim == null || owner.v4Lanes?.current(admittedClaim.lease) == true),
                        "Unknown or retired media session")
                    mediaTrack = admittedClaim?.lease?.identity?.track ?: if (channel == "video") 1 else 2
                    if (admittedClaim == null)
                        protocolRequire(owner.mediaChannels[mediaTrack - 1] == null, "Duplicate media channel")
                    else {
                        replacedConnection = owner.mediaChannels[mediaTrack - 1]
                        if (mediaTrack == 2) {
                            owner.lastAudioRecovery.updateAndGet { last ->
                                when {
                                    last == null -> null
                                    last.replacement != null || admittedClaim.lease.identity.incarnation <= last.requested -> null
                                    else -> last.copy(replacement = admittedClaim.lease.identity.incarnation)
                                }
                            }
                        }
                    }
                    mediaOwner = owner
                    mediaLaneLease = admittedClaim?.lease
                    owner.mediaChannels[mediaTrack - 1] = this
                    if (admittedClaim == null && owner.mediaChannels.all { it != null }) owner.mediaAttached.countDown()
                    admittedClaim?.replaced?.let(owner::retireV4Attempt)
                }
            } catch (error: Exception) {
                claim?.let {
                    owner.withMediaLock {
                        owner.v4Lanes?.retire(it.lease, owner.pendingV4LaneCompletions.get())?.let(owner::retireV4Attempt)
                        it.replaced?.let(owner::retireV4Attempt)
                    }
                }
                throw error
            }
            if (claim != null) {
                replacedConnection?.closeTransport()
            }
            return owner
        }

        private fun runProxyLane(hello: Message) {
            val owner = active.get() ?: throw ProtocolException("PROTOCOL", "No diagnostic owner")
            val offer: DiagnosticProxyNegotiation.Offer
            val capture: String
            val token: String
            val reservation: ConnectionPool.DiagnosticReservation
            val remaining: Int
            val laneAdmittedNs: Long
            synchronized(owner.mediaLock) {
                offer = owner.proxyOffer ?: throw ProtocolException("PROTOCOL", "No diagnostic offer")
                capture = owner.proxyCaptureId ?: throw ProtocolException("PROTOCOL", "No diagnostic capture")
                token = owner.proxyLaneToken ?: throw ProtocolException("PROTOCOL", "No diagnostic token")
                protocolRequire(active.get() === owner && owner.accepted && owner.proxyGate.get() &&
                    !owner.stopping.get() && !owner.socket.isClosed && owner.proxyLane == null &&
                    System.nanoTime() - owner.requestReceivedNs < 5_000_000_000L,
                    "Diagnostic owner no longer active")
                remaining = DiagnosticProxyNegotiation.laneHello(hello.json(), hello.session, offer, token)
                owner.proxyLane = this
                reservation = clients.reclassifyDiagnostic(this) ?: run {
                    owner.proxyLane = null
                    throw ProtocolException("BUSY", "Diagnostic lane unavailable")
                }
                laneAdmittedNs = System.nanoTime()
            }
            session = hello.session
            var writerSubmitted = false
            try {
            val expiry = try { proxyRecorder.shortenAdmittedReceiver(capture, remaining, helloReceivedNs) }
            catch (e: Exception) {
                reservation.writerExited()
                owner.proxyGate.set(false)
                throw e
            }
            val stages = JSONArray()
            listOf(owner.socketAcceptedNs, owner.helloReceivedNs, owner.helloValidatedNs,
                owner.helloReplyQueuedNs, owner.requestReceivedNs, owner.ownerAdmittedNs,
                owner.proxyCaptureStartedNs, laneAdmittedNs).forEachIndexed { index, timestamp ->
                stages.put(JSONObject().put("stage", DiagnosticProxyNegotiation.stages[index])
                    .put("monoNs", timestamp.toString()))
            }
            val bootstrap = JSONObject().put("session", session.toString()).put("pairId", offer.pairId)
                .put("captureId", capture).put("clockId", proxyRecorder.clockId)
                .put("complete", true).put("loss", false).put("stages", stages)
            DiagnosticProxyNegotiation.validateBootstrap(bootstrap, session, offer.pairId, capture, proxyRecorder.clockId)
            val ready = JSONObject().put("version", DiagnosticProxyNegotiation.VERSION).put("state", "ready")
                .put("pairId", offer.pairId).put("armGeneration", offer.generation.toString())
                .put("captureId", capture).put("clockId", proxyRecorder.clockId).put("bootstrap", bootstrap)
            try {
                proxyWriter.execute {
                    try { writeProxy(owner, offer, capture, expiry, ready) }
                    catch (e: Exception) {
                        onDiscoveryDiagnostic("event=DIAGNOSTIC_WRITER_FAILED exception=${e.javaClass.simpleName}")
                    } finally {
                        owner.proxyGate.set(false)
                        owner.proxyCaptureGate.set(false)
                        try {
                            try { socket.close() } catch (_: IOException) {}
                            discardProxyCapture(capture, "lane_closed")
                        } finally { reservation.writerExited() }
                    }
                }
                writerSubmitted = true
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                reservation.writerExited()
                owner.proxyGate.set(false)
                throw ProtocolException("BUSY", "Diagnostic writer unavailable")
            }
            socket.soTimeout = 0
            val binding = DiagnosticProxyWire.Binding(offer.pairId, session, offer.generation, capture)
            try {
                proxyBeforeRead()
                while (owner.proxyGate.get() && !socket.isClosed) {
                    val frame = DiagnosticProxyWire.readFrame(socket.inputStream) ?: break
                    DiagnosticProxyWire.validateIdentity(frame, binding)
                    when (frame.getString("type")) {
                        "END" -> {
                            protocolRequire(frame.keys().asSequence().toSet() ==
                                setOf("v", "type", "pairId", "session", "armGeneration", "captureId"),
                                "Invalid END fields")
                            break
                        }
                        "CLOCK_REQUEST" -> {
                            protocolRequire(frame.keys().asSequence().toSet() ==
                                setOf("v", "type", "pairId", "session", "armGeneration", "captureId", "requestId"),
                                "Invalid CLOCK_REQUEST fields")
                            val requestId = frame.string("requestId", 64)
                            protocolRequire(requestId.isNotEmpty(), "Invalid clock request")
                            val response = proxyFrame(offer, capture, "CLOCK_RESPONSE")
                                .put("requestId", requestId).put("receiveNs", System.nanoTime().toString())
                                .put("clockId", proxyRecorder.clockId)
                            protocolRequire(proxyControls.offer(response), "Diagnostic control queue full")
                            proxyWake.offer(Unit)
                        }
                        else -> throw ProtocolException("PROTOCOL", "Unexpected diagnostic lane message")
                    }
                }
            } finally {
                owner.proxyGate.set(false)
                owner.proxyCaptureGate.set(false)
                proxyWake.offer(Unit)
            }
            } finally {
                if (!writerSubmitted) {
                    reservation.writerExited()
                    owner.withMediaLock {
                        if (owner.proxyLane === this) owner.proxyLane = null
                    }
                    owner.closeProxy()
                }
            }
        }

        private fun proxyFrame(offer: DiagnosticProxyNegotiation.Offer, capture: String, type: String) =
            JSONObject().put("v", 2).put("type", type).put("pairId", offer.pairId)
                .put("session", offer.session.toString()).put("armGeneration", offer.generation.toString())
                .put("captureId", capture)

        private fun terminalFailureProxyRecord(record: JSONObject): Boolean =
            record.optString("kind") == "SESSION" &&
                record.optJSONObject("data")?.optString("stage") == "failed"

        private fun writeProxy(owner: Connection, offer: DiagnosticProxyNegotiation.Offer, capture: String,
                               expiry: Long, ready: JSONObject) {
            val deadline = minOf(expiry, owner.requestReceivedNs + 5_000_000_000L)
            val setupNs = deadline - System.nanoTime()
            protocolRequire(setupNs > 0 && owner.proxyGate.get(), "Diagnostic setup expired", "TIMEOUT")
            val timeout = timer.schedule({ socket.close() }, setupNs, TimeUnit.NANOSECONDS)
            try {
                proxyBeforeReady()
                owner.proxyWritingReady = true
                try {
                    val reply = Message.json(Type.HELLO, ready, session)
                    if (protocolVersion == WireV4.VERSION) WireV4.write(socket.outputStream, reply)
                    else Wire.write(socket.outputStream, reply)
                    owner.proxyReady = true
                } finally { owner.proxyReadyPublished.countDown() }
            } finally { timeout.cancel(false) }
            val expiryTask = timer.schedule({
                owner.proxyGate.set(false)
                owner.proxyCaptureGate.set(false)
                try { socket.close() } catch (_: IOException) {}
            }, (expiry - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            val wake = timer.scheduleWithFixedDelay({ proxyWake.offer(Unit) }, 0, 100, TimeUnit.MILLISECONDS)
            val budget = proxyBudgetFactory()
            var cursor = 0L
            var pressureSent = false
            try {
                while (owner.proxyGate.get() && !socket.isClosed) {
                    proxyWake.take()
                    val retirement = owner.proxyRetirement.get()
                    if (retirement != null) {
                        proxyBeforeRetirementFlush()
                        flushProxyRetirement(owner, offer, capture, expiry, cursor, retirement, budget, pressureSent)
                        break
                    }
                    if (!pressureSent) pressureSent = sendAudioPressure(offer, capture, budget)
                    while (true) {
                        if (owner.proxyRetirement.get() != null) {
                            proxyWake.offer(Unit)
                            break
                        }
                        val control = proxyControls.poll() ?: break
                        control.put("sendNs", System.nanoTime().toString())
                        val controlBytes = control.toString().toByteArray(Charsets.UTF_8).size + 4
                        val protect = "tail.details" in offer.flags
                        val protectMarker = "audio.timing" in offer.flags && !pressureSent
                        if (!budget.tryAcquire(System.nanoTime(), 0, controlBytes,
                                reserveBytes = DiagnosticProxyWire.FRAME_BYTES + 4 +
                                    (if (protect) 4096 else 0) +
                                    (if (protectMarker) DiagnosticAudioTiming.MARKER_FRAME_BYTES else 0),
                                reserveSlots = 1 + (if (protect) 1 else 0) + (if (protectMarker) 1 else 0),
                                reserveRecords = if (protect) 1 else 0)) {
                            protocolRequire(proxyControls.offer(control), "Diagnostic control queue full")
                            break
                        }
                        writeProxyFrame(control)
                    }
                    proxyBeforeFetch()
                    if (owner.proxyRetirement.get() != null) {
                        proxyWake.offer(Unit)
                        continue
                    }
                    val page = proxyRecorder.fetch(capture, cursor, 32)
                    if (owner.proxyRetirement.get() != null) {
                        proxyWake.offer(Unit)
                        continue
                    }
                    val loss = proxyFrame(offer, capture, "LOSS").put("watermarks", page.getJSONObject("lossWatermarks"))
                    val lossBytes = loss.toString().toByteArray(Charsets.UTF_8).size + 4
                    val protect = "tail.details" in offer.flags
                    val protectMarker = "audio.timing" in offer.flags && !pressureSent
                    if (budget.tryAcquire(System.nanoTime(), 0, lossBytes,
                            reserveBytes = DiagnosticProxyWire.FRAME_BYTES + 4 +
                                (if (protect) 4096 else 0) +
                                (if (protectMarker) DiagnosticAudioTiming.MARKER_FRAME_BYTES else 0),
                            reserveSlots = 1 + (if (protect) 1 else 0) + (if (protectMarker) 1 else 0),
                            reserveRecords = if (protect) 1 else 0))
                        writeProxyFrame(loss)
                    val records = page.getJSONArray("records")
                    for (index in 0 until records.length()) {
                        if (owner.proxyRetirement.get() != null) {
                            proxyWake.offer(Unit)
                            break
                        }
                        if (!pressureSent && "audio.timing" in offer.flags)
                            pressureSent = sendAudioPressure(offer, capture, budget)
                        val record = records.getJSONObject(index)
                        DiagnosticProxyWire.validateSource(record, "receiver", offer.session.toString(),
                            capture, "video.timing" in offer.flags, "audio.timing" in offer.flags,
                            "audio.timing.work" in offer.flags, "audio.timing.detail" in offer.flags,
                            "audio.timing.owner" in offer.flags)
                        val frame = proxyFrame(offer, capture, "RECORD").put("record", record)
                        val bytes = frame.toString().toByteArray(Charsets.UTF_8).size + 4
                        protocolRequire(bytes <= DiagnosticProxyWire.FRAME_BYTES + 4, "Oversized diagnostic record frame")
                        val protect = "tail.details" in offer.flags && !terminalFailureProxyRecord(record)
                        val protectMarker = "audio.timing" in offer.flags && !pressureSent
                        if (!budget.tryAcquire(System.nanoTime(), 1, bytes,
                                reserveBytes = DiagnosticProxyWire.FRAME_BYTES + 4 +
                                    (if (protect) 4096 else 0) +
                                    (if (protectMarker) DiagnosticAudioTiming.MARKER_FRAME_BYTES else 0),
                                reserveSlots = 1 + (if (protect) 1 else 0) + (if (protectMarker) 1 else 0),
                                reserveRecords = if (protect) 1 else 0)) break
                        writeProxyFrame(frame)
                        cursor = DiagnosticProxyWire.decimal(record.opt("seq"))
                    }
                }
            } finally {
                wake.cancel(false)
                expiryTask.cancel(false)
            }
        }

        private fun writeProxyFrame(frame: JSONObject) {
            val timeout = timer.schedule({ socket.close() }, 2, TimeUnit.SECONDS)
            try { DiagnosticProxyWire.writeFrame(socket.outputStream, frame) }
            finally { timeout.cancel(false) }
        }

        private fun sendAudioPressure(offer: DiagnosticProxyNegotiation.Offer, capture: String,
                                      budget: DiagnosticDeliveryBudget): Boolean {
            if ("audio.timing" !in offer.flags) return false
            val marker = proxyRecorder.audioPressure(capture) ?: return false
            val frame = proxyFrame(offer, capture, "AUDIO_PRESSURE").put("marker",
                JSONObject().put("monoNs", marker.monoNs.toString()).put("session", marker.session.toString())
                    .put("generation", marker.generation).put("reason", marker.reason))
            val bytes = frame.toString().toByteArray(Charsets.UTF_8).size + 4
            protocolRequire(bytes <= DiagnosticAudioTiming.MARKER_FRAME_BYTES, "Oversized audio pressure marker")
            val protect = "tail.details" in offer.flags
            if (!budget.tryAcquire(System.nanoTime(), 0, bytes,
                    reserveBytes = DiagnosticProxyWire.FRAME_BYTES + 4 + if (protect) 4096 else 0,
                    reserveSlots = if (protect) 2 else 1, reserveRecords = if (protect) 1 else 0)) return false
            writeProxyFrame(frame)
            return true
        }

        private fun flushProxyRetirement(owner: Connection, offer: DiagnosticProxyNegotiation.Offer,
                                         capture: String, expiry: Long, after: Long,
                                         retirement: ProxyRetirement, budget: DiagnosticDeliveryBudget,
                                         pressureAlreadySent: Boolean) {
            val deadline = minOf(expiry, retirement.fenceNs + 100_000_000L)
            val remaining = deadline - proxyRetirementNow()
            if (remaining <= 0 || !owner.proxyGate.get() || socket.isClosed) return
            val timeout = timer.schedule({ socket.close() }, remaining, TimeUnit.NANOSECONDS)
            try {
                var pressureSent = pressureAlreadySent || sendAudioPressure(offer, capture, budget)
                val ended = proxyRecorder.finishAdmittedReceiver(capture, retirement.reason)
                var cursor = after
                var truncated = true
                var finalLoss: JSONObject? = null
                var cause: String? = null
                var unsentFirst: Long? = null
                var unsentLast: Long? = null
                var unsentCount = 0L
                val detailedTail = "tail.details" in offer.flags
                fun omitted(sequence: Long) {
                    if (unsentFirst == null) unsentFirst = sequence
                    unsentLast = sequence
                    unsentCount++
                }
                while (proxyRetirementNow() < deadline && owner.proxyGate.get() && !socket.isClosed) {
                    if (!pressureSent) pressureSent = sendAudioPressure(offer, capture, budget)
                    val page = proxyRecorder.fetch(capture, cursor, 32)
                    finalLoss = page.getJSONObject("lossWatermarks")
                    val records = page.getJSONArray("records")
                    var sent = 0
                    for (index in 0 until records.length()) {
                        if (!pressureSent && "audio.timing" in offer.flags)
                            pressureSent = sendAudioPressure(offer, capture, budget)
                        val record = records.getJSONObject(index)
                        val sequence = DiagnosticProxyWire.decimal(record.opt("seq"))
                        DiagnosticProxyWire.validateSource(record, "receiver", offer.session.toString(),
                            capture, "video.timing" in offer.flags, "audio.timing" in offer.flags,
                            "audio.timing.work" in offer.flags, "audio.timing.detail" in offer.flags,
                            "audio.timing.owner" in offer.flags)
                        val frame = proxyFrame(offer, capture, "RECORD").put("record", record)
                        val bytes = frame.toString().toByteArray(Charsets.UTF_8).size + 4
                        val critical = terminalFailureProxyRecord(record)
                        if (proxyRetirementNow() >= deadline - if (detailedTail) 5_000_000L else 0L) {
                            cause = "deadline"
                            break
                        }
                        val protect = detailedTail && !critical
                        val protectMarker = "audio.timing" in offer.flags && !pressureSent
                        if (!budget.tryAcquire(System.nanoTime(), 1, bytes,
                                reserveBytes = DiagnosticProxyWire.FRAME_BYTES + 4 +
                                    (if (protect) 4096 else 0) +
                                    (if (protectMarker) DiagnosticAudioTiming.MARKER_FRAME_BYTES else 0),
                                reserveSlots = 1 + (if (protect) 1 else 0) + (if (protectMarker) 1 else 0),
                                reserveRecords = if (protect) 1 else 0)) {
                            if (!detailedTail) break
                            cause = "budget"
                            omitted(sequence)
                            cursor = sequence
                            continue
                        }
                        DiagnosticProxyWire.writeFrame(socket.outputStream, frame)
                        cursor = sequence
                        sent++
                    }
                    if (cause == "deadline" || !detailedTail && sent != records.length()) break
                    if (!page.getBoolean("hasMore") && page.getInt("pendingRecords") == 0) {
                        truncated = cause != null
                        break
                    }
                    if (records.length() == 0) { cause = "source_pending"; break }
                }
                val loss = finalLoss ?: return
                if (proxyRetirementNow() >= deadline || !owner.proxyGate.get() || socket.isClosed) return
                if (!pressureSent) sendAudioPressure(offer, capture, budget)
                val terminal = proxyFrame(offer, capture, "ENDED").put("clockId", proxyRecorder.clockId)
                    .put("reason", retirement.reason).put("endedNs", ended.getString("endedNs"))
                    .put("mediaRetirement", if (retirement.succeeded) "succeeded" else "failed")
                    .put("ownershipCleanup", "unknown").put("tailTruncated", truncated)
                    .put("captureEnd", JSONObject().put("atNs", retirement.fenceNs.toString())
                        .put("reason", retirement.reason).put("complete", !truncated).put("truncated", truncated))
                    .put("sourceLoss", loss)
                if (detailedTail) {
                    val published = DiagnosticProxyWire.decimal(loss.opt("publishedSeq"))
                    if (cause == "deadline" && cursor < published) {
                        if (unsentFirst == null) unsentFirst = cursor + 1
                        unsentLast = published
                    }
                    terminal.put("tailDetails", JSONObject()
                        .put("cause", cause ?: JSONObject.NULL)
                        .put("stage", if (cause == "source_pending") "source" else if (cause != null) "delivery" else JSONObject.NULL)
                        .put("unsentFirstSeq", unsentFirst?.toString() ?: JSONObject.NULL)
                        .put("unsentLastSeq", unsentLast?.toString() ?: JSONObject.NULL)
                        .put("observedUnsentCount", "$unsentCount"))
                }
                val bytes = terminal.toString().toByteArray(Charsets.UTF_8).size + 4
                if (budget.tryAcquire(System.nanoTime(), 0, bytes)) {
                    DiagnosticProxyWire.writeFrame(socket.outputStream, terminal)
                    proxyTerminalWritten?.invoke(System.nanoTime())
                }
            } finally { timeout.cancel(false) }
        }

        private fun proxyRetired(succeeded: Boolean, fatal: Boolean) {
            if (proxyOffer == null) return
            val reason = if (fatal) "receiver_retired_fatal" else "receiver_retired_stop"
            val retired = ProxyRetirement(reason, succeeded, proxyRetirementNow())
            if (proxyRetirement.compareAndSet(null, retired)) {
                proxyCaptureGate.set(false)
                proxyLane?.proxyWake?.offer(Unit)
            }
            completeLocalProxyRetirement()
        }

        private fun completeLocalProxyRetirement() {
            val retirement = proxyRetirement.get() ?: return
            if (!receiverStopRequested || stopWrittenAt == null) return
            if (retirement.reason == "receiver_retired_stop" &&
                !terminalError && !proxyControlClosed.get()) proxyOrdinaryRetirementComplete = true
            // Legacy STOP can be written before media retirement; publish both before releasing its ACK.
            stopWritten.countDown()
        }

        private fun closeProxy() {
            if (proxyOffer == null) return
            proxyGate.set(false)
            proxyCaptureGate.set(false)
            val lane = proxyLane
            lane?.proxyWake?.offer(Unit)
            if (lane != null) {
                if (proxyLaneCloseStarted.compareAndSet(false, true)) {
                    val close = Runnable { try { lane.socket.close() } catch (_: IOException) {} }
                    try { proxyCloser.execute(close) }
                    catch (_: java.util.concurrent.RejectedExecutionException) {
                        Thread(close, "diagnostic-lane-close-fallback").apply { isDaemon = true; start() }
                    }
                }
                return
            }
            val capture = proxyCaptureId ?: return
            if (!proxyDiscardScheduled.compareAndSet(false, true)) return
            val claimed = AtomicBoolean()
            lateinit var discard: Runnable
            discard = Runnable {
                if (claimed.compareAndSet(false, true)) {
                    try { discardProxyCapture(capture, "control_closed") }
                    finally { synchronized(proxyDiscardLock) { pendingProxyDiscards.remove(discard) } }
                }
            }
            val runHere = synchronized(proxyDiscardLock) {
                if (drainingProxyDiscards) true else {
                    pendingProxyDiscards.add(discard)
                    try { timer.execute(discard) }
                    catch (_: java.util.concurrent.RejectedExecutionException) {
                        // Shutdown drains registered work even if the timer rejects it.
                    }
                    false
                }
            }
            if (runHere) discard.run()
        }

        private fun closeProxyAfterOrdinaryRetirement() {
            val retirement = proxyRetirement.get()
            if (!proxyOrdinaryRetirementComplete || retirement?.reason != "receiver_retired_stop" ||
                proxyLane == null || !proxyGate.get()) {
                closeProxy()
                return
            }

            if (!proxyRetirementCloseScheduled.compareAndSet(false, true)) return
            val remaining = retirement.fenceNs + 100_000_000L - proxyRetirementNow()
            if (remaining <= 0) {
                closeProxy()
                return
            }
            try {
                timer.schedule({ closeProxy() }, remaining, TimeUnit.NANOSECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                closeProxy()
            }
        }

        private fun closeProxyAfterFatalRetirement() {
            val retirement = proxyRetirement.get()
            if (retirement?.reason != "receiver_retired_fatal" || proxyLane == null || !proxyGate.get()) {
                closeProxy()
                return
            }
            if (!proxyRetirementCloseScheduled.compareAndSet(false, true)) return
            val remaining = retirement.fenceNs + 100_000_000L - proxyRetirementNow()
            if (remaining <= 0) {
                closeProxy()
                return
            }
            try { timer.schedule({ closeProxy() }, remaining, TimeUnit.NANOSECONDS) }
            catch (_: java.util.concurrent.RejectedExecutionException) { closeProxy() }
        }

        private fun fenceProxyControl() {
            proxyControlClosed.set(true)
            closeProxy()
        }

        private fun closeTransport() {
            dev.redrain.cast.capture.PrivateVideoCapture.invalidate(this)
            dev.redrain.cast.capture.PrivateAudioCapture.invalidate(this)
            retireLive()
            fenceProxyControl()
            socket.close()
        }

        private fun discardProxyCapture(id: String, reason: String) {
            try {
                proxyRecorder.finishAdmittedReceiver(id, reason)
                proxyRecorder.discardAdmittedReceiver(id)
            } catch (e: DiagnosticError) {
                onDiscoveryDiagnostic("event=DIAGNOSTIC_CAPTURE_CLEANUP_FAILED code=${e.code}")
            }
        }

        private fun readMedia(owner: Connection) {
            send(Type.HELLO, JSONObject().put("channel", if (mediaTrack == 1) "video" else "audio"))
            if (!owner.videoClockNegotiated)
                protocolRequire(owner.mediaAttached.await(10, TimeUnit.SECONDS),
                    "Both video and audio media connections are required", "TIMEOUT")
            socket.soTimeout = 0
            phase = "Media"
            while (running.get() && !socket.isClosed && (!owner.stopping.get() || owner.orderlyStop)) {
                val operations = RemoteDiagnostics.recorder.transportOperations(
                    "receiver", owner.session, mediaTrack == 2)
                if (mediaTrack == 2) RemoteDiagnostics.recorder.observe("receiver", owner.session,
                    DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.BEGIN, mediaTrack, operation = operations.audio,
                    point = DiagnosticPoint.READ)
                RemoteDiagnostics.recorder.observe("receiver", owner.session, DiagnosticKind.TRANSPORT_HEALTH,
                    DiagnosticStage.BEGIN, mediaTrack, operation = operations.health, point = DiagnosticPoint.READ)
                val message = try { read() } catch (e: Exception) {
                    if (mediaTrack == 2) RemoteDiagnostics.recorder.observe("receiver", owner.session,
                        DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.FAILED, mediaTrack,
                        operation = operations.audio,
                        reason = DiagnosticReason.FAILURE, point = DiagnosticPoint.READ)
                    RemoteDiagnostics.recorder.observe("receiver", owner.session, DiagnosticKind.TRANSPORT_HEALTH,
                        DiagnosticStage.FAILED, mediaTrack, operation = operations.health,
                        reason = DiagnosticReason.FAILURE, point = DiagnosticPoint.READ)
                    throw e
                }
                if (mediaTrack == 2) RemoteDiagnostics.recorder.observe("receiver", owner.session,
                    DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.COMPLETE, mediaTrack, message.generation.toInt(),
                    operations.audio, message.ptsUs, bytes = message.payload.size.toLong(), point = DiagnosticPoint.READ)
                RemoteDiagnostics.recorder.observe("receiver", owner.session, DiagnosticKind.TRANSPORT_HEALTH,
                    DiagnosticStage.COMPLETE, mediaTrack, message.generation.toInt(), operations.health, message.ptsUs,
                    bytes = message.payload.size.toLong(), point = DiagnosticPoint.READ)
                if (owner.stopping.get()) {
                    if (owner.orderlyStop) continue
                    return
                }
                val previousGeneration = owner.currentMediaGeneration(mediaTrack)
                try {
                    protocolRequire(message.session == owner.session && message.track == mediaTrack &&
                        (message.type == Type.STREAM_CONFIG ||
                            message.type == if (mediaTrack == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET),
                        "Packet does not belong to this media channel")
                    protocolRequire(mediaTrack == 1 || owner.request?.audioCodec != null, "Audio was not enabled")
                    if (message.type == Type.STREAM_CONFIG) owner.configure(message)
                    else owner.receiveMedia(message)
                } catch (e: Exception) {
                    if (owner.mediaFailed(e, mediaTrack, message.generation, previousGeneration)) return
                }
            }
        }

        private fun readMediaV4(owner: Connection) {
            val lease = checkNotNull(mediaLaneLease)
            val lanes = checkNotNull(owner.v4Lanes)
            var failureGeneration: Long? = null
            try {
                val acknowledgement = lanes.acknowledgement(lease) ?: return
                synchronized(v4MediaWriteGate) {
                    if (!lanes.current(lease)) return
                    v4MediaAckWriting = true
                    v4MediaAckWriteAt = now()
                }
                try {
                    WireV4.write(socket.outputStream, acknowledgement)
                } finally {
                    val close = synchronized(v4MediaWriteGate) {
                        v4MediaAckWriting = false
                        v4MediaAckWriteAt = null
                        v4MediaCloseAfterWrite
                    }
                    if (close) closeTransport()
                }
                if (!lanes.acknowledged(lease)) return
                socket.soTimeout = 0
                phase = "Media"
                while (running.get() && !socket.isClosed && (!owner.stopping.get() || owner.orderlyStop)) {
                    val message = read()
                    try {
                        if (owner.stopping.get()) {
                            if (owner.orderlyStop) continue
                            return
                        }
                        if (!lanes.current(lease)) return
                        protocolRequire(message.session == owner.session && message.track == mediaTrack,
                            "Packet does not belong to this media lane")
                        protocolRequire(mediaTrack == 1 || owner.request?.audioCodec != null,
                            "Audio was not enabled")
                        if (message.type == Type.STREAM_CONFIG) {
                            owner.configureV4(message, this, lease)
                        } else {
                            protocolRequire(message.type == if (mediaTrack == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET,
                                "Unexpected packet on media lane")
                            val admitted = owner.withTrackLock(mediaTrack) {
                                if (owner.stopping.get()) return@withTrackLock false
                                val worker = (if (mediaTrack == 1) owner.video else owner.audio)
                                    ?: throw ProtocolException("PROTOCOL", "Media arrived before track readiness")
                                protocolRequire(lanes.accepts(lease, message, worker),
                                    "Media arrived before lane readiness")
                                true
                            }
                            if (!admitted) continue
                            // A rejected AU leaves a dependency hole. An advancing CONFIG or a fresh
                            // incarnation must re-establish random access before more manual-sync video.
                            if (mediaTrack == 1 && v4RecoveryRequested.get() && owner.request?.estimatedAudioLed == true) {
                                owner.recordRecoveryFencedVideo(message, lease)
                                continue
                            }
                            owner.receiveMedia(message, this)
                        }
                    } catch (error: Exception) {
                        failureGeneration = message.generation
                        throw error
                    }
                }
            } catch (error: Exception) {
                if (owner.orderlyStop && !socket.isClosed &&
                    !(error is EOFException && readStartedAt == null)) owner.failOrderlyStop(error)
                else if (lanes.current(lease) && owner.accepted && !owner.stopping.get()) {
                    when (error) {
                        is ProtocolException, is ReceiverOrientationException ->
                            owner.fatalV4LaneIfCurrent(lease, error, failureGeneration)
                        is PlaybackException -> {
                            if (error.suppressed.isNotEmpty())
                                owner.fatalV4LaneIfCurrent(lease, error, failureGeneration)
                            else owner.retireV4Lane(lease, this, error)
                        }
                        is IOException -> owner.retireV4Lane(lease, this, error)
                        else -> owner.fatalV4LaneIfCurrent(lease, error, failureGeneration)
                    }
                }
            } finally {
                owner.detachV4Lane(this, lease)
            }
        }

        private fun fatalV4LaneIfCurrent(lease: ReceiverV4Lanes.Lease, error: Exception,
                                           failureGeneration: Long? = null) {
            withRetirementLock {
                withMediaLock {
                    if (v4Lanes?.current(lease) == true && accepted && !stopping.get())
                        terminateMediaFailure(error, failureTrack = lease.identity.track,
                            failureGeneration = failureGeneration ?: currentMediaGeneration(lease.identity.track),
                            checkGeneration = false)
                }
            }
        }

        private fun requestV4Recovery(worker: TrackWorker, generation: Long, epoch: Long,
                                      pressure: QueuePressure? = null,
                                      cause: StreamRecoveryProtocol.RecoveryCause? = null): Boolean {
            val owner = mediaOwner ?: return false
            val lease = mediaLaneLease ?: return false
            val registry = owner.v4Lanes ?: return false
            val track = mediaTrack
            fun current() = running.get() && active.get() === owner && owner.accepted &&
                !owner.stopping.get() && !owner.terminalError &&
                registry.current(lease, generation, worker) &&
                (if (track == 1) owner.video === worker && owner.videoGeneration == generation
                else owner.audio === worker && owner.audioGeneration == generation && owner.audioEpoch == epoch)
            if (!current()) return false
            val started = registry.withCurrent(lease, generation, worker) {
                if (!v4RecoveryRequested.compareAndSet(false, true)) false
                else registry.recoveryStarted(lease, generation, worker).also { admitted ->
                    if (admitted && track == 2) {
                        val recoveryCause = cause ?: pressure?.let(::recoveryCause)
                            ?: StreamRecoveryProtocol.RecoveryCause.DIAGNOSTIC_ISOLATION
                        owner.lastAudioRecovery.set(AudioRecoveryAttribution(lease.identity.incarnation,
                            AudioRecoveryStatistics("receiver", recoveryCause.wireName)))
                    }
                }
            } ?: return false
            if (!started) return current()
            val recoveryCause = cause ?: pressure?.let(::recoveryCause)
                ?: StreamRecoveryProtocol.RecoveryCause.DIAGNOSTIC_ISOLATION
            val request = Message.json(Type.STATUS, recoveryRequest(track, generation, recoveryCause, pressure)
                .put("incarnation", lease.identity.incarnation)
                .put("message", "Receiver is retiring a pressured track lane"), owner.session)
            try {
                if (!owner.offerTrackControl(track, request, current = { current() })) closeTransport()
            } catch (error: Exception) {
                onDiscoveryDiagnostic("event=V4_RECOVERY_REQUEST_UNAVAILABLE track=$track " +
                    "incarnation=${lease.identity.incarnation} error=${error.javaClass.simpleName}")
                closeTransport()
            }
            return true
        }

        private fun retireV4Lane(lease: ReceiverV4Lanes.Lease, lane: Connection, error: Exception) {
            withMediaLock {
                val retirement = v4Lanes?.retire(lease, pendingV4LaneCompletions.get()) ?: return
                if (mediaChannels[lease.identity.track - 1] === lane)
                    mediaChannels[lease.identity.track - 1] = null
                retireV4Attempt(retirement)
            }
            finishV4LaneRetirement(lease, lane, error)
        }

        private fun finishV4LaneRetirement(lease: ReceiverV4Lanes.Lease, lane: Connection, error: Exception) {
            lane.closeTransport()
            onDiscoveryDiagnostic("event=V4_LANE_RETIRED track=${lease.identity.track} " +
                "incarnation=${lease.identity.incarnation} error=${error.javaClass.simpleName}")
        }

        private fun detachV4Lane(lane: Connection, lease: ReceiverV4Lanes.Lease) {
            withMediaLock {
                if (mediaChannels[lease.identity.track - 1] === lane)
                    mediaChannels[lease.identity.track - 1] = null
                v4Lanes?.retire(lease, pendingV4LaneCompletions.get())?.let(::retireV4Attempt)
            }
        }

        private fun retireV4Attempt(retirement: ReceiverV4Lanes.Retirement): ReceiverV4NativeAttempts.Attempt? {
            val track = retirement.lease.identity.track
            val generation = retirement.sourceGeneration
            val worker = retirement.worker
            withMediaLock {
                val attempt = v4NativeAttempts[retirement.lease]
                attempt?.retire()
                val detached = withTrackLock(track) {
                    trackState(track).retireLane(track, retirement.lease.identity.incarnation)
                    if (worker == null) return@withTrackLock false
                    if (track == 1 && video === worker) {
                        dev.redrain.cast.capture.PrivateVideoCapture.invalidate(this)
                        video = null
                    }
                    else if (track == 2 && audio === worker) {
                        audio = null
                        audioV4Lease = null
                    }
                    else return@withTrackLock false
                    true
                }
                statisticsPublication = null
                if (detached && track == 1 && worker is VideoPlayer)
                    videoIsolation.get()?.v4OwnerRetired(worker)
                if (detached && track == 2 && worker is AudioPlayer)
                    audioIsolation.get()?.v4OwnerRetired(worker, attempt)
                if (detached && attempt != null && v4NativeAttempts.remove(retirement.lease, attempt)) {
                    try {
                        v4RetirementExecutors[track].execute {
                            try {
                                val finished = withPlaybackOperation(track) {
                                    finishV4Attempt(attempt) {
                                        retireResources {
                                            when (worker) {
                                                is VideoPlayer -> diagnosticRecoveryCall(track, generation, DiagnosticPoint.RECOVERY_RETIRE) {
                                                    try { worker.halt() } finally { videoOutput.release(worker) }
                                                }
                                                is AudioPlayer -> diagnosticRecoveryCall(track, generation, DiagnosticPoint.RECOVERY_RETIRE) {
                                                    try { worker.halt() } finally { worker.close() }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (finished) v4RetiredForTests(track, retirement.lease.identity.incarnation)
                            } catch (error: Throwable) {
                                resourceRetirementFailed.set(true)
                                if (error is InterruptedException) Thread.currentThread().interrupt()
                                if (track == 1 && worker is VideoPlayer)
                                    videoIsolation.get()?.v4RetirementFailed(worker)
                                if (track == 2 && worker is AudioPlayer)
                                    audioIsolation.get()?.v4RetirementFailed(worker)
                                onDiscoveryDiagnostic("event=V4_NATIVE_RETIRE_FAILED track=$track error=${error.javaClass.simpleName}")
                            }
                        }
                    } catch (error: java.util.concurrent.RejectedExecutionException) {
                        resourceRetirementFailed.set(true)
                        if (track == 1 && worker is VideoPlayer)
                            videoIsolation.get()?.v4RetirementFailed(worker)
                        if (track == 2 && worker is AudioPlayer)
                            audioIsolation.get()?.v4RetirementFailed(worker)
                        onDiscoveryDiagnostic("event=V4_NATIVE_RETIRE_REJECTED track=$track")
                    }
                }
                return attempt
            }
        }

        private fun retireExpiredV4Lanes(): Boolean {
            val lanes = v4Lanes ?: return false
            if (lanes.expiredVideo(now())) {
                val detail = "Video recovery exceeded its original ten-second deadline"
                terminateMediaFailure(ProtocolException("TIMEOUT", detail), detail, failureTrack = 1,
                    failureGeneration = videoGeneration, checkGeneration = false)
                return true
            }
            lanes.expiredAudio(now(), pendingV4LaneCompletions.get())?.let {
                disableV4Audio("TIMEOUT", "Audio recovery exceeded its original ten-second deadline", it)
            }
            val expired = withMediaLock {
                lanes.expire(now(), pendingV4LaneCompletions.get()).map { retirement ->
                    val lane = mediaChannels[retirement.lease.identity.track - 1]
                        ?.takeIf { it.mediaLaneLease === retirement.lease }
                    retireV4Attempt(retirement)
                    retirement to lane
                }
            }
            expired.forEach { (retirement, lane) ->
                val track = retirement.lease.identity.track
                lane?.closeTransport()
                onDiscoveryDiagnostic("event=V4_LANE_EXPIRED track=$track " +
                    "incarnation=${retirement.lease.identity.incarnation} generation=${retirement.sourceGeneration}")
            }
            return false
        }

        private fun disableV4Audio(code: String, detail: String,
                                   expired: ReceiverV4Lanes.Failure? = null,
                                   peer: org.screencopy.receiver.protocol.AudioTrackFailure? = null) {
            val (failure, lane) = withMediaLock { detachDisabledV4Audio(code, expired, peer) } ?: return
            finishV4AudioDisable(failure, lane, code, detail, peer)
        }

        private fun detachDisabledV4Audio(code: String, expired: ReceiverV4Lanes.Failure? = null,
                                          peer: org.screencopy.receiver.protocol.AudioTrackFailure? = null
        ): Pair<ReceiverV4Lanes.Failure, Connection?>? {
            val failure = expired ?: v4Lanes?.disableTrack(2, code, peer, pendingV4LaneCompletions.get()) ?: return null
            val lane = mediaChannels[1]
            mediaChannels[1] = null
            failure.retirement?.let(::retireV4Attempt)
            return failure to lane
        }

        private fun finishV4AudioDisable(failure: ReceiverV4Lanes.Failure, lane: Connection?,
                                         code: String, detail: String,
                                         peer: org.screencopy.receiver.protocol.AudioTrackFailure? = null) {
            dev.redrain.cast.capture.PrivateAudioCapture.invalidate(this)
            lane?.closeV4AudioTransport()
            if (peer == null && failure.generation > 0 && failure.incarnation > 0 &&
                accepted && !stopping.get()) {
                val message = org.screencopy.receiver.protocol.AudioTrackFailure(code, detail,
                    failure.generation.toInt(), failure.incarnation).message(session)
                try {
                    send(message)
                } catch (error: IllegalStateException) {
                    onStatus("Audio unavailable: $code",
                        "$detail; terminal notification could not be queued (${error.javaClass.simpleName})")
                } catch (error: QueueCongestionException) {
                    onStatus("Audio unavailable: $code",
                        "$detail; terminal notification queue is full (${error.javaClass.simpleName})")
                }
            }
            val consequence = if (request?.estimatedAudioLed == true) "audio sync lost; video paused."
                else "video and control remain independent."
            onStatus("Audio unavailable: $code", "$detail; $consequence")
            onDiscoveryDiagnostic("event=V4_AUDIO_UNAVAILABLE code=$code generation=${failure.generation} " +
                "incarnation=${failure.incarnation}")
        }

        private fun recordReceivedVideoStatistics(message: Message) {
            receivedVideo.incrementAndGet()
            videoPayload.addAndGet(message.payload.size.toLong())
            lastVideoPacketAt = now()
        }

        private fun recordRecoveryFencedVideo(message: Message, lease: ReceiverV4Lanes.Lease) {
            val current = withTrackLock(1) {
                if (!accepted || stopping.get() || active.get() !== this) return@withTrackLock false
                v4Lanes?.withCurrent(lease, message.generation) {
                    protocolRequire(videoRotation || message.flags <= 1, "Video rotation was not negotiated")
                    trackState(1).mediaLane(message, lease.identity.incarnation)
                    if (request?.receiverOptions?.playbackStats == true) recordReceivedVideoStatistics(message)
                    true
                } == true
            }
            if (!current) return
            val recorder = RemoteDiagnostics.recorder
            val generation = message.generation.toInt()
            val bytes = message.payload.size.toLong()
            val key = message.flags and 1 != 0
            recorder.video("receiver", session, generation, DiagnosticVideoStage.RECEIVED, message.ptsUs,
                bytes, keyFrame = key)
            recorder.video("receiver", session, generation, DiagnosticVideoStage.REJECTED, message.ptsUs,
                bytes, keyFrame = key, reason = DiagnosticReason.STALE)
        }

        private fun receiveMedia(message: Message, lane: Connection? = null) {
            TelemetryRegistry.evidence("receiver", session, message.track, message.generation.toInt(),
                IncidentEvidence.Stage.ADMISSION_BEGIN, message.ptsUs, message.payload.size.toLong())
            var admitted = false
            val ingressAtReceive = if (message.track == 1) video?.takeIf {
                it.generation == message.generation && videoGeneration == message.generation
            }?.isolationIngress else null
            val audioIngressAtReceive = if (message.track == 2 && audioGeneration == message.generation)
                audio?.isolationIngress else null
            try {
            if (message.track == 1) RemoteDiagnostics.recorder.video("receiver", session,
                message.generation.toInt(), DiagnosticVideoStage.RECEIVED, message.ptsUs,
                message.payload.size.toLong(), keyFrame = message.flags and 1 != 0)
            val videoFlags = if (message.track == 1) message.flags else 0
            val packet = AccessUnit(message.ptsUs, message.payload, videoFlags and 1 != 0,
                (videoFlags ushr 1) * 90)
            if (message.track == 2) {
                packet.diagnosticAudioTiming = RemoteDiagnostics.recorder.audioTiming(session)
                packet.diagnosticAudioTiming?.let { timing ->
                    packet.diagnosticPacketId = timing.packetId()
                    timing.record(System.nanoTime(), message.generation.toInt(), packet.diagnosticPacketId,
                        DiagnosticAudioTiming.RECEIVED, packet.ptsUs, packet.bytes.size.toLong())
                }
            }
            var admissionEpoch = 0L
            var recoveryKeyAccepted = false
            val snapshot = withTrackLock(message.track) {
                if (stopping.get()) return@withTrackLock null
                protocolRequire(accepted, "Session has ended")
                protocolRequire(message.track != 1 || videoRotation || message.flags <= 1, "Video rotation was not negotiated")
                val lease = lane?.mediaLaneLease
                if (lease == null) trackState(message.track).media(message)
                else {
                    val registry = v4Lanes ?: return@withTrackLock null
                    if (registry.withCurrent(lease, message.generation) {
                            trackState(message.track).mediaLane(message, lease.identity.incarnation)
                            true
                        } != true) return@withTrackLock null
                }
                if (request?.receiverOptions?.playbackStats == true) {
                    if (message.track == 1) {
                        recordReceivedVideoStatistics(message)
                    } else {
                        receivedAudio.incrementAndGet()
                        audioPayload.addAndGet(message.payload.size.toLong())
                        lastAudioPacketAt = now()
                    }
                }
                MediaValidationSnapshot(checkNotNull(request), if (message.track == 1) video else audio,
                    if (message.track == 1) videoGeneration else audioGeneration, audioEpoch,
                    if (message.track == 1) activeVideoFormat else null,
                    if (message.track == 2) activeAudioFormat else null,
                    if (message.track == 2) audioPacketTiming else null,
                    if (message.track == 1) videoRecovering else audioRecovering,
                    message.track == 1 && awaitingRecoveryKey,
                    message.track == 2 && audioRecoveryAdmitted,
                    if (message.track == 2) retiredAudioGeneration else 0, clock)
            }
            val validation = snapshot?.let { state -> runCatching {
                beforeMediaValidation(message.track)
                val audioEnd = if (streamRecovery && message.type == Type.AUDIO_PACKET)
                    checkNotNull(state.timing).endPts(packet.ptsUs, packet.bytes) else null
                val duration = if (message.type != Type.AUDIO_PACKET) -1L
                    else audioEnd?.minus(packet.ptsUs) ?:
                        checkNotNull(state.timing).diagnosticDurationUs(packet.bytes) ?: -1L
                if (message.type == Type.AUDIO_PACKET && state.settings.audioCodec == "raw")
                    protocolRequire(message.payload.size % 4 == 0, "Raw audio is not sample aligned")
                if (streamRecovery && message.type == Type.VIDEO_FRAME && state.recovering &&
                    state.awaitingKey && packet.keyFrame)
                    RandomAccessPoint.verify(state.settings.videoCodec, packet.bytes, checkNotNull(state.videoFormat).configuration)
                if (message.type == Type.VIDEO_FRAME && state.settings.videoCodec != "av1" &&
                    (!streamRecovery || !state.recovering || state.awaitingKey && packet.keyFrame))
                    protocolRequire(Configuration.annexB(message.payload), "Expected Annex B video access unit")
                val trimPosition = if (message.track == 2 && state.recovering && !state.audioAdmitted)
                    state.clock.recoveryTrimPositionUs() else null
                Triple(audioEnd, duration, trimPosition)
            }.onFailure { if (it !is Exception) throw it } }
            var audioDurationUs = -1L
            val target: TrackWorker? = withTrackLock(message.track) {
                val state = snapshot ?: return@withTrackLock null
                if (stopping.get() || !accepted || active.get() !== this || request !== state.settings ||
                    (if (message.track == 1) videoGeneration != state.generation || video !== state.worker ||
                        activeVideoFormat !== state.videoFormat
                    else audioGeneration != state.generation || audio !== state.worker || audioEpoch != state.audioEpoch ||
                        activeAudioFormat !== state.audioFormat || audioPacketTiming !== state.timing)) return@withTrackLock null
                if (if (message.track == 1) videoRecovering != state.recovering ||
                        awaitingRecoveryKey != state.awaitingKey
                    else (!state.recovering && audioRecovering) ||
                        (audioRecovering && audioRecoveryAdmitted != state.audioAdmitted)) return@withTrackLock null
                val (audioEnd, duration, trimPosition) = checkNotNull(validation).getOrThrow()
                audioDurationUs = duration
                if (streamRecovery && message.type == Type.VIDEO_FRAME && videoRecovering) {
                    if (!awaitingRecoveryKey || !packet.keyFrame) return@withTrackLock null
                    videoRecovering = false
                    awaitingRecoveryKey = false
                    recoveryKeyPts = packet.ptsUs
                    checkNotNull(video).discardOutputBeforePts = packet.ptsUs
                    recoveryKeyAccepted = true
                }
                if (streamRecovery && message.type == Type.AUDIO_PACKET && audioRecovering) {
                    if (message.generation <= retiredAudioGeneration) return@withTrackLock null
                    if (!audioRecoveryAdmitted) {
                        val cutoff = maxOf(audioRecoveryCutoff, trimPosition ?: audioRecoveryCutoff)
                        if (checkNotNull(audioEnd) <= checkNotNull(audioPacketTiming).windowStart(cutoff))
                            return@withTrackLock null
                        checkNotNull(audio).recoveryCutoffUs = cutoff
                        audioRecoveryAdmitted = true
                    }
                }
                val worker = if (message.type == Type.VIDEO_FRAME) checkNotNull(video)
                    else checkNotNull(audio).also { admissionEpoch = audioEpoch }
                val lease = lane?.mediaLaneLease
                if (lease != null) {
                    val registry = v4Lanes ?: return@withTrackLock null
                    if (!registry.current(lease, message.generation, worker))
                        return@withTrackLock null
                }
                worker
            }
            if (recoveryKeyAccepted)
                onDiscoveryDiagnostic("event=STREAM_RECOVERY_KEY track=1 generation=${message.generation} pts_us=${message.ptsUs}")
            if (recoveryKeyAccepted && lane?.mediaLaneLease != null &&
                lane.mediaV4Proof?.acceptedVideoKey(packet.ptsUs) != true) return
            if (target == null) {
                ingressAtReceive?.stale()
                audioIngressAtReceive?.stale()
                if (message.track == 1) RemoteDiagnostics.recorder.video("receiver", session,
                    message.generation.toInt(), DiagnosticVideoStage.REJECTED, message.ptsUs,
                    message.payload.size.toLong(), reason = DiagnosticReason.STALE)
                if (message.track == 2) RemoteDiagnostics.recorder.observe("receiver", session,
                    DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.REJECTED, 2, message.generation.toInt(),
                    pts = message.ptsUs, bytes = message.payload.size.toLong(), reason = DiagnosticReason.STALE)
                if (message.track == 2) packet.diagnosticAudioTiming?.record(System.nanoTime(),
                    message.generation.toInt(), packet.diagnosticPacketId, DiagnosticAudioTiming.DROPPED,
                    packet.ptsUs, packet.bytes.size.toLong())
                return
            }
            if (target is AudioPlayer) target.packetReceived(packet.ptsUs, packet.bytes.size)
            if (target is VideoPlayer) dev.redrain.cast.capture.PrivateVideoCapture.offer(
                this, session, message.generation, checkNotNull(snapshot?.videoFormat), packet)
            if (target is AudioPlayer) dev.redrain.cast.capture.PrivateAudioCapture.offer(
                this, session, message.generation, checkNotNull(snapshot?.audioFormat), packet)
            val ingress = (target as? VideoPlayer)?.isolationIngress
            val audioIngress = (target as? AudioPlayer)?.isolationIngress
            fun overlap(value: org.screencopy.receiver.media.VideoIsolationIngress) {
                val controller = videoIsolation.get()
                if (controller != null) controller.ingressOverlap(value) else value.overlap()
            }
            if (ingress != null && ingress !== ingressAtReceive) overlap(ingress)
            if (audioIngress != null && audioIngress !== audioIngressAtReceive) audioIngress.overlap()
            if (target.workerRetirementStarted) return
            if (ingress?.mode == VideoPlayer.IsolationMode.RECEIVE_DROP) {
                val receiver = target as VideoPlayer
                if (receiver.receiveIsolationCurrent(ingress)) {
                    ingress.validate(packet)
                    if (receiver.receiveIsolationCurrent(ingress) && video === target &&
                        videoGeneration == message.generation && liveCastCurrent() &&
                        (lane == null || lane.mediaLaneLease?.let {
                            v4Lanes?.current(it, message.generation, target) == true
                        } == true)) {
                        ingress.validated(packet)
                        ingress.completed(admission = null, intentional = true)
                        return
                    }
                }
                overlap(ingress)
            }
            if (audioIngress?.mode == AudioPlayer.IsolationMode.RECEIVE_DROP) {
                val receiver = target as AudioPlayer
                if (receiver.receiveIsolationCurrent(audioIngress) && audio === target &&
                    audioGeneration == message.generation && audioEpoch == admissionEpoch && liveCastCurrent() &&
                    (lane == null || lane.mediaLaneLease?.let {
                        v4Lanes?.current(it, message.generation, target) == true
                    } == true)) {
                    audioIngress.validated(packet)
                    audioIngress.completed(admission = null, intentional = true)
                    return
                }
                audioIngress.overlap()
            }
            // Admission may wait; never hold the other media lane behind a full track.
            var offerCompleted = false
            var expiredAudioHold: QueueCongestionException? = null
            try {
                ingress?.validated(packet)
                audioIngress?.validated(packet)
                val lease = lane?.mediaLaneLease
                val pressure = try {
                    if (!streamRecovery) { target.offer(packet, audioDurationUs); null }
                    else if (snapshot?.settings?.estimatedAudioLed == true && lane?.mediaLaneLease != null && target is VideoPlayer) {
                        try {
                            // Decide at first pressure, before declaring this AU rejected.
                            target.offerWithManualAudioHold(packet, audioDurationUs)
                        } catch (error: QueueCongestionException) {
                            if (stopping.get() || target.workerRetirementStarted) return
                            if (error.expiredIntentionalHold) expiredAudioHold = error
                            error.pressure
                        }
                    }
                    else if (snapshot?.settings?.windowsEstimatedAudioLed == true && lease != null && target is AudioPlayer)
                        target.tryOfferGuarded(packet, audioDurationUs) { enqueue ->
                            checkNotNull(v4Lanes).admitWindowsAudio(lease, message.generation, target, enqueue)
                        }
                    else target.tryOffer(packet, audioDurationUs)
                } finally {
                    val after = (target as? VideoPlayer)?.isolationIngress
                    if (after !== ingress) {
                        if (ingress != null) overlap(ingress)
                        if (after != null) overlap(after)
                    }
                    val audioAfter = (target as? AudioPlayer)?.isolationIngress
                    if (audioAfter !== audioIngress) {
                        audioIngress?.overlap()
                        audioAfter?.overlap()
                    }
                }
                offerCompleted = true
                admitted = pressure == null
                ingress?.completed(admission = pressure == null, intentional = false)
                audioIngress?.completed(admission = pressure == null, intentional = false)
                if (message.track == 1) RemoteDiagnostics.recorder.video("receiver", session,
                    message.generation.toInt(), if (pressure == null) DiagnosticVideoStage.ADMITTED else DiagnosticVideoStage.REJECTED,
                    message.ptsUs, message.payload.size.toLong(), keyFrame = packet.keyFrame,
                    reason = if (pressure == null) DiagnosticReason.NONE else DiagnosticReason.CAPACITY)
                expiredAudioHold?.let { error ->
                    val lease = checkNotNull(lane?.mediaLaneLease)
                    terminateMediaFailure(error,
                        "Sync video to audio held video past its queue deadline; restore the audio clock or turn off sync.",
                        failureTrack = 1, failureGeneration = message.generation,
                        ownerCurrent = { video === target && v4Lanes?.current(lease, message.generation, target) == true })
                    return
                }
                pressure?.let {
                    if (lane?.mediaLaneLease != null) {
                        recordTelemetryPressure(it, message.generation.toInt())
                        lane.requestV4Recovery(target, message.generation, admissionEpoch, it)
                    }
                    else requestRecoveryFromAdmission(it, target, message.generation, admissionEpoch)
                }
                if (message.track == 2) RemoteDiagnostics.recorder.observe("receiver", session,
                    DiagnosticKind.AUDIO_TRANSPORT, if (pressure == null) DiagnosticStage.ADMITTED else DiagnosticStage.REJECTED,
                    2, message.generation.toInt(), pts = message.ptsUs, bytes = message.payload.size.toLong(),
                    reason = if (pressure == null) DiagnosticReason.NONE else DiagnosticReason.CAPACITY)
            } catch (pressure: QueueCongestionException) {
                if (!offerCompleted) ingress?.completed(admission = false, intentional = false)
                if (!offerCompleted) audioIngress?.completed(admission = false, intentional = false)
                if (message.track == 1) RemoteDiagnostics.recorder.video("receiver", session,
                    message.generation.toInt(), DiagnosticVideoStage.REJECTED, message.ptsUs,
                    message.payload.size.toLong(), reason = DiagnosticReason.CAPACITY)
                throw pressure
            } catch (retired: TrackStoppedException) {
                if (!offerCompleted) ingress?.completed(admission = null, intentional = false, stale = true)
                if (!offerCompleted) audioIngress?.completed(admission = null, intentional = false, staleUnit = true)
                if (target.workerRetirementStarted) return
                val oldEpoch = withTrackLock(message.track) {
                    if (message.track == 1) video !== target || message.generation <= retiredVideoThrough
                    else audio !== target || admissionEpoch <= retiredAudioThrough
                }
                if (!oldEpoch && accepted && !stopping.get()) throw retired
                if (message.track == 1) RemoteDiagnostics.recorder.video("receiver", session,
                    message.generation.toInt(), DiagnosticVideoStage.REJECTED, message.ptsUs,
                    message.payload.size.toLong(), reason = DiagnosticReason.STALE)
                onDiscoveryDiagnostic("event=RETIRED_MEDIA_ADMISSION track=${message.track}")
            }
            } catch (error: Exception) {
                val failedIngress = ingressAtReceive ?: if (message.track == 1) video?.takeIf {
                    it.generation == message.generation && videoGeneration == message.generation
                }?.isolationIngress?.also {
                    val controller = videoIsolation.get()
                    if (controller != null) controller.ingressOverlap(it) else it.overlap()
                } else null
                failedIngress?.failed()
                val failedAudioIngress = audioIngressAtReceive ?: if (message.track == 2 &&
                    audioGeneration == message.generation) audio?.isolationIngress?.also { it.overlap() } else null
                failedAudioIngress?.failed()
                throw error
            } finally {
                if (admitted) TelemetryRegistry.evidence("receiver", session, message.track, message.generation.toInt(),
                    IncidentEvidence.Stage.ADMISSION_END)
                else TelemetryRegistry.evidence("receiver", session, message.track, message.generation.toInt(),
                    IncidentEvidence.Stage.ADMISSION_END, 0)
                afterMediaAdmission(message.track)
            }
        }

        private fun recoveryCause(pressure: QueuePressure): StreamRecoveryProtocol.RecoveryCause = when {
            pressure.limit == QueueLimit.BYTES &&
                (pressure.reservationPressure || pressure.retainedDecodedBytes > 0 ||
                    pressure.encodedBytes >= 0 && pressure.queuedBytes > pressure.encodedBytes) ->
                StreamRecoveryProtocol.RecoveryCause.RETAINED_RESERVATION_BYTES
            pressure.limit == QueueLimit.PACKETS -> StreamRecoveryProtocol.RecoveryCause.Q1_PACKET_COUNT
            pressure.limit == QueueLimit.BYTES -> StreamRecoveryProtocol.RecoveryCause.Q1_BYTE_LIMIT
            else -> StreamRecoveryProtocol.RecoveryCause.Q1_PTS_SPAN
        }

        private fun recoveryRequest(track: Int, generation: Long,
                                    cause: StreamRecoveryProtocol.RecoveryCause,
                                    pressure: QueuePressure? = null): JSONObject =
            StreamRecoveryProtocol.request(track, generation, cause,
                StreamRecoveryProtocol.RecoveryDetails(
                    queuedPackets = pressure?.queuedPackets,
                    queuedBytes = pressure?.queuedBytes,
                    attemptedPackets = pressure?.attemptedPackets,
                    attemptedBytes = pressure?.attemptedBytes,
                    ptsSpanUs = pressure?.spanUs,
                    maxPackets = pressure?.maxPackets,
                    maxBytes = pressure?.maxBytes,
                    maxSpanUs = pressure?.maxSpanUs,
                    encodedBytes = pressure?.encodedBytes?.takeIf { it >= 0 },
                    retainedDecodedBytes = pressure?.retainedDecodedBytes?.takeIf { it >= 0 },
                    retainedInputBytes = pressure?.takeIf { it.encodedBytes >= 0 }
                        ?.let { (it.queuedBytes - it.encodedBytes).coerceAtLeast(0) }
                ))

        private fun requestRecovery(pressure: QueuePressure, expectedAudioEpoch: Long? = null) {
            requestRecoveryIfCurrent(pressure, expectedAudioEpoch, null, null)
        }

        private fun recoverIsolationVideo(owner: VideoPlayer): Boolean {
            val generation = owner.generation
            if (protocolVersion == WireV4.VERSION) {
                if (!owner.workerRetirementComplete) return false
                val lane = withMediaLock { mediaChannels[0] } ?: return false
                return lane.requestV4Recovery(owner, generation, 0,
                    cause = StreamRecoveryProtocol.RecoveryCause.DIAGNOSTIC_ISOLATION)
            }
            val status = Message.json(Type.STATUS, JSONObject().put("state", "stream-recovery-request")
                .put("message", "Receiver is restoring video dependencies after diagnostic isolation")
                .put("track", 1).put("generation", generation.toInt()), session)
            var publish = false
            val admitted = withTrackLock(1) {
                if (!liveCastCurrent() || video !== owner || videoGeneration != generation ||
                    !owner.workerRetirementComplete || !streamRecovery) return@withTrackLock false
                if (!videoRecovering) {
                    videoRecovering = true
                    retiredVideoThrough = maxOf(retiredVideoThrough, generation)
                    awaitingRecoveryKey = false
                    recoveryKeyPts = null
                    if (videoRecoveryAt == 0L) videoRecoveryAt = now()
                    phase = "Recovering"
                    publish = true
                }
                true
            }
            if (admitted && publish) publishTrackControl(status, 1, generation)
            return admitted
        }

        private fun recoverIsolationAudio(owner: AudioPlayer, generation: Long, epoch: Long): Boolean {
            if (protocolVersion == WireV4.VERSION) {
                if (!owner.workerRetirementComplete) return false
                val lane = withMediaLock { mediaChannels[1] } ?: return false
                return lane.requestV4Recovery(owner, generation, epoch,
                    cause = StreamRecoveryProtocol.RecoveryCause.DIAGNOSTIC_ISOLATION)
            }
            val status = Message.json(Type.STATUS, JSONObject().put("state", "stream-recovery-request")
                .put("message", "Receiver is restoring audio dependencies after diagnostic isolation")
                .put("track", 2).put("generation", generation.toInt()), session)
            var publish = false
            val admitted = withTrackLock(2) {
                if (!liveCastCurrent() || audio !== owner || audioGeneration != generation || audioEpoch != epoch ||
                    !owner.workerRetirementComplete || !streamRecovery || !videoClockNegotiated)
                    return@withTrackLock false
                if (!audioRecovering) {
                    audioRecovering = true
                    retiredAudioThrough = maxOf(retiredAudioThrough, epoch)
                    retiredAudioGeneration = maxOf(retiredAudioGeneration, generation)
                    audioRecoveryAdmitted = false
                    if (audioRecoveryAt == 0L) audioRecoveryAt = now()
                    phase = "Recovering"
                    statisticsPublication = null
                    publish = true
                }
                true
            }
            if (admitted && publish) {
                clock.beginAudioRecovery(generation * 2 + 1)
                withTrackLock(2) {
                    if (liveCastCurrent() && audio === owner && audioGeneration == generation &&
                        audioEpoch == epoch && audioRecovering && retiredAudioGeneration == generation)
                        publishTrackControl(status, 2, generation)
                }
            }
            return admitted
        }

        private fun requestRecoveryFromAdmission(pressure: QueuePressure, worker: TrackWorker,
                                                 generation: Long, audioEpoch: Long) {
            requestRecoveryIfCurrent(pressure, if (pressure.track == 2) audioEpoch else null, worker, generation)
        }

        private fun requestRecoveryIfCurrent(pressure: QueuePressure, expectedAudioEpoch: Long?,
                                             expectedWorker: TrackWorker?, expectedGeneration: Long?) {
            val track = pressure.track
            val generation = withTrackLock(track) {
                if (!accepted || stopping.get() ||
                    !trackInitiallyReady(track)) return
                if (expectedWorker != null &&
                    (if (track == 1) video !== expectedWorker || videoGeneration != expectedGeneration
                    else audio !== expectedWorker || audioGeneration != expectedGeneration)) return
                if (expectedAudioEpoch != null && (track != 2 || expectedAudioEpoch != audioEpoch ||
                        expectedAudioEpoch <= retiredAudioThrough)) return
                if (track == 1) {
                    if (videoRecovering) return
                    videoRecovering = true
                    retiredVideoThrough = maxOf(retiredVideoThrough, videoGeneration)
                    awaitingRecoveryKey = false
                    if (videoRecoveryAt == 0L) videoRecoveryAt = now()
                    recoveryKeyPts = null
                } else {
                    if (audioRecovering && audioGeneration <= retiredAudioGeneration) return
                    TelemetryRegistry.freezeReceiver(session, audioGeneration.toInt())
                    audioRecovering = true
                    retiredAudioThrough = audioEpoch
                    retiredAudioGeneration = audioGeneration
                    audioRecoveryAdmitted = false
                    if (audioRecoveryAt == 0L) audioRecoveryAt = now()
                }
                phase = if (videoClockNegotiated && !tracksReady) "Initializing tracks" else "Recovering"
                statisticsPublication = null
                if (track == 1) videoGeneration else audioGeneration
            }
            if (track == 2)
                clock.beginAudioRecovery(generation * 2 + 1)
            onDiscoveryDiagnostic("event=STREAM_RECOVERY_REQUEST track=$track generation=$generation ${pressure.logMessage()}")
            recordTelemetryPressure(pressure, generation.toInt())
            RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.RECOVERY, DiagnosticStage.PRESSURE,
                track, generation.toInt(), reason = DiagnosticReason.PRESSURE)
            val status = Message.json(Type.STATUS, JSONObject().put("state", "stream-recovery-request")
                .put("message", "Receiver is discarding an obsolete dependency chain")
                .put("track", track).put("generation", generation.toInt()), session)
            withTrackLock(track) {
                if (!accepted || stopping.get() || active.get() !== this ||
                    (if (track == 1) !videoRecovering || videoGeneration != generation
                    else !audioRecovering || audioGeneration != generation || retiredAudioGeneration != generation ||
                        expectedAudioEpoch != null && expectedAudioEpoch != audioEpoch)) return
                publishTrackControl(status, track, generation)
            }
        }

        private fun fenceMedia(): List<Connection> {
            dev.redrain.cast.capture.PrivateVideoCapture.invalidate(this)
            dev.redrain.cast.capture.PrivateAudioCapture.invalidate(this)
            retireLive()
            val channels = withMediaLock {
                fencePresentation()
                accepted = false
                mediaAttached.countDown()
                val attempts = v4Lanes?.stop(pendingV4LaneCompletions.get()) ?: emptyList()
                attempts.forEach(::retireV4Attempt)
                mediaChannels.filterNotNull()
            }
            writer?.fenceTrackPublications()
            return channels
        }

        private fun closeMedia() = fenceMedia().forEach { it.abort() }

        private fun currentMediaGeneration(track: Int): Long =
            if (track == 1) videoGeneration else audioGeneration

        private fun mediaFailed(error: Exception, failureTrack: Int = 0, failureGeneration: Long? = null,
                                previousGeneration: Long? = null): Boolean {
            if (!running.get() || stopping.get() || !accepted) return true
            if (failureTrack == 0 && (error is EOFException || error is SocketException)) {
                if (mediaDisconnect.compareAndSet(null, error to now())) {
                    onDiscoveryDiagnostic("event=MEDIA_DISCONNECT_AWAITING_CONTROL exception=${error.javaClass.simpleName}")
                    closeMedia()
                }
                return true
            }
            return terminateMediaFailure(error, failureTrack = failureTrack, failureGeneration = failureGeneration,
                previousGeneration = previousGeneration)
        }

        private fun terminateMediaFailure(error: Exception, detailOverride: String? = null,
                                          failureTrack: Int = 0, failureGeneration: Long? = null,
                                          previousGeneration: Long? = null,
                                          checkGeneration: Boolean = true,
                                          ownerCurrent: (() -> Boolean)? = null): Boolean {
            withRetirementLock {
                if (controlCleanupStarted) return true
                if (!running.get() || stopping.get()) return true
                val code = when (error) {
                    is ProtocolException -> error.code
                    is PlaybackException -> error.code
                    is java.net.SocketTimeoutException -> "TIMEOUT"
                    is IOException -> "PROTOCOL"
                    else -> "INTERNAL"
                }
                val detail = detailOverride ?: "Media connection failed: ${error.message ?: error.javaClass.simpleName}"
                fun claimFailure(): Boolean? = withPlaybackLock {
                    if (ownerCurrent?.invoke() == false) return@withPlaybackLock null
                    if (failureTrack != 0) {
                        val currentGeneration = if (failureTrack == 1) videoGeneration else audioGeneration
                        if (!accepted || active.get() !== this) return@withPlaybackLock false
                        if (checkGeneration && currentGeneration != previousGeneration &&
                            currentGeneration != failureGeneration) return@withPlaybackLock null
                    }
                    if (!recordControlFailure(code, detail)) return@withPlaybackLock false
                    stopAt = now()
                    if (!stopping.compareAndSet(false, true)) return@withPlaybackLock false
                    terminalError = true
                    true
                }
                // Claim against the exact lane, but run the terminal transaction outside the media lock.
                val claimed = (if (ownerCurrent != null) withMediaLock { claimFailure() } else claimFailure())
                    ?: return false
                if (!claimed) return true
                val origin = when {
                    error is ReceiverOrientationException -> FailureOrigin.PRESENTATION
                    failureTrack == 1 -> FailureOrigin.VIDEO
                    failureTrack == 2 -> FailureOrigin.AUDIO
                    initializingTrack == 1 -> FailureOrigin.VIDEO
                    initializingTrack == 2 -> FailureOrigin.AUDIO
                    else -> FailureOrigin.SESSION
                }
                reportFailure(code, detail, origin, (error as? QueueCongestionException)?.pressure,
                    (error as? AudioOutputPreparationException)?.diagnostic,
                    (error as? VideoPlaybackException)?.diagnostic,
                    if (failureTrack != 0)
                        failureGeneration?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: 0 else null,
                    failureTrack.takeIf { it != 0 })
                onStatus("Session error: $code", "$detail\nReconnect after correcting the sender settings or network.")
                beginFatalRetirement(code, detail)
                retireFailedSession()
                return true
            }
        }

        private fun receiveAudioCommit(message: Message) {
            val commit = org.screencopy.receiver.protocol.AudioRecoveryCommit.parse(message)
            val lanes = checkNotNull(v4Lanes)
            val snapshot = withTrackLock(2) {
                if (lanes.retiredAudioCommit(message, commit)) return@withTrackLock null
                val lease = audioV4Lease ?: throw ProtocolException("PROTOCOL", "Audio COMMIT preceded configuration")
                if (message.generation < audioGeneration || commit.incarnation < lease.identity.incarnation)
                    return@withTrackLock null
                protocolRequire(message.generation == audioGeneration &&
                    commit.incarnation == lease.identity.incarnation, "Audio COMMIT names a future attempt")
                val worker = audio ?: throw ProtocolException("PROTOCOL", "Audio COMMIT preceded readiness")
                if (!lanes.current(lease, message.generation, worker)) return@withTrackLock null
                lease to worker
            } ?: return
            val (lease, worker) = snapshot
            try {
                val settlement = lanes.validateCommit(lease, message, worker) {
                    withTrackLock(2) {
                        if (!accepted || stopping.get() || active.get() !== this ||
                            audioV4Lease !== lease || audio !== worker ||
                            !lanes.current(lease, message.generation, worker)) return@withTrackLock
                        worker.applyAudioCommit(commit)
                    }
                } ?: return
                val originalFailure = AtomicReference<Throwable?>()
                val reporting = settlement.handle { _, failure ->
                    if (failure != null) {
                        originalFailure.set(failure)
                        audioCommitFailed(lease, message.generation, worker, failure)
                    }
                    Unit
                }
                reporting.whenComplete { _, reportingFailure ->
                    if (reportingFailure != null) {
                        resourceRetirementFailed.set(true)
                        android.util.Log.e("ReceiverServer", "Audio COMMIT settlement failed", originalFailure.get())
                        android.util.Log.e("ReceiverServer", "Audio COMMIT failure reporting failed", reportingFailure)
                    }
                }
            } catch (error: ProtocolException) {
                if (error.code !in setOf("TIMEOUT", "AUDIO_FAILED")) throw error
                audioCommitFailed(lease, message.generation, worker, error)
            }
        }

        private fun audioCommitFailed(lease: ReceiverV4Lanes.Lease, generation: Long,
                                      worker: TrackWorker, failure: Throwable) {
            val cause = (failure as? java.util.concurrent.CompletionException)?.cause ?: failure
            val error = cause as? Exception ?: IOException("Audio COMMIT callback failed", cause)
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            val trackFailure = (error as? ProtocolException)?.code?.takeIf { it in setOf("TIMEOUT", "AUDIO_FAILED") }
            val finish: () -> Unit = withRetirementLock {
                withMediaLock {
                    val lanes = v4Lanes ?: return
                    val current = withTrackLock(2) {
                        accepted && !stopping.get() && active.get() === this &&
                            audioV4Lease === lease && audio === worker &&
                            lanes.current(lease, generation, worker)
                    }
                    if (!current) return
                    if (trackFailure == null) {
                        fatalV4LaneIfCurrent(lease, error, generation)
                        return
                    }
                    val expired = if (trackFailure == "TIMEOUT" && request?.windowsEstimatedAudioLed == true) {
                        lanes.expiredAudio(now(), pendingV4LaneCompletions.get()) ?: run {
                            val lane = mediaChannels[1]?.takeIf { it.mediaLaneLease === lease } ?: return
                            detachV4Lane(lane, lease)
                            return@withMediaLock { finishV4LaneRetirement(lease, lane, error) }
                        }
                    } else null
                    val (disabled, lane) = detachDisabledV4Audio(trackFailure, expired) ?: return
                    val detail = checkNotNull(error.message)
                    return@withMediaLock { finishV4AudioDisable(disabled, lane, trackFailure, detail) }
                }
            }
            finish()
        }

        private fun createControlWriter(observeWrites: Boolean = true) = ControlWriter(socket, { message ->
                    lastWrite = now()
                    if (message.type == Type.SESSION_ACCEPT) {
                        // The first passive snapshot needs a current session, even before media attaches.
                        if (OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT in sessionOptionalFeatures)
                            inspectionPublication.start()
                        registerLiveCastAfterAccept()
                        registerDelegatedDiagnostics()
                    }
                    if (message.type == Type.STREAM_READY) v4Lanes?.readyWritten(message)
                    if (message.type == Type.STATUS &&
                        message.json().optString("state") == StreamRecoveryProtocol.COMPLETE &&
                        message.json().opt("track") == 1) {
                        val lanes = v4Lanes
                        val lease = lanes?.videoProofWritten(message)
                        val owner = video
                        if (lease != null && owner != null && liveCastCurrent()) {
                            val generation = message.json().getInt("generation").toLong()
                            if (lanes.current(lease, generation, owner)) {
                                val proof = Triple(lease, generation, owner)
                                v4VideoProof.set(proof)
                                v4VideoIdentity.set(VideoWrittenIdentity(proof, message.json().getString("keyPtsUs")))
                                if (!lanes.current(lease, generation, owner) || video !== owner)
                                    v4VideoProof.compareAndSet(proof, null)
                                isolationChanged()
                            }
                        }
                    }
                    if (message.type == Type.STATUS &&
                        message.json().optString("state") == StreamRecoveryProtocol.COMPLETE &&
                        message.json().opt("track") == 2) {
                        v4Lanes?.audioProofWritten(message)?.let { lease ->
                            audio?.let { owner ->
                                val generation = message.json().getInt("generation").toLong()
                                val proofJson = message.json()
                                val proof = AudioWrittenProof(lease, generation, owner, audioEpoch,
                                    "complete-written",
                                   proofJson.getString("audioPtsUs"),
                                   proofJson.optString("readyNonce").takeIf { proofJson.has("readyNonce") },
                                   null, null)
                                if (v4Lanes?.current(lease, generation, owner) == true) {
                                    v4AudioProof.set(proof)
                                    if (!v4AudioProofCurrent(owner)) v4AudioProof.compareAndSet(proof, null)
                                    isolationChanged()
                                    completeV4Proof(lease, generation, owner, audioEpoch)
                                }
                            }
                        }
                    }
                    if (message.type == Type.ERROR && fatalTerminalClaimed.get()) {
                        proxyControlClosed.set(true)
                        closeProxyAfterFatalRetirement()
                        socket.close()
                        proxyAfterFatalError()
                        writer?.close()
                    }
                    if (message.type == Type.STOP) {
                        stopWrittenAt = lastWrite
                        if (proxyOffer == null) stopWritten.countDown()
                        else completeLocalProxyRetirement()
                    }
                }, { detail ->
                    recordControlFailure("INTERNAL", detail)
                    fenceProxyControl()
                    if (orderlyStop && running.get() && !socket.isClosed)
                        failOrderlyStop(ProtocolException("PROTOCOL", detail))
                    else closeTransport()
                }, { target, message ->
                    if (protocolVersion == WireV4.VERSION)
                        v4ControlWrite(target, message)
                    else controlWrite(target, message)
                }, ::now, observed@{ message, boundary, packets, bytes, oldestMs ->
                    controlObservedForTests(message, boundary.name)
                    if (active.get() !== this || message.session != session ||
                        !TelemetryRegistry.has("receiver", session)) return@observed
                    if (boundary == ControlWriter.Boundary.WRITING) {
                        controlWriteOperation = RemoteDiagnostics.recorder.operation("receiver", session, DiagnosticKind.TRANSPORT_HEALTH)
                        RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.TRANSPORT_HEALTH,
                            DiagnosticStage.BEGIN, operation = controlWriteOperation, bytes = message.payload.size.toLong(),
                            point = DiagnosticPoint.WRITE)
                    } else if (boundary == ControlWriter.Boundary.WRITTEN) {
                        RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.TRANSPORT_HEALTH,
                            DiagnosticStage.COMPLETE, operation = controlWriteOperation, bytes = message.payload.size.toLong(),
                            point = DiagnosticPoint.WRITE)
                    } else if (boundary == ControlWriter.Boundary.FAILED) {
                        RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.TRANSPORT_HEALTH,
                            DiagnosticStage.FAILED, operation = controlWriteOperation, bytes = message.payload.size.toLong(),
                            point = DiagnosticPoint.WRITE)
                    }
                    if (packets >= 0) TelemetryRegistry.evidence("receiver", session, 0, 0,
                        IncidentEvidence.Stage.QUEUE_STATE, packets.toLong(), bytes.toLong(), -1,
                        if (oldestMs >= 0) oldestMs * 1_000_000 else -1)
                }, { fencePresentation(); closeTransport() }, beforeTrackPoll = beforeTrackPollForTests,
                    beforeOrdinaryWrite = { if (it.type == Type.SESSION_ACCEPT) beforeSessionAcceptClaimForTests() },
                    claimSessionAccept = {
                        synchronized(active) {
                            if (!running.get() || active.get() !== this || !accepted || stopping.get() ||
                                terminalError || socket.isClosed || connectionError.get() != null)
                                false
                            else {
                                diagnosticAcceptanceOrder = diagnosticAcceptanceSequence.incrementAndGet()
                                sessionAccepted = true
                                true
                            }
                        }
                    },
                    controlObservation = controlEvidence, queuedForTests = controlQueuedForTests,
                    setupTrace = setupTrace,
                    prepareFrame = { message ->
                        val extension = if (message.type == Type.HELLO)
                            withLive<JSONObject?>("HELLO_WRITE", null) { it.helloAcknowledgement() } else null
                        if (extension == null) message else
                            Message.json(Type.HELLO, message.json().put("liveSummary", extension), message.session)
                    },
                    afterFrameWrite = { target, message ->
                        if (observeWrites) controlEvidence?.written(target, message)
                    })

        fun admissionRejected() { setupTrace?.finish(SetupTrace.Terminal.ADMISSION_REJECTED) }

        fun run() {
            try { runConnection() }
            finally { setupTrace?.finish(SetupTrace.Terminal.CONNECTION_CLOSED) }
        }

        private fun runConnection() {
            var peerFatalAudioRetirement = false
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = 10_000
                val hello = try {
                    read { type -> if (type == Type.HELLO) helloReceivedNs = System.nanoTime() }
                } catch (error: Exception) {
                    writer = createControlWriter()
                    throw error
                }
                val (h, role) = try {
                    protocolRequire(hello.type == Type.HELLO, "Expected HELLO")
                    val json = hello.json()
                    json to json.string("role")
                } catch (error: Exception) {
                    writer = createControlWriter()
                    throw error
                }
                if (role == "diagnostic") {
                    setupTrace?.finish(SetupTrace.Terminal.NON_CONTROL)
                    retireLive()
                    diagnosticLane = true
                    proxyLaneReceived(helloReceivedNs)
                    runProxyLane(hello)
                    return
                }
                if (role == "media") {
                    setupTrace?.finish(SetupTrace.Terminal.NON_CONTROL)
                    writer = createControlWriter(observeWrites = false)
                    retireLive()
                    val owner = attachMedia(hello)
                    if (protocolVersion == WireV4.VERSION) readMediaV4(owner)
                    else readMedia(owner)
                    return
                }
                writer = createControlWriter()
                protocolRequire(hello.session == 0L, "Control HELLO requires session zero")
                protocolRequire(role == "sender", "Unexpected peer role")
                recoveryObservationProducer = controlEvidence?.producer()
                evidenceHandshakeStage = "helloOffer"
                controlEvidence?.handshake("helloOffer", "readCompleted", hello)
                proxyOffer = DiagnosticProxyNegotiation.offer(h, helloReceivedNs)
                val virtualAudio = dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT
                protocolRequire(!virtualAudio || proxyOffer == null,
                    "Receiver diagnostics unavailable during virtual audio experiment", "UNSUPPORTED_CONFIG")
                diagnosticsNegotiated = org.screencopy.receiver.protocol.DiagnosticDelegation.supported(h) &&
                    diagnosticSessionAccess != null && !virtualAudio
                telemetryOffered = SessionTelemetryProtocol.supported(h) && !virtualAudio
                liveDiagnosticsOffered = telemetryOffered && h.opt("liveDiagnostics") is Int &&
                    h.optInt("liveDiagnostics") == 1
                liveTailOffered = liveDiagnosticsOffered && h.opt("liveDiagnosticTail") is Int &&
                    h.optInt("liveDiagnosticTail") == 1
                if (liveDiagnosticsOffered && h.has("liveDiagnosticArm")) {
                    val offer = h.optJSONObject("liveDiagnosticArm")
                    val id = offer?.opt("id") as? String
                    protocolRequire(offer != null && offer.keys().asSequence().toSet() == setOf("id") &&
                        id?.matches(Regex("[0-9a-f]{32}")) == true, "Invalid live diagnostic arm")
                    livePrearmOffer = id
                    try {
                        livePrearmWorker.execute {
                            try {
                                livePrearmPreparingForTests()
                                val owner = AtomicBoolean(true)
                                val prepared = RemoteDiagnostics.recorder.prepareLiveReceiver(owner)
                                synchronized(livePrearmLock) {
                                    if (livePrearmOpen.get()) livePrearm = prepared else owner.set(false)
                                }
                                livePrearmPreparedForTests()
                            } catch (_: Exception) { }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
                val versions = h.array("versions")
                protocolRequire(versions.length() in 1..16 && (0 until versions.length()).all { versions.opt(it) is Int }, "Invalid version list")
                if (protocolVersion == WireV4.VERSION)
                    protocolRequire(versions.length() == 1 && versions.opt(0) == protocolVersion,
                        "Protocol v4 is mandatory", "VERSION")
                else protocolRequire((0 until versions.length()).any { versions.opt(it) == protocolVersion },
                    "No compatible protocol version", "VERSION")
                senderName = h.string("name", 80)
                org.screencopy.receiver.protocol.AudioRecoveryCommit.requireRevision(h)
                protocolRequire(senderName.isNotEmpty() && senderName.none { it.isISOControl() }, "Invalid sender name")
                protocolRequire(!h.has("videoRotation") || h.opt("videoRotation") is Boolean, "videoRotation must be boolean")
                videoRotation = h.opt("videoRotation") == true
                protocolRequire(!h.has("uncappedFps") || h.opt("uncappedFps") is Boolean, "uncappedFps must be boolean")
                hdrVideoVersion = if (h.has("hdrVideoVersion")) h.integer("hdrVideoVersion") else null
                protocolRequire(hdrVideoVersion == null || checkNotNull(hdrVideoVersion) > 0, "Invalid hdrVideoVersion")
                protocolRequire(!h.has("streamRecovery") || h.opt("streamRecovery") is Boolean, "streamRecovery must be boolean")
                val version = if (h.has("streamRecoveryVersion")) h.integer("streamRecoveryVersion") else null
                protocolRequire(version == null || version > 0, "Invalid stream recovery version")
                streamRecovery = h.opt("streamRecovery") == true && version == StreamRecoveryProtocol.VERSION
                videoClockNegotiated = VideoClockProtocol.acceptOffer(h, streamRecovery, videoClockImplemented)
                audioLedNegotiated = protocolVersion == WireV4.VERSION && videoClockNegotiated &&
                    VideoClockProtocol.audioLedSupported(h)
                compressedAudioLedNegotiated = protocolVersion == WireV4.VERSION && videoClockNegotiated &&
                    VideoClockProtocol.compressedAudioLedSupported(h)
                estimatedAudioLedNegotiated = protocolVersion == WireV4.VERSION && videoClockNegotiated &&
                    !virtualAudio && !dev.redrain.cast.BuildConfig.HYBRID_AUDIO_EXPERIMENT &&
                    VideoClockProtocol.estimatedAudioLedSupported(h)
                protocolRequire(protocolVersion != WireV4.VERSION || streamRecovery && videoClockNegotiated,
                    "Protocol v4 requires independent track recovery and clock negotiation", "UNSUPPORTED_CONFIG")
                windowsEstimatedAudioLedNegotiated = protocolVersion == WireV4.VERSION && videoClockNegotiated &&
                    !virtualAudio && !dev.redrain.cast.BuildConfig.HYBRID_AUDIO_EXPERIMENT &&
                    VideoClockProtocol.windowsEstimatedAudioLedSupported(h)
                val audioOnlyOffer = if (h.has("audioOnlyVersion")) h.integer("audioOnlyVersion") else null
                protocolRequire(audioOnlyOffer == null || audioOnlyOffer > 0, "Invalid audioOnlyVersion")
                audioOnlyNegotiated = audioOnlyOffer == 1 && !virtualAudio
                protocolRequire(!h.has("preparedOpusOriginVersion"), "Retired prepared audio capability")
                negotiatedOptions = ReceiverOptionProtocol.capabilities(h).intersect(
                    ReceiverOptionCapabilities(supportsPlaybackStatistics && !virtualAudio, true, true))
                val diagnosticFeatures = if (dev.redrain.cast.BuildConfig.DEBUG && protocolVersion == WireV4.VERSION)
                    OptionalFeatureProtocol.DIAGNOSTIC_FEATURES else emptySet()
                negotiatedOptionalFeatures = OptionalFeatureProtocol.intersect(h,
                    diagnosticFeatures + usableWindowsVideoCombinations())
                withLive("HELLO", Unit) { it.finishValidatedHello(hello.payload, h) }
                controlEvidence?.handshake("helloOffer", "validated", hello)
                evidenceHandshakeStage = null
                helloValidatedNs = System.nanoTime()
                controlStatistics.validControl(now())
                val response = JSONObject().put("role", "receiver").put("versions", JSONArray().put(protocolVersion)).put("name", name)
                    .put("uncappedFps", true)
                    .put("audioRecoveryCommitRevision", org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION)
                OptionalFeatureProtocol.apply(response, negotiatedOptionalFeatures)
                if (videoRotation) response.put("videoRotation", true)
                if (streamRecovery) response.put("streamRecovery", true).put("streamRecoveryVersion", StreamRecoveryProtocol.VERSION)
                if (videoClockNegotiated) VideoClockProtocol.offer(response, implemented = true)
                if (audioLedNegotiated) VideoClockProtocol.offerAudioLed(response)
                if (compressedAudioLedNegotiated) VideoClockProtocol.offerCompressedAudioLed(response)
                if (estimatedAudioLedNegotiated) VideoClockProtocol.offerEstimatedAudioLed(response)
                if (windowsEstimatedAudioLedNegotiated) VideoClockProtocol.offerWindowsEstimatedAudioLed(response)
                if (audioOnlyNegotiated) response.put("audioOnlyVersion", 1)
                if (negotiatedOptions.playbackStats || negotiatedOptions.videoQueueLimitMs ||
                    negotiatedOptions.audioQueueLimitMs)
                    response.put("receiverOptions", negotiatedOptions.wireValue())
                if (hdrVideoVersion == 1) response.put("receiveCapabilities", receiveCapabilities().json())
                if (diagnosticsNegotiated) response.put("diagnostics",
                    org.screencopy.receiver.protocol.DiagnosticDelegation.capability())
                if (telemetryOffered) response.put("sessionTelemetry", SessionTelemetryProtocol.capability())
                if (liveDiagnosticsOffered) response.put("liveDiagnostics", 1)
                if (liveTailOffered) response.put("liveDiagnosticTail", 1)
                if (livePrearmOffer != null) response.put("liveDiagnosticArm", 1)
                if (!virtualAudio && h.optJSONObject("diagProxy")?.opt("version") == DiagnosticProxyNegotiation.VERSION)
                    response.put("diagProxy", DiagnosticProxyNegotiation.receiverCapability())
                send(Type.HELLO, response)
                helloReplyQueuedNs = System.nanoTime()
                phase = "Negotiating"
                phaseAt = now()
                socket.soTimeout = org.screencopy.receiver.protocol.HdrPreparationDeadline.milliseconds(hdrVideoVersion)
                val negotiation = readControlUntilRequest()
                controlRequestReadForTests()
                if (controlEvidence != null)
                    checkNotNull(writer).awaitHelloWritten(minOf(socket.soTimeout.toLong(), 10_000L))
                evidenceHandshakeStage = "sessionRequest"
                controlEvidence?.handshake("sessionRequest", "readCompleted", negotiation)
                socket.soTimeout = 10_000
                session = negotiation.session
                protocolRequire(session > 0, "Session ID must be positive")
                DiagnosticProxyNegotiation.requestMatches(negotiation.json(), session, proxyOffer)
                if (!synchronized(active) {
                        running.get() && !ReceiverV4NativeAttempts.process.occupied() && active.compareAndSet(null, this)
                    }) {
                    send(Type.REJECT, JSONObject().put("code", "BUSY").put("message", "Receiver already has an active sender"))
                    return
                }
                diagnosticTail.getAndSet(null)?.close()
                lastControlRetirement.set(null)
                if (acquireSession != null) {
                    sessionLease = acquireSession.invoke()
                    if (sessionLease == null) {
                        send(Type.REJECT, JSONObject().put("code", "BUSY").put("message", "This device is sending or ending another cast"))
                        return
                    }
                }
                if (protocolVersion == WireV4.VERSION) {
                    v4Lifetime = ReceiverV4Lifetime(sessionLease ?: AutoCloseable {})
                    sessionLease = v4Lifetime
                }
                ownerAdmittedNs = System.nanoTime()
                proxyOffer?.let { offer ->
                    proxyGate.set(true)
                    proxyCaptureGate.set(true)
                    if (proxyControlClosed.get()) {
                        proxyGate.set(false)
                        proxyCaptureGate.set(false)
                    }
                    val started = proxyRecorder.startAdmittedReceiver(session, offer.flags,
                        offer.expiresNs, offer.samplePeriodMs, proxyCaptureGate)
                    proxyCaptureId = started.getString("captureId")
                    proxyCaptureStartedNs = started.getString("startedNs").toLong()
                    if (proxyControlClosed.get()) {
                        closeProxy()
                        throw ProtocolException("PROTOCOL", "Diagnostic control transport closed")
                    }
                    proxyLaneToken = ByteArray(32).also { SecureRandom().nextBytes(it) }
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                }
                onScreenEvent(ReceiverScreenEvent.Connecting)
                request = Request.parse(negotiation.json(), negotiatedOptions, hdrVideoVersion == 1,
                    receiveCapabilities(), audioOnlyNegotiated, videoClockNegotiated, audioLedNegotiated,
                    compressedAudioLedNegotiated, estimatedAudioLedNegotiated, windowsEstimatedAudioLedNegotiated,
                    negotiatedOptionalFeatures.intersect(usableWindowsVideoCombinations()))
                controlStatistics.validControl(now())
                val settings = checkNotNull(request)
                telemetryNegotiated = SessionTelemetryProtocol.supported(negotiation.json())
                protocolRequire(!telemetryNegotiated || telemetryOffered, "Unsolicited session telemetry capability")
                liveDiagnosticsNegotiated = telemetryNegotiated && liveDiagnosticsOffered &&
                    negotiation.json().opt("liveDiagnostics") is Int &&
                    negotiation.json().optInt("liveDiagnostics") == 1
                val diagnosticSessionFeatures = if (liveDiagnosticsNegotiated)
                    negotiatedOptionalFeatures.filterTo(mutableSetOf()) {
                        it in OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS && settings.videoEnabled ||
                            it == OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_KEY_REQUEST && settings.videoEnabled ||
                            it in OptionalFeatureProtocol.DIAGNOSTIC_AUDIO_DROP_POINTS && settings.audioCodec != null ||
                            it == OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT ||
                            it == OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT_PENDING
                    } else emptySet()
                sessionOptionalFeatures = diagnosticSessionFeatures + if (settings.windowsEstimatedAudioLed)
                    setOfNotNull(VideoClockProtocol.windowsCombination(settings.videoCodec, settings.videoColor))
                else emptySet()
                liveTailNegotiated = liveDiagnosticsNegotiated && liveTailOffered &&
                    negotiation.json().opt("liveDiagnosticTail") is Int &&
                    negotiation.json().optInt("liveDiagnosticTail") == 1
                if (negotiation.json().has("liveDiagnosticArm")) {
                    val selected = negotiation.json().optJSONObject("liveDiagnosticArm")
                    protocolRequire(liveDiagnosticsNegotiated && selected != null &&
                        selected.keys().asSequence().toSet() == setOf("id") &&
                        selected.opt("id") == livePrearmOffer && livePrearmOffer != null,
                        "Unsolicited live diagnostic arm")
                    livePrearmRequested = livePrearmOffer
                }
                validateRequest(settings)
                controlEvidence?.handshake("sessionRequest", "validated", negotiation, telemetryNegotiated)
                evidenceHandshakeStage = null
                actualVideo = if (settings.videoEnabled) "" else "Video: N/A (disabled)"
                requestSummary = settings.summary
                if (settings.windowsEstimatedAudioLed)
                    onDiscoveryDiagnostic("event=VIDEO_PRESENTATION_SELECTED session=$session profile=windows-estimated-v1 codec=${settings.audioCodec}")
                else if (settings.estimatedAudioLed)
                    onDiscoveryDiagnostic("event=VIDEO_PRESENTATION_SELECTED session=$session profile=estimated codec=${settings.audioCodec}")
                else if (estimatedAudioLedNegotiated && settings.videoEnabled && !settings.audioLedPresentation)
                    onDiscoveryDiagnostic("event=VIDEO_PRESENTATION_SELECTED session=$session profile=independent " +
                        "reason=not-selected")
                if (protocolVersion == WireV4.VERSION) {
                    val lanes = ReceiverV4Lanes(session, mediaToken, settings.tracks.toSet(), ::now,
                        org.screencopy.receiver.media.AudioLedPresentation(estimated = settings.estimatedAudioLed,
                            windowsEstimated = settings.windowsEstimatedAudioLed,
                            androidEstimated = settings.estimatedAudioLed && !settings.windowsEstimatedAudioLed)
                            .takeIf { settings.audioLedPresentation }, settings.windowsEstimatedAudioLed)
                    synchronized(active) {
                        if (!running.get() || active.get() !== this) return
                        v4Lanes = lanes
                    }
                }
                tracks = TrackState(settings.tracks, trackLocalStartup = videoClockNegotiated)
                if (videoClockNegotiated) settings.tracks.forEach {
                    localTracks[it] = TrackState(listOf(it), trackLocalStartup = true)
                }
                playbackClock = clockFactory().also { it.diagnosticSession = session }
                clock.audioExpected = settings.audioCodec != null
                clock.audioOwnsPlayback = videoClockNegotiated && settings.audioCodec != null
                phase = "Initializing tracks"
                phaseAt = now()
                onStatus(phase, "$senderName\n$requestSummary")
                val prepared = synchronized(livePrearmLock) {
                    livePrearmOpen.set(false)
                    if (livePrearmRequested != null) livePrearm else null
                }
                if (prepared != null) try {
                    livePrearmBound = RemoteDiagnostics.recorder.bindPreparedReceiver(prepared, session,
                        LiveTrackApplicability(if (settings.videoEnabled) "enabled" else "disabled",
                            if (settings.audioCodec != null) "enabled" else "disabled"),
                        { (liveWorker(2) as? AudioPlayer)?.let(::PlayerLiveAudioSource) },
                        { track -> liveWorker(track)?.liveQueueSource() })
                } catch (_: Exception) { livePrearmBound = false }
                if (!livePrearmBound) {
                    synchronized(livePrearmLock) { livePrearm?.owner?.set(false); livePrearm = null }
                    RemoteDiagnostics.recorder.sessionStarted("receiver", session)
                }
                if (telemetryNegotiated) {
                    lastControlRetirement.set(Triple(connectionId, session, checkNotNull(writer).retirementMetrics()))
                    lateinit var owner: ReceiverTelemetrySession
                    owner = ReceiverTelemetrySession(
                        offerTelemetry = { payload ->
                            if (stopping.get() || socket.isClosed) false
                            else when (checkNotNull(writer).offerTelemetry(Message(Type.STATUS, session = session, payload = payload))) {
                                ControlWriter.TelemetryAdmission.ACCEPTED -> true
                                ControlWriter.TelemetryAdmission.REPLACED -> { owner.publicationUnsent(); true }
                                ControlWriter.TelemetryAdmission.REJECTED -> false
                            }
                        },
                        failed = { onDiscoveryDiagnostic("event=TELEMETRY_FAILED error=${it.javaClass.simpleName}") }
                    )
                    telemetry = owner
                    TelemetryRegistry.beginReceiver(session, owner)
                    TelemetryRegistry.sessionConfiguration("receiver", session,
                        settings.videoCodec.takeIf { settings.videoEnabled }, settings.audioCodec,
                        settings.fps.takeIf { settings.videoEnabled } ?: -1,
                        settings.videoBitrate.takeIf { settings.videoEnabled } ?: -1, settings.audioBitrate)
                }
                withMediaLock {
                    synchronized(active) {
                        if (!running.get() || active.get() !== this || stopping.get() || terminalError) return
                        accepted = true
                    }
                }
                controlEvidence?.handshake("sessionRequest", "accepted", negotiation, telemetryNegotiated)
                if (livePrearmBound) try {
                    val bridge = createLiveDiagnosticBridge(checkNotNull(prepared))
                    bridge.startInitialLease()
                    if (!bridge.isOpen()) livePrearmBound = false
                } catch (_: Exception) {
                    livePrearmBound = false
                    prepared?.owner?.set(false)
                    if (prepared != null) try {
                        livePrearmWorker.execute {
                            RemoteDiagnostics.recorder.retireLiveCapture(prepared.capture.id, prepared.owner)
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
                send(Type.SESSION_ACCEPT, JSONObject().put("tracks", JSONArray(settings.tracks)).put("mediaToken", mediaToken).apply {
                    OptionalFeatureProtocol.apply(this, sessionOptionalFeatures)
                    put("receiverOptions", ReceiverOptionProtocol.apply(JSONObject(), settings.receiverOptions,
                        settings.videoEnabled, settings.audioCodec != null).getJSONObject("receiverOptions"))
                    settings.videoColor?.let { put("videoColor", it.json()) }
                    if (settings.diagnosticRequested) put("diagnostic",
                        org.screencopy.receiver.protocol.DiagnosticDelegation.result(
                            if (diagnosticsNegotiated) "starting" else "unsupported", session, null))
                    if (telemetryNegotiated) put("sessionTelemetry", SessionTelemetryProtocol.capability())
                    if (liveDiagnosticsNegotiated) put("liveDiagnostics", 1)
                    if (liveTailNegotiated) put("liveDiagnosticTail", 1)
                    livePrearmRequested?.let { put("liveDiagnosticArm", JSONObject().put("id", it)
                        .put("state", if (livePrearmBound) "armed" else "unavailable")) }
                    proxyOffer?.let { offer ->
                        put("diagProxy", JSONObject().put("version", DiagnosticProxyNegotiation.VERSION)
                            .put("pairId", offer.pairId).put("armGeneration", offer.generation.toString())
                            .put("laneToken", checkNotNull(proxyLaneToken))
                            .put("captureId", checkNotNull(proxyCaptureId)).put("clockId", proxyRecorder.clockId))
                    }
                })
                checkControlFailure()
                if (running.get() && !stopping.get() && !socket.isClosed && streamRecovery) socket.soTimeout = 0
                while (running.get() && !socket.isClosed) {
                    val message = read()
                    protocolRequire(message.session == session, "Session ID changed")
                    if (message.type == Type.SESSION_END) {
                        protocolRequire(stopping.get(), "Unexpected SESSION_END")
                        message.json().string("reason", 1024)
                        if (orderlyStop) awaitStopWrite()
                        return
                    }
                    if (message.type == Type.STOP) {
                        if (receiveStop(message.json().string("reason", 1024))) return
                        continue
                    }
                    if (stopping.get() && !(orderlyStop && message.type == Type.ERROR)) continue
                    when (message.type) {
                        Type.AUDIO_RECOVERY_COMMIT -> receiveAudioCommit(message)
                        Type.STREAM_CONFIG, Type.VIDEO_FRAME, Type.AUDIO_PACKET ->
                            throw ProtocolException("PROTOCOL", "Media and configuration require their dedicated connections")
                        Type.PING -> send(Type.PONG, JSONObject().put("nonce", message.json().integer("nonce")))
                        Type.PONG -> receivedPong(message.json().integer("nonce"))
                        Type.STATUS -> {
                            val json = message.json()
                            val inspectionEnvelope = json.has("inspect") && liveDiagnosticsNegotiated
                            val state = if (inspectionEnvelope) json.opt("state") as? String
                                else json.string("state", 80)
                            if (!inspectionEnvelope) json.string("message", 2048)
                            if (state == "live-diagnostic-cancel-arm" && liveDiagnosticsNegotiated) {
                                if (json.keys().asSequence().toSet() == setOf("state", "message", "id") &&
                                    json.opt("id") == livePrearmRequested && livePrearmRequested != null) {
                                    livePrearmCancelled.set(true)
                                    liveDiagnosticBridge?.close()
                                }
                                continue
                            }
                            if ((state == "live-diagnostic-request" || inspectionEnvelope) &&
                                liveDiagnosticsNegotiated && liveCastCurrent()) {
                                if (json.has("inspect")) {
                                    val run = json.opt("run") as? String
                                    val id = json.opt("requestId") as? String
                                    val inspect = json.opt("inspect") as? JSONObject
                                    if (run?.matches(Regex("[0-9a-f]{32}")) == true &&
                                        id?.matches(Regex("[A-Za-z0-9_-]{1,64}")) == true) {
                                        val valid = message.payload.size <= 2048 &&
                                            state == "live-diagnostic-request" &&
                                            json.opt("message") == "metadata" && json.keys().asSequence().toSet() ==
                                            setOf("state", "message", "run", "requestId", "after", "sequence", "offset", "inspect") &&
                                            json.opt("after") == "0" && json.isNull("sequence") && json.opt("offset") == 0 &&
                                            inspect != null && inspect.keys().asSequence().toSet() == setOf("session")
                                        val code = when {
                                            !valid -> "INVALID_ARGUMENT"
                                            OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT !in sessionOptionalFeatures ->
                                                "UNSUPPORTED"
                                            inspect?.opt("session") != session.toString() -> "SESSION_ENDED"
                                            else -> null
                                        }
                                        val observed = if (code == null) inspectionPublication.read() else null
                                        fun unavailableInspection() =
                                            if (OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT_PENDING in sessionOptionalFeatures)
                                                JSONObject().put("status", "pending")
                                            else JSONObject().put("status", "error").put("code", "STATE_UNAVAILABLE")
                                        val result = observed?.first ?: if (code == null)
                                            unavailableInspection()
                                        else JSONObject().put("status", "error").put("code", code)
                                        val response = JSONObject().put("state", "session-live-diagnostic")
                                            .put("message", "metadata").put("run", run).put("requestId", id)
                                            .put("result", result)
                                        if (StrictJson.encodedSize(response) > 8192)
                                            response.put("result", JSONObject().put("status", "error")
                                                .put("code", "STATE_UNAVAILABLE"))
                                        checkNotNull(writer).offer(Message.json(Type.STATUS, response, session)) {
                                            if (!liveCastCurrent()) false
                                            else if (observed?.second?.invoke() != false) true
                                            else {
                                                val stale = JSONObject().put("state", "session-live-diagnostic")
                                                    .put("message", "metadata").put("run", run).put("requestId", id)
                                                    .put("result", unavailableInspection())
                                                try {
                                                    checkNotNull(writer).offer(Message.json(Type.STATUS, stale, session),
                                                        ::liveCastCurrent)
                                                } catch (error: IllegalStateException) {
                                                    onDiscoveryDiagnostic("event=ISOLATION_INSPECTION_REPLY_FAILED " +
                                                        "error=${error.javaClass.simpleName}")
                                                } catch (error: QueueCongestionException) {
                                                    onDiscoveryDiagnostic("event=ISOLATION_INSPECTION_REPLY_FAILED " +
                                                        "error=${error.javaClass.simpleName}")
                                                }
                                                false
                                            }
                                        }
                                    }
                                    continue
                                }
                                if (livePrearmRequested != null && (!livePrearmBound || livePrearmCancelled.get() ||
                                        liveDiagnosticBridge?.isOpen() != true)) continue
                                val bridge = liveDiagnosticBridge?.takeIf { it.isOpen() } ?: run {
                                    createLiveDiagnosticBridge(null)
                                }
                                bridge.request(json)
                                continue
                            }
                            if (state == "live-diagnostic-stop" && liveDiagnosticsNegotiated) {
                                val bridge = liveDiagnosticBridge
                                if (bridge?.matchesRun(json.optString("run")) == true) {
                                    if (livePrearmRequested != null) livePrearmCancelled.set(true)
                                    liveDiagnosticBridge = null
                                    bridge.close()
                                }
                                continue
                            }
                            if (json.has("diagnostic")) {
                                protocolRequire(active.get() === this && sessionAccepted && diagnosticsNegotiated,
                                    "Diagnostic control requires admitted owner")
                                protocolRequire(!org.screencopy.receiver.protocol.DiagnosticDelegation.requested(json),
                                    "Diagnostics cannot be enabled after admission")
                                if (diagnosticEnded.compareAndSet(false, true))
                                    try { diagnosticSessionAccess?.revoked(session) }
                                    catch (_: Exception) { diagnosticReport("unavailable") }
                            }
                        }
                        Type.ERROR -> {
                            val json = message.json()
                            val code = json.string("code", 80)
                            val detail = json.string("message")
                            protocolRequire(code in ERROR_CODES, "Unknown sender error code")
                            val fatal = json.boolean("fatal")
                            if (protocolVersion == WireV4.VERSION && (json.has("track") || json.has("generation") ||
                                    json.has("incarnation") || !fatal && code in setOf("AUDIO_FAILED", "TIMEOUT"))) {
                                val failure = org.screencopy.receiver.protocol.AudioTrackFailure.parse(message)
                                protocolRequire(v4Lanes != null, "Audio ERROR before media initialization")
                                disableV4Audio(code, detail, peer = failure)
                            } else if (fatal) {
                                val errorDetail = "Sender: $detail"
                                if (!recordControlFailure(code, errorDetail)) {
                                    val previous = connectionError.get()
                                    if (previous != null && (orderlyStop || running.get() && !stopping.get()))
                                        throw ProtocolException(previous.first, previous.second)
                                    continue
                                }
                                peerFatalAudioRetirement = sessionAccepted && !telemetryNegotiated &&
                                    proxyOffer?.flags?.contains("audio.timing") == true
                                reportFailure(code, detail, FailureOrigin.PEER)
                                throw ProtocolException(code, errorDetail)
                            } else {
                                protocolRequire(detail.length <= 2048, "Oversized sender error message")
                            }
                            onStatus("Sender warning: $code", detail)
                        }
                        else -> throw ProtocolException("PROTOCOL", "Message is not allowed in current session state")
                    }
                    controlStatistics.validControl(now())
                }
                checkControlFailure()
            } catch (e: Exception) {
                val failureState = if (diagnosticLane) null else controlReadFailureState ?: snapshotTerminalFailure()
                setupTrace?.setupFailed(e)
                evidenceHandshakeStage?.let { stage ->
                    controlEvidence?.rejected(stage, if (stage == "helloOffer") Type.HELLO else Type.SESSION_REQUEST)
                    evidenceHandshakeStage = null
                }
                if (failureState == null) {
                    onDiscoveryDiagnostic("event=DIAGNOSTIC_LANE_FAILED exception=${e.javaClass.simpleName}")
                } else {
                val (stoppingOrderly, acceptedAtFailure) = failureState
                val owner = mediaOwner
                if (owner != null) {
                    if (owner.orderlyStop && !socket.isClosed &&
                        !(e is EOFException && readStartedAt == null)) owner.failOrderlyStop(e)
                    else owner.mediaFailed(e)
                } else if (stoppingOrderly && running.get() && !socket.isClosed) {
                    failOrderlyStop(e)
                } else if (running.get() && !stopping.get() && playbackError.get() == null) {
                    val externalError = connectionError.get()
                    val code = externalError?.first ?: when (e) {
                        is ProtocolException -> e.code
                        is PlaybackException -> e.code
                        is java.net.SocketTimeoutException -> "TIMEOUT"
                        is EOFException, is SocketException -> "PROTOCOL"
                        else -> if (phase == "Initializing tracks") "UNSUPPORTED_CONFIG" else "INTERNAL"
                    }
                    val detail = externalError?.second ?: when {
                        e is EOFException -> "Sender disconnected or truncated a message"
                        else -> e.message ?: e.javaClass.simpleName
                    }
                    withRetirementLock {
                        if (!stopping.get()) {
                            if (active.get() === this) {
                                onStatus("Session error: $code", "$detail\nReconnect after correcting the sender settings or network.")
                                reportFailure(code, detail,
                                    when {
                                        e is ReceiverOrientationException -> FailureOrigin.PRESENTATION
                                        phase == "Initializing tracks" && initializingTrack == 2 -> FailureOrigin.AUDIO
                                        phase == "Initializing tracks" && initializingTrack == 1 -> FailureOrigin.VIDEO
                                        else -> FailureOrigin.SESSION
                                    },
                                    (e as? QueueCongestionException)?.pressure, (e as? AudioOutputPreparationException)?.diagnostic,
                                    (e as? VideoPlaybackException)?.diagnostic)
                            } else {
                                onDiscoveryDiagnostic("event=UNOWNED_CONNECTION_FAILURE code=$code phase=$phase exception=${e.javaClass.simpleName}")
                            }
                            try {
                                if (acceptedAtFailure && (telemetryNegotiated || peerFatalAudioRetirement)) {
                                    stopping.set(true)
                                    stopAt = now()
                                    beginFatalRetirement(code, detail)
                                    retireFailedSession()
                                } else send(if (phase == "Negotiating" && session > 0) Type.REJECT else Type.ERROR,
                                    JSONObject().put("code", code).put("message", detail).put("fatal", true))
                            } catch (sendError: Exception) {
                                if (active.get() === this) onStatus("Connection closed", "$detail; could not deliver error (${sendError.javaClass.simpleName})")
                            }
                        }
                    }
                }
                }
            } finally {
                inspectionPublication.close()
                synchronized(livePrearmLock) {
                    livePrearmOpen.set(false)
                    if (!livePrearmBound) livePrearm?.owner?.set(false)
                    livePrearm = null
                }
                if (!liveTailReserved.get() || terminalError || socket.isClosed) {
                    liveDiagnosticBridge?.close()
                    liveDiagnosticBridge = null
                }
                retireLive()
                if (diagnosticLane) {
                    recoveryScheduler.shutdown()
                    recoveryExecutor.shutdown()
                    v4RetirementExecutors.forEach { it.shutdown() }
                    closeTransport()
                } else {
                val peerStopResponsePending = proxyOrdinaryRetirementComplete && !receiverStopRequested && !terminalError
                if (!peerStopResponsePending) diagnosticEnd()
                var cleanupFailed = false
                var fatalControlFailed = false
                if (mediaOwner == null) closeMedia()
                // Claim and submission are serialized with fatal initiation; only that worker halts players.
                val fatalWorker = withRetirementLock {
                    controlCleanupStarted = true
                    fatalWork.get() != FatalWork.NOT_STARTED
                }
                if (fatalWorker && telemetryNegotiated && proxyRetirement.get()?.reason == "receiver_retired_fatal")
                    closeProxyAfterFatalRetirement()
                else if ((!fatalWorker || !telemetryNegotiated || socket.isClosed) &&
                    !(fatalWorker && peerFatalAudioRetirement)) closeProxyAfterOrdinaryRetirement()
                if (proxyOrdinaryRetirementComplete) proxyAfterOrdinaryCleanupFence()
                recoveryScheduler.shutdown()
                recoveryExecutor.shutdown()
                withMediaLock { v4RetirementExecutors.forEach { it.shutdown() } }
                if (!fatalWorker || !telemetryNegotiated) {
                    try {
                        check(recoveryScheduler.awaitTermination(3, TimeUnit.SECONDS)) { "Track recovery workers did not retire" }
                        check(recoveryExecutor.awaitTermination(3, TimeUnit.SECONDS)) { "Recovery worker did not retire" }
                        recoveryObservationProducer?.close()
                    } catch (e: Exception) {
                        controlEvidence?.fail()
                        cleanupFailed = true
                        resourceRetirementFailed.set(true)
                        onStatus("Recovery cleanup failed", e.message ?: e.javaClass.simpleName)
                    }
                }
                try {
                    if (mediaOwner == null && !fatalWorker) {
                        stopPlayback()
                    }
                } catch (e: Exception) {
                    cleanupFailed = true
                    onStatus("Playback cleanup failed", "${e.message ?: e.javaClass.simpleName}; reopen receiver")
                    reportFailure("INTERNAL", "Playback cleanup failed", FailureOrigin.CLEANUP)
                } finally {
                    if (mediaOwner == null && !fatalWorker && fatalReply.get() != null) {
                        try { completeFatalRetirement(!cleanupFailed) }
                        catch (error: Exception) {
                            fatalControlFailed = true
                            onStatus("Connection cleanup failed", error.message ?: error.javaClass.simpleName)
                            closeTransport()
                        }
                    }
                    try {
                        if (!fatalWorker || !telemetryNegotiated) writer?.close()
                    } catch (e: Exception) {
                        cleanupFailed = true
                        fatalControlFailed = true
                        onStatus("Connection cleanup failed", "${e.message ?: e.javaClass.simpleName}; reopen receiver")
                        reportFailure("INTERNAL", "Connection cleanup failed", FailureOrigin.CLEANUP)
                    } finally {
                        // The existing bounded writer drain settles the queued peer SESSION_END first.
                        if (peerStopResponsePending) diagnosticEnd()
                        try {
                            if (!fatalWorker || !telemetryNegotiated) {
                                val handedOff = !fatalWorker && !cleanupFailed && handoffLiveTail()
                                proxyControlClosed.set(true)
                                if (fatalWorker && peerFatalAudioRetirement &&
                                    proxyRetirement.get()?.reason == "receiver_retired_fatal")
                                    closeProxyAfterFatalRetirement()
                                else closeProxyAfterOrdinaryRetirement()
                                if (!handedOff) {
                                    liveDiagnosticBridge?.close()
                                    liveDiagnosticBridge = null
                                    socket.close()
                                }
                            }
                        } finally {
                            if (cleanupFailed || fatalControlFailed || resourceRetirementFailed.get())
                                controlEvidence?.fail()
                            if (fatalWorker) finishFatalCleanup(control = true, failed = fatalControlFailed)
                            else finishOrdinaryCleanup(cleanupFailed)
                        }
                        }
                    }
                }
            }
        }

        private fun read(received: (Type) -> Unit = {}): Message {
            val observed = active.get() === this && accepted
            val operation = if (observed)
                RemoteDiagnostics.recorder.operation("receiver", session, DiagnosticKind.TRANSPORT_HEALTH) else 0
            if (observed) RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.TRANSPORT_HEALTH,
                DiagnosticStage.BEGIN, operation = operation, point = DiagnosticPoint.READ)
            try {
                val read = try {
                    if (protocolVersion == WireV4.VERSION)
                        WireV4.read(socket.inputStream, { readStartedAt = now() }, received)
                    else Wire.read(socket.inputStream, { readStartedAt = now() }, received)
                } catch (error: Exception) {
                    noteControlReadFailure()
                    setupTrace?.readFailed(error)
                    throw error
                }
                return read.also {
                    setupTrace?.received(it)
                    if (liveControl.get() != null && liveFirstMessage.compareAndSet(false, true))
                        withLive("SEAL", Unit) { control -> control.sealFirstMessage() }
                    readStartedAt = null
                    lastRead = now()
                    if (protocolVersion == WireV4.VERSION && mediaOwner == null)
                        lastV4ControlRead = v4ControlTime()
                    if (observed) RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.TRANSPORT_HEALTH,
                        DiagnosticStage.COMPLETE, operation = operation, bytes = it.payload.size.toLong(),
                        point = DiagnosticPoint.READ)
                }
            } catch (error: Exception) {
                noteControlReadFailure()
                if (!diagnosticLane && mediaOwner == null) {
                    if (proxyRetirement.get()?.reason == "receiver_retired_fatal") {
                        proxyControlClosed.set(true)
                        closeProxyAfterFatalRetirement()
                    } else fenceProxyControl()
                }
                if (observed) RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.TRANSPORT_HEALTH,
                    DiagnosticStage.FAILED, operation = operation, reason = DiagnosticReason.FAILURE,
                    point = DiagnosticPoint.READ)
                throw error
            }
        }

        private fun noteControlReadFailure() {
            if (!diagnosticLane && mediaOwner == null && controlReadFailureState == null)
                controlReadFailureState = snapshotTerminalFailure()
        }

        private fun readControlUntilRequest(): Message {
            while (true) {
                val message = read { type -> if (type == Type.SESSION_REQUEST) requestReceivedNs = System.nanoTime() }
                protocolRequire(!org.screencopy.receiver.protocol.HdrPreparationDeadline.expired(
                    hdrVideoVersion, 0, now() - phaseAt),
                    "Session preparation exceeded its absolute deadline", "TIMEOUT")
                if (message.type == Type.SESSION_REQUEST) return message
                protocolRequire(message.session == 0L, "Unexpected session before negotiation")
                when (message.type) {
                    Type.PING -> send(Type.PONG, JSONObject().put("nonce", message.json().integer("nonce")))
                    Type.PONG -> receivedPong(message.json().integer("nonce"))
                    else -> throw ProtocolException("PROTOCOL", "Expected SESSION_REQUEST")
                }
                controlStatistics.validControl(now())
            }
        }

        private fun configure(message: Message) {
            TelemetryRegistry.evidence("receiver", session, message.track, message.generation.toInt(),
                IncidentEvidence.Stage.CONFIG_RECEIVED)
            if (streamRecovery && message.generation > 1) {
                configureRecovery(message)
                return
            }
            configureInitial(message)
        }

        private fun configureV4(message: Message, lane: Connection, lease: ReceiverV4Lanes.Lease) {
            TelemetryRegistry.evidence("receiver", session, message.track, message.generation.toInt(),
                IncidentEvidence.Stage.CONFIG_RECEIVED)
            val settings = withTrackLock(message.track) {
                if (stopping.get() || v4Lanes?.current(lease) != true) return
                checkNotNull(request)
            }
            val audioFormat = if (message.track == 1) {
                validateHdrOutput(Configuration.video(message.json(), settings))
                null
            } else Configuration.audio(message.json(), settings)
            val prepared = checkNotNull(v4Lanes).prepareConfiguration(lease, message, audioFormat)
            configurationBoundary("v4-config-prepared", message.track, message.generation)
            val previous = withMediaLock {
                if (stopping.get()) return
                val change = v4Lanes?.configureGeneration(lease, prepared, pendingV4LaneCompletions.get()) ?: return
                val retired = change.replaced?.let(::retireV4Attempt)
                lane.v4NativeInstalled = false
                lane.mediaV4Proof = null
                lane.v4RecoveryRequested.set(false)
                retired
            }
            // Fencing is already committed; native cleanup must not hold either lane's state locks.
            if (previous != null) {
                val retired = try {
                    previous.await(TimeUnit.SECONDS.toNanos(2))
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Video generation retirement interrupted", error)
                }
                if (!retired) throw IOException("Previous video generation did not retire successfully",
                    previous.cleanupFailure())
            }
            val attempt = withMediaLock {
                if (stopping.get() || v4Lanes?.current(lease, message.generation) != true) return
                val retained = v4Lifetime?.retain() ?: return
                val acquired = ReceiverV4NativeAttempts.process.tryAcquire(message.track, retained)
                if (acquired == null) {
                    retained.close()
                    lane.closeTransport()
                    return
                }
                v4OutstandingAttempts.add(acquired)
                v4NativeAttempts[lease] = acquired
                acquired
            }
            try {
                configureInitial(message, lane, lease, attempt)
            } finally {
                if (!lane.v4NativeInstalled && v4NativeAttempts.remove(lease, attempt) && finishV4Attempt(attempt) {})
                    v4RetiredForTests(message.track, lease.identity.incarnation)
            }
        }

        private fun configureInitial(message: Message, lane: Connection? = null,
                                     lease: ReceiverV4Lanes.Lease? = null,
                                     nativeAttempt: ReceiverV4NativeAttempts.Attempt? = null) {
            val snapshot = withTrackLock(message.track) {
                if (stopping.get()) return
                protocolRequire(accepted && active.get() === this, "Session has ended")
                if (lease != null && v4Lanes?.current(lease, message.generation) != true) return
                if (message.track == 1 && videoOutput.isClosed) null else checkNotNull(request) to clock
            }
            if (snapshot == null) {
                onDiscoveryDiagnostic("event=RETIRED_TRACK_CONFIGURATION track=${message.track} generation=${message.generation}")
                return
            }
            val (settings, shared) = snapshot
            val json = message.json()
            val videoFormat = if (message.track == 1) validateHdrOutput(Configuration.video(json, settings)) else null
            val audioFormat = if (message.track == 2) Configuration.audio(json, settings) else null
            val deferredAudio = lease != null && message.track == 2 &&
                org.screencopy.receiver.protocol.AudioRecoveryCommit.deferred(json)
            val v4AudioCutoff = if (lease != null && message.track == 2 && json.has("recoveryPtsUs"))
                StreamRecoveryProtocol.timestamp(json, "recoveryPtsUs") else null
            configurationBoundary("initial-ready-prepare", message.track, message.generation)
            val readyMessage = Message.json(Type.STREAM_READY, JSONObject().put("ok", true),
                session, message.track, message.generation)
            val laneReady = lease?.let {
                configurationBoundary("v4-ready-prepare", message.track, message.generation)
                checkNotNull(v4Lanes).prepareReady(it, message.generation, deferredAudio)
            }
            val captureConfiguration = videoFormat?.let { format ->
                configurationBoundary("initial-trace-prepare", message.track, message.generation)
                dev.redrain.cast.capture.PrivateVideoCapture.prepareConfiguration(
                    this@Connection, session, message.generation, format) {
                    liveCastCurrent() && videoGeneration == message.generation && activeVideoFormat === format
                }
            }
            TelemetryRegistry.trackConfiguration("receiver", session, message.track, message.generation.toInt(),
                if (message.track == 1) settings.videoCodec else audioFormat?.codec.orEmpty(),
                videoFormat?.width ?: 0, videoFormat?.height ?: 0, audioFormat?.sampleRate ?: 0, audioFormat?.channels ?: 0)
            var installed = false
            try {
            withPlaybackOperation(message.track) {
            var startPresentation = false
            val retired = withTrackLock(message.track) {
                if (stopping.get()) return
                protocolRequire(accepted && active.get() === this && request === settings, "Session has ended")
                if (lease != null && v4Lanes?.current(lease, message.generation) != true)
                    return@withTrackLock null
                if (message.track == 1 && videoOutput.isClosed) {
                    return@withTrackLock null
                }
                fun retireCurrent(): Pair<VideoPlayer?, AudioPlayer?> {
                    if (message.track == 1) lastVideoPacketAt = null else lastAudioPacketAt = null
                    phase = "Initializing tracks"
                    initializingTrack = message.track
                    phaseAt = now()
                    val codec = if (message.track == 2) settings.audioCodec else settings.videoCodec
                    if (lease == null)
                        trackState(message.track).configure(message.track, message.generation,
                            codec?.takeIf { json.opt("codec") == it })
                    else trackState(message.track).configureLane(message.track, message.generation,
                        lease.identity.incarnation, codec?.takeIf { json.opt("codec") == it })
                    startPresentation = message.track == 1 && presentation == null
                    return if (message.track == 1) {
                        dev.redrain.cast.capture.PrivateVideoCapture.invalidate(this)
                        if (lease == null) retiredVideoThrough = maxOf(retiredVideoThrough, videoGeneration)
                        if (lease != null) {
                            recoveryKeyPts = null
                            framePresented.set(false)
                        }
                        videoGeneration = message.generation
                        (video to null).also { video = null }
                    } else {
                        retiredAudioThrough = maxOf(retiredAudioThrough, audioEpoch)
                        audioGeneration = message.generation
                        (null to audio).also { audio = null }
                    }
                }
                if (lease == null) retireCurrent()
                else v4Lanes?.withCurrent(lease, message.generation, update = ::retireCurrent)
            }
            if (retired == null) {
                onDiscoveryDiagnostic("event=RETIRED_TRACK_CONFIGURATION track=${message.track} generation=${message.generation}")
                return
            }
            resetStatistics()
            liveGenerations.publishTrack(message.track, message.generation)
            retireResources {
                try { retired.first?.let { videoOutput.release(it) } } finally { retired.second?.close() }
            }
            fun current() = running.get() && accepted && !stopping.get() && active.get() === this &&
                (message.track != 1 || !videoOutput.isClosed) &&
                (if (message.track == 1) videoGeneration else audioGeneration) == message.generation &&
                (lease == null || v4Lanes?.current(lease, message.generation) == true)
            var createdVideo: VideoPlayer? = null
            var createdAudio: AudioPlayer? = null
            var createdPresentation: AutoCloseable? = null
            var playing = false
            try {
                if (!current()) return
                if (videoFormat != null) {
                    createdVideo = (if (lease == null)
                        createVideoPlayer(videoFormat, shared, message.generation, lane)
                    else diagnosticRecoveryCall(1, message.generation, DiagnosticPoint.RECOVERY_CONSTRUCT) {
                        createVideoPlayer(videoFormat, shared, message.generation, lane)
                    }) ?: return
                    if (lease != null) {
                        val proofOwner = checkNotNull(createdVideo)
                        val proof = ReceiverV4OutputProof(checkNotNull(v4Lanes), lease, message.generation,
                            proofOwner, publish = { proofMessage, proofCurrent ->
                                val proofEpoch = videoIsolation.get()?.v4ProofEpoch()
                                val preparedWrite = if (proofMessage.json().optString("state") ==
                                    StreamRecoveryProtocol.COMPLETE)
                                    checkNotNull(v4Lanes).prepareVideoWrite(lease, message.generation,
                                        proofOwner, proofMessage) else null
                                val queued = offerTrackControl(message.track, proofMessage, current = {
                                    proofCurrent() && current() && video === createdVideo
                                }, onWritten = {
                                    if (proofMessage.json().optString("state") == StreamRecoveryProtocol.COMPLETE &&
                                        proofEpoch != null && v4VideoProofCurrent(proofOwner))
                                        videoIsolation.get()?.v4ProofWritten(proofOwner, proofEpoch)
                                }, onWriteCompleted = preparedWrite?.let { prepared ->
                                    { at -> checkNotNull(v4Lanes).videoWriteCompleted(prepared, at) }
                                })
                                if (queued && proofMessage.json().optString("state") == StreamRecoveryProtocol.COMPLETE)
                                    completeV4Proof(lease, message.generation, checkNotNull(createdVideo), 0)
                                queued
                            }, failed = { checkNotNull(lane).closeTransport() })
                        try { proof.attachVideo(checkNotNull(createdVideo)) }
                        catch (_: IllegalArgumentException) {
                            throw ProtocolException("UNSUPPORTED_CONFIG", "Video output cannot prove rendered recovery")
                        }
                        checkNotNull(lane).mediaV4Proof = proof
                    }
                    if (current()) onVideoSize(videoFormat.width, videoFormat.height)
                } else {
                    val decodedFormat = if (deferredAudio || v4AudioCutoff == null) checkNotNull(audioFormat)
                        else checkNotNull(audioFormat).copy(preSkip = 0)
                    createdAudio = if (lease == null)
                        createAudioPlayer(decodedFormat, shared, message.generation, cutoff = v4AudioCutoff, lane = lane)
                    else diagnosticRecoveryCall(2, message.generation, DiagnosticPoint.RECOVERY_CONSTRUCT) {
                        createAudioPlayer(decodedFormat, shared, message.generation, cutoff = v4AudioCutoff, lane = lane)
                    }
                    if (deferredAudio) {
                        val remaining = checkNotNull(v4Lanes).remainingAudioBudgetMs(checkNotNull(lease))
                        if (remaining <= 0) {
                            val expired = withMediaLock {
                                if (!current()) null
                                else checkNotNull(v4Lanes).expiredAudio(now(), pendingV4LaneCompletions.get())
                            }
                            expired?.let {
                                disableV4Audio("TIMEOUT",
                                    "Audio recovery exceeded its original ten-second deadline", it)
                            }
                            return
                        }
                        checkNotNull(createdAudio).armDeferredCommit(remaining)
                    }
                    if (lease != null) {
                        val proof = ReceiverV4OutputProof(checkNotNull(v4Lanes), lease, message.generation,
                            checkNotNull(createdAudio), publish = { proofMessage, proofCurrent ->
                                val proofEpoch = audioIsolation.get()?.v4ProofEpoch()
                                val proofOwner = checkNotNull(createdAudio)
                                val ownerEpoch = audioEpoch
                                val preparedWrite = checkNotNull(v4Lanes).prepareAudioWrite(
                                    lease, message.generation, proofOwner, proofMessage)
                                val queued = offerTrackControl(message.track, proofMessage, current = {
                                    proofCurrent() && current() && audio === createdAudio
                                }, onWritten = {
                                    if (proofEpoch != null && v4AudioProofCurrent(proofOwner))
                                        audioIsolation.get()?.v4ProofWritten(proofOwner, proofEpoch,
                                            lease.identity.incarnation, ownerEpoch)
                                }, onWriteCompleted = preparedWrite?.let { prepared ->
                                    { at -> checkNotNull(v4Lanes).audioWriteCompleted(prepared, at) }
                                }, guardWriteClaim = if (settings.windowsEstimatedAudioLed) {
                                    { claim -> preparedWrite != null &&
                                        checkNotNull(v4Lanes).claimWindowsAudioWrite(preparedWrite, claim) }
                                } else null)
                                queued
                            }, failed = { checkNotNull(lane).closeTransport() })
                        try { proof.attachAudio(checkNotNull(createdAudio)) }
                        catch (_: IllegalArgumentException) {
                            throw ProtocolException("UNSUPPORTED_CONFIG", "Audio recovery requires native output")
                        }
                        checkNotNull(lane).mediaV4Proof = proof
                    }
                }
                if (!current()) return
                if (lease != null && !checkNotNull(v4Lanes).install(
                        lease, message.generation, createdVideo ?: checkNotNull(createdAudio))) return
                if (startPresentation) createdPresentation = onPresentationStart(settings.receiverOrientation)
                val audioDescription = createdAudio?.decoderDescription
                val packetTiming = audioFormat?.let(AudioPacketTiming::from)
                val installedWorker: Any = createdVideo ?: checkNotNull(createdAudio)
                fun installIfCurrent() {
                    withTrackLock(message.track) {
                        fun installState(): Boolean {
                            if (!current()) return false
                            if (videoFormat != null) {
                                video = createdVideo
                                activeVideoFormat = videoFormat
                                dev.redrain.cast.capture.PrivateVideoCapture.bind(checkNotNull(captureConfiguration))
                                actualVideo = "Actual video: ${videoFormat.mime} ${videoFormat.width}x${videoFormat.height}, generation ${message.generation}"
                            } else {
                                val format = checkNotNull(audioFormat)
                                audio = createdAudio
                                audioV4Lease = lease
                                recoveryFormat = format
                                activeAudioFormat = format
                                val configureCapture = if (lease != null && lease.identity.incarnation > 1)
                                    dev.redrain.cast.capture.PrivateAudioCapture::recover
                                else dev.redrain.cast.capture.PrivateAudioCapture::configure
                                configureCapture(this@Connection, session, message.generation, format) {
                                    liveCastCurrent()
                                }
                                audioPacketTiming = checkNotNull(packetTiming)
                                actualAudio = "Actual audio: ${format.codec} ${format.sampleRate} Hz ${format.channels}ch, pre-skip ${format.preSkip}, generation ${message.generation}\n${checkNotNull(audioDescription)}"
                            }
                            if (createdPresentation != null) presentation = createdPresentation
                            installed = true
                            if (lease != null) checkNotNull(lane).v4NativeInstalled = true
                            val trackState = trackState(message.track)
                            if (lease == null) trackState.ready(message.track)
                            else trackState.readyLane(message.track, lease.identity.incarnation)
                            initiallyReady[message.track].set(true)
                            isolationChanged()
                            if (videoClockNegotiated && streamRecovery && message.track == 1) {
                                videoRecovering = true
                                awaitingRecoveryKey = true
                                if (videoRecoveryAt == 0L) videoRecoveryAt = now()
                            }
                            if (if (videoClockNegotiated) settings.tracks.all { initiallyReady[it].get() }
                                else trackState.allReady()) {
                                tracksReady = true
                                if (!videoClockNegotiated && streamRecovery && settings.videoEnabled) {
                                    videoRecovering = true
                                    awaitingRecoveryKey = true
                                    shared.recoveryStartup = true
                                    if (videoRecoveryAt == 0L) videoRecoveryAt = now()
                                    phase = "Recovering"
                                } else phase = if (recovering) "Recovering" else "Playing"
                                playing = true
                            }
                            if (lease == null) publishTrackControl(readyMessage, message.track, message.generation)
                            return true
                        }
                        if (lease == null) installState()
                        else checkNotNull(v4Lanes).withCurrent(lease, message.generation,
                            installedWorker, update = { installState() })
                    }
                }
                if (message.track == 1) videoOutput.whileOpen { installIfCurrent() }
                else installIfCurrent()
                if (installed && lease != null) {
                    if (!current()) return
                    if (deferredAudio || v4AudioCutoff != null) {
                        if (audioRecoveryAt == 0L) audioRecoveryAt = now()
                        shared.beginAudioRecovery(audioEpoch * 2)
                    }
                    (createdVideo ?: checkNotNull(createdAudio)).start()
                    val worker: Any = createdVideo ?: checkNotNull(createdAudio)
                    val ready = v4Lanes?.ready(lease, message.generation, worker, checkNotNull(laneReady))
                        ?: return
                    createdAudio?.let { v4AudioReadyOwnerForTests?.invoke(ready, it) }
                    publishTrackControl(ready, message.track, message.generation, lane)
                }
                if (playing && current()) {
                    val presentationStatus = when {
                        request?.estimatedAudioLed != true -> "Surface ready; independent track playback active."
                        v4Lanes?.audioUnavailable == true -> "Audio sync lost; video paused."
                        else -> "Surface ready; video waits for the audio clock."
                    }
                    onStatus("Playing: $senderName", "$requestSummary\n$actualVideo\n$decoderDescription\n$actualAudio\n$presentationStatus")
                }
            } finally {
                if (!installed) {
                    onDiscoveryDiagnostic("event=RETIRED_TRACK_CONFIGURATION track=${message.track} generation=${message.generation}")
                    val cleanup = {
                        retireResources {
                        try { createdVideo?.let { videoOutput.release(it) } } finally {
                            try { createdAudio?.close() } finally { createdPresentation?.close() }
                        }
                        }
                    }
                    if (nativeAttempt == null) cleanup()
                    else {
                        v4NativeAttempts.remove(checkNotNull(lease), nativeAttempt)
                        if (finishV4Attempt(nativeAttempt, cleanup))
                            v4RetiredForTests(message.track, checkNotNull(lease).identity.incarnation)
                    }
                }
            }
            }
            } finally {
                if (installed) captureConfiguration?.let {
                    configurationBoundary("initial-trace-publish", message.track, message.generation)
                    dev.redrain.cast.capture.PrivateVideoCapture.publishConfiguration(it)
                }
            }
        }

        private inline fun <T> diagnosticRecoveryCall(track: Int, generation: Long, point: DiagnosticPoint, call: () -> T): T {
            val diagnostics = RemoteDiagnostics.recorder
            if (!diagnostics.enabled("receiver", session, DiagnosticKind.RECOVERY) &&
                !TelemetryRegistry.has("receiver", session)) return call()
            val operation = diagnostics.operation("receiver", session, DiagnosticKind.RECOVERY)
            diagnostics.observe("receiver", session, DiagnosticKind.RECOVERY, DiagnosticStage.BEGIN,
                track, generation.toInt(), operation = operation, point = point)
            try {
                val result = call()
                diagnostics.observe("receiver", session, DiagnosticKind.RECOVERY, DiagnosticStage.COMPLETE,
                    track, generation.toInt(), operation = operation, point = point)
                return result
            } catch (e: Exception) {
                diagnostics.observe("receiver", session, DiagnosticKind.RECOVERY, DiagnosticStage.FAILED,
                    track, generation.toInt(), operation = operation, point = point, reason = DiagnosticReason.FAILURE)
                throw e
            }
        }

        private fun retireResources(action: () -> Unit) {
            try {
                action()
            } catch (e: Exception) {
                resourceRetirementFailed.set(true)
                throw e
            }
        }

        private fun configureRecovery(message: Message) {
            val track = message.track
            if (track == 1 && videoOutput.isClosed) {
                onDiscoveryDiagnostic("event=RETIRED_TRACK_CONFIGURATION track=$track generation=${message.generation}")
                return
            }
            if (track == 1) lastVideoPacketAt = null else lastAudioPacketAt = null
            val (settings, originalAudioFormat) = withTrackLock(track) {
                if (stopping.get()) return
                protocolRequire(accepted && active.get() === this &&
                    trackInitiallyReady(track),
                    "Recovery preceded initialized tracks")
                checkNotNull(request) to if (track == 2) recoveryFormat else null
            }
            val json = message.json()
            val videoFormat = if (track == 1) validateHdrOutput(Configuration.video(json, settings)) else null
            val audioFormat = if (track == 2) Configuration.audio(json, settings) else null
            configurationBoundary("recovery-ready-prepare", track, message.generation)
            val readyMessage = Message.json(Type.STREAM_READY, JSONObject().put("ok", true),
                session, track, message.generation)
            val captureConfiguration = videoFormat?.let { format ->
                configurationBoundary("recovery-trace-prepare", track, message.generation)
                dev.redrain.cast.capture.PrivateVideoCapture.prepareConfiguration(
                    this@Connection, session, message.generation, format) {
                    liveCastCurrent() && videoGeneration == message.generation && activeVideoFormat === format
                }
            }
            val audioValidation = if (track == 2) runCatching {
                val original = checkNotNull(originalAudioFormat)
                val proposed = checkNotNull(audioFormat)
                protocolRequire(proposed.copy(configuration = original.configuration) == original &&
                    proposed.configuration.contentEquals(original.configuration),
                    "Audio format changes require a new capture session", "UNSUPPORTED_CONFIG")
                StreamRecoveryProtocol.timestamp(json, "recoveryPtsUs")
            }.onFailure { if (it !is Exception) throw it } else null
            TelemetryRegistry.trackConfiguration("receiver", session, track, message.generation.toInt(),
                if (track == 1) settings.videoCodec else audioFormat?.codec.orEmpty(),
                videoFormat?.width ?: 0, videoFormat?.height ?: 0, audioFormat?.sampleRate ?: 0, audioFormat?.channels ?: 0)
            if (track == 1) videoIsolation.get()?.restore() else audioIsolation.get()?.restore()
            withTrackLock(track) {
                if (stopping.get()) return
                protocolRequire(accepted && active.get() === this && request === settings &&
                    trackInitiallyReady(track),
                    "Recovery preceded initialized tracks")
                protocolRequire(message.generation <= Int.MAX_VALUE, "Recovery track generation exhausted")
                if (track == 2) {
                    protocolRequire(recoveryFormat === originalAudioFormat, "Recovery preceded initialized tracks")
                    audioRecoveryCutoff = checkNotNull(audioValidation).getOrThrow()
                }
                trackState(track).configure(track, message.generation, if (track == 1) settings.videoCodec else settings.audioCodec)
                if (track == 1) {
                    dev.redrain.cast.capture.PrivateVideoCapture.invalidate(this)
                    videoRecovering = true
                    awaitingRecoveryKey = false
                    recoveryKeyPts = null
                    if (videoRecoveryAt == 0L) videoRecoveryAt = now()
                    retiredVideoThrough = maxOf(retiredVideoThrough, videoGeneration)
                    videoGeneration = message.generation
                } else {
                    TelemetryRegistry.freezeReceiver(session, audioGeneration.toInt())
                    audioRecovering = true
                    audioRecoveryAdmitted = false
                    if (audioRecoveryAt == 0L) audioRecoveryAt = now()
                    retiredAudioThrough = audioEpoch
                    retiredAudioGeneration = audioGeneration
                    audioGeneration = message.generation
                }
                liveGenerations.publishTrack(track, message.generation)
                phase = if (videoClockNegotiated && !tracksReady) "Initializing tracks" else "Recovering"
            }
            if (track == 2)
                clock.beginAudioRecovery(message.generation * 2)
            fun current() = accepted && !stopping.get() && active.get() === this &&
                (track != 1 || !videoOutput.isClosed) &&
                (if (track == 1) videoGeneration else audioGeneration) == message.generation
            recoveryScheduler.schedule(track, message.generation.toInt(), ::current) {
                var installed = false
                try {
                    withPlaybackOperation(track) operations@ {
                        if (!current()) {
                            if (track == 1 && videoOutput.isClosed)
                                onDiscoveryDiagnostic("event=RETIRED_TRACK_CONFIGURATION track=$track generation=${message.generation}")
                            return@operations
                        }
                        val retired: Pair<VideoPlayer?, AudioPlayer?> = withTrackLock(track) {
                            if (track == 1) (video to null).also { video = null }
                            else (null to audio).also { audio = null }
                        }
                        retireResources {
                            diagnosticRecoveryCall(track, message.generation, DiagnosticPoint.RECOVERY_RETIRE) {
                                try { retired.first?.let { videoOutput.release(it) } } finally { retired.second?.close() }
                            }
                        }
                        if (!current()) return@operations
                        val sameRaster = videoFormat?.let { format ->
                            activeVideoFormat?.let { it.width == format.width && it.height == format.height } == true
                        } ?: true
                        var createdVideo: VideoPlayer? = null
                        var createdAudio: AudioPlayer? = null
                        fun retireCreated() {
                            val oldVideo = createdVideo
                            val oldAudio = createdAudio
                            createdVideo = null
                            createdAudio = null
                            retireResources {
                                try { oldVideo?.let { videoOutput.release(it) } } finally { oldAudio?.close() }
                            }
                        }
                        try {
                            if (track == 1) {
                                createdVideo = diagnosticRecoveryCall(track, message.generation, DiagnosticPoint.RECOVERY_CONSTRUCT) {
                                    createVideoPlayer(checkNotNull(videoFormat), clock, message.generation)
                                }
                                if (createdVideo == null) {
                                    onDiscoveryDiagnostic("event=RETIRED_TRACK_CONFIGURATION track=$track generation=${message.generation}")
                                    return@operations
                                }
                            }
                            else createdAudio = diagnosticRecoveryCall(track, message.generation, DiagnosticPoint.RECOVERY_CONSTRUCT) {
                                createAudioPlayer(checkNotNull(audioFormat).copy(preSkip = 0), clock,
                                    message.generation, audioRecoveryCutoff)
                            }
                            if (!sameRaster && current()) onVideoSize(checkNotNull(videoFormat).width, videoFormat.height)
                            val audioDescription = createdAudio?.decoderDescription
                            fun installIfCurrent() {
                                withTrackLock(track) {
                                    if (!current()) return@withTrackLock
                                    if (track == 1) {
                                        video = createdVideo
                                        activeVideoFormat = videoFormat
                                        dev.redrain.cast.capture.PrivateVideoCapture.bind(checkNotNull(captureConfiguration))
                                        actualVideo = "Actual video: ${checkNotNull(videoFormat).mime} ${videoFormat.width}x${videoFormat.height}, generation ${message.generation}"
                                        framePresented.set(false)
                                        awaitingRecoveryKey = true
                                    } else {
                                        audio = createdAudio
                                        val format = checkNotNull(audioFormat)
                                        activeAudioFormat = format
                                        dev.redrain.cast.capture.PrivateAudioCapture.recover(
                                            this@Connection, session, message.generation, format) {
                                            liveCastCurrent()
                                        }
                                        actualAudio = "Audio playback resynchronized; ${checkNotNull(audioDescription)}"
                                    }
                                    trackState(track).ready(track)
                                    installed = true
                                    publishTrackControl(readyMessage, track, message.generation)
                                }
                            }
                            if (track == 1) videoOutput.whileOpen { installIfCurrent() }
                            else installIfCurrent()
                            if (!installed) {
                                retireCreated()
                                return@operations
                            }
                            if (current()) {
                                onDiscoveryDiagnostic("event=STREAM_RECOVERY_READY track=$track generation=${message.generation}")
                            }
                        } catch (e: Exception) {
                            if (!installed) retireCreated()
                            throw e
                        }
                    }
                } catch (e: Exception) {
                    if (accepted && !stopping.get() &&
                        (if (track == 1) videoGeneration else audioGeneration) == message.generation && active.get() === this)
                        playbackFailed(if (e is PlaybackException) e.code else if (track == 1) "DECODER_FAILED" else "AUDIO_FAILED",
                            "Track $track recovery failed: ${e.message ?: e.javaClass.simpleName}",
                            if (track == 1) FailureOrigin.VIDEO else FailureOrigin.AUDIO, message.generation)
                    else if (e is InterruptedException || accepted && !stopping.get())
                        onDiscoveryDiagnostic("event=STREAM_RECOVERY_RETIRED exception=${e.javaClass.simpleName}")
                    else {
                        onStatus("Recovery cleanup failed", e.message ?: e.javaClass.simpleName)
                        reportFailure("INTERNAL", "Recovery resource retirement failed", FailureOrigin.CLEANUP)
                    }
                } finally {
                    if (installed) captureConfiguration?.let {
                        configurationBoundary("recovery-trace-publish", track, message.generation)
                        dev.redrain.cast.capture.PrivateVideoCapture.publishConfiguration(it)
                    }
                }
            }
        }

        private fun createVideoPlayer(format: VideoFormat, shared: PlaybackClock, generation: Long,
                                      lane: Connection? = null): VideoPlayer? {
            onDiscoveryDiagnostic("event=VIDEO_CONFIGURATION_ADMISSION generation=$generation")
            beforeVideoConstructionForTests(generation)
            val lease = lane?.mediaLaneLease
            val player = AtomicReference<VideoPlayer?>()
            fun current() = running.get() && !stopping.get() && accepted && active.get() === this &&
                videoGeneration == generation &&
                (lease == null || player.get()?.let { v4Lanes?.current(lease, generation, it) } == true)
            val led = v4Lanes?.presentation
            val created = videoOutput.replaceIfOpen(led?.let { it::closeVideo }) {
                val failed: (String, String) -> Unit = { code, detail ->
                    if (current() && generation > retiredVideoThrough)
                        if (lane != null) lane.closeTransport()
                        else playbackFailed(code, detail, FailureOrigin.VIDEO, generation)
                    else onDiscoveryDiagnostic("event=RETIRED_VIDEO_FAILURE generation=$generation code=$code")
                }
                val queueSpanUs = checkNotNull(request?.receiverOptions?.videoQueueLimitMs) * 1000L
                (videoFactoryWithQueueLimit?.invoke(format, shared, failed, generation, queueSpanUs)
                    ?: videoFactory?.invoke(format, shared, failed, generation) ?: VideoPlayer(format,
                    videoSurface?.invoke(format) ?: checkNotNull(surface), shared,
                    { diagnostic ->
                        if (current()) {
                            decoderDescription = diagnostic
                            onStatus("Initializing video", "$senderName\n$requestSummary\nActual: ${format.width}x${format.height}; $diagnostic")
                        }
                    }, failed, {
                        if (current() && !videoRecovering &&
                            (tracksReady || videoClockNegotiated) && active.get() === this && videoGeneration == generation &&
                            framePresented.compareAndSet(false, true)) {
                            onScreenEvent(ReceiverScreenEvent.FramePresented)
                            onFramePresented { current() }
                        }
                    }, generation, outputAvailable = {
                        val caps = receiveCapabilities()
                        (caps.nativeHdrAvailable == true || format.toneMapToSdr && caps.hdrToSdr) &&
                            (request?.windowsEstimatedAudioLed != true || nativeHdrSurfaceAvailable())
                    }, onRotation = { rotation ->
                        val outputCurrent = { current() && !videoRecovering }
                        if (outputCurrent()) {
                            VideoPresentation.requireSupportedRotation(format.videoColor != null, rotation)
                            actualRotation = player.get()?.let { it to if (videoRotation) rotation else 0 }
                            if (videoRotation) onVideoRotation(rotation, outputCurrent)
                        }
                    }, videoQueueSpanUs = queueSpanUs)).also {
                    player.set(it)
                    led?.let { presentation ->
                        it.audioLedPresentation = presentation
                        it.presentationOwnerCurrent = { !videoOutput.isClosed && current() }
                        it.onPresentationBasis = { basis ->
                            onDiscoveryDiagnostic("event=VIDEO_PRESENTATION_BASIS session=$session generation=$generation " +
                                "basis=$basis profile=${if (presentation.estimated) "estimated" else "qualified"} " +
                                "hardware_alignment=unverified")
                        }
                    }
                    it.diagnosticSession = session
                    it.diagnosticGeneration = generation.toInt()
                    if (request?.receiverOptions?.playbackStats == true) it.useStatisticsDemand(statisticsDemand)
                    else it.statisticsEnabled = false
                    it.dropStaleOutput = streamRecovery
                    if (lease == null) it.onDecoded = { pts -> proveVideoKey(generation, pts, it) }
                    if (lane == null) it.start()
                }
            }
            if (created == null) videoConstructionRejectedForTests(generation)
            return created
        }

        private fun createAudioPlayer(format: AudioFormat, shared: PlaybackClock, generation: Long,
                                      cutoff: Long? = null, lane: Connection? = null): AudioPlayer {
            val epoch = ++audioEpoch
            val lease = lane?.mediaLaneLease
            val player = AtomicReference<AudioPlayer?>()
            fun current() = lease == null || player.get()?.let {
                v4Lanes?.current(lease, generation, it)
            } == true
            val failed: (String, String) -> Unit = { code, detail ->
                player.get()?.let { it.audioLedPresentation?.invalidate(it) }
                if (current() && accepted && !stopping.get() && epoch == audioEpoch && epoch > retiredAudioThrough) {
                    if (lane != null) lane.closeTransport()
                    else playbackFailed(code, detail, FailureOrigin.AUDIO, generation, epoch)
                } else onDiscoveryDiagnostic("event=RETIRED_AUDIO_FAILURE epoch=$epoch code=$code")
            }
            // Reports can outlive the player; the callback captures only this immutable label
            // and uses process-lifetime Android logging, not connection or player resources.
            val diagnosticLabel = "session=$session audio_epoch=$epoch"
            val queueSpanUs = checkNotNull(request?.receiverOptions?.audioQueueLimitMs) * 1000L
            return (audioFactoryWithQueueLimit?.invoke(format, shared, failed, queueSpanUs)
                ?: audioFactory?.invoke(format, shared, failed) ?: AudioPlayer(format, shared, failed,
                onClockCorrection = { android.util.Log.i("ScreenCopyReceiver", it.logMessage()) },
                onOutputTiming = { android.util.Log.i("ScreenCopyReceiver", "event=AUDIO_OUTPUT_CLOCK stage=PCM_COMPENSATION ${it.logMessage()}") },
                onUnderrunRecovery = { android.util.Log.w("ScreenCopyReceiver", it.logMessage()) },
                onRegulation = { android.util.Log.i("ScreenCopyReceiver", it.logMessage()) },
                onServiceDiagnostic = { android.util.Log.i("ScreenCopyReceiver", "$diagnosticLabel $it") },
                audioQueueSpanUs = queueSpanUs)).also {
                player.set(it)
                if (format.sourceClockQualified || format.estimatedSourceClock) it.audioLedPresentation = v4Lanes?.presentation
                if (request?.estimatedAudioLed == true) {
                    val mapping = when {
                        !format.estimatedSourceClock -> "missing"
                        format.windowsEstimatedSourceClock && format.codec == "pcm" -> "windows-packet-qpc"
                        format.windowsEstimatedSourceClock -> "windows-coded-origin"
                        else -> "capture-estimate"
                    }
                    onDiscoveryDiagnostic("event=AUDIO_PRESENTATION_MAPPING session=$session generation=$generation mapping=$mapping")
                }
                it.diagnosticSession = session
                it.diagnosticGeneration = generation.toInt()
                shared.diagnosticGeneration = generation.toInt()
                it.resetAudioStartEvidence()
                if (request?.receiverOptions?.playbackStats == true) it.useStatisticsDemand(statisticsDemand)
                else it.statisticsEnabled = false
                it.recoveryCutoffUs = cutoff
                if (RemoteDiagnostics.recorder.enabled("receiver", session, DiagnosticKind.SESSION))
                    RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.SESSION,
                        DiagnosticStage.CONFIG, 2, generation.toInt(),
                        metadata = DiagnosticConfiguration(DiagnosticCodec.from(format.codec),
                            format.sampleRate, format.channels, audioPacketTiming?.prerollUs))
                RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.RECOVERY,
                    DiagnosticStage.CONFIG, 2, generation.toInt(), cutoff = cutoff ?: -1,
                    count = format.preSkip.toLong())
                it.onFirstSubmitted = { pts -> if (lane == null) completeAudio(epoch, generation, pts) }
                it.onPositiveSourceSubmitted = {
                    if (current() && request?.videoEnabled == false && active.get() === this &&
                        accepted && !stopping.get() && !terminalError && epoch == audioEpoch)
                        onAudioSubmitted(connectionId, session, epoch)
                }
                if (streamRecovery) it.onRecoveryPressure = { pressure ->
                    if (lane == null) requestRecovery(pressure, epoch)
                    else player.get()?.let { worker -> lane.requestV4Recovery(worker, generation, epoch, pressure) }
                }
                if (lane == null) it.start()
            }
        }

        private fun proveVideoKey(generation: Long, decodedPts: Long, worker: VideoPlayer) {
            if (!streamRecovery || recoveryKeyPts == null) return
            val completed = withTrackLock(1) {
                val key = recoveryKeyPts ?: return@withTrackLock null
                if (!accepted || stopping.get() || video !== worker || generation != videoGeneration ||
                    generation <= retiredVideoThrough || decodedPts < key || keyProvedGeneration == generation) return@withTrackLock null
                tryVideoProof(VideoProofCandidate(generation, decodedPts))
            }

            completed?.let {
                video?.takeIf { it === worker && it.diagnosticGeneration.toLong() == generation }
                    ?.protectRecoveryPicture(decodedPts)
                reportRecoveryComplete(1, it)
            }
        }

        private fun completeV4Proof(lease: ReceiverV4Lanes.Lease, generation: Long,
                                    worker: TrackWorker, epoch: Long) {
            val completed = withTrackLock(lease.identity.track) {
                if (!accepted || stopping.get() || v4Lanes?.current(lease, generation, worker) != true)
                    return@withTrackLock false
                if (lease.identity.track == 1) {
                    if (video !== worker) return@withTrackLock false
                    videoRecoveryAt = 0
                } else {
                    if (audio !== worker || audioEpoch != epoch) return@withTrackLock false
                    // The control writer has matched legacy COMPLETE or this attempt's qualified PLAYED.
                    audioRecoveryAt = 0
                }
                phase = if (!tracksReady) "Initializing tracks" else if (recovering) "Recovering" else "Playing"
                true
            }
            if (completed) {
                if (lease.identity.track == 2) clock.endAudioRecovery(epoch * 2)
                reportRecoveryComplete(lease.identity.track, generation)
            }
        }

        private fun tryVideoProof(candidate: VideoProofCandidate): Long? {
            val key = recoveryKeyPts ?: return null
            val generation = candidate.generation
            if (!accepted || stopping.get() || generation != videoGeneration ||
                generation <= retiredVideoThrough || candidate.ptsUs < key || keyProvedGeneration == generation) return null
            publishTrackControl(Message.json(Type.STATUS,
                StreamRecoveryProtocol.status(StreamRecoveryProtocol.KEY, 1, generation, key), session),
                1, generation)
            keyProvedGeneration = generation
            return completeRecovery(1, key)
        }

        private fun completeAudio(epoch: Long, generation: Long, pts: Long) {
            val completion = if (streamRecovery) Message.json(Type.STATUS,
                StreamRecoveryProtocol.status(StreamRecoveryProtocol.COMPLETE, 2, generation, pts), session) else null
            fun completeLocked(): Long? {
                if (!streamRecovery || !accepted || stopping.get() || !audioRecovering || epoch != audioEpoch ||
                    generation != audioGeneration || epoch <= retiredAudioThrough || pts < audioRecoveryCutoff) return null
                return completeRecovery(2, pts, completion)
            }
            val completed = withTrackLock(2) { completeLocked() }
            completed?.let {
                clock.endAudioRecovery(generation * 2)
                if (dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
                    android.util.Log.w("ScreenCopyReceiver", "event=VIRTUAL_AUDIO_RECOVERY_PROOF physical_playback=false generation=$it pts_us=$pts")
                reportRecoveryComplete(2, it)
            }
        }

        private fun completeRecovery(track: Int, pts: Long, prepared: Message? = null): Long? {
            val generation = if (track == 1) videoGeneration else audioGeneration
            if (track == 1 && completedGeneration == generation || track == 2 && completedAudioEpoch == audioEpoch) return null
            publishTrackControl(prepared ?: Message.json(Type.STATUS,
                StreamRecoveryProtocol.status(StreamRecoveryProtocol.COMPLETE, track, generation, pts), session),
                track, generation)
            if (track == 1) {
                completedGeneration = generation
                videoRecoveryAt = 0
                clock.recoveryStartup = false
            } else {
                completedAudioEpoch = audioEpoch
                audioRecoveryAt = 0
                audioRecovering = false
            }
            phase = if (videoClockNegotiated && !tracksReady) "Initializing tracks"
                else if (recovering) "Recovering" else "Playing"
            return generation
        }

        private fun reportRecoveryComplete(track: Int, generation: Long) {
            val virtual = dev.redrain.cast.BuildConfig.DEBUG && dev.redrain.cast.BuildConfig.VIRTUAL_AUDIO_EXPERIMENT
            onDiscoveryDiagnostic("event=STREAM_RECOVERY_COMPLETE track=$track generation=$generation" +
                if (virtual) " audio_clock=virtual_discard physical_playback=false" else "")
            RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.RECOVERY, DiagnosticStage.COMPLETE,
                track, generation.toInt())
        }

        private fun recordTelemetryPressure(pressure: QueuePressure, generation: Int) {
            TelemetryRegistry.event("receiver", session, DiagnosticKind.RECOVERY.ordinal + 1,
                DiagnosticStage.PRESSURE.ordinal, pressure.track, generation, pressure.spanUs,
                listOf(pressure.limit.ordinal.toLong(), pressure.queuedPackets.toLong(), pressure.queuedBytes.toLong(),
                    pressure.attemptedPackets.toLong(), pressure.attemptedBytes, pressure.maxPackets.toLong(),
                    pressure.maxBytes.toLong(), pressure.maxSpanUs, pressure.waitedMs), pressure = true)
        }

        private fun send(type: Type, json: JSONObject, track: Int = 0, generation: Long = 0) {
            send(Message.json(type, json, session, track, generation))
        }

        private fun publishTrackControl(message: Message, track: Int, generation: Long,
                                        lane: Connection? = null) {
            if (!accepted || stopping.get() || active.get() !== this) return
            val worker = (if (track == 1) video else audio) ?: return
            val epoch = if (track == 2) audioEpoch else 0L
            val cutoff = if (track == 2) audioRecoveryCutoff else -1L
            val lease = lane?.mediaLaneLease
            val queued = offerTrackControl(track, message, current = {
                running.get() && accepted && !stopping.get() && !terminalError &&
                    firstFailure.get() == null && active.get() === this &&
                    (lease == null || v4Lanes?.current(lease, generation, worker) == true) &&
                    (if (track == 1) videoGeneration == generation && video === worker && !videoOutput.isClosed
                    else audioGeneration == generation && audio === worker && audioEpoch == epoch)
            }, admitted = {
                if (message.type == Type.STREAM_READY)
                    RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.RECOVERY,
                        DiagnosticStage.READY, track, generation.toInt(), cutoff = cutoff)
            }, guardWriteClaim = if (track == 2 && message.type == Type.STREAM_READY &&
                lease != null && request?.windowsEstimatedAudioLed == true) {
                { claim -> v4Lanes?.claimWindowsAudioReady(lease, generation, worker, claim) == true }
            } else null)
            if (!queued && lane != null) lane.closeTransport()
        }

        private fun send(message: Message) {
            if (stopping.get() && message.type in setOf(Type.STATUS, Type.STREAM_READY)) return
            checkNotNull(writer) { "TCP writer is not available" }.offer(message) {
                !stopping.get() || message.type !in setOf(Type.STATUS, Type.STREAM_READY)
            }
        }

        private fun sendTerminal(type: Type, reason: String, cleanupSucceeded: Boolean = true,
                                 errorCode: String? = null,
                                 skip: ReceiverTelemetrySession.FinalSkipReason? = null) {
            fun body() = if (type == Type.ERROR) JSONObject().put("code", errorCode)
                .put("message", reason).put("fatal", true) else JSONObject().put("reason", reason)
            if (!telemetryNegotiated) {
                writer?.fenceTrackPublications()
                checkNotNull(writer).offerTerminalTransaction(type, null, now() + 2000,
                    { Message.json(type, body(), session) })
                return
            }
            val deadlineNs = System.nanoTime() + TelemetryTerminalBudget.FINAL_TRANSACTION_NS
            val owner = telemetry
            val controlWriter = checkNotNull(writer) { "TCP writer is not available" }
            controlWriter.fenceTrackPublications()
            var result: ReceiverTelemetrySession.FinalResult? = null
            controlWriter.offerTerminalTransaction(
                    type, null, now() + TelemetryTerminalBudget.FINAL_TRANSACTION_NS / 1_000_000,
                    { sent -> Message.json(type, body().apply {
                        if (telemetryNegotiated) {
                            put("finalSeq", if (sent) result?.batch?.sequence?.toString() ?: JSONObject.NULL else JSONObject.NULL)
                            put("cleanupSucceeded", cleanupSucceeded)
                            if (!sent) put("finalSkipReason",
                                (result?.reason ?: if (result?.batch != null)
                                    ReceiverTelemetrySession.FinalSkipReason.WRITE_SKIPPED
                                else ReceiverTelemetrySession.FinalSkipReason.UNAVAILABLE).name)
                            result?.takeIf { !sent && it.reason ==
                                ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT }?.let {
                                put("preparationTimeout", DiagnosticPreparationTimeout(
                                    it.phase, it.elapsedNs.coerceAtLeast(0), it.activeProducers.coerceAtLeast(0)).json())
                            }
                        }

                    }, session) }, bounded = true, prepareFinal = { discardedTelemetry ->
                        if (discardedTelemetry) owner?.publicationUnsent()
                        val loss = controlWriter.sealRetirementMetrics()
                        owner?.setControlRetirementLoss(loss.dropped, loss.pending, loss.uncertain)
                        TelemetryRegistry.end("receiver", owner)
                        result = if (skip == null) owner?.requestFinalResult(cleanupSucceeded, deadlineNs) else {
                            owner?.requestFinal(false, System.nanoTime())
                            ReceiverTelemetrySession.FinalResult(null, skip)
                        }
                        result?.takeIf { it.reason == ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT }?.let {
                            try {
                                onDiscoveryDiagnostic("event=TELEMETRY_FINAL_PREPARATION_TIMEOUT phase=${it.phase}" +
                                    " elapsed_ns=${it.elapsedNs} active_producers=${it.activeProducers}")
                            } catch (_: Exception) { }
                        }
                        result?.batch?.let { Message(Type.STATUS, session = session, payload = it.payload) }
                    })
        }

        private fun beginFatalRetirement(code: String, detail: String) {
            if (!fatalReply.compareAndSet(null, code to detail)) return
            controlEvidence?.fail()
            writer?.fenceTrackPublications()
            retireLive()
            if (!telemetryNegotiated) {
                try { send(Type.ERROR, JSONObject().put("code", code).put("message", detail).put("fatal", true)) }
                catch (error: Exception) {
                    onStatus("Connection cleanup failed", error.message ?: error.javaClass.simpleName)
                    closeTransport()
                }
                return
            }
            val retire: () -> Unit = {
                try { completeFatalRetirement(false, ReceiverTelemetrySession.FinalSkipReason.UNAVAILABLE) }
                catch (error: Exception) {
                    onStatus("Connection cleanup failed", error.message ?: error.javaClass.simpleName)
                    closeTransport()
                    writer?.close()
                }
            }
            fatalCleanupDeadline = controlEvidence?.schedule(timer, TelemetryTerminalBudget.FATAL_CLEANUP_MS,
                TimeUnit.MILLISECONDS, retire) ?: timer.schedule(retire, TelemetryTerminalBudget.FATAL_CLEANUP_MS,
                TimeUnit.MILLISECONDS)
        }

        private fun completeFatalRetirement(cleanupSucceeded: Boolean,
                                            skip: ReceiverTelemetrySession.FinalSkipReason? = null) {
            withLaneCompletions { synchronized(fatalAdmissionLock) {
                val reply = fatalReply.get() ?: return
                if (!telemetryNegotiated || !fatalTerminalClaimed.compareAndSet(false, true)) return
                fatalCleanupDeadline?.cancel(false)
                sendTerminal(Type.ERROR, reply.second, cleanupSucceeded, reply.first, skip)
            } }
        }

        private fun reportFailure(code: String, detail: String, origin: FailureOrigin, pressure: QueuePressure? = null,
            outputPreparation: OutputPreparationDiagnostic? = null, videoDiagnostic: VideoDiagnostic? = null,
            failureGeneration: Int? = null, messageTrack: Int? = null) {
            if (active.get() === this) statisticsPublication = null
            val diagnostic = FailureDiagnostic.classify(code, origin, phase, detail, pressure, outputPreparation, videoDiagnostic)
            if (!firstFailure.compareAndSet(null, diagnostic)) return
            val failureTrack = messageTrack ?: when (origin) { FailureOrigin.AUDIO -> 2; FailureOrigin.VIDEO -> 1; else -> 0 }
            val causalGeneration = failureGeneration ?: when (failureTrack) {
                1 -> videoGeneration.toInt()
                2 -> audioGeneration.toInt()
                else -> 0
            }
            pressure?.let { recordTelemetryPressure(it,
                (if (it.track == 1) videoGeneration else if (it.track == 2) audioGeneration else 0).toInt()) }
            TelemetryRegistry.event("receiver", session, DiagnosticKind.SESSION.ordinal + 1,
                DiagnosticStage.FAILED.ordinal, failureTrack, 0, IncidentEvidence.cause(code),
                listOf(origin.ordinal.toLong()), failure = true, causalGeneration = causalGeneration)
            RemoteDiagnostics.recorder.observe("receiver", session, DiagnosticKind.SESSION, DiagnosticStage.FAILED,
                track = when (origin) { FailureOrigin.AUDIO -> 2; FailureOrigin.VIDEO -> 1; else -> 0 },
                generation = causalGeneration, reason = DiagnosticReason.FAILURE,
                metadata = DiagnosticTerminalFailure(IncidentEvidence.cause(code), origin.ordinal))
            onFailure(diagnostic)
            onScreenEvent(ReceiverScreenEvent.Problem(code, diagnostic.reason, diagnostic.pressure))
        }

        private fun playbackFailed(code: String, reason: String, origin: FailureOrigin,
                                   generation: Long, epoch: Long? = null) {
            withRetirementLock {
                if (controlCleanupStarted) return
                withPlaybackLock {
                    if (!accepted || active.get() !== this ||
                        if (origin == FailureOrigin.VIDEO)
                            generation != videoGeneration || generation <= retiredVideoThrough
                        else generation != audioGeneration ||
                            epoch != null && (epoch != audioEpoch || epoch <= retiredAudioThrough)) return
                    if (stopping.get() || !playbackError.compareAndSet(null, reason)) return
                    fencePresentation()
                    terminalError = true
                    stopAt = now()
                    stopping.set(true)
                }
                onStatus("Playback failed", "$reason\nReconnect after reducing sender load or fixing the output device.")
                val reportOrigin = if (code == "AUDIO_FAILED") FailureOrigin.AUDIO else origin
                if (active.get() === this) reportFailure(code, reason, reportOrigin,
                    failureGeneration = generation.toInt().takeIf { reportOrigin == origin })
                beginFatalRetirement(code, reason)
                retireFailedSession()
            }
        }

        private fun retireFailedSession() {
            closeMedia()
            if (!fatalWork.compareAndSet(FatalWork.NOT_STARTED, FatalWork.RUNNING)) return
            val observationProducer = controlEvidence?.producer()
            try {
                recoveryExecutor.execute {
                    try {
                    var cleanupSucceeded = true
                    var interrupted = false
                    try {
                        stopPlayback()
                    } catch (error: Exception) {
                        cleanupSucceeded = false
                        if (running.get() && active.get() === this)
                            onStatus("Playback cleanup failed", error.message ?: error.javaClass.simpleName)
                        reportFailure("INTERNAL", "Playback cleanup failed", FailureOrigin.CLEANUP)
                    } finally {
                        recoveryScheduler.shutdown()
                        while (true) {
                            try {
                                if (recoveryScheduler.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) break
                            } catch (_: InterruptedException) {
                                interrupted = true
                            }
                        }
                        recoveryObservationProducer?.close()
                        val nativeRetired = awaitV4NativeRetirement()
                        val nativePending = v4OutstandingAttempts.any { !it.settled() }
                        val canCompleteLater = cleanupSucceeded && !nativeRetired &&
                            !resourceRetirementFailed.get() && v4OutstandingAttempts.none { it.cleanupFailure() != null }
                        if (canCompleteLater) fatalNativePending.set(true)
                        cleanupSucceeded = cleanupSucceeded && nativeRetired && !resourceRetirementFailed.get()
                        val retired = cleanupSucceeded
                        if (!nativePending) proxyRetired(retired, fatal = true)
                        var terminalFailure = false
                        try {
                            completeFatalRetirement(cleanupSucceeded,
                                if (nativePending) ReceiverTelemetrySession.FinalSkipReason.UNAVAILABLE else null)
                            writer?.close()
                        } catch (error: Exception) {
                            terminalFailure = true
                            cleanupSucceeded = false
                            if (running.get() && active.get() === this)
                                onStatus("Connection cleanup failed", error.message ?: error.javaClass.simpleName)
                            reportFailure("INTERNAL", "Connection cleanup failed", FailureOrigin.CLEANUP)
                        } finally {
                            proxyControlClosed.set(true)
                            closeProxyAfterFatalRetirement()
                            socket.close()
                            finishFatalCleanup(control = false,
                                failed = terminalFailure || (!cleanupSucceeded && !canCompleteLater), retired = retired)
                            if (interrupted) Thread.currentThread().interrupt()
                        }
                    }
                    } catch (error: Throwable) { controlEvidence?.fail(); throw error }
                    finally { observationProducer?.close() }
                }
            } catch (error: java.util.concurrent.RejectedExecutionException) {
                controlEvidence?.fail()
                observationProducer?.close()
                onStatus("Session cleanup failed", "Playback retirement worker is unavailable")
                reportFailure("INTERNAL", "Playback retirement worker is unavailable", FailureOrigin.CLEANUP)
                if (!telemetryNegotiated && proxyOffer?.flags?.contains("audio.timing") == true) closeProxy()
                finishFatalCleanup(control = false, failed = true)
            }
        }

        private fun finishFatalCleanup(control: Boolean, failed: Boolean = false, retired: Boolean = false) {
            withRetirementLock {
                if (control) controlCleanupFinished.countDown() else {
                    if (!fatalWork.compareAndSet(FatalWork.RUNNING,
                            if (retired) FatalWork.RETIRED else FatalWork.FAILED)) return
                }
                retirementFailed = retirementFailed || failed
                promoteSettledFatalNative()
                releaseOwnershipIfReady()
            }
        }

        private fun promoteSettledFatalNative() {
            if (fatalNativePending.get() && !resourceRetirementFailed.get() &&
                v4OutstandingAttempts.none { !it.succeeded() } &&
                fatalWork.compareAndSet(FatalWork.FAILED, FatalWork.RETIRED)) {
                fatalNativePending.set(false)
            }
        }

        fun receiverDestroyed() {
            try {
                if (fatalWork.get() != FatalWork.NOT_STARTED) {
                    closeTransport()
                    writer?.close()
                }
            } finally {
                withRetirementLock {
                    releaseOwnershipIfReady()
                }
            }
        }

        private fun finishOrdinaryCleanup(failed: Boolean) {
            withRetirementLock {
                retirementFailed = retirementFailed || failed
                controlCleanupFinished.countDown()
                releaseOwnershipIfReady()
            }
        }

        private fun releaseOwnershipIfReady() {
            if (ownershipReleased || controlCleanupFinished.count != 0L) return
            if (v4OutstandingAttempts.any { !it.succeeded() }) return
            val work = fatalWork.get()
            val failedForReport = if (work != FatalWork.NOT_STARTED) {
                // A control timeout is not retirement. Failed retirement remains fenced until destruction.
                if (running.get() && work != FatalWork.RETIRED) return
                retirementFailed
            } else {
                if (running.get() && (ordinaryStopInProgress || resourceRetirementFailed.get())) return
                retirementFailed || resourceRetirementFailed.get()
            }
            ownershipReleased = true
            releaseSession(failedForReport)
        }

        private fun releaseSession(cleanupFailed: Boolean) {
            var error: Throwable? = null
            var fatalError: Error? = null
            fun record(e: Throwable) {
                if (error == null) error = e else if (error !== e) error?.addSuppressed(e)
                if (e is Error && fatalError == null) fatalError = e
            }
            fun attempt(action: () -> Unit) {
                try { action() } catch (e: Throwable) { record(e) }
            }
            try {
                if (active.get() === this) {
                    if (!liveTailDetached)
                        attempt { RemoteDiagnostics.recorder.sessionEnded("receiver", session) }
                    attempt { TelemetryRegistry.end("receiver", telemetry) }
                    attempt { telemetry?.requestFinal(false, System.nanoTime()) }
                }
                attempt { sessionLease?.close() }
                error?.let { failure ->
                    attempt { onStatus("Session cleanup failed", failure.message ?: failure.javaClass.simpleName) }
                    attempt { reportFailure("INTERNAL", "Session ownership cleanup failed", FailureOrigin.CLEANUP) }
                    try {
                        val details = listOf(failure, *failure.suppressed).joinToString("; ") {
                            "${it.javaClass.simpleName}: ${it.message ?: "no detail"}"
                        }
                        onDiscoveryDiagnostic("event=SESSION_CLEANUP_FAILED errors=$details")
                    } catch (e: Throwable) {
                        record(e)
                        try {
                            android.util.Log.e("ScreenCopyReceiver", "Session cleanup reporting failed", failure)
                        } catch (loggingError: Throwable) {
                            record(loggingError)
                            try { failure.printStackTrace() } catch (fallbackError: Throwable) { record(fallbackError) }
                        }
                    }
                }
            } finally {
                sessionLease = null
                val released = active.compareAndSet(this, null)
                if (released && running.get() && !cleanupFailed && error == null &&
                    !resourceRetirementFailed.get()) available()
            }
            fatalError?.let { throw it }
        }

        fun requestStop(reason: String) {
            if (active.get() === this) statisticsPublication = null
            val acceptedForStop = withRetirementLock {
                if (controlCleanupStarted) return
                val acceptedForStop = withPlaybackLock {
                    synchronized(active) {
                        if (stopping.get() || terminalError) return
                        if (connectionError.get() != null) return
                        fencePresentation()
                        if (sessionAccepted) reserveLiveTail()
                        receiverStopRequested = sessionAccepted
                        stopAt = now()
                        if (!stopping.compareAndSet(false, true)) {
                            receiverStopRequested = false
                            return
                        }
                        sessionAccepted
                    }
                }
                ordinaryStopInProgress = acceptedForStop
                acceptedForStop
            }
            if (!acceptedForStop) {
                closeTransport()
                return
            }
            writer?.fenceTrackPublications()
            retireLive()
            try {
                if (!telemetryNegotiated && protocolVersion != WireV4.VERSION) {
                    try {
                        if (orderlyStop) socket.soTimeout = 0
                        sendTerminal(Type.STOP, reason)
                    } catch (e: Exception) {
                        onStatus("Disconnect error", "${e.message ?: e.javaClass.simpleName}; connection closed")
                        abort()
                    } finally {
                        if (!orderlyStop) closeMedia()
                        var cleanupSucceeded = true
                        try { stopPlayback() } catch (e: Exception) {
                            cleanupSucceeded = false
                            onStatus("Playback cleanup failed", "${e.message ?: e.javaClass.simpleName}; reopen receiver")
                            closeTransport()
                        } finally { proxyRetired(cleanupSucceeded, fatal = false) }
                    }
                    return
                }
                try {
                    if (orderlyStop) socket.soTimeout = 0
                    if (!orderlyStop) closeMedia()
                    var cleanupSucceeded = true
                    try {
                        cleanupSucceeded = stopPlaybackAndRecovery()
                    } catch (e: Exception) {
                        cleanupSucceeded = false
                        onStatus("Playback cleanup failed", "${e.message ?: e.javaClass.simpleName}; reopen receiver")
                        reportFailure("INTERNAL", "Playback cleanup failed", FailureOrigin.CLEANUP)
                    }
                    if (!cleanupSucceeded && v4OutstandingAttempts.any { !it.settled() }) closeProxy()
                    else proxyRetired(cleanupSucceeded, fatal = false)
                    sendTerminal(Type.STOP, reason, cleanupSucceeded)
                } catch (e: Exception) {
                    onStatus("Disconnect error", "${e.message ?: e.javaClass.simpleName}; connection closed")
                    abort()
                }
            } finally {
                withRetirementLock {
                    ordinaryStopInProgress = false
                    if (fatalWork.get() == FatalWork.NOT_STARTED) releaseOwnershipIfReady()
                }
            }
        }

        private fun receiveStop(reason: String): Boolean {
            val preAccept = withPlaybackLock {
                synchronized(active) {
                    if (sessionAccepted) false else {
                        checkControlFailure()
                        fencePresentation()
                        stopping.set(true)
                        true
                    }
                }
            }
            if (preAccept) return true
            val crossed = withPlaybackLock {
                if (orderlyStop) true else {
                    if (stopping.get()) return false
                    fencePresentation()
                    reserveLiveTail()
                    stopAt = now()
                    stopping.set(true)
                    false
                }
            }
            if (crossed) awaitStopWrite() else {
                closeMedia()
                if (telemetryNegotiated || protocolVersion == WireV4.VERSION) {
                    var cleanupSucceeded = true
                    try {
                        cleanupSucceeded = stopPlaybackAndRecovery()
                    } catch (e: Exception) {
                        cleanupSucceeded = false
                        onStatus("Playback cleanup failed", "${e.message ?: e.javaClass.simpleName}; reopen receiver")
                        reportFailure("INTERNAL", "Playback cleanup failed", FailureOrigin.CLEANUP)
                    }
                    if (!cleanupSucceeded && v4OutstandingAttempts.any { !it.settled() }) closeProxy()
                    else proxyRetired(cleanupSucceeded, fatal = false)
                    proxyAfterRetirement()
                    sendTerminal(Type.SESSION_END, reason, cleanupSucceeded)
                } else {
                    var cleanupSucceeded = true
                    try { stopPlayback() } catch (e: Exception) {
                        cleanupSucceeded = false
                        throw e
                    } finally { proxyRetired(cleanupSucceeded, fatal = false) }
                    proxyAfterRetirement()
                    sendTerminal(Type.SESSION_END, reason)
                }
                proxyOrdinaryRetirementComplete = true
            }
            return true
        }

        private fun failOrderlyStop(error: Exception) {
            val code = when (error) {
                is ProtocolException -> error.code
                is java.net.SocketTimeoutException -> "TIMEOUT"
                is IOException -> "PROTOCOL"
                else -> "INTERNAL"
            }
            val detail = "Orderly Stop failed: ${error.message ?: error.javaClass.simpleName}"
            connectionError.compareAndSet(null, code to detail)
            fencePresentation()
            terminalError = true
            if (active.get() === this) {
                reportFailure(code, detail, FailureOrigin.SESSION)
                onStatus("Session error: $code", "$detail; reconnect")
            } else {
                onDiscoveryDiagnostic("event=UNOWNED_CONNECTION_FAILURE code=$code phase=$phase exception=${error.javaClass.simpleName}")
            }
            abort()
        }

        private fun awaitStopWrite() {
            protocolRequire(stopWritten.await(22, TimeUnit.SECONDS) && stopWrittenAt != null,
                "Receiver STOP did not finish before terminal acknowledgement", "TIMEOUT")
        }

        private fun finishV4Attempt(attempt: ReceiverV4NativeAttempts.Attempt, cleanup: () -> Unit): Boolean {
            try {
                return attempt.finish(cleanup)
            } finally {
                if (attempt.settled()) {
                    if (attempt.succeeded()) v4OutstandingAttempts.remove(attempt)
                    else resourceRetirementFailed.set(true)
                    withRetirementLock {
                        promoteSettledFatalNative()
                        releaseOwnershipIfReady()
                    }
                }
            }
        }

        private fun awaitV4NativeRetirement(): Boolean {
            if (protocolVersion != WireV4.VERSION) return true
            val attempts = withMediaLock {
                // Successful retirement shrinks the set without mediaLock; avoid Collection.toList's size-one fast path.
                v4OutstandingAttempts.iterator().asSequence().toList()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            for (attempt in attempts) {
                val remaining = deadline - System.nanoTime()
                try {
                    if (!attempt.await(remaining)) {
                        if (attempt.cleanupFailure() != null && active.get() === this)
                            reportFailure("INTERNAL", "Playback resource retirement failed", FailureOrigin.CLEANUP)
                        return false
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return !resourceRetirementFailed.get()
        }

        private fun stopPlayback() {
            if (protocolVersion == WireV4.VERSION) {
                if (orderlyStop) fenceMedia() else closeMedia()
                statisticsPublication = null
                resetStatistics()
                val oldPresentation = withPlaybackLock {
                    tracksReady = false
                    check(video == null && audio == null) { "V4 native worker was not fenced" }
                    presentation.also { presentation = null }
                }
                if (oldPresentation != null) checkNotNull(v4Lifetime).defer(oldPresentation)
                return
            }
            retireResources {
                val installed = withPlaybackLock { video to audio }
                try { installed.first?.halt() } finally { installed.second?.halt() }
                withPlaybackOperation(1) {
                    withPlaybackOperation(2) { retirePlayers() }
                }
            }
        }

        private fun stopPlaybackAndRecovery(): Boolean {
            stopPlayback()
            recoveryScheduler.shutdown()
            recoveryExecutor.shutdown()
            retireResources {
                check(recoveryScheduler.awaitTermination(3, TimeUnit.SECONDS)) { "Track recovery workers did not retire" }
                check(recoveryExecutor.awaitTermination(3, TimeUnit.SECONDS)) { "Recovery worker did not retire" }
            }
            if (!awaitV4NativeRetirement()) return false
            retireResources {
                check(!resourceRetirementFailed.get()) { "Playback resource retirement failed" }
            }
            return true
        }

        private fun retirePlayers() {
            dev.redrain.cast.capture.PrivateAudioCapture.invalidate(this)
            statisticsPublication = null
            resetStatistics()
            val retired = withPlaybackLock {
                tracksReady = false
                val values = Triple(video, audio, presentation)
                video = null
                audio = null
                presentation = null
                values
            }
            val (oldVideo, oldAudio, oldPresentation) = retired
            try {
                try { oldVideo?.halt() } finally { oldAudio?.halt() }
            } finally {
                try {
                    oldVideo?.let {
                        diagnosticRecoveryCall(1, videoGeneration, DiagnosticPoint.RECOVERY_RETIRE) { videoOutput.release(it) }
                    }
                } finally {
                    try {
                        oldAudio?.let {
                            diagnosticRecoveryCall(2, audioGeneration, DiagnosticPoint.RECOVERY_RETIRE) { it.close() }
                        }
                    } finally {
                        if (oldPresentation != null && protocolVersion == WireV4.VERSION && v4Lifetime != null)
                            checkNotNull(v4Lifetime).defer(oldPresentation)
                        else oldPresentation?.close()
                    }
                }
            }
        }

        fun tick() {
            if (diagnosticLane) return
            if (mediaOwner == null && retireExpiredV4Lanes()) return
            if (proxyOffer != null && !proxyReady && requestReceivedNs > 0 &&
                System.nanoTime() - requestReceivedNs >= 5_000_000_000L) {
                proxyGate.set(false)
                closeTransport()
                return
            }
            val time = now()
            val progressTimeout = if (phase == "Negotiating")
                org.screencopy.receiver.protocol.HdrPreparationDeadline.milliseconds(hdrVideoVersion) else 10_000
            val progressExpired = org.screencopy.receiver.protocol.HdrPreparationDeadline.expired(
                if (phase == "Negotiating") hdrVideoVersion else null, time - lastRead,
                if (phase == "Playing" || phase == "Recovering" || stopping.get()) 0 else time - phaseAt)
            if (mediaOwner != null) {
                if (v4MediaAckWriteAt?.let { time - it >= 2000 } == true) {
                    closeTransport()
                    return
                }
                if (readStartedAt?.let { time - it >= 10_000 } == true) {
                    val error = ProtocolException("TIMEOUT", "Media frame read blocked for 10 seconds")
                    val owner = checkNotNull(mediaOwner)
                    if (owner.orderlyStop) owner.failOrderlyStop(error)
                    else if (protocolVersion == WireV4.VERSION)
                        mediaLaneLease?.let { owner.retireV4Lane(it, this, error) }
                    else owner.mediaFailed(error)
                    closeTransport()
                } else if (writer?.stalled(time) == true) {
                    mediaOwner?.mediaFailed(ProtocolException("TIMEOUT", "Media HELLO write blocked"))
                    closeTransport()
                }
                return
            }
            if (orderlyStop) {
                when {
                    writer?.stalled(time) == true ->
                        failOrderlyStop(ProtocolException("TIMEOUT", "Control write blocked for 10 seconds"))
                    readStartedAt?.let { time - it >= 10_000 } == true ->
                        failOrderlyStop(ProtocolException("TIMEOUT", "Control frame read blocked for 10 seconds"))
                    stopWrittenAt == null && time - stopAt >= 22_000 ->
                        failOrderlyStop(ProtocolException("TIMEOUT", "Receiver STOP was not written within 22 seconds"))
                    stopWrittenAt?.let { time - it >= 22_000 } == true ->
                        failOrderlyStop(ProtocolException("TIMEOUT", "SESSION_END did not arrive within 22 seconds of STOP write"))
                }
                return
            }
            if (telemetryNegotiated && fatalReply.get() != null) return
            val disconnected = mediaDisconnect.get()
            if (!stopping.get() && disconnected != null && time - disconnected.second >= 500) {
                terminateMediaFailure(disconnected.first)
                return
            }
            when {
                protocolVersion != WireV4.VERSION && !stopping.get() && streamRecovery && (videoRecoveryAt > 0 && time - videoRecoveryAt >= 10_000 ||
                    audioRecoveryAt > 0 && time - audioRecoveryAt >= 10_000) -> {
                    val track = if (videoRecoveryAt > 0 && time - videoRecoveryAt >= 10_000) 1 else 2
                    TelemetryRegistry.event("receiver", session,
                        DiagnosticKind.RECOVERY.ordinal + 1, DiagnosticStage.FAILED.ordinal,
                        track, (if (track == 1) videoGeneration else audioGeneration).toInt(),
                        if (track == 1) videoRecoveryAt else audioRecoveryAt,
                        listOf(recoveryKeyPts ?: -1, time, 10_000, if (tracksReady) 1L else 0L,
                            if (videoRecovering) 1L else 0L, if (audioRecovering) 1L else 0L,
                            if (awaitingRecoveryKey) 1L else 0L, if (audioRecoveryAdmitted) 1L else 0L,
                            audioRecoveryCutoff, keyProvedGeneration, completedGeneration,
                            0L), failure = true)
                    val detail = "Track $track recovery produced no usable fresh media within 10 seconds"
                    if (sessionAccepted && telemetryNegotiated) {
                        terminateMediaFailure(ProtocolException("TIMEOUT", detail), detail)
                    } else {
                        connectionError.compareAndSet(null, "TIMEOUT" to detail)
                        closeTransport()
                    }
                }
                stopping.get() && time - stopAt >= 2000 -> closeTransport()
                (if (protocolVersion == WireV4.VERSION && accepted)
                    v4ControlTime() - lastV4ControlRead >= 10_000_000_000L else progressExpired) -> {
                    if (recordControlFailure("TIMEOUT", "No progress from sender within ${progressTimeout / 1000} seconds") &&
                        active.get() === this) onStatus("Session timed out", "No progress from sender within ${progressTimeout / 1000} seconds. Check its network and retry.")
                    closeTransport()
                }
                writer?.stalled(time) == true -> {
                    if (recordControlFailure("TIMEOUT", "Control write blocked for 10 seconds") &&
                        active.get() === this) onStatus("Connection stalled", "Control write blocked for 10 seconds; reconnect")
                    closeTransport()
                }
                writer != null && phase != "Setup" && time - lastWrite >= 2000 -> {
                    val nonce = (time % Int.MAX_VALUE).toInt()
                    controlStatistics.sentPing(nonce, time)
                    send(Type.PING, JSONObject().put("nonce", nonce))
                }
            }
        }

        fun abort() {
            fencePresentation()
            fenceProxyControl()
            if (active.get() === this) statisticsPublication = null
            receiverStopRequested = false
            stopping.set(true)
            stopWritten.countDown()
            closeMedia()
            closeTransport()
        }

        private fun receivedPong(nonce: Int) {
            controlStatistics.pong(nonce, now())
        }

        fun sampleStatistics(time: Long) {
            if (active.get() !== this) return
            val visibilityEpoch = statisticsDemand.get()
            val settings = request
            if (visibilityEpoch and 1L == 0L || settings?.receiverOptions?.playbackStats != true ||
                stopping.get() || !accepted || terminalError || firstFailure.get() != null) {
                return
            }
            val players = video to audio
            val epochs = videoGeneration to audioEpoch
            if (settings.videoEnabled && (players.first == null || players.first?.generation != epochs.first)) return
            val format = players.first?.format
            val control = controlStatistics.snapshot(time)
            val videoPath = players.first?.videoPathStatistics()
            val audioObservation = players.second?.freshAudioStatistics(time)
            val input = PlaybackStatisticsInput(
                session, epochs.first, epochs.second, when {
                    recovering -> "Recovering"
                    !tracksReady -> "Preparing"
                    players.second?.isolationActive() == true && audioObservation == null ->
                        "$phase · audio isolated · audio unavailable/stale"
                    players.second?.isolationActive() == true -> "$phase · audio isolated"
                    settings.audioCodec != null && audioObservation == null -> "$phase · audio unavailable/stale"
                    else -> phase
                },
                settings.videoCodec, settings.audioCodec, format?.width, format?.height, settings.fps,
                settings.videoBitrate, settings.audioBitrate,
                if (videoRotation) actualRotation?.takeIf { it.first === players.first }?.second else 0,
                settings.receiverOrientation.wireValue,
                receivedVideo.get(), receivedAudio.get(), videoPayload.get(), audioPayload.get(),
                players.first?.videoStatistics(), audioObservation,
                players.first?.panelQueueStatistics(), players.second?.panelQueueStatistics(), control.rttMs,
                control.lastValidControlAgeMs,
                lastVideoPacketAt?.let { (time - it).coerceAtLeast(0) },
                lastAudioPacketAt?.let { (time - it).coerceAtLeast(0) },
                decodedVideo = videoPath?.video, presentation = videoPath?.presentation,
                videoEnabled = settings.videoEnabled, audioRecovery = lastAudioRecovery.get()?.statistics,
                videoClock = if (!settings.videoEnabled) null else when {
                    !settings.audioLedPresentation -> org.screencopy.receiver.media.VideoClockStatus.INDEPENDENT
                    settings.estimatedAudioLed && v4Lanes?.audioUnavailable == true ->
                        org.screencopy.receiver.media.VideoClockStatus.AUDIO_LOST
                    settings.estimatedAudioLed && activeAudioFormat?.estimatedSourceClock == false ->
                        org.screencopy.receiver.media.VideoClockStatus.AUDIO_TIMING_UNAVAILABLE
                    !videoRecovering && players.first?.followingAudio() == true ->
                        org.screencopy.receiver.media.VideoClockStatus.FOLLOWING_AUDIO
                    settings.estimatedAudioLed -> org.screencopy.receiver.media.VideoClockStatus.WAITING_FOR_AUDIO
                    else -> org.screencopy.receiver.media.VideoClockStatus.FALLBACK
                })
            synchronized(this@ReceiverServer) {
                if (active.get() === this && video === players.first && audio === players.second &&
                    videoGeneration == epochs.first && audioEpoch == epochs.second && statisticsRequested() &&
                    statisticsDemand.get() == visibilityEpoch) {
                    val sampledAudio = players.second?.sampleAudioStatistics(time, visibilityEpoch)
                    val snapshot = statisticsSampler.sample(time, input.copy(audio = sampledAudio),
                        players.first, players.second)
                    statisticsPublication = StatisticsPublication(snapshot, players.first, players.second, visibilityEpoch)
                }
            }
        }
    }

    companion object {
        private val diagnosticAcceptanceSequence = AtomicLong()
        private val livePrearmWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
            { action -> Thread(action, "live-receiver-prearm").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
        // The test-only legacy registration hook must not compete with prearm cleanup.
        private val liveAdmissionWorker = java.util.concurrent.ThreadPoolExecutor(0, 1, 30,
            TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue<Runnable>(1),
            { action -> Thread(action, "live-receiver-admission").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
        const val PORT = 54321
        const val DISCOVERY_PORT = 27183
        const val DEFAULT_NAME = "RedrainCast"
        private const val MAX_ADVERTISEMENT_BYTES = 1024
        private const val MAX_ADVERTISEMENT_ADDRESSES = 16
        private val IPV4_DISCOVERY_GROUP = InetAddress.getByName("239.255.83.67")
        private val IPV6_DISCOVERY_GROUP = InetAddress.getByName("ff12::d343:5243")
        private val ERROR_CODES = setOf("VERSION", "BUSY", "UNSUPPORTED_CONFIG", "PROTOCOL",
            "CAPTURE_FAILED", "AUDIO_FAILED", "DECODER_FAILED", "TIMEOUT", "CONGESTION", "INTERNAL")
        internal fun forProtocolTests(name: String, onStatus: (String, String) -> Unit = { _, _ -> },
            onListener: (String) -> Unit = {}, validateRequest: (Request) -> Unit = {},
            onScreenEvent: (ReceiverScreenEvent) -> Unit = {}, port: Int = 0,
            onFailure: (FailureDiagnostic) -> Unit = {},
            onPresentationStart: (ReceiverOrientation) -> AutoCloseable = { AutoCloseable {} },
            videoFactory: ((VideoFormat, PlaybackClock, (String, String) -> Unit, Long) -> VideoPlayer)? = null,
            audioFactory: ((AudioFormat, PlaybackClock, (String, String) -> Unit) -> AudioPlayer)? = null,
            videoFactoryWithQueueLimit: ((VideoFormat, PlaybackClock, (String, String) -> Unit, Long, Long) -> VideoPlayer)? = null,
            audioFactoryWithQueueLimit: ((AudioFormat, PlaybackClock, (String, String) -> Unit, Long) -> AudioPlayer)? = null,
            clockFactory: () -> PlaybackClock = ::PlaybackClock,
            onVideoSize: (Int, Int) -> Unit = { _, _ -> },
            onVideoRotation: (Int, () -> Boolean) -> Unit = { _, _ -> },
            acquireSession: (() -> AutoCloseable?)? = null,
            instanceId: String = UUID.randomUUID().toString().replace("-", ""),
            supportsPlaybackStatistics: Boolean = false,
            receiveCapabilities: () -> org.screencopy.receiver.protocol.ReceiveCapabilities = {
                org.screencopy.receiver.protocol.ReceiveCapabilities()
            },
            nativeHdrSurfaceAvailable: () -> Boolean = { false },
            windowsAv1DecoderAvailable: () -> Boolean = { false },
            timeMilliseconds: () -> Long = { System.nanoTime() / 1_000_000 },
            controlWrite: (Socket, Message) -> Unit = { target, message -> Wire.write(target.outputStream, message) },
            v4ControlWriteForTests: (Socket, Message) -> Unit = { target, message -> WireV4.write(target.outputStream, message) },
            videoOutput: ResourceSlot<VideoPlayer> = ResourceSlot(),
            onDiscoveryDiagnostic: (String) -> Unit = {},
            diagnosticDiscovery: (InetAddress) -> DiagnosticDiscovery? = { null },
            diagnosticSessionAccess: org.screencopy.receiver.protocol.DiagnosticSessionAccess? = null,
            proxyRecorder: DiagnosticRecorder = RemoteDiagnostics.recorder,
            proxyLaneReceived: (Long) -> Unit = {},
            proxyBeforeRead: () -> Unit = {},
            proxyBeforeReady: () -> Unit = {},
            proxyBeforeFetch: () -> Unit = {},
            proxyAfterRetirement: () -> Unit = {},
            proxyBeforeRetirementFlush: () -> Unit = {},
            proxyAfterFatalError: () -> Unit = {},
            proxyRetirementNow: () -> Long = System::nanoTime,
            proxyBudgetFactory: () -> DiagnosticDeliveryBudget = ::DiagnosticDeliveryBudget,
            proxyAfterOrdinaryCleanupFence: () -> Unit = {},
            proxyTerminalWritten: ((Long) -> Unit)? = null,
            incidentSave: () -> ((String, JSONObject) -> Unit) = { { _, _ -> } },
            beforeMediaValidation: (Int) -> Unit = {},
            afterMediaAdmission: (Int) -> Unit = {},
            onAudioSubmittedForTests: (Long, Long, Long) -> Unit = { _, _, _ -> },
            videoClockImplementedForTests: Boolean = true,
            liveCastAccess: LiveReceiverCastAccess? = null,
            bindAddress: InetAddress? = null,
            discoveryEnabled: Boolean = true,
            discoveryMaintenanceForTests: () -> Unit = {},
            discoveryAdvertisedForTests: (String, List<ReceiverDisplayAddress>) -> Unit = { _, _ -> },
            controlObservedForTests: (Message, String) -> Unit = { _, _ -> },
            v4AudioReadyOwnerForTests: ((Message, AudioPlayer) -> Unit)? = null,
            beforeSessionAcceptClaimForTests: () -> Unit = {},
            controlQueuedForTests: ((Message) -> Unit)? = null,
            beforeTrackPollForTests: () -> Unit = {},
            beforeVideoConstructionForTests: (Long) -> Unit = {},
            videoConstructionRejectedForTests: (Long) -> Unit = {},
            protocolVersionForTests: Int = WireV4.VERSION,
            v4ControlTimeForTests: () -> Long = System::nanoTime,
            v4RetiredForTests: (Int, Int) -> Unit = { _, _ -> },
            livePrearmPreparedForTests: () -> Unit = {},
            livePrearmPreparingForTests: () -> Unit = {},
            controlObservation: ReceiverControlObservation? = null,
            controlRequestReadForTests: () -> Unit = {},
            configurationBoundaryForTests: (String, Long, Boolean) -> Unit = { _, _, _ -> },
            displayInterfacesForTests: (() -> List<ReceiverDisplayInterface>)? = null,
            listenerFactoryForTests: () -> ServerSocket = ::ServerSocket) =
            ReceiverServer(name, null, onStatus, onVideoSize, onListener, port, videoOutput, validateRequest, onScreenEvent,
                onFailure, onPresentationStart, videoFactory, audioFactory,
                videoFactoryWithQueueLimit, audioFactoryWithQueueLimit, clockFactory, onVideoRotation = onVideoRotation,
                acquireSession = acquireSession, instanceId = instanceId, supportsPlaybackStatistics = supportsPlaybackStatistics,
                receiveCapabilities = receiveCapabilities, nativeHdrSurfaceAvailable = nativeHdrSurfaceAvailable,
                windowsAv1DecoderAvailable = windowsAv1DecoderAvailable,
                timeMilliseconds = timeMilliseconds, controlWrite = controlWrite,
                v4ControlWrite = v4ControlWriteForTests,
                discoveryDiagnosticSubscriber = onDiscoveryDiagnostic, diagnosticDiscovery = diagnosticDiscovery,
                diagnosticSessionAccess = diagnosticSessionAccess, proxyRecorder = proxyRecorder,
                proxyLaneReceived = proxyLaneReceived, proxyBeforeRead = proxyBeforeRead, proxyBeforeReady = proxyBeforeReady,
                proxyBeforeFetch = proxyBeforeFetch, proxyAfterRetirement = proxyAfterRetirement,
                proxyBeforeRetirementFlush = proxyBeforeRetirementFlush,
                proxyAfterFatalError = proxyAfterFatalError,
                proxyRetirementNow = proxyRetirementNow,
                proxyBudgetFactory = proxyBudgetFactory,
                proxyAfterOrdinaryCleanupFence = proxyAfterOrdinaryCleanupFence,
                proxyTerminalWritten = proxyTerminalWritten, incidentSave = incidentSave,
                beforeMediaValidation = beforeMediaValidation, afterMediaAdmission = afterMediaAdmission,
                onAudioSubmitted = onAudioSubmittedForTests,
                videoClockImplemented = videoClockImplementedForTests,
                liveCastAccess = liveCastAccess, bindAddress = bindAddress,
                discoveryEnabled = discoveryEnabled,
                discoveryMaintenanceForTests = discoveryMaintenanceForTests,
                discoveryAdvertisedForTests = discoveryAdvertisedForTests,
                controlObservedForTests = controlObservedForTests,
                v4AudioReadyOwnerForTests = v4AudioReadyOwnerForTests,
                beforeSessionAcceptClaimForTests = beforeSessionAcceptClaimForTests,
                controlQueuedForTests = controlQueuedForTests,
                beforeTrackPollForTests = beforeTrackPollForTests,
                beforeVideoConstructionForTests = beforeVideoConstructionForTests,
                videoConstructionRejectedForTests = videoConstructionRejectedForTests,
                protocolVersion = protocolVersionForTests, v4ControlTime = v4ControlTimeForTests,
                v4RetiredForTests = v4RetiredForTests,
                livePrearmPreparedForTests = livePrearmPreparedForTests,
                livePrearmPreparingForTests = livePrearmPreparingForTests,
                controlObservation = controlObservation,
                controlRequestReadForTests = controlRequestReadForTests,
                configurationBoundaryForTests = configurationBoundaryForTests,
                displayInterfacesForTests = displayInterfacesForTests,
                listenerFactory = listenerFactoryForTests)

        private fun validateCapabilities(settings: Request) {
            val types = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { it.supportedTypes.toList() }
            if (settings.videoEnabled)
                protocolRequire(types.any { it.equals(Configuration.mime(settings.videoCodec), true) }, "No decoder for selected video codec", "UNSUPPORTED_CONFIG")
            if (settings.audioCodec == "opus") {
                try {
                    org.screencopy.receiver.media.OpusDecoder(2).use { }
                } catch (_: LinkageError) {
                    throw ProtocolException("UNSUPPORTED_CONFIG", "Bundled Opus decoder could not load for this device ABI")
                }
            }
        }
        private fun interfaces(): List<NetworkInterface> =
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }
    }
}
