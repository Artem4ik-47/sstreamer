package dev.sstreamer.app.webrtc

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Downloads one chunk's audio (a 16 kHz mono WAV cut from the session recording) from the server. */
object ChunkAudio {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Returns the cached file when this chunk was fetched before. */
    suspend fun fetch(
        context: Context, baseUrl: String, token: String,
        session: String, start: Double, end: Double,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "chunks").apply { mkdirs() }
        val name = String.format(Locale.ROOT, "%s_%.2f-%.2f.wav", session, start, end)
        val file = File(dir, name)
        if (file.length() > 44) return@withContext file

        val url = String.format(Locale.ROOT, "%s/audio/%s?start=%.3f&end=%.3f", baseUrl.trimEnd('/'), session, start, end)
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        http.newCall(req).execute().use { resp ->
            when {
                resp.code == 401 -> error("Wrong token")
                resp.code == 404 -> error("Audio not found on the server (is recording turned on?)")
                !resp.isSuccessful -> error("Server error ${resp.code}")
            }
            val part = File(dir, "$name.part")
            resp.body.byteStream().use { input -> part.outputStream().use { input.copyTo(it) } }
            if (!part.renameTo(file)) error("Could not save the audio")
        }
        file
    }
}
