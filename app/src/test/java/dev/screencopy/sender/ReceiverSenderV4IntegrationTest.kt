package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.AudioClockSource
import org.screencopy.receiver.media.AudioOutput
import org.screencopy.receiver.media.AudioOutputTiming
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.testAudioPlayer
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.Type
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class ReceiverSenderV4IntegrationTest {
    @Test(timeout = 25000) fun senderStreamsBothTracksToReceiverWithOutputProof() {
        val statuses = ConcurrentLinkedQueue<String>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        val streaming = CountDownLatch(1)
        val audioProof = CountDownLatch(1)
        val presented = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val producer = Executors.newSingleThreadScheduledExecutor()
        val keyframe = Executors.newSingleThreadExecutor()
        val keyframeSent = AtomicBoolean()
        val qualifiedPcmSeen = AtomicBoolean(true)
        val backend = Mockito.mock(ProjectionCapture::class.java)
        val unusedSink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val sink = AtomicReference<ScrcpyAdapter.Sink>()
        val session = AtomicLong()
        Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(backend)
            .validate(Mockito.any(Settings::class.java) ?: Settings())
        Mockito.doAnswer {
            session.set(it.getArgument(1))
            sink.set(it.getArgument(2))
            sink.get().config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
            sink.get().config(2, 1, CodecConfig.audio("raw", byteArrayOf()))
            producer.scheduleAtFixedRate({
                sink.get().packet(Wire.Message(Wire.AUDIO_PACKET, 0, session.get(), 2, 1,
                    System.nanoTime() / 1000, ByteArray(3840)))
            }, 0, 20, TimeUnit.MILLISECONDS)
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
        Mockito.doAnswer {
            diagnostics.add("keyframe requested")
            keyframe.execute {
                try {
                    if (audioProof.await(8, TimeUnit.SECONDS) && keyframeSent.compareAndSet(false, true)) {
                        sink.get().packet(Wire.Message(Wire.VIDEO_FRAME, 1, session.get(), 1, 1,
                            System.nanoTime() / 1000, WireTest.unhex("000000016588")))
                        diagnostics.add("keyframe submitted")
                    }
                } catch (e: Exception) {
                    diagnostics.add("keyframe: $e")
                }
            }
            null
        }.`when`(backend).requestKeyFrame()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            controlObservedForTests = { message, boundary ->
                if (boundary == "WRITTEN" && message.type == Type.STATUS &&
                    message.json().optString("state").startsWith("stream-recovery"))
                    diagnostics.add("receiver status: ${message.json()}")
                if (boundary == "WRITTEN" && message.type == Type.STATUS &&
                    message.json().optString("state") == "stream-recovery-complete" &&
                    message.json().optInt("track") == 2) audioProof.countDown()
            }, audioFactory = { format, clock, failed ->
                qualifiedPcmSeen.set(format.sourceClockQualified)
                testAudioPlayer(format, clock, failed, { PresentedAudio(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder { rendered.countDown() }, generation)
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply {
                audio = true; audioCodec = "raw"
            }, ReceiverTarget("127.0.0.1", receiver.listeningPort),
                status = { statuses.add(it); if (it == "Streaming") streaming.countDown() },
                finished = { finished.countDown() }, diagnostic = { diagnostics.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend })
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val thread = Thread(sender, "receiver-sender-v4-av-test").apply { start() }
            try {
                assertTrue("audio output: statuses=$statuses diagnostics=$diagnostics", presented.await(8, TimeUnit.SECONDS))
                assertTrue("audio proof: statuses=$statuses diagnostics=$diagnostics", audioProof.await(8, TimeUnit.SECONDS))
                assertTrue("video streaming: statuses=$statuses diagnostics=$diagnostics", streaming.await(8, TimeUnit.SECONDS))
                assertTrue(rendered.await(1, TimeUnit.SECONDS))
                assertFalse("Ordinary RAW configuration must remain unqualified", qualifiedPcmSeen.get())
                // Audio proof was written before the video key, so Streaming is a control-read barrier.
                val field = SenderSession::class.java.getDeclaredField("v4Tracks").apply { isAccessible = true }
                assertTrue((field.get(sender) as SenderV4Tracks).isActive(2))
                producer.shutdownNow()
                sender.stop()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertFalse(statuses.toString(), statuses.any { it.startsWith("Error:") })
            } finally {
                producer.shutdownNow()
                keyframe.shutdownNow()
                sender.stop()
                thread.join(5000)
            }
            assertFalse(thread.isAlive)
        }
    }

    @Test(timeout = 20000) fun senderStreamsToReceiverAndStopsAfterRealRenderProof() {
        val statuses = ConcurrentLinkedQueue<String>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        val streaming = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val backend = Mockito.mock(ProjectionCapture::class.java)
        val unusedSink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val sink = AtomicReference<ScrcpyAdapter.Sink>()
        val session = AtomicLong()
        Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(backend)
            .validate(Mockito.any(Settings::class.java) ?: Settings())
        Mockito.doAnswer {
            session.set(it.getArgument(1))
            sink.set(it.getArgument(2))
            sink.get().config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
        Mockito.doAnswer {
            sink.get().packet(Wire.Message(Wire.VIDEO_FRAME, 1, session.get(), 1, 1,
                System.nanoTime() / 1000, WireTest.unhex("000000016588")))
            null
        }.`when`(backend).requestKeyFrame()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(), generation)
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply { audio = false },
                ReceiverTarget("127.0.0.1", receiver.listeningPort),
                status = { statuses.add(it); if (it == "Streaming") streaming.countDown() },
                finished = { finished.countDown() }, diagnostic = { diagnostics.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend })
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val thread = Thread(sender, "receiver-sender-v4-test").apply { start() }
            try {
                assertTrue("statuses=$statuses diagnostics=$diagnostics", streaming.await(6, TimeUnit.SECONDS))
                sender.stop()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertFalse(statuses.toString(), statuses.any { it.startsWith("Error:") })
            } finally {
                sender.stop()
                thread.join(5000)
            }
            assertFalse(thread.isAlive)
        }
    }

    private class PresentedAudio(private val presented: CountDownLatch) : AudioOutput {
        private val frames = AtomicLong()
        override val underrunCount = 0
        override val playbackActive = true
        override fun play() {}
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            frames.addAndGet(count / 2L)
            return count
        }
        override fun timing(): AudioOutputTiming {
            val value = frames.get()
            if (value > 0) presented.countDown()
            return AudioOutputTiming(48000, 5760, value, value, value, 0,
                AudioClockSource.TIMESTAMP, qualifiedTimestampFrames = value)
        }
        override fun setSpeed(speed: Float) {}
        override fun close() {}
    }

    private class Decoder(private val onRendered: () -> Unit = {}) : VideoDecoder {
        override val description = "integration decoder"
        override val supportsRenderedStatistics = true
        private val outputs = ConcurrentLinkedQueue<VideoOutput>()
        private var rendered: (Long, Long) -> Unit = { _, _ -> }
        private var currentPts = 0L
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { rendered = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(2048)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            outputs.add(VideoOutput(0, ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { currentPts = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) {
                onRendered()
                rendered(currentPts, System.nanoTime())
            }
        }
        override fun close() {}
    }
}
