package dev.redrain.cast.capture

import android.content.ComponentName
import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import dev.screencopy.sender.PlaybackMute
import dev.screencopy.sender.ProjectionOwner
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.VideoFormat
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeometryTraceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val token = "e".repeat(32)
    private lateinit var root: File

    @Before fun setup() {
        GeometryTrace.initialize(context)
        GeometryTrace.flushForTests().get(3, TimeUnit.SECONDS)
        root = File(context.noBackupFilesDir, "geometry-trace")
    }

    @After fun cleanup() { command("delete") }

    private fun command(operation: String, ticket: Boolean = true, value: String = token,
        issuedMs: Long = System.currentTimeMillis(), durationMs: Long = 60_000): String {
        if (ticket) File(root, "command.json").writeText(JSONObject().put("token", value)
            .put("operation", operation).put("issuedMs", issuedMs).put("durationMs", durationMs).toString())
        val result = CompletableFuture<String>()
        GeometryTrace.command(value) { result.complete(it) }
        return result.get(3, TimeUnit.SECONDS)
    }

    private fun report() = JSONObject(File(root, "sample-$token.json").readText())

    @Test fun preparedCaptureTracePublishesOnlyForCurrentInstalledBindingOutsideStateLocks() {
        assertEquals("OK", command("start"))
        val owner = Any()
        val playbackLock = Any()
        val laneLock = Any()
        val firstFormat = VideoFormat("video/avc", 640, 360, emptyList(), 30)
        val currentFormat = firstFormat.copy(width = 1280, height = 720)
        val old = PrivateVideoCapture.prepareConfiguration(owner, 5, 1, firstFormat) { true }
        val current = PrivateVideoCapture.prepareConfiguration(owner, 5, 2, currentFormat) {
            assertFalse(Thread.holdsLock(playbackLock))
            assertFalse(Thread.holdsLock(laneLock))
            true
        }
        try {
            synchronized(playbackLock) {
                synchronized(laneLock) {
                    PrivateVideoCapture.bind(old)
                    PrivateVideoCapture.bind(current)
                }
            }
            PrivateVideoCapture.publishConfiguration(old)
            PrivateVideoCapture.publishConfiguration(current)
            val notCurrent = PrivateVideoCapture.prepareConfiguration(owner, 5, 3, currentFormat) { false }
            PrivateVideoCapture.bind(notCurrent)
            PrivateVideoCapture.publishConfiguration(notCurrent)
            val retiring = PrivateVideoCapture.prepareConfiguration(owner, 5, 4, firstFormat) {
                PrivateVideoCapture.bind(notCurrent)
                true
            }
            PrivateVideoCapture.bind(retiring)
            PrivateVideoCapture.publishConfiguration(retiring)
            assertEquals("OK", command("finish"))
            val events = report().getJSONArray("events")
            assertEquals(1, events.length())
            val event = events.getJSONObject(0)
            assertEquals("receiver.configure", event.getString("event"))
            assertEquals(1280, event.getInt("a"))
            assertEquals(720, event.getInt("b"))
            assertEquals(System.identityHashCode(currentFormat), event.getInt("relatedOwnerId"))
        } finally { PrivateVideoCapture.invalidate(owner) }
    }

    @Test fun privateTicketPermissionExpiryAndBoundsAreRequired() {
        val info = context.packageManager.getReceiverInfo(ComponentName(context, GeometryControlReceiver::class.java), 0)
        assertTrue(info.exported)
        assertEquals("android.permission.DUMP", info.permission)
        assertEquals("PRIVATE_TICKET_REQUIRED", command("start", ticket = false))
        assertEquals("OPT_IN_EXPIRED", command("start", issuedMs = System.currentTimeMillis() - 11_000))
        assertEquals("INVALID_DURATION", command("start", durationMs = 60_001))
        assertEquals("INVALID_DURATION", command("start", durationMs = 0))
        assertFalse(File(root, "command.json").exists())
        assertEquals("INVALID_TOKEN", command("start", ticket = false, value = "../invalid"))
        assertFalse(GeometryTrace.enabled)
    }

    @Test fun rollingCapabilityIsNonMutatingAndRequiresItsOwnBoundedConsent() {
        assertEquals("PRIVATE_TICKET_REQUIRED", command("capabilities", ticket = false))
        assertEquals("OK", command("capabilities"))
        assertFalse(GeometryTrace.enabled)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertEquals("INVALID_DURATION", command("start-rolling", durationMs = 900_001))
        assertEquals("INVALID_DURATION", command("start-rolling", durationMs = 0))
        assertEquals("OK", command("start-rolling", durationMs = 900_000))
        GeometryTrace.event(this, "kept")
        val status = File(root, "status.json").readBytes()
        assertEquals("OK", command("capabilities", value = "f".repeat(32)))
        assertArrayEquals(status, File(root, "status.json").readBytes())
        assertTrue(GeometryTrace.enabled)
        assertEquals("OK", command("finish"))
        assertEquals("explicit-finish", report().getString("stopReason"))
        assertEquals(1, report().getJSONArray("events").length())
    }

    @Test fun rollingFinishAfterReproductionRetainsLatestEventsAndActualCoverage() {
        assertEquals("OK", command("start-rolling", durationMs = 600_000))
        repeat(GeometryTrace.ROLLING_LIMIT + 9) { GeometryTrace.event(this, "lead-in", it) }
        GeometryTrace.event(this, "reproduced", 123)
        assertEquals("OK", command("finish"))
        assertFalse(GeometryTrace.enabled)
        val trace = report()
        val events = trace.getJSONArray("events")
        assertEquals("rolling", trace.getString("mode"))
        assertEquals(GeometryTrace.ROLLING_LIMIT, events.length())
        assertEquals(10, trace.getInt("overwrittenReservations"))
        assertEquals(10, trace.getInt("overwrittenEntries"))
        assertEquals(0, trace.getInt("dropped"))
        assertEquals(0, trace.getInt("unpublishedAtFinish"))
        assertEquals(0, trace.getInt("contentionDrops"))
        assertEquals(0, trace.getInt("oversizedEvents"))
        for (index in 0 until events.length())
            assertEquals(index + 10, events.getJSONObject(index).getInt("sequence"))
        assertEquals("reproduced", events.getJSONObject(events.length() - 1).getString("event"))
        assertEquals(events.getJSONObject(0).getLong("monotonicNs"), trace.getLong("oldestRetainedMonotonicNs"))
        assertEquals(events.getJSONObject(events.length() - 1).getLong("monotonicNs"),
            trace.getLong("newestRetainedMonotonicNs"))
        assertEquals(300, trace.getInt("retentionSeconds"))
        val saved = File(root, "sample-$token.json").readBytes()
        val view = Mockito.mock(TextureView::class.java)
        GeometryTrace.layout("after-finish", view, view, 1.0, 0)
        Mockito.verifyNoInteractions(view)
        assertArrayEquals(saved, File(root, "sample-$token.json").readBytes())
        assertEquals("OK", command("finish"))
        assertEquals("OK", command("delete"))
        assertFalse(File(root, "sample-$token.json").exists())
    }

    @Test fun expiredRollingAdmissionDoesNotMeasureAndSafetyCompletionIsFenced() {
        val window = GeometryTrace.Window(token, System.nanoTime() - 1, rolling = true)
        val field = GeometryTrace::class.java.getDeclaredField("active").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val active = field.get(GeometryTrace) as java.util.concurrent.atomic.AtomicReference<GeometryTrace.Window?>
        active.set(window)
        val view = Mockito.mock(TextureView::class.java)
        GeometryTrace.layout("expired", view, view, 1.0, 0)
        assertNull(GeometryTrace.beginTraversal(view, "texture", "measure"))
        Mockito.verifyNoInteractions(view)
        val expire = GeometryTrace::class.java.getDeclaredMethod("expire", GeometryTrace.Window::class.java)
            .apply { isAccessible = true }
        expire.invoke(GeometryTrace, window)
        assertFalse(GeometryTrace.enabled)
        assertEquals("safety-expired", report().getString("stopReason"))
        assertEquals(0, report().getJSONArray("events").length())
        assertEquals("OK", command("start-rolling"))
        expire.invoke(GeometryTrace, window)
        assertTrue(GeometryTrace.enabled)
        assertEquals("OK", command("cancel"))
        assertFalse(GeometryTrace.enabled)
        assertFalse(File(root, "sample-$token.json").exists())
    }

    @Test fun concurrentRollingOverflowExportsLatestReservationsInSequenceOrder() {
        assertEquals("OK", command("start-rolling"))
        val threads = Executors.newFixedThreadPool(8)
        try {
            val jobs = (0 until 8).map { producer ->
                threads.submit { repeat(4000) { GeometryTrace.event(this, "parallel", producer, it) } }
            }
            jobs.forEach { it.get(20, TimeUnit.SECONDS) }
        } finally { threads.shutdownNow() }
        GeometryTrace.event(this, "repro-complete")
        assertEquals("OK", command("finish"))
        val trace = report()
        val events = trace.getJSONArray("events")
        assertEquals(32_001, trace.getInt("reserved"))
        assertEquals(GeometryTrace.ROLLING_LIMIT, events.length())
        assertEquals(0, trace.getInt("unpublishedAtFinish"))
        assertEquals(0, trace.getInt("contentionDrops"))
        for (index in 0 until events.length())
            assertEquals(32_001 - GeometryTrace.ROLLING_LIMIT + index,
                events.getJSONObject(index).getInt("sequence"))
        assertEquals("repro-complete", events.getJSONObject(events.length() - 1).getString("event"))
    }

    @Test fun oversizedRollingEventIsCountedWithoutEscapingOrPublishingAnUnboundedEntry() {
        assertEquals("OK", command("start-rolling"))
        GeometryTrace.event(this, "x".repeat(GeometryTraceBuffer.MAX_EVENT_BYTES + 1))
        assertEquals("OK", command("finish"))
        val trace = report()
        assertEquals(1, trace.getInt("oversizedEvents"))
        assertEquals(1, trace.getInt("unpublishedAtFinish"))
        assertEquals(0, trace.getJSONArray("events").length())
        assertEquals(-1L, trace.getLong("oldestRetainedMonotonicNs"))
    }

    @Test fun inactiveAndFinishedHooksNeverReadViewsOrSurfaceOrWriteFiles() {
        val texture = Mockito.mock(TextureView::class.java)
        val box = Mockito.mock(View::class.java)
        val surface = Mockito.mock(SurfaceTexture::class.java)
        val display = Mockito.mock(VirtualDisplay::class.java)
        fun hooks() {
            GeometryTrace.event(texture, "disabled")
            GeometryTrace.layout("disabled", texture, box, 1.0, 0)
            GeometryTrace.receiverFrame(surface, texture, box, 1.0, 0)
            GeometryTrace.senderFrame(texture, 1, 1, 0, 123, FloatArray(0))
            GeometryTrace.virtualDisplay(texture, "disabled", 1, 1, display)
            val traversal = GeometryTrace.beginTraversal(texture, "texture", "measure", 1, 1)
            assertNull(traversal)
            GeometryTrace.endTraversal(traversal, texture)
        }
        hooks()
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertEquals("OK", command("start"))
        assertEquals("OK", command("finish"))
        val before = File(root, "sample-$token.json").readBytes()
        hooks()
        Mockito.verifyNoInteractions(texture, box, surface, display)
        assertArrayEquals(before, File(root, "sample-$token.json").readBytes())
        assertEquals(0, report().getJSONArray("events").length())
    }

    @Test fun finishFencesOwnershipAndRecordsCorrelationWithoutChangingGeometry() {
        val owner = Any()
        val related = Any()
        assertEquals("OK", command("start"))
        assertEquals("BUSY", command("start"))
        GeometryTrace.event(owner, "sender.buffer.resize.post", 2340, 1080, 1,
            ptsUs = 1234567, related = related, timeNs = 7654321)
        assertEquals("TOKEN_MISMATCH", command("finish", value = "f".repeat(32)))
        assertTrue(GeometryTrace.enabled)
        assertEquals("OK", command("finish"))
        assertFalse(GeometryTrace.enabled)
        val item = report().getJSONArray("events").getJSONObject(0)
        assertEquals(System.identityHashCode(owner), item.getInt("ownerId"))
        assertEquals(System.identityHashCode(related), item.getInt("relatedOwnerId"))
        assertEquals(1234567, item.getLong("ptsUs"))
        assertEquals(7654321, item.getLong("relatedTimeNs"))
        assertEquals(2340, item.getInt("a"))
        assertEquals("OK", command("finish"))
        assertEquals("OK", command("delete"))
        assertFalse(File(root, "sample-$token.json").exists())
    }

    @Test fun actualMeasurementsAndRequestedFitDivergenceAreCapturedReadOnly() {
        val box = FrameLayout(context)
        box.layout(0, 0, 2283, 1080)
        val texture = TextureView(context)
        box.addView(texture, FrameLayout.LayoutParams(1080, 1920))
        texture.measure(View.MeasureSpec.makeMeasureSpec(607, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
        texture.layout(838, 0, 1445, 1080)
        texture.rotation = 270f
        val requested = texture.isLayoutRequested
        assertEquals("OK", command("start"))
        GeometryTrace.layout("receiver.fit.after", texture, box, 1080.0 / 1920, 270)
        assertEquals("OK", command("finish"))
        val item = report().getJSONArray("events").getJSONObject(0)
        assertEquals("receiver.fit.after", item.getString("event"))
        assertEquals("[607,1080]", item.getJSONArray("measured").toString())
        assertEquals("[1080,1920]", item.getJSONArray("requested").toString())
        assertEquals("[1920,1080]", item.getJSONArray("expectedRotatedFitSize").toString())
        assertEquals(607, texture.width)
        assertEquals(1080, texture.height)
        assertEquals(270f, texture.rotation, 0f)
        assertEquals(requested, texture.isLayoutRequested)
    }

    @Test fun concurrentProducersAreBoundedAndNeverOverwriteAcceptedEvents() {
        assertEquals("OK", command("start"))
        val threads = Executors.newFixedThreadPool(4)
        try {
            val jobs = (0 until 4).map { producer ->
                threads.submit { repeat(800) { GeometryTrace.event(this, "test", producer, it) } }
            }
            jobs.forEach { it.get(3, TimeUnit.SECONDS) }
        } finally { threads.shutdownNow() }
        assertEquals("OK", command("finish"))
        val trace = report()
        assertEquals(3200, trace.getInt("reserved"))
        assertEquals(3200 - GeometryTrace.LIMIT, trace.getInt("dropped"))
        assertEquals(0, trace.getInt("unpublishedAtFinish"))
        val entries = trace.getJSONArray("events")
        assertEquals(GeometryTrace.LIMIT, entries.length())
        for (index in 0 until entries.length()) assertEquals(index, entries.getJSONObject(index).getInt("sequence"))
        assertTrue(File(root, "sample-$token.json").length() < 4 * 1024 * 1024)
    }

    @Test fun virtualDisplayHooksBracketTheExistingCallAndIdentifyTheActualProjection() {
        val projection = Mockito.mock(MediaProjection::class.java)
        val virtual = Mockito.mock(VirtualDisplay::class.java)
        val display = Mockito.mock(Display::class.java)
        val surface = Mockito.mock(Surface::class.java)
        Mockito.`when`(virtual.display).thenReturn(display)
        Mockito.`when`(display.displayId).thenReturn(214)
        Mockito.`when`(projection.createVirtualDisplay("RedrainCast", 1080, 2340, 160,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)).thenReturn(virtual)
        val owner = ProjectionOwner.create(160, Mockito.mock(PlaybackMute::class.java), { projection },
            launchCleanup = { _, action -> action() }) {}
        try {
            assertEquals("OK", command("start"))
            owner.attach(surface, 1080, 2340)
            owner.resize(2340, 1080)
            assertEquals("OK", command("finish"))
            Mockito.verify(virtual, Mockito.times(1)).resize(2340, 1080, 160)
            val entries = report().getJSONArray("events")
            assertEquals(4, entries.length())
            assertEquals("sender.vd.attach.begin", entries.getJSONObject(0).getString("event"))
            assertEquals("sender.vd.attach.end", entries.getJSONObject(1).getString("event"))
            assertEquals("sender.vd.resize.begin", entries.getJSONObject(2).getString("event"))
            assertEquals("sender.vd.resize.end", entries.getJSONObject(3).getString("event"))
            for (index in 1 until entries.length()) {
                assertEquals(214, entries.getJSONObject(index).getInt("virtualDisplayId"))
                assertEquals(System.identityHashCode(owner), entries.getJSONObject(index).getInt("ownerId"))
            }
            assertEquals("OK", command("start"))
            Mockito.`when`(virtual.display).thenThrow(IllegalStateException("diagnostic getter unavailable"))
            owner.resize(1080, 2340)
            assertEquals("OK", command("finish"))
            Mockito.verify(virtual, Mockito.times(1)).resize(1080, 2340, 160)
            assertEquals(2, report().getInt("measurementFailures"))
        } finally { owner.close() }
    }

    @Test fun cancellationAndProcessInitializationDoNotResumeOrPublishOldConsent() {
        assertEquals("OK", command("start"))
        GeometryTrace.event(this, "discard")
        assertEquals("OK", command("cancel"))
        assertFalse(GeometryTrace.enabled)
        assertFalse(File(root, "sample-$token.json").exists())
        assertEquals("OK", command("start"))
        GeometryTrace.initialize(context)
        GeometryTrace.flushForTests().get(3, TimeUnit.SECONDS)
        assertFalse(GeometryTrace.enabled)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertEquals("TOKEN_MISMATCH", command("finish"))
    }

    @Test fun failedPurgeRetainsRetryOwnershipAndBlocksNewTrace() {
        assertEquals("OK", command("start"))
        assertEquals("OK", command("finish"))
        val folder = File(root, "sample-stuck").apply { mkdir() }
        val child = File(folder, "child").apply { writeText("private") }
        try {
            assertEquals("CLEANUP_FAILED", command("delete"))
            assertEquals("CLEANUP_FAILED", command("start"))
        } finally {
            child.delete()
            folder.delete()
        }
        assertEquals("OK", command("delete"))
        assertEquals("OK", command("start"))
    }

    @Test fun traversalSpecsResultsAndNestedParentsExplainRequestedMeasuredDivergenceReadOnly() {
        val box = GeometryTrace.frameLayout(context, "root")
        val video = GeometryTrace.frameLayout(context, "videoBox")
        val sdr = GeometryTrace.frameLayout(context, "sdrBox")
        val texture = GeometryTrace.textureView(context)
        box.addView(video, FrameLayout.LayoutParams(-1, -1))
        video.addView(sdr, FrameLayout.LayoutParams(-1, -1))
        sdr.addView(texture, FrameLayout.LayoutParams(1080, 1920))
        texture.rotation = 270f
        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        assertEquals("OK", command("start"))
        box.measure(exact(2283), exact(1080))
        box.layout(0, 0, 2283, 1080)
        texture.measure(exact(607), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST))
        texture.requestLayout()
        assertEquals("OK", command("finish"))
        val trace = report().getJSONArray("events")
        val events = (0 until trace.length()).map(trace::getJSONObject)
        val rootMeasure = events.first { it.getString("event") == "receiver.traversal.measure.begin" &&
            it.getString("role") == "root" }
        val sdrMeasure = events.first { it.getString("event") == "receiver.traversal.measure.begin" &&
            it.getString("role") == "sdrBox" }
        val nested = events.first { it.getString("event") == "receiver.traversal.measure.begin" &&
            it.getString("role") == "texture" }
        assertEquals(sdrMeasure.getInt("callId"), nested.getInt("parentCallId"))
        assertEquals(rootMeasure.getInt("callId"), nested.getInt("rootMeasureCallId"))
        assertEquals(System.identityHashCode(sdr), nested.getJSONObject("parent").getInt("ownerId"))
        val rootLayout = events.first { it.getString("event") == "receiver.traversal.layout.begin" &&
            it.getString("role") == "root" }
        assertEquals(rootMeasure.getInt("callId"), rootLayout.getInt("rootMeasureCallId"))
        val measured = events.last { it.getString("event") == "receiver.traversal.measure.end" &&
            it.getString("role") == "texture" }
        assertEquals(exact(607), measured.getJSONObject("widthSpec").getInt("raw"))
        assertEquals(View.MeasureSpec.EXACTLY, measured.getJSONObject("widthSpec").getInt("mode"))
        assertEquals(View.MeasureSpec.AT_MOST, measured.getJSONObject("heightSpec").getInt("mode"))
        assertEquals(1080, measured.getJSONObject("heightSpec").getInt("size"))
        assertEquals("[1080,1920]", measured.getJSONArray("requested").toString())
        assertEquals("[607,1080]", measured.getJSONArray("measured").toString())
        assertEquals("[2283,1080]", measured.getJSONObject("parent").getJSONArray("size").toString())
        assertEquals(270.0, measured.getDouble("rotation"), 0.0)
        assertTrue(measured.getBoolean("completed"))
        assertTrue(events.any { it.getString("event") == "receiver.traversal.request.end" &&
            it.getString("role") == "texture" && it.getBoolean("layoutRequested") })
        assertEquals(607, texture.measuredWidth)
        assertEquals(1080, texture.measuredHeight)
        assertEquals(1080, texture.layoutParams.width)
        assertTrue(texture.isLayoutRequested)
    }

    @Test fun tracedViewsKeepPlainGeometryWhenInactiveAndArmed() {
        for (armed in listOf(false, true)) {
            if (armed) assertEquals("OK", command("start"))
            val plainBox = FrameLayout(context)
            val plain = TextureView(context)
            plainBox.addView(plain, FrameLayout.LayoutParams(-1, -1))
            val tracedBox = GeometryTrace.frameLayout(context, "root")
            val traced = GeometryTrace.textureView(context)
            tracedBox.addView(traced, FrameLayout.LayoutParams(-1, -1))
            for ((width, height) in listOf(1080 to 2283, 2283 to 1080)) for (rotation in listOf(0, 270)) {
                for ((box, texture) in listOf(plainBox to plain, tracedBox to traced)) {
                    box.layout(0, 0, width, height)
                    org.screencopy.receiver.ui.VideoPresentation.fit(texture, box, 1080.0 / 1920, rotation)
                    box.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    box.layout(0, 0, width, height)
                }
                assertEquals(plain.measuredWidth, traced.measuredWidth)
                assertEquals(plain.measuredHeight, traced.measuredHeight)
                assertEquals(plain.left, traced.left)
                assertEquals(plain.top, traced.top)
                assertEquals(plain.rotation, traced.rotation, 0f)
                assertEquals(plain.isLayoutRequested, traced.isLayoutRequested)
            }
            if (!armed) assertTrue(root.listFiles().orEmpty().isEmpty())
        }
        assertEquals("OK", command("finish"))
        assertEquals(0, report().getInt("measurementFailures"))
    }

    @Test fun traversalGetterFailuresDoNotEscapeOrLeaveAParentScope() {
        val unavailable = Mockito.mock(View::class.java)
        Mockito.`when`(unavailable.layoutParams).thenThrow(IllegalStateException("diagnostic getter unavailable"))
        assertEquals("OK", command("start"))
        val failed = GeometryTrace.beginTraversal(unavailable, "texture", "measure", 1, 1)
        GeometryTrace.endTraversal(failed, unavailable)
        val healthy = View(context)
        val next = GeometryTrace.beginTraversal(healthy, "texture", "request")
        GeometryTrace.endTraversal(next, healthy)
        assertEquals("OK", command("finish"))
        assertEquals(2, report().getInt("measurementFailures"))
        val entries = report().getJSONArray("events")
        assertEquals(2, entries.length())
        assertEquals(-1, entries.getJSONObject(0).getInt("parentCallId"))
        assertEquals(-1, entries.getJSONObject(1).getInt("parentCallId"))
    }

    @Test fun frameworkMeasureFailureStillPropagatesAndUnwindsTraversal() {
        val box = GeometryTrace.frameLayout(context, "root")
        val failure = IllegalStateException("original framework failure")
        box.addView(object : View(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) { throw failure }
        })
        assertEquals("OK", command("start"))
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            box.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
        })
        val healthy = View(context)
        val next = GeometryTrace.beginTraversal(healthy, "texture", "request")
        GeometryTrace.endTraversal(next, healthy)
        assertEquals("OK", command("finish"))
        val entries = report().getJSONArray("events")
        val events = (0 until entries.length()).map(entries::getJSONObject)
        assertFalse(events.first { it.getString("event") == "receiver.traversal.measure.end" }.getBoolean("completed"))
        assertEquals(-1, events.last().getInt("parentCallId"))
    }

    @Test fun traversalScopesAndCachedRootMeasureCannotCrossConsentWindows() {
        val view = View(context)
        assertEquals("OK", command("start"))
        val old = checkNotNull(GeometryTrace.beginTraversal(view, "root", "measure", 1, 1))
        try {
            assertEquals("OK", command("finish"))
            assertEquals("OK", command("start"))
            val current = GeometryTrace.beginTraversal(view, "root", "layout",
                rootWindowId = old.windowId, rootMeasureId = old.id)
            GeometryTrace.endTraversal(current, view)
        } finally { GeometryTrace.endTraversal(old, view) }
        assertEquals("OK", command("finish"))
        val entries = report().getJSONArray("events")
        assertEquals(2, entries.length())
        for (index in 0 until entries.length()) {
            assertEquals(-1, entries.getJSONObject(index).getInt("parentCallId"))
            assertEquals(-1, entries.getJSONObject(index).getInt("rootMeasureCallId"))
        }
    }
}
