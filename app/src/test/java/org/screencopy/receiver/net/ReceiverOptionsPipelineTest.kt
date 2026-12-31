package org.screencopy.receiver.net

import dev.screencopy.sender.MediaBudget
import dev.screencopy.sender.ReceiverLink
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.Settings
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
    private val legacy = ReceiverOptionCapabilities(playbackStats = true, videoQueueLimitMs = true, audioQueueLimitMs = true)

    @Test fun androidSenderRequestsTwoSecondsForEveryEnabledTrack() {
        for ((video, audio) in listOf(true to true, true to false, false to true)) {
            val selected = AtomicReference<Request>()
            ReceiverServer.forProtocolTests("Receiver", supportsPlaybackStatistics = true,
                validateRequest = selected::set).use { server ->
                server.start()
                ReceiverLink(ReceiverTarget("127.0.0.1", server.listeningPort), senderVideoEnabled = video).use { link ->
                    link.connect()
                    assertTrue(link.receiverOptions.playbackStats)
                    val old = Settings().apply {
                        this.video = video
                        this.audio = audio
                        showPlaybackStatistics = video
                    }.saved().apply {
                        getJSONObject("video").put("queueLimitMs", 500)
                        getJSONObject("audio").put("queueLimitMs", 1000)
                    }
                    val restored = Settings.from(old)
                    val request = restored.request()
                    link.selectReceiverOptions(request, restored, restored.showPlaybackStatistics)
                    link.selectVideoClock(request, restored)
                    val expected = ReceiverOptions(playbackStats = video, videoQueueLimitMs = 2000.takeIf { video },
                        audioQueueLimitMs = 2000.takeIf { audio })
                    assertEquals(expected, ReceiverOptionProtocol.selection(request, link.receiverOptions, video, audio))
                    link.send(dev.screencopy.sender.Wire.control(dev.screencopy.sender.Wire.SESSION_REQUEST, 73, request))
                    val accepted = link.receive()
                    assertEquals(dev.screencopy.sender.Wire.SESSION_ACCEPT, accepted.type)
                    ReceiverOptionProtocol.accepted(accepted.json(), expected, video, audio)
                    assertEquals(expected, selected.get().receiverOptions)
                    val changed = accepted.json()
                    changed.getJSONObject("receiverOptions").put(if (video) "videoQueueLimitMs" else "audioQueueLimitMs", 250)
                    assertThrows(ProtocolException::class.java) {
                        ReceiverOptionProtocol.accepted(changed, expected, video, audio)
                    }
                }
            }
        }
    }

    @Test fun receiverRejectsOutOfRangeSpansAndMissingCapabilitiesBeforeAcceptance() {
        for ((capabilities, limit) in listOf(
            legacy to 3000,
            ReceiverOptionCapabilities(playbackStats = true) to 2000
        )) {
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                    peer.soTimeout = 3000
                    val hello = V4Fixtures.hello("sender", "wire fixture")
                        .put("receiverOptions", capabilities.wireValue())
                    WireV4.write(peer.outputStream, Message.json(Type.HELLO, hello))
                    V4Fixtures.expect(peer, Type.HELLO)
                    val request = Settings().apply { audio = false }.request()
                        .put("receiverOptions", JSONObject().put("version", 1).put("videoQueueLimitMs", limit))
                    WireV4.write(peer.outputStream, Message.json(Type.SESSION_REQUEST, request, 73))
                    val rejection = V4Fixtures.expect(peer, Type.REJECT)
                    assertEquals(if (capabilities.videoQueueLimitMs) "PROTOCOL" else "UNSUPPORTED_CONFIG",
                        rejection.json().getString("code"))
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
                        if (offer) put("receiverOptions", legacy.wireValue()) else remove("receiverOptions")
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
                    ReceiverOptionProtocol.accepted(acceptance.json(), options, videoEnabled = true, audioEnabled = false)
                    assertEquals(options, selected.get().receiverOptions)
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

    @Test fun senderRequiresQueueCapabilitiesAndDoesNotRetryWithALowerLimitIfRejected() {
        val replies = listOf(null to false, legacy.wireValue() to true,
            ReceiverOptionCapabilities(videoQueueLimitMs = true).wireValue() to false,
            ReceiverOptionProtocol.IMPLEMENTED.wireValue().put("version", 2) to false)
        for ((envelope, supportsLegacy) in replies) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                val executor = Executors.newSingleThreadExecutor()
                val received = executor.submit<JSONObject?> {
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
                        if (envelope != null) reply.put("receiverOptions", envelope)
                        WireV4.write(peer.outputStream, Message.json(Type.HELLO, reply))
                        if (!supportsLegacy) return@submit null
                        val request = WireV4.read(peer.inputStream)
                        assertEquals(Type.SESSION_REQUEST, request.type)
                        WireV4.write(peer.outputStream, Message.json(Type.REJECT, JSONObject()
                            .put("code", "UNSUPPORTED_CONFIG").put("message", "The requested queue limit is unsupported"),
                            request.session))
                        assertEquals("Sender must not retry on the control connection", -1, peer.inputStream.read())
                        request.json()
                    }
                }
                try {
                    ReceiverLink(ReceiverTarget("127.0.0.1", listener.localPort, "fixture")).use { link ->
                        link.connect()
                        val request = Settings().request()
                        if (supportsLegacy) {
                            val old = Settings().saved()
                            old.getJSONObject("video").put("queueLimitMs", 500)
                            old.getJSONObject("audio").put("queueLimitMs", 1000)
                            val settings = Settings.from(old)
                            link.selectReceiverOptions(request, settings, true)
                            link.selectVideoClock(request, settings)
                            link.send(dev.screencopy.sender.Wire.control(
                                dev.screencopy.sender.Wire.SESSION_REQUEST, 73, request))
                            val rejection = link.receive()
                            val error = assertThrows(java.io.IOException::class.java) {
                                link.prepareV4Media(73, rejection, settings, MediaBudget(true), requestKeyFrame = {})
                            }
                            assertTrue(error.message!!.startsWith("UNSUPPORTED_CONFIG:"))
                            val sent = checkNotNull(received.get(4, TimeUnit.SECONDS))
                            val selected = ReceiverOptionProtocol.selection(sent,
                                legacy, videoEnabled = true, audioEnabled = true)
                            assertTrue(selected.playbackStats)
                            assertEquals(2000, selected.videoQueueLimitMs)
                            assertEquals(2000, selected.audioQueueLimitMs)
                        } else {
                            val error = assertThrows(java.io.IOException::class.java) {
                                link.selectReceiverOptions(request, Settings(), true)
                            }
                            assertTrue(error.message!!.startsWith("UNSUPPORTED_CONFIG:"))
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
