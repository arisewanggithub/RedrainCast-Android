package dev.screencopy.sender

import android.content.Context
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProjectionOwnerTest {
    @Test fun muteRestoreFailureStillStopsProjectionAndReturnsAdmission() {
        val first = Fixture()
        Mockito.doThrow(IllegalStateException("restore")).`when`(first.mute).close()
        val second = Fixture()
        var third: Fixture? = null
        try {
            val error = assertThrows(IOException::class.java) { first.owner.close() }
            assertEquals("restore", error.cause?.message)
            Mockito.verify(first.projection, Mockito.times(1)).stop()
            third = Fixture()
            first.callback.onStop()
            assertThrows(IOException::class.java) { first.owner.close() }
            Mockito.verify(first.projection, Mockito.times(1)).stop()
            assertThrows(IOException::class.java) { Fixture() }
        } finally {
            second.owner.close()
            third?.owner?.close()
        }
    }

    @Test fun unregisterFailureStillStopsProjectionAndReturnsAdmission() {
        val first = Fixture()
        Mockito.doThrow(IllegalStateException("unregister")).`when`(first.projection).unregisterCallback(first.callback)
        val second = Fixture()
        var third: Fixture? = null
        try {
            val error = assertThrows(IOException::class.java) { first.owner.close() }
            assertEquals("unregister", error.cause?.message)
            Mockito.verify(first.projection, Mockito.times(1)).stop()
            third = Fixture()
            first.callback.onStop()
            assertTrue(first.owner.retired)
        } finally {
            second.owner.close()
            third?.owner?.close()
        }
    }

    @Test fun schedulingFailureIsReportedAndSubsequentTriggerCanRetry() {
        val projection = Mockito.mock(MediaProjection::class.java)
        val attempts = AtomicInteger()
        val stopped = CountDownLatch(1)
        val completed = CountDownLatch(1)
        Mockito.doAnswer { stopped.countDown(); null }.`when`(projection).stop()
        val owner = ProjectionOwner.create(160, Mockito.mock(PlaybackMute::class.java), { projection },
            launchCleanup = { name, action ->
                if (attempts.getAndIncrement() == 0) throw IllegalStateException("start")
                Thread({
                    try { action() } finally { if (name == "projection-cleanup-token") completed.countDown() }
                }, name).start()
            }) { }
        assertThrows(IOException::class.java) { owner.close() }
        // A later close retries any launch that could not be scheduled.
        assertThrows(IOException::class.java) { owner.close() }
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
        assertTrue(completed.await(2, TimeUnit.SECONDS))
        Mockito.verify(projection, Mockito.times(1)).stop()
    }

    @Test fun blockedDisplayDoesNotBlockAudioOrStopAndIsNotReleasedWhileInUse() {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val audio = CountDownLatch(1)
        f.createDisplay {
            entered.countDown()
            resume.await()
            f.display
        }
        Mockito.doAnswer { audio.countDown(); null }.`when`(f.mute).mute()
        val worker = Thread { f.owner.attach(f.surface, 640, 480) }
        try {
            worker.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            f.owner.mutePlayback(Settings())
            assertTrue(audio.await(2, TimeUnit.SECONDS))
            f.callback.onStop()
            assertTrue(f.stopped.await(2, TimeUnit.SECONDS))
            assertTrue(f.owner.retired)
            assertThrows(IOException::class.java) { f.owner.mutePlayback(Settings()) }
            Mockito.verify(f.display, Mockito.never()).release()
            Mockito.verify(f.projection, Mockito.never()).stop()
        } finally {
            resume.countDown()
            worker.join(2000)
            f.owner.close()
        }
        assertFalse(worker.isAlive)
        Mockito.verify(f.display, Mockito.times(1)).release()
        Mockito.verify(f.mute, Mockito.times(1)).close()
        Mockito.verify(f.projection, Mockito.times(1)).stop()
    }

    @Test fun blockedMuteDoesNotBlockVideoAndClosePublishesCancellationBeforeWaiting() {
        val f = Fixture()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        f.createDisplay { f.display }
        Mockito.doAnswer {
            entered.countDown()
            resume.await()
            null
        }.`when`(f.mute).mute()
        val worker = Thread { f.owner.mutePlayback(Settings()) }
        val closer = Thread {
            try { f.owner.close() } catch (e: Throwable) { error.set(e) }
            finally { returned.countDown() }
        }
        try {
            worker.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            f.owner.attach(f.surface, 640, 480)
            closer.start()
            assertTrue(returned.await(3, TimeUnit.SECONDS))
            assertTrue(error.get() is IOException)
            assertTrue(f.owner.retired)
            assertThrows(IOException::class.java) { f.owner.resize(100, 100) }
            Mockito.verify(f.mute, Mockito.never()).close()
            Mockito.verify(f.projection, Mockito.never()).stop()
        } finally {
            resume.countDown()
            worker.join(2000)
        }
        f.owner.close()
        Mockito.verify(f.display, Mockito.times(1)).release()
        Mockito.verify(f.mute, Mockito.times(1)).close()
        Mockito.verify(f.projection, Mockito.times(1)).stop()
    }

    @Test fun leasesFenceCleanupAndAllowDetachAfterStop() {
        val f = Fixture()
        f.createDisplay { f.display }
        val video = f.owner.acquireCaptureLease(1)
        val audio = f.owner.acquireCaptureLease(2)
        f.owner.attach(f.surface, 640, 480)
        f.callback.onStop()
        f.owner.detach()
        Mockito.verify(f.display).surface = null
        Mockito.verify(f.display, Mockito.never()).release()
        Mockito.verify(f.mute, Mockito.never()).close()
        assertThrows(IOException::class.java) { f.owner.acquireCaptureLease(1) }
        video.close()
        video.close()
        audio.close()
        f.owner.close()
        Mockito.verify(f.display, Mockito.times(1)).release()
        Mockito.verify(f.mute, Mockito.times(1)).close()
        Mockito.verify(f.projection, Mockito.times(1)).unregisterCallback(f.callback)
        Mockito.verify(f.projection, Mockito.times(1)).stop()
    }

    @Test fun oneQuarantinedOwnerAllowsNewVideoButTwoExhaustAdmissionBeforeGrant() {
        val first = Fixture()
        val lease = first.owner.acquireCaptureLease(2)
        var second: Fixture? = null
        var third: Fixture? = null
        try {
            first.callback.onStop()
            val next = Fixture()
            second = next
            next.createDisplay { next.display }
            next.owner.attach(next.surface, 640, 480)
            val requested = AtomicInteger()
            val error = assertThrows(IOException::class.java) {
                ProjectionOwner.create(160, Mockito.mock(PlaybackMute::class.java), {
                    requested.incrementAndGet()
                    Mockito.mock(MediaProjection::class.java)
                }) { }
            }
            assertTrue(error.message!!.contains("cleanup is pending for two sessions"))
            assertEquals(0, requested.get())
            Mockito.verify(first.mute, Mockito.never()).close()
            lease.close()
            first.owner.close()
            third = Fixture()
        } finally {
            lease.close()
            first.owner.close()
            second?.owner?.close()
            third?.owner?.close()
        }
    }

    @Test fun failureObtainingGrantReturnsAdmission() {
        val first = Fixture()
        var second: Fixture? = null
        try {
            assertThrows(IOException::class.java) {
                ProjectionOwner.create(160, Mockito.mock(PlaybackMute::class.java), {
                    throw IOException("grant failed")
                }) { }
            }
            second = Fixture()
        } finally {
            first.owner.close()
            second?.owner?.close()
        }
    }

    @Test fun failedRegistrationKeepsAdmissionUntilItsGrantIsStopped() {
        val projection = Mockito.mock(MediaProjection::class.java)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val cleanupThread = AtomicReference<Thread?>()
        val mute = Mockito.mock(PlaybackMute::class.java)
        Mockito.doAnswer { invocation ->
            invocation.getArgument<MediaProjection.Callback>(0).onStop()
            throw IllegalStateException("registration failed")
        }.`when`(projection).registerCallback(
            Mockito.any(MediaProjection.Callback::class.java), Mockito.any(Handler::class.java))
        Mockito.doAnswer {
            cleanupThread.set(Thread.currentThread())
            entered.countDown()
            resume.await()
            null
        }.`when`(projection).stop()
        var second: Fixture? = null
        var recovered: Fixture? = null
        try {
            assertThrows(IllegalStateException::class.java) {
                ProjectionOwner.create(160, mute, { projection }) { }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            second = Fixture()
            val requested = AtomicInteger()
            assertThrows(IOException::class.java) {
                ProjectionOwner.create(160, Mockito.mock(PlaybackMute::class.java), {
                    requested.incrementAndGet()
                    projection
                }) { }
            }
            assertEquals(0, requested.get())
            resume.countDown()
            cleanupThread.get()!!.join(2000)
            assertFalse(cleanupThread.get()!!.isAlive)
            recovered = Fixture()
        } finally {
            resume.countDown()
            cleanupThread.get()?.join(2000)
            second?.owner?.close()
            recovered?.owner?.close()
        }
        Mockito.verify(mute, Mockito.times(1)).close()
        Mockito.verify(projection, Mockito.times(1)).stop()
    }

    @Test fun blockedMuteDoesNotPreventVideoOnlyOwnersFromStartingAndRetiring() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("projection-owner-mute", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val audio = Mockito.mock(AudioManager::class.java)
        val muted = AtomicBoolean()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>()
        Mockito.`when`(audio.isStreamMute(AudioManager.STREAM_MUSIC)).thenAnswer { muted.get() }
        Mockito.`when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC)).thenReturn(7)
        Mockito.doAnswer { invocation ->
            if (invocation.getArgument<Int>(1) == AudioManager.ADJUST_MUTE) {
                entered.countDown()
                resume.await()
                muted.set(true)
            } else muted.set(false)
            null
        }.`when`(audio).adjustStreamVolume(
            Mockito.eq(AudioManager.STREAM_MUSIC), Mockito.anyInt(), Mockito.anyInt())
        val first = Fixture(PlaybackMute(audio, preferences))
        var second: Fixture? = null
        var third: Fixture? = null
        val worker = Thread {
            try { first.owner.mutePlayback(Settings()) } catch (error: Throwable) { workerFailure.set(error) }
        }
        try {
            worker.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val video = Fixture(PlaybackMute(audio, preferences))
            second = video
            video.createDisplay { video.display }
            video.owner.attach(video.surface, 640, 480)
            video.owner.close()
            Mockito.verify(video.projection, Mockito.times(1)).stop()
            // A second video-only owner must still fit while the original mute is stuck.
            val another = Fixture(PlaybackMute(audio, preferences))
            third = another
            another.owner.close()
            PlaybackMute.recoverAsync(context) { throw AssertionError(it) }
        } finally {
            resume.countDown()
            worker.join(2000)
            first.owner.close()
            second?.owner?.close()
            third?.owner?.close()
        }
        assertNull(workerFailure.get())
        assertFalse(muted.get())
        assertFalse(preferences.getBoolean("restore-media-mute", false))
    }

    private class Fixture(val mute: PlaybackMute = Mockito.mock(PlaybackMute::class.java)) {
        val projection = Mockito.mock(MediaProjection::class.java)
        val display = Mockito.mock(VirtualDisplay::class.java)
        val surface = Mockito.mock(Surface::class.java)
        val stopped = CountDownLatch(1)
        lateinit var callback: MediaProjection.Callback
        val owner: ProjectionOwner

        init {
            Mockito.doAnswer { invocation ->
                callback = invocation.getArgument(0)
                null
            }.`when`(projection).registerCallback(
                Mockito.any(MediaProjection.Callback::class.java), Mockito.any(Handler::class.java))
            owner = ProjectionOwner.create(160, mute, { projection }) { stopped.countDown() }
        }

        fun createDisplay(action: () -> VirtualDisplay) {
            Mockito.`when`(projection.createVirtualDisplay(
                Mockito.anyString(), Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt(),
                Mockito.any(Surface::class.java), Mockito.isNull(), Mockito.isNull()
            )).thenAnswer { action() }
        }
    }
}
