package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReceiverIsolationCoordinatorTest {
    @Test fun oneExperimentAndOneSequenceFenceBothTracks() {
        var videoMode = "NORMAL"
        var videoReady = true
        var restored = 0L
        var restoredAudio = 0L
        val controller = ReceiverIsolationCoordinator(8, { true },
            setVideo = { command, _ ->
                videoMode = command.getString("cut")
                if (videoMode == "NORMAL") videoReady = false
                JSONObject().put("status", "accepted")
            },
            videoStatus = { JSONObject().put("effectiveMode", videoMode)
                .put("pending", false).put("normalRecoveryConfirmed", videoReady) },
            restoreVideo = { restored = it },
            setAudio = { _, _ -> JSONObject().put("status", "accepted") },
            audioStatus = { JSONObject().put("effectiveMode", "NORMAL")
                .put("pending", false).put("normalRecoveryConfirmed", true) },
            restoreAudio = { restoredAudio = it },
            videoOutcome = { if (videoReady && videoMode == "NORMAL") IsolationExperimentOutcome.RESTORED
                else IsolationExperimentOutcome.OUTSTANDING },
            audioOutcome = { IsolationExperimentOutcome.RESTORED })
        fun command(sequence: Long, track: Int, cut: String) = JSONObject().put("session", "8")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        assertEquals("accepted", controller.setMode(command(1, 1, "QUEUE_DROP")).getString("status"))
        assertEquals("BUSY", controller.setMode(command(2, 2, "QUEUE_DROP")).getString("code"))
        controller.restore(1, 1)
        assertEquals(1L, restored)
        assertEquals("accepted", controller.setMode(command(2, 1, "NORMAL")).getString("status"))
        assertEquals("BUSY", controller.setMode(command(3, 2, "QUEUE_DROP")).getString("code"))
        videoReady = true
        assertEquals("accepted", controller.setMode(command(3, 2, "QUEUE_DROP")).getString("status"))
        controller.restore(1, 1)
        assertEquals(0L, restoredAudio)
        controller.restore(2, 3)
        assertEquals(3L, restoredAudio)
        assertEquals("STALE_SEQUENCE", controller.setMode(command(3, 1, "QUEUE_DROP")).getString("code"))
        assertEquals("STALE_SEQUENCE", controller.setMode(command(2, 1, "NORMAL")).getString("code"))
    }
}
