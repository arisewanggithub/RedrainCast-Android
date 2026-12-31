package dev.redrain.cast.diagnostics

import dev.redrain.cast.BuildConfig
import org.junit.Assert.*
import org.junit.Test

class ReleaseTelemetryTest {
    @Test fun releaseRetainsPassiveEvidenceButNotRemoteDiagnostics() {
        assertFalse(BuildConfig.DEBUG)
        for (name in listOf(
            "dev.redrain.cast.diagnostics.DiagnosticRecorder",
            "dev.redrain.cast.diagnostics.DiagnosticListener",
            "dev.redrain.cast.diagnostics.LiveUdpRuntime",
            "dev.redrain.cast.diagnostics.ReceiverLiveDiagnosticBridge",
            "dev.screencopy.sender.DiagnosticProxyClient",
            "dev.screencopy.sender.SenderDiagnosticTail",
            "org.screencopy.receiver.net.ReceiverDiagnosticTail",
            "org.screencopy.receiver.net.ReceiverVideoIsolation",
            "org.screencopy.receiver.net.ReceiverAudioIsolation"
        )) {
            assertThrows(ClassNotFoundException::class.java) { Class.forName(name) }
        }

        val session = 91L
        val receiver = ReceiverTelemetrySession({ true })
        TelemetryRegistry.beginReceiver(session, receiver)
        try {
            val operation = PassiveObservations.operation("receiver", session)
            assertTrue(operation > 0)
            PassiveObservations.observe("receiver", session, DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.BEGIN,
                2, 0, operation, point = DiagnosticPoint.READ)
            val final = checkNotNull(receiver.requestFinal(true, System.nanoTime() + 1_000_000_000L))
            val batch = SessionTelemetryProtocol.parse(final.payload, "receiver")
            assertTrue(batch.state.any { it.kind == DiagnosticKind.AUDIO_TRANSPORT.ordinal + 1 &&
                it.stage == DiagnosticStage.BEGIN.ordinal && it.detail[4] == operation })
        } finally {
            TelemetryRegistry.end("receiver", receiver)
            receiver.requestFinal(false, System.nanoTime())
        }
    }
}
