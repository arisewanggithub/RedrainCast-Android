package org.screencopy.receiver.net

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.RenderCallbackFence
import java.util.concurrent.atomic.AtomicInteger
class RenderCallbackFenceTest {
    @Test fun callbackFenceDrainsEnteredCallbackAndRejectsLateCallbacks() {
        val fence = RenderCallbackFence()
        val drained = AtomicInteger()
        assertTrue(fence.enter())
        fence.close { drained.incrementAndGet() }
        assertFalse(fence.enter())
        assertEquals(0, drained.get())
        fence.leave()
        assertEquals(1, drained.get())
        assertFalse(fence.enter())
    }
}
