package dev.redrain.cast.capture

import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri

class CaptureControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("token").orEmpty()
        val pending = goAsync()
        PrivateVideoCapture.command(token) { result ->
            pending.setResultData(result)
            pending.finish()
        }
    }
}

class AudioCaptureControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        PrivateAudioCapture.command(intent.getStringExtra("token").orEmpty()) { result ->
            pending.setResultData(result)
            pending.finish()
        }
    }
}

class ProjectionControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        PrivateProjectionCapture.command(intent.getStringExtra("token").orEmpty()) { result ->
            pending.setResultData(result)
            pending.finish()
        }
    }
}

class GeometryControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        GeometryTrace.command(intent.getStringExtra("token").orEmpty()) { result ->
            pending.setResultData(result)
            pending.finish()
        }
    }
}

class CaptureInitializer : ContentProvider() {
    override fun onCreate(): Boolean {
        PrivateVideoCapture.initialize(checkNotNull(context))
        PrivateAudioCapture.initialize(checkNotNull(context))
        PrivateProjectionCapture.initialize(checkNotNull(context))
        GeometryTrace.initialize(checkNotNull(context))
        return true
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
