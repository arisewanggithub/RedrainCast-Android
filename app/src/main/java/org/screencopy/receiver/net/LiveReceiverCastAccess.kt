package org.screencopy.receiver.net

import org.json.JSONObject
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.TrackWorker
import java.net.Socket

/** Cast-thread hooks do bounded metadata work only; diagnostic I/O belongs to separate workers. */
interface LiveReceiverCastAccess {
    fun accepted(socket: Socket, owner: Any, acceptedNs: Long): Control?

    interface Control {
        fun sealFirstMessage()
        fun finishValidatedHello(payload: ByteArray, hello: JSONObject)
        fun helloAcknowledgement(): JSONObject?
        fun admitted(cast: LiveReceiverCastAdmission)
        // Invalidate synchronously; dispatch diagnostic-only cleanup without blocking the cast.
        fun retire()
    }
}

class LiveReceiverCastAdmission(
    val session: Long,
    val mediaOwnerToken: String,
    val videoEnabled: Boolean,
    val audioEnabled: Boolean,
    val current: () -> Boolean,
    val generations: () -> List<Pair<Int, Int>>?,
    val audio: () -> AudioPlayer?,
    val queue: (Int) -> TrackWorker?
)

/** Each monotonic track owner publishes after committing its generation; diagnostic reads never retry. */
internal class LiveReceiverGenerations {
    @Volatile private var videoGeneration = 0L
    @Volatile private var audioGeneration = 0L

    /** Externally serialized setup, not a concurrent track-owner update. */
    fun publish(video: Long, audio: Long) {
        videoGeneration = video
        audioGeneration = audio
    }

    fun publishTrack(track: Int, generation: Long) {
        when (track) {
            1 -> videoGeneration = generation
            2 -> audioGeneration = generation
            else -> throw IllegalArgumentException("Expected video or audio track")
        }
    }

    fun read(current: () -> Pair<Long, Long>): List<Pair<Int, Int>>? {
        val video = videoGeneration
        val audio = audioGeneration
        val observed = current()
        if (observed.first != video || observed.second != audio ||
            videoGeneration != video || audioGeneration != audio) return null
        if (current() != observed || videoGeneration != video || audioGeneration != audio) return null
        return listOf(1 to video, 2 to audio)
            .filter { (_, generation) -> generation in 1..Int.MAX_VALUE.toLong() }
            .map { (track, generation) -> track to generation.toInt() }
    }
}
