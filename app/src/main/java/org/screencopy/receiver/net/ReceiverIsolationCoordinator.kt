package org.screencopy.receiver.net

import org.json.JSONObject

/** Commands share one sequence and one experiment even though the media workers are independent. */
internal class ReceiverIsolationCoordinator(
    private val session: Long,
    private val current: () -> Boolean,
    private val setVideo: (JSONObject) -> JSONObject,
    private val videoStatus: () -> JSONObject,
    private val restoreVideo: (Long) -> Unit,
    private val setAudio: (JSONObject) -> JSONObject,
    private val audioStatus: () -> JSONObject,
    private val restoreAudio: (Long) -> Unit
) {
    private var sequence = 0L
    private var lastTrack = 0
    private var lastCut = ""
    private var activeTrack = 0
    private var activeExperiment = 0L

    @Synchronized fun setMode(command: JSONObject): JSONObject {
        val commandSession = command.opt("session") as? String ?: return error("INVALID_ARGUMENT")
        if (commandSession != session.toString() || !current()) return error("SESSION_ENDED")
        if (command.keys().asSequence().toSet() != setOf("session", "sequence", "track", "cut"))
            return error("INVALID_ARGUMENT")
        val seq = (command.opt("sequence") as? String)?.toLongOrNull()?.takeIf { it > 0 }
            ?: return error("INVALID_ARGUMENT")
        val track = (command.opt("track") as? Int)?.takeIf { it in 1..2 } ?: return error("INVALID_ARGUMENT")
        val cut = command.opt("cut") as? String ?: return error("INVALID_ARGUMENT")
        if (seq < sequence || seq == sequence && (track != lastTrack || cut != lastCut))
            return error("STALE_SEQUENCE", if (sequence == Long.MAX_VALUE) null else sequence + 1)
        if (activeTrack != 0 && activeTrack != track) {
            val status = if (activeTrack == 1) videoStatus() else audioStatus()
            if (status.optBoolean("pending", true) || status.optString("effectiveMode") != "NORMAL" ||
                !status.optBoolean("normalRecoveryConfirmed", false)) return error("BUSY")
            activeTrack = 0
            activeExperiment = 0
        }
        val result = if (track == 1) setVideo(command) else setAudio(command)
        if (seq > sequence && result.optString("status") in setOf("accepted", "unsupported")) {
            sequence = seq
            lastTrack = track
            lastCut = cut
            if (result.optString("status") == "accepted" && cut != "NORMAL") {
                activeTrack = track
                activeExperiment = seq
            }
        }
        return result
    }

    fun restore(track: Int, experiment: Long) {
        val selected = synchronized(this) { activeTrack == track && activeExperiment == experiment }
        if (!selected || experiment <= 0) return
        if (track == 1) restoreVideo(experiment)
        else if (track == 2) restoreAudio(experiment)
    }
    private fun error(code: String, next: Long? = null) =
        JSONObject().put("status", "error").put("code", code).apply {
            next?.let { put("nextSequence", it.toString()) }
        }
}
