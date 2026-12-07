package org.screencopy.receiver.net

import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.protocol.Message
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Connects real player output to one immutable lane identity; install before starting the player.
 * One callback drains ordered receipts; publication and failure cleanup never hold the proof monitor.
 */
internal class ReceiverV4OutputProof(
    private val lanes: ReceiverV4Lanes,
    private val lease: ReceiverV4Lanes.Lease,
    private val generation: Long,
    private val worker: Any,
    private val publish: (Message, () -> Boolean) -> Boolean,
    private val failed: () -> Unit
) {
    private val keyPts = AtomicLong(-1)
    private val failureReported = AtomicBoolean()
    private val publication = Any()
    // A lease emits at most KEY + COMPLETE; duplicates never add to this queue.
    private val pending = ArrayDeque<ReceiverV4Lanes.ProofReceipt>()
    private var publishing = false

    private fun current() = lanes.current(lease, generation, worker)

    /** The caller verifies the random access unit before recording it and offering it to the player. */
    fun acceptedVideoKey(ptsUs: Long): Boolean {
        require(lease.identity.track == 1 && ptsUs >= 0)
        return current() && keyPts.compareAndSet(-1, ptsUs)
    }

    fun attachVideo(player: VideoPlayer) {
        require(lease.identity.track == 1 && worker === player && player.supportsRenderedProof())
        player.onDecoded = { pts ->
            val key = keyPts.get()
            if (key >= 0 && pts == key && current() && player.protectRecoveryPicture(pts))
                reserve { lanes.decodedRecoveryKey(lease, generation, worker, key, pts, true) }
        }
        player.onRendered = { pts ->
            if (pts >= 0 && current()) reserve { lanes.presented(lease, generation, worker, pts) }
        }
    }

    fun attachAudio(player: AudioPlayer) {
        val virtual = player.supportsVirtualExperimentProgress()
        require(lease.identity.track == 2 && worker === player && (player.supportsAudibleProof() || virtual))
        val submitted = { pts: Long ->
            if (pts >= 0 && current())
                reserve(virtual) { lanes.audiblySubmitted(lease, generation, worker, pts) }
        }
        if (virtual || player.requiresAudioCommit()) player.onFirstSubmitted = submitted
        else player.onAudibleSource = submitted
    }

    private fun reserve(virtualAudio: Boolean = false, receipts: () -> List<ReceiverV4Lanes.ProofReceipt>) {
        val drain = synchronized(publication) {
            pending.addAll(receipts())
            if (publishing || pending.isEmpty()) false else {
                publishing = true
                true
            }
        }
        if (!drain) return
        while (true) {
            val receipt = synchronized(publication) {
                if (pending.isEmpty()) {
                    publishing = false
                    return
                }
                pending.removeFirst()
            }
            if (current()) {
                val accepted = try { publish(receipt.message(), ::current) } catch (_: Exception) { false }
                if (accepted && virtualAudio && current()) android.util.Log.w("ScreenCopyReceiver",
                    "event=VIRTUAL_AUDIO_V4_RECOVERY_PROOF physical_playback=false " +
                        "proof=simulated_discard track=2 generation=$generation incarnation=${lease.identity.incarnation}")
                if (!accepted && current() && failureReported.compareAndSet(false, true)) {
                    try { failed() } catch (_: Exception) { }
                }
            }
        }
    }
}
