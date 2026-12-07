package dev.screencopy.sender

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** One projection owns the mute, including size-switch restarts. Never rewrites volume indexes. */
class PlaybackMute(
    private val audio: AudioManager,
    private val preferences: SharedPreferences
) : Closeable {
    private var engaged = false
    private var closed = false
    private val lifecycle = AtomicInteger()

    fun mute() {
        if (!lifecycle.compareAndSet(0, 1) && lifecycle.get() == 2)
            throw IOException("AUDIO_FAILED: local audio ownership has ended")
        synchronized(ownershipLock) {
            if (closed) throw IOException("AUDIO_FAILED: local audio ownership has ended")
            if (engaged) return
            if (owner != null && owner !== this)
                throw IOException("AUDIO_FAILED: local media mute is owned by another projection")
            restoreRecordedState()
            if (audio.isStreamMute(AudioManager.STREAM_MUSIC) || audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                owner = this
                engaged = true
                return
            }
            if (audio.isVolumeFixed) throw IOException("AUDIO_FAILED: Android does not allow this app to mute local media on this device.")
            if (!preferences.edit().putBoolean(RESTORE, true).commit())
                throw IOException("AUDIO_FAILED: cannot record local audio restoration state; phone volume was not changed")
            try {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                if (!audio.isStreamMute(AudioManager.STREAM_MUSIC))
                    throw IOException("AUDIO_FAILED: Android did not mute local media. Lower the phone's media volume manually.")
                owner = this
                engaged = true
            } catch (e: SecurityException) {
                throw IOException("AUDIO_FAILED: Android denied local media mute", e)
            }
        }
    }

    /** Recover an abandoned process only when no live projection owns the mute. */
    fun restore() = synchronized(ownershipLock) {
        if (owner == null) restoreRecordedState()
    }

    private fun restoreRecordedState() {
        if (!preferences.getBoolean(RESTORE, false)) return
        try {
            if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                if (audio.isStreamMute(AudioManager.STREAM_MUSIC))
                    throw IOException("Cannot restore local media audio. Unmute the phone manually and reopen the app.")
            }
        } catch (e: SecurityException) { throw IOException("Android denied local media audio restoration", e) }
        if (!preferences.edit().remove(RESTORE).commit())
            throw IOException("Cannot clear local audio restoration state")
    }

    internal fun release() = synchronized(ownershipLock) {
        if (closed || !engaged) return
        try {
            if (owner === this) restoreRecordedState()
        } finally {
            if (owner === this) owner = null
            engaged = false
        }
    }

    override fun close() {
        if (lifecycle.compareAndSet(0, 2)) {
            scheduleRecovery({ restore() })
            return
        }
        if (lifecycle.get() == 2) return
        synchronized(ownershipLock) {
            if (closed || lifecycle.get() == 2) return
            try {
                if (owner == null || owner === this) restoreRecordedState()
                closed = true
                lifecycle.set(2)
            } finally {
                if (owner === this) owner = null
                engaged = false
            }
        }
    }

    companion object {
        private val ownershipLock = Any()
        private val recoveryLock = Any()
        private var recovering = false
        private var pendingRecovery: (() -> Unit)? = null
        private var recoveryFailure: ((Exception) -> Unit)? = null
        private var owner: PlaybackMute? = null
        private const val RESTORE = "restore-media-mute"
        fun create(context: Context) = PlaybackMute(context.getSystemService(AudioManager::class.java),
            context.getSharedPreferences("playback-mute", Context.MODE_PRIVATE))
        fun applies(settings: Settings) = settings.audio && settings.audioSource in setOf("playback", "output")

        fun recoverAsync(context: Context, onFailure: (Exception) -> Unit) {
            val application = context.applicationContext ?: context
            try { scheduleRecovery({ create(application).restore() }, onFailure) }
            catch (error: Exception) { onFailure(error) }
        }

        private fun scheduleRecovery(action: () -> Unit, onFailure: ((Exception) -> Unit)? = null) {
            synchronized(recoveryLock) {
                if (recovering) {
                    pendingRecovery = action
                    if (onFailure != null) recoveryFailure = onFailure
                    return
                }
                recovering = true
                recoveryFailure = onFailure
            }
            try {
                Thread({
                    var failure: Exception? = null
                    var current = action
                    var listener: ((Exception) -> Unit)? = null
                    while (true) {
                        try { current() } catch (error: Exception) {
                            if (failure == null) failure = error else failure?.addSuppressed(error)
                        }
                        val next = synchronized(recoveryLock) {
                            val pending = pendingRecovery
                            pendingRecovery = null
                            if (pending == null) {
                                recovering = false
                                listener = recoveryFailure
                                recoveryFailure = null
                            }
                            pending
                        }
                        if (next == null) break
                        current = next
                    }
                    failure?.let { error ->
                        android.util.Log.e("ScreenCopySender", "Local audio recovery failed", error)
                        listener?.invoke(error)
                    }
                }, "playback-mute-recovery").apply { isDaemon = true }.start()
            } catch (error: Exception) {
                synchronized(recoveryLock) {
                    recovering = false
                    pendingRecovery = null
                    recoveryFailure = null
                }
                throw error
            }
        }
    }
}
