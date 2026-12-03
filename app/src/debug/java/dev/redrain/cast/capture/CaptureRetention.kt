package dev.redrain.cast.capture

/** Writer-thread-only retention state; failures retain ownership until a successful purge. */
internal class CaptureRetention(
    private val purgeFiles: () -> Unit,
    private val status: (String, String) -> Unit,
    private val scheduleExpiry: (() -> Unit) -> AutoCloseable,
    private val report: (String) -> Unit
) {
    var token: String? = null
        private set
    var cleanupFailed = false
        private set
    private var expiration: AutoCloseable? = null
    private var epoch = 0L

    fun noteCleanupFailure() {
        cleanupFailed = true
        report("CLEANUP_FAILED")
    }

    fun purge() {
        epoch++
        val previous = expiration
        expiration = null
        try { previous?.close() } catch (_: Exception) { report("EXPIRY_CANCEL_FAILED") }
        try {
            purgeFiles()
        } catch (_: Exception) {
            noteCleanupFailure()
            throw CaptureFailure("CLEANUP_FAILED")
        }
        token = null
        cleanupFailed = false
    }

    fun completed(owner: String, result: String) {
        token = owner
        if (result == "CLEANUP_FAILED") {
            noteCleanupFailure()
            recover(owner, result)
            return
        }
        if (!tryStatus(owner, result)) {
            recover(owner, "STATUS_FAILED")
            return
        }
        val expectedEpoch = ++epoch
        try {
            expiration = scheduleExpiry {
                if (epoch == expectedEpoch && token == owner) recover(owner, "EXPIRED")
            }
        } catch (_: Exception) {
            report("EXPIRY_SCHEDULE_FAILED")
            recover(owner, "EXPIRY_SCHEDULE_FAILED")
        }
    }

    private fun recover(owner: String, state: String) {
        token = owner
        try {
            purge()
        } catch (_: CaptureFailure) {
            // purge has already latched and reported the failure; keep ownership for delete retry.
            tryStatus(owner, "CLEANUP_FAILED")
            return
        }
        if (!tryStatus(owner, state)) {
            token = owner
            // A failed status write may itself have left a partial status file.
            try { purge() } catch (_: CaptureFailure) {
                tryStatus(owner, "CLEANUP_FAILED")
            }
        }
    }

    private fun tryStatus(owner: String, state: String): Boolean = try {
        status(owner, state)
        true
    } catch (_: Exception) {
        report("STATUS_FAILED")
        false
    }
}
