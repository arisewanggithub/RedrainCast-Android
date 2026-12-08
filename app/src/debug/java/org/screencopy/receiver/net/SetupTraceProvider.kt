package org.screencopy.receiver.net

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

class SetupTraceProvider : ContentProvider() {
    companion object {
        const val MAX_SNAPSHOT_BYTES = 256 * 1024
    }
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        require(uri.path == "/snapshot" && uri.query == null && uri.fragment == null &&
            projection == null && selection == null && selectionArgs == null && sortOrder == null) {
            "Only an unfiltered setup trace snapshot is supported"
        }
        val json = SetupTraces.snapshot().toString()
        val bytes = json.toByteArray(Charsets.UTF_8).size
        check(bytes <= MAX_SNAPSHOT_BYTES) { "Setup trace snapshot exceeds export bound" }
        return MatrixCursor(arrayOf("json", "utf8Bytes"), 1).apply {
            addRow(arrayOf(json, bytes))
        }
    }
    override fun getType(uri: Uri) = "application/json"
    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException("Read only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read only")
}
