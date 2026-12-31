package org.screencopy.receiver.net

import dev.screencopy.sender.ReceiverLink
import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.Settings
import dev.screencopy.sender.Wire
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import org.mockito.Mockito
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.TrackWorker
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.ui.ReceiverScreenEvent
import org.screencopy.receiver.ui.FailureOrigin
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ReceiverTerminalRetirementTest {
    private val session = 77L
    private val mediaSockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()

    @After fun closeMediaSockets() {
        mediaSockets.forEach { it.close() }
    }

    private fun attachVideo(server: ReceiverServer, accepted: Wire.Message): Socket {
        val lane = Socket("127.0.0.1", server.listeningPort)
        mediaSockets.add(lane)
        lane.soTimeout = 5000
        org.screencopy.receiver.protocol.WireV4.write(lane.outputStream,
            org.screencopy.receiver.protocol.Message.json(Type.HELLO, JSONObject()
                .put("role", "media").put("channel", "video")
                .put("token", accepted.json().getString("mediaToken")).put("incarnation", 1), session))
        val ack = org.screencopy.receiver.protocol.WireV4.read(lane.inputStream)
        assertEquals(Type.HELLO, ack.type)
        assertEquals(1, ack.json().getInt("incarnation"))
        return lane
    }

    private fun configureVideo(lane: Socket) {
        org.screencopy.receiver.protocol.WireV4.write(lane.outputStream,
            org.screencopy.receiver.protocol.Message.json(Type.STREAM_CONFIG,
                JSONObject().put("codec", "h264").put("width", 640).put("height", 360)
                    .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, 1))
    }

    @Test(timeout = 15_000) fun v4StopReportsPendingNativeCleanupAndReleasesOwnershipOnlyAfterItSettles() =
        stopWithNativeCleanup(releaseBeforeTerminal = false)

    @Test(timeout = 15_000) fun v4StopReportsSuccessAfterNativeCleanupAndRetainedOwnerClose() =
        stopWithNativeCleanup(releaseBeforeTerminal = true)

    private fun stopWithNativeCleanup(releaseBeforeTerminal: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ownerClosed = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val player = Mockito.mock(VideoPlayer::class.java).also {
            Mockito.`when`(it.supportsRenderedProof()).thenReturn(true)
            Mockito.doAnswer {
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                null
            }.`when`(it).close()
        }
        try {
            ReceiverServer.forProtocolTests("Receiver", acquireSession = { AutoCloseable { ownerClosed.countDown() } },
                videoFactory = { _, _, _, _ -> player }).use { server ->
                server.start()
                ReceiverLink(ReceiverTarget("127.0.0.1", server.listeningPort)).use { link ->
                    link.connect()
                    val request = request(link)
                    link.selectSessionTelemetry(request)
                    link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                    val accepted = link.receive()
                    configureVideo(attachVideo(server, accepted))
                    assertEquals(Wire.STREAM_READY, receiveControl(link).type)
                    val stop = executor.submit { server.disconnect("test") }
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    if (releaseBeforeTerminal) release.countDown()
                    val terminal = receiveControl(link)
                    assertEquals(Wire.STOP, terminal.type)
                    assertEquals(releaseBeforeTerminal, terminal.json().getBoolean("cleanupSucceeded"))
                    if (!releaseBeforeTerminal) assertEquals(1L, ownerClosed.count)
                    link.send(Wire.control(Wire.SESSION_END, session, Wire.obj("reason" to "test")))
                    release.countDown()
                    stop.get(3, TimeUnit.SECONDS)
                    assertTrue(ownerClosed.await(3, TimeUnit.SECONDS))
                }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
    private fun request(link: ReceiverLink) = Settings().apply { audio = false }.let { settings ->
        settings.request().also {
            link.selectReceiverOptions(it, settings, playbackStats = false)
            link.selectVideoClock(it, settings)
        }
    }

    private fun receiveControl(link: ReceiverLink): Wire.Message {
        while (true) {
            val message = link.receive()
            when (message.type) {
                Wire.STATUS -> continue
                Wire.PING -> link.send(Wire.control(Wire.PONG, message.session,
                    Wire.obj("nonce" to message.json().getInt("nonce"))))
                else -> return message
            }
        }
    }
}
