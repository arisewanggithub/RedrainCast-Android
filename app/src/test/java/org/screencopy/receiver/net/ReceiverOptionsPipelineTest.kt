package org.screencopy.receiver.net

import dev.screencopy.sender.ReceiverLink
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ReceiverOptionsPipelineTest {
    @Test fun twoSecondLimitsRoundTripAndMismatchedAcceptIsRejected() {
        val options = ReceiverOptions(videoQueueLimitMs = 2000, audioQueueLimitMs = 2000)
        val request = ReceiverOptionProtocol.apply(Settings().request(), options, true, true)
        assertEquals(options, ReceiverOptionProtocol.selection(request, ReceiverOptionProtocol.IMPLEMENTED, true, true))
        val accepted = ReceiverOptionProtocol.apply(JSONObject(), options, true, true)
        ReceiverOptionProtocol.accepted(accepted, options, true, true)
        accepted.getJSONObject("receiverOptions").put("audioQueueLimitMs", 1000)
        assertThrows(ProtocolException::class.java) {
            ReceiverOptionProtocol.accepted(accepted, options, true, true)
        }
        request.getJSONObject("receiverOptions").put("videoQueueLimitMs", 2001)
        assertThrows(ProtocolException::class.java) {
            ReceiverOptionProtocol.selection(request, ReceiverOptionProtocol.IMPLEMENTED, true, true)
        }
    }

    @Test fun newAndroidSenderAndReceiverUseTheSameMutualOnOffRequestAndOnlyEnabledMediaLane() {
        for (enabled in listOf(false, true)) {
            val selected = AtomicReference<Request>()
            ReceiverServer.forProtocolTests("Receiver", supportsPlaybackStatistics = true,
                validateRequest = selected::set).use { server ->
                server.start()
                ReceiverLink(ReceiverTarget("127.0.0.1", server.listeningPort)).use { link ->
                    link.connect()
                    assertTrue(link.receiverOptions.playbackStats)
                    val settings = Settings().apply {
                        audio = false
                        videoQueueLimitMs = 2000
                        showPlaybackStatistics = enabled
                    }
                    val request = settings.request()
                    link.selectReceiverOptions(request, settings, settings.showPlaybackStatistics)
                    assertTrue(request.has("receiverOptions"))
                    link.send(dev.screencopy.sender.Wire.control(dev.screencopy.sender.Wire.SESSION_REQUEST, 73, request))
                    val accepted = link.receive()
                    assertEquals(dev.screencopy.sender.Wire.SESSION_ACCEPT, accepted.type)
                    assertEquals(2000, accepted.json().getJSONObject("receiverOptions").getInt("videoQueueLimitMs"))
                    MediaSockets.connect(server, 73, accepted.json().getString("mediaToken"), "video").use {
                    assertEquals(enabled, selected.get().receiverOptions.playbackStats)
                    assertEquals(2000, selected.get().receiverOptions.videoQueueLimitMs)
                    settings.showPlaybackStatistics = !enabled
                    assertEquals(enabled, selected.get().receiverOptions.playbackStats)
                    link.send(dev.screencopy.sender.Wire.control(dev.screencopy.sender.Wire.STOP, 73,
                        JSONObject().put("reason", "mutual option complete")))
                    assertEquals(dev.screencopy.sender.Wire.SESSION_END, link.receive().type)
                    }
                }
            }
        }
    }

    @Test fun senderRejectsMalformedRawAcknowledgementsInsteadOfCoercingNumberTokensOrByteBounds() {
        for (envelope in listOf(
            """{"version":1.0,"supported":["playbackStats"]}""",
            """{"version":1e0,"supported":["playbackStats"]}""",
            """{"version":2,"supported":["playbackStats","playbackStats"]}""",
            """{"version":1,"supported":[],"future":""" + " ".repeat(2048) + "null}"
        )) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                val executor = Executors.newSingleThreadExecutor()
                val responder = executor.submit {
                    listener.accept().use { peer ->
                        Wire.read(peer.inputStream)
                        val raw = """{"role":"receiver","name":"raw fixture","versions":[4],"audioRecoveryCommitRevision":${AudioRecoveryCommit.REVISION},"streamRecovery":true,"streamRecoveryVersion":2,"videoClockVersion":1,"receiverOptions":$envelope}"""
                        Wire.write(peer.outputStream, Message(Type.HELLO, 0, 0, 0, -1, payload = raw.toByteArray()))
                    }
                }
                try {
                    ReceiverLink(ReceiverTarget("127.0.0.1", listener.localPort)).use { link ->
                        val error = assertThrows(java.io.IOException::class.java) { link.connect() }
                        assertTrue(error.message!!.startsWith("PROTOCOL:"))
                    }
                    responder.get(4, TimeUnit.SECONDS)
                } finally {
                    executor.shutdownNow()
                    assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test fun queueCapabilitiesAreIndependentFromOptionalStatisticsAndMissingSupportFailsBeforeRequest() {
        for (factory in listOf(false, true)) for (offer in listOf(false, true))
            for (enabled in listOf(false, true)) {
            val selected = AtomicReference<Request>()
            ReceiverServer.forProtocolTests("Receiver", supportsPlaybackStatistics = factory,
                validateRequest = selected::set).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                    peer.soTimeout = 3000
                    val hello = V4Fixtures.hello("sender", "wire fixture").apply {
                        if (!offer) remove("receiverOptions")
                    }
                    WireV4.write(peer.outputStream, Message.json(Type.HELLO, hello))
                    val response = WireV4.read(peer.inputStream)
                    assertEquals(Type.HELLO, response.type)
                    assertEquals(offer, response.json().has("receiverOptions"))
                    if (!offer) {
                        assertThrows(ProtocolException::class.java) {
                            ReceiverOptionProtocol.selection(JSONObject(), ReceiverOptionCapabilities(),
                                videoEnabled = true, audioEnabled = false)
                        }
                        return@use
                    }
                    val request = Settings().apply { audio = false }.request()
                    val options = ReceiverOptions(
                        playbackStats = factory && enabled,
                        videoQueueLimitMs = 250
                    )
                    ReceiverOptionProtocol.apply(request, options, videoEnabled = true, audioEnabled = false)
                    WireV4.write(peer.outputStream, Message.json(Type.SESSION_REQUEST, request, 73))
                    val acceptance = WireV4.read(peer.inputStream)
                    assertEquals(Type.SESSION_ACCEPT, acceptance.type)
                    assertEquals(factory && enabled, selected.get().receiverOptions.playbackStats)
                    MediaSockets.attach(server, acceptance).use {
                        assertNull(server.playbackStatistics)
                        WireV4.write(peer.outputStream, Message.json(Type.STOP, JSONObject().put("reason", "done"), 73))
                        assertEquals(Type.SESSION_END, WireV4.read(peer.inputStream).type)
                        assertNull(server.playbackStatistics)
                    }
                }
            }
        }
    }

    @Test fun newSenderRequiresQueueCapabilitiesAndSelectsTrackLimitsWithOptionalStatistics() {
        for (revision in listOf<Int?>(null, 1, 2)) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                val executor = Executors.newSingleThreadExecutor()
                val received = executor.submit<JSONObject> {
                    listener.accept().use { peer ->
                        peer.soTimeout = 3000
                        val offer = WireV4.read(peer.inputStream).json()
                        val offered = ReceiverOptionProtocol.capabilities(offer)
                        assertTrue(offered.playbackStats)
                        assertTrue(offered.videoQueueLimitMs)
                        assertTrue(offered.audioQueueLimitMs)
                        val reply = V4Fixtures.hello("receiver", "Windows wire fixture")
                            .put("videoRotation", true).apply {
                                remove("receiverOptions")
                            }
                        if (revision != null) reply.put("receiverOptions",
                            JSONObject().put("version", revision).put("supported", JSONArray()
                                .put("playbackStats").put("videoQueueLimitMs").put("audioQueueLimitMs")))
                        WireV4.write(peer.outputStream, Message.json(Type.HELLO, reply))
                        if (revision == 1) WireV4.read(peer.inputStream).json() else null
                    }
                }
                try {
                    ReceiverLink(ReceiverTarget("127.0.0.1", listener.localPort, "fixture")).use { link ->
                        link.connect()
                        val request = Settings().request()
                        if (revision == 1) {
                            val settings = Settings()
                            link.selectReceiverOptions(request, settings, true)
                            link.selectVideoClock(request, settings)
                            link.send(dev.screencopy.sender.Wire.control(
                                dev.screencopy.sender.Wire.SESSION_REQUEST, 73, request))
                            val sent = received.get(4, TimeUnit.SECONDS)
                            val selected = ReceiverOptionProtocol.selection(sent,
                                ReceiverOptionProtocol.IMPLEMENTED, videoEnabled = true, audioEnabled = true)
                            assertTrue(selected.playbackStats)
                            assertEquals(250, selected.videoQueueLimitMs)
                            assertEquals(250, selected.audioQueueLimitMs)
                        } else {
                            assertThrows(java.io.IOException::class.java) {
                                link.selectReceiverOptions(request, Settings(), true)
                            }
                            received.get(4, TimeUnit.SECONDS)
                        }
                    }
                } finally {
                    executor.shutdownNow()
                    assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS))
                }
            }
        }
    }
}
