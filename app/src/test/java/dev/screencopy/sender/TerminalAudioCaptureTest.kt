package dev.screencopy.sender

import android.content.Context
import android.media.AudioManager
import android.media.projection.MediaProjection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.screencopy.receiver.protocol.AudioTrackFailure
import org.screencopy.receiver.protocol.WireV4
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import java.lang.reflect.InvocationTargetException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@ConscryptMode(ConscryptMode.Mode.OFF)
class TerminalAudioCaptureTest {
    @Test fun peerTerminalRetiresOnlyAudioAndReturnsPlaybackMute() {
        peerTerminalRetiresOnlyAudio("playback")
    }

    @Test fun peerTerminalRetiresMicrophoneWithoutMutingPlayback() {
        peerTerminalRetiresOnlyAudio("mic")
    }

    private fun peerTerminalRetiresOnlyAudio(source: String) {
        val audio = Mockito.mock(AudioManager::class.java)
        val muted = AtomicBoolean()
        val restored = CountDownLatch(1)
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("terminal-audio-capture", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        Mockito.`when`(audio.isStreamMute(AudioManager.STREAM_MUSIC)).thenAnswer { muted.get() }
        Mockito.`when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(7)
        Mockito.doAnswer { invocation ->
            val isMute = invocation.getArgument<Int>(1) == AudioManager.ADJUST_MUTE
            muted.set(isMute)
            if (!isMute) restored.countDown()
            null
        }.`when`(audio).adjustStreamVolume(
            Mockito.eq(AudioManager.STREAM_MUSIC), Mockito.anyInt(), Mockito.anyInt())
        val owner = ProjectionOwner.create(160, PlaybackMute(audio, preferences),
            { Mockito.mock(MediaProjection::class.java) }) { throw AssertionError(it) }
        val audioStarted = CountDownLatch(1)
        val videoStarted = CountDownLatch(1)
        val checkAudio = CountDownLatch(1)
        val release = CountDownLatch(1)
        val audioCleaned = CountDownLatch(1)
        val videoCleaned = CountDownLatch(1)
        val audioLeaseReturned = CountDownLatch(1)
        val videoLeaseReturned = CountDownLatch(1)
        val failures = AtomicInteger()
        val notices = AtomicInteger()
        val configs = LinkedBlockingQueue<Message>()
        ServerSocket(0, 2, InetAddress.getLoopbackAddress()).use { server ->
            val sockets = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
            val peers = java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<Void>>()
            val accept = CompletableFuture.runAsync {
                repeat(2) {
                    val socket = server.accept()
                    sockets.add(socket)
                    peers.add(CompletableFuture.runAsync {
                        socket.use {
                            socket.soTimeout = 5000
                            val hello = WireV4.read(socket.inputStream)
                            val channel = hello.json().getString("channel")
                            WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                                Wire.obj("channel" to channel, "incarnation" to hello.json().getInt("incarnation")), 19))
                            configs.add(WireV4.read(socket.inputStream))
                            release.await(5, TimeUnit.SECONDS)
                        }
                    })
                }
            }
            val tracks = SenderV4Tracks(19, ReceiverTarget("127.0.0.1", server.localPort), "a".repeat(64),
                MediaBudget(true), true, true, requestKeyFrame = {},
                onFailure = { failures.incrementAndGet() }, onTrackUnavailable = { notices.incrementAndGet() })
            lateinit var capture: ProjectionCapture
            capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { failures.incrementAndGet() },
                audioStartForTests = { settings, _, _ ->
                    owner.mutePlayback(settings, capture)
                    capture.markStarted(2)
                    audioStarted.countDown()
                    checkAudio.await()
                    try {
                        ProjectionCapture::class.java.getDeclaredMethod("checkOpen").apply { isAccessible = true }
                            .invoke(capture)
                    } catch (error: InvocationTargetException) {
                        throw error.targetException
                    }
                    release.await()
                },
                videoStartForTests = { _, _, _ ->
                    capture.markStarted(1)
                    videoStarted.countDown()
                    release.await()
                },
                trackStarting = { track, epoch -> tracks.sourceStarting(track, epoch) },
                trackStarted = { track, epoch -> tracks.sourceStarted(track, epoch) },
                trackFailed = { track, epoch, error -> tracks.sourceFailed(track, epoch, error) },
                captureLeaseForTests = { track ->
                    val lease = owner.acquireCaptureLease(track)
                    AutoCloseable {
                        lease.close()
                        if (track == 2) audioLeaseReturned.countDown() else videoLeaseReturned.countDown()
                    }
                },
                cleanupForTests = { track ->
                    if (track == 2) audioCleaned.countDown() else videoCleaned.countDown()
                    CaptureRetirement()
                })
            try {
                tracks.ownCapture(capture)
                tracks.config(1, 1, Wire.obj("codec" to "h264"))
                tracks.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
                tracks.config(2, 2, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
                tracks.start()
                capture.start(Settings().apply { audioCodec = "raw"; audioSource = source }, 19, tracks)
                assertTrue(audioStarted.await(3, TimeUnit.SECONDS))
                assertTrue(videoStarted.await(3, TimeUnit.SECONDS))
                val received = listOf(checkNotNull(configs.poll(3, TimeUnit.SECONDS)),
                    checkNotNull(configs.poll(3, TimeUnit.SECONDS)))
                val incarnation = received.single { it.track == 2 }.json().getInt("incarnation")
                fun unavailable(generation: Int): Wire.Message {
                    val error = AudioTrackFailure("AUDIO_FAILED", "terminal", generation, incarnation).message(19)
                    return Wire.Message(Wire.ERROR, 0, 19, 0, 0, -1, error.payload)
                }
                assertEquals(source == "playback", muted.get())
                assertFalse(tracks.unavailable(unavailable(1)))
                assertEquals(source == "playback", muted.get())
                assertEquals(1L, audioCleaned.count)
                val terminal = CompletableFuture.supplyAsync { tracks.unavailable(unavailable(2)) }
                assertTrue("terminal callback must not wait for blocked capture",
                    terminal.get(2, TimeUnit.SECONDS))
                assertFalse(tracks.unavailable(unavailable(2)))
                assertFalse(tracks.sourceFailed(2, 1, IOException("late source failure")))
                assertTrue(NativeCaptureSlots.quarantined(2))
                assertEquals(1L, audioLeaseReturned.count)
                assertEquals(1L, audioCleaned.count)
                checkAudio.countDown()
                assertTrue("terminal audio must return its capture resources", audioCleaned.await(2, TimeUnit.SECONDS))
                assertTrue("terminal audio must return its projection lease", audioLeaseReturned.await(2, TimeUnit.SECONDS))
                if (source == "playback") {
                    assertTrue("terminal audio must restore local playback", restored.await(2, TimeUnit.SECONDS))
                    owner.releasePlaybackMute(capture)
                }
                assertFalse("terminal audio must restore local playback", muted.get())
                assertFalse(preferences.getBoolean("restore-media-mute", false))
                assertEquals(1L, videoCleaned.count)
                assertEquals(1L, videoLeaseReturned.count)
                assertEquals(1, notices.get())
                assertEquals(0, failures.get())
                if (source == "playback") {
                    val replacement = Any()
                    owner.mutePlayback(Settings(), replacement)
                    assertTrue(muted.get())
                    owner.releasePlaybackMute(capture)
                    assertTrue("retired capture cannot unmute its replacement", muted.get())
                    owner.releasePlaybackMute(replacement)
                    assertFalse(muted.get())
                }
            } finally {
                capture.cancel()
                checkAudio.countDown()
                release.countDown()
                tracks.close()
                capture.close()
                owner.close()
                sockets.forEach { it.close() }
                accept.get(3, TimeUnit.SECONDS)
                peers.forEach { it.get(3, TimeUnit.SECONDS) }
            }
        }
    }

    @Test fun retryableAudioFailureStillStartsReplacementAfterLeaseReturn() {
        val starts = AtomicInteger()
        val failures = AtomicInteger()
        val leasesReturned = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java),
            { throw AssertionError(it) },
            audioStartForTests = { _, _, _ ->
                if (starts.incrementAndGet() == 1) throw IOException("AUDIO_FAILED: retryable source failure")
                assertEquals(1, leasesReturned.get())
                capture.markStarted(2)
                started.countDown()
                release.await()
            },
            trackFailed = { _, _, _ -> failures.incrementAndGet() },
            captureLeaseForTests = { AutoCloseable { leasesReturned.incrementAndGet() } },
            cleanupForTests = { CaptureRetirement() }, retryMinMillis = 1, retryMaxMillis = 2)
        try {
            capture.start(Settings().apply { video = false }, 23, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertEquals(2, starts.get())
            assertEquals(1, failures.get())
        } finally {
            capture.cancel()
            release.countDown()
            capture.close()
        }
        assertEquals(2, leasesReturned.get())
    }

    @Test fun terminalMuteRestoreFailureIsReportedByCaptureCleanup() {
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reported = CountDownLatch(1)
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { reported.countDown() },
            audioStartForTests = { _, _, _ ->
                capture.markStarted(2)
                entered.countDown()
                resume.await()
                try {
                    ProjectionCapture::class.java.getDeclaredMethod("checkOpen").apply { isAccessible = true }
                        .invoke(capture)
                } catch (error: InvocationTargetException) { throw error.targetException }
            },
            trackFailed = { _, _, _ -> },
            captureLeaseForTests = { AutoCloseable {} },
            cleanupForTests = { CaptureRetirement() })
        Mockito.doThrow(IllegalStateException("restore failed")).`when`(owner).releasePlaybackMute(capture)
        try {
            capture.start(Settings().apply { video = false }, 24, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            capture.stopAudio()
            resume.countDown()
            assertTrue(reported.await(2, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { capture.close() }
        } finally {
            resume.countDown()
            try { capture.close() } catch (_: IOException) { }
        }
    }

    @Test fun blockedTerminalCleanupRetainsLeaseAndQuarantineUntilItReturns() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val cleaning = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val returned = CountDownLatch(1)
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java),
            { throw AssertionError(it) },
            audioStartForTests = { _, _, _ ->
                capture.markStarted(2)
                entered.countDown()
                resume.await()
                try {
                    ProjectionCapture::class.java.getDeclaredMethod("checkOpen").apply { isAccessible = true }
                        .invoke(capture)
                } catch (error: InvocationTargetException) { throw error.targetException }
            },
            trackFailed = { _, _, _ -> },
            captureLeaseForTests = { AutoCloseable { returned.countDown() } },
            cleanupForTests = {
                cleaning.countDown()
                while (allowCleanup.count != 0L) {
                    try { allowCleanup.await() } catch (_: InterruptedException) { }
                }
                CaptureRetirement()
            }, closeTimeoutMillis = 100)
        try {
            capture.start(Settings().apply { video = false }, 25, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            capture.stopAudio()
            resume.countDown()
            assertTrue(cleaning.await(2, TimeUnit.SECONDS))
            assertTrue(NativeCaptureSlots.quarantined(2))
            assertEquals(1L, returned.count)
            assertThrows(IOException::class.java) { capture.close() }
            assertTrue(NativeCaptureSlots.quarantined(2))
            assertEquals(1L, returned.count)
            allowCleanup.countDown()
            assertTrue(returned.await(2, TimeUnit.SECONDS))
            capture.close()
            assertFalse(NativeCaptureSlots.occupied(2))
        } finally {
            resume.countDown()
            allowCleanup.countDown()
            capture.close()
        }
    }

    @Test fun unsafeTerminalCleanupKeepsMuteUntilNativeOwnershipCanBeResolved() {
        val audio = Mockito.mock(AudioManager::class.java)
        val muted = AtomicBoolean()
        val preferences = RuntimeEnvironment.getApplication()
            .getSharedPreferences("terminal-audio-unsafe", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        Mockito.`when`(audio.isStreamMute(AudioManager.STREAM_MUSIC)).thenAnswer { muted.get() }
        Mockito.`when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(7)
        Mockito.doAnswer { invocation ->
            muted.set(invocation.getArgument<Int>(1) == AudioManager.ADJUST_MUTE)
            null
        }.`when`(audio).adjustStreamVolume(
            Mockito.eq(AudioManager.STREAM_MUSIC), Mockito.anyInt(), Mockito.anyInt())
        val owner = ProjectionOwner.create(160, PlaybackMute(audio, preferences),
            { Mockito.mock(MediaProjection::class.java) }) { throw AssertionError(it) }
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val lease = AtomicReference<AutoCloseable>()
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, {},
            audioStartForTests = { settings, _, _ ->
                owner.mutePlayback(settings, capture)
                capture.markStarted(2)
                entered.countDown()
                resume.await()
                try {
                    ProjectionCapture::class.java.getDeclaredMethod("checkOpen").apply { isAccessible = true }
                        .invoke(capture)
                } catch (error: InvocationTargetException) { throw error.targetException }
            },
            trackFailed = { _, _, _ -> },
            captureLeaseForTests = { track -> owner.acquireCaptureLease(track).also { lease.set(it) } },
            cleanupForTests = {
                CaptureRetirement().apply { required { throw IOException("unsafe synthetic cleanup") } }
            }, closeTimeoutMillis = 1000)
        var attempt: Any? = null
        try {
            capture.start(Settings().apply { video = false }, 26, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val tracks = ProjectionCapture::class.java.getDeclaredField("tracks").apply { isAccessible = true }
                .get(capture) as Array<*>
            val state = tracks[2]!!
            attempt = (state.javaClass.getDeclaredField("attempt").apply { isAccessible = true }
                .get(state) as AtomicReference<*>).get()
            assertNotNull(attempt)
            capture.stopAudio()
            resume.countDown()
            assertThrows(IOException::class.java) { capture.close() }
            assertTrue(NativeCaptureSlots.quarantined(2))
            assertTrue("unsafe cleanup must not release playback mute", muted.get())
        } finally {
            resume.countDown()
            try { capture.close() } catch (_: IOException) { }
            attempt?.let { NativeCaptureSlots.release(2, it) }
            lease.get()?.close()
            owner.close()
        }
    }

    @Test fun closeWaitsForLateTerminalMuteReleaseAndReportsItsFailure() {
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val started = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val releasing = CountDownLatch(1)
        val allowRelease = CountDownLatch(1)
        val releaseReturned = CountDownLatch(1)
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, {},
            audioStartForTests = { _, _, _ -> started.countDown() },
            captureLeaseForTests = { AutoCloseable {} },
            cleanupForTests = { cleaned.countDown(); CaptureRetirement() }, closeTimeoutMillis = 100)
        Mockito.doAnswer {
            releasing.countDown()
            try {
                while (allowRelease.count != 0L) {
                    try { allowRelease.await() } catch (_: InterruptedException) { }
                }
                throw IllegalStateException("late restore failure")
            } finally { releaseReturned.countDown() }
        }.`when`(owner).releasePlaybackMute(capture)
        try {
            capture.start(Settings().apply { video = false }, 27, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(cleaned.await(2, TimeUnit.SECONDS))
            @Suppress("UNCHECKED_CAST")
            val workers = ProjectionCapture::class.java.getDeclaredField("workers").apply { isAccessible = true }
                .get(capture) as List<Thread>
            val worker = workers.single()
            worker.join(2000)
            assertFalse(worker.isAlive)
            capture.stopAudio()
            assertTrue(releasing.await(2, TimeUnit.SECONDS))
            assertThrows("pending restore must not be reported as completed", IOException::class.java) { capture.close() }
            allowRelease.countDown()
            assertThrows("late restoration failure must be retained", IOException::class.java) { capture.close() }
        } finally {
            allowRelease.countDown()
            releaseReturned.await(2, TimeUnit.SECONDS)
            try { capture.close() } catch (_: IOException) { }
        }
    }
}
