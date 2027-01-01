package org.screencopy.receiver.ui

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TableLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.screencopy.receiver.media.*
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PlaybackStatisticsOverlayTest {
    @Test fun footerHasTwoAdaptiveColumnsAndKeepsDeviceReleaseWithoutPlaybackData() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val originalRelease = android.os.Build.VERSION.RELEASE
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java,
                "RELEASE", "11.0.1")
            for (fontScale in listOf(1f, 1.3f)) {
                val config = android.content.res.Configuration(controller.get().resources.configuration).apply {
                    this.fontScale = fontScale
                }
                val context = controller.get().createConfigurationContext(config)
                val density = context.resources.displayMetrics.density
                for ((widthDp, heightDp) in listOf(320 to 800, 400 to 800, 800 to 360, 800 to 900)) {
                    val width = (widthDp * density).toInt()
                    val height = (heightDp * density).toInt()
                    val panel = PlaybackStatisticsOverlay(context).apply {
                        layoutParams = FrameLayout.LayoutParams(width, -2)
                    }
                    for (data in listOf(snapshot(), snapshot().copy(sampledAtMs = 0).forDisplay(10000), null)) {
                        panel.show(data, width, height, unavailableWhenNull = true)
                        panel.measure(View.MeasureSpec.makeMeasureSpec(panel.layoutParams.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        panel.layout(0, 0, panel.measuredWidth, panel.measuredHeight)
                        val footer = panel.findViewWithTag<TableLayout>("statisticsFooter")
                        assertEquals(2, (footer.getChildAt(0) as ViewGroup).childCount)
                        assertEquals(listOf("state", "androidVersion"),
                            panel.display!!.footer.map { it.id })
                        assertEquals(data?.input?.state ?: context.getString(dev.redrain.cast.R.string.rc_statistics_data_unavailable),
                            panel.findViewWithTag<TextView>("value:state").text.toString())
                        assertEquals("11.0.1", panel.findViewWithTag<TextView>("value:androidVersion").text.toString())
                        for (row in 0 until footer.childCount) {
                            val cells = footer.getChildAt(row) as ViewGroup
                            for (column in 0 until cells.childCount) {
                                val cell = cells.getChildAt(column) as TextView
                                assertTrue(cell.width > 0 && cell.height > 0)
                                assertTrue(cell.layout.height <= cell.height - cell.compoundPaddingTop - cell.compoundPaddingBottom)
                                repeat(cell.lineCount) { line ->
                                    assertEquals(0, cell.layout.getEllipsisCount(line))
                                    assertTrue("Clipped footer at $widthDp/$fontScale: ${cell.text}",
                                        cell.layout.getLineRight(line) <= cell.width -
                                            cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java,
                "RELEASE", originalRelease)
            controller.pause().stop().destroy()
        }
    }

    @Test fun audioRecoveryCauseIsHiddenUntilPresentAndShowsOrigin() {
        val base = snapshot()
        assertNull(PlaybackStatisticsText.display(base, 800, 900).audio
            .firstOrNull { it.id == "audioRecovery" })
        for ((origin, expected) in listOf(
            "receiver" to "Receiver · q1 byte limit",
            "sender" to "Sender · audio preroll capacity")) {
            val cause = expected.substringAfter("· ").replace(' ', '_')
            val withCause = base.copy(input = base.input.copy(
                audioRecovery = AudioRecoveryStatistics(origin, cause)))
            assertEquals(expected, PlaybackStatisticsText.display(withCause, 800, 900).audio
                .single { it.id == "audioRecovery" }.value)
        }

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val overlay = PlaybackStatisticsOverlay(controller.get())
            overlay.show(base, 800, 900)
            assertNull(overlay.findViewWithTag<TextView>("value:audioRecovery"))
            val recovered = base.copy(input = base.input.copy(
                audioRecovery = AudioRecoveryStatistics("receiver", "retained_reservation_bytes")))
            overlay.show(recovered, 800, 900)
            assertEquals("Receiver · retained reservation bytes",
                checkNotNull(overlay.findViewWithTag<TextView>("value:audioRecovery")).text.toString())
            overlay.show(base, 800, 900)
            assertNull(overlay.findViewWithTag<TextView>("value:audioRecovery"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun bitrateUnitsRenderInNormalAndCompactPanelsAndClearWithUnavailableAudio() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for ((widthDp, heightDp) in listOf(800 to 800, 400 to 800, 800 to 360)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val parent = FrameLayout(activity)
                val overlay = PlaybackStatisticsOverlay(activity)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                for ((rate, expected) in listOf(0.128 to "128.0 kbps", 0.0 to "0.0 kbps", null to "N/A")) {
                    overlay.show(snapshot().copy(audioMbps = rate, videoMbps = 0.48), width, height)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    val audio = checkNotNull(overlay.findViewWithTag<TextView>("value:audioBitrate"))
                    val video = checkNotNull(overlay.findViewWithTag<TextView>("value:videoBitrate"))
                    val configured = checkNotNull(overlay.findViewWithTag<TextView>("value:configuredBitrate"))
                    assertEquals(expected, audio.text.toString())
                    assertEquals("0.5 Mbps", video.text.toString())
                    assertEquals("8.0 Mbps", configured.text.toString())
                    assertTrue(overlay.text.contains("Audio bitrate: $expected"))
                    for (cell in listOf(audio, video, configured)) {
                        assertTrue(cell.width > 0 && cell.height > 0)
                        assertTrue(cell.layout.getLineRight(0) <=
                            cell.width - cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                        assertEquals(0, cell.layout.getEllipsisCount(0))
                    }
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun arrivalJitterRendersInAudioAndUpdatesAcrossNormalAndNarrowLayouts() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for ((widthDp, heightDp) in listOf(800 to 800, 400 to 800, 800 to 360)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val parent = FrameLayout(activity)
                val overlay = PlaybackStatisticsOverlay(activity)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                val original = snapshot()
                val audio = checkNotNull(original.input.audio)
                for ((jitter, expected) in listOf(12.34 to "12.3 (60.3) ms", 0.0 to "0.0 (60.3) ms", null to "N/A",
                    3.26 to "3.3 (60.3) ms")) {
                    overlay.show(original.copy(input = original.input.copy(audio = audio.copy(arrivalJitterMs = jitter)),
                        arrivalJitterMaxMs = 60.3),
                        width, height)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    val section = overlay.findViewWithTag<ViewGroup>("section:AUDIO")
                    val label = checkNotNull(section.findViewWithTag<TextView>("label:arrivalJitterMs"))
                    val value = checkNotNull(section.findViewWithTag<TextView>("value:arrivalJitterMs"))
                    val compact = minOf(widthDp, heightDp) < 600
                    assertEquals(if (compact) "Jitter" else "Arrival jitter", label.text.toString())
                    assertEquals("Arrival jitter", label.contentDescription.toString())
                    assertEquals(expected, value.text.toString())
                    assertTrue(overlay.text.contains("Arrival jitter: $expected"))
                    assertTrue("Jitter row has no layout at ${widthDp}x$heightDp", label.width > 0 && value.width > 0)
                    for (cell in listOf(label, value)) {
                        assertTrue("Jitter text clipped at ${widthDp}x$heightDp: ${cell.text}",
                            cell.layout.height <= cell.height - cell.compoundPaddingTop - cell.compoundPaddingBottom)
                        repeat(cell.lineCount) { line ->
                            assertTrue(cell.layout.getLineRight(line) <=
                                cell.width - cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                            assertEquals(0, cell.layout.getEllipsisCount(line))
                        }
                    }
                }
                overlay.show(original.copy(input = original.input.copy(audio = null)), width, height)
                assertEquals("N/A", overlay.findViewWithTag<TextView>("value:arrivalJitterMs").text.toString())
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun requestedQ5SpeedRendersInNormalAndCompactPanelsAndClearsWhenMissingOrStale() {
        fun requesting(snapshot: PlaybackStatisticsSnapshot, basisPoints: Int) = snapshot.copy(
            input = snapshot.input.copy(audio = checkNotNull(snapshot.input.audio)
                .copy(requestedQ5ExtraBasisPoints = basisPoints)))
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val english = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                setLocale(Locale.US)
            })
            val density = english.resources.displayMetrics.density
            for ((widthDp, heightDp) in listOf(800 to 800, 400 to 800, 800 to 360)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val parent = FrameLayout(activity)
                val overlay = PlaybackStatisticsOverlay(english)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                val nominal = snapshot().copy(sampledAtMs = 1000)
                val active = requesting(nominal, 800)
                val missing = nominal.copy(input = nominal.input.copy(audio = null))
                for ((source, expected) in listOf(nominal to "1.00×", active to "1.08× · Catching up",
                    requesting(nominal, 1) to "1.0001× · Catching up",
                    requesting(nominal, 25) to "1.0025× · Catching up",
                    requesting(nominal, 50) to "1.01× · Catching up",
                    active.forDisplay(3501) to "N/A", active to "1.08× · Catching up", missing to "N/A")) {
                    overlay.show(source, width, height)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    val section = checkNotNull(overlay.findViewWithTag<ViewGroup>("section:AUDIO"))
                    val label = checkNotNull(section.findViewWithTag<TextView>("label:requestedQ5Speed"))
                    val value = checkNotNull(section.findViewWithTag<TextView>("value:requestedQ5Speed"))
                    assertEquals(if (minOf(widthDp, heightDp) < 600) "Q5 req. speed" else "Requested Q5 speed",
                        label.text.toString())
                    assertEquals("Requested Q5 speed", label.contentDescription.toString())
                    assertEquals(expected, value.text.toString())
                    assertTrue(overlay.text.contains("Requested Q5 speed: $expected"))
                    for (cell in listOf(label, value)) {
                        assertTrue(cell.width > 0 && cell.lineCount > 0)
                        assertEquals(cell.text.length, cell.layout.getLineEnd(cell.lineCount - 1))
                        assertTrue(cell.layout.height <= cell.height - cell.compoundPaddingTop - cell.compoundPaddingBottom)
                        repeat(cell.lineCount) { line ->
                            assertTrue(cell.layout.getLineRight(line) <=
                                cell.width - cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                            assertEquals(0, cell.layout.getEllipsisCount(line))
                        }
                    }
                }
            }
            val french = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                setLocale(Locale.FRANCE)
            })
            val localized = PlaybackStatisticsOverlay(french)
            localized.show(requesting(snapshot(), 1), 400, 800)
            assertTrue(localized.findViewWithTag<TextView>("value:requestedQ5Speed").text.startsWith("1,0001×"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun pcmBufferPeakRendersAndUpdatesInNormalAndCompactPanels() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
            densityDpi = 450
            fontScale = 1.15f
        }
        val context = activity.createConfigurationContext(configuration)
        try {
            for ((width, height) in listOf(2236 to 1080, 1013 to 2250)) {
                val parent = FrameLayout(context)
                val overlay = PlaybackStatisticsOverlay(context)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                val base = snapshot()
                val audio = checkNotNull(base.input.audio)
                for ((current, peak) in listOf(12.0 to 80.0, 0.0 to 0.0)) {
                    overlay.show(base.copy(input = base.input.copy(audio = audio.copy(bufferedMs = current,
                        bufferedPeakMs = peak, targetMs = 50.0))), width, height)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    val cell = checkNotNull(overlay.findViewWithTag<TextView>("value:pcmBufferTarget"))
                    val full = "$current ($peak) / 50.0 ms"
                    assertTrue(cell.text.toString() in listOf(full,
                        "$current($peak) / 50.0 ms", "$peak / 50.0 ms"))
                    assertEquals(full, cell.contentDescription.toString())
                    assertTrue(cell.layout.height <= cell.height - cell.compoundPaddingTop - cell.compoundPaddingBottom)
                    repeat(cell.lineCount) { line ->
                        assertTrue(cell.layout.getLineRight(line) <=
                            cell.width - cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                        assertEquals(0, cell.layout.getEllipsisCount(line))
                    }
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun onePlusLandscapeAudioValuesFitOneNativeLineAtNormalAndEnlargedFonts() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            for (scale in listOf(1f, 1.15f)) {
                val context = activity.createConfigurationContext(
                    android.content.res.Configuration(activity.resources.configuration).apply {
                        densityDpi = 480
                        fontScale = scale
                    })
                val parent = FrameLayout(context)
                val overlay = PlaybackStatisticsOverlay(context)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                val base = snapshot()
                val audio = checkNotNull(base.input.audio)
                for ((current, peak) in listOf(39.2 to 79.2, 0.0 to 0.0, 39.2 to 79.2)) {
                    overlay.show(base.copy(input = base.input.copy(audio = audio.copy(bufferedMs = current,
                        bufferedPeakMs = peak, targetMs = 50.0, silenceMs = 20.0, discardedMs = 131.0),
                        audioRecovery = AudioRecoveryStatistics("Receiver", "q1 pts span")),
                        recentSilenceMs = 10.0, recentDiscardedMs = 9.8, arrivalJitterMaxMs = 60.3), 2376, 1080)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(2376, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, 2376, 1080)
                    val expected = mapOf(
                        "pcmBufferTarget" to "$current ($peak) / 50.0 ms",
                        "arrivalJitterMs" to "12.3 (60.3) ms",
                        "insertedSilence" to "20.0 (last +10.0) ms",
                        "discardedPcm" to "131.0 (last +9.8) ms")
                    for ((id, full) in expected) {
                        val cell = checkNotNull(overlay.findViewWithTag<TextView>("value:$id"))
                        assertEquals(full, cell.contentDescription.toString())
                        assertEquals("Wrapped $id at font scale $scale: ${cell.text}", 1, cell.lineCount)
                        assertEquals(cell.text.length, cell.layout.getLineEnd(0))
                        assertEquals(0, cell.layout.getEllipsisCount(0))
                        assertTrue(cell.layout.getLineLeft(0) >= -1)
                        assertTrue(cell.layout.getLineRight(0) <= cell.width -
                            cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                        assertTrue(cell.layout.height <= cell.height -
                            cell.compoundPaddingTop - cell.compoundPaddingBottom)
                    }
                    val pcm = overlay.findViewWithTag<TextView>("value:pcmBufferTarget").text.toString()
                    assertTrue(pcm in listOf("$current ($peak) / 50.0 ms", "$current($peak) / 50.0 ms",
                        "$peak / 50.0 ms"))
                    assertTrue(overlay.findViewWithTag<TextView>("value:insertedSilence").text.toString() in
                        listOf("20.0 (last +10.0)", "20.0 (+10.0)"))
                    assertTrue(overlay.findViewWithTag<TextView>("value:discardedPcm").text.toString() in
                        listOf("131.0 (last +9.8)", "131.0 (+9.8)"))
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun wideAudioValuesRetainFullText() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply { densityDpi = 160 }
        val context = activity.createConfigurationContext(configuration)
        val parent = FrameLayout(context)
        val overlay = PlaybackStatisticsOverlay(context)
        parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(parent)
        try {
            val base = snapshot()
            val audio = checkNotNull(base.input.audio)
            overlay.show(base.copy(input = base.input.copy(audio = audio.copy(bufferedMs = 39.2,
                bufferedPeakMs = 79.2, targetMs = 50.0, silenceMs = 20.0, discardedMs = 131.0)),
                recentSilenceMs = 10.0, recentDiscardedMs = 9.8), 1100, 900)
            parent.measure(View.MeasureSpec.makeMeasureSpec(1100, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
            parent.layout(0, 0, 1100, 900)
            for ((id, expected) in mapOf(
                "pcmBufferTarget" to "39.2 (79.2) / 50.0 ms",
                "insertedSilence" to "20.0 (last +10.0) ms",
                "discardedPcm" to "131.0 (last +9.8) ms")) {
                val cell = checkNotNull(overlay.findViewWithTag<TextView>("value:$id"))
                assertEquals(expected, cell.text.toString())
                assertEquals(1, cell.lineCount)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun audioValuesShortenOnlyWhenNeededAndRestoreAfterResize() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val parent = FrameLayout(activity)
        val overlay = PlaybackStatisticsOverlay(activity)
        parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(parent)
        try {
            val base = snapshot()
            val audio = checkNotNull(base.input.audio)
            overlay.show(base.copy(input = base.input.copy(audio = audio.copy(bufferedMs = 39.2,
                bufferedPeakMs = 79.2, targetMs = 50.0, silenceMs = 20.0, discardedMs = 131.0)),
                recentSilenceMs = 10.0, recentDiscardedMs = 9.8), 800, 360)
            for ((id, compact, short) in listOf(
                Triple("pcmBufferTarget", "39.2 (79.2) / 50.0 ms", "79.2 / 50.0 ms"),
                Triple("insertedSilence", "20.0 (last +10.0)", "20.0 (+10.0)"),
                Triple("discardedPcm", "131.0 (last +9.8)", "131.0 (+9.8)"))) {
                val cell = checkNotNull(overlay.findViewWithTag<TextView>("value:$id"))
                fun fitWidth(text: String): Int = kotlin.math.ceil(maxOf(cell.paint.measureText(text),
                    android.text.Layout.getDesiredWidth(text, cell.paint))).toInt() +
                    cell.compoundPaddingLeft + cell.compoundPaddingRight + 2
                fun measure(width: Int) {
                    cell.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    cell.layout(0, 0, width, cell.measuredHeight)
                    assertEquals(1, cell.lineCount)
                    assertEquals(cell.text.length, cell.layout.getLineEnd(0))
                    assertEquals(0, cell.layout.getEllipsisCount(0))
                }
                measure(fitWidth(short))
                assertEquals(short, cell.text.toString())
                measure(fitWidth(compact))
                assertEquals(compact, cell.text.toString())
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun audioIncreasesShowLastPositiveValuesInNormalAndCompactPanelsWithoutClipping() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for ((widthDp, heightDp) in listOf(800 to 800, 400 to 800, 800 to 360)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val parent = FrameLayout(activity)
                val overlay = PlaybackStatisticsOverlay(activity)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                val base = snapshot()
                val audio = checkNotNull(base.input.audio)
                val compact = minOf(widthDp, heightDp) < 600
                fun assertField(id: String, full: String, short: String) {
                    val value = checkNotNull(overlay.findViewWithTag<TextView>("value:$id"))
                    val label = checkNotNull(overlay.findViewWithTag<TextView>("label:$id"))
                    val normal = if (compact) short else full
                    assertTrue(value.text.toString() in listOf(normal, normal.replace(" (last ", " (")))
                    assertEquals(full, value.contentDescription.toString())
                    assertEquals(if (compact) if (id == "insertedSilence") "Silence ms" else "Discard ms"
                        else if (id == "insertedSilence") "Inserted silence" else "Discarded PCM", label.text.toString())
                    assertTrue(overlay.text.contains(full))
                    assertTrue(value.width > 0 && value.height > 0)
                    repeat(value.lineCount) { line ->
                        assertTrue("Clipped ${value.text} at ${widthDp}x$heightDp",
                            value.layout.getLineRight(line) <= value.width - value.compoundPaddingLeft - value.compoundPaddingRight + 1)
                        assertEquals(0, value.layout.getEllipsisCount(line))
                    }
                }
                for ((silence, discard, text) in listOf(
                    Triple(null, null, "N/A" to "N/A"),
                    Triple(5.0, 2.5, "+5.0" to "+2.5"),
                    Triple(5.0, 0.0, "+5.0" to "N/A"))) {
                    val (silenceText, discardText) = text
                    overlay.show(base.copy(input = base.input.copy(audio = audio.copy(silenceMs = 470.0, discardedMs = 12.5)),
                        recentSilenceMs = silence, recentDiscardedMs = discard), width, height)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    assertField("insertedSilence", "470.0 (last $silenceText) ms", "470.0 (last $silenceText)")
                    assertField("discardedPcm", "12.5 (last $discardText) ms", "12.5 (last $discardText)")
                    assertTrue(overlay.text.contains("Silence/discard: total (last positive increase)"))
                }
                overlay.show(base.copy(input = base.input.copy(audio = null)), width, height)
                assertEquals("N/A", checkNotNull(overlay.findViewWithTag<TextView>("value:insertedSilence")).text.toString())
                assertEquals("N/A", checkNotNull(overlay.findViewWithTag<TextView>("value:discardedPcm")).text.toString())
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun accessibilityViewportKeepsPreviouslyVisibleTrackFields() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
            densityDpi = 160
            fontScale = 2f
        }
        val context = activity.createConfigurationContext(configuration)
        try {
            for ((width, height) in listOf(360 to 800, 800 to 360)) {
                val parent = FrameLayout(context)
                val overlay = PlaybackStatisticsOverlay(context)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                overlay.show(snapshot(), width, height)
                parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                parent.layout(0, 0, width, height)
                val video = listOf("videoCodec", "videoDynamicRange", "videoDecodeFormat", "presentationOutput",
                    "encodedSize", "captureLimit", "displayOutput") +
                    if (width < height) listOf("displayRefreshHz", "rotation", "videoBitrate", "configuredBitrate") else emptyList()
                val audio = listOf("audioFormat", "audioBitrate", "pcmBufferTarget", "devicePadding", "arrivalJitterMs") +
                    if (width < height) listOf("insertedSilence", "discardedPcm") else emptyList()
                for (id in video + audio) for (kind in listOf("label", "value")) {
                    val cell = overlay.findViewWithTag<TextView>("$kind:$id")
                    var y = cell.top
                    var ancestor = cell.parent
                    while (ancestor is View && ancestor !== parent) { y += ancestor.top; ancestor = ancestor.parent }
                    assertTrue("$kind:$id hidden at ${width}x$height: y=$y height=${cell.height}",
                        cell.height > 0 && y >= 0 && y + cell.height <= height)
                }
            }
        } finally { controller.pause().stop().destroy() }
    }
    private fun snapshot() = PlaybackStatisticsSnapshot(
        PlaybackStatisticsInput(7, 2, 3, "Playing", "h264", "raw", 888, 1920, 60,
            8_000_000, null, 270, "auto", 282, 200, 1_000_000, 500_000,
            VideoStatistics(282, 270, 14, 268, 1_234_000),
            AudioStatistics(89.6, 50.0, 12.0, 135.3, 5.0, 1_049_800, 2310.2, arrivalJitterMs = 12.34),
            EncodedQueueStatistics(2, 2048, 20000, 25, 8 * 1024 * 1024),
            EncodedQueueStatistics(1, 3840, 20000, 10, 512 * 1024), 78, 266, 125, 150),
        11.8, 11.8, 8.9, 0.04, 1.4, 25.0, 12.3, 0.0,
        submittedFps = 10.1, recentRendererDiscardPercent = 20.0)

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test fun unavailableGridClearsEveryPreviousValueAndAcceptsFreshData() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val overlay = PlaybackStatisticsOverlay(controller.get(), detailed = true)
            overlay.show(snapshot(), 800, 900)
            overlay.show(null, 800, 900, unavailableWhenNull = true)
            assertEquals(View.VISIBLE, overlay.visibility)
            val model = checkNotNull(overlay.display)
            val unknown = controller.get().getString(dev.redrain.cast.R.string.rc_stats_unknown)
            val fields = model.kpis + model.totals + model.video + model.audio + model.diagnostics
            assertTrue(fields.all { it.value == unknown })
            assertTrue(model.connections.all {
                listOf(it.queued, it.span, it.limits, it.lastActivity).all { value -> value == unknown } &&
                    it.rtt == if (it.id == "control") unknown else "—"
            })
            assertNull(overlay.findViewWithTag<View>("connection:header:5"))
            assertEquals(controller.get().getString(dev.redrain.cast.R.string.rc_statistics_data_unavailable),
                model.footer.single { it.id == "state" }.value)
            overlay.show(snapshot().copy(input = snapshot().input.copy(generation = 9)), 800, 900)
            assertEquals("9", overlay.findViewWithTag<TextView>("value:generation").text.toString())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun displayRefreshUpdatesAndClearsInCompactAndNormalPanels() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for (widthDp in listOf(400, 800)) {
                val overlay = PlaybackStatisticsOverlay(activity)
                val width = (widthDp * density).toInt()
                val height = (800 * density).toInt()
                for ((rate, expected) in listOf(60f to "60.00 Hz", 59.94f to "59.94 Hz", null to "N/A")) {
                    val sample = snapshot().copy(input = snapshot().input.copy(playbackEpoch = 5, occluded = true))
                    overlay.show(sample, width, height,
                        measurements = PlaybackDisplayMeasurements(displayRefreshHz = rate))
                    assertEquals(expected, overlay.findViewWithTag<TextView>("value:displayRefreshHz").text.toString())
                    assertEquals("2.3 s", overlay.findViewWithTag<TextView>("value:devicePlayed").text.toString())
                    assertEquals("2", overlay.findViewWithTag<TextView>("value:generation").text.toString())
                    assertEquals("270", overlay.findViewWithTag<TextView>("value:scheduledFrames").text.toString())
                    assertEquals("3", overlay.findViewWithTag<TextView>("value:audioEpoch").text.toString())
                    assertNull(overlay.findViewWithTag<View>("value:playbackEpoch"))
                    assertNull(overlay.findViewWithTag<View>("value:occluded"))
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun nativeRenderedGridFitsAllMetricsAndLastRowWithoutShrinkingOrClippingInnerText() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val container = FrameLayout(activity).apply { setBackgroundColor(Color.rgb(38, 72, 91)) }
        val overlay = PlaybackStatisticsOverlay(activity)
        container.addView(overlay, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START))
        activity.setContentView(container)
        val density = activity.resources.displayMetrics.density
        try {
            for ((widthDp, heightDp) in listOf(800 to 800, 1920 to 1080)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                overlay.show(snapshot(), width, height,
                    measurements = PlaybackDisplayMeasurements(displayRefreshHz = 59.94f))
                shadowOf(Looper.getMainLooper()).idle()
                container.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                container.layout(0, 0, width, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    container.draw(Canvas(bitmap))
                    val directory = java.io.File("build/reports/playback-statistics").apply { mkdirs() }
                    java.io.File(directory, "overlay-${widthDp}x$heightDp.png").outputStream().use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
                val textViews = descendants(overlay).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }
                assertTrue(overlay.text.contains("Playback statistics"))
                assertEquals("59.94 Hz", overlay.findViewWithTag<TextView>("value:displayRefreshHz").text.toString())
                assertFalse(overlay.text.contains("Network loss:"))
                assertNull(overlay.findViewWithTag<View>("value:networkLoss"))
                assertFalse(overlay.text.contains("DESIGN PREVIEW"))
                assertFalse(overlay.text.contains("Occluded:"))
                val complete = checkNotNull(overlay.display)
                for (field in complete.kpis + complete.totals + complete.video + complete.audio +
                    complete.footer) {
                    val cell = overlay.findViewWithTag<TextView>("value:${field.id}")
                    assertNotNull("Missing metric ${field.id}", cell)
                    assertTrue("Metric ${field.id} has no visible layout", cell.width > 0 && cell.height > 0)
                }
                complete.connections.forEach { connection ->
                    for (column in 0..5) {
                        val cell = overlay.findViewWithTag<TextView>("connection:${connection.id}:$column")
                        assertNotNull(cell)
                        assertTrue("Missing connection cell ${connection.id}:$column", cell.width > 0 && cell.height > 0)
                    }
                }
                descendants(overlay).filterIsInstance<TextView>().forEach {
                    assertTrue("Text cell has no measured area: ${it.text}", it.width > 0 && it.height > 0)
                }
                assertFalse(overlay.text.contains("Playback epoch:"))
                val kpiGrid = overlay.findViewWithTag<ViewGroup>("statisticsKpis")
                assertEquals(2, kpiGrid.childCount)
                val labels = kpiGrid.getChildAt(0) as ViewGroup
                assertEquals(5, labels.childCount)
                assertEquals(5, (kpiGrid.getChildAt(1) as ViewGroup).childCount)
                assertEquals("Submitted FPS", labels.getChildAt(2).contentDescription)
                assertEquals("Render callback FPS", labels.getChildAt(3).contentDescription)
                assertTrue(labels.getChildAt(4).tooltipText.toString().contains("submissions plus explicit discards"))
                val totalsGrid = overlay.findViewWithTag<ViewGroup>("statisticsTotals")
                val totalLabels = totalsGrid.getChildAt(0) as ViewGroup
                val totalValues = totalsGrid.getChildAt(1) as ViewGroup
                assertEquals(3, totalLabels.childCount)
                assertEquals(3, totalValues.childCount)
                assertEquals(listOf("Decoded", "Render callbacks", "Renderer discards"),
                    (0 until 3).map { (totalLabels.getChildAt(it) as TextView).text.toString() })
                val totalWidths = (0 until 3).map { totalValues.getChildAt(it).width }
                assertTrue(totalWidths.maxOrNull()!! - totalWidths.minOrNull()!! <= 1)
                for (index in 0 until 3) {
                    assertEquals(totalLabels.getChildAt(index).left, totalValues.getChildAt(index).left)
                    assertTrue(totalValues.top >= totalLabels.bottom)
                }
                assertTrue(overlay.findViewWithTag<View>("connectionTable") is ViewGroup)
                assertConnectionsAligned(overlay, allowWrapping = true)
                assertTrue("Panel clipped at ${widthDp}x$heightDp: ${overlay.height}>$height", overlay.height <= height)
                assertTrue("Panel should remain top-left and width-bounded", overlay.width <= minOf(width, (1100 * density).toInt()))
                for (text in textViews) {
                    val expectedSp = if (minOf(widthDp, heightDp) < 600) 10f else 16f
                    assertEquals(expectedSp * activity.resources.displayMetrics.scaledDensity, text.textSize, 0.1f)
                    assertFalse(text.isFocusable)
                    assertFalse(text.isClickable)
                    assertTrue("Missing native text layout: ${text.text}", text.layout != null)
                    val layout = text.layout
                    assertTrue("Inner text height clipped at ${widthDp}x$heightDp: ${text.text} layout=${layout.height}, view=${text.height}, padding=${text.compoundPaddingTop + text.compoundPaddingBottom}", layout.height <=
                        text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                    for (line in 0 until layout.lineCount) {
                        assertTrue("Inner line horizontally clipped: ${text.text}",
                            layout.getLineRight(line) <= text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1)
                        assertTrue("Inner line has ellipsis: ${text.text}", layout.getEllipsisCount(line) == 0)
                    }
                    var y = text.top
                    var parent = text.parent
                    while (parent is View && parent !== container) { y += parent.top; parent = parent.parent }
                    assertTrue("Last row outside canvas: ${text.text}", y + text.height <= height)
                }
                val videoValue = overlay.findViewWithTag<TextView>("value:videoCodec")
                val sizeValue = overlay.findViewWithTag<TextView>("value:encodedSize")
                assertEquals(videoValue.right, sizeValue.right)
                assertEquals(Gravity.END or Gravity.CENTER_VERTICAL, videoValue.gravity)
                val kpiValues = kpiGrid.getChildAt(1) as ViewGroup
                val kpiViews = (0 until 4).map { kpiValues.getChildAt(it) }
                assertTrue(kpiViews.maxOf { it.width } - kpiViews.minOf { it.width } <= 1)
                assertTrue(kpiViews.maxOf { it.top } - kpiViews.minOf { it.top } <= 1)
                assertFooterAligned(overlay)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun fullPhoneStatisticsUseDenseTextAndFitGalaxyCanvasAt115PercentFont() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
            densityDpi = 450
            fontScale = 1.15f
        }
        val context = activity.createConfigurationContext(configuration)
        val parent = FrameLayout(context).apply { setBackgroundColor(Color.rgb(38, 72, 91)) }
        val overlay = PlaybackStatisticsOverlay(context)
        parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(parent)
        try {
            for ((width, height) in listOf(2236 to 1080, 1080 to 2236)) {
                overlay.show(snapshot().copy(input = snapshot().input.copy(encodedWidth = 2496, encodedHeight = 1664,
                    video = VideoStatistics(12345678, 12345670, 125, 12345553, 1_234_000))),
                    width, height, measurements = PlaybackDisplayMeasurements(displayOutput = PixelDimensions(3840, 2160),
                        displayRefreshHz = 119.88f))
                shadowOf(Looper.getMainLooper()).idle()
                parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                parent.layout(0, 0, width, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    parent.draw(Canvas(bitmap))
                    val directory = java.io.File("build/reports/playback-statistics").apply { mkdirs() }
                    java.io.File(directory, "phone-full-dense-${width}x$height-font115.png").outputStream().use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
                assertNotNull(overlay.findViewWithTag<View>("statisticsKpis"))
                assertNotNull(overlay.findViewWithTag<View>("statisticsTotals"))
                assertNotNull(overlay.findViewWithTag<View>("connectionTable"))
                assertConnectionsAligned(overlay)
                for (id in listOf("decoded", "presented", "skipped")) {
                    val value = overlay.findViewWithTag<TextView>("value:$id")
                    assertEquals("Generation totals must not split digits: ${value.text}", 1, value.lineCount)
                }
                assertTrue(overlay.text.contains("Encoded size: 2496 × 1664"))
                assertFalse(overlay.text.contains("Network loss:"))
                assertNull(overlay.findViewWithTag<View>("label:networkLoss"))
                assertTrue(overlay.text.contains("Inserted silence"))
                assertTrue(overlay.text.contains("Device played"))
                assertFalse(overlay.text.contains("Occluded:"))
                assertFalse(overlay.text.contains("Render target"))
                assertNull(overlay.findViewWithTag<View>("value:renderTarget"))
                assertTrue(overlay.text.contains("Display mode: 3840 × 2160 px"))
                assertEquals("Display px", overlay.findViewWithTag<TextView>("label:displayOutput").text.toString())
                assertEquals("Display Hz", overlay.findViewWithTag<TextView>("label:displayRefreshHz").text.toString())
                assertEquals("119.88 Hz", overlay.findViewWithTag<TextView>("value:displayRefreshHz").text.toString())
                assertFalse(overlay.text.contains("App view size"))
                assertFooterAligned(overlay)
                assertTrue("Phone panel must leave part of the player uncovered: panel=${overlay.width}x${overlay.height}, canvas=${width}x$height",
                    overlay.width.toLong() * overlay.height < width.toLong() * height * 0.50)
                assertTrue(overlay.width <= (width * if (width > height) 0.65f else 0.9f).toInt())
                assertTrue("Full panel exceeds available height", overlay.height <= height)
                descendants(overlay).filterIsInstance<TextView>().forEach { text ->
                    assertEquals(10f * context.resources.displayMetrics.scaledDensity, text.textSize, 0.1f)
                    assertTrue("Full phone text clipped at ${width}x$height: ${text.text} layout=${text.layout.height} height=${text.height}", text.layout.height <=
                        text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                    repeat(text.lineCount) { line ->
                        assertTrue(text.layout.getLineRight(line) <= text.width - text.compoundPaddingLeft -
                            text.compoundPaddingRight + 1)
                        assertEquals(0, text.layout.getEllipsisCount(line))
                    }
                    if ((text.tag as? String)?.startsWith("label:") == true)
                        assertEquals("Short phone labels must not wrap at ${width}x$height: ${text.text}", 1, text.lineCount)
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun connectionCellsShowCorrectValuesOnFirstAndSubsequentSnapshots() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for (compact in listOf(false, true)) {
                val overlay = PlaybackStatisticsOverlay(activity)
                val width = ((if (compact) 400 else 800) * density).toInt()
                val height = (800 * density).toInt()
                val first = snapshot()
                val second = first.copy(input = first.input.copy(
                    videoQueue = EncodedQueueStatistics(3, 4096, 30_000, 1, 1024 * 1024, 20, 500_000,
                        peakEntries = 20, peakSpanUs = 500_000),
                    audioQueue = EncodedQueueStatistics(4, 512, 40_000, 2, 256 * 1024, 30, 750_000,
                        peakEntries = 30, peakSpanUs = 750_000),
                    videoLastPacketAgeMs = 12, audioLastPacketAgeMs = 34, controlAgeMs = 56, rttMs = 99))
                val small = first.copy(input = first.input.copy(
                    videoQueue = EncodedQueueStatistics(1, 1, 0, null, 102, 48),
                    audioQueue = EncodedQueueStatistics(0, 0, 0, null, 512 * 1024, 256)))
                val expected = listOf(
                    mapOf("video" to listOf("Video", "2 (2) / 48", "20.0 (20.0) / 250.0 ms", "2.0 (2.0) / 8192.0 KiB", "125 ms", "—"),
                        "audio" to listOf("Audio", "1 (1) / 48", "20.0 (20.0) / 250.0 ms", "3.8 (3.8) / 512.0 KiB", "150 ms", "—"),
                        "control" to listOf("Control", "—", "—", "—", "266 ms", "78 ms")),
                    mapOf("video" to listOf("Video", "3 (20) / 20", "30.0 (500.0) / 500.0 ms", "4.0 (4.0) / 1024.0 KiB", "12 ms", "—"),
                        "audio" to listOf("Audio", "4 (30) / 30", "40.0 (750.0) / 750.0 ms", "0.5 (0.5) / 256.0 KiB", "34 ms", "—"),
                        "control" to listOf("Control", "—", "—", "—", "56 ms", "99 ms")),
                    mapOf("video" to listOf("Video", "1 (1) / 48", "0.0 (0.0) / 250.0 ms", "<0.1 (<0.1) / <0.1 KiB", "125 ms", "—"),
                        "audio" to listOf("Audio", "0 (0) / 256", "0.0 (0.0) / 250.0 ms", "0.0 (0.0) / 512.0 KiB", "150 ms", "—"),
                        "control" to listOf("Control", "—", "—", "—", "266 ms", "78 ms")))
                listOf(first, second, small).forEachIndexed { index, value ->
                    overlay.show(value, width, height)
                    val captions = descendants(overlay).filterIsInstance<TextView>().map { it.text.toString() }
                    assertFalse(captions.contains("Waiting packets / KiB"))
                    assertFalse(captions.contains("Queue span is actual / limit · PCM total (last positive increase) ms"))
                    assertEquals(!compact, captions.contains(checkNotNull(overlay.display).queueCaption))
                    assertEquals(if (compact) "Played s" else "Device played",
                        overlay.findViewWithTag<TextView>("label:devicePlayed").text.toString())
                    expected[index].forEach { (id, cells) ->
                        cells.forEachIndexed { column, text ->
                            val displayed = if (!compact) text else when (column) {
                                0 -> if (text == "Control") "Ctrl" else text
                                3 -> text.removeSuffix(" KiB")
                                2, 4, 5 -> text.removeSuffix(" ms")
                                else -> text
                            }
                            assertEquals("$id column $column snapshot $index compact=$compact", displayed,
                                overlay.findViewWithTag<TextView>("connection:$id:$column").text.toString())
                        }
                    }
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun bothTracksShowCurrentAndPeakAndSeparatePressureInNormalAndCompactPanels() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for ((widthDp, heightDp) in listOf(800 to 800, 400 to 800, 800 to 360)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val parent = FrameLayout(activity)
                val overlay = PlaybackStatisticsOverlay(activity)
                parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                activity.setContentView(parent)
                val base = snapshot()
                val pressure = QueuePressure(1, QueueLimit.BYTES, 2, 2048, 3, 4096, 20_000,
                    48, 8192, 250_000, incomingPtsUs = 123)
                val changed = base.copy(input = base.input.copy(
                    videoQueue = EncodedQueueStatistics(2, 2048, 20_000, null, 8192,
                        peakEntries = 4, peakBytes = 4096, peakSpanUs = 60_000,
                        lastPressure = pressure, lastRejected = true),
                    audioQueue = EncodedQueueStatistics(1, 1024, 0, null, 8192,
                        peakEntries = 3, peakBytes = 3072, peakSpanUs = 40_000, lastPressure = pressure)))
                for (sample in listOf(base, changed, base)) {
                    overlay.show(sample, width, height)
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    val compact = minOf(widthDp, heightDp) < 600
                    val expected = sample === changed
                    for ((id, entries, span) in listOf(
                        Triple("video", "2 (4)", "20.0 (60.0)"),
                        Triple("audio", "1 (3)", "0.0 (40.0)"))) {
                        val queued = checkNotNull(overlay.findViewWithTag<TextView>("connection:$id:1"))
                        assertEquals(expected, queued.text.contains(entries))
                        assertEquals(expected, checkNotNull(overlay.findViewWithTag<TextView>("connection:$id:2"))
                            .text.contains(span))
                        val line = overlay.findViewWithTag<TextView>("pressure:$id")
                        assertEquals(expected, line != null)
                        if (expected) {
                            checkNotNull(line)
                            assertTrue(line.text.contains(if (id == "video") "Rejected" else "Pressure"))
                            assertTrue(line.text.contains("queued 2 · incoming 123 us"))
                            assertEquals(0, line.layout.getEllipsisCount(0))
                        }
                        assertTrue(queued.width > 0)
                        assertTrue(queued.text.contains(" / "))
                    }
                }

            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun rttColumnHidesAndReappearsInCompactAndNormalPanels() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            val density = activity.resources.displayMetrics.density
            for (widthDp in listOf(400, 800)) {
                val overlay = PlaybackStatisticsOverlay(activity)
                val width = (widthDp * density).toInt()
                val height = (800 * density).toInt()
                val base = snapshot()
                for (rtt in listOf(null, 78L, null, 0L)) {
                    overlay.show(base.copy(input = base.input.copy(rttMs = rtt)), width, height)
                    val header = overlay.findViewWithTag<TextView>("connection:header:5")
                    if (rtt == null) {
                        assertNull(header)
                        assertNull(overlay.findViewWithTag<View>("connection:control:5"))
                        assertFalse(overlay.text.contains("78 ms"))
                    } else {
                        assertEquals(if (widthDp == 400) "RTT ms" else "RTT", checkNotNull(header).text.toString())
                        assertEquals(if (widthDp == 400) "$rtt" else "$rtt ms",
                            checkNotNull(overlay.findViewWithTag<TextView>("connection:control:5")).text.toString())
                        assertEquals("—", checkNotNull(overlay.findViewWithTag<TextView>("connection:video:5")).text.toString())
                        assertEquals("—", checkNotNull(overlay.findViewWithTag<TextView>("connection:audio:5")).text.toString())
                    }
                    assertEquals("CONNECTIONS & QUEUES — current (peak) / ceiling",
                        checkNotNull(overlay.findViewWithTag<TextView>("connectionTitle")).text.toString())
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun connectionColumnsFitLargeLiveValuesAndStayAlignedAfterUpdates() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
            densityDpi = 450
            fontScale = 1.15f
        }
        val context = activity.createConfigurationContext(configuration)
        val parent = FrameLayout(context)
        val overlay = PlaybackStatisticsOverlay(context)
        parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(parent)
        try {
            for ((width, height) in listOf(2236 to 1080, 1080 to 2236, 1013 to 2250)) {
                for (case in listOf("normal", "large", "small", "normal")) {
                    val original = snapshot()
                    val input = if (case == "large") original.input.copy(
                        videoQueue = EncodedQueueStatistics(48, 8388608, 250000, 250, 8388608),
                        audioQueue = EncodedQueueStatistics(48, 524288, 250000, 250, 524288),
                        videoLastPacketAgeMs = 10000, audioLastPacketAgeMs = 10000,
                        controlAgeMs = 10000, rttMs = 9999) else if (case == "small") original.input.copy(
                        videoQueue = EncodedQueueStatistics(1, 1, 0, null, 102, 48),
                        audioQueue = EncodedQueueStatistics(0, 0, 0, null, 512 * 1024, 256)
                    ) else original.input
                    overlay.show(original.copy(input = input), width, height)
                    shadowOf(Looper.getMainLooper()).idle()
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    assertConnectionsAligned(overlay)
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun connectionColumnPositionsIgnoreLiveValuesButFollowRttAvailability() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            for ((densityDpi, fontScale) in listOf(160 to 1f, 450 to 1.15f, 160 to 2f)) {
                val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
                    this.densityDpi = densityDpi
                    this.fontScale = fontScale
                }
                val context = activity.createConfigurationContext(configuration)
                for ((width, height) in listOf(800 to 800, 360 to 800, 800 to 360)) {
                    val parent = FrameLayout(context)
                    val overlay = PlaybackStatisticsOverlay(context)
                    parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
                    activity.setContentView(parent)
                    val base = snapshot()
                    fun sample(index: Int, rtt: Long?) = base.copy(input = base.input.copy(
                        videoQueue = if (index == 1) EncodedQueueStatistics(48, 8388608, 250000, 250, 8388608,
                            peakEntries = 48, peakBytes = 8388608, peakSpanUs = 250000)
                            else EncodedQueueStatistics(if (index == 0) 0 else 1, if (index == 0) 0 else 1024,
                                if (index == 0) 0 else 8000, null, 8388608, peakEntries = if (index == 0) 3 else 4,
                                peakBytes = if (index == 0) 4096 else 8192, peakSpanUs = if (index == 0) 11000 else 60000),
                        audioQueue = if (index == 1) EncodedQueueStatistics(48, 524288, 250000, 250, 524288)
                            else EncodedQueueStatistics(if (index == 0) 0 else 2, if (index == 0) 0 else 2048,
                                if (index == 0) 0 else 9000, null, 524288, 256, 500000,
                                peakEntries = if (index == 0) 0 else 3, peakBytes = if (index == 0) 0 else 4096,
                                peakSpanUs = if (index == 0) 0 else 40000),
                        videoLastPacketAgeMs = listOf(0L, 10000L, 12L)[index],
                        audioLastPacketAgeMs = listOf(1L, 10000L, 34L)[index],
                        controlAgeMs = listOf(2L, 10000L, 56L)[index],
                        rttMs = rtt))
                    fun render(value: PlaybackStatisticsSnapshot): Map<String, Pair<Int, Int>> {
                        overlay.show(value, width, height)
                        shadowOf(Looper.getMainLooper()).idle()
                        parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                        parent.layout(0, 0, width, height)
                        val table = overlay.findViewWithTag<ViewGroup>("connectionTable")
                        table.measure(View.MeasureSpec.makeMeasureSpec(table.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        table.layout(table.left, table.top, table.right, table.top + table.measuredHeight)
                        val columns = if (value.input.rttMs == null) 0..4 else 0..5
                        return listOf("header", "video", "audio", "control").flatMap { id ->
                            columns.map { column ->
                                val cell = checkNotNull(overlay.findViewWithTag<TextView>("connection:$id:$column"))
                                assertTrue(cell.width > 0)
                                if (column > 0) assertEquals(Gravity.END or Gravity.CENTER_VERTICAL, cell.gravity)
                                repeat(cell.lineCount) { line ->
                                    assertTrue("Connection text clipped: ${cell.text} at $width x $height, $densityDpi/$fontScale",
                                        cell.layout.getLineLeft(line) >= -1 && cell.layout.getLineRight(line) <=
                                            cell.width - cell.compoundPaddingLeft - cell.compoundPaddingRight + 1)
                                    assertEquals(0, cell.layout.getEllipsisCount(line))
                                }
                                "$id:$column" to (cell.left to cell.right)
                            }
                        }.toMap()
                    }
                    val hidden = render(sample(0, null))
                    assertEquals("0 (0) / 256", overlay.findViewWithTag<TextView>("connection:audio:1").text.toString())
                    assertEquals(if (minOf(width, height) / context.resources.displayMetrics.density < 600)
                        "0.0 (0.0) / 500.0" else "0.0 (0.0) / 500.0 ms",
                        overlay.findViewWithTag<TextView>("connection:audio:2").text.toString())
                    assertEquals(if (minOf(width, height) / context.resources.displayMetrics.density < 600)
                        "0.0 (0.0) / 512.0" else "0.0 (0.0) / 512.0 KiB",
                        overlay.findViewWithTag<TextView>("connection:audio:3").text.toString())
                    assertNull(overlay.findViewWithTag<View>("connection:header:5"))
                    assertEquals(hidden, render(sample(1, null)))
                    assertEquals(hidden, render(sample(2, null)))
                    val visible = render(sample(0, 0))
                    assertNotNull(overlay.findViewWithTag<View>("connection:header:5"))
                    assertEquals(visible, render(sample(1, 9999)))
                    assertEquals(visible, render(sample(2, 78)))
                    assertEquals(hidden, render(sample(2, null)))
                    assertNull(overlay.findViewWithTag<View>("connection:control:5"))
                    assertEquals(visible, render(sample(1, 9999)))
                    assertNotNull(overlay.findViewWithTag<View>("connection:control:5"))
                    for (id in listOf("video", "audio", "control")) for (column in 0..5) {
                        assertEquals(visible["header:$column"], visible["$id:$column"])
                    }
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun connectionColumnsWrapWithoutClippingAtAccessibilityFontScale() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
            densityDpi = 160
            fontScale = 2f
        }
        val context = activity.createConfigurationContext(configuration)
        val parent = FrameLayout(context)
        val overlay = PlaybackStatisticsOverlay(context)
        parent.addView(overlay, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(parent)
        try {
            for ((width, height) in listOf(360 to 800, 800 to 360)) {
                for (large in listOf(false, true, false)) {
                    val original = snapshot()
                    val input = if (large) original.input.copy(
                        videoQueue = EncodedQueueStatistics(48, 8388608, 250000, 250, 8388608),
                        audioQueue = EncodedQueueStatistics(48, 524288, 250000, 250, 524288),
                        videoLastPacketAgeMs = 10000, audioLastPacketAgeMs = 10000,
                        controlAgeMs = 10000, rttMs = 9999) else original.input
                    overlay.show(original.copy(input = input), width, height)
                    shadowOf(Looper.getMainLooper()).idle()
                    parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    parent.layout(0, 0, width, height)
                    for (section in listOf("VIDEO STREAM", "AUDIO")) {
                        val column = overlay.findViewWithTag<ViewGroup>("section:$section")
                        column.measure(View.MeasureSpec.makeMeasureSpec(column.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        column.layout(column.left, column.top, column.right, column.top + column.measuredHeight)
                        descendants(column).filterIsInstance<TextView>().forEach { text ->
                            assertTrue("Track text vertically clipped: ${text.text}",
                                text.layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                            repeat(text.lineCount) { line ->
                                assertTrue("Track text horizontally clipped: ${text.text}",
                                    text.layout.getLineRight(line) <= text.width -
                                        text.compoundPaddingLeft - text.compoundPaddingRight + 1)
                                assertEquals(0, text.layout.getEllipsisCount(line))
                            }
                        }
                    }
                    val table = overlay.findViewWithTag<ViewGroup>("connectionTable")
                    // Isolate column wrapping from the non-scrolling overlay's viewport height limit.
                    table.measure(View.MeasureSpec.makeMeasureSpec(table.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    table.layout(table.left, table.top, table.right, table.top + table.measuredHeight)
                    assertConnectionsAligned(overlay, allowWrapping = true)
                    descendants(table).filterIsInstance<TextView>().forEach {
                        assertEquals(20f * context.resources.displayMetrics.density, it.textSize, 0.1f)
                    }
                }
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun assertConnectionsAligned(overlay: PlaybackStatisticsOverlay, allowWrapping: Boolean = false) {
        val table = overlay.findViewWithTag<ViewGroup>("connectionTable")
        assertTrue("Connections must use the full panel, not a narrow body column",
            table.width >= overlay.width - overlay.paddingLeft - overlay.paddingRight - 1)
        for (column in 0..5) {
            val header = overlay.findViewWithTag<TextView>("connection:header:$column")
            for (id in listOf("header", "video", "audio", "control")) {
                val value = overlay.findViewWithTag<TextView>("connection:$id:$column")
                assertEquals("Column $column must align for $id", header.left, value.left)
                assertEquals(header.width, value.width)
                if (!allowWrapping) assertEquals("Connection value must not wrap: ${value.text}; width=${value.width}, " +
                    "paint=${value.paint.measureText(value.text.toString())}, scale=${value.textScaleX}, " +
                    "available=${table.width}, columns=${(0..5).map { overlay.findViewWithTag<TextView>("connection:header:$it").width }}",
                    1, value.lineCount)
                assertTrue("Connection cell has no width: ${value.text}", value.width > 0)
                assertTrue("Connection cell outside table: ${value.text}", value.left >= 0)
                assertTrue("Connection cell outside table: ${value.text}, left=${value.left}, right=${value.right}, table=${table.width}",
                    value.right <= table.width)
                assertTrue("Connection text vertically clipped: ${value.text}",
                    value.layout.height <= value.height - value.compoundPaddingTop - value.compoundPaddingBottom)
                repeat(value.lineCount) { line ->
                    assertTrue("Connection text clipped: ${value.text}",
                        value.layout.getLineLeft(line) >= -1 &&
                            value.layout.getLineRight(line) <= value.width -
                            value.compoundPaddingLeft - value.compoundPaddingRight + 1)
                    assertEquals(0, value.layout.getEllipsisCount(line))
                }
            }
        }
    }

    @Test fun fullDiagnosticsScrollsToEveryMetricAt115PercentWithoutChangingReceiverCanvas() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply {
            densityDpi = 450
            fontScale = 1.15f
        }
        val context = activity.createConfigurationContext(configuration)
        val parent = FrameLayout(context)
        val details = PlaybackStatisticsDetails(context).apply { isSmoothScrollingEnabled = false }
        parent.addView(details, FrameLayout.LayoutParams(-1, -1))
        activity.setContentView(parent)
        try {
            for ((width, height) in listOf(2236 to 1080, 1080 to 2236)) {
                details.show(snapshot(), width, height)
                shadowOf(Looper.getMainLooper()).idle()
                parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                parent.layout(0, 0, width, height)
                assertTrue(details.panel.text.contains("Configured bitrate"))
                assertFalse(details.panel.text.contains("Network loss:"))
                assertNull(details.panel.findViewWithTag<View>("value:networkLoss"))
                assertTrue(details.panel.text.contains("Render target: N/A"))
                assertEquals("N/A", details.panel.findViewWithTag<TextView>("value:renderTarget").text.toString())
                assertEquals("$width × $height px",
                    details.panel.display!!.diagnostics.first { it.id == "receiverCanvas" }.value)
                val totalsGrid = details.panel.findViewWithTag<ViewGroup>("statisticsTotals")
                val labels = totalsGrid.getChildAt(0) as ViewGroup
                val values = totalsGrid.getChildAt(1) as ViewGroup
                assertEquals(3, values.childCount)
                assertTrue(values.top >= labels.bottom)
                descendants(details.panel).filterIsInstance<TextView>().forEach { text ->
                    assertTrue("Full diagnostic inner text clipped: ${text.text}", text.layout.height <=
                        text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
                    repeat(text.lineCount) { assertEquals(0, text.layout.getEllipsisCount(it)) }
                }
                details.fullScroll(View.FOCUS_DOWN)
                val footer = details.panel.findViewWithTag<View>("statisticsFooter")
                val visible = android.graphics.Rect(0, 0, footer.width, footer.height)
                details.offsetDescendantRectToMyCoords(footer, visible)
                visible.offset(-details.scrollX, -details.scrollY)
                assertTrue("Footer must be fully inside its scroll viewport: rect=$visible, viewport=${details.height}, scroll=${details.scrollY}",
                    visible.top >= details.paddingTop && visible.bottom <= details.height - details.paddingBottom)
                assertFalse(details.canScrollVertically(1))
            }
            details.show(null, 0, 0)
            assertEquals("", details.panel.text)
            assertEquals(View.GONE, details.panel.visibility)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun panelNeverInterceptsInputAndSkippedColorIsNotAnInventedHealthIndicator() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val container = FrameLayout(activity)
        var touched = false
        val player = View(activity).apply { setOnTouchListener { _, _ -> touched = true; true } }
        val overlay = PlaybackStatisticsOverlay(activity)
        container.addView(player, FrameLayout.LayoutParams(-1, -1))
        container.addView(overlay, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(container)
        overlay.show(snapshot(), 800, 800)
        container.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        container.layout(0, 0, 800, 800)
        val positive = overlay.findViewWithTag<TextView>("value:recentRendererDiscardPercent").currentTextColor
        overlay.show(snapshot().copy(recentRendererDiscardPercent = 0.0), 800, 800)
        assertNotEquals(positive, overlay.findViewWithTag<TextView>("value:recentRendererDiscardPercent").currentTextColor)
        val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        try { container.dispatchTouchEvent(event); assertTrue(touched) } finally { event.recycle() }
        overlay.show(null, 0, 0)
        assertEquals(View.GONE, overlay.visibility)
        assertEquals("", overlay.text)
        controller.pause().stop().destroy()
    }

    private fun assertFooterAligned(overlay: PlaybackStatisticsOverlay) {
        assertNull(overlay.findViewWithTag<View>("statisticsPlatformDetails"))
        for (id in listOf("playbackEpoch", "occluded")) {
            assertNull(overlay.findViewWithTag<View>("label:$id"))
            assertNull(overlay.findViewWithTag<View>("value:$id"))
        }
        for ((section, fields) in listOf(
            "VIDEO STREAM" to mapOf("generation" to "Video generation", "scheduledFrames" to "Scheduled frames"),
            "AUDIO" to mapOf("audioEpoch" to "Audio instance", "devicePlayed" to "Device played"))) {
            val column = overlay.findViewWithTag<ViewGroup>("section:$section")
            for ((id, label) in fields) {
                assertNotNull(column.findViewWithTag<View>("row:$id"))
                assertEquals(label, column.findViewWithTag<TextView>("label:$id").contentDescription.toString())
                if (id == "generation" || id == "audioEpoch")
                    assertEquals(label, column.findViewWithTag<TextView>("label:$id").text.toString())
            }
            assertNull(overlay.findViewWithTag<ViewGroup>("section:VIDEO STREAM").findViewWithTag<View>("row:state"))
            assertNull(overlay.findViewWithTag<ViewGroup>("section:AUDIO").findViewWithTag<View>("row:state"))
        }
        for ((key, expected) in listOf("statisticsFooter" to listOf("State", "Android version"))) {
            val grid = overlay.findViewWithTag<ViewGroup>(key)
            val labels = grid.getChildAt(0) as ViewGroup
            val values = grid.getChildAt(1) as ViewGroup
            assertEquals(expected.size, labels.childCount)
            assertEquals(expected.size, values.childCount)
            assertTrue(values.top >= labels.bottom)
            val widths = (0 until values.childCount).map { values.getChildAt(it).width }
            assertTrue(widths.maxOrNull()!! - widths.minOrNull()!! <= 1)
            for (index in expected.indices) {
                val label = labels.getChildAt(index) as TextView
                val value = values.getChildAt(index) as TextView
                assertEquals(expected[index], label.text.toString())
                assertEquals(expected[index], label.contentDescription.toString())
                assertEquals("Values need the same column origin as their title", label.left, value.left)
                assertEquals(label.width, value.width)
                assertEquals(Gravity.START or Gravity.CENTER_VERTICAL, value.gravity)
                assertEquals(label.compoundPaddingLeft + label.layout.getLineLeft(0),
                    value.compoundPaddingLeft + value.layout.getLineLeft(0), 0.1f)
            }
        }
        assertEquals("Playing", overlay.findViewWithTag<TextView>("value:state").text.toString())
    }
}
