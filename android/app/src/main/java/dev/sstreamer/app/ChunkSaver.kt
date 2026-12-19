package dev.sstreamer.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Saves a chunk's WAV file where the user can find it. */
object ChunkSaver {
    /** Returns a short human-readable description of where the file went. */
    fun save(context: Context, source: File, displayName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/sstreamer")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create the file in Downloads")
            resolver.openOutputStream(uri)?.use { out -> source.inputStream().use { it.copyTo(out) } }
                ?: error("Could not write to Downloads")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Saved to Downloads/sstreamer/$displayName"
        }
        // Android 8-9: no permission-free public folder, use the app's own downloads folder
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "sstreamer").apply { mkdirs() }
        val target = File(dir, displayName)
        source.copyTo(target, overwrite = true)
        return "Saved to ${target.path}"
    }
}
