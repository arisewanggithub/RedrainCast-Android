package org.screencopy.receiver.net

import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.protocol.Message
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Connects real player output to one immutable lane identity; install before starting the player.
 * The publisher and failure signal must be bounded and serialize a track's concurrent callbacks.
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
            synchronized(publication) {
                if (key >= 0 && pts == key && current() && player.protectRecoveryPicture(pts))
                    emit(lanes.decodedRecoveryKey(lease, generation, worker, key, pts, true))
            }
        }
        player.onRendered = { pts ->
            synchronized(publication) {
                if (pts >= 0 && current()) emit(lanes.presented(lease, generation, worker, pts))
            }
        }
    }

    fun attachAudio(player: AudioPlayer) {
        require(lease.identity.track == 2 && worker === player && player.supportsAudibleProof())
        player.onAudibleSource = { pts ->
            synchronized(publication) {
                if (pts >= 0 && current()) emit(lanes.audiblySubmitted(lease, generation, worker, pts))
            }
        }
    }

    private fun emit(receipts: List<ReceiverV4Lanes.ProofReceipt>) {
        receipts.forEach { receipt ->
            if (current()) {
                val accepted = try { publish(receipt.message(), ::current) } catch (_: Exception) { false }
                if (!accepted && current() && failureReported.compareAndSet(false, true)) {
                    try { failed() } catch (_: Exception) { }
                }
            }
        }
    }
}
