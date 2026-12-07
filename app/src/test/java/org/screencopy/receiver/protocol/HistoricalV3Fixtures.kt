package org.screencopy.receiver.protocol

import dev.screencopy.sender.Wire as SenderWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer

/** Replays historical payload/validation cases under V4 without changing the frozen golden files. */
internal object HistoricalV3Fixtures {
    fun replayV4(bytes: ByteArray): ByteArray {
        assertEquals(3, ByteBuffer.wrap(bytes).getShort(4).toInt())
        assertEquals("VERSION", assertThrows(ProtocolException::class.java) {
            Wire.read(ByteArrayInputStream(bytes))
        }.code)
        assertTrue(assertThrows(IOException::class.java) {
            SenderWire.read(ByteArrayInputStream(bytes))
        }.message.orEmpty().startsWith("VERSION:"))
        return bytes.copyOf().also { ByteBuffer.wrap(it).putShort(4, 4) }
    }
}
