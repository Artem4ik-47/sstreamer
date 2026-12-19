package dev.sstreamer.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream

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

    /**
     * Streams [input] straight into the Downloads folder (nothing is buffered in memory or cache), so a
     * lecture-sized file is fine. [onWritten] gets the number of bytes written so far. A failed or
     * cancelled copy removes the half-written file.
     */
    fun saveStream(context: Context, displayName: String, input: InputStream, onWritten: (Long) -> Unit): String {
        val buf = ByteArray(64 * 1024)
        fun copy(out: java.io.OutputStream) {
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                onWritten(total)
            }
        }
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
            try {
                (resolver.openOutputStream(uri) ?: error("Could not write to Downloads")).use(::copy)
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Throwable) {
                resolver.delete(uri, null, null)
                throw e
            }
            return "Saved to Downloads/sstreamer/$displayName"
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "sstreamer").apply { mkdirs() }
        val target = File(dir, displayName)
        try {
            target.outputStream().use(::copy)
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        return "Saved to ${target.path}"
    }
}
