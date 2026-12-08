package org.screencopy.receiver.net

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import dev.redrain.cast.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SetupTraceProviderTest {
    @Test fun manifestRequiresDumpAndSnapshotIsBoundedReadOnlyWithoutSessionMutation() {
        val authority = "${BuildConfig.APPLICATION_ID}.setup-trace"
        val info = RuntimeEnvironment.getApplication().packageManager
            .resolveContentProvider(authority, PackageManager.GET_META_DATA)
        assertNotNull(info)
        assertTrue(info!!.exported)
        assertFalse(info.grantUriPermissions)
        assertEquals(Manifest.permission.DUMP, info.readPermission)
        assertEquals(Manifest.permission.DUMP, info.writePermission)
        val provider = Robolectric.buildContentProvider(SetupTraceProvider::class.java).create().get()
        val uri = Uri.parse("content://$authority/snapshot")
        val before = SetupTraces.snapshot().toString()
        provider.query(uri, null, null, null, null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            val json = cursor.getString(0)
            assertEquals(before, json)
            assertEquals(json.toByteArray(Charsets.UTF_8).size, cursor.getInt(1))
            assertTrue(cursor.getInt(1) <= SetupTraceProvider.MAX_SNAPSHOT_BYTES)
            assertFalse(cursor.moveToNext())
        }
        assertEquals(before, SetupTraces.snapshot().toString())
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(uri, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.insert(uri, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.update(uri, null, null, null) }
        assertThrows(IllegalArgumentException::class.java) {
            provider.query(Uri.parse("content://$authority/anything-else"), null, null, null, null)
        }
        assertEquals(before, SetupTraces.snapshot().toString())
    }
}
