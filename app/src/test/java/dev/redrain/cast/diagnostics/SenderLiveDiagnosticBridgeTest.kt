package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SenderLiveDiagnosticBridgeTest {
    @Test(timeout = 10_000) fun closeFencesResponseWhilePermissionCheckIsBlocked() {
        val request = AtomicReference<JSONObject>()
        val sent = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = AtomicBoolean(false)
        val bridge = SenderLiveDiagnosticBridge(71, {
            if (blocked.get()) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            true
        }, { frame -> request.set(frame); sent.countDown() })
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
            assertTrue(sent.await(3, TimeUnit.SECONDS))
            val sentRequest = checkNotNull(request.get())
            val response = JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
                .put("run", sentRequest.getString("run")).put("requestId", sentRequest.getString("requestId"))
                .put("result", JSONObject().put("status", "error").put("code", "INTERNAL"))
            blocked.set(true)
            val accepted = worker.submit<Boolean> { bridge.accept(response) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            bridge.close()
            release.countDown()
            assertFalse(accepted.get(3, TimeUnit.SECONDS))
            assertEquals("SESSION_ENDED", assertThrows(DiagnosticError::class.java) {
                bridge.fetch(0, null, 0)
            }.code)
        } finally {
            release.countDown()
            bridge.close()
            worker.shutdownNow()
        }
    }
}
