package com.syncthing.livephoto.picker.observers

import android.os.FileObserver
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Optimized file observer to instantly listen to incoming streams from Syncthing.
 * This triggers immediate pairing instead of relying solely on the fallback scan loop.
 */
class SyncthingBufferObserver : FileObserver {
    private val onChange: () -> Unit

    @Suppress("DEPRECATION")
    constructor(path: String, onChange: () -> Unit) : super(path, CREATE or CLOSE_WRITE or MOVED_TO) {
        this.onChange = onChange
    }

    constructor(file: File, onChange: () -> Unit) : super(file, CREATE or CLOSE_WRITE or MOVED_TO) {
        this.onChange = onChange
    }

    override fun onEvent(event: Int, path: String?) {
        if (path == null) return

        // Skip intermediate temporary Syncthing chunks
        if (path.startsWith(".syncthing") || path.endsWith(".tmp")) {
            return
        }

        Log.d("SyncthingObserver", "Detected file operation in buffer: $path (Event code: $event)")

        val lowerPath = path.lowercase(Locale.ROOT)
        // When Syncthing completes writing a paired element (.MOV / .HEIC), signal the background service
        if (lowerPath.endsWith(".heic") ||
            lowerPath.endsWith(".heif") ||
            lowerPath.endsWith(".mov") ||
            lowerPath.endsWith(".jpg") ||
            lowerPath.endsWith(".jpeg") ||
            lowerPath.endsWith(".mp4")) {

            onChange()
        }
    }
}