package org.screencopy.receiver.net

import org.screencopy.receiver.protocol.Message

internal interface SetupTrace {
    enum class Terminal {
        ACCEPT_WRITTEN, REJECT_WRITTEN, ERROR_WRITTEN, WRITE_FAILED,
        NON_CONTROL, CONNECTION_CLOSED, ADMISSION_REJECTED, EVICTED
    }
    fun enqueue(message: Message): Long
    fun queued(frame: Long, message: Message, success: Boolean)
    fun cancelled(frame: Long, message: Message)
    fun writing(frame: Long, message: Message): Long
    fun writeCompleted(frame: Long, message: Message)
    fun writeFailed(frame: Long, message: Message, error: Throwable)
    fun received(message: Message)
    fun readFailed(error: Throwable)
    fun setupFailed(error: Throwable)
    fun finish(classification: Terminal)
}
