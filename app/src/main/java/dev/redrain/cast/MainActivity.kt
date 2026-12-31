package dev.redrain.cast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceView
import android.view.SurfaceHolder
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.screencopy.sender.Discovery
import dev.screencopy.sender.PlaybackMute
import dev.screencopy.sender.ProjectionInventory
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.resolveManualScope
import dev.screencopy.sender.ReceiverSelection
import dev.screencopy.sender.Settings
import org.screencopy.receiver.lifecycle.ResourceSlot
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.PixelDimensions
import org.screencopy.receiver.media.PlaybackDisplayMeasurements
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.ReceiverOrientation
import org.screencopy.receiver.ui.ReceiverScreenEvent
import org.screencopy.receiver.ui.SessionOrientation
import org.screencopy.receiver.ui.VideoPresentation
import org.screencopy.receiver.ui.LatestVideoRotation
import org.screencopy.receiver.ui.PlaybackStatisticsSurface
import org.screencopy.receiver.ui.PlaybackStatisticsDetails
import org.screencopy.receiver.ui.StatisticsWindowProtection
import org.screencopy.receiver.ui.InlineStatisticsHost
import java.util.concurrent.CountDownLatch
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : Activity(), SurfaceHolder.Callback, TextureView.SurfaceTextureListener {
    private var pendingIncidentExport: String? = null
    private class RetainedState(val updateCheck: LaunchUpdateCheck) {
        val exports = IncidentExportState()
    }

    private class IncidentExportError(val message: String)

    private class IncidentExportState {
        private class Outcome(val error: String?)
        private val main = Handler(Looper.getMainLooper())
        private var listener: ((IncidentExportError?, IncidentExportError?) -> Unit)? = null
        private var pending: Outcome? = null
        private var displayedError: IncidentExportError? = null
        private var closed = false
        private var active = false
        private var overlapRejected = false

        fun attach(listener: (IncidentExportError?, IncidentExportError?) -> Unit) {
            this.listener = listener
            displayedError?.let { listener(it, null) }
            pending?.let { pending = null; deliver(it.error) }
        }

        fun detach() { listener = null }
        fun clearError() { displayedError = null }
        fun close() { closed = true; detach(); pending = null; clearError() }

        private fun deliver(error: String?) {
            val current = listener
            if (current == null) pending = Outcome(error)
            else {
                val previous = displayedError
                displayedError = error?.let(::IncidentExportError)
                current(displayedError, if (error == null) previous else null)
            }
        }

        private fun complete(error: String?) {
            main.post {
                if (error != null) android.util.Log.e("RedrainCast", "Telemetry export failed: $error")
                if (!closed) {
                    active = false
                    if (!overlapRejected) deliver(error)
                }
            }
        }

        fun start(context: android.content.Context, report: String, uri: android.net.Uri) {
            if (active) {
                overlapRejected = true
                val error = "Telemetry export already in progress; this destination was not written. Wait for it to finish and try again."
                android.util.Log.e("RedrainCast", "Telemetry export failed: $error")
                deliver(error)
                return
            }
            active = true
            overlapRejected = false
            val app = context.applicationContext
            incidentStoreFactory(app).read(report) { result ->
                when (result) {
                    dev.redrain.cast.diagnostics.IncidentStore.ReadResult.Missing ->
                        complete("Session telemetry report is no longer retained; reopen Reports and try again.")
                    is dev.redrain.cast.diagnostics.IncidentStore.ReadResult.Failure ->
                        complete("Could not read session telemetry report; the destination was not written. Reopen Reports and try again.")
                    is dev.redrain.cast.diagnostics.IncidentStore.ReadResult.Success -> try {
                        incidentExports.execute {
                            try {
                                val exported = dev.redrain.cast.diagnostics.IncidentSummary.export(result.content)
                                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                                    it.write(exported.toByteArray(Charsets.UTF_8))
                                }
                                complete(null)
                            } catch (_: Exception) {
                                complete("Could not export session telemetry report; the destination may contain an incomplete file.")
                            }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        complete("Telemetry export unavailable; reopen the report and try again.")
                    }
                }
            }
        }
    }
    private class ListenerRun(val surface: Surface, val hdrSurface: Surface) {
        val output = ResourceSlot<VideoPlayer>()
        @Volatile var server: ReceiverServer? = null
        @Volatile var port: Int? = null
    }
    internal val currentListeningPort: Int? get() = listenerRun?.port
    internal val resourcesRetired: Boolean get() = worker.isTerminated

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var root: FrameLayout
    private lateinit var home: HomeView
    private lateinit var videoBox: FrameLayout
    private lateinit var texture: TextureView
    private lateinit var sdrBox: FrameLayout
    private lateinit var hdrView: SurfaceView
    private lateinit var videoFitUpdates: org.screencopy.receiver.ui.VideoFitUpdates
    private var presentationMode = VideoPresentation.Mode.SDR_TEXTURE
    private val videoRotationUpdates = LatestVideoRotation { action -> main.post { action() } }
    private val nativeHdrDisplay = AtomicReference<Boolean?>(null)
    private val receiveCapabilities = AtomicReference(org.screencopy.receiver.protocol.ReceiveCapabilities())
    private lateinit var playbackStatistics: PlaybackStatisticsSurface
    private lateinit var inlineStatisticsHost: InlineStatisticsHost
    private lateinit var audioOnlyPanel: LinearLayout
    private val statisticsWindowProtection by lazy { StatisticsWindowProtection.forWindow(window) }
    private var reportedStatisticsProtection = false
    private var statisticsDetails: PlaybackStatisticsDetails? = null
    private var statisticsDialog: AlertDialog? = null
    private var displayOutput: PixelDimensions? = null
    private var displayRefreshHz: Float? = null
    private var displayId: Int? = null
    private var displayModeId: Int? = null
    private var attachedDisplay: () -> android.view.Display? = {
        window.decorView.takeIf { it.isAttachedToWindow }?.display
    }
    private var observingDisplay = false
    private val displayChanges = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = updateDisplayOutput()
        override fun onDisplayRemoved(displayId: Int) = updateDisplayOutput()
        override fun onDisplayChanged(displayId: Int) = updateDisplayOutput()
    }
    private val statisticsRefresh = object : Runnable {
        override fun run() {
            val server = listenerRun?.server
            val visible = foreground && server?.playbackStatisticsRequested == true
            server?.showPlaybackStatistics(visible)
            if (visible && server != null) {
                val measurements = refreshDisplayMeasurements()
                inlineStatisticsHost.start(videoBox.width, videoBox.height, measurements,
                    { server.playbackStatisticsRequested }) { server.playbackStatistics }
                statisticsDetails?.start({ server.playbackStatistics }, videoBox.width, videoBox.height, measurements,
                    selected = { server.playbackStatisticsRequested })
            } else inlineStatisticsHost.stop()
            videoBox.isLongClickable = visible
            if (visible || foreground && server?.playbackStatisticsPending == true) main.postDelayed(this, 1000)
        }
    }
    private lateinit var settings: Settings
    private var discovery: Discovery? = null
    private var discoveryAttempted = false
    private var receivers = emptyList<Discovery.ReceiverGroup>()
    private val self = SelfReceivers(CastState.instanceId)
    @Volatile private var listenerRun: ListenerRun? = null
    private val retiringRuns = mutableSetOf<ListenerRun>()
    @Volatile private var foreground = false
    private var decoderSurface: Surface? = null
    private var hdrDecoderSurface: Surface? = null
    private var decoderTexture: SurfaceTexture? = null
    private var hdrHolder: SurfaceHolder? = null
    private val retiredTextures = mutableSetOf<SurfaceTexture>()
    private val retiredHolders = mutableSetOf<SurfaceHolder>()
    private var listenerFault = false
    private var readiness = "STARTING"
    private var detail = ""
    private var endpoints = emptyList<String>()
    private var problem: String? = null
    private var exportProblem: IncidentExportError? = null
    private var playing = false
    private var aspect = 16.0 / 9
    private var rotation = 0
    private var hasPresentation = false
    private var pendingRequestId: Long? = null
    private var networkPermissionRequested = false
    private var networkPermissionDenied = false
    private var muteRecoveryPending = true
    private lateinit var sessionOrientation: SessionOrientation
    private var dialog: AlertDialog? = null
    private var settingsDialog: AlertDialog? = null
    private lateinit var updateCheck: LaunchUpdateCheck
    private lateinit var retainedState: RetainedState
    private var updateDialog: AlertDialog? = null
    private var resumed = false
    private var windowFocused = false
    private val refresh = object : Runnable {
        override fun run() {
            updateDisplayOutput(onlyIfChanged = true)
            reconcile()
            showUpdateIfIdle()
            main.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingIncidentExport = savedInstanceState?.getString("pendingIncidentExport")?.takeIf {
            it.matches(Regex("incident-[0-9a-f]{32}\\.json"))
        }
        sessionOrientation = SessionOrientation.forActivity(this)
        networkPermissionRequested = savedInstanceState?.getBoolean("networkPermissionRequested") ?: false
        networkPermissionDenied = savedInstanceState?.getBoolean("networkPermissionDenied") ?: false
        if (CastState.roles.role() != RoleOwner.Role.SEND) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            statisticsWindowProtection.secureForReceiving()
        }
        savedInstanceState?.takeIf { it.containsKey("previousOrientation") }?.let {
            requestedOrientation = it.getInt("previousOrientation")
        }
        settings = SharingSettings.load(this, ::showError)
        val pending = CastState.requests.snapshot()
        if (savedInstanceState?.getLong("pendingRequest", -1) == pending?.id && pending?.adopted == false) {
            pendingRequestId = pending.id
            if (!pending.consentStarted) cancelPending(getString(R.string.flow_send_cancelled))
        }
        root = if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.frameLayout(this, "root") else FrameLayout(this)
        videoBox = (if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.frameLayout(this, "videoBox") else FrameLayout(this))
            .apply { setBackgroundColor(Color.BLACK) }
        hdrView = SurfaceView(this).apply { setSecure(true); holder.addCallback(this@MainActivity) }
        videoBox.addView(hdrView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        sdrBox = (if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.frameLayout(this, "sdrBox") else FrameLayout(this))
            .apply { setBackgroundColor(Color.BLACK) }
        texture = (if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.textureView(this) else TextureView(this))
            .apply { surfaceTextureListener = this@MainActivity }
        sdrBox.addView(texture, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        videoBox.addView(sdrBox, FrameLayout.LayoutParams(-1, -1))
        videoFitUpdates = org.screencopy.receiver.ui.VideoFitUpdates(texture, ::applyVideoFit)
        videoBox.setOnLongClickListener {
            if (playing && listenerRun?.server?.playbackStatisticsRequested == true) {
                showPlaybackDiagnostics()
                true
            } else false
        }
        videoBox.isLongClickable = false
        videoBox.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.layout("receiver.box.layout", texture, sdrBox, aspect, rotation)
            fitVideo()
        }
        if (BuildConfig.DEBUG) texture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            dev.redrain.cast.capture.GeometryTrace.layout("receiver.texture.layout", texture, sdrBox, aspect, rotation)
        }
        root.addView(videoBox, FrameLayout.LayoutParams(-1, -1))
        home = HomeView(this, ::showSettings, ::manualConnect, ::prepareSend, ::stopSending, ::showHelp) {
            problem = null
            exportProblem = null
            if (::retainedState.isInitialized) retainedState.exports.clearError()
            CastState.failure = null
            render()
        }
        home.onLocalNetworkPermission = ::requestLocalNetworkPermission
        root.addView(home, FrameLayout.LayoutParams(-1, -1))
        playbackStatistics = PlaybackStatisticsSurface(this)
        playbackStatistics.bindWindow(statisticsWindowProtection)
        val statisticsAnchor = FrameLayout(this)
        statisticsAnchor.addView(playbackStatistics, FrameLayout.LayoutParams(-1, -1))
        root.addView(statisticsAnchor, FrameLayout.LayoutParams(-1, -1, Gravity.TOP or Gravity.START))
        val panelPadding = (12 * resources.displayMetrics.density + 0.5f).toInt()
        audioOnlyPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(panelPadding, panelPadding / 2, panelPadding, panelPadding / 2)
            setBackgroundColor(0xE6202833.toInt())
            tag = "audioOnlyControls"
            visibility = View.GONE
            val label = TextView(this@MainActivity).apply {
                text = getString(R.string.rc_audio_receiving)
                setTextColor(Color.WHITE)
                textSize = 16f
                contentDescription = getString(R.string.rc_audio_receiving)
            }
            addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.rc_audio_stop)
                isAllCaps = false
                contentDescription = getString(R.string.rc_audio_stop)
                setOnClickListener { listenerRun?.server?.disconnect("receiver_user_stop") }
            })
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.rc_audio_stats)
                isAllCaps = false
                contentDescription = getString(R.string.rc_audio_stats)
                setOnClickListener { showPlaybackDiagnostics() }
            })
        }
        root.addView(audioOnlyPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        inlineStatisticsHost = InlineStatisticsHost(this, statisticsAnchor, playbackStatistics, statisticsWindowProtection)
        setContentView(root)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        render()
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? RetainedState
        val installedVersion = if (BuildConfig.DEBUG) BuildConfig.VERSION_NAME.substringBefore("-debug")
            else BuildConfig.VERSION_NAME
        retainedState = retained ?: RetainedState(updateFactory(installedVersion))
        updateCheck = retainedState.updateCheck
        updateCheck.attach(::showUpdateIfIdle)
        updateCheck.start()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun refreshDisplayMeasurements(): PlaybackDisplayMeasurements {
        updateDisplayOutput(onlyIfChanged = true)
        return PlaybackDisplayMeasurements(displayOutput = displayOutput, displayRefreshHz = displayRefreshHz)
    }

    private fun updateDisplayOutput(onlyIfChanged: Boolean = false) {
        if (!observingDisplay) {
            displayOutput = null
            displayRefreshHz = null
            displayId = null
            displayModeId = null
            return
        }
        val attached = attachedDisplay()?.takeIf { it.isValid }
        val mode = attached?.mode
        val dimensions = mode?.takeIf { it.physicalWidth > 0 && it.physicalHeight > 0 }
            ?.let { PixelDimensions(it.physicalWidth, it.physicalHeight) }
        val rate = mode?.refreshRate?.takeIf { it.isFinite() && it > 0f }
        val id = attached?.displayId
        if (onlyIfChanged && displayId == id && displayModeId == mode?.modeId &&
            displayOutput == dimensions && displayRefreshHz == rate) return
        displayId = id
        displayModeId = mode?.modeId
        displayOutput = dimensions
        displayRefreshHz = rate
        val nativeHdr = if (attached?.isValid == true) {
            @Suppress("DEPRECATION")
            val effective = attached.hdrCapabilities?.supportedHdrTypes
            val modeTypes = if (android.os.Build.VERSION.SDK_INT >= 34) attached.mode.supportedHdrTypes else effective
            if (effective == null || modeTypes == null) null
            else android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 in effective &&
                android.view.Display.HdrCapabilities.HDR_TYPE_HDR10 in modeTypes
        } else null
        nativeHdrDisplay.set(nativeHdr)
        receiveCapabilities.updateAndGet { it.copy(nativeHdrAvailable = nativeHdr) }
        val run = listenerRun
        if (run != null) worker.execute { if (current(run)) run.server?.displayCapabilitiesChanged() }
    }

    private fun showError(error: Exception) = showError(error, null)

    private fun showError(error: Exception, exportError: IncidentExportError?) {
        android.util.Log.e("RedrainCast", "Operation failed", error)
        problem = error.message ?: error.javaClass.simpleName
        exportProblem = exportError
        if (exportError == null && ::retainedState.isInitialized) retainedState.exports.clearError()
        updateDialog?.dismiss()
        updateDialog = null
        if (::home.isInitialized) render()
    }

    private fun render() {
        if (!::home.isInitialized || isDestroyed) return
        val request = CastState.requests.snapshot()
        val role = CastState.roles.role()
        home.render(HomeView.State(
            readiness = if (role == RoleOwner.Role.SEND) "PAUSED" else readiness,
            detail = if (role == RoleOwner.Role.SEND) getString(R.string.flow_receive_paused) else detail,
            endpoints = if (role == RoleOwner.Role.SEND) emptyList() else endpoints,
            sending = role == RoleOwner.Role.SEND,
            receiving = role == RoleOwner.Role.RECEIVE,
            outgoing = request?.target, connectedTarget = request?.connectedTarget,
            connectionCandidates = request?.connectionCandidates.orEmpty(), status = CastState.message +
                dev.redrain.cast.diagnostics.LiveSummaryRuntime.display.let { if (it.isEmpty()) "" else "\n$it" },
            error = problem ?: CastState.failure, settingsSummary = SharingSettings.summary(settings),
            localNetworkPermissionRequired = !LocalNetworkPermission.granted(this)))
        home.setReceivers(self.visible(receivers))
    }

    private fun reconcile() {
        if (!foreground || isDestroyed) return
        dev.redrain.cast.diagnostics.DiagnosticAccess.initialize(this)
        dev.redrain.cast.diagnostics.LiveSummaryRuntime.permissionChanged(this)
        if (CastState.roles.role() != RoleOwner.Role.SEND) statisticsWindowProtection.secureForReceiving()
        if (!LocalNetworkPermission.granted(this)) {
            if (listenerRun != null) retireListener()
            closeDiscovery()
            readiness = "PERMISSION REQUIRED"
            detail = getString(R.string.flow_network_permission_detail)
            endpoints = emptyList()
            render()
            if (!networkPermissionRequested) requestLocalNetworkPermission()
            return
        }
        if (CastState.roles.role() != RoleOwner.Role.SEND && decoderSurface?.isValid == true &&
            hdrDecoderSurface?.isValid == true &&
            listenerRun == null && !listenerFault) startListener()
        if (discovery == null && !discoveryAttempted) startDiscovery()
        render()
    }

    private fun requestLocalNetworkPermission() {
        if (!foreground || isDestroyed) return
        if (LocalNetworkPermission.granted(this)) { reconcile(); return }
        if (networkPermissionDenied && !shouldShowRequestPermissionRationale(LocalNetworkPermission.NAME)) {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")))
            return
        }
        networkPermissionRequested = true
        requestPermissions(arrayOf(LocalNetworkPermission.NAME), LocalNetworkPermission.REQUEST)
    }

    private fun closeDiscovery() {
        try { discovery?.close() } catch (error: Exception) { showError(error) }
        discovery = null
        receivers = emptyList()
    }

    private fun startDiscovery() {
        discoveryAttempted = true
        try {
            discovery = Discovery(this, { found -> main.post {
                if (foreground && !isDestroyed) { receivers = found; render() }
            } }, { message -> main.post {
                if (foreground && !isDestroyed) showError(IllegalStateException(message))
            } })
        } catch (error: Exception) {
            showError(IllegalStateException(getString(R.string.flow_discovery_failed, error.message), error))
        }
    }

    private fun startListener() {
        statisticsWindowProtection.secureForReceiving()
        val surface = decoderSurface ?: return
        val hdrSurface = hdrDecoderSurface ?: return
        val run = ListenerRun(surface, hdrSurface)
        listenerRun = run
        readiness = "STARTING"
        detail = getString(R.string.flow_starting)
        endpoints = emptyList()
        val displayNetworkInfo = ReceiverDisplayNetworkInfo(getSystemService(ConnectivityManager::class.java))
        worker.execute {
            if (!current(run)) return@execute
            try {
                val decoderCapabilities = org.screencopy.receiver.media.HdrDecoderCapabilities.capabilities(null)
                receiveCapabilities.updateAndGet { decoderCapabilities.copy(nativeHdrAvailable = nativeHdrDisplay.get()) }
                run.server = ReceiverServer("RedrainCast ${android.os.Build.MODEL}".take(80), run.surface,
                    onStatus = { state, message -> main.post {
                        if (current(run)) {
                            if (state.contains("failed", true) || state.contains("error", true) ||
                                state.contains("timed out", true) || state.contains("stalled", true) ||
                                state.equals("Discovery unavailable", ignoreCase = true))
                                showError(IllegalStateException("$state: $message"))
                        }
                    } },
                    onVideoSize = { width, height -> main.post {
                        if (current(run)) {
                            if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.event(run,
                                "receiver.size.apply", width, height, related = texture)
                            aspect = width.toDouble() / height
                            fitVideo()
                        }
                    } },
                    onListener = {}, videoOutput = run.output,
                    displayNetworks = displayNetworkInfo::snapshot,
                    onScreenEvent = { event -> main.post { if (current(run)) screenEvent(event) } },
                    onPresentationStart = { mode -> beginPresentation(mode, run) },
                    onAudioSubmitted = { connectionId, session, audioEpoch -> main.post {
                        if (current(run) &&
                            run.server?.audioSubmissionCurrent(connectionId, session, audioEpoch) == true) {
                            audioOnlyPanel.visibility = View.VISIBLE
                            showPlayer()
                        }
                    } },
                    onVideoRotation = { degrees, owns ->
                        if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.event(run, "receiver.rotation.arrive", degrees)
                        videoRotationUpdates.offerSession({ current(run) && owns() }) {
                            if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.event(run,
                                "receiver.rotation.apply", degrees, related = texture)
                            rotation = degrees
                            hasPresentation = true
                            fitVideo()
                        }
                    },
                    acquireSession = {
                        if (!current(run)) null else CastState.roles.tryAcquire(RoleOwner.Role.RECEIVE)?.let { lease ->
                            val geometryOwner = videoRotationUpdates.beginSession({ current(run) }) {
                                rotation = 0
                                fitVideo()
                            }
                            AutoCloseable {
                                CastState.roles.release(lease)
                                videoRotationUpdates.endSession(geometryOwner)
                                main.post { if (current(run) && !videoRotationUpdates.hasSession()) { hidePlayer(); render() } }
                            }
                        }
                    },
                    instanceId = CastState.instanceId,
                    onFramePresented = { owns -> main.post {
                        if (current(run) && owns()) {
                            hasPresentation = true
                            audioOnlyPanel.visibility = View.GONE
                            fitVideo()
                            showPlayer()
                        }
                    } }, supportsPlaybackStatistics = true, receiveCapabilities = { receiveCapabilities.get() },
                    videoSurface = { format -> presentationSurface(format, run) },
                    nativeHdrSurfaceAvailable = { current(run) && run.hdrSurface.isValid },
                    liveCastAccess = dev.redrain.cast.diagnostics.LiveSummaryRuntime.receiver(this, run) { current(run) })
                checkNotNull(run.server).start()
                dev.redrain.cast.diagnostics.LiveSummaryRuntime.receiverStarted(run)
                run.port = checkNotNull(run.server).listeningPort
                self.remember(checkNotNull(run.server).addresses(), checkNotNull(run.server).listeningPort)
            } catch (error: Exception) {
                main.post {
                    if (listenerRun === run) {
                        listenerFault = true
                        readiness = "UNAVAILABLE"
                        detail = getString(R.string.flow_listener_failed)
                        showError(error)
                        retireListener()
                    }
                }
            }
        }
    }

    private fun current(run: ListenerRun) =
        foreground && listenerRun === run && !run.output.isClosed

    private fun screenEvent(event: ReceiverScreenEvent) {
        when (event) {
            is ReceiverScreenEvent.Listener -> {
                endpoints = event.addresses
                val run = listenerRun
                run?.server?.let { self.remember(it.addresses(), it.listeningPort) }
                if (run?.server?.busyForUpdate != true) updateReceiveReadiness()
            }
            ReceiverScreenEvent.Connecting -> {
                audioOnlyPanel.visibility = View.GONE
                updateDialog?.dismiss()
                updateDialog = null
                problem = null
                exportProblem = null
                retainedState.exports.clearError()
                CastState.failure = null
                readiness = "CONNECTING"
                detail = getString(R.string.flow_connecting)
                dialog?.dismiss(); dialog = null
                settingsDialog?.dismiss(); settingsDialog = null
                closePlaybackDiagnostics()
                main.removeCallbacks(statisticsRefresh)
                main.post(statisticsRefresh)
            }
            ReceiverScreenEvent.CleanupFinished -> {
                // Availability can be queued before another sender acquires this listener.
                if (listenerRun?.server?.busyForUpdate == true) return
                audioOnlyPanel.visibility = View.GONE
                hidePlayer()
                updateReceiveReadiness()
            }
            ReceiverScreenEvent.AdmissionBlocked -> {
                if (listenerRun?.server?.nativeAdmissionBlocked == true) updateReceiveReadiness()
            }
            is ReceiverScreenEvent.Problem -> {
                showError(IllegalStateException(getString(R.string.flow_receive_problem, event.code)))
                hidePlayer()
            }
            ReceiverScreenEvent.ListenerStopped -> {
                listenerFault = true
                readiness = "UNAVAILABLE"
                detail = getString(R.string.flow_listener_failed)
                retireListener()
            }
            else -> Unit
        }
        render()
    }

    private fun updateReceiveReadiness() {
        val blocked = listenerRun?.server?.nativeAdmissionBlocked == true
        readiness = if (blocked) "BUSY" else if (endpoints.isEmpty()) "NO NETWORK" else "READY"
        detail = getString(if (blocked) R.string.flow_receive_cleanup_busy
            else if (endpoints.isEmpty()) R.string.flow_no_network else R.string.flow_ready)
    }

    private fun retireListener(after: (Boolean) -> Unit = {}) {
        videoRotationUpdates.clear()
        val run = listenerRun
        listenerRun = null
        run?.let { dev.redrain.cast.diagnostics.LiveSummaryRuntime.receiverStopped(it) }
        if (run != null) retiringRuns.add(run)
        endpoints = emptyList()
        if (!listenerFault) {
            readiness = "STARTING"
            detail = getString(R.string.flow_surface_waiting)
        }
        hidePlayer()
        render()
        worker.execute {
            var failure: Exception? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (error: Exception) {
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
            }
            cleanup { run?.server?.close() }
            cleanup { run?.output?.close() }
            main.post {
                if (run != null) retiringRuns.remove(run)
                if (!isDestroyed) {
                    failure?.let {
                        listenerFault = true
                        readiness = "UNAVAILABLE"
                        detail = getString(R.string.flow_listener_failed)
                        showError(it)
                    }
                    after(failure == null)
                }
            }
        }
    }

    private fun prepareSend(target: ReceiverTarget) {
        val selection = target.selection
        if (selection == null) {
            if (!LocalNetworkPermission.granted(this)) {
                requestLocalNetworkPermission()
                return
            }
            try {
                check(!self.contains(target)) { getString(R.string.flow_self_target) }
                val scoped = target.resolveManualScope(checkNotNull(getSystemService(android.net.ConnectivityManager::class.java)))
                reserveSend(scoped, listOf(scoped))
            } catch (error: Exception) { showError(error) }
            return
        }
        if (updateDialog?.isShowing == true) return
        if (!LocalNetworkPermission.granted(this)) {
            requestLocalNetworkPermission()
            return
        }
        try {
            check(foreground && CastState.roles.role() == null) { getString(R.string.flow_busy) }
            val group = self.visible(receivers).firstOrNull {
                it.instanceId.equals(selection.instanceId, ignoreCase = true)
            } ?: throw IllegalStateException("Receiver discovery expired; choose the receiver again.")
            check(group.state == "available") { getString(R.string.flow_busy) }
            when (selection) {
                is ReceiverSelection.Auto -> {
                    val endpoints = group.orderedEndpoints()
                    check(endpoints.isNotEmpty()) { "Receiver has no available endpoints." }
                    check(endpoints.size <= SendRequests.MAX_CONNECTION_CANDIDATES) {
                        "Receiver has too many connection endpoints."
                    }
                    val candidates = endpoints.map(group::target)
                    reserveSend(group.autoTarget().copy(network = candidates.first().network),
                        candidates)
                }
                is ReceiverSelection.Explicit -> {
                    val endpoint = group.endpoints.firstOrNull {
                        it == selection.endpoint && it.port == selection.endpoint.port
                    } ?: throw IllegalStateException("Selected receiver endpoint changed; choose it again.")
                    val exact = group.target(endpoint)
                    reserveSend(exact, listOf(exact))
                }
            }
        } catch (error: Exception) { showError(error) }
    }

    private fun reserveSend(
        target: ReceiverTarget,
        candidates: List<ReceiverTarget>
    ) {
        if (updateDialog?.isShowing == true) return
        if (!LocalNetworkPermission.granted(this)) {
            requestLocalNetworkPermission()
            return
        }
        try {
            check(foreground && CastState.roles.role() == null) { getString(R.string.flow_busy) }
            if (target.selection == null) check(!self.contains(target)) { getString(R.string.flow_self_target) }
            val resolved = ProjectionInventory.validate(this, settings, true)
            val request = CastState.requests.reserve(resolved.saved().toString(), target, candidates)
            pendingRequestId = request.id
            CastState.message = getString(R.string.flow_waiting_consent)
            CastState.failure = null
            problem = null
            exportProblem = null
            retainedState.exports.clearError()
            render()
            retireListener { success ->
                if (pendingRequestId != request.id) return@retireListener
                if (!success || !foreground) cancelPending(getString(R.string.flow_send_cancelled))
                else try {
                    clearSecureWindowForSending()
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        CastState.requests.beginConsent(request.id)
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 12)
                    } else requestAudioOrProjection()
                } catch (error: Exception) { cancelPending(error.message.orEmpty()); showError(error) }
            }
        } catch (error: Exception) { showError(error) }
    }

    private fun pendingRequest(): SendRequests.Request? {
        val request = CastState.requests.snapshot()
        return request?.takeIf { it.id == pendingRequestId && !it.adopted }
    }

    private fun requestAudioOrProjection() {
        val request = pendingRequest() ?: return
        val selected = Settings.from(dev.screencopy.sender.Wire.parseJson(request.settings.toByteArray()))
        if (selected.audio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            CastState.requests.beginConsent(request.id)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 10)
        } else requestProjection()
    }

    private fun requestProjection() {
        val request = pendingRequest() ?: return
        val manager = getSystemService(MediaProjectionManager::class.java)
        val consent = if (android.os.Build.VERSION.SDK_INT >= 34)
            manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent()
        CastState.requests.beginConsent(request.id)
        @Suppress("DEPRECATION")
        startActivityForResult(consent, 11)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == LocalNetworkPermission.REQUEST) {
            networkPermissionDenied = !LocalNetworkPermission.granted(this)
            if (networkPermissionDenied) showError(IllegalStateException(getString(R.string.flow_network_permission_denied)))
            else {
                problem = null
                exportProblem = null
                retainedState.exports.clearError()
                listenerFault = false
                discoveryAttempted = false
                readiness = "STARTING"
                detail = getString(R.string.flow_starting)
            }
            reconcile()
            return
        }
        if (pendingRequest() == null) return
        try {
            when (code) {
                12 -> {
                    if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED)
                        showError(IllegalStateException(getString(R.string.flow_notifications_denied)))
                    requestAudioOrProjection()
                }
                10 -> if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestProjection()
                    else cancelPending(getString(R.string.flow_audio_denied))
            }
        } catch (error: Exception) { cancelPending(error.message.orEmpty()); showError(error) }
    }

    @Deprecated("Android Activity consent callback")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == 12) {
            val report = pendingIncidentExport
            pendingIncidentExport = null
            if (result != RESULT_OK) return
            val uri = data?.data
            if (report == null || uri == null) {
                showError(IOException("Telemetry export unavailable; reopen the retained report and try again."))
                return
            }
            retainedState.exports.start(applicationContext, report, uri)
            return
        }
        if (code != 11) return
        val request = pendingRequest() ?: return
        if (result != RESULT_OK || data == null) {
            cancelPending(getString(R.string.flow_capture_denied))
            return
        }
        try {
            startForegroundService(Intent(this, CastService::class.java).setAction("start")
                .putExtra("request", request.id).putExtra("projection", data))
            pendingRequestId = null
        } catch (error: Exception) { cancelPending(error.message.orEmpty()); showError(error) }
    }

    private fun cancelPending(reason: String) {
        val id = pendingRequestId ?: return
        val cancelled = CastState.requests.cancel(id)
        if (cancelled) dev.redrain.cast.diagnostics.LiveSummaryRuntime.finishRequest(id)
        pendingRequestId = null
        if (cancelled) CastState.message = reason
        if (foreground) reconcile()
    }

    private fun stopSending() {
        val request = CastState.requests.snapshot() ?: return
        if (!request.adopted) {
            if (CastState.requests.cancel(request.id))
                dev.redrain.cast.diagnostics.LiveSummaryRuntime.finishRequest(request.id)
            pendingRequestId = null
            CastState.message = getString(R.string.flow_send_cancelled)
            reconcile()
        }
        else try {
            startService(Intent(this, CastService::class.java).setAction("stop").putExtra("request", request.id))
        } catch (error: Exception) { showError(error) }
    }

    private fun manualConnect() {
        if (CastState.roles.role() != null) return
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0)
        }
        val host = EditText(this).apply {
            setHint(R.string.flow_host); isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val port = EditText(this).apply {
            setHint(R.string.flow_port); isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val error = TextView(this).apply { visibility = View.GONE }
        error.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        content.addView(error); content.addView(host); content.addView(port)
        content.addView(TextView(this).apply { setText(R.string.flow_manual_scope_help) })
        val prompt = AlertDialog.Builder(this).setTitle(R.string.flow_manual_title)
            .setView(android.widget.ScrollView(this).apply { addView(content) })
            .setPositiveButton(R.string.flow_send, null).setNegativeButton(android.R.string.cancel, null)
            .create()
        prompt.setOnShowListener {
            prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    if (!LocalNetworkPermission.granted(this)) {
                        requestLocalNetworkPermission()
                        return@setOnClickListener
                    }
                    val target = ReceiverTarget(host.text.toString().trim(), port.text.toString().toInt())
                    check(!self.contains(target)) { getString(R.string.flow_self_target) }
                    check(CastState.roles.role() == null) { getString(R.string.flow_busy) }
                    val scoped = target.resolveManualScope(checkNotNull(getSystemService(android.net.ConnectivityManager::class.java)))
                    prompt.dismiss()
                    prepareSend(scoped)
                } catch (failure: Exception) {
                    android.util.Log.w("RedrainCast", "Invalid manual endpoint", failure)
                    error.text = failure.message
                    error.visibility = View.VISIBLE
                }
            }
        }
        dialog = prompt
        prompt.show()
    }

    private fun showSettings() {
        if (CastState.roles.role() != null) return
        try {
            settingsDialog = SharingSettings.show(this, settings, { saved -> settings = saved; render() }, ::showNotices,
                ::showPlaybackDiagnostics, ::exportIncident)
        } catch (error: Exception) { showError(error) }
    }

    @Suppress("DEPRECATION")
    private fun exportIncident(report: String) {
        try {
            require(report.matches(Regex("incident-[0-9a-f]{32}\\.json")))
            pendingIncidentExport = report
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "cast-session-telemetry.json")
            }, 12)
        } catch (_: Exception) {
            pendingIncidentExport = null
            showError(IOException("No document provider is available for telemetry export."))
        }
    }

    private fun showPlaybackDiagnostics() {
        if (statisticsDialog?.isShowing == true) return
        val content = PlaybackStatisticsDetails(this)
        val prompt = AlertDialog.Builder(this).setTitle(R.string.rc_playback_diagnostics).setView(content)
            .setPositiveButton(android.R.string.ok, null).create()
        statisticsDialog = prompt
        statisticsDetails = content
        prompt.setOnDismissListener {
            content.stop()
            content.show(null, 0, 0)
            if (statisticsDialog === prompt) { statisticsDialog = null; statisticsDetails = null }
        }
        if (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt.window?.let { content.bindWindow(StatisticsWindowProtection.forWindow(it)) }
        prompt.show()
        prompt.window?.setLayout(-1, -1)
        content.post {
            if (statisticsDialog === prompt && resumed)
                listenerRun?.server?.takeIf { it.playbackStatisticsRequested }?.let { server ->
                    content.start({ server.playbackStatistics }, videoBox.width, videoBox.height,
                        refreshDisplayMeasurements(),
                        selected = { server.playbackStatisticsRequested })
                }
        }
    }

    private fun closePlaybackDiagnostics() {
        statisticsDialog?.dismiss()
        statisticsDialog = null
        statisticsDetails = null
    }

    private fun showHelp() {
        dialog = AlertDialog.Builder(this).setTitle(R.string.flow_help_title).setMessage(R.string.flow_help)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun showNotices() {
        try {
            val text = buildString {
                append(assets.open("NOTICE.txt").bufferedReader().use { it.readText() })
                assets.list("licenses").orEmpty().sorted().forEach { name ->
                    append("\n\n--- $name ---\n")
                    append(assets.open("licenses/$name").bufferedReader().use { it.readText() })
                }
            }
            dialog = AlertDialog.Builder(this).setTitle(R.string.flow_notices).setMessage(text)
                .setPositiveButton(android.R.string.ok, null).show()
        } catch (error: Exception) { showError(error) }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (holder in retiredHolders || !holder.surface.isValid) {
            android.util.Log.i("ScreenCopyReceiver", "event=RETIRED_SURFACE_CALLBACK kind=HDR_CREATED")
            return
        }
        if (hdrHolder === holder && hdrDecoderSurface === holder.surface) return
        if (hdrDecoderSurface != null) {
            hdrHolder?.takeIf { it !== holder }?.let(retiredHolders::add)
            closeDecoderOutputs()
            retireListener()
        }
        hdrHolder = holder
        hdrDecoderSurface = holder.surface
        fitVideo()
        reconcile()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (hdrHolder !== holder) {
            android.util.Log.i("ScreenCopyReceiver", "event=RETIRED_SURFACE_CALLBACK kind=HDR_DESTROYED")
            return
        }
        hdrHolder = null
        hdrDecoderSurface = null
        closeDecoderOutputs()
        retireListener()
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (hdrHolder !== holder) return
        fitVideo()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (surface in retiredTextures || surface.isReleased) {
            android.util.Log.i("ScreenCopyReceiver", "event=RETIRED_SURFACE_CALLBACK kind=SDR_AVAILABLE")
            return
        }
        if (decoderTexture === surface) return
        if (decoderSurface != null) {
            decoderTexture?.let(retiredTextures::add)
            closeDecoderOutputs()
            retireListener()
            decoderSurface?.release()
        }
        decoderTexture = surface
        decoderSurface = Surface(surface)
        reconcile()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (decoderTexture !== surface) {
            android.util.Log.i("ScreenCopyReceiver", "event=RETIRED_SURFACE_CALLBACK kind=SDR_DESTROYED")
            return true
        }
        val output = decoderSurface
        decoderTexture = null
        decoderSurface = null
        closeDecoderOutputs()
        retireListener()
        output?.release()
        return true
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.event(texture,
            "receiver.texture.size", width, height, if (decoderTexture === surface) 1 else 0, related = surface)
        if (decoderTexture === surface) fitVideo()
    }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.receiverFrame(surface, texture, sdrBox, aspect, rotation)
    }

    internal fun selectVideoSurface(format: org.screencopy.receiver.media.VideoFormat): Surface {
        val mode = VideoPresentation.mode(format)
        val selected = if (mode == VideoPresentation.Mode.HDR_SURFACE) hdrDecoderSurface else decoderSurface
        check(selected?.isValid == true) { "Receiver presentation surface is unavailable" }
        presentationMode = mode
        aspect = format.width.toDouble() / format.height
        hasPresentation = false
        texture.isOpaque = mode == VideoPresentation.Mode.SDR_TEXTURE
        texture.alpha = if (mode == VideoPresentation.Mode.HDR_SURFACE) 0f else 1f
        sdrBox.setBackgroundColor(if (mode == VideoPresentation.Mode.HDR_SURFACE) Color.TRANSPARENT else Color.BLACK)
        android.util.Log.i("ScreenCopyReceiver", "event=VIDEO_PRESENTATION_PATH mode=$mode")
        fitVideo()
        return checkNotNull(selected)
    }

    private fun presentationSurface(format: org.screencopy.receiver.media.VideoFormat, run: ListenerRun): Surface {
        val mode = VideoPresentation.mode(format)
        val selected = if (mode == VideoPresentation.Mode.HDR_SURFACE) run.hdrSurface else run.surface
        check(current(run) && selected.isValid) { "Receiver presentation surface is unavailable" }
        main.post {
            if (current(run) && !isDestroyed) {
                try { check(selectVideoSurface(format) === selected) }
                catch (error: Exception) { listenerFault = true; showError(error); retireListener() }
            }
        }
        return selected
    }

    private fun closeDecoderOutputs() {
        for (run in listOfNotNull(listenerRun) + retiringRuns) {
            try { run.output.close() }
            catch (error: Exception) { showError(error) }
        }
    }

    private fun beginPresentation(mode: ReceiverOrientation, run: ListenerRun): AutoCloseable {
        val token = Any()
        val cancelled = AtomicBoolean()
        val done = CountDownLatch(1)
        val failure = AtomicReference<Exception?>()
        main.post {
            try {
                check(!cancelled.get() && current(run) && !isDestroyed)
                hasPresentation = false
                sessionOrientation.begin(token, mode)
            } catch (error: Exception) { failure.set(error) }
            finally { done.countDown() }
        }
        try {
            check(done.await(3, TimeUnit.SECONDS)) { "Receiver presentation startup timed out" }
            failure.get()?.let { throw it }
        } catch (error: Exception) {
            cancelled.set(true)
            main.post { restoreOrientation(token) }
            throw error
        }
        return AutoCloseable { main.post { restoreOrientation(token) } }
    }

    private fun restoreOrientation(token: Any? = null) {
        try {
            if (token == null) sessionOrientation.restore() else sessionOrientation.restore(token)
        } catch (error: Exception) { showError(error) }
    }

    private fun fitVideo() {
        if (::videoFitUpdates.isInitialized) videoFitUpdates.update()
    }

    private fun applyVideoFit() {
        if (!::texture.isInitialized) return
        if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.layout("receiver.fit.before", texture, sdrBox, aspect, rotation)
        try {
            if (presentationMode == VideoPresentation.Mode.HDR_SURFACE)
                VideoPresentation.fitHdr(hdrView, videoBox, aspect)
            else VideoPresentation.fit(texture, sdrBox, aspect, rotation)
            if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.layout("receiver.fit.after", texture, sdrBox, aspect, rotation)
        } catch (error: Exception) {
            listenerFault = true
            showError(error)
            retireListener()
        }
        if (hasPresentation) sessionOrientation.followVideo(aspect, rotation)
    }

    private fun showPlayer() {
        if (playing) return
        playing = true
        main.removeCallbacks(statisticsRefresh)
        main.post(statisticsRefresh)
        home.visibility = View.GONE
        window.insetsController?.hide(WindowInsets.Type.systemBars())
        window.insetsController?.systemBarsBehavior =
            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun hidePlayer() {
        if (::videoFitUpdates.isInitialized) videoFitUpdates.cancel()
        playing = false
        if (::audioOnlyPanel.isInitialized) audioOnlyPanel.visibility = View.GONE
        hasPresentation = false
        main.removeCallbacks(statisticsRefresh)
        videoBox.isLongClickable = false
        closePlaybackDiagnostics()
        if (::inlineStatisticsHost.isInitialized) inlineStatisticsHost.stop()
        listenerRun?.server?.showPlaybackStatistics(false)
        if (::home.isInitialized) home.visibility = View.VISIBLE
        restoreOrientation()
        window.insetsController?.show(WindowInsets.Type.systemBars())
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        if (BuildConfig.DEBUG) dev.redrain.cast.capture.GeometryTrace.event(this, "receiver.configuration", config.orientation)
        updateDisplayOutput()
        fitVideo()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateDisplayOutput(onlyIfChanged = true)
    }

    override fun onResume() {
        super.onResume()
        updateDisplayOutput()
        resumed = true
        main.removeCallbacks(statisticsRefresh)
        main.post(statisticsRefresh)
        if (muteRecoveryPending) {
            muteRecoveryPending = false
            val activity = WeakReference(this)
            PlaybackMute.recoverAsync(applicationContext) { error ->
                activity.get()?.let { target ->
                    target.runOnUiThread {
                        if (!target.isFinishing && !target.isDestroyed) target.showError(error)
                    }
                }
            }
        }
        showUpdateIfIdle()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocused = hasFocus
        if (hasFocus) { updateDisplayOutput(); showUpdateIfIdle() }
    }

    override fun onPause() {
        resumed = false
        videoBox.isLongClickable = false
        if (listenerRun?.server?.playbackStatisticsRequested != true) closePlaybackDiagnostics()
        updateDialog?.dismiss()
        updateDialog = null
        super.onPause()
    }

    private fun showUpdateIfIdle() {
        if (!::updateCheck.isInitialized) return
        if (CastState.roles.role() != null || playing || problem != null || CastState.failure != null) {
            updateDialog?.dismiss()
            updateDialog = null
            return
        }
        if (!resumed || !windowFocused || isFinishing || isDestroyed ||
            updateCheck.handled || updateDialog?.isShowing == true ||
            dialog?.isShowing == true || settingsDialog?.isShowing == true || statisticsDialog?.isShowing == true) return
        val update = updateCheck.available ?: return
        val prompt = AlertDialog.Builder(this).setTitle(R.string.rc_update_title)
            .setMessage(getString(R.string.rc_update_message, update.version))
            .setNegativeButton(R.string.rc_update_later) { _, _ -> updateCheck.dismiss() }
            .setPositiveButton(R.string.rc_update_open) { _, _ ->
                updateCheck.dismiss()
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(update.page))
                        .addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (error: android.content.ActivityNotFoundException) {
                    showError(IllegalStateException(getString(R.string.rc_update_browser_unavailable, update.page), error))
                } catch (error: SecurityException) {
                    showError(IllegalStateException(getString(R.string.rc_update_browser_unavailable, update.page), error))
                }
            }.create()
        prompt.setOnCancelListener { updateCheck.dismiss() }
        prompt.setOnDismissListener { if (updateDialog === prompt) updateDialog = null }
        updateDialog = prompt
        prompt.show()
    }

    @Deprecated("Activity non-configuration retention")
    override fun onRetainNonConfigurationInstance(): Any = retainedState

    override fun onStart() {
        super.onStart()
        if (!observingDisplay) {
            getSystemService(DisplayManager::class.java).registerDisplayListener(displayChanges, main)
            observingDisplay = true
        }
        updateDisplayOutput()
        foreground = true
        if (CastState.roles.role() == RoleOwner.Role.SEND) clearSecureWindowForSending()
        else statisticsWindowProtection.secureForReceiving()
        listenerFault = false
        readiness = "STARTING"
        detail = getString(R.string.flow_starting)
        discoveryAttempted = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        retainedState.exports.attach { error, clearedError ->
            if (error != null) showError(IOException(error.message), error)
            else {
                if (clearedError != null && exportProblem === clearedError) {
                    problem = null
                    exportProblem = null
                    render()
                }
                android.widget.Toast.makeText(this, "Session telemetry report exported",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        main.post(refresh)
    }

    private fun clearSecureWindowForSending() {
        if (!statisticsWindowProtection.clearSecureFlag() && !reportedStatisticsProtection) {
            reportedStatisticsProtection = true
            android.util.Log.w("ScreenCopyReceiver", "Keeping statistics host window secure until safe retirement")
            val reason = if (android.os.Build.VERSION.SDK_INT >= 33) R.string.rc_statistics_window_retirement_pending
                else R.string.rc_statistics_window_stays_secure
            android.widget.Toast.makeText(this, reason,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onStop() {
        retainedState.exports.detach()
        foreground = false
        main.removeCallbacks(statisticsRefresh)
        inlineStatisticsHost.stop()
        listenerRun?.server?.showPlaybackStatistics(false)
        if (observingDisplay) {
            getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayChanges)
            observingDisplay = false
        }
        displayOutput = null
        displayRefreshHz = null
        displayId = null
        displayModeId = null
        main.removeCallbacks(refresh)
        dialog?.dismiss(); dialog = null
        settingsDialog?.dismiss(); settingsDialog = null
        closePlaybackDiagnostics()
        closeDiscovery()
        retireListener()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }

    override fun onSaveInstanceState(state: Bundle) {
        pendingIncidentExport?.let { state.putString("pendingIncidentExport", it) }
        state.putBoolean("networkPermissionRequested", networkPermissionRequested)
        state.putBoolean("networkPermissionDenied", networkPermissionDenied)
        pendingRequestId?.let { state.putLong("pendingRequest", it) }
        sessionOrientation.previousPolicy?.let { state.putInt("previousOrientation", it) }
        super.onSaveInstanceState(state)
    }

    override fun onDestroy() {
        if (::videoFitUpdates.isInitialized) videoFitUpdates.close()
        main.removeCallbacks(statisticsRefresh)
        if (::inlineStatisticsHost.isInitialized) inlineStatisticsHost.stop()
        listenerRun?.server?.showPlaybackStatistics(false)
        closePlaybackDiagnostics()
        if (::updateCheck.isInitialized) {
            updateCheck.detach()
            if (!isChangingConfigurations) updateCheck.close()
        }
        if (::retainedState.isInitialized) {
            retainedState.exports.detach()
            if (!isChangingConfigurations) retainedState.exports.close()
        }
        updateDialog?.dismiss()
        updateDialog = null
        if (isFinishing || pendingRequest()?.consentStarted != true)
            cancelPending(getString(R.string.flow_send_cancelled))
        hdrView.holder.removeCallback(this)
        texture.surfaceTextureListener = null
        val surface = decoderSurface
        decoderTexture = null
        hdrHolder = null
        retiredTextures.clear()
        retiredHolders.clear()
        decoderSurface = null
        hdrDecoderSurface = null
        closeDecoderOutputs()
        try { surface?.release() }
        catch (error: Exception) { showError(error) }
        worker.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private val incidentExports = java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue(1),
            { task -> Thread(task, "telemetry-export").apply { isDaemon = true } })
        internal var updateFactory: (String) -> LaunchUpdateCheck = { LaunchUpdateCheck(GitHubUpdateSource(), it) }
        internal var incidentStoreFactory: (android.content.Context) -> dev.redrain.cast.diagnostics.IncidentStore =
            { dev.redrain.cast.diagnostics.IncidentStore(it) }
    }
}
