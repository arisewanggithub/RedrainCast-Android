package dev.screencopy.sender

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.view.Surface
import dev.redrain.cast.BuildConfig
import dev.redrain.cast.capture.GeometryTrace
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One consent token, one VirtualDisplay; size switches reuse it with a new Surface. */
class ProjectionOwner private constructor(
    val projection: MediaProjection,
    private val density: Int,
    private val playbackMute: PlaybackMute,
    private val releaseAdmission: () -> Unit,
    private val launchCleanup: (String, () -> Unit) -> Unit,
    private val stopped: (Exception) -> Unit
) : Closeable {
    private val gate = Any()
    private val videoLock = ReentrantLock()
    private val audioLock = ReentrantLock()
    private val videoWorker = NativeVideoWorker()
    private val finished = CountDownLatch(1)
    private val leases = IntArray(3)
    private val active = IntArray(3)
    private val cleanupStarted = BooleanArray(3)
    private val cleanupDone = BooleanArray(3)
    private var display: VirtualDisplay? = null
    private var muteCapture: Any? = null
    private var closed = false
    private var released = false
    private var registrationFailed = false
    private var projectionCleanupStarted = false
    private var displayRetired = false
    private var resized: ((Int, Int) -> Unit)? = null
    private var failure: Exception? = null

    internal val retired: Boolean get() = synchronized(gate) { closed }
    internal val cleanupFailure: Exception? get() = synchronized(gate) { failure }
    internal fun postVideo(action: () -> Unit) = videoWorker.post(action)

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            synchronized(gate) {
                if (closed) return
                closed = true
                resized = null
                scheduleCleanup()
            }
            stopped(IOException("CAPTURE_FAILED: Android stopped screen sharing. Press Play and approve a new capture session."))
        }
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (BuildConfig.DEBUG) GeometryTrace.event(this@ProjectionOwner, "sender.content-resize.callback", width, height)
            val listener = synchronized(gate) { if (closed) null else resized }
            listener?.invoke(width, height)
        }
    }
    init {
        try {
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        } catch (error: Exception) {
            // The grant exists even though construction failed; keep its admission until cleanup succeeds.
            try {
                synchronized(gate) {
                    registrationFailed = true
                    closed = true
                    released = true
                    resized = null
                    scheduleCleanup()
                }
            } catch (cleanupError: Exception) { error.addSuppressed(cleanupError) }
            throw error
        }
    }

    /** A capture worker retains its track until all of its native resources are released. */
    internal fun acquireCaptureLease(track: Int): AutoCloseable {
        require(track == 1 || track == 2)
        synchronized(gate) {
            checkOpen()
            leases[track]++
        }
        val returned = AtomicBoolean()
        return AutoCloseable {
            if (returned.compareAndSet(false, true)) synchronized(gate) {
                leases[track]--
                scheduleCleanup()
            }
        }
    }

    private fun checkOpen() {
        if (closed) throw IOException("CAPTURE_FAILED: screen-sharing permission was revoked")
    }

    private inline fun <T> operation(track: Int, action: () -> T): T {
        val lock = if (track == 1) videoLock else audioLock
        return lock.withLock {
            synchronized(gate) {
                checkOpen()
                active[track]++
            }
            try { action() } finally {
                synchronized(gate) {
                    active[track]--
                    scheduleCleanup()
                }
            }
        }
    }

    fun attach(surface: Surface, width: Int, height: Int, resize: ((Int, Int) -> Unit)? = null) =
        operation(1) {
            synchronized(gate) { if (!closed) resized = resize }
            val current = display
            if (BuildConfig.DEBUG) GeometryTrace.virtualDisplay(this, "sender.vd.attach.begin", width, height, current)
            if (current == null) {
                display = projection.createVirtualDisplay("RedrainCast", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
                    ?: throw IOException("CAPTURE_FAILED: Android could not create the capture display")
            } else {
                current.resize(width, height, density)
                current.surface = surface
            }
            if (BuildConfig.DEBUG) GeometryTrace.virtualDisplay(this, "sender.vd.attach.end", width, height, display)
        }

    fun detach() {
        // A capture worker may need to detach its surface after cancellation.
        videoLock.withLock {
            synchronized(gate) {
                if (closed && (leases[1] == 0 || cleanupStarted[1])) return
                active[1]++
            }
            try {
                synchronized(gate) { resized = null }
                display?.surface = null
            } finally {
                synchronized(gate) {
                    active[1]--
                    scheduleCleanup()
                }
            }
        }
    }

    fun resize(width: Int, height: Int) = operation(1) {
        if (BuildConfig.DEBUG) GeometryTrace.virtualDisplay(this, "sender.vd.resize.begin", width, height, display)
        val result = display?.resize(width, height, density)
        if (BuildConfig.DEBUG) GeometryTrace.virtualDisplay(this, "sender.vd.resize.end", width, height, display)
        result
    }

    fun mutePlayback(settings: Settings) = operation(2) {
        if (PlaybackMute.applies(settings)) playbackMute.mute()
    }

    internal fun mutePlayback(settings: Settings, capture: Any) = operation(2) {
        if (PlaybackMute.applies(settings)) {
            playbackMute.mute()
            muteCapture = capture
        }
    }

    internal fun releasePlaybackMute(capture: Any) = audioLock.withLock {
        synchronized(gate) {
            if (closed && (leases[2] == 0 || cleanupStarted[2])) return
            active[2]++
        }
        try {
            if (muteCapture === capture) {
                playbackMute.release()
                muteCapture = null
            }
        } finally {
            synchronized(gate) {
                active[2]--
                scheduleCleanup()
            }
        }
    }

    // Called with gate held. No native call or wait is made under this lock.
    private fun scheduleCleanup() {
        if (!closed) return
        for (track in 1..2) {
            if (!cleanupStarted[track] && leases[track] == 0 && active[track] == 0) {
                cleanupStarted[track] = true
                if (!launch("projection-cleanup-$track") {
                    var error: Exception? = null
                    try {
                        if (track == 1) {
                            display?.release()
                            display = null
                        } else playbackMute.close()
                    } catch (e: Exception) { error = e }
                    synchronized(gate) {
                        recordFailure(error)
                        if (track == 1 && error == null) displayRetired = true
                        cleanupDone[track] = true
                        scheduleCleanup()
                    }
                }) cleanupStarted[track] = false
            }
        }
        if (released && cleanupDone[1] && cleanupDone[2] && !projectionCleanupStarted) {
            projectionCleanupStarted = true
            if (!displayRetired) {
                videoWorker.close()
                if (registrationFailed)
                    android.util.Log.e("ScreenCopySender", "Projection construction cleanup failed", failure)
                finished.countDown()
            } else {
                if (!launch("projection-cleanup-token") {
                    var error: Exception? = null
                    if (!registrationFailed) {
                        try { projection.unregisterCallback(callback) } catch (e: Exception) { error = e }
                    }
                    var stoppedSafely = false
                    try { projection.stop(); stoppedSafely = true } catch (e: Exception) {
                        if (error == null) error = e else if (error !== e) error.addSuppressed(e)
                    }
                    synchronized(gate) { recordFailure(error) }
                    videoWorker.close()
                    if (stoppedSafely) releaseAdmission()
                    if (error != null && registrationFailed)
                        android.util.Log.e("ScreenCopySender", "Projection construction cleanup failed", error)
                    finished.countDown()
                }) projectionCleanupStarted = false
            }
        }
    }

    private fun launch(name: String, action: () -> Unit): Boolean {
        return try {
            launchCleanup(name, action)
            true
        } catch (error: Throwable) {
            recordFailure(IOException("Could not schedule $name", error))
            finished.countDown()
            false
        }
    }

    private fun recordFailure(error: Exception?) {
        if (error != null) {
            android.util.Log.e("ScreenCopySender", "Projection cleanup failed", error)
            if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
        }
    }

    override fun close() {
        synchronized(gate) {
            released = true
            closed = true
            resized = null
            scheduleCleanup()
        }
        try {
            if (!finished.await(2, TimeUnit.SECONDS))
                throw IOException("Projection cleanup is pending; native resources remain quarantined")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while waiting for projection cleanup", e)
        }
        cleanupFailure?.let { throw IOException("Projection/audio cleanup failed", it) }
    }

    companion object {
        // One quarantined previous projection must not prevent a new independent session.
        private val admissions = Semaphore(2)

        internal fun create(
            density: Int,
            playbackMute: PlaybackMute,
            obtainProjection: () -> MediaProjection,
            launchCleanup: (String, () -> Unit) -> Unit = { name, action ->
                Thread(action, name).apply { isDaemon = true }.start()
            },
            stopped: (Exception) -> Unit
        ): ProjectionOwner {
            if (!admissions.tryAcquire())
                throw IOException("CAPTURE_FAILED: screen-sharing cleanup is pending for two sessions. " +
                    "Wait for cleanup or restart the app before sharing again.")
            val projection = try { obtainProjection() } catch (error: Throwable) {
                admissions.release()
                throw error
            }
            return ProjectionOwner(projection, density, playbackMute, { admissions.release() }, launchCleanup, stopped)
        }
    }
}
