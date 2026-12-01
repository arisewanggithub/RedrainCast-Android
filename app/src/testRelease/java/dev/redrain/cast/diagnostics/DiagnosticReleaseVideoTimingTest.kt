package dev.redrain.cast.diagnostics

import dev.redrain.cast.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class DiagnosticReleaseVideoTimingTest {
    @Test fun releaseRejectsDetailedTimingWithoutInstallingTrackerAndKeepsLiveSummary() {
        assertFalse(BuildConfig.DEBUG)
        assertFalse("video.timing" in DiagnosticRecorder.capabilities.getValue("receiver"))
        val now = 1_000_000_000L
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("receiver", 91)
        val flags = setOf("video.progress", "video.timing")
        val owner = AtomicBoolean(true)
        assertEquals("UNSUPPORTED_FLAG", assertThrows(DiagnosticError::class.java) {
            recorder.start("receiver", 91, flags, 1000, 100)
        }.code)
        assertEquals("UNSUPPORTED_FLAG", assertThrows(DiagnosticError::class.java) {
            recorder.reserveLiveSummary("receiver", 91, owner, diagnosticFlags = flags)
        }.code)
        assertEquals("UNSUPPORTED_FLAG", assertThrows(DiagnosticError::class.java) {
            DiagnosticArmRegistry(DiagnosticRecorder { now }).start("owner", setOf("session"), flags, 1000, 100)
        }.code)
        assertEquals("UNSUPPORTED_FLAG", assertThrows(DiagnosticError::class.java) {
            DiagnosticRecorder { now }.startAdmittedReceiver(91, flags, now + 1_000_000_000L, 100, owner)
        }.code)

        val id = recorder.startLiveSummary("receiver", 91, 60_000, owner).getString("captureId")
        recorder.setLiveTrackApplicability(id, "enabled", "disabled")
        repeat(8) {
            recorder.video("receiver", 91, 1, DiagnosticVideoStage.RELEASED, it.toLong())
            assertNull(recorder.videoTiming(91, 1))
        }
        val field = DiagnosticRecorder::class.java.getDeclaredField("capture").apply { isAccessible = true }
        val capture = field.get(recorder) as DiagnosticRecorder.Capture
        assertNull(capture.videoTiming.get())
        recorder.prepareLiveSummaryStop(id)
        recorder.end(id)
        val records = recorder.fetch(id, 0, 32).getJSONArray("records")
        assertTrue((0 until records.length()).any { records.getJSONObject(it).optString("kind") == "LIVE_SUMMARY" })
        assertFalse(records.toString().contains("video_frame_timing"))
    }
}
