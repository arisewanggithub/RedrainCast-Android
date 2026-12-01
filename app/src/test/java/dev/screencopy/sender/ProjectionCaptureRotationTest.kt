package dev.screencopy.sender

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.lang.reflect.InvocationTargetException

class ProjectionCaptureRotationTest {
    @Test fun fixedNaturalRotationResizesCaptureWithoutQueryingOrRestartingEncoder() {
        val settings = Settings()
        val initial = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val renderer = Mockito.mock(ProjectionRenderer::class.java)
        val sink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { throw AssertionError(it) })
        val output = EncodedOutput(1, "h265", 1, sink)
        fun field(name: String) = ProjectionCapture::class.java.getDeclaredField(name).apply { isAccessible = true }
        val update = ProjectionCapture::class.java.getDeclaredMethod("updateVideo",
            Settings::class.java, CaptureDisplay::class.java, EncodedOutput::class.java).apply { isAccessible = true }
        field("videoSource").set(capture, initial)
        field("videoGeometry").set(capture, ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(initial))))
        field("renderer").set(capture, renderer)
        try {
            for (rotation in listOf(1, 2, 3, 0)) {
                val turned = if (rotation % 2 == 0) initial.copy(rotation = rotation)
                    else initial.copy(width = 1920, height = 1080, rotation = rotation)
                // Plain JVM Android stubs reject native codec discovery if this path touches it.
                update.invoke(capture, settings, turned, output)
                assertEquals(turned, field("videoSource").get(capture))
                Mockito.verify(renderer).resize(turned)
            }
            Mockito.verify(owner, Mockito.times(2)).resize(1920, 1080)
            Mockito.verify(owner, Mockito.times(2)).resize(1080, 1920)
            Mockito.verifyNoMoreInteractions(owner, renderer)
            Mockito.verifyNoInteractions(sink)
        } finally { capture.close() }
    }

    @Test fun rotationStillRejectsCropOutsideUpdatedNaturalDisplayBeforeResizing() {
        val settings = Settings().apply {
            fullscreen = false
            cropWidth = 1080
            cropHeight = 1920
        }
        val initial = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val renderer = Mockito.mock(ProjectionRenderer::class.java)
        val capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { throw AssertionError(it) })
        fun set(name: String, value: Any) = ProjectionCapture::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.set(capture, value)
        set("videoSource", initial)
        set("videoGeometry", ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(initial))))
        set("renderer", renderer)
        val update = ProjectionCapture::class.java.getDeclaredMethod("updateVideo",
            Settings::class.java, CaptureDisplay::class.java, EncodedOutput::class.java).apply { isAccessible = true }
        try {
            val error = assertThrows(InvocationTargetException::class.java) {
                update.invoke(capture, settings, initial.copy(width = 1280, height = 720, rotation = 1),
                    EncodedOutput(1, "h265", 1, Mockito.mock(ScrcpyAdapter.Sink::class.java)))
            }
            assertTrue(error.cause?.message.orEmpty().contains("Crop rectangle exceeds natural display bounds"))
            Mockito.verifyNoInteractions(owner, renderer)
        } finally { capture.close() }
    }
}
