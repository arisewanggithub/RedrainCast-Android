package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import dev.redrain.cast.diagnostics.CausalEvidence
import dev.redrain.cast.diagnostics.SenderLiveDiagnosticBridge
import dev.redrain.cast.diagnostics.DiagnosticError
import dev.redrain.cast.diagnostics.DiagnosticProtocol
import dev.redrain.cast.diagnostics.DiagnosticRecorder
import dev.redrain.cast.diagnostics.LiveTrackApplicability
import dev.redrain.cast.diagnostics.SenderTelemetrySession
import dev.redrain.cast.diagnostics.TelemetryRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.*
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ReceiverV4IsolationTest {
    @Test fun unsupportedCutAndNormalDoNotInventRestorationProof() {
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30), PlaybackClock(), { _, _ -> },
            Decoder(LinkedBlockingQueue()))
        val controller = ReceiverVideoIsolation(484, { true }, { player }, { it === player },
            cutSupported = { false }, v4Handoff = true)
        fun command(sequence: Int, cut: String) = JSONObject().put("session", "484")
            .put("sequence", sequence.toString()).put("track", 1).put("cut", cut)
        try {
            assertEquals("NORMAL", controller.passiveStatus().first.getString("mode"))
            assertTrue(controller.status().getBoolean("normalOutputReady"))
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            assertEquals("unsupported", controller.setMode(command(1, "QUEUE_DROP")).getString("status"))
            controller.setMode(command(2, "NORMAL"))
            assertEquals("NORMAL", controller.status().getString("effectiveMode"))
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            assertFalse(controller.passiveStatus().first.getBoolean("normalRecoveryConfirmed"))
        } finally { player.close() }
    }

    @Test fun pendingVideoCutCannotBeEvadedByUnsupportedVideoOrAudioCommand() {
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30), PlaybackClock(), { _, _ -> },
            Decoder(LinkedBlockingQueue()))
        val video = ReceiverVideoIsolation(483, { true }, { player }, { it === player },
            v4Handoff = true)
        val audioCalls = AtomicLong()
        val coordinator = ReceiverIsolationCoordinator(483, { true },
            setVideo = { command, expected -> video.setMode(command, expected) }, videoStatus = video::status, restoreVideo = video::restore,
            setAudio = { _, _ -> audioCalls.incrementAndGet(); JSONObject().put("status", "accepted") },
            audioStatus = { JSONObject() }, restoreAudio = {},
            videoOutcome = video::experimentOutcome, audioOutcome = { IsolationExperimentOutcome.OUTSTANDING })
        fun command(sequence: Int, track: Int, cut: String) = JSONObject().put("session", "483")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        try {
            assertEquals("accepted", coordinator.setMode(command(1, 1, "QUEUE_DROP")).getString("status"))
            assertEquals("BUSY", coordinator.setMode(command(2, 1, "INVALID")).getString("code"))
            assertEquals("BUSY", coordinator.setMode(command(2, 2, "QUEUE_DROP")).getString("code"))
            assertEquals(0L, audioCalls.get())
            assertEquals(1L, coordinator.passiveStatus().first.experiment)
            video.v4OwnerRetired(player)
            video.v4RetirementFailed(player)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, video.experimentOutcome(1))
            assertEquals("BUSY", coordinator.setMode(command(2, 2, "QUEUE_DROP")).getString("code"))
            assertEquals("BUSY", coordinator.setMode(command(2, 1, "INVALID")).getString("code"))
        } finally { player.close() }
    }

    @Test fun preApplyVideoFailureReleasesOnlyItsOwnExperiment() {
        val video = ReceiverVideoIsolation(486, { true }, { null }, { false }, v4Handoff = true)
        val coordinator = ReceiverIsolationCoordinator(486, { true },
            setVideo = { command, expected -> video.setMode(command, expected) }, videoStatus = video::status, restoreVideo = video::restore,
            setAudio = { _, _ -> JSONObject().put("status", "accepted") }, audioStatus = { JSONObject() },
            restoreAudio = {}, videoOutcome = video::experimentOutcome,
            audioOutcome = { IsolationExperimentOutcome.OUTSTANDING })
        fun command(sequence: Int, track: Int, cut: String) = JSONObject().put("session", "486")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        assertEquals("accepted", coordinator.setMode(command(1, 1, "QUEUE_DROP")).getString("status"))
        assertEquals(IsolationExperimentOutcome.NEVER_APPLIED, video.experimentOutcome(1))
        assertFalse(video.status().getBoolean("normalRecoveryConfirmed"))
        assertEquals("unsupported", coordinator.setMode(command(2, 1, "INVALID")).getString("status"))
        assertEquals(IsolationExperimentOutcome.NEVER_APPLIED, video.experimentOutcome(1))
        assertEquals("accepted", coordinator.setMode(command(3, 2, "QUEUE_DROP")).getString("status"))
    }

    @Test fun preApplyAudioFailureReleasesVideoWithoutRestorationProof() {
        val audio = ReceiverAudioIsolation(487, { true }, { null }, { _, _ -> false },
            epoch = { 1 }, supported = { true }, normalReady = { true },
            recover = { _, _, _ -> false }, recovered = { _, _ -> false }, v4Handoff = false)
        val coordinator = ReceiverIsolationCoordinator(487, { true },
            setVideo = { _, _ -> JSONObject().put("status", "accepted") }, videoStatus = { JSONObject() },
            restoreVideo = {}, setAudio = { command, expected -> audio.setMode(command, expected) }, audioStatus = audio::status,
            restoreAudio = audio::restore, videoOutcome = { IsolationExperimentOutcome.OUTSTANDING },
            audioOutcome = audio::experimentOutcome)
        fun command(sequence: Int, track: Int, cut: String) = JSONObject().put("session", "487")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        assertEquals("accepted", coordinator.setMode(command(1, 2, "QUEUE_DROP")).getString("status"))
        assertEquals(IsolationExperimentOutcome.NEVER_APPLIED, audio.experimentOutcome(1))
        assertFalse(audio.status().getBoolean("normalRecoveryConfirmed"))
        assertEquals("accepted", coordinator.setMode(command(2, 1, "QUEUE_DROP")).getString("status"))
    }

    @Test fun cancelledVideoCutTokenCannotReleaseLaterClaimedFailure() {
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30), PlaybackClock(), { _, _ -> },
            Decoder(LinkedBlockingQueue()))
        val video = ReceiverVideoIsolation(488, { true }, { player }, { it === player }, v4Handoff = true)
        val coordinator = ReceiverIsolationCoordinator(488, { true },
            setVideo = { command, expected -> video.setMode(command, expected) }, videoStatus = video::status, restoreVideo = video::restore,
            setAudio = { _, _ -> JSONObject().put("status", "accepted") }, audioStatus = { JSONObject() },
            restoreAudio = {}, videoOutcome = video::experimentOutcome,
            audioOutcome = { IsolationExperimentOutcome.OUTSTANDING })
        fun command(sequence: Int, track: Int, cut: String) = JSONObject().put("session", "488")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        try {
            coordinator.setMode(command(1, 1, "QUEUE_DROP"))
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.NORMAL, { true },
                replacePending = true, order = 2, applied = {}))
            assertEquals(IsolationExperimentOutcome.NEVER_APPLIED, video.experimentOutcome(1))
            assertEquals("accepted", coordinator.setMode(command(2, 1, "QUEUE_DROP")).getString("status"))
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, video.experimentOutcome(1))
            val claim = video.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
                VideoPlayer::class.java, java.lang.Long::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
            assertEquals(true, claim.invoke(video, 2L, player, player.generation, false))
            val applied = video.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
                String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
            applied.invoke(video, 2L, "QUEUE_DROP", false)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, video.experimentOutcome(2))
            assertEquals("BUSY", coordinator.setMode(command(3, 2, "QUEUE_DROP")).getString("code"))
            assertEquals("unsupported", coordinator.setMode(command(3, 1, "QUEUE_DROP")).getString("status"))
            assertEquals("unsupported", coordinator.setMode(command(3, 1, "QUEUE_DROP")).getString("status"))
            assertEquals(2L, coordinator.passiveStatus().first.experiment)
            assertEquals("BUSY", coordinator.setMode(command(4, 2, "QUEUE_DROP")).getString("code"))
        } finally { player.close() }
    }

    @Test fun cancelledAudioCutTokenCannotReleaseLaterClaimedFailure() {
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { _, _ -> }, { AudibleOutput(LinkedBlockingQueue()) }).apply { diagnosticGeneration = 1 }
        val audio = ReceiverAudioIsolation(490, { true }, { player }, { worker, _ -> worker === player },
            epoch = { 1 }, supported = { true }, normalReady = { true },
            recover = { _, _, _ -> false }, recovered = { _, _ -> false })
        val coordinator = ReceiverIsolationCoordinator(490, { true },
            setVideo = { _, _ -> JSONObject().put("status", "accepted") }, videoStatus = { JSONObject() },
            restoreVideo = {}, setAudio = { command, expected -> audio.setMode(command, expected) }, audioStatus = audio::status,
            restoreAudio = audio::restore, videoOutcome = { IsolationExperimentOutcome.OUTSTANDING },
            audioOutcome = audio::experimentOutcome)
        fun command(sequence: Int, track: Int, cut: String) = JSONObject().put("session", "490")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        try {
            coordinator.setMode(command(1, 2, "QUEUE_DROP"))
            assertTrue(player.requestIsolationMode(AudioPlayer.IsolationMode.NORMAL, { true }, 2, {}))
            assertEquals(IsolationExperimentOutcome.NEVER_APPLIED, audio.experimentOutcome(1))
            assertEquals("accepted", coordinator.setMode(command(2, 2, "QUEUE_DROP")).getString("status"))
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, audio.experimentOutcome(1))
            val claim = audio.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
                AudioPlayer::class.java, java.lang.Long.TYPE, java.lang.Long.TYPE,
                java.lang.Boolean.TYPE).apply { isAccessible = true }
            assertEquals(true, claim.invoke(audio, 2L, player, 1L, 1L, false))
            val applied = audio.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
                String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
            applied.invoke(audio, 2L, "QUEUE_DROP", false)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, audio.experimentOutcome(2))
            assertEquals("BUSY", coordinator.setMode(command(3, 1, "QUEUE_DROP")).getString("code"))
            assertEquals("unsupported", coordinator.setMode(command(3, 2, "QUEUE_DROP")).getString("status"))
            assertEquals("unsupported", coordinator.setMode(command(3, 2, "QUEUE_DROP")).getString("status"))
            assertEquals(2L, coordinator.passiveStatus().first.experiment)
            assertEquals("BUSY", coordinator.setMode(command(4, 1, "QUEUE_DROP")).getString("code"))
        } finally { player.close() }
    }

    @Test fun legacyDirectVideoRestoreBindsProofToItsWorkerAndExperiment() {
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30), PlaybackClock(), { _, _ -> },
            Decoder(LinkedBlockingQueue()))
        val owner = AtomicReference<VideoPlayer?>(player)
        val video = ReceiverVideoIsolation(489, { true }, { owner.get() }, { it === owner.get() })
        fun command(sequence: Int, cut: String) = JSONObject().put("session", "489")
            .put("sequence", sequence.toString()).put("track", 1).put("cut", cut)
        val claim = video.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
            VideoPlayer::class.java, java.lang.Long::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        val applied = video.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
            String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        try {
            video.setMode(command(1, "DECODE_DROP"))
            assertEquals(true, claim.invoke(video, 1L, player, player.generation, false))
            applied.invoke(video, 1L, "DECODE_DROP", true)
            video.setMode(command(2, "NORMAL"))
            assertEquals(true, claim.invoke(video, 2L, player, player.generation, true))
            applied.invoke(video, 1L, "NORMAL", true)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, video.experimentOutcome(1))
            applied.invoke(video, 2L, "NORMAL", true)
            assertEquals(IsolationExperimentOutcome.RESTORED, video.experimentOutcome(1))
            assertTrue(video.status().getBoolean("normalRecoveryConfirmed"))
            owner.set(null)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, video.experimentOutcome(1))
            assertFalse(video.status().getBoolean("normalRecoveryConfirmed"))
        } finally { player.close() }
    }

    @Test fun timedOutLegacyDirectAudioRestoresOnlyForCurrentClaimedOwner() {
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { _, _ -> }, { AudibleOutput(LinkedBlockingQueue()) }).apply { diagnosticGeneration = 1 }
        val owner = AtomicReference<AudioPlayer?>(player)
        val audio = ReceiverAudioIsolation(491, { true }, { owner.get() }, { worker, _ -> worker === owner.get() },
            epoch = { 1 }, supported = { true }, normalReady = { true },
            recover = { _, _, _ -> false }, recovered = { _, _ -> false })
        fun command(sequence: Int, cut: String) = JSONObject().put("session", "491")
            .put("sequence", sequence.toString()).put("track", 2).put("cut", cut)
        val claim = audio.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
            AudioPlayer::class.java, java.lang.Long.TYPE, java.lang.Long.TYPE,
            java.lang.Boolean.TYPE).apply { isAccessible = true }
        val applied = audio.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
            String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        val timeout = audio.javaClass.getDeclaredMethod("transitionTimedOut", java.lang.Long.TYPE)
            .apply { isAccessible = true }
        try {
            audio.setMode(command(1, "QUEUE_DROP"))
            assertEquals(true, claim.invoke(audio, 1L, player, 1L, 1L, false))
            applied.invoke(audio, 1L, "QUEUE_DROP", true)
            audio.restore(1)
            timeout.invoke(audio, 2L)
            assertEquals("BLOCKED", audio.status().getString("state"))
            assertEquals(true, claim.invoke(audio, 2L, player, 1L, 1L, true))
            applied.invoke(audio, 1L, "NORMAL", true)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, audio.experimentOutcome(1))
            applied.invoke(audio, 2L, "NORMAL", true)
            assertEquals("BLOCKED", audio.status().getString("state"))
            assertTrue(audio.status().getBoolean("normalRecoveryConfirmed"))
            assertEquals(IsolationExperimentOutcome.RESTORED, audio.experimentOutcome(1))
            owner.set(null)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, audio.experimentOutcome(1))
            assertFalse(audio.status().getBoolean("normalRecoveryConfirmed"))
        } finally { player.close() }
    }

    @Test fun retiredLegacyOwnersCannotConfirmLateDirectCallbacks() {
        val videoPlayer = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30), PlaybackClock(), { _, _ -> },
            Decoder(LinkedBlockingQueue()))
        val audioPlayer = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { _, _ -> }, { AudibleOutput(LinkedBlockingQueue()) }).apply { diagnosticGeneration = 1 }
        val videoOwner = AtomicReference<VideoPlayer?>(videoPlayer)
        val audioOwner = AtomicReference<AudioPlayer?>(audioPlayer)
        val video = ReceiverVideoIsolation(494, { true }, { videoOwner.get() }, { it === videoOwner.get() })
        val audio = ReceiverAudioIsolation(495, { true }, { audioOwner.get() }, { worker, _ -> worker === audioOwner.get() },
            epoch = { 1 }, supported = { true }, normalReady = { true },
            recover = { _, _, _ -> false }, recovered = { _, _ -> false })
        fun command(session: Int, sequence: Int, track: Int, cut: String) = JSONObject()
            .put("session", session.toString()).put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        val videoClaim = video.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
            VideoPlayer::class.java, java.lang.Long::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        val audioClaim = audio.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
            AudioPlayer::class.java, java.lang.Long.TYPE, java.lang.Long.TYPE, java.lang.Boolean.TYPE)
            .apply { isAccessible = true }
        val videoApplied = video.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
            String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        val audioApplied = audio.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
            String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        try {
            video.setMode(command(494, 1, 1, "DECODE_DROP"))
            assertEquals(true, videoClaim.invoke(video, 1L, videoPlayer, videoPlayer.generation, false))
            videoApplied.invoke(video, 1L, "DECODE_DROP", true)
            video.restore(1)
            assertEquals(true, videoClaim.invoke(video, 2L, videoPlayer, videoPlayer.generation, true))
            videoOwner.set(null)
            videoApplied.invoke(video, 2L, "NORMAL", true)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, video.experimentOutcome(1))
            assertFalse(video.status().getBoolean("normalRecoveryConfirmed"))

            audio.setMode(command(495, 1, 2, "QUEUE_DROP"))
            assertEquals(true, audioClaim.invoke(audio, 1L, audioPlayer, 1L, 1L, false))
            audioApplied.invoke(audio, 1L, "QUEUE_DROP", true)
            audio.restore(1)
            assertEquals(true, audioClaim.invoke(audio, 2L, audioPlayer, 1L, 1L, true))
            audioOwner.set(null)
            audioApplied.invoke(audio, 2L, "NORMAL", true)
            assertEquals(IsolationExperimentOutcome.OUTSTANDING, audio.experimentOutcome(1))
            assertFalse(audio.status().getBoolean("normalRecoveryConfirmed"))
        } finally {
            videoPlayer.close()
            audioPlayer.close()
        }
    }

    @Test fun timedOutVideoRestorationRejectsUnsupportedCutWithoutLosingObligation() {
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30), PlaybackClock(), { _, _ -> },
            Decoder(LinkedBlockingQueue()))
        val video = ReceiverVideoIsolation(493, { true }, { player }, { it === player }, v4Handoff = true)
        val coordinator = ReceiverIsolationCoordinator(493, { true },
            setVideo = { command, expected -> video.setMode(command, expected) }, videoStatus = video::status,
            restoreVideo = video::restore, setAudio = { _, _ -> JSONObject().put("status", "accepted") },
            audioStatus = { JSONObject() }, restoreAudio = {}, videoOutcome = video::experimentOutcome,
            audioOutcome = { IsolationExperimentOutcome.OUTSTANDING })
        fun command(sequence: Int, track: Int, cut: String) = JSONObject().put("session", "493")
            .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
        val claim = video.javaClass.getDeclaredMethod("requestCurrent", java.lang.Long.TYPE,
            VideoPlayer::class.java, java.lang.Long::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        val applied = video.javaClass.getDeclaredMethod("transitionApplied", java.lang.Long.TYPE,
            String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        try {
            coordinator.setMode(command(1, 1, "DECODE_DROP"))
            assertEquals(true, claim.invoke(video, 1L, player, player.generation, false))
            applied.invoke(video, 1L, "DECODE_DROP", true)
            coordinator.restore(1, 1)
            val timeout = video.javaClass.getDeclaredMethod("transitionTimedOut", java.lang.Long.TYPE)
                .apply { isAccessible = true }
            timeout.invoke(video, 2L)
            assertEquals("BUSY", coordinator.setMode(command(2, 1, "INVALID")).getString("code"))
            assertEquals("BUSY", coordinator.setMode(command(2, 2, "QUEUE_DROP")).getString("code"))
            assertEquals(2L, video.v4ProofEpoch())
            assertEquals(1L, coordinator.passiveStatus().first.experiment)
        } finally { player.close() }
    }

    @Test(timeout = 5000) fun inspectionPublishesMonotonicImmutableFencedSnapshots() {
        val source = AtomicReference("first")
        val samples = AtomicLong()
        val emitted = LinkedBlockingQueue<Long>()
        val publisher = IsolationInspectionPublication(sample = {
            samples.incrementAndGet()
            val selected = source.get()
            val tracks = JSONArray().put(JSONObject().put("leaseDeadlineNs", (System.nanoTime() - 1).toString())
                .put("leaseRemainingMs", "1"))
                .put(JSONObject().put("leaseDeadlineNs", JSONObject.NULL))
            JSONObject().put("source", selected).put("tracks", tracks).put("experiment", JSONObject.NULL) to
                { source.get() == selected }
        }, onPublished = { emitted.offer(it); Unit })
        try {
            publisher.start()
            assertEquals(1L, checkNotNull(emitted.poll(2, TimeUnit.SECONDS)))
            val first = checkNotNull(publisher.read())
            assertEquals("1", first.first.getString("revision"))
            assertEquals("first", first.first.getString("source"))
            assertEquals("0", first.first.getJSONArray("tracks").getJSONObject(0).getString("leaseRemainingMs"))
            first.first.put("source", "modified")
            assertEquals("first", checkNotNull(publisher.read()).first.getString("source"))
            assertEquals(1L, samples.get())
            source.set("second")
            assertFalse(first.second())
            publisher.changed()
            assertEquals(2L, checkNotNull(emitted.poll(2, TimeUnit.SECONDS)))
            assertEquals("2", checkNotNull(publisher.read()).first.getString("revision"))
            assertEquals("second", checkNotNull(publisher.read()).first.getString("source"))
        } finally {
            publisher.close()
        }
        assertNull(publisher.read())
    }

    @Test(timeout = 5000) fun protocolDispatchesPassiveInspectionWithoutCaptureOrArm() {
        val recorder = DiagnosticRecorder()
        val sent = LinkedBlockingQueue<JSONObject>()
        val feature = OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT
        val telemetry = SenderTelemetrySession(true, {})
        telemetry.configureLiveDiagnostics({ sent.offer(it); Unit }, LiveTrackApplicability("enabled", "enabled"),
            optionalFeatures = { setOf(feature) }, queues = { null })
        TelemetryRegistry.beginSender(485, telemetry)
        val protocol = DiagnosticProtocol(recorder)
        fun request(id: String, op: String): JSONObject = protocol.handle(
            JSONObject().put("v", 2).put("id", id).put("op", op).put("args", JSONObject())
                .toString().toByteArray(Charsets.UTF_8))
        try {
            val hello = request("hello", "HELLO")
            assertTrue(hello.getBoolean("ok"))
            assertEquals(1, hello.getJSONObject("result").getInt("liveIsolationInspection"))
            val inspect = request("inspect", "LIVE_ISOLATION_INSPECT")
            assertTrue(inspect.toString(), inspect.getBoolean("ok"))
            assertEquals("pending", inspect.getJSONObject("result").getString("status"))
            assertTrue(protocol.beforeWrite(inspect))
            val wire = checkNotNull(sent.poll(2, TimeUnit.SECONDS))
            assertEquals("485", wire.getJSONObject("inspect").getString("session"))
            assertNull(recorder.captureIdentity)
            assertFalse(telemetry.liveDiagnosticsCurrent())
        } finally {
            protocol.closeLiveRecords()
            TelemetryRegistry.end("sender", telemetry)
            telemetry.finish()
        }
        assertNull("passive cleanup must not send a capture stop", sent.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test(timeout = 5000) fun passiveSenderInspectionIsSessionBoundAndDoesNotStopCapture() {
        val sent = LinkedBlockingQueue<JSONObject>()
        val features = setOf(OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT,
            OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT_PENDING)
        val now = AtomicLong()
        val bridge = SenderLiveDiagnosticBridge(486, { true }, { sent.offer(it); Unit },
            clock = { now.get() }, passive = true, acceptedFeatures = { features })
        try {
            assertEquals("pending", bridge.inspect().getString("status"))
            val request = checkNotNull(sent.poll(2, TimeUnit.SECONDS))
            assertEquals("metadata", request.getString("message"))
            assertEquals("486", request.getJSONObject("inspect").getString("session"))
            fun track(number: Int) = JSONObject().put("revision", "1").put("mode", "UNKNOWN")
                .put("targetMode", "NORMAL").put("transition", "idle").put("experimentSequence", JSONObject.NULL)
                .put("experimentCut", JSONObject.NULL)
                .put("leaseDeadlineNs", JSONObject.NULL).put("leaseRemainingMs", JSONObject.NULL)
                .put("coverage", "unknown").put("track", number).put("owner", JSONObject.NULL)
                .put("coverageEpoch", JSONObject.NULL).put("coverageRevision", "1")
                .put("normalProof", "none").put("normalProofIdentity", JSONObject.NULL)
                .put("currentProof", "none").put("currentProofIdentity", JSONObject.NULL)
                .put("normalRecoveryConfirmed", false)
                .put("eligibility", JSONObject().put("receiveDrop", "unsupported")
                    .put("queueDrop", "unsupported")
                    .put(if (number == 1) "decodeDrop" else "outputDrop", "unsupported"))
            val audio = track(2).put("codec", JSONObject.NULL).put("normalRecoveryConfirmed", false)
                .put("eligibility", JSONObject().put("receiveDrop", "unsupported")
                    .put("queueDrop", "unsupported").put("outputDrop", "unsupported"))
            val result = JSONObject().put("status", "available").put("version", 1).put("revision", "1")
                .put("session", "487").put("acceptedFeatures", JSONArray(features.toList())).put("sequence", "0")
                .put("experiment", JSONObject.NULL).put("tracks", JSONArray().put(track(1)).put(audio))
            val response = JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
                .put("run", request.getString("run")).put("requestId", request.getString("requestId"))
                .put("result", result)
            assertTrue(bridge.accept(response))
            assertEquals("INVALID_ARGUMENT", bridge.inspect().getString("code"))
            assertEquals("pending", bridge.inspect().getString("status"))
            val retry = checkNotNull(sent.poll(2, TimeUnit.SECONDS))
            response.put("requestId", retry.getString("requestId"))
                .put("result", JSONObject().put("status", "pending"))
            assertTrue(bridge.accept(response))
            assertEquals("pending", bridge.inspect().getString("status"))
            assertEquals("pending", bridge.inspect().getString("status"))
            val retryAfterPending = checkNotNull(sent.poll(2, TimeUnit.SECONDS))
            result.put("session", "486")
            response.put("requestId", retryAfterPending.getString("requestId")).put("result", result)
            val video = result.getJSONArray("tracks").getJSONObject(0)
            video.put("normalRecoveryConfirmed", true).put("normalProof", "video-complete-written")
            assertTrue(bridge.accept(response))
            assertEquals("INVALID_ARGUMENT", bridge.inspect().getString("code"))
            assertEquals("pending", bridge.inspect().getString("status"))
            val validRetry = checkNotNull(sent.poll(2, TimeUnit.SECONDS))
            response.put("requestId", validRetry.getString("requestId"))
            video.put("normalRecoveryConfirmed", false).put("normalProof", "none")
            now.set(2_999_999_999L)
            assertTrue(bridge.accept(response))
            assertEquals("486", bridge.inspect().getString("session"))
            assertEquals("pending", bridge.inspect().getString("status"))
            val lateRequest = checkNotNull(sent.poll(2, TimeUnit.SECONDS))
            response.put("requestId", lateRequest.getString("requestId"))
            now.addAndGet(3_000_000_000L)
            assertTrue(bridge.accept(response))
            try { bridge.inspect(); fail("response at the deadline must expire") }
            catch (error: DiagnosticError) { assertEquals("STATE_UNAVAILABLE", error.code) }
        } finally {
            bridge.close()
        }
        assertNull("passive close must not send a capture stop", sent.poll(200, TimeUnit.MILLISECONDS))
        val oldPeer = SenderLiveDiagnosticBridge(486, { true }, { sent.offer(it); Unit }, passive = true)
        try {
            try { oldPeer.inspect(); fail("unnegotiated inspection must fail") }
            catch (error: DiagnosticError) { assertEquals("UNSUPPORTED", error.code) }
            assertNull(sent.poll(200, TimeUnit.MILLISECONDS))
        } finally { oldPeer.close() }
    }

    @Test(timeout = 15000) fun passiveInspectionDoesNotClaimTheCaptureRun() {
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
            server.start()
            val features = setOf(OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT,
                "diagnostic.video.queueDrop.v1")
            Peer(server, 486, liveDiagnostics = true, features = features).use { peer ->
                val result = peer.waitInspection { true }
                assertEquals("available", result.getString("status"))
                assertEquals("486", result.getString("session"))
                assertEquals(features, (0 until result.getJSONArray("acceptedFeatures").length()).map {
                    result.getJSONArray("acceptedFeatures").getString(it)
                }.toSet())
                assertTrue(result.isNull("experiment"))
                assertEquals("UNKNOWN", result.getJSONArray("tracks").getJSONObject(1).getString("mode"))
                assertFalse(result.getJSONArray("tracks").getJSONObject(1).getBoolean("normalRecoveryConfirmed"))
                assertEquals("unsupported", peer.setMode(1, 1, "QUEUE_DROP").getString("status"))
                assertEquals("INVALID_ARGUMENT", peer.invalidInspection(missingMessage = true).getString("code"))
                assertEquals("INVALID_ARGUMENT", peer.invalidInspection(oversized = true).getString("code"))
                peer.ping()
            }
        }
    }

    @Test(timeout = 15000) fun audioCutFenceStopsNativeOutputAndDiscardsRawPcm() {
        val presented = LinkedBlockingQueue<Long>()
        val output = AudibleOutput(presented)
        val player = AtomicReference<AudioPlayer>()
        val applied = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        val cutInputFrames = AtomicLong(-1)
        val resamplersCreated = AtomicLong()
        val resamplersClosed = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            audioFactory = { format, clock, failed ->
                AudioPlayer(format, clock, failed, outputFactory = { output }, prepareThread = {},
                    resamplerFactory = { _, channels ->
                        resamplersCreated.incrementAndGet()
                        object : PcmResampler {
                            override val delayFrames = 0
                            override fun convert(samples: ShortArray, offsetFrames: Int, frames: Int): ShortArray {
                                val count = if (output.fenced) {
                                    cutInputFrames.set(frames.toLong())
                                    frames - 1
                                } else frames
                                return samples.copyOfRange(offsetFrames * channels, (offsetFrames + count) * channels)
                            }
                            override fun compensate(deltaFrames: Int, distanceFrames: Int) {}
                            override fun close() { resamplersClosed.incrementAndGet() }
                        }
                    }).also { player.set(it) }
            }).use { server ->
            server.start()
            Peer(server, 488).use { peer ->
                peer.lane(2, 1).use { audio ->
                    peer.ready(2, 1)
                    peer.audio(audio)
                    peer.proof(2, 1, "stream-recovery-complete")
                    assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                    val owner = checkNotNull(player.get())
                    owner.onIsolationDiscardedForTests = { discarded.countDown() }
                    assertTrue(owner.requestIsolationMode(AudioPlayer.IsolationMode.OUTPUT_DROP,
                        current = { true }, order = 1, applied = {
                            assertTrue(it)
                            applied.countDown()
                        }, fenceBeforeCut = true))
                    assertTrue(applied.await(3, TimeUnit.SECONDS))
                    assertTrue(output.fenced)
                    assertEquals(2L, resamplersCreated.get())
                    assertEquals(1L, resamplersClosed.get())
                    presented.clear()
                    peer.audio(audio)
                    assertTrue("RAW PCM must reach output disposal", discarded.await(3, TimeUnit.SECONDS))
                    val snapshot = checkNotNull(owner.isolationSnapshot())
                    assertEquals(1L, snapshot.rawPcmPreparedUnits)
                    assertTrue(cutInputFrames.get() > 1)
                    assertEquals(cutInputFrames.get() - 1, snapshot.rawPcmOutputDiscardedFrames)
                    assertEquals(0L, snapshot.codecDecodedUnits)
                    assertEquals(0L, snapshot.codecOutputDiscardedFrames)
                    peer.ping()
                    assertNull("fenced output must not receive new audio",
                        output.afterFence.poll(200, TimeUnit.MILLISECONDS))
                    peer.stop()
                }
            }
        }
    }

    @Test(timeout = 15000) fun v4ModeRejectsUnofferedCutStaleSequenceAndAudio() {
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
            server.start()
            Peer(server, 495, liveDiagnostics = true,
                features = setOf("diagnostic.video.queueDrop.v1")).use { peer ->
                assertEquals("INVALID_ARGUMENT", peer.setMode(0, 1, "QUEUE_DROP").getString("code"))
                assertEquals("unsupported", peer.setMode(1, 1, "RECEIVE_DROP").getString("status"))
                assertEquals("STALE_SEQUENCE", peer.setMode(1, 1, "DECODE_DROP").getString("code"))
                assertEquals("UNSUPPORTED", peer.setMode(2, 2, "DECODE_DROP").getString("code"))
                assertEquals("unsupported", peer.setMode(2, 1, "INVALID").getString("status"))
            }
        }
    }

    @Test(timeout = 15000) fun audioCutDiscardsNativeResamplerDelayBeforeEffective() {
        val presented = LinkedBlockingQueue<Long>()
        val first = AtomicReference<FfmpegPcmResampler>()
        val replacement = AtomicReference<FfmpegPcmResampler>()
        val player = AtomicReference<AudioPlayer>()
        val factoryFailure = AtomicReference<String>()
        val applied = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            audioFactory = { format, clock, failed ->
                try {
                    AudioPlayer(format, clock, failed, outputFactory = { AudibleOutput(presented) },
                        prepareThread = {}, resamplerFactory = { rate, channels ->
                            FfmpegPcmResampler(rate, channels).also {
                                if (first.compareAndSet(null, it)) it.compensate(1, 48000)
                                else replacement.set(it)
                            }
                        }).also { player.set(it) }
                } catch (error: IllegalStateException) {
                    val known = error.message?.takeIf {
                        it == "FFmpeg PCM resampler library could not be loaded" ||
                            it == "FFmpeg PCM resampler JNI initialization failed"
                    } ?: "redacted"
                    factoryFailure.set("${error.javaClass.simpleName}: $known")
                    throw error
                }
            }).use { server ->
            server.start()
            Peer(server, 492).use { peer ->
        peer.lane(2, 1).use { audio ->
            peer.ready(2, 1) { factoryFailure.get() ?: "none" }
            peer.audio(audio)
            peer.proof(2, 1, "stream-recovery-complete")
            assertNotNull(presented.poll(3, TimeUnit.SECONDS))
            val old = checkNotNull(first.get())
            assertTrue("native resampler must actually retain a filter tail", old.delayFrames > 0)
            assertTrue(checkNotNull(player.get()).requestIsolationMode(
                AudioPlayer.IsolationMode.QUEUE_DROP, current = { true }, order = 1,
                applied = { assertTrue(it); applied.countDown() }, fenceBeforeCut = true))
            assertTrue(applied.await(3, TimeUnit.SECONDS))
            try {
                old.delayFrames
                fail("retired native resampler remained usable")
            } catch (_: IllegalStateException) { }
            assertEquals(0, checkNotNull(replacement.get()).delayFrames)
            peer.stop()
        }
            }
        }
    }

    @Test(timeout = 25000) fun receiveDropUsesIngressAndRestoresOnNewV4Proof() = cutAndRestore("RECEIVE_DROP")
    @Test(timeout = 25000) fun queueDropUsesWorkerQueueAndRestoresOnNewV4Proof() = cutAndRestore("QUEUE_DROP")
    @Test(timeout = 25000) fun decodeDropDiscardsOutputAndRestoresOnNewV4Proof() = cutAndRestore("DECODE_DROP")
    @Test(timeout = 25000) fun decodeDropRequiresMutualKeyRequestCapability() =
        cutAndRestore("DECODE_DROP", keyRequestSupported = false)

    @Test(timeout = 25000) fun rawAudioReceiveCutRestoresOnNewLane() = audioCutAndRestore("RECEIVE_DROP")
    @Test(timeout = 25000) fun rawAudioQueueCutRestoresOnNewLane() = audioCutAndRestore("QUEUE_DROP")
    @Test(timeout = 25000) fun rawAudioOutputCutRestoresOnNewLane() = audioCutAndRestore("OUTPUT_DROP")
    @Test(timeout = 25000) fun closingCollectorRestoresAudioAndKeepsPassiveProof() =
        audioCutAndRestore("QUEUE_DROP", closeCollector = true)
    @Test(timeout = 25000) fun closingCollectorRestoresVideoAndKeepsPassiveProof() =
        cutAndRestore("QUEUE_DROP", closeCollector = true)

    @Test(timeout = 15000) fun audioCutLeaseBeginsBeforeFenceAndRetryDoesNotRenew() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val presented = LinkedBlockingQueue<Long>()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                audioFactory = { format, clock, callback ->
                    testAudioPlayer(format, clock, callback, {
                        AudibleOutput(presented, onFence = {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        })
                    })
                }).use { server ->
                server.start()
                Peer(server, 491, liveDiagnostics = true,
                    features = OptionalFeatureProtocol.DIAGNOSTIC_AUDIO_DROP_POINTS).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        val initial = peer.setMode(1, 2, "QUEUE_DROP")
                        assertEquals("accepted", initial.getString("status"))
                        val deadline = initial.getJSONObject("metrics").getString("leaseDeadlineNs")
                        assertTrue(entered.await(3, TimeUnit.SECONDS))
                        val retry = peer.setMode(1, 2, "QUEUE_DROP")
                        assertEquals(deadline, retry.getJSONObject("metrics").getString("leaseDeadlineNs"))
                        assertEquals("BUSY", peer.setMode(2, 2, "RECEIVE_DROP").getString("code"))
                        release.countDown()
                        peer.waitMode(1, "QUEUE_DROP", track = 2) {
                            it.optString("effectiveMode") == "QUEUE_DROP" && !it.optBoolean("pending")
                        }
                        peer.stop()
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 25000) fun blockedAudioIsolationRetirementCannotConfirmRestoration() =
        audioIsolationRetirementFailure(failCleanup = false)

    @Test(timeout = 25000) fun failedAudioIsolationRetirementQuarantinesOwner() =
        audioIsolationRetirementFailure(failCleanup = true)

    private fun audioIsolationRetirementFailure(failCleanup: Boolean) {
        val slotsField = ReceiverV4NativeAttempts::class.java.getDeclaredField("slots").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val slots = slotsField.get(ReceiverV4NativeAttempts.process) as
            Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>>
        val originals = slots.toList()
        originals.forEach { assertNull("test must not replace an active native owner", it.get()) }
        slots.indices.forEach { slots[it] = AtomicReference() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val presented = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                onDiscoveryDiagnostic = { if (it.contains("event=V4_NATIVE_RETIRE_FAILED")) failed.countDown() },
                audioFactory = { format, clock, callback ->
                    creates.incrementAndGet()
                    testAudioPlayer(format, clock, callback, {
                        AudibleOutput(presented) {
                            entered.countDown()
                            if (failCleanup) throw IllegalStateException("synthetic audio cleanup failure")
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                    })
                }).use { server ->
                server.start()
                Peer(server, 489, liveDiagnostics = true,
                    features = OptionalFeatureProtocol.DIAGNOSTIC_AUDIO_DROP_POINTS +
                        setOf(OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT,
                            OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT_PENDING)).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        assertEquals("accepted", peer.setMode(1, 2, "QUEUE_DROP").getString("status"))
                        peer.waitMode(1, "QUEUE_DROP", track = 2) {
                            it.optString("effectiveMode") == "QUEUE_DROP" && !it.optBoolean("pending")
                        }
                        assertEquals("accepted", peer.setMode(2, 2, "NORMAL").getString("status"))
                        assertTrue(entered.await(3, TimeUnit.SECONDS))
                        if (failCleanup) {
                            assertTrue(failed.await(4, TimeUnit.SECONDS))
                        } else {
                            val pending = peer.waitInspection {
                                it.optJSONObject("experiment")?.optString("cut") == "QUEUE_DROP" &&
                                    it.getJSONArray("tracks").getJSONObject(1).optString("transition") == "pending"
                            }.getJSONArray("tracks").getJSONObject(1)
                            assertEquals("UNKNOWN", pending.getString("mode"))
                            assertEquals("none", pending.getString("normalProof"))
                            assertFalse(pending.getBoolean("normalRecoveryConfirmed"))
                        }
                        val status = peer.waitMode(2, "NORMAL", timeoutSeconds = 8, track = 2) {
                            !it.optBoolean("pending", true) &&
                                it.optJSONObject("metrics")?.optString("state") == "BLOCKED"
                        }.getJSONObject("metrics")
                        assertFalse(status.getBoolean("normalRecoveryConfirmed"))
                        assertEquals("UNKNOWN", status.getString("effectiveMode"))
                        val inspection = peer.waitInspection {
                            it.optJSONObject("experiment")?.optString("cut") == "QUEUE_DROP" &&
                                it.getJSONArray("tracks").getJSONObject(1).optString("transition") == "blocked"
                        }
                        val audioTrack = inspection.getJSONArray("tracks").getJSONObject(1)
                        assertEquals("UNKNOWN", audioTrack.getString("mode"))
                        assertEquals("none", audioTrack.getString("normalProof"))
                        assertFalse(audioTrack.getBoolean("normalRecoveryConfirmed"))
                        assertEquals(2, inspection.getJSONObject("experiment").getInt("track"))
                        val attempt = checkNotNull(slots[1].get())
                        if (failCleanup) {
                            assertTrue(attempt.settled())
                            assertFalse(attempt.succeeded())
                            assertNotNull(attempt.cleanupFailure())
                        } else assertFalse(attempt.settled())
                        peer.lane(2, 2).use { replacement -> assertEquals(-1, replacement.inputStream.read()) }
                        assertEquals(1L, creates.get())
                        peer.ping()
                        release.countDown()
                        peer.stop()
                    }
                }
            }
        } finally {
            release.countDown()
            slots.indices.forEach { index ->
                slots[index].get()?.let { attempt ->
                    attempt.await(TimeUnit.SECONDS.toNanos(3))
                    check(attempt.settled()) { "Synthetic native owner did not settle" }
                }
                slots[index] = originals[index]
            }
        }
    }

    private fun audioCutAndRestore(cut: String, closeCollector: Boolean = false) {
        val presented = LinkedBlockingQueue<Long>()
        val retired = CountDownLatch(1)
        val output = AtomicReference<AudibleOutput>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, _ -> if (track == 2) retired.countDown() },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented).also { output.set(it) } })
            }).use { server ->
            server.start()
            Peer(server, 487, liveDiagnostics = true,
                features = OptionalFeatureProtocol.DIAGNOSTIC_AUDIO_DROP_POINTS +
                    OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT).use { peer ->
                peer.lane(2, 1).use { audio ->
                    peer.ready(2, 1)
                    peer.audio(audio)
                    val initialWritten = peer.proof(2, 1, "stream-recovery-complete")
                    assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                    val initial = peer.waitInspection {
                        it.getJSONArray("tracks").getJSONObject(1).optString("currentProof") ==
                            "complete-written"
                    }.getJSONArray("tracks").getJSONObject(1)
                    assertEquals("none", initial.getString("normalProof"))
                    assertFalse(initial.getBoolean("normalRecoveryConfirmed"))
                    assertEquals(1, initial.getJSONObject("currentProofIdentity").getInt("incarnation"))
                    assertEquals(1, initial.getJSONObject("currentProofIdentity").getInt("generation"))
                    assertEquals(initialWritten.getString("audioPtsUs"),
                        initial.getJSONObject("currentProofIdentity").getString("audioPtsUs"))
                    val oldOutput = checkNotNull(output.get())
                    assertEquals("accepted", peer.setMode(1, 2, cut).getString("status"))
                    val effective = peer.waitMode(1, cut, track = 2) {
                        it.optString("effectiveMode") == cut && !it.optBoolean("pending")
                    }
                    val leaseDeadline = effective.getJSONObject("metrics").getString("leaseDeadlineNs")
                    assertEquals(leaseDeadline, peer.setMode(1, 2, cut).getJSONObject("metrics")
                        .getString("leaseDeadlineNs"))
                    peer.audio(audio)
                    val metrics = peer.waitMode(1, cut, track = 2) {
                        val m = it.optJSONObject("metrics") ?: return@waitMode false
                        when (cut) {
                            "RECEIVE_DROP" -> m.optLong("receiveIntentionalDisposals") > 0
                            "QUEUE_DROP" -> m.optLong("queueIntentionalDisposals") > 0
                            else -> m.optLong("rawPcmOutputDiscardedFrames") > 0
                        }
                    }.getJSONObject("metrics")
                    assertEquals(when (cut) {
                        "RECEIVE_DROP" -> "audio_timing_validated_receive"
                        "QUEUE_DROP" -> "audio_timing_validated_receive_queue"
                        else -> "audio_raw_pcm_prepared_output"
                    }, metrics.getString("coverage"))
                    if (cut == "OUTPUT_DROP") assertEquals(0L, metrics.getLong("codecDecodedUnits"))
                    val expectedCoverage = when (cut) {
                        "RECEIVE_DROP" -> "audio_timing_validated_receive"
                        "QUEUE_DROP" -> "audio_timing_validated_receive_queue"
                        else -> "audio_raw_pcm_prepared_output"
                    }
                    val cutInspection = peer.waitInspection {
                        val experiment = it.optJSONObject("experiment")
                        experiment?.optString("cut") == cut &&
                            it.getJSONArray("tracks").getJSONObject(1).optString("mode") == cut &&
                            it.getJSONArray("tracks").getJSONObject(1).optString("coverage") == expectedCoverage
                    }
                    val observed = cutInspection.getJSONArray("tracks").getJSONObject(1)
                    assertEquals("none", observed.getString("normalProof"))
                    assertEquals(2, cutInspection.getJSONObject("experiment").getInt("track"))
                    assertEquals(cutInspection.getString("revision"), observed.getString("coverageRevision"))
                    assertTrue(observed.getString("coverageEpoch").toLong() > 0)
                    if (cut == "OUTPUT_DROP") {
                        assertTrue(observed.getString("rawPcmPreparedUnits").toLong() > 0)
                        assertTrue(observed.getString("rawPcmOutputDiscardedFrames").toLong() > 0)
                        assertEquals("0", observed.getString("codecDecodedUnits"))
                    }
                    assertNull(oldOutput.afterFence.poll(200, TimeUnit.MILLISECONDS))
                    if (closeCollector) peer.closeCollector()
                    else {
                        val otherCut = if (cut == "RECEIVE_DROP") "QUEUE_DROP" else "RECEIVE_DROP"
                        assertEquals("unsupported", peer.setMode(2, 2, otherCut).getString("status"))
                        assertEquals("accepted", peer.setMode(3, 2, "NORMAL").getString("status"))
                    }
                    peer.recoveryRequest(2, 1)
                    audio.close()
                    assertTrue(retired.await(3, TimeUnit.SECONDS))
                    presented.clear()
                    peer.lane(2, 2).use { replacement ->
                        peer.ready(2, 2)
                        peer.audio(replacement)
                        val restoredWritten = peer.proof(2, 2, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        if (!closeCollector) peer.waitMode(3, "NORMAL", track = 2) {
                            it.optJSONObject("metrics")?.optBoolean("normalRecoveryConfirmed") == true
                        }
                        val restored = peer.waitInspection {
                            it.getJSONArray("tracks").getJSONObject(1)
                                .optBoolean("normalRecoveryConfirmed")
                        }.getJSONArray("tracks").getJSONObject(1)
                        assertEquals("complete-written", restored.getString("normalProof"))
                        assertEquals(2, restored.getJSONObject("normalProofIdentity").getInt("incarnation"))
                        assertEquals(1, restored.getJSONObject("normalProofIdentity").getInt("generation"))
                        assertEquals(restoredWritten.getString("audioPtsUs"),
                            restored.getJSONObject("normalProofIdentity").getString("audioPtsUs"))
                        assertEquals(restored.getJSONObject("owner").getString("epoch"),
                            restored.getJSONObject("normalProofIdentity").getString("epoch"))
                        peer.stop()
                    }
                }
            }
        }
    }

    @Test(timeout = 30000) fun videoRecoveryDeadlineSendsFatalTimeoutWithAttachedLane() {
        videoRecoveryDeadlineTerminatesSession(detached = false)
    }

    @Test(timeout = 30000) fun videoRecoveryDeadlineSendsFatalTimeoutWithDetachedLane() {
        videoRecoveryDeadlineTerminatesSession(detached = true)
    }

    private fun videoRecoveryDeadlineTerminatesSession(detached: Boolean) {
        val now = AtomicLong(1_000)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            timeMilliseconds = { now.get() },
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(rendered), generation)
            }).use { server ->
            server.start()
            Peer(server, 495, liveDiagnostics = true).use { peer ->
                peer.lane(2, 1).use { audio ->
                    peer.ready(2, 1)
                    peer.audio(audio)
                    peer.proof(2, 1, "stream-recovery-complete")
                    assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                    peer.lane(1, 1).use { video ->
                        peer.ready(1, 1)
                        peer.video(video, true)
                        peer.proof(1, 1, "stream-recovery-key")
                        peer.proof(1, 1, "stream-recovery-complete")
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        assertEquals("accepted", peer.setMode(1, 1, "QUEUE_DROP").getString("status"))
                        peer.waitMode(1, "QUEUE_DROP") {
                            it.optString("effectiveMode") == "QUEUE_DROP" && !it.optBoolean("pending")
                        }
                        assertEquals("accepted", peer.setMode(2, 1, "NORMAL").getString("status"))
                        peer.recoveryRequest(1, 1)
                        if (detached) {
                            video.close()
                            assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                        }
                        now.set(10_999)
                        presented.clear()
                        peer.audio(audio)
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.ping()
                        now.set(11_000)
                        val fatal = peer.fatal()
                        assertEquals("TIMEOUT", fatal.getString("code"))
                        assertTrue(fatal.getBoolean("fatal"))
                        assertEquals(1, peer.failureCaptureGeneration())
                        assertEquals(-1, audio.inputStream.read())
                        peer.assertControlClosed()
                    }
                }
            }
        }
    }

    @Test(timeout = 30000) fun blockedIsolationRetirementCannotConfirmNormalBeforeRealRecovery() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = CountDownLatch(1)
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                v4RetiredForTests = { track, _ -> if (track == 1) retired.countDown() },
                audioFactory = { format, clock, failed ->
                    testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
                }, videoFactory = { format, clock, failed, generation ->
                    val first = creates.incrementAndGet() == 1L
                    VideoPlayer(format, clock, failed, Decoder(rendered) {
                        if (first) {
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                    }, generation)
                }).use { server ->
                server.start()
                Peer(server, 494, liveDiagnostics = true).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.lane(1, 1).use { video ->
                            peer.ready(1, 1)
                            peer.video(video, true)
                            peer.proof(1, 1, "stream-recovery-key")
                            peer.proof(1, 1, "stream-recovery-complete")
                            assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            assertEquals("accepted", peer.setMode(1, 1, "QUEUE_DROP").getString("status"))
                            peer.waitMode(1, "QUEUE_DROP") {
                                it.optString("effectiveMode") == "QUEUE_DROP" && !it.optBoolean("pending")
                            }
                            assertEquals("accepted", peer.setMode(2, 1, "NORMAL").getString("status"))
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            presented.clear()
                            peer.audio(audio)
                            assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            val blocked = peer.waitMode(2, "NORMAL", timeoutSeconds = 8) {
                                !it.optBoolean("pending", true) &&
                                    it.optJSONObject("metrics")?.optString("state") == "BLOCKED"
                            }.getJSONObject("metrics")
                            assertFalse(blocked.getBoolean("normalRecoveryConfirmed"))
                            assertEquals("UNKNOWN", blocked.getString("effectiveMode"))
                            assertEquals(1L, creates.get())
                            release.countDown()
                            peer.recoveryRequest(1, 1)
                            video.close()
                            assertTrue(retired.await(3, TimeUnit.SECONDS))
                            peer.lane(1, 2).use { replacement ->
                                peer.ready(1, 2)
                                peer.video(replacement, true)
                                peer.proof(1, 2, "stream-recovery-key")
                                peer.proof(1, 2, "stream-recovery-complete")
                                assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                                assertFalse(peer.setMode(2, 1, "NORMAL").getJSONObject("metrics")
                                    .getBoolean("normalRecoveryConfirmed"))
                                peer.stop()
                            }
                        }
                    }
                }
            }
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 25000) fun failedIsolationRetirementQuarantinesOwnerAndCannotConfirmNormal() {
        val slotsField = ReceiverV4NativeAttempts::class.java.getDeclaredField("slots").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val slots = slotsField.get(ReceiverV4NativeAttempts.process) as
            Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>>
        val originalSlots = slots.toList()
        originalSlots.forEach { assertNull("test must not replace an active native owner", it.get()) }
        slots.indices.forEach { slots[it] = AtomicReference() }
        val failed = CountDownLatch(1)
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                onDiscoveryDiagnostic = { if (it.contains("event=V4_NATIVE_RETIRE_FAILED")) failed.countDown() },
                audioFactory = { format, clock, callback ->
                    testAudioPlayer(format, clock, callback, { AudibleOutput(presented) })
                }, videoFactory = { format, clock, callback, generation ->
                    val first = creates.incrementAndGet() == 1L
                    VideoPlayer(format, clock, callback, Decoder(rendered) {
                        if (first) throw IllegalStateException("synthetic retirement failure")
                    }, generation)
                }).use { server ->
                server.start()
                Peer(server, 490, liveDiagnostics = true).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.lane(1, 1).use { video ->
                            peer.ready(1, 1)
                            peer.video(video, true)
                            peer.proof(1, 1, "stream-recovery-key")
                            peer.proof(1, 1, "stream-recovery-complete")
                            assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            assertEquals("accepted", peer.setMode(1, 1, "QUEUE_DROP").getString("status"))
                            peer.waitMode(1, "QUEUE_DROP") {
                                it.optString("effectiveMode") == "QUEUE_DROP" && !it.optBoolean("pending")
                            }
                            assertEquals("accepted", peer.setMode(2, 1, "NORMAL").getString("status"))
                            assertTrue(failed.await(4, TimeUnit.SECONDS))
                            val attempt = checkNotNull(slots[0].get())
                            assertTrue(attempt.settled())
                            assertFalse(attempt.succeeded())
                            assertNotNull(attempt.cleanupFailure())
                            val status = peer.setMode(2, 1, "NORMAL").getJSONObject("metrics")
                            assertFalse(status.getBoolean("normalRecoveryConfirmed"))
                            assertEquals("UNKNOWN", status.getString("effectiveMode"))
                            assertEquals("video native retirement failed", status.getString("failureDetail"))
                            peer.lane(1, 2).use { replacement -> assertEquals(-1, replacement.inputStream.read()) }
                            assertEquals(1L, creates.get())
                            presented.clear()
                            peer.audio(audio)
                            assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            peer.stop()
                        }
                    }
                }
            }
        } finally {
            slots.indices.forEach { index ->
                slots[index].get()?.let { attempt ->
                    attempt.await(TimeUnit.SECONDS.toNanos(3))
                    check(attempt.settled()) { "Synthetic native owner did not settle" }
                }
                slots[index] = originalSlots[index]
            }
        }
    }

    @Test(timeout = 25000) fun higherGenerationDuringCutRequiresFreshSameLaneProof() {
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val decoder = AtomicReference<Decoder>()
        val initialVideoAdmission = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            afterMediaAdmission = { if (it == 1) initialVideoAdmission.countDown() },
            audioFactory = { format, clock, callback ->
                testAudioPlayer(format, clock, callback, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, callback, generation ->
                VideoPlayer(format, clock, callback, Decoder(rendered).also { decoder.set(it) }, generation)
            }).use { server ->
            server.start()
            Peer(server, 489, liveDiagnostics = true).use { peer ->
                peer.lane(2, 1).use { audio ->
                    peer.ready(2, 1)
                    peer.audio(audio)
                    peer.proof(2, 1, "stream-recovery-complete")
                    assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                    peer.lane(1, 1).use { video ->
                        peer.ready(1, 1)
                        peer.video(video, true)
                        peer.proof(1, 1, "stream-recovery-key")
                        peer.proof(1, 1, "stream-recovery-complete")
                        val oldPts = checkNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        peer.ping()
                        val oldDecoder = checkNotNull(decoder.get())
                        assertEquals("accepted", peer.setMode(1, 1, "DECODE_DROP").getString("status"))
                        val offeredKeys = AtomicLong()
                        peer.waitMode(1, "DECODE_DROP", progress = {
                            if (offeredKeys.getAndIncrement() < 3) peer.video(video, true)
                        }) {
                            it.optString("effectiveMode") == "DECODE_DROP" && !it.optBoolean("pending")
                        }
                        peer.configureVideo(video, 1, 2)
                        peer.ready(1, 1)
                        oldDecoder.renderedCallback(oldPts)
                        assertFalse(peer.setMode(1, 1, "DECODE_DROP").getJSONObject("metrics")
                            .getBoolean("normalRecoveryConfirmed"))
                        peer.video(video, true, generation = 2)
                        peer.proof(1, 1, "stream-recovery-key")
                        peer.proof(1, 1, "stream-recovery-complete")
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        assertTrue("initial video admission must settle before cut entry",
                            initialVideoAdmission.await(3, TimeUnit.SECONDS))
                        peer.waitMode(1, "DECODE_DROP") {
                            it.optJSONObject("metrics")?.optBoolean("normalRecoveryConfirmed") == true
                        }
                        presented.clear()
                        peer.audio(audio)
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.stop()
                    }
                }
            }
        }
    }

    private fun cutAndRestore(cut: String, closeCollector: Boolean = false, keyRequestSupported: Boolean = true) {
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val decoder = AtomicReference<Decoder>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(rendered).also { decoder.set(it) }, generation)
            }).use { server ->
            server.start()
            Peer(server, 499, liveDiagnostics = true,
                features = OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS +
                    OptionalFeatureProtocol.DIAGNOSTIC_AUDIO_DROP_POINTS +
                    setOf(OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT,
                        OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT_PENDING) +
                    if (keyRequestSupported) setOf(OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_KEY_REQUEST)
                    else emptySet()).use { peer ->
                peer.lane(2, 1).use { audio ->
                    peer.ready(2, 1)
                    peer.audio(audio)
                    peer.proof(2, 1, "stream-recovery-complete")
                    assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                    peer.lane(1, 1).use { video ->
                        peer.ready(1, 1)
                        peer.video(video, true)
                        peer.proof(1, 1, "stream-recovery-key")
                        peer.proof(1, 1, "stream-recovery-complete")
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        peer.ping()
                        if (!keyRequestSupported) {
                            assertEquals("unsupported", peer.setMode(1, 1, cut).getString("status"))
                            val inspection = peer.waitInspection { result ->
                                result.getJSONArray("tracks").getJSONObject(0)
                                    .getJSONObject("eligibility").getString("decodeDrop") == "unsupported"
                            }
                            assertEquals("NORMAL", inspection.getJSONArray("tracks").getJSONObject(0).getString("mode"))
                            peer.stop()
                            return
                        }
                        assertEquals("UNSUPPORTED", peer.setMode(1, 2, "DECODE_DROP").getString("code"))
                        val activationKeys = AtomicLong()
                        peer.keyFrameRequest = {
                            activationKeys.incrementAndGet()
                            peer.video(video, true)
                        }
                        assertEquals("accepted", peer.setMode(1, 1, cut).getString("status"))
                        peer.waitMode(1, cut) { it.optString("effectiveMode") == cut && !it.optBoolean("pending") }
                        assertEquals(if (cut == "DECODE_DROP") 1L else 0L, activationKeys.get())
                        rendered.clear()
                        presented.clear()
                        peer.audio(audio)
                        assertNotNull("audio must continue during video isolation", presented.poll(3, TimeUnit.SECONDS))
                        val oldDecoder = checkNotNull(decoder.get())
                        val inputs = oldDecoder.inputs.get()
                        val offered = AtomicLong()
                        val metrics = peer.waitMode(1, cut, progress = {
                            if (offered.getAndIncrement() < 3) peer.video(video, false)
                        }) {
                            val snapshot = it.optJSONObject("metrics") ?: return@waitMode false
                            when (cut) {
                                "RECEIVE_DROP" -> snapshot.optLong("receiveIntentionalDisposals", 0) > 0
                                "QUEUE_DROP" -> snapshot.optLong("queueIntentionalDisposals", 0) > 0
                                else -> snapshot.optLong("intentionalDiscards", 0) > 0 &&
                                    snapshot.optLong("nonRenderReleaseSuccesses", 0) > 0
                            }
                        }.getJSONObject("metrics")
                        if (cut == "RECEIVE_DROP") assertEquals(0L, metrics.getLong("queueAdmissions"))
                        if (cut != "DECODE_DROP") assertEquals(inputs, oldDecoder.inputs.get())
                        assertEquals(metrics.toString(), when (cut) {
                            "RECEIVE_DROP" -> "video_validated_receive"
                            "QUEUE_DROP" -> "video_validated_receive_queue"
                            else -> "video_decode_input_output"
                        }, metrics.getString("coverage"))
                        assertNull("isolated video must not render", rendered.poll(200, TimeUnit.MILLISECONDS))
                        if (closeCollector) peer.closeCollector()
                        else assertEquals("accepted", peer.setMode(2, 1, "NORMAL").getString("status"))
                        peer.recoveryRequest(1, 1)
                        video.close()
                        peer.lane(1, 2).use { replacement ->
                            peer.ready(1, 2)
                            peer.video(replacement, true)
                            peer.proof(1, 2, "stream-recovery-key")
                            peer.proof(1, 2, "stream-recovery-complete")
                            assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                            if (!closeCollector) peer.waitMode(2, "NORMAL") {
                                it.optJSONObject("metrics")?.optBoolean("normalRecoveryConfirmed") == true
                            }
                            peer.waitInspection {
                                it.getJSONArray("tracks").getJSONObject(0).optBoolean("normalRecoveryConfirmed")
                            }
                            if (!closeCollector) {
                                assertEquals("unsupported", peer.setMode(3, 1, "INVALID").getString("status"))
                                assertFalse(peer.setMode(4, 1, "NORMAL").getJSONObject("metrics")
                                    .getBoolean("normalRecoveryConfirmed"))
                                assertEquals("accepted", peer.setMode(5, 2, "QUEUE_DROP").getString("status"))
                            }
                        }
                        peer.stop()
                    }
                }
            }
        }
    }

    @Test(timeout = 25000) fun videoConstructorExpiryKeepsAudioPresentedAndAllowsRetry() {
        val now = AtomicLong(1000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            timeMilliseconds = { now.get() },
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                if (creates.incrementAndGet() == 1L) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                VideoPlayer(format, clock, failed, Decoder(rendered), generation)
            }).use { server ->
            try {
                server.start()
                Peer(server, 496).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.lane(1, 1).use { video ->
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            now.addAndGet(11_000)
                            assertEquals(-1, video.inputStream.read())
                            presented.clear()
                            peer.audio(audio)
                            assertNotNull("audio did not continue presenting", presented.poll(3, TimeUnit.SECONDS))
                            peer.lane(1, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            release.countDown()
                            assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                            peer.lane(1, 3).use { replacement ->
                                peer.ready(1, 3)
                                peer.video(replacement, true)
                                peer.proof(1, 3, "stream-recovery-key")
                                peer.proof(1, 3, "stream-recovery-complete")
                                assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                                peer.stop()
                            }
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 25000) fun blockedVideoCleanupKeepsAudioAndControlLiveUntilRetry() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                val first = creates.incrementAndGet() == 1L
                VideoPlayer(format, clock, failed, Decoder(rendered) {
                    if (first) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }, generation)
            }).use { server ->
            try {
                server.start()
                Peer(server, 497).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.lane(1, 1).use { video ->
                            peer.ready(1, 1)
                            peer.video(video, true)
                            peer.proof(1, 1, "stream-recovery-key")
                            peer.proof(1, 1, "stream-recovery-complete")
                            assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                            video.close()
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            peer.lane(1, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            presented.clear()
                            peer.audio(audio)
                            assertNotNull("audio did not continue presenting", presented.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            release.countDown()
                            assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                            peer.lane(1, 3).use { replacement ->
                                peer.ready(1, 3)
                                peer.video(replacement, true)
                                peer.proof(1, 3, "stream-recovery-key")
                                peer.proof(1, 3, "stream-recovery-complete")
                                peer.stop()
                            }
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 25000) fun blockedAudioCleanupKeepsVideoLiveAndDefersSessionRelease() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            acquireSession = { AutoCloseable { sessionClosed.countDown() } },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, {
                    AudibleOutput(presented) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                })
            }, videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(rendered), generation)
            }).use { server ->
            try {
                server.start()
                Peer(server, 498).use { peer ->
                    peer.lane(1, 1).use { video ->
                        peer.ready(1, 1)
                        peer.video(video, true)
                        peer.proof(1, 1, "stream-recovery-key")
                        peer.proof(1, 1, "stream-recovery-complete")
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        peer.lane(2, 1).use { audio ->
                            peer.ready(2, 1)
                            peer.audio(audio)
                            peer.proof(2, 1, "stream-recovery-complete")
                            assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                            audio.close()
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            peer.lane(2, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            peer.video(video, false)
                            assertNotNull("video did not continue rendering", rendered.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            peer.stop()
                            assertEquals("session ownership must outlive blocked cleanup", 1L, sessionClosed.count)
                            release.countDown()
                            assertTrue(sessionClosed.await(4, TimeUnit.SECONDS))
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    private class Peer(server: ReceiverServer, private val session: Long,
                       liveDiagnostics: Boolean = false,
                       features: Set<String> = OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS +
                           OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_KEY_REQUEST) : AutoCloseable {
        private val control = Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 5000 }
        private val recoveryRequests = ArrayDeque<Message>()
        private val telemetry = mutableListOf<SessionTelemetryProtocol.Batch>()
        var keyFrameRequest: (() -> Unit)? = null
        private val token: String
        init {
            val hello = JSONObject().put("role", "sender")
                .put("versions", JSONArray().put(4)).put("name", "test")
                .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
                .put("videoClockVersion", 1)
                .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())
            if (liveDiagnostics) {
                hello.put("sessionTelemetry", SessionTelemetryProtocol.capability())
                    .put("liveDiagnostics", 1)
                OptionalFeatureProtocol.apply(hello, features)
            }
            send(Message.json(Type.HELLO, hello))
            assertEquals(Type.HELLO, next().type)
            val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
            ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                videoEnabled = true, audioEnabled = true)
            if (liveDiagnostics) request.put("sessionTelemetry", SessionTelemetryProtocol.capability())
                .put("liveDiagnostics", 1)
            send(Message.json(Type.SESSION_REQUEST, request, session))
            token = next().json().getString("mediaToken")
        }
        fun lane(track: Int, incarnation: Int): Socket {
            val lane = Socket(InetAddress.getLoopbackAddress(), control.port).apply { soTimeout = 5000 }
            WireV4.write(lane.outputStream, Message.json(Type.HELLO, JSONObject().put("role", "media")
                .put("channel", if (track == 1) "video" else "audio").put("token", token)
                .put("incarnation", incarnation), session))
            assertEquals(Type.HELLO, WireV4.read(lane.inputStream).type)
            if (track == 1) configureVideo(lane, incarnation, 1)
            else {
                val config = JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                    .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", incarnation)
                WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, session, track, 1))
            }
            return lane
        }
        fun configureVideo(lane: Socket, incarnation: Int, generation: Long) {
            val config = JSONObject().put("codec", "h264").put("width", 640)
                .put("height", 360).put("csd", JSONArray().put("AAAAAWdkACg="))
                .put("incarnation", incarnation)
            WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, session, 1, generation))
        }
        fun ready(track: Int, incarnation: Int, factoryDiagnostic: () -> String = { "none" }) {
            val ready = next()
            val error = if (ready.type == Type.ERROR) {
                val json = ready.json()
                val code = json.optString("code").takeIf { it.matches(Regex("[A-Z0-9_]{1,64}")) } ?: "redacted"
                " code=$code fatal=${json.opt("fatal") == true}"
            } else ""
            assertEquals("STREAM_READY for track=$track incarnation=$incarnation$error factory=${factoryDiagnostic()}",
                Type.STREAM_READY, ready.type)
            assertEquals(track, ready.track)
            assertEquals(incarnation, ready.json().getInt("incarnation"))
        }
        fun proof(track: Int, incarnation: Int, state: String): JSONObject {
            val proof = next()
            assertEquals(state, proof.json().getString("state"))
            assertEquals(track, proof.json().getInt("track"))
            assertEquals(incarnation, proof.json().getInt("incarnation"))
            return proof.json()
        }
        fun video(lane: Socket, key: Boolean, generation: Long = 1) = WireV4.write(lane.outputStream,
            Message(Type.VIDEO_FRAME, session = session, track = 1, generation = generation,
                ptsUs = System.nanoTime() / 1000, flags = if (key) 1 else 0,
                payload = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
        fun audio(lane: Socket) = WireV4.write(lane.outputStream,
            Message(Type.AUDIO_PACKET, session = session, track = 2, generation = 1,
                ptsUs = System.nanoTime() / 1000, payload = ByteArray(3840)))
        fun ping() {
            send(Message.json(Type.PING, JSONObject().put("nonce", 123), session))
            assertEquals(Type.PONG, next().type)
        }
        fun closeCollector() {
            send(Message.json(Type.STATUS, JSONObject().put("state", "live-diagnostic-stop")
                .put("message", "metadata").put("run", "a".repeat(32)), session))
        }
        fun inspect(): JSONObject {
            val requestId = "inspect"
            send(Message.json(Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                .put("message", "metadata").put("run", "b".repeat(32)).put("requestId", requestId)
                .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0)
                .put("inspect", JSONObject().put("session", session.toString())), session))
            val response = next()
            assertEquals("session-live-diagnostic", response.json().getString("state"))
            assertEquals("metadata", response.json().getString("message"))
            assertEquals(requestId, response.json().getString("requestId"))
            return response.json().getJSONObject("result")
        }
        fun invalidInspection(missingMessage: Boolean = false, oversized: Boolean = false): JSONObject {
            val request = JSONObject().put("state", "live-diagnostic-request")
                .put("message", "metadata").put("run", "b".repeat(32)).put("requestId", "invalid")
                .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0)
                .put("inspect", JSONObject().put("session", session.toString()))
            if (missingMessage) request.remove("message")
            val payload = (request.toString() + if (oversized) " ".repeat(2048) else "")
                .toByteArray(Charsets.UTF_8)
            send(Message(Type.STATUS, session = session, payload = payload))
            val reply = next().json()
            assertEquals("invalid", reply.getString("requestId"))
            return reply.getJSONObject("result")
        }
        fun waitInspection(predicate: (JSONObject) -> Boolean): JSONObject {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val response = inspect()
                if (response.optString("status") == "available" && predicate(response)) return response
                assertEquals("STATE_UNAVAILABLE", response.optString("code", "STATE_UNAVAILABLE"))
            }
            throw AssertionError("isolation inspection did not reach expected state")
        }
        fun setMode(sequence: Long, track: Int, cut: String): JSONObject {
            val run = "a".repeat(32)
            val requestId = "mode-$sequence"
            val mode = JSONObject().put("session", session.toString()).put("sequence", sequence.toString())
                .put("track", track).put("cut", cut)
            send(Message.json(Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                .put("message", "metadata").put("run", run).put("requestId", requestId)
                .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0)
                .put("setMode", mode), session))
            while (true) {
                val response = next()
                if (response.type == Type.STATUS && response.json().optString("requestId") == requestId)
                    return response.json().getJSONObject("result")
                if (response.type == Type.STATUS &&
                    response.json().optString("state") == StreamRecoveryProtocol.REQUEST)
                    recoveryRequests.addLast(response)
            }
        }
        fun waitMode(sequence: Long, cut: String, progress: () -> Unit = {}, timeoutSeconds: Long = 5,
                     track: Int = 1,
                     predicate: (JSONObject) -> Boolean): JSONObject {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (System.nanoTime() < deadline) {
                progress()
                val response = setMode(sequence, track, cut)
                if (predicate(response)) return response
            }
            throw AssertionError("mode $cut did not reach expected state")
        }
        fun recoveryRequest(track: Int, incarnation: Int) {
            while (true) {
                val message = recoveryRequests.removeFirstOrNull() ?: next()
                if (message.type == Type.STATUS &&
                    message.json().optString("state") == StreamRecoveryProtocol.REQUEST) {
                    assertEquals(track, message.json().getInt("track"))
                    assertEquals(incarnation, message.json().getInt("incarnation"))
                    assertEquals(StreamRecoveryProtocol.RecoveryCause.DIAGNOSTIC_ISOLATION.code,
                        message.json().getInt("recoveryCause"))
                    return
                }
            }
        }
        fun stop() {
            send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
            assertEquals(Type.SESSION_END, next().type)
        }
        fun fatal(): JSONObject {
            val message = next()
            assertEquals(Type.ERROR, message.type)
            return message.json()
        }
        fun assertControlClosed() = assertEquals(-1, control.inputStream.read())
        fun failureCaptureGeneration(): Int = telemetry.last().events.single {
            it.kind == CausalEvidence.KIND && it.stage == CausalEvidence.Stage.CAPTURE.ordinal
        }.generation
        private fun send(message: Message) = WireV4.write(control.outputStream, message)
        private fun next(): Message {
            while (true) {
                val message = V4Fixtures.readControl(control)
                if (message.type == Type.STATUS &&
                    message.json().optString("state") == "diagnostic-video-key-request") {
                    val json = message.json()
                    assertEquals(1, json.getInt("track"))
                    assertEquals(1, json.getInt("incarnation"))
                    assertEquals(1, json.getInt("generation"))
                    keyFrameRequest?.invoke()
                    continue
                }
                if (message.type != Type.STATUS || message.json().optString("state") != "session-telemetry")
                    return message
                telemetry.add(SessionTelemetryProtocol.parse(message.payload))
            }
        }
        override fun close() = control.close()
    }

    private class AudibleOutput(private val presented: LinkedBlockingQueue<Long>,
                                private val onFence: () -> Unit = {},
                                private val onClose: () -> Unit = {}) : AudioOutput, AudioIsolationOutputFence {
        private val frames = AtomicLong()
        private val reported = AtomicLong()
        val afterFence = LinkedBlockingQueue<Int>()
        @Volatile var fenced = false
            private set
        override val underrunCount = 0
        override val playbackActive get() = !fenced
        override fun play() {}
        override fun pause() {}
        override fun fenceForIsolation() { fenced = true; onFence() }
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            if (fenced) afterFence.offer(count)
            frames.addAndGet(count / 2L)
            return count
        }
        override fun timing(): AudioOutputTiming {
            val value = frames.get()
            if (value > reported.getAndSet(value)) presented.offer(value)
            return AudioOutputTiming(48000, 5760, value, value, value, 0,
                AudioClockSource.TIMESTAMP, qualifiedTimestampFrames = value)
        }
        override fun setSpeed(speed: Float) {}
        override fun close() = onClose()
    }

    private class Decoder(private val rendered: LinkedBlockingQueue<Long>,
                          private val onClose: () -> Unit = {}) : VideoDecoder {
        override val description = "v4 isolation test decoder"
        override val supportsRenderedStatistics = true
        private val outputs = LinkedBlockingQueue<VideoOutput>()
        private var listener: (Long, Long) -> Unit = { _, _ -> }
        private var pts = 0L
        private var callbacksOpen = true
        val inputs = AtomicLong()
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { this.listener = listener }
        fun renderedCallback(ptsUs: Long) { if (callbacksOpen) listener(ptsUs, System.nanoTime()) }
        override fun fenceRenderedCallbacks(drained: () -> Unit) {
            callbacksOpen = false
            drained()
        }
        override fun flushForIsolation() { outputs.clear() }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(1024)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            inputs.incrementAndGet()
            outputs.add(VideoOutput(0, ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { pts = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) {
                rendered.offer(pts)
                listener(pts, System.nanoTime())
            }
        }
        override fun close() = onClose()
    }
}
