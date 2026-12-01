package dev.redrain.cast

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugVersionNameTest {
    @Test
    fun debugVersionUsesLocalTimestampWithoutTimezoneOrHash() {
        val match = Regex(
            """^\d+\.\d+\.\d+-debug-(?:(?:virtual-audio|hybrid-audio)-)?(\d{4}-\d{2}-\d{2}-\d{2}-\d{2}-\d{2})$"""
        ).matchEntire(BuildConfig.VERSION_NAME)
        assertTrue(
            "Unexpected debug version name: ${BuildConfig.VERSION_NAME}",
            match != null
        )
        LocalDateTime.parse(match!!.groupValues[1], DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss"))
    }
}
